//! Length-prefixed frames, in JSON or in their compact form.

use std::io::{self, Read, Write};

use serde_json::{Map, Value, json};

use crate::bytes::{Bytes, LARGE};
use crate::content::Content;
use crate::proto;
use crate::transport::Stream;

/// Largest content of a frame, matching the Runtime.
pub const MAX_FRAME_BYTES: usize = 260 * 1024;

/// Largest part of a file in a frame.
pub const MAX_PART_BYTES: usize = 256 * 1024;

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
pub const IDENTIFY: &str = "identify";
pub const PROOF: &str = "proof";

/// Kind of a frame whose content is not a valid message. Its length was fine, so the stream goes on.
pub const MALFORMED: &str = "malformed";

/// Deepest nesting the Runtime accepts in a request envelope.
pub const MAX_ENVELOPE_DEPTH: usize = 40;

/// What a peer has agreed to read. JSON is always possible.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
pub enum Encoding {
    #[default]
    Json,
    /// See [`crate::proto`].
    Protobuf,
}

impl Encoding {
    /// Picks one that the client offered in its `hello`.
    pub fn offered(hello: &Map<String, Value>) -> Self {
        let encodings = hello.get("encodings").and_then(Value::as_array);
        match encodings.is_some_and(|encodings| encodings.contains(&json!(proto::ENCODING))) {
            true => Self::Protobuf,
            false => Self::Json,
        }
    }

    /// Takes the answer out of a `welcome`. It only concerns the stream on which it arrived.
    pub fn take_chosen(welcome: &mut Map<String, Value>) -> Self {
        match welcome.remove("encoding") {
            Some(encoding) if encoding == proto::ENCODING => Self::Protobuf,
            _ => Self::Json,
        }
    }

    /// Puts the answer into a `welcome`.
    pub fn choose(self, welcome: &mut Map<String, Value>) {
        if self == Self::Protobuf {
            welcome.insert("encoding".to_owned(), json!(proto::ENCODING));
        }
    }
}

/// The first frame of a client.
pub fn hello(client: &str) -> Frame {
    let versions = [crate::envelope::PROTOCOL_VERSION];
    Frame::new(
        HELLO,
        json!({"protocolVersions": versions, "encodings": [proto::ENCODING], "client": client}),
    )
}

#[derive(Debug, Clone, PartialEq)]
pub struct Frame {
    pub kind: String,
    pub body: Map<String, Value>,
    /// `None` when the frame carries no part of a file, which differs from an empty one.
    pub part: Option<Bytes>,
}

/// A frame as it goes over the stream.
#[derive(Debug)]
pub struct Encoded {
    head: Vec<u8>,
    /// Large content stays where it is instead of being copied.
    rest: Content,
}

impl Encoded {
    /// Puts the length in front of the content, which consists of `head` and `rest`.
    pub fn new(head: &[u8], rest: Content) -> Self {
        let length = head.len() + rest.len();
        let mut bytes = Vec::with_capacity(4 + if length < LARGE { length } else { head.len() });
        bytes.extend_from_slice(&(length as u32).to_be_bytes());
        bytes.extend_from_slice(head);
        if length >= LARGE {
            return Self { head: bytes, rest };
        }
        // One copy costs less than another write.
        rest.write(&mut bytes).expect("only large content is not in memory");
        Self {
            head: bytes,
            rest: Content::default(),
        }
    }

    /// Whether the receiver takes a frame of this length.
    pub fn fits(&self) -> bool {
        self.head.len() + self.rest.len() <= 4 + MAX_FRAME_BYTES
    }

    pub fn write(self, output: &mut impl Write) -> io::Result<()> {
        output.write_all(&self.head)?;
        self.rest.write(output)?;
        output.flush()
    }

    /// The same without copying large content.
    pub fn send(self, stream: &mut Stream) -> io::Result<()> {
        stream.write_all(&self.head)?;
        self.rest.send(stream)
    }
}

