// SPDX-License-Identifier: AGPL-3.0-or-later
//! Assertions shared by the server, CLI and export corpus.

use std::io::Read;

/// A permanent parts lock is not a temporary output. Check its marker and
/// prove it was released rather than exempting everything ending in ".lock".
pub(crate) fn released(entry: &std::fs::DirEntry) -> bool {
    let name = entry.file_name();
    let Some(output) = name
        .to_str()
        .and_then(|s| s.strip_prefix('.'))
        .and_then(|s| s.strip_suffix(".concat-parts.lock"))
    else {
        return false;
    };
    if output.is_empty() || !entry.file_type().is_ok_and(|t| t.is_file()) {
        return false;
    }
    let Ok(file) = std::fs::OpenOptions::new()
        .read(true)
        .write(true)
        .open(entry.path())
    else {
        return false;
    };
    let mut marker = String::new();
    if file.try_lock().is_err() || file.take(256).read_to_string(&mut marker).is_err() {
        return false;
    }
    marker
        .strip_prefix("BK CUT export lease 2\n")
        .and_then(|s| s.strip_suffix('\n'))
        .is_some_and(|key| {
            key.len() == 64
                && key
                    .bytes()
                    .all(|b| b.is_ascii_hexdigit() && !b.is_ascii_uppercase())
        })
}
