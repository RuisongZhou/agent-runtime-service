//! An agent that the user has to allow, against a scripted Runtime.

use std::io::{BufRead, BufReader, Write};
use std::net::{Ipv4Addr, Shutdown, TcpListener, TcpStream};
use std::os::unix::net::UnixStream;
use std::path::PathBuf;
use std::sync::mpsc::{Receiver, RecvTimeoutError, channel};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use runtime_client::{Context, Endpoint, Frame, frame};
use runtime_mcp::Pairing;
use serde_json::{Value, json};

const SOON: Duration = Duration::from_secs(8);

struct Script {
    /// Body of the next `pairResult`.
    answer: Value,
    /// Replaces `answer` once the agent asks again on purpose.
    renewed: Option<Value>,
    pause_pair: Option<Receiver<()>>,
    presented: Vec<Value>,
    calls: u32,
    /// How many of the next discoveries fail, and how many there were.
    failing_discoveries: u32,
    discoveries: u32,
    /// Installed and allowed Services, each with the capability `add`.
    services: Vec<&'static str>,
    /// The details of this Service are not answered before [`Runtime::release`].
    held: Option<&'static str>,
    waiting: Vec<(TcpStream, Value)>,
    /// Ends the stream after the next call instead of answering it.
    drop_call: bool,
    streams: Vec<TcpStream>,
}

impl Script {
    fn new(answer: Value) -> Self {
        Self {
            answer,
            renewed: None,
            pause_pair: None,
            presented: Vec::new(),
            calls: 0,
            failing_discoveries: 0,
            discoveries: 0,
            services: vec!["memory"],
            held: None,
            waiting: Vec::new(),
            drop_call: false,
            streams: Vec::new(),
        }
    }
}

struct Runtime {
    script: Arc<Mutex<Script>>,
    endpoint: Endpoint,
}

impl Runtime {
    fn new(answer: Value) -> Self {
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let endpoint = Endpoint::Tcp(listener.local_addr().unwrap().to_string());
        let script = Arc::new(Mutex::new(Script::new(answer)));
        let shared = Arc::clone(&script);
        std::thread::spawn(move || {
            for stream in listener.incoming() {
                let script = Arc::clone(&shared);
                std::thread::spawn(move || serve(stream.unwrap(), &script));
            }
        });
        Self { script, endpoint }
    }

    fn answer(&self, answer: Value) {
        self.script.lock().unwrap().answer = answer;
    }

    fn hang_up(&self) {
        for stream in self.script.lock().unwrap().streams.drain(..) {
            let _ = stream.shutdown(Shutdown::Both);
        }
    }

    /// What the Runtime sends when the user changes the Services or an app is updated. The revision stays the
    /// same when only the access changed.
    fn announce_change(&self) {
        let mut script = self.script.lock().unwrap();
        let stream = script.streams.last_mut().unwrap();
        Frame::new(frame::CATALOG_CHANGED, json!({"catalogRevision": "r-1"}))
            .write(stream)
            .unwrap();
    }

    fn wait_until_held(&self, count: usize) {
        let end = Instant::now() + SOON;
        while self.script.lock().unwrap().waiting.len() < count {
            assert!(Instant::now() < end, "nobody asked");
            std::thread::sleep(Duration::from_millis(5));
        }
    }

    /// Gives the answers that were held back, and the agent the time to do something with them.
    fn release(&self) {
        let mut script = self.script.lock().unwrap();
        script.held = None;
        for (mut stream, body) in script.waiting.drain(..) {
            Frame::new(frame::RESPONSE, body).write(&mut stream).unwrap();
        }
        drop(script);
        std::thread::sleep(Duration::from_millis(300));
    }

    fn presented(&self) -> Vec<Value> {
        self.script.lock().unwrap().presented.clone()
    }
}

