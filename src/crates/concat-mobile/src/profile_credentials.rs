// SPDX-License-Identifier: AGPL-3.0-or-later
//! A locally minted profile partition. No secret, vault or directory is read here.
use sha2::{Digest, Sha256};
use std::sync::OnceLock;

#[derive(Default)]
pub(crate) struct CredentialPartition(OnceLock<String>);
impl CredentialPartition {
    pub(crate) fn install(&self, namespace: &str) -> Result<(), ()> {
        if !namespace.is_empty()
            && (namespace.len() != 32
                || !namespace
                    .bytes()
                    .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b)))
        {
            return Err(());
        }
        if let Some(current) = self.0.get() {
            return if current == namespace {
                Ok(())
            } else {
                Err(())
            };
        }
        match self.0.set(namespace.into()) {
            Ok(()) => Ok(()),
            Err(value) => {
                if self.0.get() == Some(&value) {
                    Ok(())
                } else {
                    Err(())
                }
            }
        }
    }
    pub(crate) fn key(&self, scope: &str) -> Result<String, ()> {
        let namespace = self.0.get().ok_or(())?;
        if scope.len() != 64
            || !scope
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
        {
            return Err(());
        }
        // The original installed profile keeps the exact historic vault key.
        if namespace.is_empty() {
            return Ok(scope.to_owned());
        }
        let mut hash = Sha256::new();
        hash.update(b"bkcut/android/local-profile-credential/v1\0");
        hash.update(namespace.as_bytes());
        hash.update(scope.as_bytes());
        Ok(format!("{:x}", hash.finalize()))
    }
}
static PARTITION: CredentialPartition = CredentialPartition(OnceLock::new());
pub(crate) fn install(namespace: &str) -> Result<(), ()> {
    PARTITION.install(namespace)
}
pub(crate) fn storage_key(scope: &str) -> Result<String, ()> {
    PARTITION.key(scope)
}

#[cfg(test)]
mod tests {
    use super::*;
    const S: &str = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    #[test]
    fn original_scope_is_byte_identical_and_imports_are_separate() {
        let base = CredentialPartition::default();
        assert!(base.key(S).is_err());
        base.install("").unwrap();
        assert_eq!(base.key(S).unwrap(), S);
        let one = CredentialPartition::default();
        one.install("11111111111111111111111111111111").unwrap();
        let two = CredentialPartition::default();
        two.install("22222222222222222222222222222222").unwrap();
        assert_ne!(one.key(S).unwrap(), S);
        assert_ne!(one.key(S).unwrap(), two.key(S).unwrap());
        assert_eq!(base.key(S).unwrap(), S);
    }
    #[test]
    fn restart_upgrade_and_directory_rename_do_not_change_a_persisted_namespace() {
        // There is deliberately no directory or archive identity parameter.
        let before = CredentialPartition::default();
        before.install("33333333333333333333333333333333").unwrap();
        let after = CredentialPartition::default();
        after.install("33333333333333333333333333333333").unwrap();
        assert_eq!(before.key(S).unwrap(), after.key(S).unwrap());
        assert!(before.install("").is_err());
        assert!(before.install("44444444444444444444444444444444").is_err());
    }
    #[test]
    fn invalid_or_uninitialised_partition_fails_closed() {
        let slot = CredentialPartition::default();
        assert!(slot.key(S).is_err());
        for bad in [
            "../base",
            "archive-provided",
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
        ] {
            assert!(slot.install(bad).is_err());
        }
        slot.install("").unwrap();
        for bad in ["", "../scope", "secret"] {
            assert!(slot.key(bad).is_err());
        }
    }
}
