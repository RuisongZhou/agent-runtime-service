//! MCP server over newline-delimited JSON streams. Every capability in the catalog is a tool, so a new Service shows up
//! without rebuilding or restarting this adapter.

mod access;
mod files;
mod tools;

use std::collections::HashMap;
use std::io::{BufRead, Write};
use std::path::PathBuf;
use std::sync::atomic::{AtomicBool, Ordering};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};

use access::Gate;
pub use access::Pairing;
use files::Files;
use runtime_client::{Call, Client, ConnectError, Context, Endpoint, Notice, Response, Stream};
use serde_json::{Value, json};
use tools::{Catalog, KEY_META, Target};

const PROTOCOLS: [&str; 3] = ["2025-06-18", "2025-03-26", "2024-11-05"];
const LIST_TIMEOUT: Duration = Duration::from_secs(10);

struct Server {
    output: Mutex<Box<dyn Write + Send>>,
    endpoint: Endpoint,
    context: Context,
    timeout: Duration,
    files: Files,
    /// Set when the user has to allow this agent first. It then owns all attempts to connect.
    gate: Option<Arc<Gate>>,
    client: Mutex<Option<Client>>,
    catalog: RwLock<Listing>,
    /// Whether the client knows tools of Services, which end with the access.
    listed: AtomicBool,
    /// Tool calls by JSON-RPC ID, for cancellation.
    running: Mutex<HashMap<String, Running>>,
    /// Progress tokens by request ID.
    progress: Mutex<HashMap<String, Value>>,
}

/// The catalog that calls are looked up in. Reading one takes several questions, so refreshes of the client
/// and of the worker can overlap and end in any order.
#[derive(Default)]
struct Listing {
    catalog: Option<Catalog>,
    /// Refreshes are numbered as they begin. This is the latest one.
    begun: u64,
    /// The one `catalog` is from.
    kept: u64,
    /// This one and all before it may have seen what is no longer true. The revision of the catalog cannot
    /// tell, because it stays the same when only the access of this agent changes.
    outdated: u64,
}

impl Listing {
    fn begin(&mut self) -> u64 {
        self.begun += 1;
        self.begun
    }

    /// The Services changed or belong to another connection.
    fn discard(&mut self) {
        self.catalog = None;
        self.outdated = self.begun;
    }

    /// Returns what counts now, which is a later result if there is one. A later refresh that is still under
    /// way changes nothing yet: it can fail, and the client may call at once what it was just given.
    fn keep(&mut self, refresh: u64, catalog: Catalog) -> Catalog {
        if refresh > self.kept && refresh > self.outdated {
            self.kept = refresh;
            self.catalog = Some(catalog.clone());
            return catalog;
        }
        self.catalog.clone().unwrap_or(catalog)
    }
}

/// A cancellation can arrive while the call is still being prepared on its own thread.
enum Running {
    Preparing { cancelled: bool },
    Sent(Client, String),
}

/// For guests, whose host vouches for them. Files for the Agent go to `files`, or to a temporary directory.
pub fn serve(
    input: impl BufRead,
    output: impl Write + Send + 'static,
    endpoint: Endpoint,
    context: Context,
    timeout: Duration,
    files: Option<PathBuf>,
) {
    run(input, output, endpoint, context, timeout, files, None);
}

/// For agents in other apps of the device, which the user has to allow first.
pub fn serve_paired(
    input: impl BufRead,
    output: impl Write + Send + 'static,
    endpoint: Endpoint,
    context: Context,
    timeout: Duration,
    files: Option<PathBuf>,
    pairing: Pairing,
) {
    run(input, output, endpoint, context, timeout, files, Some(pairing));
}

