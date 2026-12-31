//! Compact form of the frames that carry requests, answers and events: `contract/wire/frames.proto`.
//!
//! Written by hand like in the Runtime, because it needs few rules. The tests compare the fields below with the file
//! and the bytes with those of the official compiler.

use std::borrow::Cow;

use serde_json::{Map, Value};

use crate::frame::{self, Frame};

/// Name of this form in the handshake.
pub const ENCODING: &str = "protobuf";

/// Nesting of business content and of other objects in an answer, as in the Runtime.
const MAX_CONTENT_DEPTH: usize = 32;
const MAX_OBJECT_DEPTH: usize = frame::MAX_ENVELOPE_DEPTH;

const VARINT: u64 = 0;
const FIXED64: u64 = 1;
const BYTES: u64 = 2;
const FIXED32: u64 = 5;

enum Kind {
    Text,
    Number,
    Flag,
    /// JSON text with this much nesting.
    Json(usize),
    Message(&'static Message),
}

struct Field {
    number: u64,
    /// Name in JSON.
    key: &'static str,
    kind: Kind,
}

struct Message {
    #[cfg_attr(not(test), allow(dead_code))]
    name: &'static str,
    fields: &'static [Field],
}

/// `None` when the frame has something that this form has no field for. It is sent as JSON then.
pub fn encode(frame: &Frame) -> Option<Vec<u8>> {
    let field = FRAME.fields.iter().find(|field| field.key == frame.kind)?;
    let Kind::Message(message) = field.kind else { return None };
    let mut content = Vec::new();
    message.write(&frame.body, &mut content).then(|| {
        let mut output = Vec::with_capacity(content.len() + 8);
        field.write_bytes(&content, &mut output);
        output
    })
}

/// Reads a frame. Content that is not valid JSON is left out, so that a request can still be answered.
pub fn decode(bytes: &[u8]) -> Option<Frame> {
    read_frame(bytes, true)
}

/// The same without the JSON content, for a frame that is passed on as it is.
pub fn decode_head(bytes: &[u8]) -> Option<Frame> {
    read_frame(bytes, false)
}

/// Whether a frame is in this form. None of its fields starts with one of the bytes a JSON object can start with.
pub fn is_proto(content: &[u8]) -> bool {
    !matches!(content.first(), None | Some(b'{' | b' ' | b'\n' | b'\r' | b'\t'))
}

fn read_frame(bytes: &[u8], content: bool) -> Option<Frame> {
    let mut bodies = Input(bytes).read(&FRAME, content)?.into_iter();
    match (bodies.next(), bodies.next()) {
        (Some((kind, Value::Object(body))), None) => Some(Frame { kind, body }),
        _ => None,
    }
}

impl Message {
    /// Returns whether there is a field for everything in `body`.
    fn write(&self, body: &Map<String, Value>, output: &mut Vec<u8>) -> bool {
        let mut written = Vec::with_capacity(body.len());
        for field in self.fields {
            // Of two fields for the same name, the first one that fits is used.
            if !written.contains(&field.key) && body.get(field.key).is_some_and(|value| field.write(value, output)) {
                written.push(field.key);
            }
        }
        written.len() == body.len()
    }
}

impl Field {
    /// Writes nothing and returns false when the value does not fit.
    fn write(&self, value: &Value, output: &mut Vec<u8>) -> bool {
        let content = match (&self.kind, value) {
            (Kind::Number, Value::Number(number)) => match number.as_i64() {
                Some(number) => return self.write_number(number as u64, output),
                None => return false,
            },
            (Kind::Flag, Value::Bool(flag)) => return self.write_number(u64::from(*flag), output),
            (Kind::Text, Value::String(text)) => Cow::Borrowed(text.as_bytes()),
            (Kind::Json(_), value) => Cow::Owned(value.to_string().into_bytes()),
            (Kind::Message(message), Value::Object(body)) => {
                let mut content = Vec::new();
                if !message.write(body, &mut content) {
                    return false;
                }
                Cow::Owned(content)
            }
            _ => return false,
        };
        self.write_bytes(&content, output);
        true
    }

    fn write_number(&self, number: u64, output: &mut Vec<u8>) -> bool {
        write_varint(self.number << 3 | VARINT, output);
        write_varint(number, output);
        true
    }

