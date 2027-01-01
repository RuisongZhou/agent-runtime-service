//! How a machine gets access and keeps it, against a scripted program at the address of the Runtime.

use std::path::{Path, PathBuf};
use std::process::{Child, Command, Stdio};
use std::time::{Duration, Instant};

use guest_bridge::{Bridge, Config, PairedLink};
use hmac::{Hmac, Mac};
use runtime_client::frame::{self, Frame};
use runtime_client::{Client, ConnectError, Endpoint, Listener, Stream};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

const SHORT: Duration = Duration::from_secs(5);

struct Machine {
    directory: PathBuf,
    host: Listener,
}

impl Drop for Machine {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.directory);
    }
}

fn endpoint(directory: &Path, name: &str) -> Endpoint {
    Endpoint::Unix(directory.join(name).to_str().unwrap().to_owned())
}

impl Machine {
    fn new() -> Self {
        let directory = PathBuf::from(format!("/tmp/ars-{}", &runtime_client::new_id()[..8]));
        std::fs::create_dir_all(&directory).unwrap();
        let host = endpoint(&directory, "up").listen().unwrap();
        Self { directory, host }
    }

    fn start(&self) {
        let bridge = Bridge::new(Config {
            min_backoff: Duration::from_millis(5),
            max_backoff: Duration::from_millis(20),
            ..Config::default()
        });
        let link = PairedLink::new(endpoint(&self.directory, "up"), "vm".to_owned(), self.credential());
        let local = endpoint(&self.directory, "down").listen().unwrap();
        let host = bridge.clone();
        std::thread::spawn(move || host.run_upstream(link));
        std::thread::spawn(move || bridge.run_local(&local));
    }

    fn credential(&self) -> PathBuf {
        self.directory.join("state/credential")
    }

    fn accept(&self) -> Peer {
        let (stream, _) = self.host.accept().unwrap();
        stream.set_read_timeout(SHORT).unwrap();
        Peer(stream)
    }

    /// What a program in the machine is told while there is no access.
    fn refusal(&self) -> (String, String) {
        match Client::open(endpoint(&self.directory, "down").connect().unwrap(), "test") {
            Err(ConnectError::Refused { code, reason }) => (code.unwrap(), reason),
            _ => panic!("the machine has no access"),
        }
    }
}

/// The program at the address of the Runtime.
struct Peer(Stream);

fn mac(secret: &str, text: String) -> String {
    let mut mac = Hmac::<Sha256>::new_from_slice(&Sha256::digest(secret)).unwrap();
    mac.update(text.as_bytes());
    mac.finalize().into_bytes().iter().map(|b| format!("{b:02x}")).collect()
}

impl Peer {
    fn next(&mut self, kind: &str) -> Frame {
        let frame = Frame::read(&mut self.0).unwrap().unwrap();
        assert_eq!(frame.kind, kind);
        frame
    }

    fn send(&mut self, kind: &str, body: Value) {
        Frame::new(kind, body).write(&mut self.0).unwrap();
    }

    fn answer(&mut self, status: Value) {
        self.send(frame::PAIR_RESULT, status);
    }

    /// Goes through the proof as the Runtime does.
    fn prove(&mut self, secret: &str) -> Frame {
        let request = self.next(frame::IDENTIFY);
        assert_eq!(request.text("key").unwrap(), mac(secret, "id".to_owned()));
        let (theirs, own) = (request.text("nonce").unwrap(), "e".repeat(64));
        let proof = mac(secret, format!("runtime:{theirs}:{own}"));
        self.send(frame::PROOF, json!({"nonce": own, "proof": proof}));
        let expected = mac(secret, format!("client:{theirs}:{own}"));
        assert_eq!(self.next(frame::PROOF).text("proof").unwrap(), expected);
        request
    }

    fn welcome(&mut self) {
        self.next(frame::HELLO);
        self.send(
            frame::WELCOME,
            json!({
                "protocolVersion": "1", "instanceId": "one", "buildId": "test",
                "catalogRevision": "r1", "maxInFlight": 32, "time": "2026-12-22T02:00:00Z",
            }),
        );
    }
}

#[test]
fn the_secret_is_sent_once_and_the_user_sees_the_code() {
    let machine = Machine::new();
    machine.start();
    let request = {
        let mut runtime = machine.accept();
        let request = runtime.next(frame::PAIR);
        runtime.answer(json!({"status": "pending", "code": "012345"}));
        request
    };
    let secret = request.text("secret").unwrap();
    assert_eq!(request.text("name"), Some("vm"));
    let (code, reason) = machine.refusal();
    assert_eq!(code, "ACCESS_PENDING");
    assert!(reason.contains("012345"), "{reason}");
    assert!(!machine.credential().exists());

    let mut runtime = machine.accept();
    assert_eq!(runtime.prove(secret).body["renew"], false);
    runtime.answer(json!({"status": "expired"}));
    let mut runtime = machine.accept();
    assert_eq!(
        runtime.prove(secret).body["renew"],
        true,
        "nobody decided, so the user is asked again"
    );
    runtime.answer(json!({"status": "allowed"}));
    runtime.welcome();
    let (client, _) = Client::open(endpoint(&machine.directory, "down").connect().unwrap(), "test").unwrap();
    assert_eq!(client.welcome()["instanceId"], "one");
    assert_eq!(std::fs::read_to_string(machine.credential()).unwrap().trim(), secret);

    drop(runtime);
    machine.accept().prove(secret);
}

