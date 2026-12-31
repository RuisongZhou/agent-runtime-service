//! Byte streams that can carry the protocol, and the ways to obtain one.
//!
//! The rest of the crate only sees [`Stream`] and [`Link`], so a different transport is a new
//! implementation of [`Link`] and nothing else.

use std::fmt;
use std::fs::File;
use std::io::{self, Read, Write};
use std::net::{Ipv4Addr, SocketAddr, TcpListener, TcpStream, ToSocketAddrs};
use std::os::fd::{AsRawFd, OwnedFd, RawFd};
use std::os::unix::net::{UnixListener, UnixStream};
use std::str::FromStr;
use std::time::Duration;

/// A connected, bidirectional byte stream over any socket type.
pub struct Stream(File);

impl Stream {
    pub fn from_fd(fd: impl Into<OwnedFd>) -> Self {
        Self(File::from(fd.into()))
    }

    /// Second handle to the same stream, for reading and writing on different threads.
    pub fn try_clone(&self) -> io::Result<Self> {
        self.0.try_clone().map(Self)
    }

    /// Ends the stream for every handle and wakes blocked readers.
    pub fn shutdown(&self) {
        // Fails only when the peer is already gone, which is the state being asked for.
        unsafe { libc::shutdown(self.0.as_raw_fd(), libc::SHUT_RDWR) };
    }

    /// Waits for the next bytes and leaves them where they are. Returns 0 at the end of the stream.
    #[cfg(any(target_os = "linux", target_os = "android"))]
    pub(crate) fn peek(&self) -> io::Result<usize> {
        let mut byte = 0u8;
        loop {
            // SAFETY: `byte` is valid for writes of its length.
            let count = unsafe { libc::recv(self.0.as_raw_fd(), (&raw mut byte).cast(), 1, libc::MSG_PEEK) };
            match usize::try_from(count).map_err(|_| io::Error::last_os_error()) {
                Err(error) if error.kind() == io::ErrorKind::Interrupted => {}
                result => return result,
            }
        }
    }

    /// Reading fails when the peer stays silent for longer than this.
    pub fn set_read_timeout(&self, timeout: Duration) -> io::Result<()> {
        set_timeout(self.0.as_raw_fd(), libc::SO_RCVTIMEO, timeout)
    }

    /// Writing fails when the peer does not read for longer than this.
    pub fn set_write_timeout(&self, timeout: Duration) -> io::Result<()> {
        set_timeout(self.0.as_raw_fd(), libc::SO_SNDTIMEO, timeout)
    }
}

impl AsRawFd for Stream {
    fn as_raw_fd(&self) -> RawFd {
        self.0.as_raw_fd()
    }
}

impl Read for Stream {
    fn read(&mut self, buffer: &mut [u8]) -> io::Result<usize> {
        self.0.read(buffer)
    }
}

impl Write for Stream {
    /// A peer that left is an error here. A plain write would raise SIGPIPE, which ends a process that
    /// loads this crate as a library and keeps the default action.
    fn write(&mut self, buffer: &[u8]) -> io::Result<usize> {
        // SAFETY: `buffer` is valid for reads of its length.
        let written = unsafe { libc::send(self.0.as_raw_fd(), buffer.as_ptr().cast(), buffer.len(), libc::MSG_NOSIGNAL) };
        usize::try_from(written).map_err(|_| io::Error::last_os_error())
    }

    fn flush(&mut self) -> io::Result<()> {
        Ok(())
    }
}

fn set_timeout(fd: RawFd, option: libc::c_int, timeout: Duration) -> io::Result<()> {
    let value = libc::timeval {
        tv_sec: timeout.as_secs() as _,
        tv_usec: timeout.subsec_micros() as _,
    };
    // SAFETY: `value` is a valid timeval of the given size for the duration of the call.
    check(unsafe {
        libc::setsockopt(
            fd,
            libc::SOL_SOCKET,
            option,
            (&raw const value).cast(),
            size_of::<libc::timeval>() as libc::socklen_t,
        )
    })
    .map(|_| ())
}

fn check(result: libc::c_int) -> io::Result<libc::c_int> {
    if result < 0 {
        Err(io::Error::last_os_error())
    } else {
        Ok(result)
    }
}

