// SPDX-License-Identifier: AGPL-3.0-or-later
//! Shared native model settings operations. No scheduler, project or network
//! authority is granted by configuration changes.
use crate::configuration::{
    ChannelDraft, ChannelId, ConfigurationError, ConfigurationSnapshot, ConfigurationStore,
    ModelChannel,
};
use crate::credentials::{
    CredentialError, CredentialScope, CredentialStatus, CredentialStore, Secret,
};
use std::sync::Arc;

/// Native settings actions shared by desktop and mobile hosts.
pub enum SettingsMutation {
    /// Save a legacy explicitly chosen model.
    Save(ChannelDraft),
    /// Save a provider connection, optionally storing a new credential.
    SaveConnection {
        /// Validated connection fields.
        draft: ChannelDraft,
        /// Reviewed supplier identity.
        provider: String,
        /// Reviewed supplier region.
        region: String,
        /// Optional replacement credential; never persisted as configuration.
        secret: Option<Secret>,
    },
    /// Select an explicit default model.
    SelectModel(String),
    /// Set or clear a user-specified conservative context capacity.
    ContextOverride(String, Option<u32>),
    /// Revoke and remove one connection and its credential.
    Delete,
    /// Replace only the exact saved connection's credential.
    WriteCredential(Secret),
    /// Revoke and remove only the exact saved connection's credential.
    DeleteCredential,
}

fn config_error(error: ConfigurationError) -> String {
    error.code().to_owned()
}
/// Stable, non-secret credential failure key.
pub fn credential_error(error: CredentialError) -> String {
    match error {
        CredentialError::InvalidScope => "modelSettings.credentialInvalidScope",
        CredentialError::InvalidSecret => "modelSettings.credentialInvalidSecret",
        CredentialError::Unsupported => "modelSettings.credentialUnsupported",
        CredentialError::Unavailable => "modelSettings.credentialUnavailable",
        CredentialError::Corrupt => "modelSettings.credentialCorrupt",
    }
    .to_owned()
}
/// Exact connection and full service-address binding.
pub fn scope(channel: &ModelChannel) -> Result<CredentialScope, String> {
    CredentialScope::new(
        channel.id.as_str(),
        &channel.service_origin().map_err(config_error)?,
    )
    .map_err(credential_error)
}
fn write_credential(
    store: &ConfigurationStore,
    expected: &ConfigurationSnapshot,
    id: &ChannelId,
    credentials: &dyn CredentialStore,
    secret: &Secret,
) -> Result<ConfigurationSnapshot, String> {
    let (next, result) = store
        .credential_transaction(expected, id, |channel| {
            let bound = scope(channel)?;
            credentials
                .write(&bound, secret)
                .map_err(credential_error)?;
            let read = credentials
                .read(&bound)
                .map_err(credential_error)?
                .ok_or_else(|| "modelSettings.credentialReadback".to_owned())?;
            if read.expose_secret() != secret.expose_secret() {
                return Err("modelSettings.credentialReadback".to_owned());
            }
            Ok(())
        })
        .map_err(config_error)?;
    result?;
    Ok(next)
}
/// Apply a native settings operation against the reviewed snapshot.
/// The platform host must first retire incompatible active tasks.
pub fn apply_mutation(
    store: &ConfigurationStore,
    expected: &ConfigurationSnapshot,
    selected: Option<&ChannelId>,
    mutation: SettingsMutation,
    credentials: Result<Arc<dyn CredentialStore>, CredentialError>,
) -> Result<(ConfigurationSnapshot, Option<ChannelId>, String), String> {
    store.assert_current(expected).map_err(config_error)?;
    match mutation {
        SettingsMutation::Save(draft) => {
            let next = store
                .save_channel(expected, selected, draft)
                .map_err(config_error)?;
            let selected = selected
                .cloned()
                .or_else(|| next.channels().last().map(|c| c.id.clone()));
            Ok((
                next,
                selected,
                "modelSettings.configurationSaved".to_owned(),
            ))
        }
        SettingsMutation::SaveConnection {
            draft,
            provider,
            region,
            secret,
            ..
        } => {
            let mut next = store
                .save_connection(expected, selected, draft, &provider, &region)
                .map_err(config_error)?;
            let id = selected
                .cloned()
                .or_else(|| next.channels().last().map(|c| c.id.clone()))
                .ok_or_else(|| "modelSettings.missingChannel".to_owned())?;
            if let Some(secret) = secret {
                let credentials = credentials.as_deref().map_err(|e| credential_error(*e))?;
                next = write_credential(store, &next, &id, credentials, &secret)?;
            }
            Ok((
                next,
                Some(id),
                "modelSettings.configurationSaved".to_owned(),
            ))
        }
        SettingsMutation::SelectModel(model) => {
            let id = selected.ok_or_else(|| "modelSettings.saveFirst".to_owned())?;
            let next = store
                .select_model(expected, id, &model)
                .map_err(config_error)?;
            Ok((
                next,
                Some(id.clone()),
                "modelSettings.defaultSaved".to_owned(),
            ))
        }
        SettingsMutation::ContextOverride(model, capacity) => {
            let id = selected.ok_or_else(|| "modelSettings.saveFirst".to_owned())?;
            let next = store
                .set_context_override(expected, id, &model, capacity)
                .map_err(config_error)?;
            Ok((
                next,
                Some(id.clone()),
                "modelSettings.capacitySaved".to_owned(),
            ))
        }
        SettingsMutation::Delete => {
            let credentials = credentials.as_deref().map_err(|e| credential_error(*e))?;
            let id = selected.ok_or_else(|| "modelSettings.saveFirst".to_owned())?;
            let (next, result) = store
                .delete_with_credential(expected, id, |channel| {
                    let bound = scope(channel)?;
                    credentials.delete(&bound).map_err(credential_error)?;
                    if credentials.status(&bound).map_err(credential_error)?
                        != CredentialStatus::Missing
                    {
                        return Err("modelSettings.credentialStillPresent".to_owned());
                    }
                    Ok(())
                })
                .map_err(config_error)?;
            result?;
            Ok((next, None, "modelSettings.connectionDeleted".to_owned()))
        }
        SettingsMutation::WriteCredential(secret) => {
            let credentials = credentials.as_deref().map_err(|e| credential_error(*e))?;
            let id = selected.ok_or_else(|| "modelSettings.saveFirst".to_owned())?;
            let next = write_credential(store, expected, id, credentials, &secret)?;
            Ok((
                next,
                Some(id.clone()),
                "modelSettings.credentialSaved".to_owned(),
            ))
        }
        SettingsMutation::DeleteCredential => {
            let credentials = credentials.as_deref().map_err(|e| credential_error(*e))?;
            let id = selected.ok_or_else(|| "modelSettings.saveFirst".to_owned())?;
            let (next, result) = store
                .credential_transaction(expected, id, |channel| {
                    let bound = scope(channel)?;
                    credentials.delete(&bound).map_err(credential_error)?;
                    if credentials.status(&bound).map_err(credential_error)?
                        != CredentialStatus::Missing
                    {
                        return Err("modelSettings.credentialStillPresent".to_owned());
                    }
                    Ok(())
                })
                .map_err(config_error)?;
            result?;
            Ok((
                next,
                Some(id.clone()),
                "modelSettings.credentialDeleted".to_owned(),
            ))
        }
    }
}
