// SPDX-License-Identifier: AGPL-3.0-or-later
//! Read-only schema inventory for repeatable protocol budget review.
fn main() {
    let public = concat_mcp::tools::Toolbox::new().list();
    let embedded = concat_mcp::tools::Toolbox::embedded().list();
    let output = serde_json::json!({"public":public,"embedded":embedded});
    println!(
        "{}",
        serde_json::to_string(&output).expect("schema inventory serializes")
    );
}
