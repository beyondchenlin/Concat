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

Manual exports in a regular isolated build use the same Movies/BK CUT
gallery destination as Beta. The smoke and instrumentation probe builds
keep exported files private. Android 8 and 9 request write access only
when publishing. A failed gallery write leaves the rendered video
available to share or save via the system document picker.
Use `-PbkcutRequireCloud=true` for isolated debug deliveries that include
cloud sync. This checks the packaged engine for the JNI entry point and
explicit transfer direction marker for each requested ABI.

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
demand, and the existing Whisper models remain selectable. The experimental
SenseVoice Small INT8 entry uses the same Sherpa runtime and pinned model
downloads. Select it in caption settings, the editor, or material analysis.
Its recognition timestamps must pass the normal token and window checks.
Paraformer remains the default for Chinese pending comparative device tests.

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

The first available featured voice (normally Xiaoxiao, ID 47) is the initial
selection when the saved role is unavailable. Each of the 53 roles has its own short Mandarin
script in `VoiceCatalog.kt`. Shared roles use the same line across models. Users
can search by name, scene, gender or words in the sample, and tap “用这句”
to put a preview line into an empty draft. A nonempty draft is never replaced.
Use the model and role that will render the user's text for each preview.

| Role ID | Mandarin preview |
| --- | --- |
| 47 | 今天带你去海边看日落。 |
| 1011 | 一分钟教你拍出好看的夜景。 |
| 1003 | 忙了一天，坐下来歇一会儿吧。 |
| 49 | 天刚亮，渔船就出海了。 |
| 45 | 用你的声音，让更多人听见你。 |
| 50 | 能一起撑伞不？这雨突然就大了！ |
| 1016 | 那天晚上，整条街只亮着一盏灯。 |
| 1002 | 快看，第一朵花开了！ |

