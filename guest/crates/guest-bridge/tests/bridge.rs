//! The Bridge between real sockets: SDK clients on one side, a scripted Runtime on the other.

use std::path::PathBuf;
use std::sync::mpsc::Receiver;
use std::time::{Duration, Instant};

use guest_bridge::{Bridge, Config};
use runtime_client::frame::{self, Frame};
use runtime_client::{Call, Client, Context, Endpoint, Listener, Notice, Status, Stream};
use serde_json::{Value, json};

const SHORT: Duration = Duration::from_secs(3);

struct Setup {
    directory: PathBuf,
    runtime: Listener,
}

impl Drop for Setup {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.directory);
    }
}

impl Setup {
    fn new() -> Self {
        // Short, because socket paths are limited to about 100 bytes.
        let directory = PathBuf::from(format!("/tmp/ars-{}", &runtime_client::new_id()[..8]));
        std::fs::create_dir_all(&directory).unwrap();
        let setup = Self {
            runtime: endpoint(&directory, "up").listen().unwrap(),
            directory,
        };
        let bridge = Bridge::new(Config {
            min_backoff: Duration::from_millis(5),
            max_backoff: Duration::from_millis(20),
            connect_wait: Duration::from_millis(500),
            handshake: Duration::from_millis(500),
            ..Config::default()
        });
        let local = endpoint(&setup.directory, "down").listen().unwrap();
        let upstream = endpoint(&setup.directory, "up");
        let host = bridge.clone();
        std::thread::spawn(move || host.run_upstream(upstream));
        std::thread::spawn(move || bridge.run_local(&local));
        setup
    }

    /// Accepts the Bridge as the Runtime would.
    fn accept(&self, instance: &str) -> Runtime {
        let (mut stream, _) = self.runtime.accept().unwrap();
        stream.set_read_timeout(SHORT).unwrap();
        assert_eq!(Frame::read(&mut stream).unwrap().unwrap().kind, frame::HELLO);
        let welcome = json!({
            "protocolVersion": "1", "instanceId": instance, "buildId": "test",
            "catalogRevision": "r1", "maxInFlight": 32, "time": "2026-12-22T02:00:00Z",
        });
        Frame::new(frame::WELCOME, welcome).write(&mut stream).unwrap();
        Runtime(stream)
    }

    fn client(&self) -> (Client, Receiver<Notice>) {
        Client::open(endpoint(&self.directory, "down").connect().unwrap(), "test").unwrap()
    }
}

fn endpoint(directory: &std::path::Path, name: &str) -> Endpoint {
    Endpoint::Unix(directory.join(name).to_str().unwrap().to_owned())
}

struct Runtime(Stream);

impl Runtime {
    fn next(&mut self, kind: &str) -> Frame {
        let frame = Frame::read(&mut self.0).unwrap().unwrap();
        assert_eq!(frame.kind, kind);
        frame
    }

    fn send(&mut self, kind: &str, body: Value) {
        Frame::new(kind, body).write(&mut self.0).unwrap();
    }

    fn answer(&mut self, request: &Frame, extra: Value) {
        let mut body = json!({"requestId": request.text("requestId"), "status": "ok"});
        body.as_object_mut().unwrap().extend(extra.as_object().unwrap().clone());
        self.send(frame::RESPONSE, body);
    }

    fn subscribe(&mut self, id: &str) {
        let request = self.next(frame::CALL);
        self.answer(
            &request,
            json!({"subscriptionRef": {"serviceId": "svc", "subscriptionId": id}}),
        );
    }

    fn event(&mut self, id: &str, sequence: u64) {
        self.send(
            frame::EVENT,
            json!({"serviceId": "svc", "subscriptionId": id, "sequence": sequence}),
        );
    }
}

fn call(name: &str) -> Call {
    Call {
        service: "svc".into(),
        capability: name.into(),
        version: "1.0".into(),
        data: json!({"text": "示例"}),
        context: Context {
            session_id: Some("session-1".into()),
            project_id: None,
        },
        idempotency_key: None,
        files: Vec::new(),
        timeout: SHORT,
    }
}

fn notice(notices: &Receiver<Notice>) -> Notice {
    notices.recv_timeout(SHORT).unwrap()
}

#[test]
fn clients_share_one_connection_and_get_their_own_answers() {
    let setup = Setup::new();
    let mut runtime = setup.accept("one");
    let (first, _) = setup.client();
    let (second, _) = setup.client();
    let one = first.call(call("a"));
    let request_one = runtime.next(frame::CALL);
    let two = second.call(call("b"));
    let request_two = runtime.next(frame::CALL);
    assert_eq!(request_one.body["sessionId"], "session-1");
    assert_eq!(request_one.body["payload"]["data"]["text"], "示例");
    assert!(
        request_one.text("deadline").unwrap().starts_with("2026-12-22T02:00:0"),
        "deadlines follow the host clock"
    );

    runtime.answer(&request_two, json!({"result": {"data": 2}}));
    runtime.answer(&request_one, json!({"result": {"data": 1}}));
    assert_eq!(two.wait().data(), Some(&json!(2)));
    assert_eq!(one.wait().data(), Some(&json!(1)));
}

