//! Tools that take and return files, against a scripted Runtime.

use std::collections::HashMap;
use std::fs;
use std::io::{BufRead, BufReader, Write};
use std::net::{Ipv4Addr, Shutdown, TcpListener, TcpStream};
use std::os::unix::fs::PermissionsExt;
use std::os::unix::net::UnixStream;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::thread::JoinHandle;
use std::time::Duration;

use runtime_client::frame::{self, Encoding, Frame};
use runtime_client::{Context, Endpoint};
use serde_json::{Value, json};

const SOON: Duration = Duration::from_secs(8);

/// What the Runtime has. Calls answer with `returned`.
#[derive(Default)]
struct Script {
    returned: Value,
    contents: HashMap<String, Vec<u8>>,
    calls: Vec<Value>,
    refuse_uploads: bool,
}

struct Agent {
    script: Arc<Mutex<Script>>,
    input: UnixStream,
    output: BufReader<UnixStream>,
    adapter: Option<JoinHandle<()>>,
    /// For the files of the test itself.
    folder: PathBuf,
}

impl Agent {
    fn new(files: Option<&str>) -> Self {
        let folder = std::env::temp_dir().join(format!("ars-{}", &runtime_client::new_id()[..8]));
        fs::create_dir_all(&folder).unwrap();
        let listener = TcpListener::bind((Ipv4Addr::LOCALHOST, 0)).unwrap();
        let endpoint = Endpoint::Tcp(listener.local_addr().unwrap().to_string());
        let script = Arc::new(Mutex::new(Script::default()));
        let shared = Arc::clone(&script);
        std::thread::spawn(move || serve(listener.accept().unwrap().0, &shared));
        let (input, server) = UnixStream::pair().unwrap();
        input.set_read_timeout(Some(SOON)).unwrap();
        let files = files.map(|name| folder.join(name));
        let adapter = std::thread::spawn(move || {
            let input = BufReader::new(server.try_clone().unwrap());
            runtime_mcp::serve(input, server, endpoint, Context::default(), SOON, files);
        });
        Self {
            script,
            output: BufReader::new(input.try_clone().unwrap()),
            input,
            adapter: Some(adapter),
            folder,
        }
    }

    fn ask(&mut self, method: &str, params: Value) -> Value {
        writeln!(
            self.input,
            "{}",
            json!({"jsonrpc": "2.0", "id": 1, "method": method, "params": params})
        )
        .unwrap();
        let mut line = String::new();
        self.output.read_line(&mut line).unwrap();
        serde_json::from_str::<Value>(&line).unwrap()["result"].take()
    }

    fn call(&mut self, arguments: Value) -> Value {
        self.ask("tools/call", json!({"name": "docs__edit", "arguments": arguments}))
    }

    fn write(&self, name: &str, content: &[u8]) -> String {
        let path = self.folder.join(name);
        fs::create_dir_all(path.parent().unwrap()).unwrap();
        fs::write(&path, content).unwrap();
        path.to_str().unwrap().to_owned()
    }

    fn end(&mut self) {
        self.input.shutdown(Shutdown::Write).unwrap();
        self.adapter.take().unwrap().join().unwrap();
    }
}

impl Drop for Agent {
    fn drop(&mut self) {
        let _ = fs::remove_dir_all(&self.folder);
    }
}