The lines for roles 45 and 50 draw on the [Jimeng audio guide](https://jimeng.jianying.com/tutorials/seedaudio-1-5)
and [Volcengine voice direction examples](https://docs.volcengine.com/docs/doubao-voice/doubao-text-to-speech-20-capability-introduction?lang=zh).
All 150 role clips are local syntheses at 24 kHz mono, with a target of
−17 LUFS and Vorbis quality 6. Qwen 1.7B uses seed 73 for these previews
except for 1016 and 1002, which use seed 42 as in Qwen 0.6B.

The model picker includes a same-line comparison for NeuTTS Mini 1.
The 24 files under `assets/neutts-samples` use the eight lines above, in
order, with the built-in Mandarin voices Lin, Wei and Jun. They came from
the [official Space](https://huggingface.co/spaces/neuphonic/neutts-mini-1)
using Chinese, seed 42 and no reference audio. The Space used revision
`61021873c4ed314c8a6a9d13406d60bba02b5036` of the demo code.
We converted the 24 kHz mono WAVs to Vorbis quality 6 targeting −17 LUFS.
The app plays these files locally and never sends editor text to the Space.
Public Android Beta packages include the complete NeuTTS bundle and its license notices. Supply the external staging
directory via the Gradle property neuTtsDir or the environment variable
BK_CUT_NEUTTS_DIR. Include libbkneu.so for every selected ABI, all 45
additional profiles, and their matching previews. The Beta pre-build and
the APK release check both verify the resources. Use only authorized assets.
Production release builds and isolated builds without a bundle play previews.
Beta and isolated debug builds with a working bundle select it by default.
For recurring full-pack debug builds, set `bkcut.offlineSpeechDir` in
`android-native/local.properties` to an authorized stage directory (relative to
`android-native` or absolute). Explicit `-PneuTtsDir` and `BK_CUT_NEUTTS_DIR`
override this path. This local setting enables the same 48-voice preflight
as Beta and an archive check on `:app:assembleDebug`. To require these checks
without a local setting, pass `-PbkcutRequireOfflineSpeech=true` with the stage.
Other workspaces can still run the lightweight debug build without the pack.
Explicit engine and voice selections take priority. Builds without the bundle
keep their existing RAM-based recommendations and three ModelScope manifests.
The three built-in voices (6000–6002) remain available. Optional profiles
6100–6144 appear only with matching offline pack files. For each enabled ID
include `voice-ID.mtv` and its UTF-8 `voice-ID.txt` transcript in the staged
`assets/neutts` directory and its SHA-256 index, and a matching audition at
`assets/neutts-samples/voice-ID.ogg`. Keep staged model files outside source control.
The first available optional profile is the initial voice. The full voice
catalog has 45 optional profiles and 3 stock voices. A profile name does
not imply a verified match to a vendor's specific model release.

Full packs with all corresponding 24 kHz mono WAVs indexed under
`assets/neutts/references/voice-ID.wav` also enable separate downloads for
`qwen-base-06` and `qwen-base-17`. Base consumes the WAV and its matching UTF-8
transcript. CustomVoice uses a one-to-one approximation from QwenRoles. Both
use the 45 pack names and IDs and keep the user's role on engine changes.
Kokoro displays a shared name for the 36 roles with a corresponding preset,
keeps the preset's original synthesis ID and labels it as an approximation.
Favorites follow both IDs. A family without a match can show a temporary
fallback without replacing an explicitly chosen role. Directory aliases
such as Brayan are searchable even when the displayed title is shorter.
To require all 45 reference WAVs, add `-PbkcutRequireCloneSpeech=true`
to an isolated debug build. Partial reference directories fail preflight.
The stock and unmatched voices remain available. A Base avatar plays the
labelled NeuTTS reference demo. Use a typed preview to hear the selected model.

Build a new external stage from an existing complete stage and recordings
that can be used and distributed with the app. The resulting debug APK contains
the recordings and their transcripts. Use paired files named `voice-6100.wav`
and `voice-6100.txt` through ID 6144. Review the generated recordings.csv and
auditions before selecting the new stage.

```sh
python scripts/stage-clone-voices.py "$STAGE" "$RECORDINGS" "$SNAPSHOT" "$OUTPUT"
python scripts/fit-voice-roles.py "$CAMPPLUS" "$OUTPUT" "$REPORT"
```

The first tool uses neutts 2.1.0, NumPy, soundfile and FFmpeg. The second uses
NumPy, SciPy, soundfile, sherpa-onnx 2.0.4 and the pinned 3D-Speaker Chinese
CAMPPlus 16 kHz ONNX file. It trains a regularized role classifier from the
reference clips, evaluates it on generated lines and proposes a unique preset
per role in matches.csv. Review assignments before updating QwenRoles.shared.
The two synthesis model families retain their original weights.

In Adjust → Advanced, NeuTTS defaults to 6 steps, 0.30 temperature, 0.40 voice
guidance, 1.00 text guidance, 0.95 event temperature and seed 42. The worker
reads the pinned GGUF header from a scratch copy shared by a render's segments.
Allow about 54 MB of temporary disk space. The original preset skips the copy.
The tuning instrumentation case checks persistence across the five engines
and compares 4, 6 and 8 steps on the same text.

CustomVoice 1.7B defaults to the original sampling preset. The other three
Qwen variants default to B unless the user has a saved selection. The A and B presets use
temperatures 0.70 and 0.80, both with top-p 0.92 and subtalker temperature
0.80. For CustomVoice 0.6B, segments with up to three letters or digits use
0.50 in Default, A and B. Custom mode honors the chosen temperature.
CustomVoice 1.7B in Default mode can reuse a preset's original demo seed
when the text exactly matches its sample. Moving the seed slider disables
this behavior, including when returning to 42. Selection is saved per model and applies to typed input only. Changing
presets invalidates the in-memory generated audio cache. The NeuTTS CLI receives private text
via a temporary file, outputs 24 kHz float WAV and feeds the shared speed, pitch,
preview and timeline path. The local pack contains model and runtime notices.

For a Beta build, use the authorized `neuphonic/neutts-mini-1` snapshot
`0d00c58515ae2063ef41a9781a64005a0bab6ed0`, the installed `neutts==2.1.0`
package and the matching [runtime source](https://github.com/neuphonic/neutts/tree/v2.1.0)
including the ggml submodule. On Linux with NDK r28c, CMake and Ninja, run

```sh
bash scripts/build-neutts-worker.sh "$SOURCE" arm64-v8a "$STAGE"
python scripts/stage-neutts.py "$SNAPSHOT" "$PACKAGE" "$SOURCE" "$STAGE"
./gradlew -Pabis=arm64-v8a -PbkcutIdentity=isolated -PneuTtsDir="$STAGE" :app:assembleDebug
```

Use absolute directories, with the stage outside version control. For emulator
tests only, use a disposable source checkout and pass `x86_64` to the worker
script. It selects portable CPU kernels and adapts the 2.1.0 feature check in
that checkout to match the kernels compiled into the test binary. The first use
copies approximately 93 MB of model, voice and text data into private storage
and verifies the files against the packaged index. No HF credentials are packaged.
Check section 5 of the [NeuTTS Open License 1.1](https://github.com/neuphonic/neutts/blob/main/LICENSE)
before commercial use of model outputs.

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
With the full voice pack, the probe resolves these preset IDs to shared
roles 6120 and 6104 and retains the requested ID in the output filename.
Search matches both names and the sample line played by the selected engine.
Add `-e batch true` to test two short phrases in one worker session. The app
passes text as JSON and groups 4 segments by default (1 to 12) in each session to bound
memory usage. Each session writes its temporary files under the model's
private directory and removes them on completion or cancellation.

CustomVoice 0.6B converts talker weights to Q8_0 during loading.
The 1.7B GGUF already uses quantized weights. The Qwen workers use F16 KV caches and convolution weights. Downloads remain unchanged.
Synthesis can differ slightly from the fixed audition clips.

Base 0.6B can narrow the pinned GGUF's FP32 weight matrices to FP16 after
installation. This needs 1,650,506,112 temporary bytes plus 128 MiB headroom.
The app verifies the output against the expected SHA-256 before atomically
replacing the 1,991,217,728-byte original. Existing installations can run
the conversion from Adjust. Downloads report compaction as a separate
cancellable stage. Cancelling this stage or running out of storage leaves
the verified original usable.

All Qwen variants default to Vulkan on supported devices. Open Adjust to
override this per model. Only a manual selection changes the saved preference.
A failed handoff to a prepared worker retries with a fresh worker on the same backend.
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
speculative worker after a 350 ms debounce on devices with at least 6 GiB usable RAM and 512 MiB of headroom above the launch threshold.
The worker loads once and reads short commands on stdin. Text resides in a
private request file only while rendering. The visible sheet reuses a single
session across batches, including cached reference prompts. The app releases
the worker on model or backend changes, low memory, leaving the sheet,
render cancellation or 60 s of inactivity. Rebuild both CPU and Vulkan
workers with stage-qwen-runtime.py when changing qwen-mobile.patch.

Typed Qwen previews can stream PCM to AudioTrack. Base previews can also
use just the speaker embedding. Both options default off. Exports always
use the full reference and transcript, and skip preview-only results.
On a device with enough memory for preload and the model installed, run
`-e model session -e engine qwen-base-06 -e gpu true` or select
`qwen-base-17`. Add `-e compact true` to convert an installed Base 0.6B.
To test installation including automatic compaction, stage a complete
original GGUF in the app's model directory without an installation stamp
and pass `-e install true`. The probe checks PCM arrival before the worker
signals completion, export cache isolation, reuse across texts and roles,
byte-identical cache hits, panel release and a separate mid-render cancellation.
firstPcmMs measures
the first successful AudioTrack write, excluding preload and speaker latency.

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
