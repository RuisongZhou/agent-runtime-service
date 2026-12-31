//! Microdroid payload for the AVF device test. Runs the real Guest Bridge in a virtual machine
//! started by the Android Virtualization Framework, next to a stand-in for the Harness.
//!
//! Microdroid does not let a payload connect to the host, so the Bridge waits for the Runtime on [`BRIDGE_PORT`].
//! The test sends calls to [`HARNESS_PORT`], and they come back to the host through the Bridge.

use std::io;
use std::os::unix::net::UnixStream;
use std::time::{Duration, Instant};

use guest_bridge::{Bridge, Config};
use runtime_client::{Call, Client, Context, Endpoint, Frame, Listener, Stream, Upload};
use serde_json::{Value, json};

const BRIDGE_PORT: u32 = 7100;
const HARNESS_PORT: u32 = 7200;

/// Entry point defined by the Microdroid payload API.
#[unsafe(no_mangle)]
pub extern "C" fn AVmPayload_main() -> i32 {
    match run() {
        Ok(()) => 0,
        Err(error) => {
            eprintln!("avf-payload: {error}");
            1
        }
    }
}

fn listen(port: u32) -> io::Result<Listener> {
    Endpoint::Vsock {
        cid: libc::VMADDR_CID_ANY,
        port,
    }
    .listen()
}

fn run() -> io::Result<()> {
    let bridge = Bridge::new(Config {
        connect_wait: Duration::from_secs(60),
        ..Config::default()
    });
    let runtime = listen(BRIDGE_PORT)?;
    let harness = listen(HARNESS_PORT)?;
    let upstream = bridge.clone();
    std::thread::spawn(move || upstream.run_upstream(runtime));
    notify_ready();
    loop {
        let (commands, _) = harness.accept()?;
        // A socket pair instead of a path, because a payload has no writable directory by default.
        let (client, server) = UnixStream::pair()?;
        let local = bridge.clone();
        std::thread::spawn(move || local.serve(Stream::from_fd(server)));
        std::thread::spawn(move || {
            if let Err(error) = act_as_harness(commands, Stream::from_fd(client)) {
                eprintln!("avf-payload: {error}");
            }
        });
    }
}

/// Performs the calls described by `call` frames and returns each response envelope. A `transfer` frame
/// asks for files instead.
fn act_as_harness(mut commands: Stream, bridge: Stream) -> io::Result<()> {
    let (client, _notices) = Client::open(bridge, "avf-payload").map_err(io::Error::other)?;
    while let Some(command) = Frame::read(&mut commands)? {
        let text = |key: &str| command.text(key).unwrap_or_default().to_owned();
        if command.kind == "transfer" {
            let number = |key| command.body.get(key).and_then(Value::as_u64).unwrap_or_default();
            let report = transfer(&client, &text("service"), number("bytes"), number("rounds"));
            let report = report.unwrap_or_else(|reason| json!({"error": reason}));
            Frame::new("transferred", report).write(&mut commands)?;
            continue;
        }
        let response = client
            .call(Call {
                service: text("service"),
                capability: text("capability"),
                version: "1.0".to_owned(),
                data: command.body.get("data").cloned().unwrap_or(json!({})),
                context: Context {
                    session_id: command.text("session").map(str::to_owned),
                    project_id: None,
                },
                idempotency_key: None,
                files: Vec::new(),
                timeout: Duration::from_secs(20),
            })
            .wait();
        Frame::new("response", Value::Object(response.body)).write(&mut commands)?;
    }
    Ok(())
}

/// Gets a file from a Service and hands the same bytes back, several times. The Service tells the digest
/// of what it gave and of what it got.
fn transfer(client: &Client, service: &str, bytes: u64, rounds: u64) -> Result<Value, String> {
    let until = Instant::now() + Duration::from_secs(120);
    let call = |capability: &str, data, files| {
        let call = Call {
            service: service.to_owned(),
            capability: capability.to_owned(),
            version: "1.0".to_owned(),
            data,
            context: Context::default(),
            idempotency_key: None,
            files,
            timeout: Duration::from_secs(20),
        };
        client.call(call).wait().body
    };
    let given = call("file.get", json!({"bytes": bytes}), Vec::new());
    let file = given["files"][0]["fileId"].as_str().ok_or("no file")?;
    let mut content = Vec::with_capacity(bytes as usize);
    let (mut got, mut received, mut sent) = (Vec::new(), Vec::new(), Vec::new());
    for _ in 0..rounds {
        content.clear();
        let started = Instant::now();
        client.download(file, bytes, &mut content, until)?;
        received.push(started.elapsed().as_millis() as u64);
        let started = Instant::now();
        let upload = Upload {
            file_id: client.upload(&mut content.as_slice(), bytes, until)?,
            name: "a.bin".to_owned(),
            size: bytes,
            mime_type: None,
        };
        sent.push(started.elapsed().as_millis() as u64);
        let answer = call("file.put", json!({"doc": "a.bin"}), vec![upload]);
        got.push(answer["result"]["data"]["doc"][0]["sha256"].clone());
    }
    let given = &given["result"]["data"]["sha256"];
    Ok(json!({"given": given, "got": got, "receivedMillis": received, "sentMillis": sent}))
}

/// Looked up at run time, so the payload links without the Microdroid libraries.
fn notify_ready() {
    // SAFETY: both strings are terminated, and the function takes no arguments and returns nothing.
    unsafe {
        let library = libc::dlopen(c"libvm_payload.so".as_ptr(), libc::RTLD_NOW);
        let symbol = libc::dlsym(library, c"AVmPayload_notifyPayloadReady".as_ptr());
        if symbol.is_null() {
            eprintln!("avf-payload: not running in Microdroid");
        } else {
            std::mem::transmute::<*mut libc::c_void, extern "C" fn()>(symbol)();
        }
    }
}
