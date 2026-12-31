//! Content of a frame on its way through this process.

use std::io::{self, Read};
use std::ops::{Deref, Range};
use std::sync::{Arc, Mutex};

/// Buffers that wait for the next large frame. Two transfers in one direction need no more.
const MAX_SPARE: usize = 8;

/// The allocator of musl maps memory from this size on anew each time, and in a virtual machine the page faults cost
/// more than the transfer.
pub(crate) const LARGE: usize = 128 * 1024;

static SPARE: Mutex<Vec<Vec<u8>>> = Mutex::new(Vec::new());

/// Clones and slices share the bytes. The last one leaves a large buffer to the next frame.
#[derive(Debug, Clone)]
pub struct Bytes {
    buffer: Arc<Buffer>,
    range: Range<usize>,
}

#[derive(Debug)]
struct Buffer(Vec<u8>);

impl Bytes {
    /// Reads exactly `length` bytes.
    pub fn read(input: &mut impl Read, length: usize) -> io::Result<Self> {
        let spare = if length < LARGE { None } else { SPARE.lock().unwrap().pop() };
        // Wrapped first, so that the buffer is kept after a failure as well.
        let mut buffer = Buffer(spare.unwrap_or_default());
        buffer.0.resize(length, 0);
        input.read_exact(&mut buffer.0)?;
        Ok(buffer.into())
    }

    /// The same bytes as `part`, which must be a slice of these.
    pub(crate) fn share(&self, part: &[u8]) -> Self {
        let start = part.as_ptr() as usize - self.buffer.0.as_ptr() as usize;
        let range = start..start + part.len();
        assert!(self.range.start <= range.start && range.end <= self.range.end, "not a slice");
        Self {
            buffer: Arc::clone(&self.buffer),
            range,
        }
    }
}

impl From<Buffer> for Bytes {
    fn from(buffer: Buffer) -> Self {
        Self {
            range: 0..buffer.0.len(),
            buffer: Arc::new(buffer),
        }
    }
}

impl From<Vec<u8>> for Bytes {
    fn from(bytes: Vec<u8>) -> Self {
        Buffer(bytes).into()
    }
}

impl Deref for Bytes {
    type Target = [u8];

    fn deref(&self) -> &[u8] {
        &self.buffer.0[self.range.clone()]
    }
}

impl PartialEq for Bytes {
    fn eq(&self, other: &Self) -> bool {
        **self == **other
    }
}

impl Drop for Buffer {
    fn drop(&mut self) {
        if self.0.capacity() >= LARGE {
            let mut spare = SPARE.lock().unwrap();
            if spare.len() < MAX_SPARE {
                spare.push(std::mem::take(&mut self.0));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_used_buffer_shows_nothing_of_the_frame_before() {
        for (length, byte) in [(LARGE + 5, 1), (LARGE, 2), (LARGE + 9, 3), (0, 4), (1, 5)] {
            let first = Bytes::read(&mut io::repeat(byte), length).unwrap();
            let second = first.share(&first[length / 2..]);
            drop(first);
            assert_eq!(*second, vec![byte; length - length / 2]);
        }
        assert!(Bytes::read(&mut &[1u8, 2][..], 3).is_err());
    }
}
