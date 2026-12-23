//! Where the program connects to. The secret of an agent must not end up anywhere else by accident.

use std::io::{ErrorKind, Read, Write};
use std::net::{Ipv4Addr, TcpListener};
use std::process::{Command, Stdio};
use std::time::Duration;

use serde_json::json;

/// What reached a listener that the general variable, or `--endpoint`, points to.
fn received(arguments: &[&str], variable: bool) -> Option<String> {
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let endpoint = format!("tcp:{}", listener.local_addr().unwrap());
    let folder = std::env::temp_dir().join(format!("runtime-mcp-{}", runtime_client::new_id()));
    let mut command = Command::new(env!("CARGO_BIN_EXE_runtime-mcp"));
    command
        .args(arguments)
        .env("HOME", &folder)
        .env_remove("AGENT_RUNTIME_ENDPOINT");
    if variable {
        command.env("AGENT_RUNTIME_ENDPOINT", &endpoint);
    } else {
        command.args(["--endpoint", &endpoint]);
    }
    let mut program = command.stdin(Stdio::piped()).stdout(Stdio::piped()).spawn().unwrap();
    let peer = std::thread::spawn(move || {
        listener.set_nonblocking(true).unwrap();
        for _ in 0..30 {
            match listener.accept() {
                Ok((mut stream, _)) => {
                    stream.set_nonblocking(false).unwrap();
                    stream.set_read_timeout(Some(Duration::from_secs(5))).unwrap();
                    let mut bytes = [0; 512];
                    let count = stream.read(&mut bytes).unwrap();
                    return Some(String::from_utf8_lossy(&bytes[..count]).into_owned());
                }
                Err(error) => assert_eq!(error.kind(), ErrorKind::WouldBlock),
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        None
    });
    let mut input = program.stdin.take().unwrap();
    for message in [
        json!({"jsonrpc": "2.0", "id": 1, "method": "initialize", "params": {}}),
        json!({"jsonrpc": "2.0", "method": "notifications/initialized"}),
        json!({"jsonrpc": "2.0", "id": 2, "method": "tools/list"}),
    ] {
        writeln!(input, "{message}").unwrap();
    }
    let received = peer.join().unwrap();
    let _ = program.kill();
    let _ = program.wait();
    let _ = std::fs::remove_dir_all(&folder);
    received
}

#[test]
fn an_agent_in_another_app_does_not_follow_the_general_variable() {
    assert_eq!(received(&["--pair"], true), None);
}

#[test]
fn an_agent_in_another_app_follows_an_address_it_was_given_on_purpose() {
    assert!(received(&["--pair"], false).unwrap().contains("secret"));
}

#[test]
fn a_guest_follows_the_general_variable_and_the_option() {
    for variable in [true, false] {
        let first = received(&[], variable).unwrap();
        assert!(first.contains("hello") && !first.contains("secret"), "{first}");
    }
}
