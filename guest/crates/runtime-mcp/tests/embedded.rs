use std::io::{BufRead, BufReader, Write};
use std::net::{Ipv4Addr, Shutdown, TcpListener};
use std::os::unix::net::UnixStream;
use std::time::Duration;

use runtime_client::{Context, Endpoint, Frame, frame};
use serde_json::{Value, json};

#[test]
fn embedded_session_lists_tools_and_releases_its_bridge_on_eof() {
    let timeout = Duration::from_secs(5);
    let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
    let endpoint = Endpoint::Tcp(listener.local_addr().unwrap().to_string());
    let (mut agent, server) = UnixStream::pair().unwrap();
    agent.set_read_timeout(Some(timeout)).unwrap();
    let worker = std::thread::spawn(move || {
        let input = BufReader::new(server.try_clone().unwrap());
        runtime_mcp::serve(input, server, endpoint, Context::default(), timeout, None);
    });
    let mut replies = BufReader::new(agent.try_clone().unwrap()).lines();
    let mut next = || serde_json::from_str::<Value>(&replies.next().unwrap().unwrap()).unwrap();
    writeln!(agent, "{}", json!({"jsonrpc":"2.0", "id":1, "method":"initialize"})).unwrap();
    assert_eq!(next()["result"]["serverInfo"]["name"], "agent-runtime");
    writeln!(agent, "{}", json!({"jsonrpc":"2.0", "id":2, "method":"tools/list"})).unwrap();
    let (mut bridge, _) = listener.accept().unwrap();
    bridge.set_read_timeout(Some(timeout)).unwrap();
    assert_eq!(Frame::read(&mut bridge).unwrap().unwrap().kind, frame::HELLO);
    Frame::new(frame::WELCOME, json!({"time":"2026-01-01T00:00:00Z"}))
        .write(&mut bridge)
        .unwrap();
    let list = Frame::read(&mut bridge).unwrap().unwrap();
    assert_eq!(list.kind, frame::DISCOVER);
    Frame::new(
        frame::RESPONSE,
        json!({"requestId":list.text("requestId"), "status":"ok", "result":{"services":[]}}),
    )
    .write(&mut bridge)
    .unwrap();
    assert_eq!(next()["result"]["tools"], json!([]));
    agent.shutdown(Shutdown::Write).unwrap();
    worker.join().unwrap();
    assert!(Frame::read(&mut bridge).unwrap().is_none());
}
