//! Length-prefixed JSON frames.

use std::io::{self, Read, Write};

use serde_json::{Map, Value, json};

/// Largest JSON body of a frame, matching the Runtime.
pub const MAX_FRAME_BYTES: usize = 260 * 1024;

pub const HELLO: &str = "hello";
pub const WELCOME: &str = "welcome";
pub const DISCOVER: &str = "discover";
pub const CALL: &str = "call";
pub const GET_HEALTH: &str = "getHealth";
pub const CANCEL: &str = "cancel";
pub const RESPONSE: &str = "response";
pub const PROGRESS: &str = "progress";
pub const EVENT: &str = "event";
pub const ACK_EVENTS: &str = "ackEvents";
pub const DROP_SUBSCRIPTION: &str = "dropSubscription";
pub const SUBSCRIPTION_CLOSED: &str = "subscriptionClosed";
pub const CATALOG_CHANGED: &str = "catalogChanged";
pub const GOODBYE: &str = "goodbye";
pub const PING: &str = "ping";
pub const PONG: &str = "pong";
pub const GUEST: &str = "guest";

#[derive(Debug, Clone, PartialEq)]
pub struct Frame {
    pub kind: String,
    pub body: Map<String, Value>,
}

impl Frame {
    /// `body` must be a JSON object.
    pub fn new(kind: &str, body: Value) -> Self {
        let Value::Object(body) = body else {
            panic!("a frame body is an object")
        };
        Self {
            kind: kind.to_owned(),
            body,
        }
    }

    pub fn text(&self, key: &str) -> Option<&str> {
        self.body.get(key)?.as_str()
    }

    pub fn encode(&self) -> Vec<u8> {
        let json = json!({"type": self.kind, "body": self.body}).to_string();
        let mut bytes = Vec::with_capacity(4 + json.len());
        bytes.extend_from_slice(&(json.len() as u32).to_be_bytes());
        bytes.extend_from_slice(json.as_bytes());
        bytes
    }

    pub fn write(&self, output: &mut impl Write) -> io::Result<()> {
        output.write_all(&self.encode())?;
        output.flush()
    }

    /// Returns `None` when the stream ends between two frames. After an error the stream cannot be
    /// resynchronised and has to be closed.
    pub fn read(input: &mut impl Read) -> io::Result<Option<Self>> {
        let mut length = [0u8; 4];
        let first = loop {
            match input.read(&mut length[..1]) {
                Ok(count) => break count,
                Err(error) if error.kind() == io::ErrorKind::Interrupted => {}
                Err(error) => return Err(error),
            }
        };
        if first == 0 {
            return Ok(None);
        }
        input.read_exact(&mut length[1..])?;
        let length = u32::from_be_bytes(length) as usize;
        if length == 0 || length > MAX_FRAME_BYTES {
            return Err(invalid("invalid frame length"));
        }
        let mut bytes = vec![0u8; length];
        input.read_exact(&mut bytes)?;
        let value: Value = serde_json::from_slice(&bytes).map_err(|_| invalid("frame is not valid JSON"))?;
        match value {
            Value::Object(mut frame) => match (frame.remove("type"), frame.remove("body")) {
                (Some(Value::String(kind)), Some(Value::Object(body))) => Ok(Some(Self { kind, body })),
                _ => Err(invalid("frame has no type or body")),
            },
            _ => Err(invalid("frame is not an object")),
        }
    }
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn frames_survive_a_round_trip_and_end_cleanly() {
        let frame = Frame::new(EVENT, json!({"n": 1, "text": "示例"}));
        let mut bytes = frame.encode();
        bytes.extend(Frame::new(PING, json!({})).encode());
        let mut input = bytes.as_slice();
        assert_eq!(Frame::read(&mut input).unwrap(), Some(frame));
        assert_eq!(Frame::read(&mut input).unwrap().unwrap().kind, PING);
        assert_eq!(Frame::read(&mut input).unwrap(), None);
    }

    #[test]
    fn broken_frames_are_errors() {
        for bytes in [
            &[0u8, 0, 0, 0][..],
            &[0x7f, 0, 0, 0],
            &[0, 0, 0, 9, b'{'],
            &[0, 0, 0, 2, b'[', b']'],
            &[0, 0, 0, 2, b'{', b'}'],
        ] {
            assert!(Frame::read(&mut &bytes[..]).is_err(), "{bytes:?}");
        }
    }
}
