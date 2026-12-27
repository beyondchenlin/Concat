// SPDX-License-Identifier: AGPL-3.0-or-later
//! Native-only mobile settings adapter. Credentials never reach EditorApi,
//! WebView messages, model tools, or serialized settings snapshots.
use crate::MobileError;
use concat_agent::configuration::catalogue::{VerificationCapability, VerificationRecord};
use concat_agent::configuration::providers::{PROVIDERS, preset};
use concat_agent::configuration::{
    ChannelDraft, ChannelId, ConfigurationSnapshot, ConfigurationStore, ModelChannel, ModelProtocol,
};
use concat_agent::credentials::{CredentialStatus, Secret, platform_store};
use concat_agent::model_settings::{SettingsMutation, apply_mutation, credential_error, scope};
use concat_agent::network::catalogue::{
    ConfigurationCancellation, now_seconds, refresh_directory, setup_model, verify_model,
};
use serde_json::{Value, json};
use std::sync::{Arc, Mutex, MutexGuard};
use zeroize::Zeroize;

fn failure(code: impl Into<String>) -> MobileError {
    MobileError::Failed {
        reason: code.into(),
    }
}
fn encode(value: Value) -> Result<String, MobileError> {
    serde_json::to_string(&value).map_err(|_| failure("modelSettings.invalidDocument"))
}
fn config_error(error: concat_agent::configuration::ConfigurationError) -> MobileError {
    failure(error.code())
}
fn parse_id(id: &str) -> Result<ChannelId, MobileError> {
    ChannelId::parse(id).map_err(config_error)
}
fn secret_from_bytes(bytes: Vec<u8>) -> Result<Secret, MobileError> {
    match String::from_utf8(bytes) {
        Ok(s) => Secret::new(s).map_err(|e| failure(credential_error(e))),
        Err(e) => {
            let mut bytes = e.into_bytes();
            bytes.zeroize();
            Err(failure("modelSettings.credentialInvalidSecret"))
        }
    }
}

/// One application-owned settings service; no project or agent edit authority.
#[derive(uniffi::Object)]
pub struct MobileModelSettings {
    store: ConfigurationStore,
    operation: Mutex<()>,
    network: Mutex<NetworkState>,
}

#[derive(Default)]
struct NetworkState {
    epoch: u64,
    active: Option<Arc<ConfigurationCancellation>>,
}
struct NetworkRequest<'a>(&'a Mutex<NetworkState>);
impl Drop for NetworkRequest<'_> {
    fn drop(&mut self) {
        if let Ok(mut active) = self.0.lock() {
            active.active = None;
        }
    }
}

impl MobileModelSettings {
    fn enter(&self) -> Result<MutexGuard<'_, ()>, MobileError> {
        self.operation
            .try_lock()
            .map_err(|_| failure("modelSettings.busy"))
    }
    fn expected(&self, version: u64) -> Result<ConfigurationSnapshot, MobileError> {
        let snapshot = self.store.load().map_err(config_error)?;
        if snapshot.version() != version {
            return Err(failure("modelSettings.staleConfiguration"));
        }
        Ok(snapshot)
    }
    fn projection(
        &self,
        snapshot: &ConfigurationSnapshot,
        selected: Option<&ChannelId>,
        message: &str,
    ) -> Result<String, MobileError> {
        encode(json!({
            "version": snapshot.version().to_string(),
            "channels": snapshot.channels(),
            "active": snapshot.active().map(|c| c.id.as_str()),
            "selected": selected.map(ChannelId::as_str),
            "message": message
        }))
    }
    fn mutate(
        &self,
        version: u64,
        id: Option<&ChannelId>,
        mutation: SettingsMutation,
    ) -> Result<String, MobileError> {
        let _admission = crate::mobile_assistant::reserve_model_settings()?;
        let _busy = self.enter()?;
        let expected = self.expected(version)?;
        let (next, selected, message) =
            apply_mutation(&self.store, &expected, id, mutation, platform_store())
                .map_err(failure)?;
        self.projection(&next, selected.as_ref(), &message)
    }
    fn saved_channel(&self, version: u64, id: &ChannelId) -> Result<ModelChannel, MobileError> {
        self.expected(version)?
            .channel(id)
            .cloned()
            .ok_or_else(|| failure("modelSettings.missingChannel"))
    }
}