fn serve(mut stream: TcpStream, script: &Mutex<Script>) {
    let Ok(Some(first)) = Frame::read(&mut stream) else { return };
    assert_eq!(first.kind, frame::PAIR);
    let (answer, pause) = {
        let mut script = script.lock().unwrap();
        if first.body["renew"] == true
            && let Some(renewed) = script.renewed.take()
        {
            script.answer = renewed;
        }
        script.presented.push(Value::Object(first.body));
        (script.answer.clone(), script.pause_pair.take())
    };
    if let Some(pause) = pause {
        let _ = pause.recv_timeout(SOON);
    }
    Frame::new(frame::PAIR_RESULT, answer.clone()).write(&mut stream).unwrap();
    if answer["status"] != "allowed" {
        return;
    }
    script.lock().unwrap().streams.push(stream.try_clone().unwrap());
    while let Ok(Some(request)) = Frame::read(&mut stream) {
        let result = match request.kind.as_str() {
            frame::HELLO => {
                let _ = Frame::new(frame::WELCOME, json!({"time": "2026-01-01T00:00:00Z"})).write(&mut stream);
                continue;
            }
            frame::DISCOVER => {
                let mut script = script.lock().unwrap();
                script.discoveries += 1;
                if script.failing_discoveries > 0 {
                    script.failing_discoveries -= 1;
                    let body = json!({"requestId": request.text("requestId"), "status": "error",
                        "error": {"code": "DEADLINE_EXCEEDED", "execution": "not_started"}});
                    Frame::new(frame::RESPONSE, body).write(&mut stream).unwrap();
                    continue;
                }
                let only = request.body.get("filter").and_then(|filter| filter["serviceId"].as_str());
                let services = script.services.iter().filter(|id| only.is_none_or(|only| only == **id));
                let result = json!({"services": services.map(|id| service(id)).collect::<Vec<_>>()});
                if only.is_some() && only == script.held {
                    // As it was when the Runtime got the question.
                    let body = json!({"requestId": request.text("requestId"), "status": "ok", "result": result});
                    script.waiting.push((stream.try_clone().unwrap(), body));
                    continue;
                }
                result
            }
            frame::CALL => {
                let mut script = script.lock().unwrap();
                script.calls += 1;
                if std::mem::take(&mut script.drop_call) {
                    let _ = stream.shutdown(Shutdown::Both);
                    return;
                }
                json!({"stored": true})
            }
            _ => continue,
        };
        let body = json!({"requestId": request.text("requestId"), "status": "ok", "result": result});
        if Frame::new(frame::RESPONSE, body).write(&mut stream).is_err() {
            return;
        }
    }
}

fn service(id: &str) -> Value {
    json!({"serviceId": id, "name": id, "capabilities": [
        {"capabilityId": "add", "capabilityVersion": "1.0", "name": "add", "retryPolicy": "unsafe", "mode": "unary"},
    ]})
}

struct Agent {
    input: UnixStream,
    lines: Receiver<Value>,
    folder: PathBuf,
    /// Notifications that arrived while waiting for an answer.
    changes: u32,
    requests: u32,
}

impl Agent {
    fn new(runtime: &Runtime) -> Self {
        Self::with(&runtime.endpoint, None)
    }

    fn with(endpoint: &Endpoint, name: Option<&str>) -> Self {
        let folder = std::env::temp_dir().join(format!("runtime-mcp-{}", runtime_client::new_id()));
        Self::in_folder(endpoint, name, folder)
    }

