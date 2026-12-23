//! Maps capabilities to MCP tools and envelopes to tool results.

use std::collections::BTreeMap;

use runtime_client::{Response, Status};
use serde_json::{Map, Value, json};

/// Metadata key for the idempotency key of `safe` capabilities, in requests and results.
pub const KEY_META: &str = "dev.moss.runtime/idempotencyKey";

#[derive(Debug, Clone, PartialEq)]
pub struct Target {
    pub service: String,
    pub capability: String,
    pub version: String,
    /// The capability deduplicates by key, so the caller must be told the key it used.
    pub keyed: bool,
}

/// Tools by name with the capability each one calls.
#[derive(Debug, Default, Clone)]
pub struct Catalog {
    pub tools: Vec<Value>,
    pub targets: BTreeMap<String, Target>,
}

impl Catalog {
    /// Builds tools from the `services` of a detailed discover result.
    pub fn from_services(services: &[Value]) -> Self {
        let mut catalog = Self::default();
        for service in services {
            let Some(service_id) = service["serviceId"].as_str() else {
                continue;
            };
            let mut newest: BTreeMap<&str, ()> = BTreeMap::new();
            for capability in service["capabilities"].as_array().into_iter().flatten() {
                let (Some(id), Some(version)) = (capability["capabilityId"].as_str(), capability["capabilityVersion"].as_str())
                else {
                    continue;
                };
                // Versions of a capability are listed newest first. Older majors get their own name.
                let major = version.split('.').next().unwrap_or(version);
                let suffix = if newest.insert(id, ()).is_none() {
                    String::new()
                } else {
                    format!("_v{major}")
                };
                let name = catalog.free_name(&format!("{service_id}__{id}{suffix}"));
                let retry = capability["retryPolicy"].as_str().unwrap_or("unsafe");
                catalog.tools.push(json!({
                    "name": name,
                    "title": capability["name"],
                    "description": description(service, capability),
                    "inputSchema": object_schema(&capability["inputSchema"]),
                    "annotations": {
                        "readOnlyHint": retry == "read_only",
                        "idempotentHint": retry != "unsafe",
                    },
                }));
                let target = Target {
                    service: service_id.to_owned(),
                    capability: id.to_owned(),
                    version: version.to_owned(),
                    keyed: retry == "safe",
                };
                catalog.targets.insert(name, target);
            }
        }
        catalog
    }

    /// Tool names allow fewer characters than capability IDs, so different IDs can collide.
    fn free_name(&self, id: &str) -> String {
        let clean: String = id
            .chars()
            .map(|c| {
                if c.is_ascii_alphanumeric() || c == '_' || c == '-' {
                    c
                } else {
                    '_'
                }
            })
            .collect();
        let base = &clean[..clean.len().min(60)];
        (1..)
            .map(|n| if n == 1 { base.to_owned() } else { format!("{base}_{n}") })
            .find(|name| !self.targets.contains_key(name))
            .expect("the numbers do not run out")
    }
}

/// The Agent needs to know what a tool does to the screen and how to treat an unknown result.
fn description(service: &Value, capability: &Value) -> String {
    let mut parts = vec![format!(
        "{}: {}",
        service["name"].as_str().unwrap_or_default(),
        capability["description"]
            .as_str()
            .or(capability["name"].as_str())
            .unwrap_or_default()
    )];
    match capability["mode"].as_str() {
        Some("job") => parts.push("Starts a job and returns a jobRef.".to_owned()),
        Some("subscription") => parts.push("Returns a subscriptionRef. Events arrive as log notifications.".to_owned()),
        _ => {}
    }
    if capability["interaction"] == "user" {
        parts.push("Needs the user to act on the device.".to_owned());
    }
    if let Some(resource) = capability["exclusiveResource"].as_str() {
        parts.push(format!("Uses {resource} exclusively."));
    }
    parts.push(match capability["retryPolicy"].as_str() {
        Some("read_only") => "If the result is unknown, it can be repeated.".to_owned(),
        Some("safe") => format!(
            r#"For retries, set params._meta["{KEY_META}"] before the first call. If the result is unknown, reuse that key and the same arguments."#
        ),
        _ => "If the result is unknown, check the current state before trying again.".to_owned(),
    });
    parts.join(" ")
}

/// MCP requires an object schema at the top level.
fn object_schema(schema: &Value) -> Value {
    let mut schema = schema.as_object().cloned().unwrap_or_default();
    schema.insert("type".to_owned(), json!("object"));
    Value::Object(schema)
}

pub fn result(response: &Response, key: Option<&str>) -> Value {
    let envelope = Value::Object(response.body.clone());
    let mut result = Map::new();
    result.insert("content".to_owned(), json!([{"type": "text", "text": envelope.to_string()}]));
    result.insert("structuredContent".to_owned(), envelope);
    result.insert(
        "isError".to_owned(),
        json!(matches!(response.status, Status::Error | Status::Unknown)),
    );
    if let Some(key) = key {
        result.insert("_meta".to_owned(), json!({ KEY_META: key }));
    }
    Value::Object(result)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn capability(id: &str, version: &str, retry: &str) -> Value {
        json!({"capabilityId": id, "capabilityVersion": version, "name": id, "retryPolicy": retry, "mode": "unary", "inputSchema": {"type": "object", "required": ["a"]}})
    }

    #[test]
    fn tools_keep_schemas_and_resolve_to_their_capability() {
        let services = [json!({"serviceId": "svc", "name": "Service", "capabilities": [
            capability("text.read", "2.1", "read_only"), capability("text.read", "1.0", "read_only"), capability("text_read", "1.0", "safe"),
        ]})];
        let catalog = Catalog::from_services(&services);
        let names: Vec<_> = catalog.tools.iter().map(|tool| tool["name"].as_str().unwrap()).collect();
        assert_eq!(names, ["svc__text_read", "svc__text_read_v1", "svc__text_read_2"]);
        assert_eq!(catalog.targets["svc__text_read"].version, "2.1");
        assert_eq!(catalog.targets["svc__text_read_v1"].version, "1.0");
        assert_eq!(catalog.targets["svc__text_read_2"].capability, "text_read");
        assert!(catalog.targets["svc__text_read_2"].keyed);
        assert!(catalog.tools[2]["description"].as_str().unwrap().contains(KEY_META));
        assert_eq!(catalog.tools[0]["inputSchema"]["required"], json!(["a"]));
        assert_eq!(catalog.tools[0]["annotations"]["readOnlyHint"], true);
    }

    #[test]
    fn unknown_results_are_errors_that_keep_the_envelope() {
        let value = result(&Response::unknown("r1", "DEADLINE_EXCEEDED", "late"), Some("k1"));
        assert_eq!(value["isError"], true);
        assert_eq!(value["structuredContent"]["status"], "unknown");
        assert_eq!(value["_meta"][KEY_META], "k1");
    }
}
