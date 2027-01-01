//! Maps capabilities to MCP tools and envelopes to tool results.

use std::collections::{BTreeMap, BTreeSet};

use runtime_client::{Response, Status};
use serde_json::{Map, Value, json};

use crate::files::{self, Parameter};

/// Metadata key for the idempotency key of `safe` capabilities, in requests and results.
pub const KEY_META: &str = "com.kylinos.ai.capability/idempotencyKey";

#[derive(Debug, Clone, PartialEq)]
pub struct Target {
    pub service: String,
    pub capability: String,
    pub version: String,
    /// The capability deduplicates by key, so the caller must be told the key it used.
    pub keyed: bool,
    pub files: Vec<Parameter>,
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
            let mut newest = BTreeSet::new();
            for capability in service["capabilities"].as_array().into_iter().flatten() {
                let (Some(id), Some(version)) = (capability["capabilityId"].as_str(), capability["capabilityVersion"].as_str())
                else {
                    continue;
                };
                // Versions of a capability are listed newest first. Older majors get their own name.
                let major = version.split('.').next().unwrap_or(version);
                let suffix = if newest.insert(id) {
                    String::new()
                } else {
                    format!("_v{major}")
                };
                let name = catalog.free_name(&format!("{service_id}__{id}{suffix}"));
                let mut schema = object_schema(&capability["inputSchema"]);
                let files = files::parameters(&mut schema);
                let retry = capability["retryPolicy"].as_str().unwrap_or("unsafe");
                catalog.tools.push(json!({
                    "name": name,
                    "title": capability["name"],
                    "description": description(service, capability),
                    "inputSchema": schema,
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
                    files,
                };
                catalog.targets.insert(name, target);
            }
        }
        catalog
    }

    /// Tool names allow fewer characters than capability IDs, so different IDs can collide.
    fn free_name(&self, id: &str) -> String {
        let base: String = id
            .chars()
            .take(60)
            .map(|c| {
                if c.is_ascii_alphanumeric() || c == '_' || c == '-' {
                    c
                } else {
                    '_'
                }
            })
            .collect();
        (1..)
            .map(|n| if n == 1 { base.clone() } else { format!("{base}_{n}") })
            .find(|name| !self.targets.contains_key(name))
            .expect("the numbers do not run out")
    }
}

/// Longest schema or note that goes into a description. Every tool costs the Agent context.
const MAX_INLINE_BYTES: usize = 4096;

/// Adds published JSON for the Agent to read. MCP has `outputSchema`, but clients check answers against it and
/// may drop one that differs, although the operation was carried out. Many also hide it from the model.
fn inline(parts: &mut Vec<String>, intro: &str, value: &Value) {
    let Some(object) = value.as_object().filter(|object| !object.is_empty()) else {
        return;
    };
    let mut object = object.clone();
    object.remove("$schema");
    let text = Value::Object(object).to_string();
    parts.push(if text.len() <= MAX_INLINE_BYTES {
        format!("{intro}: {text}")
    } else {
        format!("{intro}: too long to be shown here.")
    });
}

/// The Agent sees nothing of a Service but its tools, so everything it needs has to be in here: what the tool
/// does to the screen, what comes back and how to treat an unknown result.
fn description(service: &Value, capability: &Value) -> String {
    let mut parts = vec![format!(
        "{}: {}",
        service["name"].as_str().unwrap_or_default(),
        capability["description"]
            .as_str()
            .or(capability["name"].as_str())
            .unwrap_or_default()
    )];
    if let Some(about) = service["description"].as_str().filter(|text| !text.trim().is_empty()) {
        parts.push(format!("About this service: {about}"));
    }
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
    inline(
        &mut parts,
        "JSON Schema of result.data on success",
        &capability["outputSchema"],
    );
    inline(&mut parts, "Notes", &capability["details"]);
    // Services decide how their texts end, so a space would let sentences run together.
    parts.join("\n")
}

/// MCP requires an object schema at the top level.
fn object_schema(schema: &Value) -> Map<String, Value> {
    let mut schema = schema.as_object().cloned().unwrap_or_default();
    schema.insert("type".to_owned(), json!("object"));
    schema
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
    fn long_tool_names_still_get_distinct_suffixes_after_cleaning() {
        let prefix = "a".repeat(54);
        let services = [json!({"serviceId": "svc", "capabilities": [
            capability(&format!("{prefix}甲read"), "1.0", "read_only"),
            capability(&format!("{prefix}乙write"), "1.0", "unsafe"),
        ]})];
        let catalog = Catalog::from_services(&services);
        assert_eq!(catalog.tools[0]["name"], format!("svc__{prefix}_"));
        assert_eq!(catalog.tools[1]["name"], format!("svc__{prefix}__2"));
    }

    #[test]
    fn descriptions_tell_what_the_service_is_for_and_what_comes_back() {
        let mut open = capability("open", "2.0", "unsafe");
        open["description"] = json!("Starts a session.");
        open["outputSchema"] =
            json!({"$schema": "https://json-schema.org/draft/2020-12/schema", "type": "object", "required": ["controlId"]});
        open["details"] = json!({"maxSeconds": 90});
        let mut long = capability("read", "2.0", "read_only");
        long["outputSchema"] = json!({"description": "x".repeat(MAX_INLINE_BYTES)});
        let services = [
            json!({"serviceId": "phone", "name": "Phone", "description": "Call open, read, close.", "capabilities": [open, long]}),
        ];
        let tools = Catalog::from_services(&services).tools;
        assert_eq!(tools[0]["name"], "phone__open");
        assert_eq!(tools[1]["name"], "phone__read");
        let text = tools[0]["description"].as_str().unwrap();
        assert!(text.starts_with("Phone: Starts a session.\nAbout this service: Call open, read, close.\n"));
        assert!(text.contains(r#"JSON Schema of result.data on success: {"required":["controlId"],"type":"object"}"#));
        assert!(text.contains(r#"Notes: {"maxSeconds":90}"#));
        assert!(tools[0].get("outputSchema").is_none());
        let text = tools[1]["description"].as_str().unwrap();
        assert!(text.ends_with("too long to be shown here.") && text.len() < 1000);

        // Nothing is added for what a Service leaves out.
        let plain = Catalog::from_services(&[
            json!({"serviceId": "svc", "name": "Service", "capabilities": [capability("a", "1.0", "unsafe")]}),
        ]);
        let text = plain.tools[0]["description"].as_str().unwrap();
        assert!(!text.contains("About this service") && !text.contains("JSON Schema") && !text.contains("Notes"));
    }

    #[test]
    fn unknown_results_are_errors_that_keep_the_envelope() {
        let value = result(&Response::unknown("r1", "DEADLINE_EXCEEDED", "late"), Some("k1"));
        assert_eq!(value["isError"], true);
        assert_eq!(value["structuredContent"]["status"], "unknown");
        assert_eq!(value["_meta"][KEY_META], "k1");
    }
}