    fn in_folder(endpoint: &Endpoint, name: Option<&str>, folder: PathBuf) -> Self {
        let pairing = Pairing {
            credential: folder.join("credential"),
            name: name.map(str::to_owned),
        };
        let (input, server) = UnixStream::pair().unwrap();
        let endpoint = endpoint.clone();
        std::thread::spawn(move || {
            let reader = BufReader::new(server.try_clone().unwrap());
            runtime_mcp::serve_paired(reader, server, endpoint, Context::default(), SOON, None, pairing);
        });
        let (sender, lines) = channel();
        let output = BufReader::new(input.try_clone().unwrap());
        std::thread::spawn(move || {
            for line in output.lines().map_while(Result::ok) {
                let _ = sender.send(serde_json::from_str(&line).unwrap());
            }
        });
        let mut agent = Self {
            input,
            lines,
            folder,
            changes: 0,
            requests: 0,
        };
        let hello = agent.request("initialize", json!({"clientInfo": {"name": "test-client", "version": "1"}}));
        assert_eq!(hello["capabilities"]["tools"]["listChanged"], true);
        agent.send(&json!({"jsonrpc": "2.0", "method": "notifications/initialized"}));
        agent
    }

    fn send(&mut self, message: &Value) {
        writeln!(self.input, "{message}").unwrap();
    }

    fn request(&mut self, method: &str, params: Value) -> Value {
        self.requests += 1;
        let id = self.requests;
        self.send(&json!({"jsonrpc": "2.0", "id": id, "method": method, "params": params}));
        loop {
            let line = self.lines.recv_timeout(SOON).unwrap();
            if line["id"] == id {
                assert!(line["error"].is_null(), "{line}");
                return line["result"].clone();
            }
            self.count(&line);
        }
    }

    fn count(&mut self, line: &Value) {
        assert_eq!(line["method"], "notifications/tools/list_changed");
        self.changes += 1;
    }

    fn wait_for_change(&mut self) {
        while self.changes == 0 {
            let line = self.lines.recv_timeout(SOON).unwrap();
            self.count(&line);
        }
        self.changes = 0;
    }

    fn assert_quiet(&mut self, time: Duration) {
        assert_eq!(self.lines.recv_timeout(time), Err(RecvTimeoutError::Timeout));
        assert_eq!(self.changes, 0);
    }

    fn tools(&mut self) -> Vec<String> {
        let list = self.request("tools/list", json!({}));
        let tools = list["tools"].as_array().unwrap();
        tools.iter().map(|tool| tool["name"].as_str().unwrap().to_owned()).collect()
    }

    fn call(&mut self, tool: &str, arguments: Value) -> (String, bool) {
        let result = self.request("tools/call", json!({"name": tool, "arguments": arguments}));
        (
            result["content"][0]["text"].as_str().unwrap().to_owned(),
            result["isError"].as_bool().unwrap(),
        )
    }
}

impl Drop for Agent {
    fn drop(&mut self) {
        let _ = self.input.shutdown(Shutdown::Both);
        let _ = std::fs::remove_dir_all(&self.folder);
    }
}

fn pending(code: &str) -> Value {
    json!({"status": "pending", "code": code})
}

#[test]
fn a_new_agent_shows_the_code_and_connects_once_it_is_allowed() {
    let runtime = Runtime::new(pending("012345"));
    let mut agent = Agent::new(&runtime);
    assert_eq!(agent.tools(), ["runtime_access"]);
    let (message, error) = agent.call("runtime_access", json!({}));
    assert!(message.contains("012 345") && message.contains("Runtime 管理"), "{message}");
    assert!(!error);
    let (message, error) = agent.call("memory__add", json!({}));
    assert!(message.contains("012 345") && error, "{message}");
    agent.assert_quiet(Duration::from_millis(100));

    runtime.answer(json!({"status": "allowed"}));
    agent.wait_for_change();
    assert_eq!(agent.tools(), ["memory__add"]);
    let (message, error) = agent.call("memory__add", json!({"text": "x"}));
    assert!(message.contains("stored") && !error, "{message}");
    assert!(agent.call("runtime_access", json!({})).0.contains("已经连接"));

    let presented = runtime.presented();
    let secret = presented[0]["secret"].as_str().unwrap();
    assert_eq!(secret.len(), 64);
    assert!(
        presented
            .iter()
            .all(|pair| pair["secret"] == secret && pair["renew"] == false)
    );
    assert_eq!(presented[0]["name"], "test-client");
}

