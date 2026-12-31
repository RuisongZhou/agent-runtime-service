//! One connection to the Runtime, directly or through the Guest Bridge.

use std::collections::HashMap;
use std::io;
use std::sync::mpsc::{Receiver, RecvTimeoutError, Sender, channel};
use std::sync::{Arc, Mutex, RwLock};
use std::time::Duration;

use serde_json::{Map, Value, json};

use crate::clock::HostClock;
use crate::content::Content;
use crate::envelope::{self, Context, Response, code};
use crate::frame::{self, Encoded, Encoding, Frame, Packet};
use crate::outbox::Outbox;
use crate::transport::Stream;

/// The Runtime answers at the deadline. Waiting a little longer only covers a lost answer.
const ANSWER_GRACE: Duration = Duration::from_secs(2);
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(15);

#[derive(Debug)]
pub enum ConnectError {
    Io(io::Error),
    /// The Runtime or the Bridge refused, with an error code when it gave one.
    Refused {
        code: Option<String>,
        reason: String,
    },
}

impl std::fmt::Display for ConnectError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::Io(error) => write!(f, "{error}"),
            Self::Refused { code, reason } => write!(f, "refused ({}): {reason}", code.as_deref().unwrap_or("no code")),
        }
    }
}

impl std::error::Error for ConnectError {}

impl From<io::Error> for ConnectError {
    fn from(error: io::Error) -> Self {
        Self::Io(error)
    }
}

/// Everything that arrives without being an answer.
#[derive(Debug, Clone, PartialEq)]
pub enum Notice {
    Progress(Map<String, Value>),
    /// Acknowledge with [`Client::acknowledge`] after handling it.
    Event(Map<String, Value>),
    SubscriptionClosed(Map<String, Value>),
    /// Cached capabilities and schemas are outdated.
    CatalogChanged(String),
    /// The Bridge reached a Runtime again. Everything cached or subscribed before is void.
    Renewed,
    Disconnected,
}

/// Parameters of a call.
#[derive(Debug, Clone)]
pub struct Call {
    pub service: String,
    pub capability: String,
    pub version: String,
    pub data: Value,
    pub context: Context,
    /// Required for `safe` capabilities. Store it before the first attempt.
    pub idempotency_key: Option<String>,
    /// Files for the parameters marked with `x-file`, from [`Client::upload`].
    pub files: Vec<Upload>,
    pub timeout: Duration,
}

/// A file that was uploaded and serves one call.
#[derive(Debug, Clone)]
pub struct Upload {
    pub file_id: String,
    /// The parameter refers to the file by this name.
    pub name: String,
    pub size: u64,
    pub mime_type: Option<String>,
}

struct Shared {
    outbox: Outbox<Encoded>,
    waiting: Mutex<Waiting>,
    welcome: RwLock<(Map<String, Value>, HostClock)>,
    encoding: Encoding,
    stream: Stream,
}

struct Waiting {
    answers: HashMap<String, Sender<Response>>,
    connected: bool,
}

#[derive(Clone)]
pub struct Client(Arc<Shared>);

/// A request under way.
pub struct Pending {
    pub request_id: String,
    timeout: Duration,
    answer: Receiver<Response>,
    shared: Arc<Shared>,
}

impl Pending {
    /// Always returns. Without an answer the result is unknown and is not retried here.
    pub fn wait(self) -> Response {
        let result = self.answer.recv_timeout(self.timeout + ANSWER_GRACE);
        self.shared.waiting.lock().unwrap().answers.remove(&self.request_id);
        match result {
            Ok(response) => response,
            Err(RecvTimeoutError::Timeout) => {
                Response::unknown(&self.request_id, code::DEADLINE_EXCEEDED, "no answer from the Runtime")
            }
            Err(RecvTimeoutError::Disconnected) => Response::unknown(
                &self.request_id,
                code::CONNECTION_LOST,
                "the connection was lost before an answer arrived",
            ),
        }
    }
}

