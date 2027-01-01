//! Command line client. Prints one JSON object per line, so scripts and Harness hooks can use it.

use std::process::ExitCode;
use std::sync::mpsc::Receiver;
use std::time::Duration;

use runtime_client::{Call, Client, Context, DEFAULT_ENDPOINT, ENDPOINT_VARIABLE, Endpoint, Notice, Response, Status};
use serde_json::{Map, Value, json};

const USAGE: &str = "\
usage: runtime-cli [--endpoint ENDPOINT] COMMAND

  discover [--service ID] [--capability ID] [--full] [--refresh]
  call SERVICE CAPABILITY VERSION [JSON]
       [--session ID] [--project ID] [--key KEY] [--timeout MS] [--events COUNT]
  health SERVICE
  cancel-job SERVICE JOB [--session ID] [--project ID]
  watch    print catalog notices until interrupted
  info     print what the Runtime reported on connection

The endpoint defaults to $RUNTIME_ENDPOINT, then unix:/run/agent-runtime/bridge.sock.
Exit status: 0 ok or accepted, 1 error, 2 usage or connection problem, 3 result unknown.
";

struct Arguments {
    positional: Vec<String>,
    options: Map<String, Value>,
}

fn parse(arguments: impl Iterator<Item = String>) -> Result<Arguments, String> {
    let mut parsed = Arguments {
        positional: Vec::new(),
        options: Map::new(),
    };
    let mut arguments = arguments;
    while let Some(argument) = arguments.next() {
        match argument.strip_prefix("--") {
            Some(flag @ ("full" | "refresh")) => drop(parsed.options.insert(flag.to_owned(), json!(true))),
            Some(name @ ("endpoint" | "service" | "capability" | "session" | "project" | "key" | "timeout" | "events")) => {
                let value = arguments.next().ok_or_else(|| format!("--{name} needs a value"))?;
                parsed.options.insert(name.to_owned(), json!(value));
            }
            Some(_) => return Err(format!("unknown option {argument}\n\n{USAGE}")),
            None => parsed.positional.push(argument),
        }
    }
    Ok(parsed)
}

impl Arguments {
    fn text(&self, name: &str) -> Option<String> {
        self.options.get(name).and_then(Value::as_str).map(str::to_owned)
    }

    fn number(&self, name: &str) -> Result<Option<u64>, String> {
        self.text(name)
            .map(|text| text.parse().map_err(|_| format!("--{name} must be a number")))
            .transpose()
    }

    fn context(&self) -> Context {
        Context {
            session_id: self.text("session"),
            project_id: self.text("project"),
        }
    }
}

fn main() -> ExitCode {
    match run() {
        Ok(code) => code,
        Err(message) => {
            eprintln!("{message}");
            ExitCode::from(2)
        }
    }
}

fn run() -> Result<ExitCode, String> {
    let arguments = parse(std::env::args().skip(1))?;
    let words: Vec<&str> = arguments.positional.iter().map(String::as_str).collect();
    if words.is_empty() {
        return Err(USAGE.to_owned());
    }
    let endpoint: Endpoint = arguments
        .text("endpoint")
        .or_else(|| std::env::var(ENDPOINT_VARIABLE).ok())
        .unwrap_or_else(|| DEFAULT_ENDPOINT.to_owned())
        .parse()?;
    let stream = endpoint.connect().map_err(|error| format!("{endpoint}: {error}"))?;
    let (client, notices) = Client::open(stream, "runtime-cli").map_err(|error| format!("{endpoint}: {error}"))?;
    let timeout = Duration::from_millis(arguments.number("timeout")?.unwrap_or(10_000));

    match words.as_slice() {
        ["info"] => {
            println!("{}", Value::Object(client.welcome()));
            Ok(ExitCode::SUCCESS)
        }
        ["discover"] => {
            let mut fields = json!({"detail": if arguments.options.contains_key("full") { "full" } else { "summary" }});
            if arguments.options.contains_key("refresh") {
                fields["refresh"] = json!(true);
            }
            for (option, key) in [("service", "serviceId"), ("capability", "capabilityId")] {
                if let Some(value) = arguments.text(option) {
                    fields["filter"][key] = json!(value);
                }
            }
            Ok(print(&client.discover(fields, timeout)))
        }
        ["call", service, capability, version, rest @ ..] if rest.len() <= 1 => {
            let data = rest.first().unwrap_or(&"{}");
            let pending = client.call(Call {
                service: (*service).to_owned(),
                capability: (*capability).to_owned(),
                version: (*version).to_owned(),
                data: serde_json::from_str(data).map_err(|error| format!("arguments are not JSON: {error}"))?,
                context: arguments.context(),
                idempotency_key: arguments.text("key"),
                files: Vec::new(),
                timeout,
            });
            let response = pending.wait();
            let code = print(&response);
            if let (Some(count), Some(_)) = (arguments.number("events")?, response.body.get("subscriptionRef")) {
                follow(&client, &notices, count);
            }
            Ok(code)
        }
        ["health", service] => Ok(print(&client.health(service, timeout))),
        ["cancel-job", service, job] => Ok(print(&client.cancel_job(service, job, &arguments.context(), timeout))),
        ["watch"] => {
            for notice in notices {
                match notice {
                    Notice::CatalogChanged(revision) => println!("{}", json!({"catalogChanged": revision})),
                    Notice::Renewed => println!("{}", json!({"connected": client.welcome()})),
                    Notice::Disconnected => break,
                    _ => {}
                }
            }
            Err("the connection was closed".to_owned())
        }
        _ => Err(USAGE.to_owned()),
    }
}

/// Prints events until `count` were received or the subscription ended.
fn follow(client: &Client, notices: &Receiver<Notice>, count: u64) {
    let mut left = count;
    while left > 0 {
        match notices.recv() {
            Ok(Notice::Event(event)) => {
                println!("{}", Value::Object(event.clone()));
                client.acknowledge(&event);
                left -= 1;
            }
            Ok(Notice::SubscriptionClosed(notice)) => {
                println!("{}", json!({"subscriptionClosed": notice}));
                return;
            }
            Ok(Notice::Disconnected) | Err(_) => return,
            Ok(_) => {}
        }
    }
}

fn print(response: &Response) -> ExitCode {
    println!("{}", Value::Object(response.body.clone()));
    ExitCode::from(match response.status {
        Status::Ok | Status::Accepted => 0,
        Status::Error => 1,
        Status::Unknown => 3,
    })
}
