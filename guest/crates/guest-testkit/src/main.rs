//! Test support only, never part of a guest image that ships.
//!
//! `serve` runs commands for whoever connects, which lets a test script drive a virtual machine that
//! has no shell. `run` is the other end. `bench` measures calls through the Bridge.

use std::fs::File;
use std::io::{BufRead, BufReader, Read, Write};
use std::process::{Command, ExitCode, Stdio};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

use runtime_client::{Call, Client, Context, Endpoint, Frame, Notice, Stream, Upload};
use serde_json::{Value, json};

const USAGE: &str = "\
usage: guest-testkit serve ENDPOINT
       guest-testkit run ENDPOINT COMMAND [ARGUMENT...]
       guest-testkit bench ENDPOINT SERVICE COUNT THREADS [BYTES]
       guest-testkit bench-events ENDPOINT SERVICE COUNT
       guest-testkit bench-files ENDPOINT SERVICE COUNT BYTES
";

fn main() -> ExitCode {
    let arguments: Vec<String> = std::env::args().skip(1).collect();
    let words: Vec<&str> = arguments.iter().map(String::as_str).collect();
    let result = match words.as_slice() {
        ["serve", endpoint] => serve(endpoint),
        ["run", endpoint, command @ ..] if !command.is_empty() => run(endpoint, command),
        ["bench", endpoint, service, count, threads, rest @ ..] => {
            bench(endpoint, service, count, threads, rest.first().unwrap_or(&"0"))
        }
        ["bench-events", endpoint, service, count] => bench_events(endpoint, service, count),
        ["bench-files", endpoint, service, count, bytes] => bench_files(endpoint, service, count, bytes),
        _ => Err(USAGE.into()),
    };
    result.unwrap_or_else(|error| {
        eprintln!("{error}");
        ExitCode::from(125)
    })
}

type Outcome = Result<ExitCode, Box<dyn std::error::Error>>;

fn serve(endpoint: &str) -> Outcome {
    let listener = endpoint.parse::<Endpoint>()?.listen()?;
    loop {
        let (stream, _) = listener.accept()?;
        std::thread::spawn(move || {
            if let Err(error) = execute(stream) {
                eprintln!("guest-testkit: {error}");
            }
        });
    }
}

fn execute(mut stream: Stream) -> Result<(), Box<dyn std::error::Error>> {
    let request = Frame::read(&mut stream)?.ok_or("no command")?;
    let command: Vec<String> = serde_json::from_value(request.body["command"].clone())?;
    let mut child = Command::new(&command[0])
        .args(&command[1..])
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::inherit())
        .spawn()?;
    let mut input = child.stdin.take().ok_or("no input")?;
    let output = BufReader::new(child.stdout.take().ok_or("no output")?);
    let mut writer = stream.try_clone()?;
    let child = Arc::new(Mutex::new(child));
    let owner = Arc::clone(&child);
    std::thread::spawn(move || {
        while let Ok(Some(frame)) = Frame::read(&mut stream) {
            match frame.text("text") {
                Some(text) if input.write_all(text.as_bytes()).is_ok() => {}
                _ => return, // The end of the input closes the pipe.
            }
        }
        // The other side is gone, for example because the test was aborted.
        let _ = owner.lock().unwrap().kill();
    });
    for line in output.lines() {
        Frame::new("output", json!({"text": line?})).write(&mut writer)?;
    }
    let status = child.lock().unwrap().wait()?;
    Frame::new("exit", json!({"code": status.code().unwrap_or(124)})).write(&mut writer)?;
    Ok(())
}

fn run(endpoint: &str, command: &[&str]) -> Outcome {
    let mut stream = endpoint.parse::<Endpoint>()?.connect()?;
    Frame::new("run", json!({"command": command})).write(&mut stream)?;
    let mut writer = stream.try_clone()?;
    std::thread::spawn(move || {
        let mut input = std::io::stdin();
        let mut buffer = [0u8; 4096];
        while let Ok(count @ 1..) = input.read(&mut buffer) {
            let text = String::from_utf8_lossy(&buffer[..count]);
            if Frame::new("input", json!({"text": text})).write(&mut writer).is_err() {
                return;
            }
        }
        let _ = Frame::new("input", json!({})).write(&mut writer);
    });
    while let Some(frame) = Frame::read(&mut stream)? {
        if let Some(text) = frame.text("text") {
            println!("{text}");
        } else if let Some(code) = frame.body.get("code").and_then(Value::as_u64) {
            return Ok(ExitCode::from(code as u8));
        }
    }
    Err("the guest went away".into())
}

fn open(endpoint: &str) -> Result<(Client, std::sync::mpsc::Receiver<Notice>), Box<dyn std::error::Error>> {
    Ok(Client::open(endpoint.parse::<Endpoint>()?.connect()?, "guest-testkit")?)
}

fn request(service: &str, capability: &str, data: Value) -> Call {
    Call {
        service: service.to_owned(),
        capability: capability.to_owned(),
        version: "1.0".to_owned(),
        data,
        context: Context::default(),
        idempotency_key: None,
        files: Vec::new(),
        timeout: Duration::from_secs(30),
    }
}

