// SPDX-License-Identifier: AGPL-3.0-or-later

// Original editor builds can omit the agent bundle and remain usable. Product
// packaging sets BK_CAT_REQUIRE_AGENT_ASSETS=1 and therefore cannot accidentally
// ship an installer with a missing runtime. Present bundles are validated again
// by RuntimeResources before a platform web view is created.
fn bundle_agent_resources() {
    let root = std::path::PathBuf::from(std::env::var("CARGO_MANIFEST_DIR").expect("manifest dir"))
        .join("../../agent-runtime/dist");
    println!("cargo:rerun-if-changed={}", root.display());
    println!("cargo:rerun-if-env-changed=BK_CAT_REQUIRE_AGENT_ASSETS");
    let names = [
        "manifest.json",
        "index.html",
        "runtime.js",
        "bootstrap.js",
        "PI-LICENSE.txt",
    ];
    let complete = names.iter().all(|name| root.join(name).is_file());
    let target = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    let profile = std::env::var("PROFILE").unwrap_or_default();
    let product_release = matches!(target.as_str(), "windows" | "android")
        && matches!(profile.as_str(), "release" | "app");
    let required =
        product_release || std::env::var("BK_CAT_REQUIRE_AGENT_ASSETS").as_deref() == Ok("1");
    // The original MCP SDK notice is a legal companion to the browser
    // bundle. A product build must not accept a partial generated directory
    // containing executable code but missing its third-party notice.
    let notice = root.join("PI-MCP-THIRD-PARTY-NOTICES/modelcontextprotocol-typescript-sdk.txt");
    println!("cargo:rerun-if-changed={}", notice.display());
    let legal_complete = [root.join("PI-LICENSE.txt"), notice].iter().all(|path| {
        path.metadata()
            .is_ok_and(|meta| meta.is_file() && meta.len() > 0)
    });
    assert!(
        (complete && legal_complete) || !required,
        "build src/agent-runtime with the pinned Pi reference and original license notices before packaging BK CUT"
    );
    let out = std::path::PathBuf::from(std::env::var("OUT_DIR").expect("out dir"));
    let mut table = String::from("pub static ASSETS: &[(&str, &[u8])] = &[\n");
    if complete {
        for name in names {
            let source = root.join(name);
            println!("cargo:rerun-if-changed={}", source.display());
            let target = out.join(format!("bk-cat-{name}"));
            std::fs::copy(&source, &target).expect("copy reviewed runtime resource");
            table.push_str(&format!(
                "    ({name:?}, include_bytes!({:?})),\n",
                target.to_string_lossy()
            ));
        }
    }
    table.push_str("];\n");
    std::fs::write(out.join("agent_assets.rs"), table).expect("write runtime resource table");
}
