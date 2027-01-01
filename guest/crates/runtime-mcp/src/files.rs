//! Files between an Agent and Services. The Agent only sees paths on its own system: `x-file` parameters take one,
//! and every file of a result comes with one.

use std::fs::{self, DirBuilder, File, OpenOptions};
use std::io::{self, Write};
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Component, Path, PathBuf};
use std::sync::Mutex;
use std::time::Instant;

use runtime_client::envelope::code;
use runtime_client::{Client, Upload};
use serde_json::{Map, Value, json};

/// Largest file that is transferred. The Runtime takes no larger uploads either.
const MAX_BYTES: u64 = 64 * 1024 * 1024;
const MAX_FILES: usize = 8;
/// Leaves room for a number in the 255 bytes that file systems and the Runtime allow.
const MAX_NAME_BYTES: usize = 240;

const COPIES: &str = "Files with \"original\": false are copies, so changes to them do not reach the service. To save a changed \
    copy, pass its path to a tool of the service that takes a file. Without such a tool it cannot be saved there.";

/// A parameter whose value is a file.
#[derive(Debug, Clone, PartialEq)]
pub struct Parameter {
    pub name: String,
    accept: Vec<String>,
    limit: u64,
}

/// Finds the marked parameters and turns the marker into words, because Agents do not know it.
pub fn parameters(schema: &mut Map<String, Value>) -> Vec<Parameter> {
    let Some(properties) = schema.get_mut("properties").and_then(Value::as_object_mut) else {
        return Vec::new();
    };
    let mut found = Vec::new();
    for (name, property) in properties {
        let single = property["type"] == "string";
        let marked = if single { &mut *property } else { &mut property["items"] };
        let Some(marker) = marked.as_object_mut().and_then(|schema| schema.remove("x-file")) else {
            continue;
        };
        let parameter = Parameter {
            name: name.clone(),
            accept: marker["accept"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
                .map(str::to_lowercase)
                .collect(),
            limit: marker["maxSize"].as_u64().unwrap_or(MAX_BYTES).min(MAX_BYTES),
        };
        let mut words = vec![
            property["description"].as_str().unwrap_or_default().to_owned(),
            if single {
                "Absolute path of a local file."
            } else {
                "Absolute paths of local files."
            }
            .to_owned(),
        ];
        if !parameter.accept.is_empty() {
            words.push(format!("Accepted: {}.", parameter.accept.join(", ")));
        }
        words.push(format!("At most {} bytes.", parameter.limit));
        words.retain(|text| !text.is_empty());
        property["description"] = json!(words.join("\n"));
        found.push(parameter);
    }
    found
}

impl Parameter {
    /// Only refuses what is certainly wrong. The Service checks the content.
    fn accepts(&self, name: &str, mime_type: Option<&str>) -> bool {
        let name = name.to_lowercase();
        self.accept.is_empty()
            || self.accept.iter().any(|accepted| match accepted.split_once('/') {
                None => name.ends_with(accepted.as_str()),
                Some((group, "*")) => mime_type.is_none_or(|known| known.split('/').next() == Some(group)),
                Some(_) => mime_type.is_none_or(|known| known == accepted),
            })
    }
}

/// A file that was checked and not sent yet.
struct Outgoing {
    file: File,
    name: String,
    size: u64,
    mime_type: Option<&'static str>,
}

/// Where files for the Agent go. The directory is only created when there is one.
pub struct Files {
    /// Chosen by the user, who then also cleans up.
    chosen: Option<PathBuf>,
    mounts: PathBuf,
    folder: Mutex<Folder>,
}

#[derive(Default)]
struct Folder {
    path: Option<PathBuf>,
    count: u64,
    ended: bool,
}

impl Files {
    pub fn new(chosen: Option<PathBuf>) -> Self {
        Self {
            chosen,
            mounts: "/proc/self/mountinfo".into(),
            folder: Mutex::default(),
        }
    }

    /// Uploads the files that the arguments name and puts their names in place of the paths. Fails with an error code
    /// and a reason, and then nothing was started.
    pub fn send(
        client: &Client,
        parameters: &[Parameter],
        arguments: &mut Value,
        until: Instant,
    ) -> Result<Vec<Upload>, (&'static str, String)> {
        // All are checked before the first one is sent.
        let mut files: Vec<Outgoing> = Vec::new();
        for parameter in parameters {
            let values = match arguments.get_mut(&parameter.name) {
                Some(Value::Array(items)) => items.as_mut_slice(),
                Some(value) => std::slice::from_mut(value),
                None => continue,
            };
            for value in values {
                // The Service refuses other types.
                let Some(path) = value.as_str() else { continue };
                let mut file = open(parameter, path).map_err(|reason| (code::INVALID_REQUEST, reason))?;
                file.name = free_name(&file.name, |name| files.iter().any(|other| other.name == name));
                *value = json!(file.name);
                files.push(file);
            }
        }
        if files.len() > MAX_FILES {
            return Err((code::INVALID_REQUEST, format!("a call can take {MAX_FILES} files at most")));
        }
        files
            .into_iter()
            .map(|file| {
                let file_id = client
                    .upload(&file.file, file.size, until)
                    .map_err(|reason| (code::FILE_UNAVAILABLE, format!("{} was not uploaded: {reason}", file.name)))?;
                Ok(Upload {
                    file_id,
                    name: file.name,
                    size: file.size,
                    mime_type: file.mime_type.map(str::to_owned),
                })
            })
            .collect()
    }

    /// Replaces what the Runtime says about the files of a response with what the Agent can use. The call was carried
    /// out, so a file that cannot be obtained only gets a reason.
    pub fn receive(&self, client: &Client, response: &mut Map<String, Value>, until: Instant) {
        let Some(Value::Array(files)) = response.get_mut("files") else {
            return;
        };
        let mut copies = false;
        for file in files {
            let name = clean_name(file["name"].as_str().unwrap_or_default());
            let size = file["size"].as_u64().unwrap_or_default();
            let mut known = json!({"name": file["name"], "size": size});
            if file["mimeType"].is_string() {
                known["mimeType"] = file["mimeType"].take();
            }
            if let Some(path) = file["publicPath"].as_str().and_then(|path| self.shared(path, size)) {
                known["path"] = json!(path);
                known["original"] = json!(true);
            } else {
                match self.store(client, file["fileId"].as_str().unwrap_or_default(), &name, size, until) {
                    Ok(path) => {
                        copies = true;
                        known["path"] = json!(path);
                        known["original"] = json!(false);
                    }
                    Err(reason) => known["problem"] = json!(reason),
                }
            }
            *file = known;
        }
        if copies {
            response.insert("filesNote".to_owned(), json!(COPIES));
        }
    }

    fn store(&self, client: &Client, id: &str, name: &str, size: u64, until: Instant) -> Result<PathBuf, String> {
        if size > MAX_BYTES {
            return Err(format!("the file is larger than {MAX_BYTES} bytes and was not copied"));
        }
        let failed = |error: io::Error| format!("the file cannot be stored: {error}");
        let path = self.place().map_err(failed)?.join(name);
        let mut output = OpenOptions::new()
            .write(true)
            .create_new(true)
            .mode(0o600)
            .open(&path)
            .map_err(failed)?;
        let stored = client
            .download(id, size, &mut output, until)
            .and_then(|()| output.flush().map_err(failed));
        if let Err(reason) = stored {
            let _ = fs::remove_file(&path);
            return Err(reason);
        }
        Ok(path)
    }

    /// A new directory for one file, so that names never meet.
    fn place(&self) -> io::Result<PathBuf> {
        let mut folder = self.folder.lock().unwrap();
        if folder.ended {
            return Err(io::Error::other("the session has ended"));
        }
        let private = |path: &Path| DirBuilder::new().mode(0o700).create(path);
        if folder.path.is_none() {
            let parent = self.chosen.clone().unwrap_or_else(std::env::temp_dir);
            if self.chosen.is_some() {
                fs::create_dir_all(&parent)?;
            }
            let path = std::path::absolute(parent)?.join(format!("agent-runtime-{}", &runtime_client::new_id()[..8]));
            private(&path)?;
            folder.path = Some(path);
        }
        folder.count += 1;
        let path = folder.path.as_ref().unwrap().join(folder.count.to_string());
        private(&path)?;
        Ok(path)
    }

    /// Removes the copies, unless the user chose where they go.
    pub fn end(&self) {
        let mut folder = self.folder.lock().unwrap();
        folder.ended = true;
        if let Some(path) = folder.path.take().filter(|_| self.chosen.is_none()) {
            let _ = fs::remove_dir_all(path);
        }
    }

    /// The file itself, if this system shares its directory with Android. The tag of a share is the name of the public
    /// directory. The path comes from the Service, so it must not lead anywhere else.
    fn shared(&self, public_path: &str, size: u64) -> Option<PathBuf> {
        let path = Path::new(public_path);
        if !path.components().all(|part| matches!(part, Component::Normal(_))) {
            return None;
        }
        let (tag, rest) = public_path.split_once('/')?;
        let mounts = fs::read_to_string(&self.mounts).ok()?;
        mounts.lines().filter_map(|line| share(line, tag)).find_map(|root| {
            let root = fs::canonicalize(root).ok()?;
            let path = fs::canonicalize(root.join(rest)).ok()?;
            let status = fs::metadata(&path).ok()?;
            (path.starts_with(&root) && status.is_file() && status.len() == size).then_some(path)
        })
    }
}

/// Where a line of mountinfo mounts the whole share with this tag.
fn share(line: &str, tag: &str) -> Option<PathBuf> {
    let (mount, source) = line.split_once(" - ")?;
    let mut source = source.split(' ');
    if source.next()? != "virtiofs" || unescape(source.next()?) != tag {
        return None;
    }
    let mut mount = mount.split(' ').skip(3);
    (mount.next()? == "/").then(|| mount.next().map(|path| unescape(path).into()))?
}

/// The kernel writes spaces, tabs, line breaks and backslashes as octal numbers.
fn unescape(text: &str) -> String {
    [("\\040", " "), ("\\011", "\t"), ("\\012", "\n"), ("\\134", "\\")]
        .iter()
        .fold(text.to_owned(), |text, (code, character)| text.replace(code, character))
}

fn open(parameter: &Parameter, path: &str) -> Result<Outgoing, String> {
    let field = &parameter.name;
    if !Path::new(path).is_absolute() {
        return Err(format!("{field} must be the absolute path of a local file"));
    }
    let unreadable = |error: io::Error| format!("{field}: {path} cannot be read: {error}");
    // Looked at first, because opening a pipe would wait for its other end.
    if !fs::metadata(path).map_err(unreadable)?.is_file() {
        return Err(format!("{field}: {path} is not a file"));
    }
    let file = File::open(path).map_err(unreadable)?;
    let size = file.metadata().map_err(unreadable)?.len();
    let name = clean_name(Path::new(path).file_name().and_then(|name| name.to_str()).unwrap_or_default());
    let mime_type = mime_type(&name);
    if size > parameter.limit {
        return Err(format!("{field}: {path} is larger than {} bytes", parameter.limit));
    }
    if !parameter.accepts(&name, mime_type) {
        return Err(format!("{field} only takes {}", parameter.accept.join(", ")));
    }
    Ok(Outgoing {
        file,
        name,
        size,
        mime_type,
    })
}

/// A name that is safe to use for a file. It comes from a Service or goes to one.
fn clean_name(name: &str) -> String {
    let clean: String = name
        .chars()
        .map(|c| if c == '/' || c.is_control() { '_' } else { c })
        .collect();
    let (stem, extension) = split(&clean);
    let room = MAX_NAME_BYTES.saturating_sub(extension.len());
    let end = (0..=room.min(stem.len()))
        .rev()
        .find(|end| stem.is_char_boundary(*end))
        .unwrap_or_default();
    let name = format!("{}{extension}", &stem[..end]);
    if name.trim().is_empty() || name == "." || name == ".." {
        "file".to_owned()
    } else {
        name
    }
}

/// Splits off the extension with its dot, unless it is too long to be one.
fn split(name: &str) -> (&str, &str) {
    match name.rfind('.') {
        Some(dot) if dot > 0 && name.len() - dot <= 32 => name.split_at(dot),
        _ => (name, ""),
    }
}

fn free_name(name: &str, taken: impl Fn(&str) -> bool) -> String {
    let (stem, extension) = split(name);
    (1..)
        .map(|n| {
            if n == 1 {
                name.to_owned()
            } else {
                format!("{stem}-{n}{extension}")
            }
        })
        .find(|name| !taken(name))
        .expect("the numbers do not run out")
}

/// Only for common types. Without one, the Service decides by the content.
fn mime_type(name: &str) -> Option<&'static str> {
    Some(match split(name).1.to_lowercase().as_str() {
        ".txt" | ".log" => "text/plain",
        ".md" => "text/markdown",
        ".csv" => "text/csv",
        ".html" | ".htm" => "text/html",
        ".json" => "application/json",
        ".xml" => "application/xml",
        ".pdf" => "application/pdf",
        ".zip" => "application/zip",
        ".doc" => "application/msword",
        ".xls" => "application/vnd.ms-excel",
        ".ppt" => "application/vnd.ms-powerpoint",
        ".docx" => "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
        ".xlsx" => "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
        ".pptx" => "application/vnd.openxmlformats-officedocument.presentationml.presentation",
        ".png" => "image/png",
        ".jpg" | ".jpeg" => "image/jpeg",
        ".gif" => "image/gif",
        ".webp" => "image/webp",
        ".svg" => "image/svg+xml",
        ".mp3" => "audio/mpeg",
        ".wav" => "audio/wav",
        ".m4a" => "audio/mp4",
        ".mp4" => "video/mp4",
        ".webm" => "video/webm",
        _ => return None,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn marked_parameters_are_described_in_words() {
        let mut schema = json!({"properties": {
            "doc": {"type": "string", "description": "The new version", "x-file": {"accept": [".DOCX", "image/*"], "maxSize": 100}},
            "all": {"type": "array", "items": {"type": "string", "x-file": {}}},
            "text": {"type": "string"},
            "list": {"type": "array", "items": {"type": "string"}},
        }});
        let found = parameters(schema.as_object_mut().unwrap());
        assert_eq!(found.iter().map(|p| p.name.as_str()).collect::<Vec<_>>(), ["all", "doc"]);
        assert!(!schema.to_string().contains("x-file"));
        let properties = &schema["properties"];
        assert_eq!(
            properties["doc"]["description"],
            "The new version\nAbsolute path of a local file.\nAccepted: .docx, image/*.\nAt most 100 bytes."
        );
        assert_eq!(
            properties["all"]["description"],
            "Absolute paths of local files.\nAt most 67108864 bytes."
        );
        assert_eq!(properties["text"], json!({"type": "string"}));

        let doc = &found[1];
        for (name, accepted) in [
            ("a.docx", true),
            ("a.DocX", true),
            ("a.png", true),
            ("a.pdf", false),
            ("a.xyz", true),
        ] {
            assert_eq!(doc.accepts(name, mime_type(name)), accepted, "{name}");
        }
    }

    #[test]
    fn file_limits_are_capped_without_replacing_zero() {
        for (declared, limit) in [(0, 0), (MAX_BYTES + 1, MAX_BYTES)] {
            let mut schema = json!({"properties": {"doc": {"type": "string", "x-file": {"maxSize": declared}}}});
            let found = parameters(schema.as_object_mut().unwrap());
            assert_eq!(found[0].limit, limit);
            assert_eq!(
                schema["properties"]["doc"]["description"],
                format!("Absolute path of a local file.\nAt most {limit} bytes.")
            );
        }
    }

    #[test]
    fn names_are_safe_and_keep_their_extension() {
        for (name, clean) in [
            ("报告.docx", "报告.docx"),
            ("../../etc/passwd", ".._.._etc_passwd"),
            ("a\n\0b", "a__b"),
            ("", "file"),
            ("..", "file"),
            (" ", "file"),
            (".env", ".env"),
        ] {
            assert_eq!(clean_name(name), clean);
        }
        let long = clean_name(&format!("{}.docx", "报".repeat(200)));
        assert!(long.len() <= MAX_NAME_BYTES && long.ends_with("报.docx"));
        let taken = ["a.tar", "a-2.tar"];
        assert_eq!(free_name("a.tar", |name| taken.contains(&name)), "a-3.tar");
    }

    #[test]
    fn shared_files_are_found_by_the_tag_of_their_directory() {
        let folder = std::env::temp_dir().join(format!("ars-{}", &runtime_client::new_id()[..8]));
        fs::create_dir_all(folder.join("my files/sub")).unwrap();
        let folder = fs::canonicalize(folder).unwrap();
        fs::write(folder.join("my files/sub/a.pdf"), b"12345").unwrap();
        fs::write(folder.join("secret"), b"12345").unwrap();
        std::os::unix::fs::symlink(folder.join("secret"), folder.join("my files/link")).unwrap();
        let mount = folder.join("my files").to_str().unwrap().replace(' ', "\\040");
        fs::write(
            folder.join("mountinfo"),
            format!(
                "22 1 0:20 / / rw - ext4 /dev/vda rw\n\
                 30 2 0:27 / /elsewhere rw - ext4 Download rw\n\
                 31 2 0:28 / {mount} rw,relatime shared:1 - virtiofs Download rw\n\
                 32 2 0:28 /sub /part rw,relatime - virtiofs Pictures rw\n"
            ),
        )
        .unwrap();
        let files = Files {
            mounts: folder.join("mountinfo"),
            ..Files::new(None)
        };
        assert_eq!(files.shared("Download/sub/a.pdf", 5), Some(folder.join("my files/sub/a.pdf")));
        for (path, size) in [
            ("Download/sub/a.pdf", 6),
            ("Download/sub", 5),
            ("Download/../secret", 5),
            ("Download/link", 5),
            ("Download/none", 5),
            ("Pictures/a.pdf", 5),
            ("Documents/sub/a.pdf", 5),
            ("/Download/sub/a.pdf", 5),
        ] {
            assert_eq!(files.shared(path, size), None, "{path}");
        }
        fs::remove_dir_all(folder).unwrap();
    }
}
