// SPDX-License-Identifier: AGPL-3.0-or-later
//! Trusted Android native agent session. No exported generic model entry,
//! automatic recovery approval or scheduler startup is introduced here.

pub(crate) mod generation;
pub(crate) mod native;
mod platform;
pub(crate) mod tasks;
pub(crate) mod tool_approval {
    pub(crate) use concat_agent::tool_approval::{NativeToolPermissions, PermissionView};
}
include!("../../../concat-agent/shared/native_runtime/bridge.rs");

impl AgentBridge {
    pub(crate) fn owns_written_save(
        &self,
        receipt: &concat_host::session::WrittenProjectSave,
    ) -> bool {
        self.live.owns_written_save(receipt)
    }

    pub(crate) fn owns_project_session(
        &self,
        current: &concat_agent::editor_link::CurrentProject,
    ) -> bool {
        self.live.owns_project_session(current)
    }

    pub(crate) fn runtime_ui(&self) -> &dyn crate::embedded::RuntimeUi {
        self._platform.ui.as_ref()
    }

    /// Bind the editor actually selected by the Android UI. The final task
    /// owner must be installed and validated before a platform session may
    /// accept native edit requests. This module is not an exported API.
    pub(crate) fn acquire_for_editor(
        editor: &crate::EditorApi,
        selected: &platform::CurrentProject,
        locked_tracks: std::collections::HashSet<String>,
        ui: Arc<dyn crate::embedded::RuntimeUi>,
        final_guard: Arc<concat_agent::editor_link::NativeEditGuard>,
    ) -> Result<Self, String> {
        if platform::on_ui_thread()? {
            return Err("native agent acquisition must run off the editing thread".into());
        }
        let dirs = editor.agent_dirs()?;
        let storage = dirs.data.join("bk-cat").join("agent-session");
        std::fs::create_dir_all(&storage).map_err(|e| format!("create agent storage: {e}"))?;
        let owner = Arc::new(SessionOwner::acquire(&storage).map_err(|e| e.to_string())?);
        let token = owner.token();
        let live = editor
            .bind_agent_project(
                &selected.path,
                selected.session_id,
                selected.revision,
                Arc::clone(&owner),
                token.clone(),
                locked_tracks,
                final_guard,
            )
            .map_err(|e| e.to_string())?;
        let actual = live.current_project().map_err(|e| e.to_string())?;
        if actual != *selected {
            return Err("selected project changed before native binding".into());
        }
        let open = live.open_projects();
        let exporter = live.exporter();
        Self::from_native_owner(
            &dirs,
            owner,
            token,
            live,
            open,
            exporter,
            platform::PlatformState { ui },
        )
    }
}
fn native_edit_checkpoint(
    _point: concat_agent::editor_protocol::EditCheckpoint,
    _operation_id: u64,
    _reply: Option<&Value>,
) -> Result<(), ApiError> {
    Ok(())
}
