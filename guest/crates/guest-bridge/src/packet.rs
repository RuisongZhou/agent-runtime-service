//! Frames on their way through the Bridge.

use std::io::{self, Read};

use runtime_client::Frame;
use runtime_client::frame::{Encoding, read_content, with_length};
use runtime_client::proto;

/// A frame that is passed on. The content of a compact one is not looked at, which keeps large calls cheap.
pub struct Packet {
    /// Without the content when there is a [`Self::compact`] form.
    pub frame: Frame,
    compact: Option<Vec<u8>>,
}

impl Packet {
    pub fn read(input: &mut impl Read) -> io::Result<Option<Self>> {
        let Some(content) = read_content(input)? else {
            return Ok(None);
        };
        Ok(Some(match proto::is_proto(&content) {
            true => Self {
                frame: proto::decode_head(&content).unwrap_or_else(Frame::malformed),
                compact: Some(content),
            },
            false => Self {
                frame: Frame::parse(&content),
                compact: None,
            },
        }))
    }

    /// Reads the content as well when the receiver only takes JSON.
    pub fn readable_in(self, encoding: Encoding) -> Self {
        match (&self.compact, encoding) {
            (Some(content), Encoding::Json) => Self {
                frame: Frame::parse(content),
                compact: None,
            },
            _ => self,
        }
    }

    /// The complete frame for a receiver that reads `encoding`.
    pub fn into_bytes(self, encoding: Encoding) -> Vec<u8> {
        let packet = self.readable_in(encoding);
        match packet.compact {
            Some(content) => with_length(&content),
            None => packet.frame.encode_as(encoding),
        }
    }
}