#[test]
fn an_allowed_agent_has_its_tools_from_the_start_and_may_carry_a_configured_name() {
    let runtime = Runtime::new(json!({"status": "allowed"}));
    let mut agent = Agent::with(&runtime.endpoint, Some("My Agent"));
    assert_eq!(agent.tools(), ["memory__add"]);
    assert_eq!(runtime.presented()[0]["name"], "My Agent");
}

#[test]
fn services_that_cannot_be_listed_at_first_appear_by_themselves() {
    let runtime = Runtime::new(json!({"status": "allowed"}));
    runtime.script.lock().unwrap().failing_discoveries = 3;
    let mut agent = Agent::new(&runtime);
    agent.wait_for_change();
    assert_eq!(agent.tools(), ["runtime_access"]);
    let (message, error) = agent.call("runtime_access", json!({}));
    assert!(message.contains("读不到服务列表") && !error, "{message}");

    agent.wait_for_change();
    assert_eq!(agent.tools(), ["memory__add"]);
    assert!(agent.call("runtime_access", json!({})).0.contains("已经连接"));
    assert!(!agent.call("memory__add", json!({})).1);
    agent.assert_quiet(Duration::from_millis(2500));
    assert_eq!(runtime.presented().len(), 1, "the connection was never the problem");
}

#[test]
fn services_that_stay_unreadable_are_asked_for_less_and_less_often() {
    let runtime = Runtime::new(json!({"status": "allowed"}));
    runtime.script.lock().unwrap().failing_discoveries = u32::MAX;
    let mut agent = Agent::new(&runtime);
    agent.wait_for_change();
    assert_eq!(agent.tools(), ["runtime_access"]);
    agent.assert_quiet(Duration::from_millis(4500));
    // The list of the client, then after one and after three seconds.
    assert_eq!(runtime.script.lock().unwrap().discoveries, 3);
    // The client reads the list itself before the next attempt, so there is nothing to tell it.
    runtime.script.lock().unwrap().failing_discoveries = 0;
    assert_eq!(agent.tools(), ["memory__add"]);
    agent.assert_quiet(Duration::from_millis(3500));
}

/// The worker of the agent has read `memory` and still waits for the details of `old`, because the client got no
/// services at first. Meanwhile only `current` is left.
fn with_an_outdated_retry_under_way(announce: bool) -> (Runtime, Agent) {
    let runtime = Runtime::new(json!({"status": "allowed"}));
    {
        let mut script = runtime.script.lock().unwrap();
        script.failing_discoveries = 1;
        script.services = vec!["memory", "old"];
        script.held = Some("old");
    }
    let mut agent = Agent::new(&runtime);
    agent.wait_for_change();
    assert_eq!(agent.tools(), ["runtime_access"]);
    runtime.wait_until_held(1);
    runtime.script.lock().unwrap().services = vec!["current"];
    if announce {
        runtime.announce_change();
        agent.wait_for_change();
    }
    (runtime, agent)
}

#[test]
fn a_retry_that_ends_late_does_not_take_back_what_the_client_listed_meanwhile() {
    for announce in [true, false] {
        let (runtime, mut agent) = with_an_outdated_retry_under_way(announce);
        assert_eq!(agent.tools(), ["current__add"]);
        runtime.release();
        // Without listing again, which would hide that the tool is gone.
        let (message, error) = agent.call("current__add", json!({}));
        assert!(message.contains("stored") && !error, "{message}");
        assert_eq!(runtime.script.lock().unwrap().calls, 1);
    }
}

#[test]
fn a_retry_from_before_a_change_is_not_kept() {
    let (runtime, mut agent) = with_an_outdated_retry_under_way(true);
    runtime.release();
    let (message, error) = agent.call("current__add", json!({}));
    assert!(message.contains("stored") && !error, "{message}");
    assert_eq!(agent.tools(), ["current__add"]);
}