/// Every thread sends its next call when the previous one was answered.
fn bench(endpoint: &str, service: &str, count: &str, threads: &str, bytes: &str) -> Outcome {
    let (count, threads, bytes): (usize, usize, usize) = (count.parse()?, threads.parse()?, bytes.parse()?);
    let (client, _notices) = open(endpoint)?;
    let call = request(service, "echo", json!({"text": "x".repeat(bytes)}));
    // The first call may bind the Service.
    let started = Instant::now();
    client.call(call.clone()).wait();
    let first = started.elapsed();
    let started = Instant::now();
    let (mut samples, mut failures) = (Vec::with_capacity(count * threads), 0);
    std::thread::scope(|scope| {
        let workers: Vec<_> = (0..threads)
            .map(|_| {
                scope.spawn(|| {
                    (0..count)
                        .map(|_| {
                            let started = Instant::now();
                            let ok = client.call(call.clone()).wait().error_code().is_none();
                            (started.elapsed(), ok)
                        })
                        .collect::<Vec<_>>()
                })
            })
            .collect();
        for (elapsed, ok) in workers.into_iter().flat_map(|worker| worker.join().unwrap()) {
            samples.push(elapsed);
            failures += usize::from(!ok);
        }
    });
    let mut report = summary(samples, started.elapsed());
    report["firstCallMicros"] = json!(first.as_micros() as u64);
    report["failures"] = json!(failures);
    report["threads"] = json!(threads);
    report["bytes"] = json!(bytes);
    println!("{report}");
    Ok(ExitCode::SUCCESS)
}

/// Gaps between arrivals of an unpaced stream. Clocks of host and guest cannot be compared.
fn bench_events(endpoint: &str, service: &str, count: &str) -> Outcome {
    let count: u64 = count.parse()?;
    let (client, notices) = open(endpoint)?;
    client
        .call(request(service, "watch", json!({"count": count, "intervalMillis": 1})))
        .wait();
    let started = Instant::now();
    let (mut last, mut previous, mut gaps, mut samples) = (started, 0, 0, Vec::new());
    for notice in notices {
        match notice {
            Notice::Event(event) => {
                client.acknowledge(&event);
                let sequence = event["sequence"].as_u64().unwrap_or_default();
                gaps += u64::from(sequence != previous + 1);
                previous = sequence;
                samples.push(last.elapsed());
                last = Instant::now();
            }
            Notice::SubscriptionClosed(_) | Notice::Disconnected => break,
            _ => {}
        }
    }
    let mut report = summary(samples, started.elapsed());
    report["gaps"] = json!(gaps);
    println!("{report}");
    Ok(ExitCode::SUCCESS)
}

/// Transfers a whole file again and again. Only the transfer counts, not what the Service does with the file.
fn bench_files(endpoint: &str, service: &str, count: &str, bytes: &str) -> Outcome {
    let (count, bytes): (usize, u64) = (count.parse()?, bytes.parse()?);
    let (client, _notices) = open(endpoint)?;
    let until = || Instant::now() + Duration::from_secs(120);
    let mut report = json!({"bytes": bytes});
    let mut record = |name: &str, samples: Vec<Duration>| {
        let total = samples.iter().sum();
        report[name] = summary(samples, total);
        report[name]["mebibytesPerSecond"] = json!((bytes as f64 * count as f64 / 1_048_576.0 / total.as_secs_f64()).round());
    };
    let answer = client.call(request(service, "file.get", json!({"bytes": bytes}))).wait();
    let file = answer.body["files"][0]["fileId"].as_str().ok_or("no file")?.to_owned();
    // From file to file, like an Agent.
    let path = std::env::temp_dir().join(runtime_client::new_id());
    let mut copy = File::options().read(true).write(true).create_new(true).open(&path)?;
    std::fs::remove_file(&path)?;
    let mut samples = Vec::with_capacity(count);
    for _ in 0..count {
        let started = Instant::now();
        client.download(&file, bytes, &mut copy, until())?;
        samples.push(started.elapsed());
    }
    record("received", samples);
    let mut samples = Vec::with_capacity(count);
    for _ in 0..count {
        let started = Instant::now();
        let file = client.upload(&copy, bytes, until())?;
        samples.push(started.elapsed());
        // An upload only goes away with a call that takes it, and the space is limited.
        let mut call = request(service, "nothing", json!({}));
        call.files.push(Upload {
            file_id: file,
            name: "a".to_owned(),
            size: bytes,
            mime_type: None,
        });
        client.call(call).wait();
    }
    record("sent", samples);
    println!("{report}");
    Ok(ExitCode::SUCCESS)
}

fn summary(mut samples: Vec<Duration>, total: Duration) -> Value {
    samples.sort();
    let at = |share: f64| {
        samples
            .get(((samples.len() as f64 * share) as usize).min(samples.len().saturating_sub(1)))
            .map(|d| d.as_micros() as u64)
    };
    json!({
        "count": samples.len(),
        "p50Micros": at(0.50), "p95Micros": at(0.95), "p99Micros": at(0.99), "maxMicros": at(1.0),
        "perSecond": (samples.len() as f64 / total.as_secs_f64()).round(),
    })
}
