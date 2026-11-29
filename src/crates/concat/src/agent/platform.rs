// SPDX-License-Identifier: AGPL-3.0-or-later
//! Desktop-specific native adapters. Shared protocol code never imports Slint.
use super::{AgentBridge, tool_approval::NativeToolPermissions};
pub(super) use crate::live::{CurrentProject, Live};
pub(super) use crate::panes::script::GenerationRequest;
pub(super) type PlatformState = ();

pub(super) fn on_ui_thread() -> Result<bool, String> {
    let mut result = false;
    crate::host::Shell::with(|_, _| result = true);
    Ok(result)
}
pub(super) fn cancel_pending(live: &Live) {
    live.cancel_pending();
}
pub(super) fn current_project(live: &Live) -> Result<Option<CurrentProject>, String> {
    live.current_project().map_err(|error| error.to_string())
}
pub(super) fn new_tool_permissions(_: &AgentBridge) -> NativeToolPermissions {
    NativeToolPermissions::default()
}

// The actual desktop window publishes its own native edit result.
pub(super) fn edit_applied(_: &AgentBridge) {}