#[uniffi::export]
impl MobileModelSettings {
    /// The real private native configuration directory, not a caller-provided path.
    #[uniffi::constructor]
    pub fn new() -> Result<Arc<Self>, MobileError> {
        let dirs = concat_host::AppDirs::locate()
            .map_err(|_| failure("modelSettings.storageUnavailable"))?;
        Ok(Arc::new(Self {
            store: ConfigurationStore::new(dirs.config.join("bk-cat").join("model-settings")),
            operation: Mutex::new(()),
            network: Mutex::new(NetworkState::default()),
        }))
    }

    /// Read reviewed supplier presets without making a network request.
    pub fn providers(&self) -> Result<String, MobileError> {
        encode(json!(
            PROVIDERS
                .iter()
                .map(|p| json!({
                    "id":p.id, "name":p.name, "region":p.region, "endpoint":p.endpoint,
                    "protocol":p.protocol.as_str()
                }))
                .collect::<Vec<_>>()
        ))
    }

    /// Read non-secret connection metadata without changing defaults.
    pub fn snapshot(&self) -> Result<String, MobileError> {
        let _busy = self.enter()?;
        let current = self.store.load().map_err(config_error)?;
        self.projection(&current, current.active().map(|c| &c.id), "")
    }

    /// Show only this saved connection's credential status and real directory facts.
    pub fn details(&self, version: u64, id: String) -> Result<String, MobileError> {
        let _busy = self.enter()?;
        let id = parse_id(&id)?;
        let c = self.saved_channel(version, &id)?;
        let credential = (|| {
            let vault = platform_store().map_err(credential_error)?;
            vault.status(&scope(&c)?).map_err(credential_error)
        })();
        let status = match credential {
            Ok(CredentialStatus::Present) => "modelSettings.credentialPresent".to_owned(),
            Ok(CredentialStatus::Missing) => "modelSettings.credentialMissing".to_owned(),
            Err(code) => code,
        };
        let facts = self.store.catalogue(&c).map_err(config_error)?;
        let current = self.expected(version)?;
        self.store.assert_current(&current).map_err(config_error)?;
        let context = concat_agent::configuration::catalogue::resolve_context(&c, &c.model, &facts);
        encode(
            json!({"credential":status,"facts":facts,"now":now_seconds(),
            "context":context,"outputLimit":facts.output_limit(&c)}),
        )
    }

    /// Save validated non-secret metadata for a real connection. New IDs are
    /// generated by the existing store, and existing IDs never change.
    #[allow(clippy::too_many_arguments)]
    pub fn save_connection(
        &self,
        version: u64,
        id: String,
        provider: String,
        label: String,
        protocol: String,
        endpoint: String,
        model: String,
        timeout_ms: u32,
        output_tokens: u32,
        credential: Vec<u8>,
    ) -> Result<String, MobileError> {
        // Convert the supplied bytes to the shared zeroizing Secret before any
        // early-return path. Empty means leave this exact scope unchanged.
        let secret = if credential.is_empty() {
            None
        } else {
            Some(secret_from_bytes(credential)?)
        };
        let p = preset(&provider).ok_or_else(|| failure("modelSettings.unsupportedProtocol"))?;
        let id = if id.is_empty() {
            None
        } else {
            Some(parse_id(&id)?)
        };
        let draft = ChannelDraft {
            label,
            protocol: ModelProtocol::parse(&protocol).map_err(config_error)?,
            endpoint,
            model,
            request_timeout_ms: timeout_ms,
            max_output_tokens: output_tokens,
        };
        self.mutate(
            version,
            id.as_ref(),
            SettingsMutation::SaveConnection {
                draft,
                provider,
                region: p.region.to_owned(),
                secret,
            },
        )
    }

    /// Store only the native settings user's explicitly supplied credential.
    /// The returned snapshot never contains a credential or storage key.
    pub fn set_credential(
        &self,
        version: u64,
        id: String,
        bytes: Vec<u8>,
    ) -> Result<String, MobileError> {
        let secret = secret_from_bytes(bytes)?;
        let id = parse_id(&id)?;
        self.mutate(
            version,
            Some(&id),
            SettingsMutation::WriteCredential(secret),
        )
    }

    /// Delete the exact credential, revoke its revision, and verify absence.
    pub fn delete_credential(&self, version: u64, id: String) -> Result<String, MobileError> {
        let id = parse_id(&id)?;
        self.mutate(version, Some(&id), SettingsMutation::DeleteCredential)
    }

    /// Delete the exact saved connection and its credential.
    pub fn delete_connection(&self, version: u64, id: String) -> Result<String, MobileError> {
        let id = parse_id(&id)?;
        self.mutate(version, Some(&id), SettingsMutation::Delete)
    }

