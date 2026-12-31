// SPDX-License-Identifier: AGPL-3.0-or-later
//! Private same-volume staging for new project folders. Nothing may adopt an
//! existing destination, even when it is empty. The final directory rename
//! publishes a complete project, not a settings-only half of a native edit.

use super::{ProjectInfo, folder_name};
use std::io::Write;
use std::path::{Path, PathBuf};

pub(super) fn parent_and_destination(
    location: &str,
    name: &str,
) -> Result<(PathBuf, PathBuf), String> {
    if location.trim().is_empty() || name.trim().is_empty() {
        return Err("Project location and name must not be empty.".into());
    }
    let parent = std::path::absolute(location).map_err(|e| e.to_string())?;
    if parent
        .components()
        .any(|p| matches!(p, std::path::Component::ParentDir))
    {
        return Err("Project location cannot traverse parent directories.".into());
    }
    let destination = parent.join(folder_name(name));
    Ok((parent, destination))
}

fn ordinary_parent(path: &Path) -> Result<(), String> {
    for p in path.ancestors() {
        let m = std::fs::symlink_metadata(p).map_err(|e| format!("{}: {e}", p.display()))?;
        if !m.is_dir() || crate::project_identity::redirected(&m) {
            return Err("New project location must be an ordinary directory.".into());
        }
    }
    Ok(())
}

pub(super) fn write_new(path: &Path, bytes: &[u8]) -> Result<(), String> {
    let mut file = std::fs::OpenOptions::new()
        .write(true)
        .create_new(true)
        .open(path)
        .map_err(|e| format!("{}: {e}", path.display()))?;
    file.write_all(bytes)
        .and_then(|()| file.sync_all())
        .map_err(|e| e.to_string())?;
    drop(file);
    if std::fs::read(path).map_err(|e| e.to_string())? != bytes {
        return Err("New project file differs from its prepared bytes.".into());
    }
    Ok(())
}

fn check_absent(path: &Path) -> Result<(), String> {
    match std::fs::symlink_metadata(path) {
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => Ok(()),
        Err(e) => Err(e.to_string()),
        Ok(_) => Err(format!("{} already exists.", path.display())),
    }
}

pub(super) fn publish(
    location: &str,
    name: &str,
    build: impl FnOnce(&Path, &Path) -> Result<ProjectInfo, String>,
) -> Result<ProjectInfo, String> {
    let (parent, destination) = parent_and_destination(location, name)?;
    for ancestor in parent.ancestors() {
        match std::fs::symlink_metadata(ancestor) {
            Ok(m) if m.is_dir() && !crate::project_identity::redirected(&m) => {}
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => {}
            _ => return Err("Unsafe project location ancestor.".into()),
        }
    }
    std::fs::create_dir_all(&parent).map_err(|e| e.to_string())?;
    ordinary_parent(&parent)?;
    let parent_id = super::directory_identity::Directory::open(&parent)?;
    check_absent(&destination)?;
    let stage = tempfile::Builder::new()
        .prefix(".bkcut-new-project-")
        .tempdir_in(&parent)
        .map_err(|e| e.to_string())?;
    let root = stage.path().join("project");
    std::fs::create_dir(&root).map_err(|e| e.to_string())?;
    let id = super::directory_identity::Directory::open(&root)?;
    let mut info = build(&root, &destination)?;
    // Both the parent and the private child must still be the objects the
    // caller prepared. The OS's no-replace rename is the final authority.
    ordinary_parent(&parent)?;
    ordinary_parent(&root)?;
    if !parent_id.matches(&parent)? || !id.matches(&root)? {
        return Err("Project staging or destination directory changed.".into());
    }
    #[cfg(unix)]
    {
        std::fs::File::open(&root)
            .and_then(|f| f.sync_all())
            .map_err(|e| e.to_string())?;
        std::fs::File::open(&parent)
            .and_then(|f| f.sync_all())
            .map_err(|e| e.to_string())?;
    }
    crate::templates::publish_directory(&root, &destination)
        .map_err(|e| format!("could not publish {}: {e}", destination.display()))?;
    if !id.matches(&destination)? {
        return Err("Published project directory changed.".into());
    }
    #[cfg(unix)]
    std::fs::File::open(&parent)
        .and_then(|f| f.sync_all())
        .map_err(|e| {
            format!(
                "Published project needs durability verification at {}: {e}",
                destination.display()
            )
        })?;
    info.path = destination.to_string_lossy().into_owned();
    Ok(info)
}