/// Address of a peer or of a local listener.
#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Endpoint {
    /// `unix:/path`
    Unix(String),
    /// `unix-abstract:name`, Linux only.
    UnixAbstract(String),
    /// `tcp:host:port`. The host [`GATEWAY`] is the default gateway, where a virtual machine finds its host.
    Tcp(String),
    /// `vsock:cid:port`, where cid may be `any` for listeners. Linux only.
    Vsock { cid: u32, port: u32 },
}

const VMADDR_CID_ANY: u32 = u32::MAX;

pub const GATEWAY: &str = "gateway";

/// A host on the local network answers at once. The default of the system is minutes.
const TCP_TIMEOUT: Duration = Duration::from_secs(2);

impl FromStr for Endpoint {
    type Err = String;

    fn from_str(text: &str) -> Result<Self, String> {
        let invalid =
            || format!("invalid endpoint {text}, expected unix:PATH, unix-abstract:NAME, tcp:HOST:PORT or vsock:CID:PORT");
        let (scheme, rest) = text.split_once(':').ok_or_else(invalid)?;
        if rest.is_empty() {
            return Err(invalid());
        }
        Ok(match scheme {
            "unix" => Self::Unix(rest.to_owned()),
            "unix-abstract" => Self::UnixAbstract(rest.to_owned()),
            "tcp" => Self::Tcp(rest.to_owned()),
            "vsock" => {
                let (cid, port) = rest.split_once(':').ok_or_else(invalid)?;
                Self::Vsock {
                    cid: if cid == "any" {
                        VMADDR_CID_ANY
                    } else {
                        cid.parse().map_err(|_| invalid())?
                    },
                    port: port.parse().map_err(|_| invalid())?,
                }
            }
            _ => return Err(invalid()),
        })
    }
}

impl fmt::Display for Endpoint {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        match self {
            Self::Unix(path) => write!(f, "unix:{path}"),
            Self::UnixAbstract(name) => write!(f, "unix-abstract:{name}"),
            Self::Tcp(address) => write!(f, "tcp:{address}"),
            Self::Vsock {
                cid: VMADDR_CID_ANY,
                port,
            } => write!(f, "vsock:any:{port}"),
            Self::Vsock { cid, port } => write!(f, "vsock:{cid}:{port}"),
        }
    }
}

impl Endpoint {
    pub fn connect(&self) -> io::Result<Stream> {
        match self {
            Self::Unix(path) => UnixStream::connect(path).map(Stream::from_fd),
            Self::UnixAbstract(name) => linux::connect_abstract(name),
            Self::Tcp(address) => {
                let stream = connect_tcp(address)?;
                stream.set_nodelay(true)?;
                Ok(Stream::from_fd(stream))
            }
            Self::Vsock { cid, port } => linux::connect_vsock(*cid, *port),
        }
    }

    pub fn listen(&self) -> io::Result<Listener> {
        match self {
            Self::Unix(path) => {
                // A socket file left by an earlier process would block the bind.
                if UnixStream::connect(path).is_err() {
                    let _ = std::fs::remove_file(path);
                }
                UnixListener::bind(path).map(Listener::Unix)
            }
            Self::UnixAbstract(name) => linux::listen_abstract(name).map(Listener::Unix),
            Self::Tcp(address) => TcpListener::bind(address).map(Listener::Tcp),
            Self::Vsock { cid, port } => linux::listen_vsock(*cid, *port).map(Listener::Vsock),
        }
    }
}

fn connect_tcp(address: &str) -> io::Result<TcpStream> {
    // Looked up for every attempt, because the network of a machine can come up later or change.
    let addresses = match address.strip_prefix(GATEWAY).and_then(|rest| rest.strip_prefix(':')) {
        Some(port) => {
            let port = port
                .parse()
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, "invalid port"))?;
            vec![SocketAddr::from((default_gateway()?, port))]
        }
        None => address.to_socket_addrs()?.collect(),
    };
    let mut result = Err(io::Error::new(io::ErrorKind::NotFound, "the host has no address"));
    for address in addresses {
        result = TcpStream::connect_timeout(&address, TCP_TIMEOUT);
        if result.is_ok() {
            break;
        }
    }
    result
}

fn default_gateway() -> io::Result<Ipv4Addr> {
    gateway_in(&std::fs::read_to_string("/proc/net/route")?)
        .ok_or_else(|| io::Error::new(io::ErrorKind::NetworkUnreachable, "there is no default gateway yet"))
}

