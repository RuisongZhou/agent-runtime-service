//! Makes this machine known to a Runtime that it reaches over the network.
//!
//! The user allows a machine once. Its secret is sent to one program only, on one stream, and proves the identity
//! of both sides from then on. While the Runtime does not run, another app can wait at its address. If the first
//! request went to such a program, the Runtime does not know the secret, and the machine makes up a new one. Once
//! the user has allowed the machine, only the user can start over, or that program could make it do so.

use std::fmt;
use std::fs;
use std::io;
use std::path::{Path, PathBuf};
use std::time::Duration;

use runtime_client::envelope::code;
use runtime_client::pairing::{self, Access, Credential};
use runtime_client::{Endpoint, Link, Stream};

/// How often the Bridge looks whether the user has decided.
const POLL: Duration = Duration::from_secs(2);
/// The same after a decision that only the user can change.
const RESTORE_POLL: Duration = Duration::from_secs(5);

/// Why the Runtime does not serve this machine now. Local clients are told.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Refusal {
    pub code: &'static str,
    pub reason: String,
    /// When to ask again.
    pub retry: Duration,
}

impl fmt::Display for Refusal {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.reason)
    }
}

impl std::error::Error for Refusal {}

/// Dials the Runtime and introduces the machine on every new stream.
pub struct PairedLink {
    endpoint: Endpoint,
    /// Shown to the user.
    name: String,
    /// The secret of a machine the user has allowed.
    allowed: PathBuf,
    /// A secret that was sent, but not allowed yet.
    asked: PathBuf,
    /// The last request ended without a decision.
    renew: bool,
}

impl PairedLink {
    /// Keeps the secret in `credential`, which has to survive a restart of the machine.
    pub fn new(endpoint: Endpoint, name: String, credential: PathBuf) -> Self {
        let mut asked = credential.clone().into_os_string();
        asked.push(".new");
        Self {
            endpoint,
            name,
            allowed: credential,
            asked: asked.into(),
            renew: false,
        }
    }

    fn introduce(&mut self, stream: &mut Stream) -> io::Result<Access> {
        match Credential::existing(&self.allowed) {
            Ok(credential) => return pairing::identify(stream, &credential, &self.name, false),
            Err(error) if error.kind() == io::ErrorKind::NotFound => {}
            Err(error) => return Err(at(&self.allowed, &error)),
        }
        let (credential, created) = Credential::open_or_create(&self.asked).map_err(|error| at(&self.asked, &error))?;
        let access = if created {
            pairing::present(stream, &credential, &self.name, false)?
        } else {
            pairing::identify(stream, &credential, &self.name, self.renew)?
        };
        self.renew = access == Access::Expired;
        match access {
            Access::Allowed => fs::rename(&self.asked, &self.allowed).map_err(|error| at(&self.allowed, &error))?,
            // Somebody else got it, or the Runtime forgot the request. Nobody gets the same one again.
            Access::Unknown | Access::Invalid => fs::remove_file(&self.asked).map_err(|error| at(&self.asked, &error))?,
            _ => {}
        }
        Ok(access)
    }

    fn check_access(&self, access: Access) -> Result<(), Refusal> {
        let again = |path: &Path| format!("To ask again, delete {} and restart the Bridge.", path.display());
        let (code, reason, retry) = match access {
            Access::Allowed => return Ok(()),
            Access::Pending(number) => (
                code::ACCESS_PENDING,
                format!("the user has to allow this machine in the app of the Runtime, pairing code {number}"),
                POLL,
            ),
            Access::Expired => (
                code::ACCESS_PENDING,
                "nobody answered the request of this machine in time, asking again".to_owned(),
                Duration::ZERO,
            ),
            Access::Denied => (
                code::PERMISSION_DENIED,
                format!("the user refused this machine. {}", again(&self.asked)),
                RESTORE_POLL,
            ),
            Access::Revoked => (
                code::PERMISSION_DENIED,
                "the user withdrew the access of this machine and can restore it in the app of the Runtime".to_owned(),
                RESTORE_POLL,
            ),
            Access::Unknown | Access::Invalid if !self.allowed.exists() => (
                code::ACCESS_PENDING,
                "the Runtime does not know the request of this machine, asking again".to_owned(),
                Duration::ZERO,
            ),
            Access::Unknown | Access::Invalid => (
                code::PERMISSION_DENIED,
                format!("the Runtime no longer knows this machine. {}", again(&self.allowed)),
                RESTORE_POLL,
            ),
            Access::Busy => (
                code::RESOURCE_EXHAUSTED,
                "the Runtime has too many requests or streams".to_owned(),
                RESTORE_POLL,
            ),
        };
        Err(Refusal { code, reason, retry })
    }
}

fn at(path: &Path, error: &io::Error) -> io::Error {
    io::Error::new(error.kind(), format!("{}: {error}", path.display()))
}

impl Link for PairedLink {
    fn open(&mut self) -> io::Result<Stream> {
        let mut stream = self.endpoint.connect()?;
        let access = self.introduce(&mut stream)?;
        self.check_access(access)
            .map_err(|refusal| io::Error::new(io::ErrorKind::PermissionDenied, refusal))?;
        Ok(stream)
    }
}
