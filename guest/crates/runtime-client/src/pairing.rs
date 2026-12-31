//! Access for agents in other apps, which the user allows one by one.
//!
//! The agent makes up a secret, keeps it in a file and presents it at the start of every stream. The
//! Runtime answers with a code until the user has compared it and decided.
//!
//! Over a network another program can wait at the address of the Runtime. There the secret is presented only
//! once, and [`identify`] is used from then on.

use std::fmt;
use std::fs::{DirBuilder, OpenOptions, Permissions};
use std::io::{self, Read, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt, PermissionsExt};
use std::path::{Path, PathBuf};
use std::time::Duration;

use hmac::{Hmac, Mac};
use serde_json::json;
use sha2::{Digest, Sha256};

use crate::frame::{self, Frame};
use crate::hex;
use crate::transport::Stream;

const ANSWER_TIMEOUT: Duration = Duration::from_secs(10);
const SECRET_LENGTH: usize = 64;

/// Secret of this agent. Everything that can read the file can use what the user allowed.
#[derive(PartialEq, Eq)]
pub struct Credential(String);

impl fmt::Debug for Credential {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str("Credential")
    }
}

impl Credential {
    /// Below the home directory, so that all sessions of an agent share one secret.
    pub fn default_path() -> Option<PathBuf> {
        let home = std::env::var_os("HOME").filter(|home| !home.is_empty())?;
        Some(Path::new(&home).join(".agent-runtime/credential"))
    }

    /// Reads the secret, or creates it on first use. Processes that start together get the same one.
    pub fn open(path: &Path) -> io::Result<Self> {
        Self::open_or_create(path).map(|(credential, _)| credential)
    }

    pub fn open_or_create(path: &Path) -> io::Result<(Self, bool)> {
        Self::read(path, true)
    }

    pub fn existing(path: &Path) -> io::Result<Self> {
        Self::read(path, false).map(|(credential, _)| credential)
    }

