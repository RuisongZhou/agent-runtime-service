//! Connects the clients inside a guest to the RuntimeService on the host.
//!
//! The Bridge keeps one upstream connection, shares it between local clients, reconnects when it
//! breaks and forwards calls, answers, events and catalog notices. It registers nothing, decides
//! nothing about permissions and never repeats a request. Its state can be rebuilt at any time:
//! which local client waits for which answer, and which one owns which subscription.

mod identity;
mod packet;

use std::collections::HashMap;
use std::io;
use std::sync::atomic::{AtomicU64, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::time::{Duration, Instant};

use runtime_client::envelope::{PROTOCOL_VERSION, Response, code, protocol_problem};
use runtime_client::frame::{self, Encoded, Encoding, Frame};
use runtime_client::outbox::Outbox;
use runtime_client::{Link, Listener, Stream};
use serde_json::{Map, Value, json};

use packet::Packet;

pub use identity::{PairedLink, Refusal};

#[derive(Debug, Clone)]
pub struct Config {
    pub min_backoff: Duration,
    pub max_backoff: Duration,
    /// How long a new local client waits for the first upstream connection.
    pub connect_wait: Duration,
    /// How often the Bridge asks for a sign of life, which also tells the Runtime that this machine is online.
    pub heartbeat: Duration,
    /// Several heartbeats were not answered within this time, so the connection is dead.
    pub silence: Duration,
    /// A timer that is late by this much means that the machine was asleep.
    pub nap: Duration,
    /// How long the Runtime may take to answer after that. It has usually closed the connection.
    pub wake: Duration,
    /// How long a new local client may take to introduce itself.
    pub handshake: Duration,
    /// Frames that may wait for a peer that does not read.
    pub queue: usize,
    pub max_clients: usize,
}

impl Default for Config {
    fn default() -> Self {
        Self {
            min_backoff: Duration::from_millis(100),
            // An attempt costs one local socket, so a returning host is found quickly.
            max_backoff: Duration::from_secs(1),
            connect_wait: Duration::from_secs(3),
            heartbeat: Duration::from_secs(5),
            silence: Duration::from_secs(15),
            nap: Duration::from_secs(2),
            wake: Duration::from_secs(2),
            handshake: Duration::from_secs(10),
            queue: 256,
            max_clients: 64,
        }
    }
}

type ClientId = u64;

struct Outgoing {
    frame: Encoded,
    /// Set for requests, to record that writing has started.
    request_id: Option<String>,
}

struct Upstream {
    outbox: Arc<Outbox<Outgoing>>,
    encoding: Encoding,
    welcome: Map<String, Value>,
    since: Instant,
}

struct LocalClient {
    outbox: Arc<Outbox<Encoded>>,
    encoding: Encoding,
    stream: Stream,
}

struct Route {
    client: ClientId,
    /// False while the request is certain not to have left the guest.
    sent: bool,
}

#[derive(Default)]
struct State {
    upstream: Option<Upstream>,
    /// Set while the Runtime can be reached, but does not serve this machine.
    refusal: Option<Refusal>,
    clients: HashMap<ClientId, LocalClient>,
    requests: HashMap<String, Route>,
    subscriptions: HashMap<(String, String), ClientId>,
}

pub struct Bridge {
    config: Config,
    state: Mutex<State>,
    connected: Condvar,
    next_client: AtomicU64,
}

impl Bridge {
    pub fn new(config: Config) -> Arc<Self> {
        Arc::new(Self {
            config,
            state: Mutex::default(),
            connected: Condvar::new(),
            next_client: AtomicU64::new(1),
        })
    }

    /// Keeps the upstream connection alive. Never returns.
    pub fn run_upstream(&self, mut link: impl Link) -> ! {
        let mut failures = 0u32;
        let mut reported = String::new();
        loop {
            let delay = match link.open().and_then(|stream| self.serve_upstream(stream)) {
                Ok(()) => {
                    failures = 0;
                    reported.clear();
                    self.backoff(failures)
                }
                Err(error) => {
                    // A new problem is worth a line, the retries are not.
                    let message = error.to_string();
                    if message != reported {
                        log(&format!("cannot use the Runtime: {message}"));
                        reported = message;
                    }
                    failures += 1;
                    let refusal = error.get_ref().and_then(|error| error.downcast_ref::<Refusal>());
                    self.state.lock().unwrap().refusal = refusal.cloned();
                    self.connected.notify_all();
                    refusal
                        .map_or(Duration::ZERO, |refusal| refusal.retry)
                        .max(self.backoff(failures))
                }
            };
            std::thread::sleep(delay);
        }
    }

    fn backoff(&self, failures: u32) -> Duration {
        let delay = self
            .config
            .min_backoff
            .saturating_mul(1 << failures.min(10))
            .min(self.config.max_backoff);
        // Up to a quarter less, so several guests do not retry in step.
        let jitter = u32::from_str_radix(&runtime_client::new_id()[..4], 16).unwrap_or(0) % 256;
        delay - delay * jitter / 1024
    }

    /// Handles one upstream connection. Fails only when the handshake did not complete.
    fn serve_upstream(&self, mut stream: Stream) -> io::Result<()> {
        stream.set_read_timeout(self.config.silence)?;
        frame::hello("guest-bridge").write(&mut stream)?;
        let mut welcome = loop {
            let answer = Frame::read(&mut stream)?.ok_or(io::ErrorKind::UnexpectedEof)?;
            match answer.kind.as_str() {
                frame::WELCOME => break answer.body,
                frame::GOODBYE => return Err(io::Error::other(answer.text("reason").unwrap_or("refused").to_owned())),
                _ => {}
            }
        };
        log(&format!(
            "connected to Runtime {}",
            welcome.get("instanceId").and_then(Value::as_str).unwrap_or("?")
        ));

        let outbox = Arc::new(Outbox::new(self.config.queue));
        let mut output = stream.try_clone()?;
        let closer = stream.try_clone()?;
        let watched = stream.try_clone()?;
        let heard = Mutex::new(Instant::now());
        std::thread::scope(|scope| {
            let (heard, alive) = (&heard, Arc::clone(&outbox));
            scope.spawn(move || {
                if !self.keep_alive(&alive, heard) {
                    watched.shutdown();
                }
            });
            let queue = Arc::clone(&outbox);
            scope.spawn(move || {
                self.write_upstream(&queue, &mut output);
                closer.shutdown();
            });
            let encoding = Encoding::take_chosen(&mut welcome);
            self.upstream_opened(welcome, encoding, &outbox);
            let reason = loop {
                let next = Packet::read(&mut stream);
                *heard.lock().unwrap() = Instant::now();
                match next {
                    Ok(Some(packet)) if packet.frame.kind == frame::GOODBYE => {
                        break packet.frame.text("reason").unwrap_or("goodbye").to_owned();
                    }
                    Ok(Some(packet)) => self.handle_upstream(packet, &outbox),
                    Ok(None) => break "the stream ended".to_owned(),
                    Err(error) => break error.to_string(),
                }
            };
            log(&format!("disconnected: {reason}"));
            stream.shutdown();
            self.upstream_lost(&outbox);
        });
        Ok(())
    }

    /// Sends heartbeats until the connection ends. Returns false when it has to be given up.
    ///
    /// A machine that is suspended does nothing at all, so the Runtime notices that it is offline. The machine itself
    /// notices afterwards, by the clock, and does not wait for the next heartbeat to find out what became of the
    /// connection.
    fn keep_alive(&self, outbox: &Outbox<Outgoing>, heard: &Mutex<Instant>) -> bool {
        let tick = self.config.heartbeat.min(Duration::from_secs(1));
        let (mut before, mut sent) = (Instant::now(), Instant::now());
        while !outbox.wait_closed(tick) {
            let slept = before.elapsed().checked_sub(tick + self.config.nap).is_some();
            if slept {
                log(&format!("this machine was asleep for {} s", before.elapsed().as_secs()));
                // What arrived before the machine slept is read first. It must not pass for an answer.
                outbox.wait_closed(Duration::from_millis(100));
            }
            if slept || sent.elapsed() >= self.config.heartbeat {
                sent = Instant::now();
                let _ = outbox.push_urgent(Outgoing {
                    frame: Frame::new(frame::PING, json!({})).encode(),
                    request_id: None,
                });
            }
            if slept && !outbox.wait_closed(self.config.wake) && *heard.lock().unwrap() < sent {
                log("the Runtime does not answer any more");
                return false;
            }
            before = Instant::now();
        }
        true
    }

    fn write_upstream(&self, outbox: &Outbox<Outgoing>, output: &mut Stream) {
        while let Some(item) = outbox.pop() {
            if let Some(id) = &item.request_id
                && let Some(route) = self.state.lock().unwrap().requests.get_mut(id)
            {
                route.sent = true;
            }
            if item.frame.write(output).is_err() {
                outbox.close();
                return;
            }
        }
    }

    fn upstream_opened(&self, welcome: Map<String, Value>, encoding: Encoding, outbox: &Arc<Outbox<Outgoing>>) {
        let mut state = self.state.lock().unwrap();
        let notify = |client| deliver(client, welcome_frame(welcome.clone(), client.encoding));
        state.clients.values().for_each(notify);
        state.upstream = Some(Upstream {
            outbox: Arc::clone(outbox),
            encoding,
            welcome,
            since: Instant::now(),
        });
        state.refusal = None;
        self.connected.notify_all();
    }

    /// Settles everything that depended on the connection. Nothing is sent again later.
    fn upstream_lost(&self, outbox: &Outbox<Outgoing>) {
        let mut state = self.state.lock().unwrap();
        state.upstream = None;
        outbox.abort();
        let requests: Vec<_> = state.requests.drain().collect();
        for (id, route) in requests {
            let response = if route.sent {
                Response::unknown(&id, code::CONNECTION_LOST, "the connection to the host was lost")
            } else {
                Response::not_started(
                    &id,
                    code::CONNECTION_LOST,
                    "the connection to the host was lost before the request was sent",
                )
            };
            if let Some(client) = state.clients.get(&route.client) {
                deliver(client, response_frame(response));
            }
        }
        let subscriptions: Vec<_> = state.subscriptions.drain().collect();
        for ((service, subscription), id) in subscriptions {
            if let Some(client) = state.clients.get(&id) {
                let body = json!({"serviceId": service, "subscriptionId": subscription, "reason": code::CONNECTION_LOST});
                deliver(client, Frame::new(frame::SUBSCRIPTION_CLOSED, body).encode());
            }
        }
    }

    fn handle_upstream(&self, packet: Packet, outbox: &Outbox<Outgoing>) {
        let mut state = self.state.lock().unwrap();
        let frame = &packet.frame;
        match frame.kind.as_str() {
            frame::PING => {
                let _ = outbox.push_urgent(Outgoing {
                    frame: Frame::new(frame::PONG, json!({})).encode(),
                    request_id: None,
                });
                // Local clients follow the host clock as well.
                if let (Some(upstream), Some(time)) = (&mut state.upstream, frame.body.get("time")) {
                    upstream.welcome.insert("time".to_owned(), time.clone());
                    upstream.since = Instant::now();
                    let notice = frame.encode();
                    state.clients.values().for_each(|client| deliver(client, notice.clone()));
                }
            }
            frame::RESPONSE => {
                let Some(route) = frame.text("requestId").and_then(|id| state.requests.remove(id)) else {
                    return;
                };
                let subscription = frame
                    .body
                    .get("subscriptionRef")
                    .and_then(Value::as_object)
                    .and_then(subscription_key);
                match state.clients.get(&route.client) {
                    Some(client) => {
                        deliver(client, packet.encode_as(client.encoding));
                        if let Some(key) = subscription {
                            state.subscriptions.insert(key, route.client);
                        }
                    }
                    // The client left while subscribing.
                    None => subscription.into_iter().for_each(|key| drop_subscription(outbox, &key)),
                }
            }
            frame::PROGRESS => {
                let client = frame
                    .text("requestId")
                    .and_then(|id| state.requests.get(id))
                    .map(|route| route.client);
                if let Some(client) = client.and_then(|id| state.clients.get(&id)) {
                    deliver(client, packet.encode_as(client.encoding));
                }
            }
            frame::EVENT | frame::SUBSCRIPTION_CLOSED => {
                let Some(key) = subscription_key(&frame.body) else { return };
                let owner = state.subscriptions.get(&key).copied();
                if frame.kind == frame::SUBSCRIPTION_CLOSED {
                    state.subscriptions.remove(&key);
                }
                if let Some(client) = owner.and_then(|id| state.clients.get(&id)) {
                    deliver(client, packet.encode_as(client.encoding));
                }
            }
            frame::CATALOG_CHANGED => {
                if let Some(upstream) = &mut state.upstream
                    && let Some(revision) = frame.body.get("catalogRevision")
                {
                    upstream.welcome.insert("catalogRevision".to_owned(), revision.clone());
                }
                let notice = frame.encode();
                state.clients.values().for_each(|client| deliver(client, notice.clone()));
            }
            _ => {}
        }
    }

    /// Accepts local clients. Never returns.
    pub fn run_local(self: &Arc<Self>, listener: &Listener) -> ! {
        loop {
            let stream = match listener.accept() {
                Ok((stream, _)) => stream,
                // Descriptors can run out for a while. Local clients must not be able to stop the Bridge.
                Err(error) => {
                    log(&format!("cannot accept a local client: {error}"));
                    std::thread::sleep(self.config.max_backoff);
                    continue;
                }
            };
            let bridge = Arc::clone(self);
            std::thread::spawn(move || {
                // A broken local client only affects itself.
                if let Err(error) = bridge.serve(stream) {
                    log(&format!("local client ended: {error}"));
                }
            });
        }
    }

    /// Serves one local client until it disconnects.
    pub fn serve(&self, mut stream: Stream) -> io::Result<()> {
        // A client that stops reading must not hold its writer thread forever.
        stream.set_write_timeout(Duration::from_secs(10))?;
        stream.set_read_timeout(self.config.handshake)?;
        let hello = Frame::read(&mut stream)?.ok_or(io::ErrorKind::UnexpectedEof)?;
        let encoding = Encoding::offered(&hello.body);
        let problem = match hello.kind.as_str() {
            frame::HELLO => protocol_problem(hello.body.get("protocolVersions")),
            _ => Some(code::UNSUPPORTED_PROTOCOL),
        };
        if let Some(code) = problem {
            let reason = format!("expected hello with protocol version {PROTOCOL_VERSION}");
            return Frame::new(frame::GOODBYE, json!({"code": code, "reason": reason})).write(&mut stream);
        }
        stream.set_read_timeout(Duration::ZERO)?;
        let id = self.next_client.fetch_add(1, Ordering::Relaxed);
        let outbox = Arc::new(Outbox::new(self.config.queue));
        if let Err((code, reason)) = self.admit(id, &stream, encoding, &outbox)? {
            let body = json!({"code": code, "reason": reason});
            return Frame::new(frame::GOODBYE, body).write(&mut stream);
        }
        let mut output = stream.try_clone()?;
        let closer = stream.try_clone()?;
        let queue = Arc::clone(&outbox);
        std::thread::spawn(move || {
            queue.drain_to(&mut output);
            closer.shutdown();
        });
        let result = loop {
            match Packet::read(&mut stream) {
                Ok(Some(packet)) => self.handle_client(id, packet),
                Ok(None) => break Ok(()),
                Err(error) => break Err(error),
            }
        };
        self.client_left(id);
        outbox.close();
        result
    }

    /// Registers the client together with its welcome, so it sees every later change exactly once.
    fn admit(
        &self,
        id: ClientId,
        stream: &Stream,
        encoding: Encoding,
        outbox: &Arc<Outbox<Encoded>>,
    ) -> io::Result<Result<(), (&'static str, String)>> {
        let stream = stream.try_clone()?;
        let (mut state, _) = self
            .connected
            .wait_timeout_while(self.state.lock().unwrap(), self.config.connect_wait, |state| {
                state.upstream.is_none() && state.refusal.is_none()
            })
            .unwrap();
        if state.clients.len() >= self.config.max_clients {
            return Ok(Err((code::CONNECTION_LOST, "too many local clients".to_owned())));
        }
        let Some(upstream) = &state.upstream else {
            let unreachable = || (code::CONNECTION_LOST, "the host cannot be reached".to_owned());
            let refused = state.refusal.as_ref().map(|refusal| (refusal.code, refusal.reason.clone()));
            return Ok(Err(refused.unwrap_or_else(unreachable)));
        };
        let mut welcome = upstream.welcome.clone();
        // The time in the welcome is as old as the upstream connection.
        welcome.insert("time".to_owned(), json!(host_time(&upstream.welcome, upstream.since)));
        let client = LocalClient {
            outbox: Arc::clone(outbox),
            encoding,
            stream,
        };
        deliver(&client, welcome_frame(welcome, encoding));
        state.clients.insert(id, client);
        Ok(Ok(()))
    }

    fn handle_client(&self, id: ClientId, packet: Packet) {
        let mut state = self.state.lock().unwrap();
        let Some(client) = state.clients.get(&id) else { return };
        let encoding = state.upstream.as_ref().map_or(Encoding::Json, |upstream| upstream.encoding);
        let packet = packet.readable_in(encoding);
        let frame = &packet.frame;
        match frame.kind.as_str() {
            frame::DISCOVER | frame::CALL | frame::GET_HEALTH | frame::CANCEL | frame::READ_FILE | frame::WRITE_FILE => {
                let Some(request_id) = frame.text("requestId").map(str::to_owned) else {
                    return deliver(
                        client,
                        response_frame(Response::not_started("", code::INVALID_REQUEST, "requestId is missing")),
                    );
                };
                let refusal = if !is_valid_id(&request_id) {
                    Some((code::INVALID_REQUEST, "requestId is invalid"))
                } else if !frame.is_shallow() {
                    Some((code::INVALID_REQUEST, "the request is nested too deeply"))
                } else if state.requests.contains_key(&request_id) {
                    Some((code::INVALID_REQUEST, "requestId is already in use"))
                } else if let Some(upstream) = &state.upstream {
                    let cancel = frame.kind == frame::CANCEL;
                    let parts = matches!(frame.kind.as_str(), frame::READ_FILE | frame::WRITE_FILE);
                    let item = Outgoing {
                        frame: packet.encode_as(encoding),
                        request_id: Some(request_id.clone()),
                    };
                    if parts && [client.encoding, encoding].contains(&Encoding::Json) {
                        Some((code::INVALID_REQUEST, "parts of files need the protobuf encoding"))
                    } else if !item.frame.fits() {
                        // The Runtime would end the connection of every client.
                        Some((code::INVALID_REQUEST, "the request is too large"))
                    } else {
                        let queued = match cancel {
                            true => upstream.outbox.push_reserved(item),
                            false => upstream.outbox.push(item),
                        };
                        queued
                            .err()
                            .map(|_| (code::RESOURCE_EXHAUSTED, "too many requests are waiting for the host"))
                    }
                } else {
                    Some((code::CONNECTION_LOST, "the host cannot be reached"))
                };
                match refusal {
                    // The writer needs the same lock before it can mark or send the request.
                    None => drop(state.requests.insert(request_id, Route { client: id, sent: false })),
                    Some((code, message)) => deliver(client, response_frame(Response::not_started(&request_id, code, message))),
                }
            }
            frame::ACK_EVENTS | frame::DROP_SUBSCRIPTION => {
                let owned = subscription_key(&frame.body).filter(|key| state.subscriptions.get(key) == Some(&id));
                if let (Some(key), Some(upstream)) = (owned, &state.upstream) {
                    let dropped = frame.kind == frame::DROP_SUBSCRIPTION;
                    let _ = upstream.outbox.push_urgent(Outgoing {
                        frame: packet.encode_as(encoding),
                        request_id: None,
                    });
                    if dropped {
                        state.subscriptions.remove(&key);
                    }
                }
            }
            frame::PING => deliver(client, Frame::new(frame::PONG, json!({})).encode()),
            _ => {}
        }
    }

    /// Calls of the client run on. Their answers have nowhere to go, its subscriptions are dropped.
    fn client_left(&self, id: ClientId) {
        let mut state = self.state.lock().unwrap();
        state.clients.remove(&id);
        let orphaned: Vec<_> = state
            .subscriptions
            .iter()
            .filter(|(_, owner)| **owner == id)
            .map(|(key, _)| key.clone())
            .collect();
        for key in orphaned {
            state.subscriptions.remove(&key);
            if let Some(upstream) = &state.upstream {
                drop_subscription(&upstream.outbox, &key);
            }
        }
    }
}

/// The rule of the Runtime. It cannot answer a request whose ID it does not accept.
fn is_valid_id(id: &str) -> bool {
    (1..=128).contains(&id.len()) && id.bytes().all(|b| b.is_ascii_alphanumeric() || b"_.:@/-".contains(&b))
}

fn welcome_frame(mut body: Map<String, Value>, encoding: Encoding) -> Encoded {
    encoding.choose(&mut body);
    Frame::from((frame::WELCOME, body)).encode()
}

fn response_frame(response: Response) -> Encoded {
    Frame::from((frame::RESPONSE, response.body)).encode()
}

/// Queues without blocking. A client that lets its queue fill up is disconnected.
fn deliver(client: &LocalClient, frame: Encoded) {
    if client.outbox.push(frame).is_err() {
        client.outbox.abort();
        client.stream.shutdown();
    }
}

fn drop_subscription(outbox: &Outbox<Outgoing>, (service, subscription): &(String, String)) {
    let body = json!({"serviceId": service, "subscriptionId": subscription});
    // When the queue is full the Runtime ends the subscription itself, because nobody acknowledges.
    let _ = outbox.push_urgent(Outgoing {
        frame: Frame::new(frame::DROP_SUBSCRIPTION, body).encode(),
        request_id: None,
    });
}

fn subscription_key(body: &Map<String, Value>) -> Option<(String, String)> {
    let text = |key| body.get(key).and_then(Value::as_str).map(str::to_owned);
    Some((text("serviceId")?, text("subscriptionId")?))
}

fn host_time(welcome: &Map<String, Value>, since: Instant) -> String {
    let original = welcome.get("time").and_then(Value::as_str).unwrap_or_default();
    runtime_client::clock::advance(original, since.elapsed()).unwrap_or_else(|| original.to_owned())
}

pub fn log(message: &str) {
    eprintln!("guest-bridge: {message}");
}
