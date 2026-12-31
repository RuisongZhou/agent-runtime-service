//! In a file of its own, because it changes how the whole process handles a signal.

use std::io::{ErrorKind, Write};
use std::os::unix::net::UnixStream;

use runtime_client::Stream;

/// Programs written in Rust ignore SIGPIPE. A process that loads this crate as a library may not.
#[test]
fn a_peer_that_left_is_an_error_and_not_the_end_of_the_process() {
    // SAFETY: restores the default action, which needs no handler.
    unsafe { libc::signal(libc::SIGPIPE, libc::SIG_DFL) };
    let (ours, theirs) = UnixStream::pair().unwrap();
    drop(theirs);
    let error = Stream::from_fd(ours).write(b"hello").unwrap_err();
    assert_eq!(error.kind(), ErrorKind::BrokenPipe);
}
