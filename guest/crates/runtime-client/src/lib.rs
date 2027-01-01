//! Runtime Client SDK for Linux guests.
//!
//! Implements the client side of `contract/wire`: framing, envelopes, connection handling,
//! deadlines on the host clock, events and notices. The CLI, the MCP adapter and the Guest Bridge
//! are built on it. Nothing here knows a concrete Service.

pub mod bytes;
pub mod client;
pub mod clock;
pub mod content;
pub mod envelope;
pub mod files;
pub mod frame;
pub mod outbox;
pub mod pairing;
pub mod proto;
pub mod transport;

pub use bytes::Bytes;
pub use client::{Call, Client, ConnectError, Notice, Pending, Upload};
pub use content::Content;
pub use envelope::{Context, Response, Status};
pub use frame::Frame;
pub use transport::{Endpoint, Link, Listener, Stream};

/// Where the Guest Bridge listens unless configured otherwise.
pub const DEFAULT_ENDPOINT: &str = "unix:/run/agent-runtime/bridge.sock";

/// Where the Runtime itself listens for agents that run in other apps of the same device.
pub const AGENT_ENDPOINT: &str = "unix-abstract:com.kylinos.ai.capability.guest";

/// Environment variable with the endpoint of the Guest Bridge.
pub const ENDPOINT_VARIABLE: &str = "RUNTIME_ENDPOINT";

/// Random identifier for requests, sessions and idempotency keys.
pub fn new_id() -> String {
    random_hex::<16>()
}

fn random_hex<const N: usize>() -> String {
    let mut bytes = [0u8; N];
    // Without a random source, unique identifiers cannot be guaranteed and nothing else works either.
    std::io::Read::read_exact(
        &mut std::fs::File::open("/dev/urandom").expect("/dev/urandom is required"),
        &mut bytes,
    )
    .expect("/dev/urandom is readable");
    hex(&bytes)
}

fn hex(bytes: &[u8]) -> String {
    bytes.iter().map(|b| format!("{b:02x}")).collect()
}
