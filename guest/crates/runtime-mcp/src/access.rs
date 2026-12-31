//! Waits for the user to allow this agent and keeps it connected afterwards.
//!
//! A worker owns all attempts, so tool calls only read the state or ask for an attempt now. While the
//! agent has no access, one tool explains why and shows the code the user has to compare.

use std::io::ErrorKind;
use std::path::PathBuf;
use std::sync::{Arc, Condvar, Mutex, MutexGuard, Weak};
use std::time::{Duration, Instant};

use runtime_client::pairing::{self, Access, Credential};
use serde_json::{Value, json};

use crate::Server;

pub const TOOL: &str = "runtime_access";

/// How often a waiting agent looks whether the user has decided.
const POLL: Duration = Duration::from_secs(3);
const RESTORE_POLL: Duration = Duration::from_secs(5);
const FIRST_RETRY: Duration = Duration::from_secs(1);
const LAST_RETRY: Duration = Duration::from_secs(30);
/// A connection that lasted this long is opened again at once.
const STABLE: Duration = Duration::from_secs(10);
/// However often the agent asks, attempts keep this distance. Questions in between share the next one.
const GAP: Duration = Duration::from_millis(500);
/// How long a request of the client waits for an attempt that is under way.
const PATIENCE: Duration = Duration::from_secs(5);

/// How this agent identifies itself.
#[derive(Debug, Clone)]
pub struct Pairing {
    /// File with the secret, created on first use.
    pub credential: PathBuf,
    /// Shown to the user. Without it the name the MCP client gives itself.
    pub name: Option<String>,
}

#[derive(Debug, Clone, PartialEq)]
enum State {
    Starting,
    Connected,
    Unreachable(String),
    /// The system keeps this app away from the Runtime.
    Forbidden,
    /// The file with the secret cannot be used.
    Broken(String),
    Answered(Access),
}

impl State {
    /// The user or the Runtime has not allowed this agent, unlike when it is only unreachable for now.
    fn is_refusal(&self) -> bool {
        match self {
            Self::Broken(_) => true,
            Self::Answered(access) => *access != Access::Busy,
            _ => false,
        }
    }
}

enum Identity {
    Start,
    FirstRequest(Credential),
    Existing,
}

impl Identity {
    fn read(&mut self, path: &std::path::Path) -> std::io::Result<Credential> {
        if matches!(self, Self::Start) {
            let (credential, created) = Credential::open_or_create(path)?;
            if created {
                *self = Self::FirstRequest(credential);
            } else {
                *self = Self::Existing;
                return Ok(credential);
            }
        }
        let credential = Credential::existing(path)?;
        if let Self::FirstRequest(first) = self
            && *first != credential
        {
            *self = Self::Existing;
        }
        Ok(credential)
    }
}

struct Progress {
    state: State,
    /// Numbers of attempts, to recognise the end of one that begins from now on.
    begun: u64,
    finished: u64,
    begun_at: Option<Instant>,
    /// When the worker tries again by itself.
    due: Option<Instant>,
    /// Whether the next attempt may make a new request.
    renew: bool,
    retry: Duration,
    connected_at: Option<Instant>,
    /// The client got no services although the agent is connected. The delay before the next look.
    unlisted: Option<Duration>,
    started: bool,
    ended: bool,
}

impl Progress {
    fn finish(&mut self, state: State) {
        self.state = state;
        self.finished = self.begun;
    }

    /// An earlier time stays, because somebody waits for it.
    fn try_in(&mut self, delay: Duration) {
        let due = Instant::now() + delay;
        self.due = Some(self.due.map_or(due, |earlier| earlier.min(due)));
    }

    fn back_off(&mut self) {
        self.try_in(self.retry);
        self.retry = (self.retry * 2).min(LAST_RETRY);
    }
}

pub struct Gate {
    pairing: Pairing,
    /// What the MCP client calls itself.
    client: Mutex<Option<String>>,
    progress: Mutex<Progress>,
    changed: Condvar,
}

impl Gate {
    pub fn new(pairing: Pairing) -> Self {
        Self {
            pairing,
            client: Mutex::default(),
            progress: Mutex::new(Progress {
                state: State::Starting,
                begun: 0,
                finished: 0,
                begun_at: None,
                due: None,
                renew: false,
                retry: FIRST_RETRY,
                connected_at: None,
                unlisted: None,
                started: false,
                ended: false,
            }),
            changed: Condvar::new(),
        }
    }

    pub fn introduce(&self, client: &Value) {
        let name = client["title"].as_str().or(client["name"].as_str());
        *self.client.lock().unwrap() = name.map(str::to_owned);
    }

    /// The client is ready for notifications.
    pub fn start(self: &Arc<Self>, server: &Arc<Server>) {
        let mut progress = self.progress.lock().unwrap();
        if std::mem::replace(&mut progress.started, true) {
            return;
        }
        progress.try_in(Duration::ZERO);
        let (gate, server) = (Arc::clone(self), Arc::downgrade(server));
        std::thread::spawn(move || gate.work(&server));
    }