fn serve(mut stream: TcpStream, script: &Mutex<Script>) {
    let file = json!({"type": "string", "x-file": {"accept": [".txt", ".bin"], "maxSize": 1_000_000}});
    let service = json!({"serviceId": "docs", "name": "Docs", "capabilities": [{
        "capabilityId": "edit", "capabilityVersion": "1.0", "name": "Edit", "retryPolicy": "unsafe", "mode": "unary",
        "inputSchema": {"type": "object", "properties": {"doc": file, "more": {"type": "array", "items": file}, "text": {"type": "string"}}},
    }]});
    while let Ok(Some(request)) = Frame::read(&mut stream) {
        let id = request.text("requestId").unwrap_or_default().to_owned();
        let mut part = None;
        let mut script = script.lock().unwrap();
        let body = match request.kind.as_str() {
            frame::HELLO => {
                let welcome = json!({"time": "2026-01-01T00:00:00Z", "encoding": "protobuf"});
                Frame::new(frame::WELCOME, welcome).write(&mut stream).unwrap();
                continue;
            }
            frame::DISCOVER => json!({"status": "ok", "result": {"services": [service]}}),
            frame::CALL => {
                script.calls.push(Value::Object(request.body));
                json!({"status": "ok", "result": {"done": true}, "files": script.returned})
            }
            frame::WRITE_FILE if script.refuse_uploads => {
                json!({"status": "error", "error": {"execution": "not_started", "code": "RESOURCE_LIMIT", "message": "no space"}})
            }
            frame::WRITE_FILE => {
                let known = request.text("fileId").map(str::to_owned);
                let file = known.unwrap_or_else(|| format!("up-{}", script.contents.len()));
                let part = request.part.unwrap();
                let offset = request.body["offset"].as_u64().unwrap() as usize;
                let stored = script.contents.entry(file.clone()).or_default();
                stored.resize(stored.len().max(offset + part.len()), 0);
                stored[offset..offset + part.len()].copy_from_slice(&part);
                json!({"status": "ok", "result": {"fileId": file}})
            }
            frame::READ_FILE => match script.contents.get(request.text("fileId").unwrap()) {
                Some(stored) => {
                    let offset = request.body["offset"].as_u64().unwrap() as usize;
                    let end = stored.len().min(offset + frame::MAX_PART_BYTES);
                    part = Some(stored[offset..end].to_vec().into());
                    json!({"status": "ok", "result": {"eof": end == stored.len()}})
                }
                None => {
                    json!({"status": "error", "error": {"execution": "not_started", "code": "FILE_UNAVAILABLE", "message": "gone"}})
                }
            },
            _ => continue,
        };
        let mut answer = Frame::new(frame::RESPONSE, body);
        answer.body.insert("requestId".to_owned(), json!(id));
        answer.part = part;
        if answer.encode_as(Encoding::Protobuf).write(&mut stream).is_err() {
            break;
        }
    }
}

fn mode(path: &Path) -> u32 {
    fs::metadata(path).unwrap().permissions().mode() & 0o777
}

#[test]
fn paths_become_uploads_and_only_names_reach_the_service() {
    let mut agent = Agent::new(None);
    let tools = agent.ask("tools/list", json!({}));
    let schema = &tools["tools"][0]["inputSchema"]["properties"];
    assert_eq!(
        schema["doc"]["description"],
        "Absolute path of a local file.\nAccepted: .txt, .bin.\nAt most 1000000 bytes."
    );
    assert!(!schema.to_string().contains("x-file"));

    let large: Vec<u8> = (0..700_000).map(|i| (i % 249) as u8).collect();
    let (one, two) = (agent.write("报告.txt", b"one"), agent.write("sub/报告.txt", b""));
    let big = agent.write("big.bin", &large);
    let result = agent.call(json!({"doc": one, "more": [two, big], "text": one}));
    assert_eq!(result["isError"], false, "{result}");

    let script = agent.script.lock().unwrap();
    let call = &script.calls[0];
    let names = json!({"doc": "报告.txt", "more": ["报告-2.txt", "big.bin"], "text": one});
    assert_eq!(call["payload"]["data"], names, "other parameters stay as they are");
    let files = call["files"].as_array().unwrap();
    let sent: HashMap<_, _> = files
        .iter()
        .map(|file| {
            let content = &script.contents[file["fileId"].as_str().unwrap()];
            assert_eq!(file["size"], content.len());
            (file["name"].as_str().unwrap(), content.as_slice())
        })
        .collect();
    assert_eq!(sent["报告.txt"], b"one");
    assert_eq!(sent["报告-2.txt"], b"");
    assert!(sent["big.bin"] == large);
}

