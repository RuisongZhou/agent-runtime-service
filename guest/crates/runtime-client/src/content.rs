//! A part of a file on its way through this process: in memory or, where the system allows it, still in the kernel.

use std::fs::File;
use std::io::{self, Read, Write};
use std::os::unix::fs::FileExt;

use crate::bytes::{Bytes, LARGE};
use crate::transport::Stream;

/// Consists of pieces, because the first bytes of a frame have to be read to know what it is.
#[derive(Debug, Default)]
pub struct Content(Vec<Piece>);

#[derive(Debug)]
enum Piece {
    Memory(Bytes),
    /// Pages that go from one file or socket to the next without being copied.
    Kernel(pipe::Held),
}

impl Content {
    /// Takes `length` bytes from a stream, of which `start` was read before.
    pub(crate) fn receive(start: Bytes, stream: &mut Stream, length: usize) -> io::Result<Self> {
        let mut left = length - start.len();
        let mut pieces = vec![Piece::Memory(start)];
        if let Some(held) = pipe::Held::receive(stream, left)? {
            left -= held.len();
            pieces.push(Piece::Kernel(held));
        }
        if left > 0 {
            pieces.push(Piece::Memory(Bytes::read(stream, left)?));
        }
        Ok(Self(pieces))
    }

    /// Reads exactly `length` bytes.
    pub fn from_file(file: &File, offset: u64, length: usize) -> io::Result<Self> {
        if length >= LARGE
            && let Some(held) = pipe::Held::read(file, offset, length)?
        {
            return Ok(Self(vec![Piece::Kernel(held)]));
        }
        Bytes::read(&mut At { file, offset }, length).map(Self::from)
    }

    pub fn len(&self) -> usize {
        let length = |piece: &Piece| match piece {
            Piece::Memory(bytes) => bytes.len(),
            Piece::Kernel(held) => held.len(),
        };
        self.0.iter().map(length).sum()
    }

    pub fn is_empty(&self) -> bool {
        self.len() == 0
    }

    pub fn send(self, stream: &mut Stream) -> io::Result<()> {
        self.0.into_iter().try_for_each(|piece| match piece {
            Piece::Memory(bytes) => stream.write_all(&bytes),
            Piece::Kernel(held) => held.send(stream),
        })
    }

    pub fn store(self, file: &File, mut offset: u64) -> io::Result<()> {
        for piece in self.0 {
            match piece {
                Piece::Memory(bytes) => {
                    file.write_all_at(&bytes, offset)?;
                    offset += bytes.len() as u64;
                }
                Piece::Kernel(held) => offset += held.store(file, offset)?,
            }
        }
        Ok(())
    }

    /// Copies everything to memory.
    pub fn write(self, output: &mut impl Write) -> io::Result<()> {
        self.0.into_iter().try_for_each(|piece| match piece {
            Piece::Memory(bytes) => output.write_all(&bytes),
            Piece::Kernel(mut held) => {
                let length = held.len();
                output.write_all(&Bytes::read(&mut held, length)?)
            }
        })
    }
}

impl From<Bytes> for Content {
    fn from(bytes: Bytes) -> Self {
        Self(vec![Piece::Memory(bytes)])
    }
}

/// A file from this position on.
struct At<'a> {
    file: &'a File,
    offset: u64,
}

impl Read for At<'_> {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        let count = self.file.read_at(buffer, self.offset)?;
        self.offset += count as u64;
        Ok(count)
    }
}

/// Where an upload comes from.
pub trait Source {
    /// Reads exactly this part, which can be asked for again.
    fn part(&self, offset: u64, length: usize) -> io::Result<Content>;
}

impl Source for File {
    fn part(&self, offset: u64, length: usize) -> io::Result<Content> {
        Content::from_file(self, offset, length)
    }
}

impl Source for [u8] {
    fn part(&self, offset: u64, length: usize) -> io::Result<Content> {
        let mut rest = self.get(offset as usize..).unwrap_or_default();
        Bytes::read(&mut rest, length).map(Content::from)
    }
}

/// Where a download goes.
pub trait Target {
    /// Called for one part after the other.
    fn store(&mut self, offset: u64, part: Content) -> io::Result<()>;
}

impl Target for File {
    fn store(&mut self, offset: u64, part: Content) -> io::Result<()> {
        part.store(self, offset)
    }
}