#[test]
fn cancellation_passes_while_the_call_is_running() {
    let setup = Setup::new();
    let mut runtime = setup.accept("one");
    let (client, _) = setup.client();
    let pending = client.call(call("slow"));
    let request = runtime.next(frame::CALL);
    let id = pending.request_id.clone();
    let canceller = client.clone();
    let cancelled = std::thread::spawn(move || canceller.cancel(&id, &Context::default(), SHORT));
    let cancel = runtime.next(frame::CANCEL);
    assert_eq!(cancel.text("targetRequestId"), request.text("requestId"));
    runtime.answer(&cancel, json!({"result": {"cancelAccepted": true}}));
    assert_eq!(cancelled.join().unwrap().result().unwrap()["cancelAccepted"], true);
    runtime.send(frame::RESPONSE, json!({"requestId": request.text("requestId"), "status": "error", "error": {"code": "CANCELLED", "execution": "partial"}}));
    let answer = pending.wait();
    assert_eq!((answer.status, answer.execution()), (Status::Error, Some("partial")));
}

#[test]
fn a_lost_host_leaves_sent_calls_unknown_and_nothing_is_repeated() {
    let setup = Setup::new();
    let mut runtime = setup.accept("one");
    let (client, notices) = setup.client();
    let pending = client.call(call("write"));
    runtime.next(frame::CALL);
    drop(runtime);
    let answer = pending.wait();
    assert_eq!(
        (answer.status, answer.error_code()),
        (Status::Unknown, Some("CONNECTION_LOST"))
    );
    assert_eq!(answer.execution(), None);

    let mut runtime = setup.accept("two");
    assert_eq!(notice(&notices), Notice::Renewed);
    assert_eq!(client.welcome()["instanceId"], "two");
    let next = client.call(call("read"));
    let request = runtime.next(frame::CALL);
    assert_eq!(request.text("capabilityId"), Some("read"), "the old call was not sent again");
    runtime.answer(&request, json!({}));
    assert_eq!(next.wait().status, Status::Ok);
}

#[test]
fn without_a_host_requests_are_certain_not_to_have_started() {
    let setup = Setup::new();
    let refused = Client::open(endpoint(&setup.directory, "down").connect().unwrap(), "test");
    assert!(refused.is_err(), "the first connection has to exist");

    let runtime = setup.accept("one");
    let (client, _) = setup.client();
    drop(runtime);
    // The listener still queues the next attempt, but nobody answers its hello.
    let answer = loop {
        let answer = client.call(call("a")).wait();
        if answer.status == Status::Error {
            break answer;
        }
    };
    assert_eq!(
        (answer.error_code(), answer.execution()),
        (Some("CONNECTION_LOST"), Some("not_started"))
    );
}

#[test]
fn events_reach_their_subscriber_and_end_with_it() {
    let setup = Setup::new();
    let mut runtime = setup.accept("one");
    let (first, first_notices) = setup.client();
    let (second, second_notices) = setup.client();
    for (client, id) in [(&first, "s1"), (&second, "s2")] {
        let pending = client.call(call("watch"));
        runtime.subscribe(id);
        assert_eq!(pending.wait().status, Status::Ok);
    }
    runtime.event("s1", 1);
    runtime.event("s2", 7);
    let Notice::Event(event) = notice(&first_notices) else {
        panic!()
    };
    assert_eq!(event["sequence"], 1);
    let Notice::Event(other) = notice(&second_notices) else {
        panic!()
    };
    assert_eq!(other["sequence"], 7);

    first.acknowledge(&event);
    assert_eq!(runtime.next(frame::ACK_EVENTS).text("subscriptionId"), Some("s1"));
    // A client cannot acknowledge for someone else.
    first.acknowledge(&other);

    first.close();
    assert_eq!(runtime.next(frame::DROP_SUBSCRIPTION).text("subscriptionId"), Some("s1"));
    runtime.send(frame::CATALOG_CHANGED, json!({"catalogRevision": "r2"}));
    assert_eq!(notice(&second_notices), Notice::CatalogChanged("r2".into()));
    assert_eq!(setup.client().0.welcome()["catalogRevision"], "r2");

    drop(runtime);
    let Notice::SubscriptionClosed(closed) = notice(&second_notices) else {
        panic!()
    };
    assert_eq!(
        (closed["subscriptionId"].as_str(), closed["reason"].as_str()),
        (Some("s2"), Some("CONNECTION_LOST"))
    );
}