#[test]
fn a_tool_can_be_called_as_soon_as_it_is_listed_while_a_retry_is_still_under_way() {
    let runtime = Runtime::new(json!({"status": "allowed"}));
    {
        let mut script = runtime.script.lock().unwrap();
        script.failing_discoveries = 1;
        script.held = Some("memory");
    }
    let mut agent = Agent::new(&runtime);
    agent.wait_for_change();
    assert_eq!(agent.tools(), ["runtime_access"]);
    agent.send(&json!({"jsonrpc": "2.0", "id": "list", "method": "tools/list"}));
    // The client asks first, the worker after a second.
    runtime.wait_until_held(2);
    let (mut stream, body) = runtime.script.lock().unwrap().waiting.remove(0);
    Frame::new(frame::RESPONSE, body).write(&mut stream).unwrap();
    let list = agent.lines.recv_timeout(SOON).unwrap();
    assert_eq!(
        (&list["id"], &list["result"]["tools"][0]["name"]),
        (&json!("list"), &json!("memory__add"))
    );
    assert!(!agent.call("memory__add", json!({})).1);
    runtime.release();
    assert!(!agent.call("memory__add", json!({})).1);
    agent.assert_quiet(Duration::from_millis(100));
}

#[test]
fn many_questions_at_once_lead_to_few_attempts() {
    let runtime = Runtime::new(pending("121212"));
    let mut agent = Agent::new(&runtime);
    assert_eq!(agent.tools(), ["runtime_access"]);
    for id in 100..120 {
        agent.send(&json!({"jsonrpc": "2.0", "id": id, "method": "tools/call", "params": {"name": "runtime_access"}}));
    }
    for _ in 100..120 {
        let line = agent.lines.recv_timeout(SOON).unwrap();
        assert!(
            line["result"]["content"][0]["text"].as_str().unwrap().contains("121 212"),
            "{line}"
        );
    }
    assert!(runtime.presented().len() <= 3, "{}", runtime.presented().len());
}

#[test]
fn only_an_explicit_retry_can_repeat_a_request() {
    for (status, word) in [("denied", "拒绝"), ("revoked", "撤销")] {
        let runtime = Runtime::new(json!({"status": status}));
        runtime.script.lock().unwrap().renewed = Some(pending("777888"));
        let mut agent = Agent::new(&runtime);
        assert_eq!(agent.tools(), ["runtime_access"]);
        let (message, _) = agent.call("runtime_access", json!({}));
        assert!(message.contains(word) && message.contains("retry"), "{message}");
        assert!(agent.call("memory__add", json!({})).0.contains(word));
        let before = runtime.presented().len();
        std::thread::sleep(Duration::from_millis(3500));
        assert_eq!(runtime.presented().len(), before, "it does not keep asking");
        assert!(runtime.presented().iter().all(|pair| pair["renew"] == false));

        let (message, _) = agent.call("runtime_access", json!({"retry": true}));
        assert!(message.contains("777 888"), "{message}");
    }
}

#[test]
fn a_revoked_agent_checks_quietly_and_reconnects_without_another_request() {
    let runtime = Runtime::new(json!({"status": "revoked"}));
    let mut agent = Agent::new(&runtime);
    assert_eq!(agent.tools(), ["runtime_access"]);
    agent.assert_quiet(Duration::from_secs(6));
    assert!(runtime.presented().len() >= 2);
    runtime.answer(json!({"status": "allowed"}));
    agent.wait_for_change();
    assert_eq!(agent.tools(), ["memory__add"]);
    assert_eq!(runtime.script.lock().unwrap().calls, 0);
    assert!(!agent.call("memory__add", json!({})).1);
    let attempts = runtime.presented();
    assert!(
        attempts[1..]
            .iter()
            .all(|pair| pair["secret"] == attempts[0]["secret"] && pair["checkOnly"] == true && pair["renew"] == false)
    );
}

