// SPDX-License-Identifier: AGPL-3.0-or-later
//! Desktop binding of the common native tool consent state machine.
use concat_agent::tool_approval::{NativeToolPermissions as Shared, PermissionUi};
use std::sync::Arc;

pub(crate) use concat_agent::tool_approval::PermissionView;

struct DesktopPermissionUi;
impl PermissionUi for DesktopPermissionUi {
    fn text(&self, key: &str) -> String {
        crate::i18n::t(key)
    }
    fn changed(&self) {
        let _ = slint::invoke_from_event_loop(crate::agent::window::refresh_tool_permission);
    }
}

/// Every session retains its own independent native consent gate.
pub(crate) struct NativeToolPermissions(Shared);
impl Default for NativeToolPermissions {
    fn default() -> Self {
        Self(Shared::new(Arc::new(DesktopPermissionUi)))
    }
}
impl std::ops::Deref for NativeToolPermissions {
    type Target = Shared;
    fn deref(&self) -> &Self::Target {
        &self.0
    }
}
