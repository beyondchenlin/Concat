// SPDX-License-Identifier: AGPL-3.0-or-later
//! Compile the pinned original runtime resources into the Android engine.
include!("../concat-agent/build_support/runtime_assets.rs");

fn main() {
    println!("cargo:rerun-if-changed=../concat-agent/build_support/runtime_assets.rs");
    bundle_agent_resources();
}
