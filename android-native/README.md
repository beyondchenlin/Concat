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

## Offline Chinese text to speech

Stage Sherpa as above. For the Qwen worker, install CMake, Ninja and
NDK 28.2.13676358 under the SDK specified by ANDROID_HOME. From the repo root run

```sh
git clone https://github.com/0xShug0/audio.cpp .build/audio.cpp
git -C .build/audio.cpp checkout 1a5ef27a9ebd4931c2317804be7e891934657364
python android-native/stage-qwen-runtime.py .build/audio.cpp
```

For the optional Vulkan worker, stage the CPU worker first. Use a host C++
compiler (on Windows use an x64 Visual Studio developer shell), the NDK's
glslc and a common include directory with both sets of headers.
Use `-PrequireQwenGpu=true` on the Gradle command line for GPU builds,
so a missing worker cannot silently produce a CPU-only APK.

```sh
git clone --depth 1 --branch v1.4.321 https://github.com/KhronosGroup/Vulkan-Headers .build/vk
git clone --depth 1 --branch vulkan-sdk-1.4.321.0 https://github.com/KhronosGroup/SPIRV-Headers .build/spv
python -c "import shutil; shutil.copytree('.build/spv/include/spirv', '.build/vk/include/spirv', dirs_exist_ok=True)"
python android-native/stage-qwen-runtime.py .build/audio.cpp --vulkan-headers .build/vk/include
```

The script applies `qwen-custom-voice.patch` in an isolated build copy and
builds an extracted PIE for arm64-v8a and x86_64. Restage both ABIs after
upgrading from the single-speaker worker. The worker
requires Android 9 or later. Android 8 can use Kokoro and the system voice.
Only the runtimes ship in the APK. All model downloads use ModelScope,
with sizes and hashes in `app/src/main/assets/tts-models.json`. If a
repository changes, validate new artifacts before updating this manifest.
Partial files stay in no_backup/speech until resumed or deleted in Settings.

For an opt-in device check on an isolated build, install the debug and
androidTest APKs produced with `-PttsProbe=true` and the device ABI. The
test **downloads the selected model** if necessary. Run

```sh
adb shell am instrument -w -e model kokoro-zh -e voices 8 com.beyondchenlin.bkcut.synctest.test/app.concat.editor.models.SpeechInstrumentation
```

Use `qwen-06` or `qwen-17` for the two CustomVoice sizes. The test defaults
to one speaker and accepts `-e speed 1.25 -e pitch 2`. WAVs are written
to the isolated app's files directory.
After installing Kokoro, use `-e model editor` to exercise preference
restoration, stopping a typed preview, timeline placement with speed and
pitch adjustments and rejection of edits after project close. With Qwen
0.6B installed, the probe also checks shared roles and preview cancellation.

The voice grid plays short Vorbis samples directly from `assets/speech-samples`.
Each filename pairs a model ID with a role ID. There are 150 clips across
53 roles. Kokoro has eight Mandarin originals and 36 blends. Both Qwen
CustomVoice sizes cover those 44 roles and their own nine speakers. A shared
role keeps its name, portrait, categories and favorite across engines. The
actual speaker differs. Clips were synthesized with the corresponding manifest weights, then
trimmed and loudness-normalized. Keep sample IDs and portrait indexes stable
across the original 4×4 sheet and the two 5×5 sheets.

Kokoro blends read two rows from the verified multilingual voices.bin. The
first 128 values of each vector use 75% source and 25% Mandarin, the last
128 use 12.5% source and 87.5% Mandarin. The runtime creates a temporary
sparse voice table and leaves the download unchanged. To exercise a blend
with the probe, use `-e model kokoro-zh -e speaker 1003`.
Typed previews synthesize up to 32 characters using installed weights.

`QwenRoles.kt` maps the 44 shared roles to 22 combinations of built-in speaker
embeddings and role-specific tempo and pitch. The worker accepts A+B for
equal weights, A+B+35 or A+B+65 for a 35% or 65% contribution from B. Both
speakers are resolved by the model's own speaker table. A determines the
language prefix. The in-memory mix does not modify the model files or use
reference audio. The nine unmodified speakers still accept a single name.
Apply the role's Sonic adjustments once when preparing preview assets. At
runtime the user's adjustments are relative to the role. For a device check
use `-e model qwen-06 -e speaker 1003` or `-e model qwen-17 -e speaker 1011`.
Add `-e batch true` to test two short phrases in one worker session. The app
passes text as JSON and groups up to 12 segments in each session to bound
memory usage. Each session writes its temporary files under the model's
private directory and removes them on completion or cancellation.

On CPU the 0.6B worker converts talker weights to Q8_0 during loading.
The 1.7B GGUF already uses quantized weights. Neither download is modified.
Synthesis can differ slightly from the fixed audition clips.

Both Qwen sizes default to Vulkan on supported devices. Open Adjust to
override this per model. Only a manual selection changes the saved preference.
A failed stdin handoff retries using a request file on the same backend.
The probe runs the separate `libbkqwenvk.so` worker with
`--list-devices --json`. The editor keeps the CPU worker for unsupported
devices and retries there once on GPU worker failure. A cancelled job or
insufficient memory before model launch does not trigger another attempt.
Switching backends clears the PCM cache on the next render. The Vulkan
patch keeps the storageBuffer16BitAccess requirement while accommodating
drivers that expose it as a core feature without the extension name.

Use `-e gpu true` with the Qwen instrumentation probe. Check both
`gpuAvailable=true` and `cpuFallback=false` before using a result for GPU
timings. Compare fresh processes on the same phone with the same prompts.

Selecting an installed Qwen model on the visible speech sheet starts one
speculative worker after a 350 ms debounce if there is memory headroom.
The worker constructs its session before reading JSON on stdin. It receives
no text until the first uncached batch. It can be claimed while loading,
then exits after the batch. Unclaimed workers are released on a model or
backend change, low memory, leaving the sheet or 60 s after load. A cold
request still uses the regular JSON file when no preload is available.

For a timing comparison run the instrumentation probe in separate processes
with `-e batch true -e speedProbe true`, then add `-e preload ready` or
`-e preload 2000` to simulate a two-second delay before generating.
Omit `-e gpu` for automatic selection. Check `usedPreload`, `firstMs`
(after pressing Generate), `preloadMs` and `totalMs` (starting the probe
after model verification and backend detection, excluding UI debounce).

Both sizes share an 8 MiB in-memory LRU for unadjusted WAV data, keyed by
model, speaker mix and exact segment text. The worker runs only for missing
segments. Repeating a segment or changing speed or pitch can reuse the same
source, even for roles that share a speaker mix. Longer previews can end at
sentence punctuation within 32 characters so the full render can reuse the
opening. An incomplete phrase is never spliced into the narration. Deleting
a Qwen model or ending the app process clears the cache.

Add `-e speedProbe true -e batch true` to the Qwen device probe for initial
render, identical replay and retuning times in milliseconds. The probe checks
byte-identical replay and a shorter result at 1.25× speed and +2 semitones.

For a small-screen check, open the speech panel at 800 × 360 dp. Scroll
the voice cards and the tuning controls and check that the bottom actions
stay reachable. Starting timeline playback should stop the preview. When
leaving a project during synthesis, verify that continuing leaves the job
active and cancelling stops it before leaving the project.