fn run(
    input: impl BufRead,
    output: impl Write + Send + 'static,
    endpoint: Endpoint,
    context: Context,
    timeout: Duration,
    files: Option<PathBuf>,
    pairing: Option<Pairing>,
) {
    let server = Arc::new(Server {
        output: Mutex::new(Box::new(output)),
        endpoint,
        context,
        timeout,
        files: Files::new(files),
        gate: pairing.map(|pairing| Arc::new(Gate::new(pairing))),
        client: Mutex::default(),
        catalog: RwLock::default(),
        listed: AtomicBool::default(),
        running: Mutex::default(),
        progress: Mutex::default(),
    });
    for line in input.lines() {
        let Ok(line) = line else { break };
        if line.trim().is_empty() {
            continue;
        }
        match serde_json::from_str::<Value>(&line) {
            Ok(message) => server.receive(message),
            Err(_) => server.send(&json!({"jsonrpc": "2.0", "id": null, "error": {"code": -32700, "message": "not valid JSON"}})),
        }
    }
    server.files.end();
}

impl Drop for Server {
    fn drop(&mut self) {
        if let Some(gate) = &self.gate {
            gate.end();
        }
        if let Some(client) = self.client.get_mut().unwrap() {
            client.close();
        }
    }
}

impl Server {
    /// Lines from different threads must not mix.
    fn send(&self, message: &Value) {
        let mut output = self.output.lock().unwrap();
        // The client closed its end, so the input loop is about to finish too.
        let _ = writeln!(output, "{message}").and_then(|()| output.flush());
    }

    fn notify(&self, method: &str, params: Value) {
        self.send(&json!({"jsonrpc": "2.0", "method": method, "params": params}));
    }

    fn receive(self: &Arc<Self>, message: Value) {
        let method = message["method"].as_str().unwrap_or_default().to_owned();
        let Some(id) = message.get("id").cloned() else {
            match (method.as_str(), &self.gate) {
                ("notifications/cancelled", _) => self.cancel(&message["params"]["requestId"]),
                ("notifications/initialized", Some(gate)) => gate.start(self),
                _ => {}
            }
            return;
        };
        if method == "tools/call" {
            self.running
                .lock()
                .unwrap()
                .insert(id.to_string(), Running::Preparing { cancelled: false });
        }
        let received_on = if method == "tools/call" && self.gate.is_some() {
            self.connected()
        } else {
            None
        };
        // Tool calls can take long, and cancellation has to be read meanwhile.
        let server = Arc::clone(self);
        std::thread::spawn(move || {
            let answer = match server.handle(&id, &method, &message["params"], received_on) {
                Ok(result) => json!({"jsonrpc": "2.0", "id": id, "result": result}),
                Err((code, text)) => json!({"jsonrpc": "2.0", "id": id, "error": {"code": code, "message": text}}),
            };
            server.running.lock().unwrap().remove(&id.to_string());
            server.send(&answer);
        });
    }

    fn handle(
        self: &Arc<Self>,
        id: &Value,
        method: &str,
        params: &Value,
        received_on: Option<Client>,
    ) -> Result<Value, (i32, String)> {
        match method {
            "initialize" => {
                let requested = params["protocolVersion"].as_str().unwrap_or_default();
                let version = PROTOCOLS.iter().find(|p| **p == requested).unwrap_or(&PROTOCOLS[0]);
                if let Some(gate) = &self.gate {
                    gate.introduce(&params["clientInfo"]);
                }
                Ok(json!({
                    "protocolVersion": version,
                    "capabilities": {"tools": {"listChanged": true}, "logging": {}},
                    "serverInfo": {"name": "agent-runtime", "version": env!("CARGO_PKG_VERSION")},
                }))
            }
            "ping" | "logging/setLevel" => Ok(json!({})),
            "tools/list" => match &self.gate {
                Some(gate) => Ok(json!({"tools": self.available(gate)})),
                None => Ok(json!({"tools": self.refresh()?.tools})),
            },
            "tools/call" => self.call(id, params, received_on),
            _ => Err((-32601, format!("unknown method {method}"))),
        }
    }

    fn connected(&self) -> Option<Client> {
        self.client.lock().unwrap().clone().filter(Client::is_connected)
    }

