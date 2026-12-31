//! Length-prefixed JSON frames, optionally followed by a part of a file.

use std::io::{self, Read, Write};

use serde_json::{Map, Value, json};

use crate::content::Content;

/// Largest JSON body of a frame, matching the Runtime.
pub const MAX_FRAME_BYTES: usize = 260 * 1024;

/// Largest part of a file in a frame.
pub const MAX_CONTENT_BYTES: usize = 256 * 1024;

/// Set in the length of the JSON when another length and the content of a file follow it.
const CONTENT_FOLLOWS: u32 = 1 << 31;

pub const HELLO: &str = "hello";
pub const WELCOME: &str = "welcome";
pub const DISCOVER: &str = "discover";
pub const CALL: &str = "call";
pub const GET_HEALTH: &str = "getHealth";
pub const CANCEL: &str = "cancel";
pub const READ_FILE: &str = "readFile";
pub const WRITE_FILE: &str = "writeFile";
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
pub const PAIR: &str = "pair";
pub const PAIR_RESULT: &str = "pairResult";

/// Kind of a frame whose content is not a valid message. Its length was fine, so the stream goes on.
pub const MALFORMED: &str = "malformed";

/// Deepest nesting the Runtime accepts in a request envelope.
pub const MAX_ENVELOPE_DEPTH: usize = 40;

#[derive(Debug, Clone, PartialEq)]
pub struct Frame {
    pub kind: String,
    pub body: Map<String, Value>,
    /// `None` when the frame carries no part of a file, which differs from an empty one.
    pub content: Option<Content>,
}

/// A frame as it goes over the stream. The part of a file stays where it is instead of being copied.
#[derive(Debug, Clone)]
pub struct Encoded {
    /// Everything before the part of a file.
    pub head: Vec<u8>,
    content: Option<Content>,
}

impl Encoded {
    pub fn write(&self, output: &mut impl Write) -> io::Result<()> {
        output.write_all(&self.head)?;
        if let Some(content) = &self.content {
            output.write_all(content)?;
        }
        output.flush()
    }
}

impl From<(&str, Map<String, Value>)> for Frame {
    fn from((kind, body): (&str, Map<String, Value>)) -> Self {
        Self {
            kind: kind.to_owned(),
            body,
            content: None,
        }
    }
}

impl Frame {
    /// `body` must be a JSON object.
    pub fn new(kind: &str, body: Value) -> Self {
        let Value::Object(body) = body else {
            panic!("a frame body is an object")
        };
        (kind, body).into()
    }

    pub fn text(&self, key: &str) -> Option<&str> {
        self.body.get(key)?.as_str()
    }

    pub fn encode(&self) -> Encoded {
        let json = json!({"type": self.kind, "body": self.body}).to_string();
        let content = self.content.clone();
        let mut head = Vec::with_capacity(8 + json.len());
        let flag = if content.is_some() { CONTENT_FOLLOWS } else { 0 };
        head.extend_from_slice(&(json.len() as u32 | flag).to_be_bytes());
        head.extend_from_slice(json.as_bytes());
        if let Some(content) = &content {
            head.extend_from_slice(&(content.len() as u32).to_be_bytes());
        }
        Encoded { head, content }
    }

    pub fn write(&self, output: &mut impl Write) -> io::Result<()> {
        self.encode().write(output)
    }

    /// Returns `None` when the stream ends between two frames. After an error the stream cannot be
    /// resynchronised and has to be closed. Other callers may share the stream, so bad content in a
    /// complete frame is not an error but a frame of kind [`MALFORMED`].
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
        let header = u32::from_be_bytes(length);
        let length = (header & !CONTENT_FOLLOWS) as usize;
        if length == 0 || length > MAX_FRAME_BYTES {
            return Err(invalid("invalid frame length"));
        }
        let mut bytes = vec![0u8; length];
        input.read_exact(&mut bytes)?;
        let content = if header & CONTENT_FOLLOWS == 0 {
            None
        } else {
            let mut length = [0u8; 4];
            input.read_exact(&mut length)?;
            let length = u32::from_be_bytes(length) as usize;
            if length > MAX_CONTENT_BYTES {
                return Err(invalid("invalid content length"));
            }
            Some(Content::read(input, length)?)
        };
        let message = match serde_json::from_slice(&bytes) {
            Ok(Value::Object(mut frame)) => match (frame.remove("type"), frame.remove("body")) {
                (Some(Value::String(kind)), Some(Value::Object(body))) => Some((kind, body)),
                _ => None,
            },
            _ => None,
        };
        Ok(Some(match message {
            Some((kind, body)) => Self { kind, body, content },
            None => (MALFORMED, Map::new()).into(),
        }))
    }

    /// Whether the Runtime would accept the nesting of this message.
    pub fn is_shallow(&self) -> bool {
        self.body.values().all(|value| fits(value, MAX_ENVELOPE_DEPTH - 1))
    }
}