#[test]
fn an_expired_request_is_renewed_only_when_the_agent_is_used() {
    let runtime = Runtime::new(pending("111222"));
    let mut agent = Agent::new(&runtime);
    assert!(agent.call("runtime_access", json!({})).0.contains("111 222"));
    {
        let mut script = runtime.script.lock().unwrap();
        script.answer = json!({"status": "expired"});
        script.renewed = Some(pending("333444"));
    }
    let end = Instant::now() + SOON;
    while !agent.call("memory__add", json!({})).0.contains("失效") {
        assert!(Instant::now() < end);
        std::thread::sleep(Duration::from_millis(100));
    }
    assert!(runtime.presented().iter().all(|pair| pair["renew"] == false));
    assert!(agent.call("runtime_access", json!({})).0.contains("333 444"));
}

#[test]
fn a_revocation_takes_the_tools_back() {
    let runtime = Runtime::new(json!({"status": "allowed"}));
    let mut agent = Agent::new(&runtime);
    assert_eq!(agent.tools(), ["memory__add"]);
    agent.changes = 0;
    while agent.lines.recv_timeout(Duration::from_millis(200)).is_ok() {}

    runtime.answer(json!({"status": "revoked"}));
    runtime.hang_up();
    agent.wait_for_change();
    assert_eq!(agent.tools(), ["runtime_access"]);
    let (message, error) = agent.call("memory__add", json!({}));
    assert!(message.contains("撤销") && error, "{message}");
    assert_eq!(runtime.script.lock().unwrap().calls, 0);
}

#[test]
fn calls_received_while_reconnecting_do_not_follow_the_new_connection() {
    let runtime = Runtime::new(json!({"status":"allowed"}));
    let mut agent = Agent::new(&runtime);
    assert_eq!(agent.tools(), ["memory__add"]);
    let (release, pause) = channel();
    runtime.script.lock().unwrap().pause_pair = Some(pause);
    runtime.hang_up();
    let end = Instant::now() + SOON;
    while runtime.presented().len() < 2 {
        assert!(Instant::now() < end);
        std::thread::sleep(Duration::from_millis(10));
    }
    assert!(agent.call("memory__add", json!({})).1);
    release.send(()).unwrap();
    agent.changes = 0;
    agent.wait_for_change();
    assert_eq!(runtime.script.lock().unwrap().calls, 0);
    assert!(!agent.call("memory__add", json!({})).1);
}

#[test]
fn an_existing_credential_only_checks_even_on_startup_and_survives_a_temporary_read_error() {
    let runtime = Runtime::new(json!({"status":"revoked"}));
    let folder = std::env::temp_dir().join(format!("runtime-mcp-{}", runtime_client::new_id()));
    let path = folder.join("credential");
    runtime_client::pairing::Credential::open(&path).unwrap();
    let mut agent = Agent::in_folder(&runtime.endpoint, None, folder);
    assert_eq!(agent.tools(), ["runtime_access"]);
    let saved = path.with_extension("saved");
    std::fs::rename(&path, &saved).unwrap();
    assert!(agent.call("runtime_access", json!({"retry":true})).0.contains("口令文件"));
    agent.assert_quiet(Duration::from_secs(6));
    assert!(!path.exists());
    std::fs::rename(&saved, &path).unwrap();
    runtime.answer(json!({"status":"allowed"}));
    agent.wait_for_change();
    assert_eq!(agent.tools(), ["memory__add"]);
    assert!(runtime.presented().iter().all(|pair| pair["checkOnly"] == true));
}

