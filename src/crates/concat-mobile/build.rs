// SPDX-License-Identifier: AGPL-3.0-or-later
//! Compile the pinned original runtime resources into the Android engine.
include!("../concat-agent/build_support/runtime_assets.rs");

fn main() {
    // Compress the engine's large relocation table. APS2 works with our API 26
    // minimum, whereas the newer RELR encoding would require a newer Android.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") {
        println!("cargo:rustc-link-arg-cdylib=-Wl,--pack-dyn-relocs=android");
    }
    println!("cargo:rerun-if-changed=../concat-agent/build_support/runtime_assets.rs");
    bundle_agent_resources();
}
