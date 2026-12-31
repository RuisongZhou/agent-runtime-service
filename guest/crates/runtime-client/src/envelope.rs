//! Request and response envelopes.

use serde_json::{Map, Value, json};

use crate::bytes::Bytes;

pub const PROTOCOL_VERSION: &str = "1";

pub mod code {
    /// The user has not decided yet whether this machine may use the Runtime.
    pub const ACCESS_PENDING: &str = "ACCESS_PENDING";
    pub const CONNECTION_LOST: &str = "CONNECTION_LOST";
    pub const DEADLINE_EXCEEDED: &str = "DEADLINE_EXCEEDED";
    pub const INVALID_REQUEST: &str = "INVALID_REQUEST";
    pub const FILE_UNAVAILABLE: &str = "FILE_UNAVAILABLE";
    pub const PERMISSION_DENIED: &str = "PERMISSION_DENIED";
    pub const RESOURCE_EXHAUSTED: &str = "RESOURCE_EXHAUSTED";
    /// The other side only speaks versions this one does not know yet.
    pub const RUNTIME_OUTDATED: &str = "RUNTIME_OUTDATED";
    pub const UNSUPPORTED_PROTOCOL: &str = "UNSUPPORTED_PROTOCOL";
}

/// Why none of the offered protocol versions can be used, or `None` when one can.
/// The same rule as in the Runtime, so that a client is told the same through the Bridge.
pub fn protocol_problem(offered: Option<&Value>) -> Option<&'static str> {
    let offered: Vec<&str> = offered
        .and_then(Value::as_array)
        .map(|versions| versions.iter().filter_map(Value::as_str).collect())
        .unwrap_or_default();
    if offered.contains(&PROTOCOL_VERSION) {
        return None;
    }
    let newest: u32 = PROTOCOL_VERSION.parse().expect("a number");
    let newer = |version: &&str| version.parse::<u32>().is_ok_and(|version| version > newest);
    if !offered.is_empty() && offered.iter().all(newer) {
        Some(code::RUNTIME_OUTDATED)
    } else {
        Some(code::UNSUPPORTED_PROTOCOL)
    }
}

/// Agent context of a request. The session must be unique per Agent.
#[derive(Debug, Clone, Default)]
pub struct Context {
    pub session_id: Option<String>,
    pub project_id: Option<String>,
}

/// Adds the common fields to the operation-specific ones.
pub fn request(request_id: &str, deadline: &str, context: &Context, fields: Value) -> Value {
    let mut message = json!({
        "requestId": request_id,
        "protocolVersion": PROTOCOL_VERSION,
        "deadline": deadline,
    });
    for (key, value) in [("sessionId", &context.session_id), ("projectId", &context.project_id)] {
        if let Some(value) = value {
            message[key] = json!(value);
        }
    }
    if let Value::Object(fields) = fields {
        message.as_object_mut().unwrap().extend(fields);
    }
    message
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Status {
    Ok,
    /// A job was accepted. It is not finished.
    Accepted,
    Error,
    /// Dispatched without a definite result. Follow the retry policy of the capability.
    Unknown,
}

/// A response that satisfies the contract. `body` is the complete envelope.
#[derive(Debug, Clone, PartialEq)]
pub struct Response {
    pub status: Status,
    pub body: Map<String, Value>,
    /// The part of a file that came with the envelope.
    pub part: Option<Bytes>,
}

impl Response {
    pub fn parse(body: Map<String, Value>) -> Result<Self, String> {
        if body.get("requestId").and_then(Value::as_str).is_none() {
            return Err("requestId is missing".into());
        }
        let status = match body.get("status").and_then(Value::as_str) {
            Some("ok") => Status::Ok,
            Some("accepted") => Status::Accepted,
            Some("error") => Status::Error,
            Some("unknown") => Status::Unknown,
            _ => return Err("status is invalid".into()),
        };
        let error = body.get("error").and_then(Value::as_object);
        let failed = matches!(status, Status::Error | Status::Unknown);
        if failed != error.is_some_and(|e| e.get("code").is_some_and(Value::is_string)) {
            return Err("error does not match the status".into());
        }
        if status != Status::Error && error.is_some_and(|e| e.contains_key("execution")) {
            return Err("only error may carry an execution impact".into());
        }
        if status == Status::Accepted && !body.get("jobRef").is_some_and(Value::is_object) {
            return Err("accepted requires a jobRef".into());
        }
        Ok(Self {
            status,
            body,
            part: None,
        })
    }

    /// Nothing was sent to a Service.
    pub fn not_started(request_id: &str, code: &str, message: &str) -> Self {
        Self::failure(
            Status::Error,
            request_id,
            json!({"code": code, "message": message, "execution": "not_started"}),
        )
    }

    /// The request was sent and may have taken effect.
    pub fn unknown(request_id: &str, code: &str, message: &str) -> Self {
        Self::failure(Status::Unknown, request_id, json!({"code": code, "message": message}))
    }

    fn failure(status: Status, request_id: &str, error: Value) -> Self {
        let name = if status == Status::Error { "error" } else { "unknown" };
        let Value::Object(body) = json!({"requestId": request_id, "status": name, "error": error}) else {
            unreachable!()
        };
        Self {
            status,
            body,
            part: None,
        }
    }

    pub fn error_code(&self) -> Option<&str> {
        self.body.get("error")?.get("code")?.as_str()
    }

    /// `None` means that the impact is not known, never that nothing happened.
    pub fn execution(&self) -> Option<&str> {
        self.body.get("error")?.get("execution")?.as_str()
    }

    pub fn result(&self) -> Option<&Value> {
        self.body.get("result")
    }

    /// Business data of a call.
    pub fn data(&self) -> Option<&Value> {
        self.result()?.get("data")
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn fixtures(text: &str) -> Vec<Value> {
        serde_json::from_str(text).unwrap()
    }

    #[test]
    fn shared_request_fixtures_are_reproduced() {
        for fixture in fixtures(include_str!("../../../../contract/wire/fixtures/requests.json")) {
            if fixture.get("error").is_some() {
                continue;
            }
            let expected = &fixture["message"];
            let text = |key: &str| expected[key].as_str().map(str::to_owned);
            let mut fields = expected.as_object().unwrap().clone();
            for key in ["requestId", "protocolVersion", "deadline", "sessionId", "projectId"] {
                fields.remove(key);
            }
            let context = Context {
                session_id: text("sessionId"),
                project_id: text("projectId"),
            };
            let built = request(
                &text("requestId").unwrap(),
                &text("deadline").unwrap(),
                &context,
                Value::Object(fields),
            );
            assert_eq!(&built, expected, "{}", fixture["name"]);
        }
    }

    #[test]
    fn shared_response_fixtures_are_accepted_or_refused() {
        for fixture in fixtures(include_str!("../../../../contract/wire/fixtures/responses.json")) {
            let parsed = Response::parse(fixture["message"].as_object().unwrap().clone());
            assert_eq!(
                parsed.is_err(),
                fixture.get("invalid").is_some(),
                "{}: {parsed:?}",
                fixture["name"]
            );
        }
    }
}