/// The gateway with the lowest metric in a table like `/proc/net/route`.
fn gateway_in(routes: &str) -> Option<Ipv4Addr> {
    const RTF_GATEWAY: u32 = 2;
    let default = |line: &str| {
        let fields: Vec<&str> = line.split_whitespace().collect();
        let hex = |index: usize| u32::from_str_radix(fields.get(index)?, 16).ok();
        let (destination, gateway, flags, mask) = (hex(1)?, hex(2)?, hex(3)?, hex(7)?);
        let metric: u32 = fields[6].parse().ok()?;
        // The kernel prints addresses as numbers of the machine, whose bytes are in network order.
        (destination == 0 && mask == 0 && flags & RTF_GATEWAY != 0).then(|| (metric, Ipv4Addr::from(gateway.to_ne_bytes())))
    };
    let best = routes.lines().skip(1).filter_map(default).min_by_key(|(metric, _)| *metric);
    best.map(|(_, gateway)| gateway)
}

#[cfg(not(any(target_os = "linux", target_os = "android")))]
fn unsupported(what: &str) -> io::Error {
    io::Error::new(io::ErrorKind::Unsupported, format!("{what} is not supported here"))
}

pub enum Listener {
    Unix(UnixListener),
    Tcp(TcpListener),
    Vsock(OwnedFd),
}

impl Listener {
    /// Returns the stream and, for vsock, the context ID of the peer as reported by the kernel.
    pub fn accept(&self) -> io::Result<(Stream, Option<u32>)> {
        match self {
            Self::Unix(listener) => listener.accept().map(|(stream, _)| (Stream::from_fd(stream), None)),
            Self::Tcp(listener) => {
                let (stream, _) = listener.accept()?;
                stream.set_nodelay(true)?;
                Ok((Stream::from_fd(stream), None))
            }
            Self::Vsock(fd) => linux::accept_vsock(fd).map(|(stream, cid)| (stream, Some(cid))),
        }
    }
}

/// Source of connections to the Runtime. The guest dials the host through an [`Endpoint`]. Where the
/// host cannot listen, a [`Listener`] waits for it to dial instead.
pub trait Link: Send {
    /// Blocks until a new stream is available.
    fn open(&mut self) -> io::Result<Stream>;
}

impl Link for Endpoint {
    fn open(&mut self) -> io::Result<Stream> {
        self.connect()
    }
}

impl Link for Listener {
    fn open(&mut self) -> io::Result<Stream> {
        self.accept().map(|(stream, _)| stream)
    }
}

#[cfg(any(target_os = "linux", target_os = "android"))]
mod linux {
    use super::*;
    #[cfg(target_os = "android")]
    use std::os::android::net::SocketAddrExt;
    use std::os::fd::FromRawFd;
    #[cfg(target_os = "linux")]
    use std::os::linux::net::SocketAddrExt;
    use std::os::unix::net::SocketAddr;

    pub fn listen_abstract(name: &str) -> io::Result<UnixListener> {
        UnixListener::bind_addr(&SocketAddr::from_abstract_name(name)?)
    }

    pub fn connect_abstract(name: &str) -> io::Result<Stream> {
        UnixStream::connect_addr(&SocketAddr::from_abstract_name(name)?).map(Stream::from_fd)
    }

    fn socket() -> io::Result<OwnedFd> {
        let fd = check(unsafe { libc::socket(libc::AF_VSOCK, libc::SOCK_STREAM | libc::SOCK_CLOEXEC, 0) })?;
        // SAFETY: the descriptor was just created and has no other owner.
        Ok(unsafe { OwnedFd::from_raw_fd(fd) })
    }

    fn address(cid: u32, port: u32) -> libc::sockaddr_vm {
        // SAFETY: sockaddr_vm is plain data for which all zeros is valid.
        let mut address: libc::sockaddr_vm = unsafe { std::mem::zeroed() };
        address.svm_family = libc::AF_VSOCK as libc::sa_family_t;
        address.svm_cid = cid;
        address.svm_port = port;
        address
    }

    const ADDRESS_LENGTH: libc::socklen_t = size_of::<libc::sockaddr_vm>() as libc::socklen_t;