#[test]
fn a_disconnection_never_replaces_a_missing_credential() {
    let runtime = Runtime::new(json!({"status":"allowed"}));
    let mut agent = Agent::new(&runtime);
    agent.wait_for_change();
    assert_eq!(agent.tools(), ["memory__add"]);
    let path = agent.folder.join("credential");
    let saved = path.with_extension("saved");
    std::fs::rename(&path, &saved).unwrap();
    runtime.answer(json!({"status":"revoked"}));
    runtime.hang_up();
    agent.wait_for_change();
    assert!(!path.exists());
    assert_eq!(runtime.presented().len(), 1);
    std::fs::rename(&saved, &path).unwrap();
    runtime.answer(json!({"status":"allowed"}));
    agent.wait_for_change();
    assert_eq!(agent.tools(), ["memory__add"]);
    let attempts = runtime.presented();
    assert_eq!(attempts[0]["secret"], attempts[1]["secret"]);
    assert_eq!(attempts[1]["checkOnly"], true);
}

#[test]
fn a_restarted_runtime_is_found_again_without_repeating_a_call() {
    let runtime = Runtime::new(json!({"status": "allowed"}));
    let mut agent = Agent::new(&runtime);
    assert_eq!(agent.tools(), ["memory__add"]);
    assert!(!agent.call("memory__add", json!({})).1);
    agent.changes = 0;
    runtime.hang_up();
    std::thread::sleep(Duration::from_millis(100));
    assert_eq!(
        agent.tools(),
        ["memory__add"],
        "the tools stay while the connection comes back"
    );
    agent.wait_for_change();
    assert!(!agent.call("memory__add", json!({})).1);
    assert_eq!(runtime.script.lock().unwrap().calls, 2);

    runtime.script.lock().unwrap().drop_call = true;
    let (message, error) = agent.call("memory__add", json!({}));
    assert!(error, "the agent has to know that the outcome is open: {message}");
    assert!(!agent.call("runtime_access", json!({})).0.contains("连不上"));
    assert_eq!(runtime.script.lock().unwrap().calls, 3, "the call may have been executed");
    assert!(!agent.call("memory__add", json!({})).1);
    assert_eq!(runtime.script.lock().unwrap().calls, 4);
}

#[test]
fn a_lost_connection_is_not_reported_as_one() {
    let runtime = Runtime::new(json!({"status": "allowed"}));
    let mut agent = Agent::new(&runtime);
    assert_eq!(agent.tools(), ["memory__add"]);
    runtime.answer(json!({"status": "busy"}));
    runtime.hang_up();
    let end = Instant::now() + SOON;
    while agent.call("runtime_access", json!({})).0.contains("已经连接") {
        assert!(Instant::now() < end);
        std::thread::sleep(Duration::from_millis(20));
    }
    assert!(agent.call("memory__add", json!({})).1);
    agent.changes = 0;
    runtime.answer(json!({"status": "allowed"}));
    agent.wait_for_change();
    assert!(!agent.call("memory__add", json!({})).1);
}

#[test]
fn problems_on_the_way_are_explained_and_attempts_get_rarer() {
    let closed = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap().local_addr().unwrap();
    let mut agent = Agent::with(&Endpoint::Tcp(closed.to_string()), None);
    assert_eq!(agent.tools(), ["runtime_access"]);
    assert!(agent.call("runtime_access", json!({})).0.contains("连不上"));

    let runtime = Runtime::new(json!({"status": "busy"}));
    let mut agent = Agent::new(&runtime);
    assert!(agent.call("runtime_access", json!({})).0.contains("太多"));
    std::thread::sleep(Duration::from_secs(4));
    assert!(runtime.presented().len() <= 5, "{}", runtime.presented().len());

    let runtime = Runtime::new(json!({"status": "invalid"}));
    let mut agent = Agent::new(&runtime);
    let credential = agent.folder.join("credential");
    let (message, _) = agent.call("runtime_access", json!({}));
    assert!(message.contains(credential.to_str().unwrap()), "{message}");
    std::fs::write(&credential, "something else").unwrap();
    assert!(agent.call("runtime_access", json!({})).0.contains("口令文件"));
    std::fs::remove_file(&credential).unwrap();
    runtime.answer(pending("555666"));
    assert!(agent.call("runtime_access", json!({})).0.contains("555 666"));
}