fn fits(value: &Value, levels: usize) -> bool {
    match value {
        Value::Object(map) => levels > 0 && map.values().all(|item| fits(item, levels - 1)),
        Value::Array(items) => levels > 0 && items.iter().all(|item| fits(item, levels - 1)),
        _ => true,
    }
}

fn invalid(message: &str) -> io::Error {
    io::Error::new(io::ErrorKind::InvalidData, message)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn written(frame: &Frame) -> Vec<u8> {
        let mut bytes = Vec::new();
        frame.write(&mut bytes).unwrap();
        bytes
    }

    #[test]
    fn frames_survive_a_round_trip_and_end_cleanly() {
        let frame = Frame::new(EVENT, json!({"n": 1, "text": "示例"}));
        let mut bytes = written(&frame);
        bytes.extend(written(&Frame::new(PING, json!({}))));
        let mut input = bytes.as_slice();
        assert_eq!(Frame::read(&mut input).unwrap(), Some(frame));
        assert_eq!(Frame::read(&mut input).unwrap().unwrap().kind, PING);
        assert_eq!(Frame::read(&mut input).unwrap(), None);
    }

    #[test]
    fn shared_frame_fixtures_are_read_and_reproduced() {
        let bytes = |hex: &str| -> Vec<u8> {
            (0..hex.len())
                .step_by(2)
                .map(|i| u8::from_str_radix(&hex[i..i + 2], 16).unwrap())
                .collect()
        };
        let fixtures: Vec<Value> = serde_json::from_str(include_str!("../../../../contract/wire/fixtures/frames.json")).unwrap();
        for fixture in fixtures {
            let name = &fixture["name"];
            let read = Frame::read(&mut bytes(fixture["frame"].as_str().unwrap()).as_slice());
            if fixture.get("invalid").is_some() {
                assert!(read.is_err(), "{name}");
                continue;
            }
            let frame = read.unwrap().unwrap();
            let mut expected = Frame::new(fixture["type"].as_str().unwrap(), fixture["body"].clone());
            expected.content = fixture["content"].as_str().map(|hex| bytes(hex).into());
            assert_eq!(frame, expected, "{name}");
            assert_eq!(Frame::read(&mut written(&frame).as_slice()).unwrap(), Some(frame), "{name}");
        }
    }

    #[test]
    fn broken_framing_is_an_error_but_bad_content_is_not() {
        for bytes in [&[0u8, 0, 0, 0][..], &[0x7f, 0, 0, 0], &[0, 0, 0, 9, b'{']] {
            assert!(Frame::read(&mut &bytes[..]).is_err(), "{bytes:?}");
        }
        for content in ["[]", "{}", "{\"type\":\"event\",\"body\":NaN}"] {
            let mut bytes = (content.len() as u32).to_be_bytes().to_vec();
            bytes.extend(content.as_bytes());
            bytes.extend(written(&Frame::new(PING, json!({}))));
            let mut input = bytes.as_slice();
            assert_eq!(Frame::read(&mut input).unwrap().unwrap().kind, MALFORMED, "{content}");
            assert_eq!(Frame::read(&mut input).unwrap().unwrap().kind, PING, "the stream goes on");
        }
    }

    #[test]
    fn numbers_and_nesting_are_preserved() {
        let text = r#"{"type":"event","body":{"big":12345678901234567890123,"exact":0.10,"huge":1e999}}"#;
        let mut bytes = (text.len() as u32).to_be_bytes().to_vec();
        bytes.extend(text.as_bytes());
        let frame = Frame::read(&mut bytes.as_slice()).unwrap().unwrap();
        let written = String::from_utf8(written(&frame)[4..].to_vec()).unwrap();
        for number in ["12345678901234567890123", "0.10", "1e+999"] {
            assert!(written.contains(number), "{written}");
        }
        let nested = |levels: usize| (0..levels).fold(json!(1), |inner, _| json!([inner]));
        assert!(Frame::new(CALL, json!({"payload": nested(39)})).is_shallow());
        assert!(!Frame::new(CALL, json!({"payload": nested(40)})).is_shallow());
    }
}
