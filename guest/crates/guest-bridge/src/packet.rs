//! Frames on their way through the Bridge.

use std::io;

use runtime_client::frame::{self, Encoded, Encoding};
use runtime_client::{Bytes, Content, Frame, Stream, proto};

/// A frame that is passed on. The content of a compact one is not looked at or copied, which keeps large calls cheap.
pub struct Packet {
    /// Without the content when there is a [`Self::compact`] form.
    pub frame: Frame,
    compact: Option<Compact>,
}

enum Compact {
    Whole(Bytes),
    /// The part of a file does not even get here.
    Split(Bytes, Content),
}

impl Packet {
    pub fn read(stream: &mut Stream) -> io::Result<Option<Self>> {
        let Some(packet) = frame::Packet::read(stream)? else {
            return Ok(None);
        };
        Ok(Some(match packet {
            frame::Packet::Whole(content) if proto::is_proto(&content) => Self {
                frame: proto::decode_head(&content).unwrap_or_else(Frame::malformed),
                compact: Some(Compact::Whole(content)),
            },
            frame::Packet::Whole(content) => Self {
                frame: Frame::parse(&content),
                compact: None,
            },
            frame::Packet::Split { frame, head, part } => Self {
                frame,
                compact: Some(Compact::Split(head, part)),
            },
        }))
    }

    /// Reads the content as well when the receiver only takes JSON, which has no place for a part of a file.
    pub fn readable_in(self, encoding: Encoding) -> Self {
        let frame = match (self.compact, encoding) {
            (Some(Compact::Whole(content)), Encoding::Json) => Frame::parse(&content),
            (compact, Encoding::Protobuf) => {
                return Self {
                    frame: self.frame,
                    compact,
                };
            }
            _ => self.frame,
        };
        Self { frame, compact: None }
    }

    /// The complete frame for a receiver that reads `encoding`.
    pub fn encode_as(self, encoding: Encoding) -> Encoded {
        let packet = self.readable_in(encoding);
        match packet.compact {
            Some(Compact::Whole(content)) => Encoded::new(&[], content.into()),
            Some(Compact::Split(head, part)) => Encoded::new(&head, part),
            None => packet.frame.encode_as(encoding),
        }
    }
}
