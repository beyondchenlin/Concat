// SPDX-License-Identifier: AGPL-3.0-or-later
//! Identity is a build decision, never a runtime environment switch or a side
//! effect of --all-features. Cargo tracks it when reusing cached host artifacts.
fn main() {
    println!("cargo:rerun-if-env-changed=BK_CUT_BUILD_IDENTITY");
    println!("cargo:rustc-check-cfg=cfg(bkcut_product_identity)");
    println!("cargo:rustc-check-cfg=cfg(bkcut_android_beta)");
    let selected = match std::env::var("BK_CUT_BUILD_IDENTITY") {
        Ok(value) => value,
        Err(std::env::VarError::NotPresent) => "isolated".to_owned(),
        Err(_) => panic!("BK_CUT_BUILD_IDENTITY must be isolated or production"),
    };
    match selected.as_str() {
        "isolated" => {}
        "production" => println!("cargo:rustc-cfg=bkcut_product_identity"),
        "android-beta" if std::env::var("CARGO_CFG_TARGET_OS").as_deref() == Ok("android") => {
            println!("cargo:rustc-cfg=bkcut_product_identity");
            println!("cargo:rustc-cfg=bkcut_android_beta");
        }
        _ => panic!("Invalid BK_CUT_BUILD_IDENTITY for this target"),
    }
}
