// SPDX-License-Identifier: AGPL-3.0-or-later
//! Compact local definitions of schemas that already require references.
//! No field, annotation, default, validation clause or external reference is
//! removed. Ordinary inline-only tools do not gain reference requirements.
use serde_json::{Map, Value, json};
use std::collections::{BTreeMap, BTreeSet};

const REF: &str = "#/$defs/";
const SCALAR: &[&str] = &[
    "type",
    "format",
    "minimum",
    "maximum",
    "exclusiveMinimum",
    "exclusiveMaximum",
    "multipleOf",
    "minLength",
    "maxLength",
    "pattern",
    "minItems",
    "maxItems",
    "uniqueItems",
    "minProperties",
    "maxProperties",
    "enum",
    "const",
];
const ANNOTATIONS: &[&str] = &[
    "description",
    "default",
    "title",
    "examples",
    "deprecated",
    "readOnly",
    "writeOnly",
    "$comment",
];

#[derive(Default)]
struct Receipt {
    generated: BTreeSet<String>,
    renamed: BTreeMap<String, String>,
}

// Walk schema positions only. Literal defaults/examples are never schemas.
fn children(node: &mut Value, f: &mut impl FnMut(&mut Value)) {
    let Some(obj) = node.as_object_mut() else {
        return;
    };
    for key in [
        "properties",
        "$defs",
        "patternProperties",
        "dependentSchemas",
    ] {
        if let Some(map) = obj.get_mut(key).and_then(Value::as_object_mut) {
            for v in map.values_mut() {
                f(v);
            }
        }
    }
    for key in ["oneOf", "anyOf", "allOf", "prefixItems"] {
        if let Some(items) = obj.get_mut(key).and_then(Value::as_array_mut) {
            for v in items {
                f(v);
            }
        }
    }
    for key in [
        "items",
        "additionalProperties",
        "not",
        "if",
        "then",
        "else",
        "contains",
        "propertyNames",
        "unevaluatedProperties",
        "unevaluatedItems",
    ] {
        if let Some(v) = obj.get_mut(key) {
            f(v);
        }
    }
}

fn walk(node: &mut Value, f: &mut impl FnMut(&mut Value)) {
    f(node);
    children(node, &mut |v| walk(v, f));
}

fn primitive(node: &Value) -> Option<Value> {
    let obj = node.as_object()?;
    if !obj.contains_key("type")
        || obj
            .keys()
            .any(|k| !SCALAR.contains(&k.as_str()) && !ANNOTATIONS.contains(&k.as_str()))
    {
        return None;
    }
    let map: Map<String, Value> = obj
        .iter()
        .filter(|(k, _)| SCALAR.contains(&k.as_str()))
        .map(|(k, v)| (k.clone(), v.clone()))
        .collect();
    (map.len() > 1).then_some(Value::Object(map))
}

fn next_name(defs: &Map<String, Value>, counter: &mut usize) -> String {
    // Some otherwise useful JSON clients fold object keys. Keep generated
    // definition names unique under ASCII case folding as well.
    const LETTERS: &[u8] = b"abcdefghijklmnopqrstuvwxyz0123456789";
    loop {
        let i = *counter;
        *counter += 1;
        let prefix = LETTERS[i % LETTERS.len()] as char;
        let name = if i < LETTERS.len() {
            prefix.to_string()
        } else {
            format!("{prefix}{}", i / LETTERS.len() - 1)
        };
        if !defs.keys().any(|key| key.eq_ignore_ascii_case(&name)) {
            return name;
        }
    }
}

fn reference(name: &str) -> Value {
    json!({"$ref":format!("{REF}{name}")})
}

fn saving(text: &str, n: usize, name: &str) -> isize {
    let replaced = text.len() as isize - reference(name).to_string().len() as isize;
    // Extra name, colon, quotes and comma inside the existing definitions.
    replaced * n as isize - (text.len() + name.len() + 4) as isize
}

fn count(map: &mut BTreeMap<String, (Value, usize)>, node: Value) {
    let text = node.to_string();
    map.entry(text)
        .and_modify(|(_, n)| *n += 1)
        .or_insert((node, 1));
}