    pub fn connect_vsock(cid: u32, port: u32) -> io::Result<Stream> {
        let fd = socket()?;
        let address = address(cid, port);
        // SAFETY: `address` is a valid sockaddr_vm of the given length.
        check(unsafe { libc::connect(fd.as_raw_fd(), (&raw const address).cast(), ADDRESS_LENGTH) })?;
        Ok(Stream::from_fd(fd))
    }

    pub fn listen_vsock(cid: u32, port: u32) -> io::Result<OwnedFd> {
        let fd = socket()?;
        let address = address(cid, port);
        // SAFETY: `address` is a valid sockaddr_vm of the given length.
        check(unsafe { libc::bind(fd.as_raw_fd(), (&raw const address).cast(), ADDRESS_LENGTH) })?;
        check(unsafe { libc::listen(fd.as_raw_fd(), 8) })?;
        Ok(fd)
    }

    pub fn accept_vsock(listener: &OwnedFd) -> io::Result<(Stream, u32)> {
        let mut peer = address(0, 0);
        let mut length = ADDRESS_LENGTH;
        // SAFETY: `peer` and `length` describe a writable sockaddr_vm.
        let fd = check(unsafe {
            libc::accept4(
                listener.as_raw_fd(),
                (&raw mut peer).cast(),
                &raw mut length,
                libc::SOCK_CLOEXEC,
            )
        })?;
        // SAFETY: the descriptor was just created and has no other owner.
        Ok((Stream::from_fd(unsafe { OwnedFd::from_raw_fd(fd) }), peer.svm_cid))
    }
}

/// Development hosts can build and test everything except the Linux socket families.
#[cfg(not(any(target_os = "linux", target_os = "android")))]
mod linux {
    use super::*;

    pub fn listen_abstract(_: &str) -> io::Result<UnixListener> {
        Err(unsupported("abstract sockets"))
    }

    pub fn connect_abstract(_: &str) -> io::Result<Stream> {
        Err(unsupported("abstract sockets"))
    }

    pub fn connect_vsock(_: u32, _: u32) -> io::Result<Stream> {
        Err(unsupported("vsock"))
    }

    pub fn listen_vsock(_: u32, _: u32) -> io::Result<OwnedFd> {
        Err(unsupported("vsock"))
    }

    pub fn accept_vsock(_: &OwnedFd) -> io::Result<(Stream, u32)> {
        Err(unsupported("vsock"))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[cfg(any(target_os = "linux", target_os = "android"))]
    #[test]
    fn abstract_endpoint_needs_no_socket_file() {
        let endpoint = Endpoint::UnixAbstract(crate::new_id());
        let listener = endpoint.listen().unwrap();
        let mut client = endpoint.connect().unwrap();
        let (mut server, _) = listener.accept().unwrap();
        client.write_all(b"hello").unwrap();
        let mut bytes = [0; 5];
        server.read_exact(&mut bytes).unwrap();
        assert_eq!(&bytes, b"hello");
    }

    #[test]
    fn the_default_gateway_is_read_from_the_routes() {
        let table = "Iface\tDestination\tGateway \tFlags\tRefCnt\tUse\tMetric\tMask\t\tMTU\tWindow\tIRTT\n\
            eth0\t0003630B\t00000000\t0001\t0\t0\t0\tF0FFFFFF\t0\t0\t0\n\
            wlan0\t00000000\t0101A8C0\t0003\t0\t0\t600\t00000000\t0\t0\t0\n\
            eth0\t00000000\t0203630B\t0003\t0\t0\t202\t00000000\t0\t0\t0\n";
        assert_eq!(gateway_in(table), Some(Ipv4Addr::new(11, 99, 3, 2)));
        let without: String = table.lines().take(2).map(|line| format!("{line}\n")).collect();
        assert_eq!(gateway_in(&without), None);
        assert_eq!(gateway_in(""), None);
    }

    #[test]
    fn endpoints_have_one_textual_form() {
        for text in [
            "unix:/run/a.sock",
            "unix-abstract:name",
            "tcp:127.0.0.1:80",
            "tcp:gateway:7100",
            "vsock:2:7100",
            "vsock:any:7100",
        ] {
            assert_eq!(text.parse::<Endpoint>().unwrap().to_string(), text);
        }
        for text in ["", "unix:", "vsock:2", "vsock:x:1", "http://a"] {
            assert!(text.parse::<Endpoint>().is_err(), "{text}");
        }
    }
}