#[test]
fn a_client_that_does_not_read_is_dropped_alone() {
    let setup = Setup::new();
    let mut runtime = setup.accept("one");
    let mut stuck = endpoint(&setup.directory, "down").connect().unwrap();
    Frame::new(frame::HELLO, json!({"protocolVersions": ["1"], "client": "stuck"}))
        .write(&mut stuck)
        .unwrap();
    assert_eq!(Frame::read(&mut stuck).unwrap().unwrap().kind, frame::WELCOME);
    let (healthy, notices) = setup.client();
    // Enough to fill the socket buffer and then the queue of the stuck client.
    for revision in 0..2_000 {
        runtime.send(
            frame::CATALOG_CHANGED,
            json!({"catalogRevision": format!("{revision}-{}", "x".repeat(2_000))}),
        );
        assert!(matches!(notice(&notices), Notice::CatalogChanged(_)));
    }
    let pending = healthy.call(call("a"));
    let request = runtime.next(frame::CALL);
    runtime.answer(&request, json!({}));
    assert_eq!(pending.wait().status, Status::Ok);
    while let Ok(Some(_)) = Frame::read(&mut stuck) {}
}

#[test]
fn duplicate_ids_and_other_protocols_are_refused_locally() {
    let setup = Setup::new();
    let mut runtime = setup.accept("one");
    let connect = || endpoint(&setup.directory, "down").connect().unwrap();
    let mut raw = connect();
    raw.set_read_timeout(SHORT).unwrap();
    Frame::new(frame::HELLO, json!({"protocolVersions": ["1"], "client": "raw"}))
        .write(&mut raw)
        .unwrap();
    Frame::read(&mut raw).unwrap();
    for _ in 0..2 {
        Frame::new(frame::GET_HEALTH, json!({"requestId": "same"}))
            .write(&mut raw)
            .unwrap();
    }
    runtime.next(frame::GET_HEALTH);
    let refusal = Frame::read(&mut raw).unwrap().unwrap();
    assert_eq!(refusal.body["error"]["code"], "INVALID_REQUEST");

    let answer = |versions: Value| {
        let mut other = connect();
        Frame::new(frame::HELLO, json!({"protocolVersions": versions, "client": "raw"}))
            .write(&mut other)
            .unwrap();
        let answer = Frame::read(&mut other).unwrap().unwrap();
        (answer.kind.clone(), answer.text("code").map(str::to_owned))
    };
    let refused = |code: &str| (frame::GOODBYE.to_owned(), Some(code.to_owned()));
    // A newer client that still speaks version 1 is served, one that does not needs an update here.
    assert_eq!(answer(json!(["1", "2"])), (frame::WELCOME.to_owned(), None));
    assert_eq!(answer(json!(["2", "3"])), refused("RUNTIME_OUTDATED"));
    for versions in [json!(["0"]), json!(["0", "2"]), json!(["x"]), json!([]), json!("1")] {
        assert_eq!(answer(versions), refused("UNSUPPORTED_PROTOCOL"));
    }
}

#[test]
fn bad_messages_of_one_client_do_not_reach_the_shared_connection() {
    let setup = Setup::new();
    let mut runtime = setup.accept("one");
    let mut raw = endpoint(&setup.directory, "down").connect().unwrap();
    raw.set_read_timeout(SHORT).unwrap();
    Frame::new(frame::HELLO, json!({"protocolVersions": ["1"], "client": "raw"}))
        .write(&mut raw)
        .unwrap();
    Frame::read(&mut raw).unwrap();
    let nested = (0..60).fold(json!(1), |inner, _| json!([inner]));
    for (id, payload) in [("deep", nested), ("not a valid id", json!(1))] {
        Frame::new(frame::CALL, json!({"requestId": id, "payload": payload}))
            .write(&mut raw)
            .unwrap();
        let refusal = Frame::read(&mut raw).unwrap().unwrap();
        assert_eq!(
            (refusal.text("requestId"), &refusal.body["error"]["execution"]),
            (Some(id), &json!("not_started"))
        );
    }
    std::io::Write::write_all(&mut raw, b"\0\0\0\x03NaN").unwrap();

    let (client, _) = setup.client();
    let pending = client.call(call("a"));
    let request = runtime.next(frame::CALL);
    std::io::Write::write_all(&mut runtime.0, b"\0\0\0\x03NaN").unwrap();
    runtime.answer(&request, json!({}));
    assert_eq!(pending.wait().status, Status::Ok);
}