impl Client {
    /// Performs the handshake and starts the reader and writer threads.
    pub fn open(mut stream: Stream, name: &str) -> Result<(Self, Receiver<Notice>), ConnectError> {
        stream.set_read_timeout(HANDSHAKE_TIMEOUT)?;
        frame::hello(name).write(&mut stream)?;
        let mut welcome = loop {
            let Some(answer) = Frame::read(&mut stream)? else {
                return Err(io::Error::from(io::ErrorKind::UnexpectedEof).into());
            };
            match answer.kind.as_str() {
                frame::WELCOME => break answer.body,
                frame::GOODBYE => {
                    return Err(ConnectError::Refused {
                        code: answer.text("code").map(str::to_owned),
                        reason: answer.text("reason").unwrap_or_default().to_owned(),
                    });
                }
                _ => {}
            }
        };
        let clock = clock_of(&welcome).ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "welcome has no valid time"))?;
        stream.set_read_timeout(Duration::ZERO)?;
        let encoding = Encoding::take_chosen(&mut welcome);

        let shared = Arc::new(Shared {
            outbox: Outbox::new(256),
            waiting: Mutex::new(Waiting {
                answers: HashMap::new(),
                connected: true,
            }),
            welcome: RwLock::new((welcome, clock)),
            encoding,
            stream: stream.try_clone()?,
        });
        let (notices, receiver) = channel();
        let mut output = stream.try_clone()?;
        let writer = Arc::clone(&shared);
        std::thread::spawn(move || {
            writer.outbox.drain_to(&mut output);
            writer.stream.shutdown();
        });
        let reader = Arc::clone(&shared);
        std::thread::spawn(move || {
            // An unreadable stream and a closed one mean the same: this connection is over.
            while let Ok(Some(packet)) = Packet::read(&mut stream) {
                match packet {
                    Packet::Whole(content) => {
                        let mut frame = Frame::parse(&content);
                        let part = frame.part.take().map(Content::from);
                        reader.receive(frame, part, &notices);
                    }
                    Packet::Split { frame, part, .. } => reader.receive(frame, Some(part), &notices),
                }
            }
            reader.disconnected(&notices);
        });
        Ok((Self(shared), receiver))
    }

    /// Fields of the latest welcome: `instanceId`, `buildId`, `catalogRevision` and limits.
    pub fn welcome(&self) -> Map<String, Value> {
        self.0.welcome.read().unwrap().0.clone()
    }

    pub fn is_connected(&self) -> bool {
        self.0.waiting.lock().unwrap().connected
    }

    /// `fields` are `filter`, `detail` and `refresh` of the discover request.
    pub fn discover(&self, fields: Value, timeout: Duration) -> Response {
        self.send(frame::DISCOVER, &Context::default(), timeout, fields).wait()
    }

    pub fn call(&self, call: Call) -> Pending {
        let mut fields = json!({
            "serviceId": call.service,
            "capabilityId": call.capability,
            "capabilityVersion": call.version,
            "payload": {"encoding": "application/json", "data": call.data},
        });
        if let Some(key) = call.idempotency_key {
            fields["idempotencyKey"] = json!(key);
        }
        if !call.files.is_empty() {
            let files = call.files.iter().map(|file| {
                let mut item = json!({"fileId": file.file_id, "name": file.name, "size": file.size});
                if let Some(mime_type) = &file.mime_type {
                    item["mimeType"] = json!(mime_type);
                }
                item
            });
            fields["files"] = files.collect();
        }
        self.send(frame::CALL, &call.context, call.timeout, fields)
    }

    pub fn health(&self, service: &str, timeout: Duration) -> Response {
        self.send(frame::GET_HEALTH, &Context::default(), timeout, json!({"serviceId": service}))
            .wait()
    }

    /// Asks to cancel a call of this connection. The call still reports its own result.
    pub fn cancel(&self, request_id: &str, context: &Context, timeout: Duration) -> Response {
        self.send(frame::CANCEL, context, timeout, json!({"targetRequestId": request_id}))
            .wait()
    }

    pub fn cancel_job(&self, service: &str, job: &str, context: &Context, timeout: Duration) -> Response {
        self.send(
            frame::CANCEL,
            context,
            timeout,
            json!({"jobRef": {"serviceId": service, "jobId": job}}),
        )
        .wait()
    }

    /// Reports that one event was handled, which lets the Runtime send the next one.
    pub fn acknowledge(&self, event: &Map<String, Value>) {
        let body = json!({"serviceId": event.get("serviceId"), "subscriptionId": event.get("subscriptionId"), "count": 1});
        // Losing the connection also ends the subscription.
        let _ = self
            .0
            .outbox
            .push_urgent(Frame::new(frame::ACK_EVENTS, body).encode_as(self.0.encoding));
    }

    pub fn close(&self) {
        self.0.stream.shutdown();
    }

    /// Asks for the part of a file that starts at `offset`.
    pub(crate) fn read_file(&self, file_id: &str, offset: u64, timeout: Duration) -> Pending {
        self.send(
            frame::READ_FILE,
            &Context::default(),
            timeout,
            json!({"fileId": file_id, "offset": offset}),
        )
    }

    /// Without a `file_id` this starts a new file.
    pub(crate) fn write_file(&self, file_id: Option<&str>, offset: u64, part: Content, timeout: Duration) -> Pending {
        let mut fields = json!({"offset": offset});
        if let Some(id) = file_id {
            fields["fileId"] = json!(id);
        }
        self.send_with(frame::WRITE_FILE, &Context::default(), timeout, fields, Some(part))
    }

    fn send(&self, kind: &str, context: &Context, timeout: Duration, fields: Value) -> Pending {
        self.send_with(kind, context, timeout, fields, None)
    }

    fn send_with(&self, kind: &str, context: &Context, timeout: Duration, fields: Value, part: Option<Content>) -> Pending {
        let request_id = crate::new_id();
        let deadline = self.0.welcome.read().unwrap().1.deadline(timeout);
        let frame = Frame::new(kind, envelope::request(&request_id, &deadline, context, fields));
        let frame = frame.encode_with(self.0.encoding, part);
        let (sender, answer) = channel();
        let refusal = if !frame.fits() {
            Some((code::INVALID_REQUEST, "the request is too large"))
        } else {
            let mut waiting = self.0.waiting.lock().unwrap();
            if waiting.connected {
                waiting.answers.insert(request_id.clone(), sender.clone());
                let queued = if kind == frame::CANCEL {
                    self.0.outbox.push_reserved(frame)
                } else {
                    self.0.outbox.push(frame)
                };
                queued
                    .err()
                    .map(|_| (code::RESOURCE_EXHAUSTED, "the connection does not take more requests"))
            } else {
                Some((code::CONNECTION_LOST, "not connected"))
            }
        };
        if let Some((code, message)) = refusal {
            let _ = sender.send(Response::not_started(&request_id, code, message));
        }
        Pending {
            request_id,
            timeout,
            answer,
            shared: Arc::clone(&self.0),
        }
    }
}