impl From<(&str, Map<String, Value>)> for Frame {
    fn from((kind, body): (&str, Map<String, Value>)) -> Self {
        Self {
            kind: kind.to_owned(),
            body,
            part: None,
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

    /// JSON has no place for a part of a file. The receiver notices that it is missing.
    pub fn encode(&self) -> Encoded {
        let content = json!({"type": self.kind, "body": self.body}).to_string();
        Encoded::new(content.as_bytes(), Content::default())
    }

    /// In JSON as well when the frame has no other form.
    pub fn encode_as(&self, encoding: Encoding) -> Encoded {
        self.encode_with(encoding, self.part.clone().map(Content::from))
    }

    /// With this part of a file instead of its own.
    pub fn encode_with(&self, encoding: Encoding, part: Option<Content>) -> Encoded {
        let head = match encoding {
            Encoding::Json => None,
            Encoding::Protobuf => proto::encode(self, part.as_ref().map(Content::len)),
        };
        head.map_or_else(|| self.encode(), |head| Encoded::new(&head, part.unwrap_or_default()))
    }

    pub fn write(&self, output: &mut impl Write) -> io::Result<()> {
        self.encode().write(output)
    }

    /// Returns `None` when the stream ends between two frames. After an error the stream cannot be
    /// resynchronised and has to be closed. Other callers may share the stream, so bad content in a
    /// complete frame is not an error but a frame of kind [`MALFORMED`].
    pub fn read(input: &mut impl Read) -> io::Result<Option<Self>> {
        Ok(read_content(input)?.map(|content| Self::parse(&content)))
    }

    /// Reads the content of a frame in either form.
    pub fn parse(content: &Bytes) -> Self {
        let frame = if proto::is_proto(content) {
            proto::decode(content)
        } else {
            match serde_json::from_slice(content) {
                Ok(Value::Object(mut frame)) => match (frame.remove("type"), frame.remove("body")) {
                    (Some(Value::String(kind)), Some(Value::Object(body))) => Some((kind.as_str(), body).into()),
                    _ => None,
                },
                _ => None,
            }
        };
        frame.unwrap_or_else(Self::malformed)
    }

    pub fn malformed() -> Self {
        Self::new(MALFORMED, json!({}))
    }

    /// Whether the Runtime would accept the nesting of this message.
    pub fn is_shallow(&self) -> bool {
        self.body.values().all(|value| fits(value, MAX_ENVELOPE_DEPTH - 1))
    }
}

/// A frame as it arrived.
pub enum Packet {
    Whole(Bytes),
    /// A frame with a large part of a file, which has not been looked at.
    Split {
        frame: Frame,
        /// Everything before the part.
        head: Bytes,
        part: Content,
    },
}

/// Enough for everything that comes before a part.
const START: usize = 1024;

impl Packet {
    /// The next frame, see [`Frame::read`].
    pub fn read(stream: &mut Stream) -> io::Result<Option<Self>> {
        let Some(length) = read_length(stream)? else {
            return Ok(None);
        };
        if length < LARGE {
            return Bytes::read(stream, length).map(|content| Some(Self::Whole(content)));
        }
        let start = Bytes::read(stream, START)?;
        Ok(Some(match proto::decode_start(&start, length) {
            Some((frame, at)) => Self::Split {
                frame,
                head: start.share(&start[..at]),
                part: Content::receive(start.share(&start[at..]), stream, length - at)?,
            },
            None => Self::Whole(Bytes::read(&mut (&*start).chain(stream), length)?),
        }))
    }
}

/// The content of the next frame, see [`Frame::read`].
pub fn read_content(input: &mut impl Read) -> io::Result<Option<Bytes>> {
    match read_length(input)? {
        Some(length) => Bytes::read(input, length).map(Some),
        None => Ok(None),
    }
}

fn read_length(input: &mut impl Read) -> io::Result<Option<usize>> {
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
    Ok(Some(length))
}

/// Whether objects and lists are nested at most this many levels deep.
pub(crate) fn fits(value: &Value, levels: usize) -> bool {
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
