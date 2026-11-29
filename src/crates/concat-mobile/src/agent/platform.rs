// SPDX-License-Identifier: AGPL-3.0-or-later
//! Native Android adapter to the one editor session, not another engine.
pub(super) use super::generation::GenerationRequest;
use super::{AgentBridge, tool_approval::NativeToolPermissions};
pub(super) use concat_agent::editor_link::{CurrentProject, NativeProjectLink as Live};
use concat_agent::tool_approval::PermissionUi;
use std::sync::Arc;

pub(super) struct PlatformState {
    pub(super) ui: Arc<dyn crate::embedded::RuntimeUi>,
}
pub(super) fn on_ui_thread() -> Result<bool, String> {
    crate::runtime_host::on_ui_thread()
}
pub(super) fn cancel_pending(live: &Live) {
    live.stop();
}
pub(super) fn current_project(live: &Live) -> Result<Option<CurrentProject>, String> {
    live.current_project()
        .map(Some)
        .map_err(|error| error.to_string())
}
pub(super) fn new_tool_permissions(bridge: &AgentBridge) -> NativeToolPermissions {
    let ui: Arc<dyn PermissionUi> = bridge._platform.ui.clone();
    NativeToolPermissions::new(ui)
}

// The receipt has already been verified by the shared task owner.
pub(super) fn edit_applied(bridge: &AgentBridge) {
    bridge.runtime_ui().editor_changed();
}