    /// The current connection, opened again when the Bridge was restarted.
    fn client(self: &Arc<Self>) -> Result<Client, (i32, String)> {
        let mut slot = self.client.lock().unwrap();
        if let Some(client) = slot.as_ref().filter(|client| client.is_connected()) {
            return Ok(client.clone());
        }
        let unavailable = |error: &dyn std::fmt::Display| (-32000, format!("the Runtime cannot be reached: {error}"));
        if self.gate.is_some() {
            return Err(unavailable(&"the connection was lost"));
        }
        let stream = self.endpoint.connect().map_err(|error| unavailable(&error))?;
        let client = self.handshake(stream).map_err(|error| unavailable(&error))?;
        *slot = Some(client.clone());
        Ok(client)
    }

    /// Continues on a stream on which the agent was allowed.
    fn open(self: &Arc<Self>, stream: Stream) -> Result<(), ConnectError> {
        let client = self.handshake(stream)?;
        *self.client.lock().unwrap() = Some(client);
        Ok(())
    }

    fn handshake(self: &Arc<Self>, stream: Stream) -> Result<Client, ConnectError> {
        let (client, notices) = Client::open(stream, "runtime-mcp")?;
        self.catalog.write().unwrap().discard();
        let server = Arc::downgrade(self);
        let source = client.clone();
        std::thread::spawn(move || {
            for notice in notices {
                let Some(server) = server.upgrade() else { break };
                server.forward(&source, notice);
            }
        });
        Ok(client)
    }

    fn tools_changed(&self) {
        self.catalog.write().unwrap().discard();
        self.announce_tools();
    }

    fn announce_tools(&self) {
        self.notify("notifications/tools/list_changed", json!({}));
    }

    /// The access ended. Without tools to take back, the client need not list them again.
    fn withdraw_tools(&self) {
        self.catalog.write().unwrap().discard();
        if self.listed.swap(false, Ordering::Relaxed) {
            self.announce_tools();
        }
    }

    /// While the Runtime is only unreachable, the tools stay as they were. Agents often read the list
    /// just once per conversation, and the calls explain what is wrong.
    fn available(self: &Arc<Self>, gate: &Arc<Gate>) -> Vec<Value> {
        gate.start(self);
        gate.wait_for_start();
        let known = self.catalog.read().unwrap().catalog.clone();
        let services = self.refresh().ok().or(known.filter(|_| !gate.is_refused()));
        self.listed.store(services.is_some(), Ordering::Relaxed);
        if self.connected().is_some() {
            gate.listed(services.is_some());
        }
        services.map_or_else(|| vec![access::tool()], |catalog| catalog.tools)
    }

    fn forward(&self, client: &Client, notice: Notice) {
        match (notice, &self.gate) {
            (Notice::Disconnected, Some(gate)) => gate.lost(),
            (notice, _) => self.pass_on(client, notice),
        }
    }

    fn pass_on(&self, client: &Client, notice: Notice) {
        match notice {
            Notice::CatalogChanged(_) | Notice::Renewed | Notice::Disconnected => self.tools_changed(),
            Notice::Event(event) => {
                self.notify(
                    "notifications/message",
                    json!({"level": "info", "logger": "agent-runtime/event", "data": event}),
                );
                client.acknowledge(&event);
            }
            Notice::SubscriptionClosed(notice) => {
                self.notify(
                    "notifications/message",
                    json!({"level": "notice", "logger": "agent-runtime/subscriptionClosed", "data": notice}),
                );
            }
            Notice::Progress(progress) => {
                let token = progress
                    .get("requestId")
                    .and_then(Value::as_str)
                    .and_then(|id| self.progress.lock().unwrap().get(id).cloned());
                if let Some(token) = token {
                    let message = progress["payload"]["data"].to_string();
                    self.notify(
                        "notifications/progress",
                        json!({"progressToken": token, "progress": progress["sequence"], "message": message}),
                    );
                }
            }
        }
    }