    fn write_bytes(&self, content: &[u8], output: &mut Vec<u8>) {
        write_varint(self.number << 3 | BYTES, output);
        write_varint(content.len() as u64, output);
        output.extend_from_slice(content);
    }
}

fn write_varint(mut value: u64, output: &mut Vec<u8>) {
    while value >= 0x80 {
        output.push(value as u8 | 0x80);
        value >>= 7;
    }
    output.push(value as u8);
}

/// What is left to read. Every method returns `None` when the bytes are malformed.
struct Input<'a>(&'a [u8]);

impl<'a> Input<'a> {
    fn read(mut self, message: &Message, content: bool) -> Option<Map<String, Value>> {
        let mut body = Map::new();
        while !self.0.is_empty() {
            let tag = self.varint()?;
            let Some(field) = message.fields.iter().find(|field| field.number == tag >> 3) else {
                self.skip(tag)?;
                continue;
            };
            let value = match (&field.kind, tag & 7) {
                (Kind::Number, VARINT) => Value::from(self.varint()? as i64),
                (Kind::Flag, VARINT) => Value::from(self.varint()? != 0),
                (Kind::Text, BYTES) => Value::from(std::str::from_utf8(self.bytes()?).ok()?),
                (Kind::Message(message), BYTES) => Value::Object(Input(self.bytes()?).read(message, content)?),
                (Kind::Json(depth), BYTES) => {
                    let text = self.bytes()?;
                    if !content {
                        continue;
                    }
                    match serde_json::from_slice(text) {
                        Ok(value) if frame::fits(&value, *depth) => value,
                        _ => continue,
                    }
                }
                _ => return None,
            };
            // Peers could otherwise disagree about which one counts.
            if body.insert(field.key.to_owned(), value).is_some() {
                return None;
            }
        }
        Some(body)
    }

    /// Passes over a field that a later version added.
    fn skip(&mut self, tag: u64) -> Option<()> {
        match (tag >> 3, tag & 7) {
            (0, _) => None,
            (_, VARINT) => self.varint().map(drop),
            (_, FIXED64) => self.take(8).map(drop),
            (_, BYTES) => self.bytes().map(drop),
            (_, FIXED32) => self.take(4).map(drop),
            _ => None,
        }
    }

    fn bytes(&mut self) -> Option<&'a [u8]> {
        let length = usize::try_from(self.varint()?).ok()?;
        self.take(length)
    }

    fn take(&mut self, count: usize) -> Option<&'a [u8]> {
        let (taken, rest) = self.0.split_at_checked(count)?;
        self.0 = rest;
        Some(taken)
    }

    fn varint(&mut self) -> Option<u64> {
        let mut value = 0u64;
        for shift in (0..64).step_by(7) {
            let byte = self.take(1)?[0];
            // The tenth byte only has room for the last bit.
            if shift == 63 && byte > 1 {
                return None;
            }
            value |= u64::from(byte & 0x7f) << shift;
            if byte < 0x80 {
                return Some(value);
            }
        }
        None
    }
}

const fn text(number: u64, key: &'static str) -> Field {
    Field {
        number,
        key,
        kind: Kind::Text,
    }
}
const fn number(number: u64, key: &'static str) -> Field {
    Field {
        number,
        key,
        kind: Kind::Number,
    }
}
const fn flag(number: u64, key: &'static str) -> Field {
    Field {
        number,
        key,
        kind: Kind::Flag,
    }
}
const fn json(number: u64, key: &'static str, depth: usize) -> Field {
    Field {
        number,
        key,
        kind: Kind::Json(depth),
    }
}
const fn message(number: u64, key: &'static str, message: &'static Message) -> Field {
    Field {
        number,
        key,
        kind: Kind::Message(message),
    }
}

