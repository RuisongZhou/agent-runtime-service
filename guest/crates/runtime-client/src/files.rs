//! Transfers whole files in parts, several of them at once.

use std::collections::VecDeque;
use std::io::{self, Read, Write};
use std::time::{Duration, Instant};

use serde_json::Value;

use crate::client::{Client, Pending};
use crate::envelope::{Response, Status, code};
use crate::frame::MAX_CONTENT_BYTES;

/// Parts under way at the same time. More of them hardly help and take the places of other clients of the Bridge.
const WINDOW: usize = 4;
const RETRY: Duration = Duration::from_millis(20);

/// One part, which can be asked for again.
struct Part {
    offset: u64,
    length: usize,
    pending: Pending,
}

impl Client {
    /// Writes the content of a file from a response to `output`, exactly `size` bytes. Fails with a reason to show.
    pub fn download(&self, file_id: &str, size: u64, output: &mut impl Write, until: Instant) -> Result<(), String> {
        let request = |offset| self.read_file(file_id, offset, left(until));
        let mut parts = VecDeque::new();
        let mut next = 0;
        while next < size || !parts.is_empty() {
            while next < size && parts.len() < WINDOW {
                let length = (size - next).min(MAX_CONTENT_BYTES as u64) as usize;
                parts.push_back(Part {
                    offset: next,
                    length,
                    pending: request(next),
                });
                next += length as u64;
            }
            let part = parts.pop_front().expect("a part is under way");
            let response = settled(part.pending, until, || request(part.offset))?;
            let content = response.content.unwrap_or_default();
            if content.len() != part.length {
                return Err("the file changed while it was read".to_owned());
            }
            output
                .write_all(&content)
                .map_err(|error| format!("the file cannot be stored: {error}"))?;
        }
        Ok(())
    }

    /// Uploads `size` bytes for the next call and returns the ID of the file. Fails with a reason to show.
    pub fn upload(&self, input: &mut impl Read, size: u64, until: Instant) -> Result<String, String> {
        // Kept until the answer, because the Runtime can ask to try again.
        let mut part = |offset: u64| -> Result<Vec<u8>, String> {
            let mut content = vec![0; (size - offset).min(MAX_CONTENT_BYTES as u64) as usize];
            input.read_exact(&mut content).map_err(|error| match error.kind() {
                io::ErrorKind::UnexpectedEof => "the file changed while it was read".to_owned(),
                _ => format!("the file cannot be read: {error}"),
            })?;
            Ok(content)
        };
        let first = part(0)?;
        let start = || self.write_file(None, 0, first.clone(), left(until));
        let response = settled(start(), until, start)?;
        let id = response
            .result()
            .and_then(|result| result["fileId"].as_str())
            .ok_or("the Runtime gave no fileId")?
            .to_owned();
        let write = |offset, content: &[u8]| self.write_file(Some(&id), offset, content.to_vec(), left(until));
        let mut parts = VecDeque::new();
        let mut next = first.len() as u64;
        while next < size || !parts.is_empty() {
            while next < size && parts.len() < WINDOW {
                let content = part(next)?;
                parts.push_back((next, write(next, &content), content));
                next = (next + MAX_CONTENT_BYTES as u64).min(size);
            }
            let (offset, pending, content) = parts.pop_front().expect("a part is under way");
            settled(pending, until, || write(offset, &content))?;
        }
        Ok(id)
    }
}

fn left(until: Instant) -> Duration {
    until.saturating_duration_since(Instant::now())
}

/// Waits for an answer, and asks again while others use all places of the connection.
fn settled(pending: Pending, until: Instant, again: impl Fn() -> Pending) -> Result<Response, String> {
    let mut response = pending.wait();
    let mut refusal = None;
    while response.error_code() == Some(code::RESOURCE_EXHAUSTED) && left(until) > RETRY {
        refusal = Some(response);
        std::thread::sleep(RETRY);
        response = again().wait();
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