fn no_scope_change(text: &str) -> bool {
    ![
        "\"$defs\"",
        "\"$id\"",
        "\"$anchor\"",
        "\"$dynamicRef\"",
        "\"$dynamicAnchor\"",
    ]
    .iter()
    .any(|key| text.contains(key))
}

fn best(map: BTreeMap<String, (Value, usize)>, name: &str) -> Option<(String, Value)> {
    map.into_iter()
        .filter(|(s, (_, n))| *n > 1 && saving(s, *n, name) > 0)
        .max_by_key(|(s, (_, n))| saving(s, *n, name))
        .map(|(s, (v, _))| (s, v))
}

/// The returned receipt is used by the exact round-trip test, never emitted
/// on the wire. Local definition names are not request fields; retain Command
/// (the established recursion anchor) and all other public schema properties.
fn pack(schema: &mut Value) -> Receipt {
    let mut receipt = Receipt::default();
    // The packer is limited to one local reference scope. If future
    // generators add anchors, nested definitions or external references,
    // leave the schema alone rather than risk a different resolution.
    let mut unsupported = false;
    if let Some(defs) = schema.get("$defs").and_then(Value::as_object) {
        let names: BTreeSet<String> = defs.keys().cloned().collect();
        let mut check_scope = |node: &mut Value| {
            if let Some(o) = node.as_object() {
                if ["$id", "$anchor", "$dynamicRef", "$dynamicAnchor"]
                    .iter()
                    .any(|k| o.contains_key(*k))
                    || o.get("$ref").is_some_and(|v| {
                        v.as_str()
                            .and_then(|r| r.strip_prefix(REF))
                            .is_none_or(|n| !names.contains(n))
                    })
                {
                    unsupported = true;
                }
            }
        };
        walk(schema, &mut check_scope);
        if let Some(defs) = schema.get_mut("$defs").and_then(Value::as_object_mut) {
            for def in defs.values_mut() {
                walk(def, &mut |node| {
                    if node.get("$defs").is_some() {
                        unsupported = true;
                    }
                });
            }
        }
    }
    if unsupported {
        return receipt;
    }
    let Some(Value::Object(mut defs)) = schema.get_mut("$defs").map(Value::take) else {
        return receipt;
    };
    let originals: Vec<_> = defs.keys().cloned().collect();
    let mut sequence = 0;
    let mut groups = BTreeMap::new();
    for def in defs.values_mut() {
        walk(def, &mut |node| {
            if let Some(base) = primitive(node) {
                count(&mut groups, base);
            }
        });
    }
    // Primitive groups are disjoint. Preserve sibling annotations exactly.
    while !groups.is_empty() {
        let name = next_name(&defs, &mut sequence);
        let Some(key) = groups
            .iter()
            .filter(|(key, (_, n))| *n > 1 && saving(key, *n, &name) > 0)
            .max_by_key(|(key, (_, n))| saving(key, *n, &name))
            .map(|(key, _)| key.clone())
        else {
            break;
        };
        let (base, _) = groups.remove(&key).expect("counted primitive");
        for def in defs.values_mut() {
            walk(def, &mut |node| {
                if primitive(node).as_ref() == Some(&base) {
                    let obj = node.as_object_mut().expect("primitive object");
                    for k in base.as_object().expect("base object").keys() {
                        obj.remove(k);
                    }
                    obj.insert("$ref".into(), json!(format!("{REF}{name}")));
                }
            });
        }
        defs.insert(name.clone(), base);
        receipt.generated.insert(name);
    }
    // Factor only complete equal subschemas in the same document scope.
    // All accepted moves strictly reduce serialized bytes.
    loop {
        let mut groups = BTreeMap::new();
        for def in defs.values_mut() {
            children(def, &mut |node| {
                walk(node, &mut |v| {
                    if v.is_object() && no_scope_change(&v.to_string()) {
                        count(&mut groups, v.clone());
                    }
                })
            });
        }
        let name = next_name(&defs, &mut sequence);
        let Some((_key, base)) = best(groups, &name) else {
            break;
        };
        for def in defs.values_mut() {
            children(def, &mut |node| {
                walk(node, &mut |v| {
                    if *v == base {
                        *v = reference(&name);
                    }
                })
            });
        }
        defs.insert(name.clone(), base);
        receipt.generated.insert(name);
    }
    // Shorten only document-local definition identifiers, not JSON field
    // names, descriptions or the known recursive Command reference.
    for old in originals {
        if old == "Command" {
            continue;
        }
        let name = next_name(&defs, &mut sequence);
        if name.len() >= old.len() {
            continue;
        }
        if let Some(body) = defs.remove(&old) {
            defs.insert(name.clone(), body);
            receipt.renamed.insert(old, name);
        }
    }
    schema["$defs"] = Value::Object(defs);
    walk(schema, &mut |node| {
        if let Some(Value::String(r)) = node.get_mut("$ref") {
            if let Some(name) = r.strip_prefix(REF).and_then(|key| receipt.renamed.get(key)) {
                *r = format!("{REF}{name}");
            }
        }
    });
    receipt
}

