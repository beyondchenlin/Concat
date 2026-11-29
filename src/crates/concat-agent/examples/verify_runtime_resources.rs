// SPDX-License-Identifier: AGPL-3.0-or-later
//! Validate the real original runtime bundle without creating a runtime host.
use concat_agent::runtime_resources::{RuntimeResources, random_capability};
use std::{fs, path::PathBuf};

fn main() -> Result<(), Box<dyn std::error::Error>> {
    let mut args = std::env::args_os().skip(1);
    let root = PathBuf::from(args.next().ok_or("bundle directory required")?);
    let transport = PathBuf::from(args.next().ok_or("compiled transport source required")?);
    if args.next().is_some() {
        return Err("unexpected argument".into());
    }
    let names = [
        "manifest.json",
        "index.html",
        "runtime.js",
        "bootstrap.js",
        "PI-LICENSE.txt",
    ];
    let assets: Vec<_> = names
        .iter()
        .map(|name| fs::read(root.join(name)))
        .collect::<Result<_, _>>()?;
    let borrowed: Vec<_> = names
        .iter()
        .zip(&assets)
        .map(|(name, bytes)| (*name, bytes.as_slice()))
        .collect();
    let capability = random_capability()?;
    let template = fs::read_to_string(transport)?;
    let resources = RuntimeResources::checked(
        &borrowed,
        PathBuf::from("isolated-fixture-cache"),
        &capability,
        &template,
    )?;
    for path in [
        "/index.html",
        "/runtime.js",
        "/bootstrap.js",
        "/transport.js",
    ] {
        if resources.resource(path).is_none() {
            return Err("reviewed resource missing".into());
        }
    }
    if resources
        .resource("https://other.invalid/runtime.js")
        .is_some()
        || resources.resource("/manifest.json").is_some()
    {
        return Err("resource allowlist violated".into());
    }
    let (_, bytes) = resources
        .resource("/transport.js")
        .ok_or("transport missing")?;
    let text = String::from_utf8(bytes)?;
    if !text.contains(&capability) || text.contains("__BKCAT_COMPONENT__") {
        return Err("component binding did not replace placeholder".into());
    }
    println!(
        "verified actual pinned runtime, manifest hashes, component binding and resource allowlist"
    );
    Ok(())
}