impl Shared {
    fn receive(&self, mut frame: Frame, part: Option<Content>, notices: &Sender<Notice>) {
        // Nobody has to listen for notices.
        let notify = |notice| drop(notices.send(notice));
        match frame.kind.as_str() {
            frame::RESPONSE => {
                let Some(id) = frame.text("requestId").map(str::to_owned) else {
                    return;
                };
                let answer = self.waiting.lock().unwrap().answers.remove(&id);
                if let Some(answer) = answer {
                    let mut response = Response::parse(frame.body)
                        .unwrap_or_else(|reason| Response::unknown(&id, "INVALID_RUNTIME_RESPONSE", &reason));
                    response.part = part;
                    let _ = answer.send(response);
                }
            }
            frame::PROGRESS => notify(Notice::Progress(frame.body)),
            frame::EVENT => notify(Notice::Event(frame.body)),
            frame::SUBSCRIPTION_CLOSED => notify(Notice::SubscriptionClosed(frame.body)),
            frame::CATALOG_CHANGED => notify(Notice::CatalogChanged(
                frame.text("catalogRevision").unwrap_or_default().to_owned(),
            )),
            frame::WELCOME => {
                Encoding::take_chosen(&mut frame.body);
                if let Some(clock) = clock_of(&frame.body) {
                    *self.welcome.write().unwrap() = (frame.body, clock);
                    notify(Notice::Renewed);
                }
            }
            frame::PING => {
                // The host clock may have been adjusted since the welcome.
                if let Some(clock) = clock_of(&frame.body) {
                    self.welcome.write().unwrap().1 = clock;
                }
                drop(self.outbox.push_urgent(Frame::new(frame::PONG, json!({})).encode()));
            }
            _ => {}
        }
    }

    fn disconnected(&self, notices: &Sender<Notice>) {
        self.outbox.abort();
        let mut waiting = self.waiting.lock().unwrap();
        waiting.connected = false;
        // Dropping the senders wakes every waiter with an unknown result.
        waiting.answers.clear();
        let _ = notices.send(Notice::Disconnected);
    }
}

fn clock_of(welcome: &Map<String, Value>) -> Option<HostClock> {
    HostClock::starting_at(welcome.get("time")?.as_str()?)
}