#[test]
fn nothing_is_started_when_a_file_cannot_be_sent() {
    let mut agent = Agent::new(None);
    let folder = agent.folder.to_str().unwrap().to_owned();
    let (text, image) = (agent.write("a.txt", b"a"), agent.write("a.png", b"a"));
    let large = agent.write("large.txt", &vec![0; 1_000_001]);
    let many: Vec<_> = (0..9).map(|_| text.clone()).collect();
    for (arguments, reason) in [
        (json!({"doc": "a.txt"}), "doc must be the absolute path of a local file"),
        (json!({"doc": format!("{folder}/none.txt")}), "cannot be read"),
        (json!({"doc": folder}), "is not a file"),
        (json!({"doc": image}), "doc only takes .txt, .bin"),
        (json!({"doc": large}), "is larger than 1000000 bytes"),
        (json!({"more": many}), "8 files at most"),
    ] {
        let result = agent.call(arguments);
        let envelope = &result["structuredContent"];
        assert_eq!(result["isError"], true);
        assert_eq!(envelope["error"]["code"], "INVALID_REQUEST");
        assert_eq!(envelope["error"]["execution"], "not_started");
        assert!(envelope["error"]["message"].as_str().unwrap().contains(reason), "{envelope}");
    }
    assert!(
        agent.script.lock().unwrap().contents.is_empty(),
        "all files are checked before the first is sent"
    );

    agent.script.lock().unwrap().refuse_uploads = true;
    let result = agent.call(json!({"doc": text}));
    let error = &result["structuredContent"]["error"];
    assert_eq!(error["code"], "FILE_UNAVAILABLE");
    assert!(error["message"].as_str().unwrap().contains("no space"), "{error}");
    assert!(agent.script.lock().unwrap().calls.is_empty());
}

#[test]
fn returned_files_are_there_until_the_session_ends() {
    let mut agent = Agent::new(None);
    {
        let mut script = agent.script.lock().unwrap();
        script.contents.insert("f-1".into(), b"first".to_vec());
        script.contents.insert("f-2".into(), vec![5; 600_000]);
        script.returned = json!([
            {"fileId": "f-1", "name": "a.txt", "size": 5, "mimeType": "text/plain", "writable": true},
            {"fileId": "f-2", "name": "a.txt", "size": 600_000, "publicPath": "Download/a.txt"},
            {"fileId": "f-3", "name": "gone.txt", "size": 5},
            {"fileId": "f-4", "name": "huge.bin", "size": 64 * 1024 * 1024 + 1},
        ]);
    }
    let result = agent.call(json!({}));
    assert_eq!(result["isError"], false, "the call itself succeeded");
    let envelope = &result["structuredContent"];
    assert_eq!(envelope["result"], json!({"done": true}));
    assert!(envelope["filesNote"].as_str().unwrap().contains("copies"));
    let files = envelope["files"].as_array().unwrap();
    let paths: Vec<PathBuf> = files[..2].iter().map(|file| file["path"].as_str().unwrap().into()).collect();
    assert_eq!(
        files[0],
        json!({"name": "a.txt", "size": 5, "mimeType": "text/plain", "path": paths[0], "original": false})
    );
    assert_ne!(paths[0], paths[1]);
    assert_eq!(fs::read(&paths[0]).unwrap(), b"first");
    assert!(fs::read(&paths[1]).unwrap() == vec![5; 600_000]);
    assert_eq!(mode(&paths[0]), 0o600);
    let session = paths[0].ancestors().nth(2).unwrap();
    assert_eq!(mode(session), 0o700);
    assert_eq!(
        files[2],
        json!({"name": "gone.txt", "size": 5, "problem": "the file is not available any more"})
    );
    assert!(files[3]["problem"].as_str().unwrap().contains("larger than"));

    agent.end();
    assert!(!session.exists());
}

#[test]
fn files_stay_in_a_directory_the_user_chose() {
    let mut agent = Agent::new(Some("kept/here"));
    {
        let mut script = agent.script.lock().unwrap();
        script.contents.insert("f-1".into(), Vec::new());
        script.returned = json!([{"fileId": "f-1", "name": "../empty", "size": 0}]);
    }
    let result = agent.call(json!({}));
    let file = &result["structuredContent"]["files"][0];
    let path = PathBuf::from(file["path"].as_str().unwrap());
    assert!(path.starts_with(agent.folder.join("kept/here")), "{path:?}");
    assert!(path.ends_with(".._empty"));
    agent.end();
    assert_eq!(fs::read(path).unwrap(), b"");
}
