//! Transfers whole files in parts, several of them at once.

use std::collections::VecDeque;
use std::io;
use std::time::{Duration, Instant};

use serde_json::Value;

use crate::client::{Client, Pending};
use crate::content::{Source, Target};
use crate::envelope::{Response, Status, code};
use crate::frame::MAX_PART_BYTES;

/// Parts under way at the same time. The Runtime takes twice as many from one connection, so that two clients of the
/// Bridge do not have to wait for each other.
const WINDOW: usize = 8;
const RETRY: Duration = Duration::from_millis(20);

/// One part, which can be asked for again.
struct Part {
    offset: u64,
    length: usize,
    pending: Pending,
}

impl Client {
    /// Writes the content of a file from a response to `output`, exactly `size` bytes. Fails with a reason to show.
    pub fn download(&self, file_id: &str, size: u64, output: &mut impl Target, until: Instant) -> Result<(), String> {
        let request = |offset| self.read_file(file_id, offset, left(until));
        let mut parts = VecDeque::new();
        let mut next = 0;
        while next < size || !parts.is_empty() {
            while next < size && parts.len() < WINDOW {
                let length = (size - next).min(MAX_PART_BYTES as u64) as usize;
                parts.push_back(Part {
                    offset: next,
                    length,
                    pending: request(next),
                });
                next += length as u64;
            }
            let part = parts.pop_front().expect("a part is under way");
            let response = settled(part.pending, until, || Ok(request(part.offset)))?;
            let Some(content) = response.part.filter(|content| content.len() == part.length) else {
                return Err("the file changed while it was read".to_owned());
            };
            output
                .store(part.offset, content)
                .map_err(|error| format!("the file cannot be stored: {error}"))?;
        }
        Ok(())
    }

    /// Uploads `size` bytes for the next call and returns the ID of the file. Fails with a reason to show.
    pub fn upload(&self, input: &(impl Source + ?Sized), size: u64, until: Instant) -> Result<String, String> {
        // Read again when the Runtime asks to try again.
        let write = |id: Option<&str>, offset: u64| {
            let length = (size - offset).min(MAX_PART_BYTES as u64) as usize;
            let content = input.part(offset, length).map_err(|error| match error.kind() {
                io::ErrorKind::UnexpectedEof => "the file changed while it was read".to_owned(),
                _ => format!("the file cannot be read: {error}"),
            })?;
            Ok(self.write_file(id, offset, content, left(until)))
        };
        let start = || write(None, 0);
        let response = settled(start()?, until, start)?;
        let id = response
            .result()
            .and_then(|result| result["fileId"].as_str())
            .ok_or("the Runtime gave no fileId")?
            .to_owned();
        let mut parts = VecDeque::new();
        let mut next = size.min(MAX_PART_BYTES as u64);
        while next < size || !parts.is_empty() {
            while next < size && parts.len() < WINDOW {
                parts.push_back((next, write(Some(&id), next)?));
                next = (next + MAX_PART_BYTES as u64).min(size);
            }
            let (offset, pending) = parts.pop_front().expect("a part is under way");
            settled(pending, until, || write(Some(&id), offset))?;
        }
        Ok(id)
    }
}

fn left(until: Instant) -> Duration {
    until.saturating_duration_since(Instant::now())
}

/// Waits for an answer, and asks again while others use all places of the connection.
fn settled(pending: Pending, until: Instant, again: impl Fn() -> Result<Pending, String>) -> Result<Response, String> {
    let mut response = pending.wait();
    let mut refusal = None;
    while response.error_code() == Some(code::RESOURCE_EXHAUSTED) && left(until) > RETRY {
        refusal = Some(response);
        std::thread::sleep(RETRY);
        response = again()?.wait();
    }
    if response.status == Status::Ok {
        return Ok(response);
    }
    // The Runtime gives up a file for which there is no space. The next answer does not tell that any more.
    if response.error_code() == Some(code::FILE_UNAVAILABLE)
        && let Some(refusal) = refusal
    {
        response = refusal;
    }
    Err(match response.error_code() {
        Some(code::DEADLINE_EXCEEDED) => "there was no time left".to_owned(),
        Some(code::FILE_UNAVAILABLE) => "the file is not available any more".to_owned(),
        code => {
            let message = response.body["error"]
                .get("message")
                .and_then(Value::as_str)
                .unwrap_or_default();
            format!("{} {message}", code.unwrap_or_default()).trim_end().to_owned()
        }
    })
}