    fn read(path: &Path, create: bool) -> io::Result<(Self, bool)> {
        if create && let Some(parent) = path.parent().filter(|parent| !parent.as_os_str().is_empty()) {
            DirBuilder::new().recursive(true).mode(0o700).create(parent)?;
        }
        let mut file = OpenOptions::new()
            .read(true)
            .write(true)
            .create(create)
            .truncate(false)
            .mode(0o600)
            .open(path)?;
        file.lock()?;
        let mut content = String::new();
        // One more than expected is enough to notice a file that is something else.
        Read::by_ref(&mut file)
            .take(SECRET_LENGTH as u64 + 2)
            .read_to_string(&mut content)?;
        let private = || file.set_permissions(Permissions::from_mode(0o600));
        if create && content.is_empty() {
            private()?;
            let secret = crate::random_hex::<{ SECRET_LENGTH / 2 }>();
            let stored = (&file)
                .write_all(format!("{secret}\n").as_bytes())
                .and_then(|()| file.sync_all());
            if let Err(error) = stored {
                // Half a secret would look like the file of somebody else from now on.
                let _ = file.set_len(0);
                return Err(error);
            }
            return Ok((Self(secret), true));
        }
        let secret = content.strip_suffix('\n').unwrap_or(&content);
        if secret.len() != SECRET_LENGTH || !secret.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f')) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidData,
                "the file does not contain a secret",
            ));
        }
        if file.metadata()?.permissions().mode() & 0o7777 != 0o600 {
            private()?;
        }
        Ok((Self(secret.to_owned()), false))
    }

    fn mac(&self, text: &str) -> Hmac<Sha256> {
        // The Runtime only keeps the digest, so that is the key both sides have.
        let mut mac = Hmac::<Sha256>::new_from_slice(&Sha256::digest(&self.0)).expect("any length is a key");
        mac.update(text.as_bytes());
        mac
    }

    fn proof(&self, text: &str) -> String {
        hex(&self.mac(text).finalize().into_bytes())
    }

    fn confirms(&self, text: &str, proof: &str) -> bool {
        let bytes: Option<Vec<u8>> = (0..proof.len())
            .step_by(2)
            .map(|at| u8::from_str_radix(proof.get(at..at + 2)?, 16).ok())
            .collect();
        bytes.is_some_and(|bytes| self.mac(text).verify_slice(&bytes).is_ok())
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub enum Access {
    /// The stream continues with the handshake of [`crate::Client::open`].
    Allowed,
    /// The user has to compare this code and decide. Ask again later.
    Pending(String),
    Denied,
    /// Nobody decided in time.
    Expired,
    Revoked,
    /// The Runtime does not accept this secret from here.
    Invalid,
    /// The Runtime has never seen this secret or has forgotten it. Anybody can claim that, see [`identify`].
    Unknown,
    /// Too many requests or streams. Try later.
    Busy,
}

/// Presents the secret on a new stream. Unless the answer is [`Access::Allowed`], the Runtime closes it.
///
/// `name` is shown to the user. `renew` makes a new request after an earlier one or a grant ended, so it
/// should only follow a wish of the user.
pub fn present(stream: &mut Stream, credential: &Credential, name: &str, renew: bool) -> io::Result<Access> {
    exchange(stream, json!({"secret": credential.0, "name": name, "renew": renew}))
}

pub fn check_access(stream: &mut Stream, credential: &Credential, name: &str) -> io::Result<Access> {
    exchange(
        stream,
        json!({"secret": credential.0, "name": name, "renew": false, "checkOnly": true}),
    )
}

/// Names a secret that was presented before, without telling it. Both sides then prove that they know it, the
/// Runtime first. Every answer comes from a Runtime that did, except for [`Access::Unknown`].
pub fn identify(stream: &mut Stream, credential: &Credential, name: &str, renew: bool) -> io::Result<Access> {
    stream.set_read_timeout(ANSWER_TIMEOUT)?;
    let nonce = crate::random_hex::<32>();
    let body = json!({"key": credential.proof("id"), "nonce": nonce, "name": name, "renew": renew});
    Frame::new(frame::IDENTIFY, body).write(stream)?;
    let answer = read_answer(stream)?;
    if answer.kind == frame::PAIR_RESULT && answer.text("status") == Some("unknown") {
        return Ok(Access::Unknown);
    }
    let theirs = answer.text("nonce").unwrap_or_default();
    let proved = answer.kind == frame::PROOF
        && theirs.len() == nonce.len()
        && credential.confirms(&format!("runtime:{nonce}:{theirs}"), answer.text("proof").unwrap_or_default());
    if !proved {
        let message = "the program at this address could not prove that it is the Runtime";
        return Err(io::Error::new(io::ErrorKind::PermissionDenied, message));
    }
    let proof = credential.proof(&format!("client:{nonce}:{theirs}"));
    Frame::new(frame::PROOF, json!({"proof": proof})).write(stream)?;
    access_in(&read_answer(stream)?)
}

fn exchange(stream: &mut Stream, body: serde_json::Value) -> io::Result<Access> {
    stream.set_read_timeout(ANSWER_TIMEOUT)?;
    Frame::new(frame::PAIR, body).write(stream)?;
    access_in(&read_answer(stream)?)
}

fn read_answer(stream: &mut Stream) -> io::Result<Frame> {
    Frame::read(stream)?.ok_or_else(|| io::Error::new(io::ErrorKind::UnexpectedEof, "the Runtime does not accept agents"))
}

fn access_in(answer: &Frame) -> io::Result<Access> {
    let invalid = || io::Error::new(io::ErrorKind::InvalidData, "the Runtime gave no valid answer");
    if answer.kind != frame::PAIR_RESULT {
        return Err(invalid());
    }
    Ok(match answer.text("status").ok_or_else(invalid)? {
        "allowed" => Access::Allowed,
        "pending" => {
            let code = answer.text("code").filter(|code| !code.is_empty() && code.len() <= 16);
            Access::Pending(code.ok_or_else(invalid)?.to_owned())
        }
        "denied" => Access::Denied,
        "expired" => Access::Expired,
        "revoked" => Access::Revoked,
        "invalid" => Access::Invalid,
        "busy" => Access::Busy,
        "unknown" => Access::Unknown,
        _ => return Err(invalid()),
    })
}

#[cfg(test)]
mod tests {
    use std::fs;
    use std::os::unix::net::UnixStream;

    use super::*;

    struct Folder(PathBuf);

    impl Folder {
        fn new() -> Self {
            let path = std::env::temp_dir().join(format!("pairing-{}", crate::new_id()));
            fs::create_dir(&path).unwrap();
            Self(path)
        }
    }

    impl Drop for Folder {
        fn drop(&mut self) {
            let _ = fs::remove_dir_all(&self.0);
        }
    }

    fn mode(path: &Path) -> u32 {
        fs::metadata(path).unwrap().permissions().mode() & 0o7777
    }

    #[test]
    fn a_secret_is_created_once_and_only_for_the_owner() {
        let folder = Folder::new();
        let path = folder.0.join("a/b/credential");
        let first = Credential::open(&path).unwrap();
        assert_eq!(first.0.len(), 64);
        assert_eq!((mode(&path), mode(path.parent().unwrap())), (0o600, 0o700));
        assert_eq!(Credential::open(&path).unwrap().0, first.0);
        assert_ne!(Credential::open(&folder.0.join("other")).unwrap().0, first.0);
        assert!(!format!("{first:?}").contains(&first.0));

        for other in [0o644, 0o640, 0o700, 0o4600] {
            fs::set_permissions(&path, Permissions::from_mode(other)).unwrap();
            assert_eq!(Credential::open(&path).unwrap().0, first.0);
            assert_eq!(mode(&path), 0o600, "from {other:o}");
        }
    }

    #[test]
    fn a_file_with_other_content_is_left_alone() {
        let folder = Folder::new();
        let path = folder.0.join("notes");
        for content in ["my notes", &"A".repeat(64), &"0".repeat(63), &"0".repeat(4000)] {
            fs::write(&path, content).unwrap();
            fs::set_permissions(&path, Permissions::from_mode(0o644)).unwrap();
            assert_eq!(Credential::open(&path).unwrap_err().kind(), io::ErrorKind::InvalidData);
            assert_eq!(fs::read_to_string(&path).unwrap(), *content);
            assert_eq!(mode(&path), 0o644);
        }
    }

    #[test]
    fn processes_that_start_together_share_the_secret() {
        let folder = Folder::new();
        let path = folder.0.join("new/credential");
        let secrets: Vec<_> = std::thread::scope(|scope| {
            let workers: Vec<_> = (0..16).map(|_| scope.spawn(|| Credential::open(&path).unwrap().0)).collect();
            workers.into_iter().map(|worker| worker.join().unwrap()).collect()
        });
        assert!(secrets.iter().all(|secret| *secret == secrets[0]));
    }

    #[test]
    fn both_languages_prove_the_same() {
        let fixture: serde_json::Value =
            serde_json::from_str(include_str!("../../../../contract/wire/fixtures/proof.json")).unwrap();
        let text = |key: &str| fixture[key].as_str().unwrap();
        let credential = Credential(text("secret").to_owned());
        let nonces = format!("{}:{}", text("clientNonce"), text("runtimeNonce"));
        assert_eq!(credential.proof("id"), text("key"));
        assert_eq!(credential.proof(&format!("client:{nonces}")), text("clientProof"));
        assert!(credential.confirms(&format!("runtime:{nonces}"), text("runtimeProof")));
        for wrong in ["", "00", "é", text("clientProof"), &text("runtimeProof")[..62]] {
            assert!(!credential.confirms(&format!("runtime:{nonces}"), wrong), "{wrong}");
        }
    }

    #[test]
    fn only_a_runtime_that_knows_the_secret_is_told_who_is_asking() {
        let ask = |knows: &str, first: Option<Frame>| {
            let (client, runtime) = UnixStream::pair().unwrap();
            let host = Credential(knows.to_owned());
            let worker = std::thread::spawn(move || {
                let mut runtime = runtime;
                let question = Frame::read(&mut runtime).unwrap().unwrap();
                assert_eq!(question.kind, frame::IDENTIFY);
                assert!(!question.body.values().any(|value| value == &json!("5".repeat(64))));
                let (theirs, own) = (question.text("nonce").unwrap().to_owned(), "e".repeat(64));
                let proof = host.proof(&format!("runtime:{theirs}:{own}"));
                let first = first.unwrap_or_else(|| Frame::new(frame::PROOF, json!({"nonce": own, "proof": proof})));
                first.write(&mut runtime).unwrap();
                let answer = Frame::read(&mut runtime).ok().flatten()?;
                assert!(host.confirms(&format!("client:{theirs}:{own}"), answer.text("proof").unwrap()));
                Frame::new(frame::PAIR_RESULT, json!({"status": "allowed"}))
                    .write(&mut runtime)
                    .unwrap();
                Some(())
            });
            let mut stream = Stream::from_fd(client);
            let access = identify(&mut stream, &Credential("5".repeat(64)), "vm", false);
            drop(stream);
            (access, worker.join().unwrap().is_some())
        };
        let claim = |status| Some(Frame::new(frame::PAIR_RESULT, json!({"status": status})));
        assert!(matches!(ask(&"5".repeat(64), None), (Ok(Access::Allowed), true)));
        assert!(matches!(ask(&"6".repeat(64), None), (Err(_), false)));
        assert!(matches!(ask(&"6".repeat(64), claim("unknown")), (Ok(Access::Unknown), false)));
        for status in ["allowed", "denied", "revoked", "expired", "busy"] {
            assert!(
                matches!(ask(&"6".repeat(64), claim(status)), (Err(_), false)),
                "{status} without a proof"
            );
        }
    }

    #[test]
    fn every_answer_of_the_runtime_is_understood() {
        let ask = |answer: Option<Frame>| {
            let (agent, mut runtime) = UnixStream::pair().unwrap();
            let worker = std::thread::spawn(move || {
                let question = Frame::read(&mut runtime).unwrap().unwrap();
                if let Some(answer) = answer {
                    answer.write(&mut runtime).unwrap();
                }
                question
            });
            let access = present(&mut Stream::from_fd(agent), &Credential("5".repeat(64)), "代理", true);
            (access, worker.join().unwrap())
        };
        let result = |body| Some(Frame::new(frame::PAIR_RESULT, body));
        let (access, question) = ask(result(json!({"status": "pending", "code": "012345"})));
        assert_eq!(access.unwrap(), Access::Pending("012345".to_owned()));
        assert_eq!(question.kind, frame::PAIR);
        assert_eq!(question.text("secret"), Some("5".repeat(64).as_str()));
        assert_eq!((question.text("name"), &question.body["renew"]), (Some("代理"), &json!(true)));
        for (status, expected) in [
            ("allowed", Access::Allowed),
            ("denied", Access::Denied),
            ("expired", Access::Expired),
            ("revoked", Access::Revoked),
            ("invalid", Access::Invalid),
            ("busy", Access::Busy),
        ] {
            assert_eq!(ask(result(json!({"status": status}))).0.unwrap(), expected);
        }
        for answer in [
            None,
            result(json!({"status": "pending"})),
            result(json!({"status": "maybe"})),
            result(json!({})),
        ] {
            assert!(ask(answer).0.is_err());
        }
        assert!(ask(Some(Frame::new(frame::WELCOME, json!({})))).0.is_err());
    }
}
