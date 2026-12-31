//! Part of a file on its way through this process.

use std::io::{self, Read};
use std::ops::Deref;
use std::sync::{Arc, Mutex};

/// Buffers that wait for the next part. Two transfers in one direction need no more.
const MAX_SPARE: usize = 8;

static SPARE: Mutex<Vec<Vec<u8>>> = Mutex::new(Vec::new());

/// Clones share the bytes. The last one leaves its buffer to the next part: the allocator of musl maps
/// memory of this size anew each time, and in a virtual machine the page faults cost more than the transfer.
#[derive(Debug, Clone, PartialEq)]
pub struct Content(Arc<Vec<u8>>);

impl Content {
    /// Reads exactly `length` bytes.
    pub fn read(input: &mut impl Read, length: usize) -> io::Result<Self> {
        let mut buffer = SPARE.lock().unwrap().pop().unwrap_or_default();
        buffer.resize(length, 0);
        // Wrapped first, so that the buffer is kept after a failure as well.
        let mut content = Self::from(buffer);
        input.read_exact(Arc::get_mut(&mut content.0).expect("not shared yet"))?;
        Ok(content)
    }
}

impl From<Vec<u8>> for Content {
    fn from(bytes: Vec<u8>) -> Self {
        Self(Arc::new(bytes))
    }
}

impl Deref for Content {
    type Target = [u8];

    fn deref(&self) -> &[u8] {
        &self.0
    }
}

impl Drop for Content {
    fn drop(&mut self) {
        if let Some(buffer) = Arc::get_mut(&mut self.0) {
            let mut spare = SPARE.lock().unwrap();
            if spare.len() < MAX_SPARE {
                spare.push(std::mem::take(buffer));
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_used_buffer_shows_nothing_of_the_part_before() {
        for (length, byte) in [(5, 1), (3, 2), (9, 3), (0, 4), (1, 5)] {
            let first = Content::read(&mut io::repeat(byte), length).unwrap();
            let second = first.clone();
            drop(first);
            assert_eq!(*second, vec![byte; length]);
        }
        assert!(Content::read(&mut &[1u8, 2][..], 3).is_err());
    }
}