    /// Choose the application default; existing session selections are independent.
    pub fn select_model(
        &self,
        version: u64,
        id: String,
        model: String,
    ) -> Result<String, MobileError> {
        let id = parse_id(&id)?;
        self.mutate(version, Some(&id), SettingsMutation::SelectModel(model))
    }

    /// User-supplied context ceiling, not supplier verification.
    pub fn set_context_capacity(
        &self,
        version: u64,
        id: String,
        model: String,
        capacity: Option<u32>,
    ) -> Result<String, MobileError> {
        let id = parse_id(&id)?;
        self.mutate(
            version,
            Some(&id),
            SettingsMutation::ContextOverride(model, capacity),
        )
    }

    /// One explicit configuration request. Only fixed harmless verification
    /// content is sent; this interface cannot read or change a project.
    /// Execute off the UI thread. The separate cancel method stays callable.
    pub fn request_network(
        &self,
        version: u64,
        id: String,
        action: String,
        model: String,
        epoch: u64,
    ) -> Result<String, MobileError> {
        let _admission = crate::mobile_assistant::reserve_model_settings()?;
        let _busy = self.enter()?;
        let id = parse_id(&id)?;
        let expected = self.expected(version)?;
        let mut channel = expected
            .channel(&id)
            .cloned()
            .ok_or_else(|| failure("modelSettings.missingChannel"))?;
        // The chosen model for a probe is independent of the application
        // default. All destination, version and credential checks stay native.
        if matches!(action.as_str(), "inference" | "tools" | "setup") {
            // A blank setup draft explicitly asks for automatic selection.
            // The saved model is still needed as a fallback if testing fails.
            if action != "setup" || !model.is_empty() {
                concat_agent::configuration::validate_model_id(&model).map_err(config_error)?;
            }
            channel.model = model;
        }
        let cancel = Arc::new(ConfigurationCancellation::default());
        {
            let mut state = self
                .network
                .lock()
                .map_err(|_| failure("modelSettings.busy"))?;
            if state.epoch != epoch || state.active.is_some() {
                return Err(failure("modelSettings.staleConfiguration"));
            }
            state.epoch = state
                .epoch
                .checked_add(1)
                .ok_or_else(|| failure("modelSettings.versionExhausted"))?;
            state.active = Some(Arc::clone(&cancel));
        }
        let _request = NetworkRequest(&self.network);
        let vault = platform_store().map_err(|e| failure(credential_error(e)))?;
        match action.as_str() {
            "setup" => {
                // One admission and cancellation epoch covers the complete operation.
                let result = setup_model(
                    &self.store,
                    &expected,
                    &mut channel,
                    vault.as_ref(),
                    &cancel,
                );
                encode(json!({"model":channel.model,"error":result.err()}))
            }
            "directory" => {
                refresh_directory(&self.store, &channel, vault.as_ref(), &cancel)
                    .map_err(|e| failure(e.code()))?;
                Ok("modelSettings.directoryComplete".into())
            }
            "inference" | "tools" => {
                let capability = if action == "inference" {
                    VerificationCapability::Inference
                } else {
                    VerificationCapability::Tools
                };
                let result =
                    verify_model(&self.store, &channel, capability, vault.as_ref(), &cancel);
                self.store
                    .record_verification(
                        &channel,
                        VerificationRecord {
                            connection_version: channel.version,
                            credential_version: channel.credential_version,
                            model: channel.model.clone(),
                            capability,
                            checked_at: now_seconds(),
                            succeeded: result.is_ok(),
                            error_code: result.as_ref().err().map(|e| e.code().into()),
                        },
                    )
                    .map_err(config_error)?;
                result.map_err(|e| failure(e.code()))?;
                Ok("modelSettings.verificationComplete".into())
            }
            _ => Err(failure("modelSettings.unsupportedProtocol")),
        }
    }

    /// Capture the one-use local request epoch before dispatching off the UI
    /// thread. Cancellation invalidates it even before the worker starts.
    pub fn network_epoch(&self) -> Result<u64, MobileError> {
        self.network
            .lock()
            .map(|state| state.epoch)
            .map_err(|_| failure("modelSettings.busy"))
    }

    /// Cancel any pending or active native configuration request.
    pub fn cancel(&self) {
        if let Ok(mut state) = self.network.lock() {
            state.epoch = state.epoch.saturating_add(1);
            if let Some(cancel) = state.active.as_ref() {
                cancel.cancel();
            }
        }
    }
}