#[test]
fn a_cancellation_follows_its_call_and_the_host_clock_is_followed() {
    let setup = Setup::new();
    let mut runtime = setup.accept("one");
    let (client, _) = setup.client();
    let pending = client.call(call("slow"));
    let id = pending.request_id.clone();
    let canceller = client.clone();
    std::thread::spawn(move || canceller.cancel(&id, &Context::default(), SHORT));
    // Both were sent before the Runtime read anything.
    std::thread::sleep(Duration::from_millis(50));
    assert_eq!(runtime.next(frame::CALL).text("requestId"), Some(pending.request_id.as_str()));
    runtime.next(frame::CANCEL);

    runtime.send(frame::PING, json!({"time": "2027-01-01T00:00:00Z"}));
    runtime.next(frame::PONG);
    std::thread::sleep(Duration::from_millis(50));
    client.call(call("later"));
    assert!(
        runtime
            .next(frame::CALL)
            .text("deadline")
            .unwrap()
            .starts_with("2027-01-01T00:00:0")
    );
    drop(setup.client().0.call(call("new client")));
    assert!(
        runtime
            .next(frame::CALL)
            .text("deadline")
            .unwrap()
            .starts_with("2027-01-01T00:00:0")
    );
}

#[test]
fn a_client_that_never_introduces_itself_is_disconnected() {
    let setup = Setup::new();
    let _runtime = setup.accept("one");
    let mut silent = endpoint(&setup.directory, "down").connect().unwrap();
    silent.set_read_timeout(SHORT).unwrap();
    assert_eq!(Frame::read(&mut silent).unwrap(), None);
}

/// Keeps one file as the Runtime would. It is busy for every third request.
fn keep_file(mut runtime: Runtime, mut file: Vec<u8>) -> std::thread::JoinHandle<Vec<u8>> {
    std::thread::spawn(move || {
        for count in 1.. {
            let request = match Frame::read(&mut runtime.0) {
                Ok(Some(request)) if request.kind != frame::PING => request,
                Ok(Some(_)) => continue,
                _ => break,
            };
            let id = json!(request.text("requestId"));
            if count % 3 == 0 {
                let error = json!({"code": "RESOURCE_EXHAUSTED", "message": "busy", "execution": "not_started"});
                runtime.send(frame::RESPONSE, json!({"requestId": id, "status": "error", "error": error}));
                continue;
            }
            let offset = request.body["offset"].as_u64().unwrap() as usize;
            let result;
            let content = if request.kind == frame::WRITE_FILE {
                let part = request.content.expect("a part comes with its content");
                assert_eq!(
                    request.body.contains_key("fileId"),
                    offset > 0,
                    "only the first part starts a file"
                );
                if offset == 0 {
                    file.clear();
                }
                file.resize(file.len().max(offset + part.len()), 0);
                file[offset..offset + part.len()].copy_from_slice(&part);
                result = json!({"fileId": "f-1"});
                None
            } else {
                assert_eq!(request.kind, frame::READ_FILE);
                assert_eq!(request.body["fileId"], "f-1");
                let end = file.len().min(offset + frame::MAX_CONTENT_BYTES);
                result = json!({"eof": end == file.len()});
                Some(file[offset.min(end)..end].to_vec().into())
            };
            let mut answer = Frame::new(frame::RESPONSE, json!({"requestId": id, "status": "ok", "result": result}));
            answer.content = content;
            answer.write(&mut runtime.0).unwrap();
        }
        file
    })
}

#[test]
fn files_of_every_size_arrive_unchanged_in_both_directions() {
    let part = frame::MAX_CONTENT_BYTES;
    for size in [0, 1, part - 1, part, part + 1, 9 * part + 7] {
        let setup = Setup::new();
        let runtime = keep_file(setup.accept("one"), Vec::new());
        let (client, _) = setup.client();
        let bytes: Vec<u8> = (0..size).map(|i| (i * 31 % 251) as u8).collect();
        let until = Instant::now() + SHORT;
        let id = client.upload(&mut bytes.as_slice(), size as u64, until).unwrap();
        assert_eq!(id, "f-1");
        let mut copy = Vec::new();
        client.download(&id, size as u64, &mut copy, until).unwrap();
        assert!(copy == bytes, "{size} bytes came back different");
        client.close();
        drop(setup);
        drop(runtime);
    }
}

#[test]
fn transfers_say_why_they_fail() {
    let setup = Setup::new();
    let _runtime = keep_file(setup.accept("one"), vec![7; 10]);
    let (client, _) = setup.client();
    let until = Instant::now() + SHORT;
    let changed = Err("the file changed while it was read".to_owned());
    assert_eq!(client.download("f-1", 11, &mut Vec::new(), until), changed);
    assert_eq!(client.upload(&mut [0u8; 10].as_slice(), 11, until).map(|_| ()), changed);

    let setup = Setup::new();
    let _silent = setup.accept("one");
    let (client, _) = setup.client();
    let late = client.download("f-1", 10, &mut Vec::new(), Instant::now() + Duration::from_millis(20));
    assert_eq!(late, Err("there was no time left".to_owned()));
}
