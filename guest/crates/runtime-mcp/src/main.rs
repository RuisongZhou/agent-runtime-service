use runtime_client::pairing::Credential;
use runtime_client::{AGENT_ENDPOINT, Context, DEFAULT_ENDPOINT, ENDPOINT_VARIABLE, Endpoint};
use runtime_mcp::Pairing;
use std::path::PathBuf;
use std::process::ExitCode;
use std::time::Duration;

/// Many MCP clients give up after 60 seconds. Answering earlier lets the Agent see an unknown result and the
/// idempotency key instead of a bare client timeout.
const DEFAULT_TIMEOUT_MILLIS: u64 = 50_000;

const USAGE: &str = "\
usage: runtime-mcp [--endpoint ENDPOINT] [--session ID] [--project ID] [--timeout MS]
                   [--files DIR] [--pair [--credential PATH] [--name NAME]]

Speaks MCP on standard input and output. --session identifies the Agent and must be unique
among running Agents. Without it a new one is created for this process.

--timeout limits each tool call, by default to 50000. Keep it below the timeout of the MCP client,
or the Agent does not learn how the call ended.

--files is where files from Services are stored. They stay there. Without it they go to a temporary
directory, which is removed at the end.

--pair is for agents in another app of the device where the Runtime runs. The user has to allow
them in the app of the Runtime. The secret of the agent is created on first use and kept in
PATH, by default ~/.agent-runtime/credential. NAME is shown to the user.

ENDPOINT defaults to $RUNTIME_ENDPOINT, then unix:/run/agent-runtime/bridge.sock. With --pair
the variable is ignored and the default is the socket of the Runtime on the same device, because
the secret is sent there.
";

struct Config {
    endpoint: Endpoint,
    context: Context,
    timeout: Duration,
    files: Option<PathBuf>,
    pairing: Option<Pairing>,
}

fn main() -> ExitCode {
    let config = match configure() {
        Ok(config) => config,
        Err(message) => {
            eprintln!("{message}");
            return ExitCode::from(2);
        }
    };
    let (input, output) = (std::io::stdin().lock(), std::io::stdout());
    let Config {
        endpoint,
        context,
        timeout,
        files,
        pairing,
    } = config;
    match pairing {
        Some(pairing) => runtime_mcp::serve_paired(input, output, endpoint, context, timeout, files, pairing),
        None => runtime_mcp::serve(input, output, endpoint, context, timeout, files),
    }
    ExitCode::SUCCESS
}

fn configure() -> Result<Config, String> {
    let mut endpoint = None;
    let (mut pair, mut credential, mut name) = (false, None, None);
    let mut context = Context {
        session_id: Some(format!("mcp-{}", runtime_client::new_id())),
        project_id: None,
    };
    let mut timeout = DEFAULT_TIMEOUT_MILLIS;
    let mut files = None;
    let mut arguments = std::env::args().skip(1);
    while let Some(option) = arguments.next() {
        if option == "--pair" {
            pair = true;
            continue;
        }
        let value = arguments.next().ok_or(USAGE)?;
        match option.as_str() {
            "--endpoint" => endpoint = Some(value),
            "--session" => context.session_id = Some(value),
            "--project" => context.project_id = Some(value),
            "--timeout" => timeout = value.parse().map_err(|_| "--timeout must be a number of milliseconds")?,
            "--files" => files = Some(value.into()),
            "--credential" => credential = Some(value.into()),
            "--name" => name = Some(value),
            _ => return Err(USAGE.to_owned()),
        }
    }
    let pairing = if pair {
        let credential = credential
            .or_else(Credential::default_path)
            .ok_or("--credential is needed without a home directory")?;
        Some(Pairing { credential, name })
    } else if credential.is_some() || name.is_some() {
        return Err(USAGE.to_owned());
    } else {
        None
    };
    let endpoint = match endpoint {
        Some(endpoint) => endpoint,
        // The variable is for guests and may be inherited. The secret must not follow it to another machine.
        None if pair => AGENT_ENDPOINT.to_owned(),
        None => std::env::var(ENDPOINT_VARIABLE).unwrap_or_else(|_| DEFAULT_ENDPOINT.to_owned()),
    }
    .parse()?;
    Ok(Config {
        endpoint,
        context,
        timeout: Duration::from_millis(timeout),
        files,
        pairing,
    })
}
