//! Relays guest connections from a host-side listener to the guest endpoint of the Runtime.
//!
//! For hosts where the Runtime cannot own the vsock itself, for example an emulator. It runs as root
//! or system on the Android side, names the guest by the context ID the kernel reported, and then
//! only copies bytes. A guest cannot choose its own identity.

use std::io::{self, Read, Write};
use std::process::ExitCode;

use runtime_client::frame::{self, Frame};
use runtime_client::{Endpoint, Stream};
use serde_json::json;

const USAGE: &str = "\
usage: host-gateway --listen ENDPOINT [--runtime ENDPOINT] [--guest NAME]

  --listen   where guests connect, for example vsock:any:7100
  --runtime  guest endpoint of the Runtime, default unix-abstract:com.kylinos.ai.capability.guest
  --guest    fixed guest name for transports without a peer identity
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
    let mut listen = None;
    let mut runtime: Endpoint = "unix-abstract:com.kylinos.ai.capability.guest".parse()?;
    let mut name = None;
    let mut arguments = std::env::args().skip(1);
    while let Some(option) = arguments.next() {
        let value = arguments.next().ok_or(USAGE)?;
        match option.as_str() {
            "--listen" => listen = Some(value.parse::<Endpoint>()?),
            "--runtime" => runtime = value.parse()?,
            "--guest" => name = Some(value),
            _ => return Err(USAGE.to_owned()),
        }
    }
    let listen = listen.ok_or(USAGE)?;
    let listener = listen.listen().map_err(|error| format!("{listen}: {error}"))?;
    eprintln!("host-gateway: listening on {listen}");
    loop {
        let (guest, cid) = listener.accept().map_err(|error| format!("{listen}: {error}"))?;
        let Some(id) = cid.map(|cid| format!("cid-{cid}")).or_else(|| name.clone()) else {
            return Err("this transport reports no peer identity, --guest is required".to_owned());
        };
        let runtime = runtime.clone();
        std::thread::spawn(move || match relay(guest, &runtime, &id) {
            Ok(()) => eprintln!("host-gateway: {id} disconnected"),
            Err(error) => eprintln!("host-gateway: {id}: {error}"),
        });
    }
}

fn relay(guest: Stream, runtime: &Endpoint, id: &str) -> io::Result<()> {
    // Dropping `guest` on failure tells the Bridge to try again later.
    let mut host = runtime.connect()?;
    Frame::new(frame::GUEST, json!({"guestId": id})).write(&mut host)?;
    eprintln!("host-gateway: {id} connected");
    let (guest_reader, host_writer) = (guest.try_clone()?, host.try_clone()?);
    std::thread::scope(|scope| {
        scope.spawn(move || copy(guest_reader, host_writer));
        copy(host, guest);
    });
    Ok(())
}

/// Copies until one side ends, then ends both.
fn copy(mut from: Stream, mut to: Stream) {
    let mut buffer = [0u8; 16 * 1024];
    while let Ok(count) = from.read(&mut buffer) {
        if count == 0 || to.write_all(&buffer[..count]).is_err() {
            break;
        }
    }
    from.shutdown();
    to.shutdown();
}
