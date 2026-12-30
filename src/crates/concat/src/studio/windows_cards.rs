// SPDX-License-Identifier: AGPL-3.0-or-later
//! Windows publishes twice at startup, before and after the surface is ready.
//! Only the second catalogue has the user's packages and generated card paths.
//! Decode its requested stills on the artwork lane, never on the window.

use std::collections::{HashMap, VecDeque};
use std::path::PathBuf;
use std::sync::Arc;

use slint::{Image, Rgba8Pixel, SharedPixelBuffer};

type Pixels = SharedPixelBuffer<Rgba8Pixel>;
const BATCH: usize = 16;

#[derive(Default)]
pub(super) struct CardArt {
    installed: bool,
    busy: bool,
    entries: HashMap<String, Entry>,
    queue: VecDeque<Read>,
}

enum Entry {
    Waiting(Arc<()>),
    Ready(Option<Image>),
}

struct Read {
    id: String,
    ticket: Arc<()>,
    preview: Option<PathBuf>,
    generated: Option<PathBuf>,
}

impl Read {
    fn pixels(&self) -> Option<Pixels> {
        // Keep the author's still ahead of a generated card. If it has not
        // arrived yet (or is unreadable), the bundled JPEG is next.
        let picture = self
            .preview
            .iter()
            .chain(&self.generated)
            .find_map(|path| image::open(path).ok())
            .or_else(|| {
                let (_, bytes) = super::bundled_cards::CARDS
                    .iter()
                    .find(|(id, _)| *id == self.id)?;
                image::load_from_memory_with_format(bytes, image::ImageFormat::Jpeg).ok()
            })?
            .into_rgba8();
        Some(Pixels::clone_from_slice(
            picture.as_raw(),
            picture.width(),
            picture.height(),
        ))
    }
}

impl CardArt {
    pub(super) fn clear(&mut self) {
        self.installed = true;
        self.queue.clear();
        self.entries.clear();
        // An outstanding read still owns the lane until its callback runs.
    }

    pub(super) fn remove(&mut self, id: &str) {
        self.entries.remove(id);
    }

    pub(super) fn request(
        &mut self,
        id: &str,
        folder: Option<&std::path::Path>,
        generated: Option<&PathBuf>,
    ) -> Option<Image> {
        if !self.installed {
            return None;
        }
        match self.entries.get(id) {
            Some(Entry::Ready(image)) => return image.clone(),
            Some(Entry::Waiting(_)) => return None,
            None => {}
        }
        let ticket = Arc::new(());
        self.queue.push_back(Read {
            id: id.to_owned(),
            ticket: ticket.clone(),
            preview: folder.map(|dir| dir.join("preview.png")),
            generated: generated.cloned(),
        });
        self.entries.insert(id.to_owned(), Entry::Waiting(ticket));
        None
    }

    fn current(&self, read: &Read) -> bool {
        matches!(self.entries.get(&read.id), Some(Entry::Waiting(ticket)) if Arc::ptr_eq(ticket, &read.ticket))
    }

    fn accept(&mut self, read: Read, pixels: Option<Pixels>) -> bool {
        // A package reload or a freshly drawn card may supersede a pending
        // read with the same id and path. Never overwrite the replacement.
        if !self.current(&read) {
            return false;
        }
        let changed = pixels.is_some();
        self.entries
            .insert(read.id, Entry::Ready(pixels.map(Image::from_rgba8)));
        changed
    }

    fn take_batch(&mut self) -> Vec<Read> {
        let mut batch = Vec::new();
        if self.busy {
            return batch;
        }
        while batch.len() < BATCH {
            let Some(read) = self.queue.pop_front() else {
                break;
            };
            if self.current(&read) {
                batch.push(read);
            }
        }
        self.busy = !batch.is_empty();
        batch
    }

    fn finish(&mut self, batch: Vec<(Read, Option<Pixels>)>) -> u64 {
        self.busy = false;
        let mut accepted = 0;
        for (read, pixels) in batch {
            if self.accept(read, pixels) {
                accepted += 1;
            }
        }
        accepted
    }

    pub(super) fn dispatch(&mut self) {
        let batch = self.take_batch();
        if batch.is_empty() {
            return;
        }
        decode(batch, |batch| {
            crate::host::on_ui(move |studio, _, _| {
                let art = studio.look_art.get_mut();
                studio.cards_drawn += art.finish(batch);
                art.dispatch();
            });
        });
    }
}