    pub fn end(&self) {
        self.progress.lock().unwrap().ended = true;
        self.changed.notify_all();
    }

    /// The stream ended. One that keeps ending is not opened again at once.
    pub fn lost(&self) {
        let mut progress = self.progress.lock().unwrap();
        progress.state = State::Starting;
        if progress.connected_at.take().is_some_and(|since| since.elapsed() >= STABLE) {
            progress.retry = FIRST_RETRY;
            progress.try_in(Duration::ZERO);
        } else {
            progress.back_off();
        }
        self.changed.notify_all();
    }

    fn work(&self, server: &Weak<Server>) {
        let mut identity = Identity::Start;
        while let Some(renew) = self.wait_until_due() {
            let Some(server) = server.upgrade() else { return };
            if server.connected().is_some() {
                self.look_again(&server);
                self.progress.lock().unwrap().finish(State::Connected);
            } else {
                self.attempt(&server, renew, &mut identity);
            }
            self.changed.notify_all();
        }
    }

    /// Whether the client could be given services over the current connection. If not, the worker keeps
    /// looking for them, because the client has no reason to ask again.
    pub fn listed(&self, success: bool) {
        let mut progress = self.progress.lock().unwrap();
        if success {
            progress.unlisted = None;
        } else if progress.unlisted.is_none() {
            progress.unlisted = Some(FIRST_RETRY);
            progress.try_in(FIRST_RETRY);
            self.changed.notify_all();
        }
    }

    fn look_again(&self, server: &Arc<Server>) {
        if self.progress.lock().unwrap().unlisted.is_none() {
            return;
        }
        let found = server.refresh().is_ok();
        let mut progress = self.progress.lock().unwrap();
        // Unless the client was given the services in the meantime.
        let Some(delay) = progress.unlisted else { return };
        if found {
            progress.unlisted = None;
            drop(progress);
            server.announce_tools();
        } else {
            let delay = (delay * 2).min(LAST_RETRY);
            progress.unlisted = Some(delay);
            progress.try_in(delay);
        }
    }

    /// Whether the attempt may make a new request, or `None` at the end.
    fn wait_until_due(&self) -> Option<bool> {
        let mut progress = self.progress.lock().unwrap();
        while !progress.ended {
            let now = Instant::now();
            progress = match progress.due {
                Some(due) if due <= now => {
                    progress.due = None;
                    progress.begun += 1;
                    progress.begun_at = Some(now);
                    return Some(std::mem::take(&mut progress.renew));
                }
                Some(due) => self.changed.wait_timeout(progress, due - now).unwrap().0,
                None => self.changed.wait(progress).unwrap(),
            };
        }
        None
    }

    fn attempt(&self, server: &Arc<Server>, renew: bool, identity: &mut Identity) {
        let state = match identity.read(&self.pairing.credential) {
            Ok(credential) => self.present(server, &credential, renew, !renew && matches!(identity, Identity::Existing)),
            Err(error) => State::Broken(error.to_string()),
        };
        match state {
            State::Answered(Access::Invalid) => *identity = Identity::Start,
            State::Answered(Access::Busy) => {}
            State::Connected | State::Answered(_) => *identity = Identity::Existing,
            _ => {}
        }
        let mut progress = self.progress.lock().unwrap();
        match &state {
            State::Connected => {
                progress.connected_at = Some(Instant::now());
                // The client is about to be told to list again.
                progress.unlisted = None;
            }
            State::Answered(Access::Pending(_)) => {
                progress.retry = FIRST_RETRY;
                progress.try_in(POLL);
            }
            State::Broken(_) | State::Answered(Access::Revoked) => {
                progress.retry = FIRST_RETRY;
                progress.try_in(RESTORE_POLL);
            }
            State::Unreachable(_) | State::Forbidden | State::Answered(Access::Busy) => progress.back_off(),
            // Only the user can change this. Asking again by itself would bother them.
            _ => {}
        }
        progress.finish(state.clone());
        drop(progress);
        if state == State::Connected {
            server.tools_changed();
        } else if state.is_refusal() {
            server.withdraw_tools();
        }
    }

    fn present(&self, server: &Arc<Server>, credential: &Credential, renew: bool, check_only: bool) -> State {
        let own = self.pairing.name.clone();
        let name = own.or_else(|| self.client.lock().unwrap().clone()).unwrap_or_default();
        let answer = server.endpoint.connect().and_then(|mut stream| {
            let access = if check_only {
                pairing::check_access(&mut stream, credential, &name)?
            } else {
                pairing::present(&mut stream, credential, &name, renew)?
            };
            Ok((access, stream))
        });
        match answer {
            Ok((Access::Allowed, stream)) => match server.open(stream) {
                Ok(_) => State::Connected,
                Err(error) => State::Unreachable(error.to_string()),
            },
            Ok((access, _)) => State::Answered(access),
            Err(error) if error.kind() == ErrorKind::PermissionDenied => State::Forbidden,
            Err(error) => State::Unreachable(error.to_string()),
        }
    }

