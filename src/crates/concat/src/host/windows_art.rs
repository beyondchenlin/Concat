// SPDX-License-Identifier: AGPL-3.0-or-later
//! Windows project artwork. Read JPEGs on the existing media workers and
//! pass ordinary frames to the window, just like freshly decoded footage.
//! Strip sizes live in filenames. Index them lazily once per request batch,
//! not once per clip. A later batch sees newly written files.

use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::OnceLock;

use concat_core::frame::Frame;

use super::{art_cache_dir, art_cache_stem};

struct Entry {
    path: PathBuf,
    frames: u32,
    width: u32,
    height: u32,
}

fn parse(path: &Path) -> Option<(&str, Entry)> {
    let mut parts = path
        .file_name()?
        .to_str()?
        .strip_suffix(".jpg")?
        .rsplitn(4, '.');
    let height: u32 = parts.next()?.parse().ok()?;
    let width: u32 = parts.next()?.parse().ok()?;
    let frames: u32 = parts.next()?.parse().ok()?;
    let key = parts.next()?;
    if height == 0 || width == 0 || frames == 0 {
        return None;
    }
    Some((
        key,
        Entry {
            path: path.into(),
            frames,
            width: width.checked_mul(frames)?,
            height,
        },
    ))
}

fn jpeg(path: &Path) -> Option<Frame> {
    let mut reader = image::ImageReader::open(path).ok()?;
    reader.set_format(image::ImageFormat::Jpeg);
    let mut limits = image::Limits::default();
    limits.max_image_width = Some(32768);
    limits.max_image_height = Some(8192);
    limits.max_alloc = Some(32 * 1024 * 1024);
    reader.limits(limits);
    let pixels = reader.decode().ok()?.into_rgba8();
    Frame::from_rgba(pixels.width(), pixels.height(), pixels.into_raw())
}

#[derive(Default)]
pub(crate) struct Index(OnceLock<HashMap<String, Vec<Entry>>>);

impl Index {
    pub(crate) fn poster(
        &self,
        project: &str,
        id: &str,
        path: &str,
        still: bool,
    ) -> Option<super::MediaPoster> {
        // Stills have two independent JPEGs. Either can stand in for a
        // damaged sibling, even if the original no longer decodes.
        let strip = still
            .then(|| self.strip(project, id, path, None))
            .flatten()
            .filter(|(_, frames)| *frames == 1);
        let frame = thumbnail(project, id, path)
            .or_else(|| strip.as_ref().map(|(image, _)| image.clone()))?;
        let strip = strip.or_else(|| still.then(|| (frame.clone(), 1)));
        Some(super::MediaPoster {
            id: id.to_owned(),
            thumbnail: Some(frame),
            strip,
        })
    }

    pub(crate) fn strip(
        &self,
        project: &str,
        id: &str,
        path: &str,
        cell: Option<(u32, u32)>,
    ) -> Option<(Frame, u32)> {
        let entries = self.0.get_or_init(|| {
            let mut index = HashMap::<String, Vec<Entry>>::new();
            if let Ok(files) = std::fs::read_dir(art_cache_dir(project)) {
                for file in files.flatten() {
                    if let Some((key, entry)) = parse(&file.path()) {
                        index.entry(key.into()).or_default().push(entry);
                    }
                }
            }
            index
        });
        let stem = art_cache_stem(id, path);
        let key = match cell {
            Some((level, cell)) => format!("{stem}.win.{level}.{cell}"),
            None => format!("{stem}.strip"),
        };
        entries.get(&key)?.iter().find_map(|entry| {
            let frame = jpeg(&entry.path)?;
            (frame.width() == entry.width && frame.height() == entry.height)
                .then_some((frame, entry.frames))
        })
    }
}

fn thumbnail(project: &str, id: &str, path: &str) -> Option<Frame> {
    let stem = art_cache_stem(id, path);
    jpeg(&art_cache_dir(project).join(format!("{stem}.thumb.jpg")))
}

#[cfg(test)]
mod tests {
    use super::super::{save_media_art_cache, save_window_art_cache};
    use super::*;

    #[test]
    fn invalid_strip_names_are_cache_misses() {
        for name in [
            "id.thumb.jpg",
            "id.strip.0.5.3.jpg",
            "id.strip.4.4294967295.3.jpg",
            "id.strip.2.3.0.jpg",
        ] {
            assert!(parse(Path::new(name)).is_none());
        }
    }

    #[test]
    fn cache_distinguishes_items_cells_batches_and_source_replacements() {
        let dir = std::env::temp_dir().join(format!(
            "bkcut-art-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir(&dir).unwrap();
        let project = dir.to_str().unwrap();
        let source = dir.join("source.mov");
        let path = source.to_str().unwrap();
        std::fs::write(&source, b"first").unwrap();
        let frame = Frame::black(64, 16);
        save_media_art_cache(project, "m1", path, Some(&frame), Some((&frame, 4)));
        save_window_art_cache(project, "m1", path, 3, 1, &frame, 8);
        let index = Index::default();
        assert_eq!(thumbnail(project, "m1", path).unwrap().width(), 64);
        assert_eq!(index.strip(project, "m1", path, None).unwrap().1, 4);
        assert_eq!(index.strip(project, "m1", path, Some((3, 1))).unwrap().1, 8);
        assert!(index.strip(project, "m1", path, Some((3, 2))).is_none());
        save_media_art_cache(project, "m2", path, None, Some((&frame, 2)));
        assert!(index.strip(project, "m2", path, None).is_none());
        assert_eq!(
            Index::default().strip(project, "m2", path, None).unwrap().1,
            2
        );
        let stem = art_cache_stem("m1", path);
        std::fs::write(
            art_cache_dir(project).join(format!("{stem}.thumb.jpg")),
            b"damaged",
        )
        .unwrap();
        assert!(thumbnail(project, "m1", path).is_none());
        assert!(index.poster(project, "m1", path, true).is_none());
        save_media_art_cache(project, "m3", path, None, Some((&frame, 1)));
        let still = Index::default().poster(project, "m3", path, true).unwrap();
        assert!(still.thumbnail.is_some());
        assert_eq!(still.strip.unwrap().1, 1);
        assert!(
            Index::default()
                .poster(project, "m3", path, false)
                .is_none()
        );
        std::fs::write(&source, b"replacement").unwrap();
        assert!(index.strip(project, "m1", path, None).is_none());
        std::fs::remove_dir_all(dir).unwrap();
    }
}