/// The keys are the kinds of frames.
static FRAME: Message = Message {
    name: "Frame",
    fields: &[
        message(2, frame::DISCOVER, &REQUEST),
        message(3, frame::CALL, &REQUEST),
        message(4, frame::GET_HEALTH, &REQUEST),
        message(5, frame::CANCEL, &REQUEST),
        message(6, frame::RESPONSE, &RESPONSE),
        message(7, frame::PROGRESS, &PROGRESS),
        message(8, frame::EVENT, &EVENT),
        message(9, frame::ACK_EVENTS, &ACK_EVENTS),
        message(10, frame::DROP_SUBSCRIPTION, &DROP_SUBSCRIPTION),
        message(11, frame::SUBSCRIPTION_CLOSED, &SUBSCRIPTION_CLOSED),
    ],
};
static REQUEST: Message = Message {
    name: "Request",
    fields: &[
        text(1, "requestId"),
        text(2, "protocolVersion"),
        text(3, "deadline"),
        text(4, "sessionId"),
        text(5, "projectId"),
        text(6, "serviceId"),
        text(7, "capabilityId"),
        text(8, "capabilityVersion"),
        text(9, "idempotencyKey"),
        message(10, "payload", &PAYLOAD),
        text(11, "targetRequestId"),
        message(12, "jobRef", &JOB),
        message(13, "filter", &FILTER),
        text(14, "detail"),
        flag(15, "refresh"),
        flag(16, "diagnostics"),
    ],
};
static RESPONSE: Message = Message {
    name: "Response",
    fields: &[
        text(1, "requestId"),
        text(2, "status"),
        message(3, "result", &PAYLOAD),
        json(4, "result", MAX_OBJECT_DEPTH),
        message(5, "jobRef", &JOB),
        message(6, "sessionRef", &SESSION),
        message(7, "subscriptionRef", &SUBSCRIPTION),
        message(8, "error", &ERROR),
    ],
};
static PROGRESS: Message = Message {
    name: "Progress",
    fields: &[text(1, "requestId"), number(2, "sequence"), message(3, "payload", &PAYLOAD)],
};
static EVENT: Message = Message {
    name: "Event",
    fields: &[
        text(1, "serviceId"),
        text(2, "subscriptionId"),
        number(3, "sequence"),
        text(4, "cursor"),
        message(5, "payload", &PAYLOAD),
    ],
};
static ACK_EVENTS: Message = Message {
    name: "AckEvents",
    fields: &[text(1, "serviceId"), text(2, "subscriptionId"), number(3, "count")],
};
static DROP_SUBSCRIPTION: Message = Message {
    name: "DropSubscription",
    fields: &[text(1, "serviceId"), text(2, "subscriptionId")],
};
static SUBSCRIPTION_CLOSED: Message = Message {
    name: "SubscriptionClosed",
    fields: &[
        text(1, "serviceId"),
        text(2, "subscriptionId"),
        text(3, "reason"),
        number(4, "lastSequence"),
    ],
};
static PAYLOAD: Message = Message {
    name: "Payload",
    fields: &[text(1, "encoding"), json(2, "data", MAX_CONTENT_DEPTH)],
};
static FILTER: Message = Message {
    name: "Filter",
    fields: &[text(1, "serviceId"), text(2, "capabilityId")],
};
static JOB: Message = Message {
    name: "JobRef",
    fields: &[text(1, "serviceId"), text(2, "jobId"), text(3, "queryCapability")],
};
static SESSION: Message = Message {
    name: "SessionRef",
    fields: &[
        text(1, "serviceId"),
        text(2, "id"),
        text(3, "closeCapability"),
        text(4, "expiresAt"),
    ],
};
static SUBSCRIPTION: Message = Message {
    name: "SubscriptionRef",
    fields: &[
        text(1, "serviceId"),
        text(2, "subscriptionId"),
        text(3, "closeCapability"),
        text(4, "expiresAt"),
    ],
};
static ERROR: Message = Message {
    name: "Error",
    fields: &[text(1, "code"), text(2, "message"), text(3, "execution")],
};

#[cfg(test)]
mod tests {
    use std::collections::{BTreeMap, BTreeSet};

    use super::*;
    use crate::frame::Encoding;

    fn fixtures(group: &str) -> Vec<Value> {
        let all: Value = serde_json::from_str(include_str!("../../../../contract/wire/fixtures/frames.json")).unwrap();
        all[group].as_array().unwrap().clone()
    }

    fn frame(fixture: &Value) -> Frame {
        Frame::new(fixture["type"].as_str().unwrap(), fixture["body"].clone())
    }