impl Target for Vec<u8> {
    fn store(&mut self, _: u64, part: Content) -> io::Result<()> {
        part.write(self)
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
mod pipe {
    use super::*;
    use std::os::fd::{AsRawFd, FromRawFd, OwnedFd, RawFd};
    use std::sync::Mutex;

    /// Every piece of memory takes one of 256 places, and the network delivers small ones.
    const CAPACITY: libc::c_int = 1 << 20;

    /// A peer that sends without reading must not use up the descriptors of this process.
    const MAX_PIPES: usize = 32;

    static PIPES: Mutex<Pipes> = Mutex::new(Pipes {
        spare: Vec::new(),
        count: 0,
    });

    struct Pipes {
        spare: Vec<Pipe>,
        /// Including those in use.
        count: usize,
    }

    #[derive(Debug)]
    struct Pipe {
        output: OwnedFd,
        input: OwnedFd,
    }

    impl Pipe {
        fn open() -> io::Result<Self> {
            let mut ends = [0; 2];
            // SAFETY: `ends` has room for two descriptors, which have no other owner afterwards.
            let pipe = unsafe {
                check(libc::pipe2(ends.as_mut_ptr(), libc::O_CLOEXEC) as isize)?;
                Self {
                    output: OwnedFd::from_raw_fd(ends[0]),
                    input: OwnedFd::from_raw_fd(ends[1]),
                }
            };
            // SAFETY: changes nothing but the pipe.
            check(unsafe { libc::fcntl(pipe.input.as_raw_fd(), libc::F_SETPIPE_SZ, CAPACITY) } as isize)?;
            Ok(pipe)
        }
    }

    /// Bytes in a pipe of their own.
    #[derive(Debug)]
    pub struct Held {
        /// Only `None` while it is dropped.
        pipe: Option<Pipe>,
        length: usize,
    }

    impl Held {
        /// `None` when there is no pipe to be had.
        fn new() -> Option<Self> {
            let mut pipes = PIPES.lock().unwrap();
            let pipe = match pipes.spare.pop() {
                Some(pipe) => pipe,
                None if pipes.count == MAX_PIPES => return None,
                None => {
                    let pipe = Pipe::open().ok()?;
                    pipes.count += 1;
                    pipe
                }
            };
            Some(Self {
                pipe: Some(pipe),
                length: 0,
            })
        }

        pub fn len(&self) -> usize {
            self.length
        }

        /// Takes up to `length` bytes, less when the pipe is full. `None` when this stream has to be read.
        pub fn receive(stream: &Stream, length: usize) -> io::Result<Option<Self>> {
            let Some(mut held) = Self::new() else { return Ok(None) };
            while held.length < length {
                // Waits as long as reading would. What follows cannot wait, or it would also wait for room in the pipe.
                if stream.peek()? == 0 {
                    return Err(io::ErrorKind::UnexpectedEof.into());
                }
                match held.fill(stream.as_raw_fd(), None, length, libc::SPLICE_F_NONBLOCK) {
                    // Whatever the reason is, reading what is left finds out.
                    Ok(0) => break,
                    Ok(_) => {}
                    Err(error) if error.kind() == io::ErrorKind::WouldBlock => break,
                    Err(error) if held.length == 0 && is_unsupported(&error) => return Ok(None),
                    Err(error) => return Err(error),
                }
            }
            Ok(Some(held))
        }

        /// `None` when this file has to be read.
        pub fn read(file: &File, offset: u64, length: usize) -> io::Result<Option<Self>> {
            let Some(mut held) = Self::new() else { return Ok(None) };
            let mut position = offset as i64;
            while held.length < length {
                match held.fill(file.as_raw_fd(), Some(&mut position), length, libc::SPLICE_F_NONBLOCK) {
                    Ok(0) => return Err(io::ErrorKind::UnexpectedEof.into()),
                    Ok(_) => {}
                    // Also when the pipe is full, which only happens on systems with unusual pages.
                    Err(error) if is_unsupported(&error) || error.kind() == io::ErrorKind::WouldBlock => return Ok(None),
                    Err(error) => return Err(error),
                }
            }
            Ok(Some(held))
        }

        fn fill(&mut self, from: RawFd, position: Option<&mut i64>, length: usize, flags: u32) -> io::Result<usize> {
            let input = self.pipe.as_ref().expect("it is in use").input.as_raw_fd();
            let count = splice((from, position), (input, None), length - self.length, flags)?;
            self.length += count;
            Ok(count)
        }

        pub fn send(mut self, stream: &Stream) -> io::Result<()> {
            without_sigpipe(|| self.empty(stream.as_raw_fd(), None))
        }

        /// Returns the number of bytes.
        pub fn store(mut self, file: &File, offset: u64) -> io::Result<u64> {
            let length = self.length;
            match self.empty(file.as_raw_fd(), Some(&mut (offset as i64))) {
                Err(error) if self.length == length && is_unsupported(&error) => {
                    file.write_all_at(&Bytes::read(&mut self, length)?, offset)?;
                }
                result => result?,
            }
            Ok(length as u64)
        }

        fn empty(&mut self, to: RawFd, mut position: Option<&mut i64>) -> io::Result<()> {
            let output = self.pipe.as_ref().expect("it is in use").output.as_raw_fd();
            while self.length > 0 {
                match splice((output, None), (to, position.as_deref_mut()), self.length, 0)? {
                    0 => return Err(io::ErrorKind::WriteZero.into()),
                    count => self.length -= count,
                }
            }
            Ok(())
        }
    }

    impl Read for Held {
        fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
            let output = self.pipe.as_ref().expect("it is in use").output.as_raw_fd();
            let length = buffer.len().min(self.length);
            // SAFETY: `buffer` is valid for writes of this length.
            let count = check(unsafe { libc::read(output, buffer.as_mut_ptr().cast(), length) })?;
            self.length -= count;
            Ok(count)
        }
    }

    impl Drop for Held {
        fn drop(&mut self) {
            let mut pipes = PIPES.lock().unwrap();
            match self.pipe.take() {
                Some(pipe) if self.length == 0 => pipes.spare.push(pipe),
                // What is left in it must not reach anybody else.
                _ => pipes.count -= 1,
            }
        }
    }

    /// As in [`Stream::write`], a peer that left must not end a process that keeps the default action. Here no flag
    /// prevents the signal, so it is held back and taken away again.
    fn without_sigpipe(action: impl FnOnce() -> io::Result<()>) -> io::Result<()> {
        // SAFETY: both sets are initialised before they are used, and only the calling thread is affected.
        unsafe {
            let (mut signal, mut before) = (std::mem::zeroed(), std::mem::zeroed());
            libc::sigemptyset(&raw mut signal);
            libc::sigaddset(&raw mut signal, libc::SIGPIPE);
            libc::pthread_sigmask(libc::SIG_BLOCK, &raw const signal, &raw mut before);
            let result = action();
            if result.is_err() && libc::sigismember(&raw const before, libc::SIGPIPE) == 0 {
                let now = std::mem::zeroed();
                libc::sigtimedwait(&raw const signal, std::ptr::null_mut(), &raw const now);
            }
            libc::pthread_sigmask(libc::SIG_SETMASK, &raw const before, std::ptr::null_mut());
            result
        }
    }

    type End<'a> = (RawFd, Option<&'a mut i64>);

