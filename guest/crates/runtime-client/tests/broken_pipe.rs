//! In a file of its own, because it changes how the whole process handles a signal.

use std::fs::File;
use std::io::{ErrorKind, Write};
use std::os::unix::net::UnixStream;

use runtime_client::Stream;
use runtime_client::content::Source;
use runtime_client::frame::MAX_PART_BYTES;

/// Programs written in Rust ignore SIGPIPE. A process that loads this crate as a library may not.
#[test]
fn a_peer_that_left_is_an_error_and_not_the_end_of_the_process() {
    // SAFETY: restores the default action, which needs no handler.
    unsafe { libc::signal(libc::SIGPIPE, libc::SIG_DFL) };
    let (ours, theirs) = UnixStream::pair().unwrap();
    drop(theirs);
    let mut stream = Stream::from_fd(ours);
    assert_eq!(stream.write(b"hello").unwrap_err().kind(), ErrorKind::BrokenPipe);

    // Content of a file takes another way.
    let path = std::env::temp_dir().join(runtime_client::new_id());
    std::fs::write(&path, vec![0; MAX_PART_BYTES]).unwrap();
    let part = File::open(&path).unwrap().part(0, MAX_PART_BYTES).unwrap();
    std::fs::remove_file(path).unwrap();
    assert_eq!(part.send(&mut stream).unwrap_err().kind(), ErrorKind::BrokenPipe);
}
