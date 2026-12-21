use std::process::ExitCode;

use guest_bridge::{Bridge, Config, log};
use runtime_client::{DEFAULT_ENDPOINT, Endpoint};

const USAGE: &str = "\
Connects clients inside this guest to the AgentRuntimeService on the host.

usage: guest-bridge (--connect ENDPOINT | --accept ENDPOINT) [--listen ENDPOINT]

  --connect  dial the host, for example vsock:2:7100
  --accept   wait for the host to dial, for example vsock:any:7100 (AVF)
  --listen   endpoint for local clients, default unix:/run/agent-runtime/bridge.sock
";

fn main() -> ExitCode {
    match run() {
        Ok(()) => ExitCode::SUCCESS,
        Err(message) => {
            eprintln!("{message}");
            ExitCode::from(2)
        }
    }
}

fn run() -> Result<(), String> {
    let mut upstream = None;
    let mut local: Endpoint = DEFAULT_ENDPOINT.parse()?;
    let mut arguments = std::env::args().skip(1);
    while let Some(option) = arguments.next() {
        let mut endpoint = || arguments.next().ok_or(USAGE)?.parse::<Endpoint>();
        match option.as_str() {
            "--connect" => upstream = Some((endpoint()?, false)),
            "--accept" => upstream = Some((endpoint()?, true)),
            "--listen" => local = endpoint()?,
            _ => return Err(USAGE.to_owned()),
        }
    }
    let (upstream, accept) = upstream.ok_or(USAGE)?;
    if let Endpoint::Unix(path) = &local
        && let Some(directory) = std::path::Path::new(path).parent()
    {
        std::fs::create_dir_all(directory).map_err(|error| format!("{}: {error}", directory.display()))?;
    }
    let listener = local.listen().map_err(|error| format!("{local}: {error}"))?;
    log(&format!("listening on {local}, Runtime at {upstream}"));

    let bridge = Bridge::new(Config::default());
    let host = bridge.clone();
    if accept {
        let link = upstream.listen().map_err(|error| format!("{upstream}: {error}"))?;
        std::thread::spawn(move || host.run_upstream(link));
    } else {
        std::thread::spawn(move || host.run_upstream(upstream));
    }
    bridge.run_local(&listener).map_err(|error| format!("{local}: {error}"))
}
