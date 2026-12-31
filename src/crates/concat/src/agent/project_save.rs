// SPDX-License-Identifier: AGPL-3.0-or-later

use concat_host::{
    projects,
    session::{PendingSave, WrittenProjectSave, write_save_with_receipt},
};

/// Capture once, before dispatch. The native authority, immutable document
/// and write order live together in the host capture, not in the GUI.
pub(crate) struct NativeSnapshot {
    pub(crate) path: String,
    pub(crate) project_id: String,
    pub(crate) session: u64,
    pub(crate) revision: u64,
    pending: PendingSave,
}

pub(crate) struct IdentityOpened<T> {
    pub(crate) saved: Option<Result<projects::Saved, String>>,
    pub(crate) journal_error: Option<String>,
    pub(crate) loaded: Result<T, String>,
}

impl NativeSnapshot {
    pub(crate) fn capture(session: &mut concat_host::Session) -> Result<Self, String> {
        let pending = session.prepare_save(None)?;
        Ok(Self {
            path: pending.folder().to_string_lossy().into_owned(),
            project_id: pending.project_identity().to_owned(),
            session: pending.session_id(),
            revision: pending.revision(),
            pending,
        })
    }

    #[cfg(test)]
    pub(crate) fn document(&self) -> &concat_doc::Document<concat_doc::model::Model> {
        self.pending.document()
    }

    /// The callback sees only a genuine complete native write, never a
    /// superseded ticket or a failed/partly published save.
    pub(crate) fn save(
        &self,
        record_written: impl FnOnce(&WrittenProjectSave) -> Option<String>,
    ) -> (Result<projects::Saved, String>, Option<String>) {
        match write_save_with_receipt(&self.pending) {
            Ok(Some(receipt)) => {
                let journal_error = record_written(&receipt);
                (Ok(projects::Saved::Written), journal_error)
            }
            Ok(None) => (Ok(projects::Saved::Superseded), None),
            Err(error) => (Err(error), None),
        }
    }

    /// Bind the independent writing workspace to the captured native
    /// directory, not an arbitrary path with a matching identity string.
    /// An already durable identity needs no save. A first binding requires
    /// the verified native write, then a fresh storage check.
    pub(crate) fn open_identity<T>(
        self,
        record_written: impl FnOnce(&WrittenProjectSave) -> Option<String>,
        load: impl FnOnce(String, String) -> Result<T, String>,
    ) -> Result<IdentityOpened<T>, String> {
        if self.pending.verify_current_storage()?.as_deref() == Some(&self.project_id) {
            return Ok(IdentityOpened {
                saved: None,
                journal_error: None,
                loaded: load(self.path, self.project_id),
            });
        }
        let (saved, journal_error) = self.save(record_written);
        let loaded = match &saved {
            Ok(_) => match self.pending.verify_current_storage() {
                Ok(Some(id)) if id == self.project_id => load(self.path, self.project_id),
                _ => Err("script.locationCheck".to_owned()),
            },
            Err(error) => Err(format!("script.identitySaveFailed\n{error}")),
        };
        Ok(IdentityOpened {
            saved: Some(saved),
            journal_error,
            loaded,
        })
    }
}
