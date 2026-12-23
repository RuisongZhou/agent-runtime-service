//! MCP server over newline-delimited JSON streams. Every capability in the catalog is a tool, so a new Service shows up
//! without rebuilding or restarting this adapter.

mod tools;

use std::collections::HashMap;
use std::io::{BufRead, Write};
use std::sync::{Arc, Mutex, RwLock};
use std::time::Duration;

use runtime_client::{Call, Client, Context, Endpoint, Notice};
use serde_json::{Value, json};
use tools::{Catalog, KEY_META, Target};

const PROTOCOLS: [&str; 3] = ["2025-06-18", "2025-03-26", "2024-11-05"];
const LIST_TIMEOUT: Duration = Duration::from_secs(10);

struct Server {
    output: Mutex<Box<dyn Write + Send>>,
    endpoint: Endpoint,
    context: Context,
    timeout: Duration,
    client: Mutex<Option<Client>>,
    catalog: RwLock<Option<Catalog>>,
    /// Tool calls by JSON-RPC ID, for cancellation.
    running: Mutex<HashMap<String, Running>>,
    /// Progress tokens by request ID.
    progress: Mutex<HashMap<String, Value>>,
}

/// A cancellation can arrive while the call is still being prepared on its own thread.
enum Running {
    Preparing { cancelled: bool },
    Sent(Client, String),
}

pub fn serve(input: impl BufRead, output: impl Write + Send + 'static, endpoint: Endpoint, context: Context, timeout: Duration) {
    let server = Arc::new(Server {
        output: Mutex::new(Box::new(output)),
        endpoint,
        context,
        timeout,
        client: Mutex::default(),
        catalog: RwLock::default(),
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
}

impl Drop for Server {
    fn drop(&mut self) {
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
            if method == "notifications/cancelled" {
                self.cancel(&message["params"]["requestId"]);
            }
            return;
        };
        if method == "tools/call" {
            self.running
                .lock()
                .unwrap()
                .insert(id.to_string(), Running::Preparing { cancelled: false });
        }
        // Tool calls can take long, and cancellation has to be read meanwhile.
        let server = Arc::clone(self);
        std::thread::spawn(move || {
            let answer = match server.handle(&id, &method, &message["params"]) {
                Ok(result) => json!({"jsonrpc": "2.0", "id": id, "result": result}),
                Err((code, text)) => json!({"jsonrpc": "2.0", "id": id, "error": {"code": code, "message": text}}),
            };
            server.running.lock().unwrap().remove(&id.to_string());
            server.send(&answer);
        });
    }

    fn handle(self: &Arc<Self>, id: &Value, method: &str, params: &Value) -> Result<Value, (i32, String)> {
        match method {
            "initialize" => {
                let requested = params["protocolVersion"].as_str().unwrap_or_default();
                let version = PROTOCOLS.iter().find(|p| **p == requested).unwrap_or(&PROTOCOLS[0]);
                Ok(json!({
                    "protocolVersion": version,
                    "capabilities": {"tools": {"listChanged": true}, "logging": {}},
                    "serverInfo": {"name": "agent-runtime", "version": env!("CARGO_PKG_VERSION")},
                }))
            }
            "ping" | "logging/setLevel" => Ok(json!({})),
            "tools/list" => Ok(json!({"tools": self.refresh()?.tools})),
            "tools/call" => self.call(id, params),
            _ => Err((-32601, format!("unknown method {method}"))),
        }
    }

    /// The current connection, opened again when the Bridge was restarted.
    fn client(self: &Arc<Self>) -> Result<Client, (i32, String)> {
        let mut slot = self.client.lock().unwrap();
        if let Some(client) = slot.as_ref().filter(|client| client.is_connected()) {
            return Ok(client.clone());
        }
        let unavailable = |error: &dyn std::fmt::Display| (-32000, format!("the Runtime cannot be reached: {error}"));
        let stream = self.endpoint.connect().map_err(|error| unavailable(&error))?;
        let (client, notices) = Client::open(stream, "runtime-mcp").map_err(|error| unavailable(&error))?;
        *slot = Some(client.clone());
        self.catalog.write().unwrap().take();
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

    fn forward(&self, client: &Client, notice: Notice) {
        match notice {
            Notice::CatalogChanged(_) | Notice::Renewed | Notice::Disconnected => {
                self.catalog.write().unwrap().take();
                self.notify("notifications/tools/list_changed", json!({}));
            }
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
        *self.catalog.write().unwrap() = Some(catalog.clone());
        Ok(catalog)
    }

    fn target(self: &Arc<Self>, name: &str) -> Result<Target, (i32, String)> {
        // Reconnecting also drops a catalog that belongs to the previous connection.
        self.client()?;
        let cached = self.catalog.read().unwrap().clone();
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

    fn call(self: &Arc<Self>, id: &Value, params: &Value) -> Result<Value, (i32, String)> {
        let target = self.target(params["name"].as_str().unwrap_or_default())?;
        let client = self.client()?;
        let key = target.keyed.then(|| {
            params["_meta"][KEY_META]
                .as_str()
                .map_or_else(runtime_client::new_id, str::to_owned)
        });
        let arguments = &params["arguments"];
        let pending = client.call(Call {
            service: target.service,
            capability: target.capability,
            version: target.version,
            data: if arguments.is_null() { json!({}) } else { arguments.clone() },
            context: self.context.clone(),
            idempotency_key: key.clone(),
            timeout: self.timeout,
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
        let response = pending.wait();
        self.progress.lock().unwrap().remove(&request_id);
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