    /// Reads the catalog service by service, because all schemas together can exceed one message.
    fn refresh(self: &Arc<Self>) -> Result<Catalog, (i32, String)> {
        let client = self.client()?;
        let refresh = self.catalog.write().unwrap().begin();
        let list = |fields: Value| {
            let response = client.discover(fields, LIST_TIMEOUT);
            match response.result().and_then(|result| result["services"].as_array()) {
                Some(services) => Ok(services.clone()),
                None => Err((
                    -32000,
                    format!("discovery failed: {}", response.error_code().unwrap_or("invalid answer")),
                )),
            }
        };
        let mut services = Vec::new();
        for service in list(json!({"detail": "summary"}))? {
            services.extend(list(
                json!({"detail": "full", "filter": {"serviceId": service["serviceId"]}}),
            )?);
        }
        let catalog = Catalog::from_services(&services);
        Ok(self.catalog.write().unwrap().keep(refresh, catalog))
    }

    fn target(self: &Arc<Self>, name: &str) -> Result<Target, (i32, String)> {
        // Reconnecting also drops a catalog that belongs to the previous connection.
        self.client()?;
        let cached = self.catalog.read().unwrap().catalog.clone();
        let catalog = match cached {
            Some(catalog) => catalog,
            None => self.refresh()?,
        };
        catalog
            .targets
            .get(name)
            .cloned()
            .ok_or_else(|| (-32602, format!("unknown tool {name}, list the tools again")))
    }

    fn call(self: &Arc<Self>, id: &Value, params: &Value, received_on: Option<Client>) -> Result<Value, (i32, String)> {
        let client = if let Some(gate) = &self.gate {
            gate.start(self);
            if params["name"] == access::TOOL {
                return Ok(gate.call(&params["arguments"]));
            }
            let Some(client) = received_on.filter(Client::is_connected) else {
                return Ok(gate.refusal());
            };
            client
        } else {
            self.client()?
        };
        let target = self.target(params["name"].as_str().unwrap_or_default())?;
        let key = target.keyed.then(|| {
            params["_meta"][KEY_META]
                .as_str()
                .map_or_else(runtime_client::new_id, str::to_owned)
        });
        let until = Instant::now() + self.timeout;
        let mut data = match &params["arguments"] {
            Value::Null => json!({}),
            arguments => arguments.clone(),
        };
        let files = match self.files.send(&client, &target.files, &mut data, until) {
            Ok(files) => files,
            Err((code, reason)) => {
                let response = Response::not_started(&runtime_client::new_id(), code, &reason);
                return Ok(tools::result(&response, key.as_deref()));
            }
        };
        let pending = client.call(Call {
            service: target.service,
            capability: target.capability,
            version: target.version,
            data,
            context: self.context.clone(),
            idempotency_key: key.clone(),
            files,
            timeout: until.saturating_duration_since(Instant::now()),
        });
        let request_id = pending.request_id.clone();
        let before = self
            .running
            .lock()
            .unwrap()
            .insert(id.to_string(), Running::Sent(client.clone(), request_id.clone()));
        if matches!(before, Some(Running::Preparing { cancelled: true })) {
            client.cancel(&request_id, &self.context, LIST_TIMEOUT);
        }
        if let Some(token) = params["_meta"].get("progressToken") {
            self.progress.lock().unwrap().insert(request_id.clone(), token.clone());
        }
        let mut response = pending.wait();
        self.progress.lock().unwrap().remove(&request_id);
        self.files.receive(&client, &mut response.body, until);
        Ok(tools::result(&response, key.as_deref()))
    }

    fn cancel(self: &Arc<Self>, id: &Value) {
        match self.running.lock().unwrap().get_mut(&id.to_string()) {
            Some(Running::Preparing { cancelled }) => *cancelled = true,
            Some(Running::Sent(client, request_id)) => {
                let (server, client, request_id) = (Arc::clone(self), client.clone(), request_id.clone());
                std::thread::spawn(move || client.cancel(&request_id, &server.context, LIST_TIMEOUT));
            }
            None => {}
        }
    }
}