#[test]
fn a_busy_runtime_is_not_an_access_grant() {
    let machine = Machine::new();
    machine.start();
    let mut runtime = machine.accept();
    runtime.next(frame::PAIR);
    runtime.answer(json!({"status": "busy"}));
    let (code, reason) = machine.refusal();
    assert_eq!(code, "RESOURCE_EXHAUSTED");
    assert_eq!(reason, "the Runtime has too many requests or streams");
    assert!(!machine.credential().exists());
}

#[test]
fn whoever_got_the_first_request_cannot_use_it_later() {
    let machine = Machine::new();
    machine.start();
    // Another app has the address, and takes the request without telling the user.
    let mut other = machine.accept();
    let first = other.next(frame::PAIR).text("secret").unwrap().to_owned();
    drop(other);

    let mut runtime = machine.accept();
    assert_eq!(
        runtime.next(frame::IDENTIFY).text("key").unwrap(),
        mac(&first, "id".to_owned())
    );
    runtime.answer(json!({"status": "unknown"}));
    let second = machine.accept().next(frame::PAIR).text("secret").unwrap().to_owned();
    assert_ne!(first, second);
}

#[test]
fn a_machine_that_is_allowed_never_starts_over_by_itself() {
    let machine = Machine::new();
    let secret = "5".repeat(64);
    std::fs::create_dir_all(machine.credential().parent().unwrap()).unwrap();
    std::fs::write(machine.credential(), format!("{secret}\n")).unwrap();
    machine.start();
    let mut other = machine.accept();
    other.next(frame::IDENTIFY);
    other.answer(json!({"status": "unknown"}));
    drop(other);
    let (code, reason) = machine.refusal();
    assert_eq!(code, "PERMISSION_DENIED");
    assert!(reason.contains("state/credential"), "{reason}");

    let mut runtime = machine.accept();
    runtime.prove(&secret);
    runtime.answer(json!({"status": "allowed"}));
    runtime.welcome();
    Client::open(endpoint(&machine.directory, "down").connect().unwrap(), "test").unwrap();
}

struct Process(Child);

impl Drop for Process {
    fn drop(&mut self) {
        let _ = self.0.kill();
        let _ = self.0.wait();
    }
}

impl Process {
    fn signal(&self, signal: libc::c_int) {
        // SAFETY: the child is still ours, because nobody has waited for it.
        assert_eq!(unsafe { libc::kill(self.0.id() as libc::pid_t, signal) }, 0);
    }
}

/// Stopping the process looks the same from inside as suspending the machine: nothing runs, but the clock goes on.
#[test]
fn heartbeats_show_that_the_machine_is_awake_and_find_a_dead_connection_after_sleep() {
    let machine = Machine::new();
    let program = Command::new(env!("CARGO_BIN_EXE_guest-bridge"))
        .args(["--connect", &endpoint(&machine.directory, "up").to_string()])
        .args(["--listen", &endpoint(&machine.directory, "down").to_string()])
        .stderr(Stdio::null())
        .spawn()
        .unwrap();
    let program = Process(program);
    let mut runtime = machine.accept();
    runtime.0.set_read_timeout(Duration::from_secs(8)).unwrap();
    runtime.welcome();
    let connected = Instant::now();
    runtime.next(frame::PING);
    runtime.send(frame::PONG, json!({}));
    assert!(connected.elapsed() < Duration::from_secs(7), "{:?}", connected.elapsed());

    let sleep = || {
        program.signal(libc::SIGSTOP);
        std::thread::sleep(Duration::from_millis(3500));
        program.signal(libc::SIGCONT);
        Instant::now()
    };
    let awake = sleep();
    runtime.next(frame::PING);
    assert!(
        awake.elapsed() < Duration::from_secs(1),
        "it asks at once: {:?}",
        awake.elapsed()
    );
    runtime.send(frame::PONG, json!({}));
    runtime.next(frame::PING);
    runtime.send(frame::PONG, json!({}));

    let awake = sleep();
    runtime.next(frame::PING);
    // This time nobody answers, as when the packets of a connection that was closed meanwhile are lost.
    machine.accept().next(frame::HELLO);
    assert!(awake.elapsed() < Duration::from_secs(4), "{:?}", awake.elapsed());
}