    fn splice(from: End, to: End, length: usize, flags: u32) -> io::Result<usize> {
        let pointer = |position: Option<&mut i64>| position.map_or(std::ptr::null_mut(), |position| &raw mut *position);
        let (input, output) = (pointer(from.1), pointer(to.1));
        loop {
            // SAFETY: the positions are valid for the duration of the call or null.
            let result = check(unsafe { libc::splice(from.0, input, to.0, output, length, flags) });
            match result {
                Err(error) if error.kind() == io::ErrorKind::Interrupted => {}
                result => return result,
            }
        }
    }

    fn is_unsupported(error: &io::Error) -> bool {
        matches!(
            error.raw_os_error(),
            Some(libc::EINVAL | libc::ENOSYS | libc::EPERM | libc::EACCES)
        )
    }

    fn check(result: isize) -> io::Result<usize> {
        usize::try_from(result).map_err(|_| io::Error::last_os_error())
    }
}

/// Other systems copy.
#[cfg(not(any(target_os = "linux", target_os = "android")))]
mod pipe {
    use super::*;

    #[derive(Debug)]
    pub enum Held {}

    impl Held {
        pub fn receive(_: &Stream, _: usize) -> io::Result<Option<Self>> {
            Ok(None)
        }

        pub fn read(_: &File, _: u64, _: usize) -> io::Result<Option<Self>> {
            Ok(None)
        }

        pub fn len(&self) -> usize {
            match *self {}
        }

        pub fn send(self, _: &Stream) -> io::Result<()> {
            match self {}
        }

        pub fn store(self, _: &File, _: u64) -> io::Result<u64> {
            match self {}
        }
    }

    impl Read for Held {
        fn read(&mut self, _: &mut [u8]) -> io::Result<usize> {
            match *self {}
        }
    }
}

#[cfg(test)]
mod tests {
    use std::os::unix::net::UnixStream;

    use serde_json::json;

    use super::*;
    use crate::frame::{Encoding, Frame, MAX_PART_BYTES, Packet, RESPONSE, WRITE_FILE};

    fn pair() -> (Stream, Stream) {
        let (one, other) = UnixStream::pair().unwrap();
        (Stream::from_fd(one), Stream::from_fd(other))
    }

    fn pattern(length: usize) -> Vec<u8> {
        (0..length).map(|i| (i * 31 % 251) as u8).collect()
    }

    fn file() -> File {
        open(File::options().write(true))
    }