    fn bytes(fixture: &Value) -> Vec<u8> {
        let hex = fixture["protobuf"].as_str().unwrap();
        let byte = |at| u8::from_str_radix(&hex[at..at + 2], 16).unwrap();
        (0..hex.len()).step_by(2).map(byte).collect()
    }

    /// The fixtures have been made by the official compiler. The Runtime reads the same file.
    #[test]
    fn frames_are_read_and_written_like_the_official_compiler_does() {
        for fixture in fixtures("frames") {
            assert_eq!(encode(&frame(&fixture)), Some(bytes(&fixture)), "{}", fixture["name"]);
            assert_eq!(decode(&bytes(&fixture)), Some(frame(&fixture)), "{}", fixture["name"]);
        }
        for fixture in fixtures("readable") {
            assert_eq!(decode(&bytes(&fixture)), Some(frame(&fixture)), "{}", fixture["name"]);
        }
    }

    #[test]
    fn a_frame_without_a_compact_form_is_sent_as_json() {
        for fixture in fixtures("jsonOnly") {
            let frame = frame(&fixture);
            assert_eq!(encode(&frame), None, "{}", fixture["name"]);
            let sent = frame.encode_as(Encoding::Protobuf);
            assert_eq!(Frame::read(&mut sent.as_slice()).unwrap(), Some(frame));
        }
    }

    #[test]
    fn malformed_frames_are_refused() {
        for fixture in fixtures("malformed") {
            assert_eq!(decode(&bytes(&fixture)), None, "{}", fixture["name"]);
            assert_eq!(decode_head(&bytes(&fixture)), None, "{}", fixture["name"]);
        }
    }

    #[test]
    fn the_head_has_everything_but_the_content() {
        let fixture = &fixtures("frames")[1];
        let mut expected = frame(fixture);
        expected.body["payload"].as_object_mut().unwrap().remove("data").unwrap();
        assert_eq!(decode_head(&bytes(fixture)), Some(expected));
    }

    #[test]
    fn the_fields_are_those_of_the_proto_file() {
        let mut expected: BTreeMap<String, BTreeSet<String>> = BTreeMap::new();
        let mut current = String::new();
        for line in include_str!("../../../../contract/wire/frames.proto").lines() {
            let words: Vec<_> = line.trim().trim_end_matches(';').split(' ').collect();
            if words[0] == "message" {
                current = words[1].to_owned();
                expected.insert(current.clone(), BTreeSet::new());
            }
            if let (Some(at @ 2..), Some(fields)) = (words.iter().position(|word| *word == "="), expected.get_mut(&current)) {
                fields.insert(words[at - 2..at + 2].join(" "));
            }
        }
        let mut actual = BTreeMap::new();
        collect(&FRAME, &mut actual);
        assert_eq!(expected, actual);
    }

    fn collect(message: &Message, messages: &mut BTreeMap<String, BTreeSet<String>>) {
        if messages.contains_key(message.name) {
            return;
        }
        let describe = |field: &Field| {
            let mut name = String::new();
            for letter in field.key.chars() {
                if letter.is_uppercase() {
                    name.push('_');
                }
                name.push(letter.to_ascii_lowercase());
            }
            let kind = match &field.kind {
                Kind::Text => "string",
                Kind::Number => "int64",
                Kind::Flag => "bool",
                Kind::Json(_) => "bytes",
                Kind::Message(message) => message.name,
            };
            if (kind, name.as_str()) == ("bytes", "result") {
                name = "result_json".to_owned();
            }
            format!("{kind} {name} = {}", field.number)
        };
        messages.insert(message.name.to_owned(), message.fields.iter().map(describe).collect());
        for field in message.fields {
            if let Kind::Message(message) = &field.kind {
                collect(message, messages);
            }
        }
    }

    #[test]
    fn no_compact_frame_looks_like_json() {
        for field in FRAME.fields {
            assert!(is_proto(&[(field.number << 3 | BYTES) as u8]), "{}", field.key);
        }
        assert!(
            ["{}", " {}", "\n{}", "\r\n{}", "\t{}"]
                .iter()
                .all(|text| !is_proto(text.as_bytes()))
        );
    }
}
