use std::process::ExitCode;

use guest_bridge::{Bridge, Config, PairedLink, log};
use runtime_client::{DEFAULT_ENDPOINT, Endpoint};

const USAGE: &str = "\
Connects clients inside this guest to the RuntimeService on the host.

usage: guest-bridge (--connect ENDPOINT | --accept ENDPOINT) [--listen ENDPOINT]
                    [--credential PATH] [--name NAME]

  --connect     dial the host and dial again when the connection ends. tcp:gateway:7100 reaches the
                Runtime itself over the network of a virtual machine, vsock:2:7100 a component of
                the host that hands the connection over
  --accept      wait for a host that dials, for example vsock:any:7100
  --listen      endpoint for local clients, default unix:/run/agent-runtime/bridge.sock

Over tcp the user has to allow this machine once, in the app of the Runtime. Until then the log and
runtime-cli show the pairing code.

  --credential  file with the secret of this machine, created on first use. It has to survive a
                restart, default /var/lib/agent-runtime/credential
  --name        shown to the user, by default the host name
";

const DEFAULT_CREDENTIAL: &str = "/var/lib/agent-runtime/credential";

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
    let (mut credential, mut name) = (DEFAULT_CREDENTIAL.to_owned(), None);
    let mut arguments = std::env::args().skip(1);
    while let Some(option) = arguments.next() {
        let value = arguments.next().ok_or(USAGE)?;
        match option.as_str() {
            "--connect" => upstream = Some((value.parse::<Endpoint>()?, false)),
            "--accept" => upstream = Some((value.parse()?, true)),
            "--listen" => local = value.parse()?,
            "--credential" => credential = value,
            "--name" => name = Some(value),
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
    } else if matches!(upstream, Endpoint::Tcp(_)) {
        let name = name.unwrap_or_else(host_name);
        let link = PairedLink::new(upstream, name, credential.into());
        std::thread::spawn(move || host.run_upstream(link));
    } else {
        std::thread::spawn(move || host.run_upstream(upstream));
    }
    bridge.run_local(&listener)
}

fn host_name() -> String {
    let name = std::fs::read_to_string("/proc/sys/kernel/hostname").unwrap_or_default();
    name.trim().to_owned()
}