    fn open(options: &mut std::fs::OpenOptions) -> File {
        let path = std::env::temp_dir().join(crate::new_id());
        let file = options.read(true).create_new(true).open(&path).unwrap();
        std::fs::remove_file(path).unwrap();
        file
    }

    fn received(stream: &mut Stream) -> (Frame, Content) {
        match Packet::read(stream).unwrap().unwrap() {
            Packet::Split { frame, part, .. } => (frame, part),
            Packet::Whole(content) => {
                let mut frame = Frame::parse(&content);
                let part = frame.part.take().unwrap();
                (frame, part.into())
            }
        }
    }

    #[test]
    fn parts_go_from_file_to_file_unchanged() {
        let source = file();
        source.write_all_at(&pattern(3 * MAX_PART_BYTES), 0).unwrap();
        for (round, length) in [LARGE - 100, LARGE, MAX_PART_BYTES - 1, MAX_PART_BYTES, 1, 0]
            .into_iter()
            .enumerate()
        {
            let offset = 4096 * round + round;
            let frame = Frame::new(WRITE_FILE, json!({"requestId": "r", "offset": offset}));
            let (mut near, mut far) = pair();
            let expected = frame.clone();
            let target = file();
            std::thread::scope(|scope| {
                let part = source.part(offset as u64, length).unwrap();
                assert_eq!(part.len(), length);
                scope.spawn(move || frame.encode_with(Encoding::Protobuf, Some(part)).send(&mut near).unwrap());
                let (frame, part) = received(&mut far);
                assert_eq!(frame, expected);
                assert_eq!(part.len(), length);
                let moved = part.0.iter().any(|piece| matches!(piece, Piece::Kernel(_)));
                assert_eq!(moved, cfg!(target_os = "linux") && length >= LARGE, "{length} bytes");
                part.store(&target, 7).unwrap();
            });
            let mut copy = vec![0; length];
            target.read_exact_at(&mut copy, 7).unwrap();
            assert!(copy == pattern(3 * MAX_PART_BYTES)[offset..offset + length], "{length} bytes");
            assert_eq!(
                target.metadata().unwrap().len(),
                if length == 0 { 0 } else { length as u64 + 7 }
            );
        }
        let error = source.part(2 * MAX_PART_BYTES as u64 + 1, MAX_PART_BYTES).unwrap_err();
        assert_eq!(error.kind(), io::ErrorKind::UnexpectedEof);
    }

    /// Like a file system that does not support it, a file in this mode refuses pages.
    #[test]
    fn a_file_that_does_not_take_pages_gets_a_copy() {
        let source = file();
        source.write_all_at(&pattern(MAX_PART_BYTES), 0).unwrap();
        let target = open(File::options().append(true));
        source.part(0, MAX_PART_BYTES).unwrap().store(&target, 0).unwrap();
        let mut copy = vec![0; MAX_PART_BYTES];
        target.read_exact_at(&mut copy, 0).unwrap();
        assert!(copy == pattern(MAX_PART_BYTES));
    }

    /// A pipe has room for a number of pieces, however small they are.
    #[test]
    fn many_small_pieces_arrive_as_well() {
        let bytes = pattern(MAX_PART_BYTES);
        let frame = Frame::new(RESPONSE, json!({"requestId": "r", "status": "ok"}));
        let mut encoded = Vec::new();
        let part = Content::from(Bytes::from(bytes.clone()));
        frame.encode_with(Encoding::Protobuf, Some(part)).write(&mut encoded).unwrap();
        let (mut near, mut far) = pair();
        std::thread::scope(|scope| {
            scope.spawn(move || encoded.chunks(300).for_each(|piece| near.write_all(piece).unwrap()));
            // Until everything that has room in the socket is there.
            std::thread::sleep(std::time::Duration::from_millis(50));
            let (_, part) = received(&mut far);
            let mut copy = Vec::new();
            part.write(&mut copy).unwrap();
            assert!(copy == bytes);
        });
        assert!(Packet::read(&mut far).unwrap().is_none(), "nothing is left");
    }

    #[test]
    fn a_stream_that_ends_inside_a_part_is_an_error() {
        let part = Content::from(Bytes::from(pattern(MAX_PART_BYTES)));
        let mut encoded = Vec::new();
        let frame = Frame::new(RESPONSE, json!({"requestId": "r", "status": "ok"}));
        frame.encode_with(Encoding::Protobuf, Some(part)).write(&mut encoded).unwrap();
        let (mut near, mut far) = pair();
        std::thread::scope(|scope| {
            scope.spawn(move || near.write_all(&encoded[..LARGE + 5]).unwrap());
            let error = Packet::read(&mut far).err().unwrap();
            assert_eq!(error.kind(), io::ErrorKind::UnexpectedEof);
        });
    }
}