pub(super) fn compact_local_definitions(schema: &mut Value) {
    if schema.get("$defs").is_some_and(Value::is_object) {
        let _ = pack(schema);
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn undo(schema: &mut Value, receipt: &Receipt) {
        let reverse: BTreeMap<_, _> = receipt
            .renamed
            .iter()
            .map(|(k, v)| (v.clone(), k.clone()))
            .collect();
        walk(schema, &mut |v| {
            if let Some(Value::String(r)) = v.get_mut("$ref") {
                if let Some(old) = r.strip_prefix(REF).and_then(|k| reverse.get(k)) {
                    *r = format!("{REF}{old}")
                }
            }
        });
        let mut defs = schema
            .get_mut("$defs")
            .map(Value::take)
            .and_then(|v| v.as_object().cloned())
            .unwrap();
        for (name, old) in &reverse {
            let body = defs.remove(name).expect("renamed body");
            assert!(defs.insert(old.clone(), body).is_none());
        }
        fn expand(v: &mut Value, defs: &Map<String, Value>, generated: &BTreeSet<String>) {
            loop {
                let Some(name) = v
                    .get("$ref")
                    .and_then(Value::as_str)
                    .and_then(|r| r.strip_prefix(REF))
                    .filter(|n| generated.contains(*n))
                    .map(str::to_owned)
                else {
                    break;
                };
                let mut body = defs[&name].as_object().expect("generated schema").clone();
                let obj = v.as_object_mut().expect("reference");
                obj.remove("$ref");
                for (k, x) in std::mem::take(obj) {
                    assert!(body.insert(k, x).is_none(), "overlapping schema clause");
                }
                *v = Value::Object(body);
            }
            children(v, &mut |c| expand(c, defs, generated));
        }
        let all = defs.clone();
        defs.retain(|name, _| !receipt.generated.contains(name));
        for def in defs.values_mut() {
            expand(def, &all, &receipt.generated);
        }
        schema["$defs"] = Value::Object(defs);
        expand(schema, &all, &receipt.generated);
    }

    #[test]
    fn packing_is_exactly_reversible_for_recursive_edit_methods() {
        let schemas = super::super::Schemas::generate();
        for method in ["edit.apply", "edit.applyGuarded"] {
            let original = schemas.method_unpacked(method).expect("method");
            let mut packed = original.clone();
            let receipt = pack(&mut packed);
            assert!(packed.to_string().len() < original.to_string().len());
            assert!(packed.pointer("/$defs/Command").is_some());
            let definitions = packed["$defs"].as_object().expect("definitions");
            let folded: BTreeSet<_> = definitions.keys().map(|k| k.to_ascii_lowercase()).collect();
            assert_eq!(
                folded.len(),
                definitions.len(),
                "case-fold collision: {method}"
            );
            undo(&mut packed, &receipt);
            assert_eq!(packed, original, "lossless {method}");
        }
    }

    #[test]
    fn inline_schema_and_literal_defaults_are_not_reinterpreted() {
        let mut value = json!({"type":"object","properties":{"payload":{"type":"object","default":{"type":"integer","$ref":"literal"}}}});
        let prior = value.clone();
        compact_local_definitions(&mut value);
        assert_eq!(value, prior);
    }
}
