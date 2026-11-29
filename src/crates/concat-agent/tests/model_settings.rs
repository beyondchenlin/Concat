// SPDX-License-Identifier: AGPL-3.0-or-later
//! Shared model-setting mutations with real configuration files and an in-memory vault.
//! Checks secret isolation, endpoint-bound scopes, stale writes, selection and deletion.
use concat_agent::configuration::{ChannelDraft, ConfigurationStore, ModelProtocol};
use concat_agent::credentials::{
    CredentialError, CredentialScope, CredentialStatus, CredentialStore, Secret,
};
use concat_agent::model_settings::{SettingsMutation, apply_mutation, scope};
use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};

#[derive(Default)]
struct TestVault(Mutex<BTreeMap<String, String>>);
impl CredentialStore for TestVault {
    fn read(&self, scope: &CredentialScope) -> Result<Option<Secret>, CredentialError> {
        self.0
            .lock()
            .unwrap()
            .get(scope.key_id())
            .cloned()
            .map(Secret::new)
            .transpose()
    }
    fn write(&self, scope: &CredentialScope, secret: &Secret) -> Result<(), CredentialError> {
        self.0
            .lock()
            .unwrap()
            .insert(scope.key_id().into(), secret.expose_secret().into());
        Ok(())
    }
    fn delete(&self, scope: &CredentialScope) -> Result<(), CredentialError> {
        self.0.lock().unwrap().remove(scope.key_id());
        Ok(())
    }
}
fn draft(endpoint: &str) -> ChannelDraft {
    ChannelDraft {
        label: "fixture connection".into(),
        protocol: ModelProtocol::OpenAiCompletions,
        endpoint: endpoint.into(),
        model: "fixture-model".into(),
        request_timeout_ms: 60000,
        max_output_tokens: 4096,
    }
}
fn new_connection(endpoint: &str) -> SettingsMutation {
    SettingsMutation::SaveConnection {
        draft: draft(endpoint),
        provider: "custom".into(),
        region: "custom".into(),
        secret: None,
    }
}

#[test]
fn shared_settings_keep_secrets_out_of_configuration_and_bind_exact_endpoint() {
    let temp = tempfile::tempdir().unwrap();
    let store = ConfigurationStore::new(temp.path());
    let vault = Arc::new(TestVault::default());
    let (saved, id, _) = apply_mutation(
        &store,
        &store.load().unwrap(),
        None,
        new_connection("https://example.invalid/v1"),
        Ok(vault.clone()),
    )
    .unwrap();
    let id = id.unwrap();
    let old_scope = scope(saved.channel(&id).unwrap()).unwrap();
    let (secured, _, _) = apply_mutation(
        &store,
        &saved,
        Some(&id),
        SettingsMutation::WriteCredential(Secret::new("synthetic-test-only".into()).unwrap()),
        Ok(vault.clone()),
    )
    .unwrap();
    assert_eq!(vault.status(&old_scope).unwrap(), CredentialStatus::Present);
    let bytes = std::fs::read_to_string(temp.path().join("model-channels.json")).unwrap();
    assert!(!bytes.contains("synthetic-test-only"));
    let (changed, _, _) = apply_mutation(
        &store,
        &secured,
        Some(&id),
        new_connection("https://example.invalid/other"),
        Ok(vault.clone()),
    )
    .unwrap();
    let new_scope = scope(changed.channel(&id).unwrap()).unwrap();
    assert_ne!(old_scope, new_scope);
    assert_eq!(vault.status(&new_scope).unwrap(), CredentialStatus::Missing);
    assert_eq!(vault.status(&old_scope).unwrap(), CredentialStatus::Present);
    assert!(
        apply_mutation(
            &store,
            &secured,
            Some(&id),
            SettingsMutation::WriteCredential(Secret::new("must-not-write".into()).unwrap()),
            Ok(vault.clone())
        )
        .is_err()
    );
    assert_eq!(vault.status(&new_scope).unwrap(), CredentialStatus::Missing);
}

#[test]
fn shared_settings_selection_and_deletion_are_explicit() {
    let temp = tempfile::tempdir().unwrap();
    let store = ConfigurationStore::new(temp.path());
    let vault = Arc::new(TestVault::default());
    let (saved, id, _) = apply_mutation(
        &store,
        &store.load().unwrap(),
        None,
        new_connection("https://example.invalid/v1"),
        Ok(vault.clone()),
    )
    .unwrap();
    let id = id.unwrap();
    assert!(saved.active().is_none());
    let (selected, _, _) = apply_mutation(
        &store,
        &saved,
        Some(&id),
        SettingsMutation::SelectModel("fixture-model".into()),
        Ok(vault.clone()),
    )
    .unwrap();
    assert_eq!(selected.active().unwrap().id, id);
    let (secured, _, _) = apply_mutation(
        &store,
        &selected,
        Some(&id),
        SettingsMutation::WriteCredential(Secret::new("test-secret".into()).unwrap()),
        Ok(vault.clone()),
    )
    .unwrap();
    let binding = scope(secured.channel(&id).unwrap()).unwrap();
    let (deleted, _, _) = apply_mutation(
        &store,
        &secured,
        Some(&id),
        SettingsMutation::Delete,
        Ok(vault.clone()),
    )
    .unwrap();
    assert!(deleted.channel(&id).is_none() && deleted.active().is_none());
    assert_eq!(vault.status(&binding).unwrap(), CredentialStatus::Missing);
}
