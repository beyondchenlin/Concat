<!-- SPDX-License-Identifier: AGPL-3.0-or-later -->
<!-- SPDX-FileCopyrightText: 2026 Jareer Abdullah -->

# Concat for Android (Kotlin + Jetpack Compose)

The native phone app: Compose screens over the Rust engine
(`src/crates/concat-mobile`). The app edits only through the editor's
JSON API (`concat-api`), one `EditorApi.call(json)` per request plus an
events callback, and draws the preview on a SurfaceView through `Preview`.

## BK CUT isolated native sync candidate

Every Gradle build requires generated native bindings and a real Rust
library for each packaged ABI. Missing bindings or native libraries are
build errors; native initialization failure must be visible, not replaced
by simulated successful edits or exports. The original fake fixture
remains for test work, not acceptance.

The temporary application ID is com.beyondchenlin.bkcut.synctest. It cannot
upgrade the historical app or reuse its private files. Final product
identity and signed upgrade remain G3I/G4 work. The sync smoke script
refuses historical and official packages before any ADB operation.

Build the real engine and bindings with the pinned toolchain, then run
Gradle assembleDebug using a dedicated CARGO_TARGET_DIR outside the
production target. Only a temporary test APK is permitted. Native agent,
settings, credentials, lifecycle and historical Java regression migration
remain G4 gates; archived old tests are not passed on the new shell.

Original upstream fake-only and same-ID upgrade instructions are
recoverable at the fixed upstream commit and disabled in this candidate.

## Design

The look follows the design notes (MOBILE_DESIGN.md): the desktop's dark theme with
the lime accent, and a phone editor's layout: preview on top, timeline
below, tools along the bottom.

- `ui/theme/Theme.kt`: the tokens from `src/crates/concat/ui/theme/dark.slint`
  (surfaces, text, accent, status and clip-kind colours), Inter (bundled in
  `res/font`, licence in `assets/licenses`), spacing, radii, the editor's
  measurements and motion.
- `ui/icons/ConcatIcons.kt` is generated, never edited: the desktop's glyphs
  from `src/crates/concat/ui/icons.slint` as `ImageVector`s. After a change
  to icons.slint, run `python android-native/scripts/icons_from_slint.py`.
- The timeline's filmstrips and waveforms come from `media.filmstrip` and
  `media.peaks` through `media/MediaCache.kt`, an in-memory LRU cache; the
  in-memory engine paints stand-ins for both.
- The projects screen shows the frame and length the editor leaves in each
  project folder as it closes (`.concat-thumb.png`, `.concat-card.json`).

## Local Chinese captions

Stage the pinned speech runtime before building:
python android-native/stage-sherpa-runtime.py <verified-archive.tar.bz2>
The archive URL and hashes are in android-native/sherpa-onnx-v1.12.20.json.
A missing or modified runtime is a build error. Weights are downloaded on
demand, and the existing Whisper models remain selectable.
