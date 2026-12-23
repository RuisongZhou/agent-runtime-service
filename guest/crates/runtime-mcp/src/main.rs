use runtime_client::{Context, DEFAULT_ENDPOINT, ENDPOINT_VARIABLE, Endpoint};
use std::process::ExitCode;
use std::time::Duration;

const USAGE: &str = "\
usage: runtime-mcp [--endpoint ENDPOINT] [--session ID] [--project ID] [--timeout MS]

Speaks MCP on standard input and output. --session identifies the Agent and must be unique
among running Agents. Without it a new one is created for this process.
";

fn main() -> ExitCode {
    let (endpoint, context, timeout) = match configure() {
        Ok(config) => config,
        Err(message) => {
            eprintln!("{message}");
            return ExitCode::from(2);
        }
    };
    runtime_mcp::serve(std::io::stdin().lock(), std::io::stdout(), endpoint, context, timeout);
    ExitCode::SUCCESS
}

fn configure() -> Result<(Endpoint, Context, Duration), String> {
    let mut endpoint = std::env::var(ENDPOINT_VARIABLE).unwrap_or_else(|_| DEFAULT_ENDPOINT.to_owned());
    let mut context = Context {
        session_id: Some(format!("mcp-{}", runtime_client::new_id())),
        project_id: None,
    };
    let mut timeout = 60_000;
    let mut arguments = std::env::args().skip(1);
    while let Some(option) = arguments.next() {
        let value = arguments.next().ok_or(USAGE)?;
        match option.as_str() {
            "--endpoint" => endpoint = value,
            "--session" => context.session_id = Some(value),
            "--project" => context.project_id = Some(value),
            "--timeout" => timeout = value.parse().map_err(|_| "--timeout must be a number of milliseconds")?,
            _ => return Err(USAGE.to_owned()),
        }
    }
    Ok((endpoint.parse()?, context, Duration::from_millis(timeout)))
}