// The process-wide media queue takes every artwork job until shutdown,
// independent of network work and the bounded long-job queue. Do not use
// spawn_art: switching projects would discard the callback for these
// catalogue-wide reads. There is at most one batch awaiting the window.
fn decode(batch: Vec<Read>, complete: impl FnOnce(Vec<(Read, Option<Pixels>)>) + Send + 'static) {
    concat_host::scheduler().submit(concat_media::Priority::Artwork, move || {
        let decoded = batch
            .into_iter()
            .map(|read| {
                let pixels = read.pixels();
                (read, pixels)
            })
            .collect();
        complete(decoded);
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn waits_for_install_and_deduplicates_pending_and_missing_cards() {
        let mut art = CardArt::default();
        assert!(art.request("absent", None, None).is_none());
        assert!(art.queue.is_empty());
        art.clear();
        for _ in 0..3 {
            assert!(art.request("absent", None, None).is_none());
        }
        assert_eq!(art.queue.len(), 1);
        let read = art.queue.pop_front().unwrap();
        assert!(read.pixels().is_none());
        assert!(!art.accept(read, None));
        assert!(art.request("absent", None, None).is_none());
        assert!(art.queue.is_empty());
    }

    #[test]
    fn reload_and_new_drawing_supersede_same_id_in_flight() {
        let mut art = CardArt::default();
        art.clear();
        let id = "concat.mono";
        art.request(id, None, None);
        let old = art.queue.pop_front().unwrap();
        art.clear();
        art.request(id, None, None);
        let stale = art.queue.pop_front().unwrap();
        art.remove(id);
        art.request(id, None, None);
        let latest = art.queue.pop_front().unwrap();
        assert!(!art.accept(old, Some(Pixels::new(1, 1))));
        assert!(!art.accept(stale, None));
        let pixels = latest.pixels().unwrap();
        assert!(art.accept(latest, Some(pixels)));
        let card = art.request(id, None, None).unwrap();
        assert_eq!(card.size().width, concat_host::cards::WIDTH);
        assert_eq!(card.size().height, concat_host::cards::HEIGHT);
        assert!(art.queue.is_empty());
    }

    #[test]
    fn artwork_dispatch_is_bounded_and_resumes_after_reload() {
        let mut art = CardArt::default();
        art.clear();
        for (id, _) in super::super::bundled_cards::CARDS.iter().take(BATCH + 1) {
            art.request(id, None, None);
        }
        let batch = art.take_batch();
        assert_eq!(batch.len(), BATCH);
        assert!(art.take_batch().is_empty());
        let (tx, rx) = std::sync::mpsc::channel();
        decode(batch, move |pictures| tx.send(pictures).unwrap());
        art.clear();
        let id = super::super::bundled_cards::CARDS[0].0;
        art.request(id, None, None);
        assert!(art.take_batch().is_empty());
        let stale = rx.recv_timeout(std::time::Duration::from_secs(15)).unwrap();
        assert!(stale.iter().all(|(_, pixels)| pixels.is_some()));
        assert_eq!(art.finish(stale), 0);
        let (tx, rx) = std::sync::mpsc::channel();
        decode(art.take_batch(), move |pictures| tx.send(pictures).unwrap());
        let fresh = rx.recv_timeout(std::time::Duration::from_secs(15)).unwrap();
        assert_eq!(art.finish(fresh), 1);
        assert!(art.request(id, None, None).is_some());
        assert!(art.take_batch().is_empty());
    }

    #[test]
    fn preview_then_cache_then_bundle_including_damaged_files() {
        let dir = std::env::temp_dir().join(format!(
            "bkcut-card-{}-{}",
            std::process::id(),
            std::time::SystemTime::now()
                .duration_since(std::time::UNIX_EPOCH)
                .unwrap()
                .as_nanos()
        ));
        std::fs::create_dir(&dir).unwrap();
        let preview = dir.join("preview.png");
        let cache = dir.join("generated.jpg");
        image::RgbaImage::new(2, 1).save(&preview).unwrap();
        image::RgbImage::new(3, 2).save(&cache).unwrap();
        let mut art = CardArt::default();
        art.clear();
        art.request("concat.mono", Some(&dir), Some(&cache));
        let read = art.queue.pop_front().unwrap();
        assert_eq!(read.pixels().unwrap().width(), 2);
        std::fs::write(&preview, b"broken").unwrap();
        assert_eq!(read.pixels().unwrap().width(), 3);
        std::fs::write(&cache, b"broken").unwrap();
        assert_eq!(read.pixels().unwrap().width(), concat_host::cards::WIDTH);
        std::fs::remove_file(preview).unwrap();
        std::fs::remove_file(cache).unwrap();
        std::fs::remove_dir(dir).unwrap();
    }
}
