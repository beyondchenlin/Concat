// SPDX-License-Identifier: AGPL-3.0-or-later
//! Regression for the historical v1 credential identity. No real account is
//! enumerated, opened, migrated or deleted by these tests.

use concat_agent::credentials::CredentialScope;

#[test]
fn historical_v1_scope_vector_remains_identical() {
    // Independent golden vector from the frozen 3506d9de implementation:
    // SHA256(domain + big-endian length/value for channel and full service base).
    let scope = CredentialScope::new("channel-a", "https://example.invalid/v1").unwrap();
    assert_eq!(
        scope.key_id(),
        "0acfdedff90320790f33c91978ca4d59bcb462e558afabd0c404be297a0e0177"
    );
}

#[cfg(target_os = "windows")]
mod windows_compat {
    use super::*;
    use concat_agent::credentials::{
        CredentialStatus, CredentialStore, Secret, WindowsCredentialStore,
    };
    use sha2::{Digest, Sha256};
    use std::ptr::NonNull;
    use windows::Win32::Foundation::ERROR_NOT_FOUND;
    use windows::Win32::Security::Credentials::{
        CRED_PERSIST_LOCAL_MACHINE, CRED_TYPE_GENERIC, CREDENTIALW, CredDeleteW, CredFree,
        CredReadW, CredWriteW,
    };
    use windows::core::{HRESULT, PCWSTR, PWSTR};
    use zeroize::Zeroize;

    // Frozen identity recipe, deliberately not obtained from the current
    // production target() function: a regression cannot change both sides.
    fn historical_key(channel: &str, service: &str) -> String {
        let mut digest = Sha256::new();
        digest.update(b"app.concat.editor/bk-cat/model-credential/v1\0");
        for field in [channel, service] {
            digest.update((field.len() as u64).to_be_bytes());
            digest.update(field.as_bytes());
        }
        format!("{:x}", digest.finalize())
    }

    fn historical_target(channel: &str, service: &str) -> Vec<u16> {
        format!(
            "BKCAT:model-credential:v1:{}",
            historical_key(channel, service)
        )
        .encode_utf16()
        .chain(Some(0))
        .collect()
    }

    fn old_write(target: &[u16], secret: &Secret) {
        let mut name = target.to_vec();
        let mut user: Vec<u16> = "BK CAT".encode_utf16().chain(Some(0)).collect();
        let bytes = secret.expose_secret().as_bytes();
        let record = CREDENTIALW {
            Type: CRED_TYPE_GENERIC,
            TargetName: PWSTR(name.as_mut_ptr()),
            UserName: PWSTR(user.as_mut_ptr()),
            CredentialBlobSize: bytes.len() as u32,
            CredentialBlob: bytes.as_ptr().cast_mut(),
            Persist: CRED_PERSIST_LOCAL_MACHINE,
            ..CREDENTIALW::default()
        };
        // SAFETY: all buffers remain live during the system call. Only the
        // freshly generated and verified absent fixture target is written.
        unsafe { CredWriteW(&record, 0) }.expect("historical fixture write");
    }

    struct LegacyRead(NonNull<CREDENTIALW>);

    impl Drop for LegacyRead {
        fn drop(&mut self) {
            // SAFETY: the successful CredReadW allocation is ours to wipe/free.
            unsafe {
                let record = self.0.as_ref();
                if record.CredentialBlobSize > 0 && !record.CredentialBlob.is_null() {
                    std::slice::from_raw_parts_mut(
                        record.CredentialBlob,
                        record.CredentialBlobSize as usize,
                    )
                    .zeroize();
                }
                CredFree(self.0.as_ptr().cast());
            }
        }
    }

    fn old_read(target: &[u16]) -> Option<LegacyRead> {
        let mut allocation = std::ptr::null_mut();
        // SAFETY: target is a NUL-terminated fixture target, out slot live.
        match unsafe {
            CredReadW(
                PCWSTR(target.as_ptr()),
                CRED_TYPE_GENERIC,
                None,
                &mut allocation,
            )
        } {
            Ok(()) => Some(LegacyRead(
                NonNull::new(allocation).expect("fixture allocation"),
            )),
            Err(error) if error.code() == HRESULT::from_win32(ERROR_NOT_FOUND.0) => None,
            Err(_) => panic!("historical fixture read failed"),
        }
    }