    /// Lets the worker try now and waits a moment for the outcome.
    fn hurry(&self, renew: bool) {
        let mut progress = self.progress.lock().unwrap();
        let since = progress.begun_at.map_or(GAP, |begun| begun.elapsed());
        progress.try_in(GAP.saturating_sub(since));
        progress.renew |= renew;
        let next = progress.begun + 1;
        self.changed.notify_all();
        self.wait_for(progress, next);
    }

    fn wait_for(&self, progress: MutexGuard<Progress>, attempt: u64) {
        let pending = |progress: &mut Progress| !progress.ended && progress.finished < attempt;
        drop(self.changed.wait_timeout_while(progress, PATIENCE, pending).unwrap());
    }

    /// An agent that has access should see its tools from the start.
    pub fn wait_for_start(&self) {
        self.wait_for(self.progress.lock().unwrap(), 1);
    }

    /// Whether the services of an earlier connection are still worth showing.
    pub fn is_refused(&self) -> bool {
        self.progress.lock().unwrap().state.is_refusal()
    }

    /// The agent calls this on behalf of its user. Only then a request is made again.
    pub fn call(&self, arguments: &Value) -> Value {
        let renew = match self.progress.lock().unwrap().state {
            State::Answered(Access::Expired) => true,
            _ => arguments["retry"] == true,
        };
        self.hurry(renew);
        text(&self.message(), false)
    }

    pub fn refusal(&self) -> Value {
        if self.is_refused() {
            text(&self.message(), true)
        } else {
            text("收到调用时没有可用连接，未执行。请在连接恢复后重新调用。", true)
        }
    }

    fn message(&self) -> String {
        let file = self.pairing.credential.display();
        let progress = self.progress.lock().unwrap();
        match &progress.state {
            State::Starting => "正在连接 Runtime，请稍后再试。".to_owned(),
            State::Connected if progress.unlisted.is_some() => {
                "已经连接 Runtime，但暂时读不到服务列表，正在自动重试。读到后工具列表会更新，请稍后再试。".to_owned()
            }
            State::Connected | State::Answered(Access::Allowed) => {
                "已经连接 Runtime，可以使用用户允许的服务。如果工具列表没有更新，请新开一个对话。".to_owned()
            }
            State::Unreachable(error) => {
                format!("暂时连不上 Runtime（{error}）。请确认这台设备上的 Runtime 正在运行，恢复后会自动连接。")
            }
            State::Forbidden => "这台设备的系统策略禁止当前应用连接 Runtime，重试没有用。\
                                 需要设备提供方在系统的 SELinux 策略里放行。"
                .to_owned(),
            State::Broken(error) => format!("无法使用口令文件 {file}：{error}。请检查这个路径，修复后会自动重试。"),
            State::Answered(Access::Pending(code)) => format!(
                "等待用户允许，配对码：{}。请用户打开这台设备上的「Runtime 管理」，在「智能体接入」里核对配对码，\
                 选择可以使用的服务，再点「允许」。允许后会自动连接，不需要重启。",
                grouped(code)
            ),
            State::Answered(Access::Denied) => format!(
                "用户拒绝了这次接入。请不要自行重复申请。用户明确要求重新接入时，用参数 {{\"retry\": true}} 调用 {TOOL}。"
            ),
            State::Answered(Access::Revoked) => format!(
                "当前没有接入授权。若已撤销，用户可在「Runtime 管理」的「智能体接入」里点「恢复接入」。如果没有这条记录，只有用户明确要求重新申请时才用参数 {{\"retry\": true}} 调用 {TOOL}。"
            ),
            State::Answered(Access::Expired) => {
                format!("接入申请没有及时处理，已经失效。再次调用 {TOOL} 会重新申请并得到新的配对码。")
            }
            State::Answered(Access::Invalid | Access::Unknown) => format!(
                "Runtime 不接受这里的口令，它可能是从另一个应用复制来的。请用户删除口令文件 {file}，再调用 {TOOL} 重新申请。"
            ),
            State::Answered(Access::Busy) => "Runtime 收到的申请或连接太多，暂时不能接入，稍后会自动重试。".to_owned(),
        }
    }
}

/// Six digits are easier to compare in two groups.
fn grouped(code: &str) -> String {
    match code.split_at_checked(3) {
        Some((first, second)) if code.len() == 6 => format!("{first} {second}"),
        _ => code.to_owned(),
    }
}

/// The description does not change, because not every client reads the list again.
pub fn tool() -> Value {
    json!({
        "name": TOOL,
        "title": "连接 Runtime 共享服务",
        "description": "这台设备上的共享服务（例如记忆）还没有连接，需要用户先允许。用户想使用这些服务时调用本工具，\
                        并把返回的说明和配对码原样告诉用户。只有用户明确要求重新接入时才把 retry 设为 true。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "retry": {"type": "boolean", "description": "用户拒绝或撤销之后，按用户的要求重新申请"},
            },
            "additionalProperties": false,
        },
        "annotations": {"readOnlyHint": false, "idempotentHint": true},
    })
}

fn text(message: &str, error: bool) -> Value {
    json!({"content": [{"type": "text", "text": message}], "isError": error})
}