    fn old_matches(target: &[u16], expected: &Secret) -> bool {
        let Some(owned) = old_read(target) else {
            return false;
        };
        // SAFETY: the allocation and pointers remain valid through this scope.
        let record = unsafe { owned.0.as_ref() };
        if record.Type != CRED_TYPE_GENERIC
            || record.Persist != CRED_PERSIST_LOCAL_MACHINE
            || record.CredentialBlob.is_null()
            || record.UserName.is_null()
            || record.CredentialBlobSize as usize != expected.expose_secret().len()
        {
            return false;
        }
        let bytes = unsafe {
            std::slice::from_raw_parts(record.CredentialBlob, record.CredentialBlobSize as usize)
        };
        let user = unsafe { record.UserName.to_string() }.ok();
        user.as_deref() == Some("BK CAT") && bytes == expected.expose_secret().as_bytes()
    }

    // Only installed after the exact synthetic target has been shown absent.
    struct Cleanup(Vec<u16>);
    impl Drop for Cleanup {
        fn drop(&mut self) {
            // SAFETY: target belongs only to this test, not a user account.
            let result = unsafe { CredDeleteW(PCWSTR(self.0.as_ptr()), CRED_TYPE_GENERIC, None) };
            if let Err(error) = result
                && error.code() != HRESULT::from_win32(ERROR_NOT_FOUND.0)
            {
                eprintln!("historical fixture cleanup failed");
            }
        }
    }

    #[test]
    #[ignore = "explicit isolated historical Windows vault regression; random synthetic target only"]
    fn historical_writer_current_reader_and_current_writer_historical_reader() {
        let mut random = [0_u8; 16];
        getrandom::fill(&mut random).expect("fixture randomness");
        let namespace: String = random.iter().map(|v| format!("{v:02x}")).collect();
        let channel = format!("bkcut-v1-regression-{namespace}");
        let service = format!("https://credential-regression.invalid/{namespace}/v1");
        let scope = CredentialScope::new(&channel, &service).unwrap();
        let target = historical_target(&channel, &service);
        assert_eq!(scope.key_id(), historical_key(&channel, &service));

        let store = WindowsCredentialStore;
        assert!(
            old_read(&target).is_none(),
            "refuse to replace existing fixture item"
        );
        assert_eq!(store.status(&scope).unwrap(), CredentialStatus::Missing);
        let cleanup = Cleanup(target.clone());

        let old = Secret::new(format!("synthetic-v1-{namespace}")).unwrap();
        old_write(&target, &old);
        if option_env!("BK_CUT_BUILD_IDENTITY") != Some("production") {
            assert_eq!(store.status(&scope).unwrap(), CredentialStatus::Missing);
            let isolated = Secret::new(format!("synthetic-isolated-{namespace}")).unwrap();
            store.write(&scope, &isolated).unwrap();
            assert!(old_matches(&target, &old));
            assert!(
                store.read(&scope).unwrap().unwrap().expose_secret() == isolated.expose_secret()
            );
            store.delete(&scope).unwrap();
            assert_eq!(store.status(&scope).unwrap(), CredentialStatus::Missing);
            assert!(old_matches(&target, &old));
            println!("ISOLATED_HISTORICAL_CREDENTIAL_SEPARATION_PASS");
            return;
        }
        let read = store.read(&scope).unwrap().unwrap();
        assert!(
            read.expose_secret() == old.expose_secret(),
            "old write/new read mismatch"
        );

        let new = Secret::new(format!("synthetic-current-{namespace}")).unwrap();
        store.write(&scope, &new).unwrap();
        assert!(
            old_matches(&target, &new),
            "new write/old read or metadata mismatch"
        );

        // Rollback to the historical writer must keep the same storage identity.
        let rollback = Secret::new(format!("synthetic-rollback-{namespace}")).unwrap();
        old_write(&target, &rollback);
        let read = store.read(&scope).unwrap().unwrap();
        assert!(
            read.expose_secret() == rollback.expose_secret(),
            "rollback compatibility mismatch"
        );
        let different = CredentialScope::new(&channel, &format!("{service}/other")).unwrap();
        assert_eq!(store.status(&different).unwrap(), CredentialStatus::Missing);

        store.delete(&scope).unwrap();
        assert_eq!(store.status(&scope).unwrap(), CredentialStatus::Missing);
        assert!(
            old_read(&target).is_none(),
            "historical target still present after delete"
        );
        drop(cleanup);
        println!("ISOLATED_HISTORICAL_CREDENTIAL_V1_PASS");
    }
}
