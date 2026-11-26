# G2 real merge resolution checkpoint (not acceptance)

- Original main: 3506d9de, untouched.
- Actual pre-merge: 81475cbee25154e22139822287ca5b7a732c3ac3
- Fixed target: c0a87a239677deded9bdc2147c3b15c4c8751d0e
- Real conflicts: 35; unmerged index: 0; no merge commit yet.
- Native desktop check 01 failed with E0716 in the new replacement method; the lifetime fix is staged and check 02 is running. No build success is asserted.
- Locked offline Cargo metadata passed. Upstream locale bytes match target. Effective 27 languages, 1671 entries each, zero missing/stale keys; Hungarian has 574 product English fallback strings, not full translation. Brand locale gate: 79 exact exceptions, zero findings. Source/UI, installation, and release checks still pending.
- Original Android host 25 exact blobs archived; historical Java and tests preserved under tests/legacy-android, not a shipping module. New package ID com.beyondchenlin.bkcut.synctest is temporary; native Android compilation and real-device proof pending.
- Desktop data path requires explicit dedicated marker; Android private test package path only. Updates and release gates remain closed. No real credentials or paid model calls. No remote push.
- Three inherited upstream whitespace findings: docs/README.hu.md:107, src/crates/concat-stretch/third_party/eigen/COPYING.MPL2:38, src/crates/concat-stretch/third_party/pffft/pffft.c:1737. Preserve upstream bytes, not a false zero-warning claim.
- Full machine ledger and evidence: D:\BK-CAT-sync-evidence-20261125\G2

## Each actual conflict

| Path | Resolution | Verification |
| --- | --- | --- |
| `.github/workflows/ci.yml` | Preserve native project identity and host regression jobs; remove obsolete host exclusion/log only; retain upstream workspace lint. | pending integrated tests |
| `.github/workflows/mobile.yml` | Adopt upstream native Gradle output and ABI alignment checks, preserve product artifact naming; prior old-host runtime guard retired with host; distribution remains blocked, runtime parity remains G4. | pending integrated tests |
| `android-native/app/src/main/res/mipmap-hdpi/bk_cut_launcher.png` | migrate exact self-owned branded raster to the native module | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-hdpi/bk_cut_launcher_foreground.png` | migrate exact self-owned branded raster to the native module | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-hdpi/ic_launcher.png` | upstream renamed official raster not used; product launcher replaces its reference | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-mdpi/bk_cut_launcher.png` | migrate exact self-owned branded raster to the native module | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-mdpi/bk_cut_launcher_foreground.png` | migrate exact self-owned branded raster to the native module | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-mdpi/ic_launcher.png` | upstream renamed official raster not used; product launcher replaces its reference | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-xhdpi/bk_cut_launcher.png` | migrate exact self-owned branded raster to the native module | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-xhdpi/bk_cut_launcher_foreground.png` | migrate exact self-owned branded raster to the native module | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-xhdpi/ic_launcher.png` | upstream renamed official raster not used; product launcher replaces its reference | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-xxhdpi/bk_cut_launcher.png` | migrate exact self-owned branded raster to the native module | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-xxhdpi/bk_cut_launcher_foreground.png` | migrate exact self-owned branded raster to the native module | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-xxhdpi/ic_launcher.png` | upstream renamed official raster not used; product launcher replaces its reference | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-xxxhdpi/bk_cut_launcher.png` | migrate exact self-owned branded raster to the native module | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-xxxhdpi/bk_cut_launcher_foreground.png` | migrate exact self-owned branded raster to the native module | source verified; native build/device still pending |
| `android-native/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png` | upstream renamed official raster not used; product launcher replaces its reference | source verified; native build/device still pending |
| `src/Cargo.lock` | Preserve concat-agent, remove retired host; reconcile rand 0.10.4, both rand_pcg and rand_xorshift; Cargo metadata adjusts only four internal workspace versions and rand feature dependency; locked offline metadata passes; no new registry versions outside parent locks or checksum mismatches. | metadata passed; build pending |
| `src/crates/concat-android/Cargo.toml` | accept upstream retirement; archive and frozen commit preserve original bytes | source verified; native build/device still pending |
| `src/crates/concat-android/build.rs` | accept upstream retirement; archive and frozen commit preserve original bytes | source verified; native build/device still pending |
| `src/crates/concat-android/java/ConcatFiles.java` | accept upstream retirement; archive and frozen commit preserve original bytes | source verified; native build/device still pending |
| `src/crates/concat-android/src/lib.rs` | accept upstream retirement; archive and frozen commit preserve original bytes | source verified; native build/device still pending |
| `src/crates/concat-api/src/lib.rs` | window link and service fields coexist; render worker receives read-only snapshot; preview titles share one snapshot; native borrow limited to owned sessions; derived edits require owned writable session; direct edits preserve root boundary | compile 01 exposed E0716; fix applied; compile 02 pending |
| `src/crates/concat-host/src/models.rs` | Use upstream typed Halt cancellation with self-owned preferred-source/fallback loop, digest verification and source receipts. | pending integrated tests |
| `src/crates/concat-host/src/updates.rs` | Keep product manifest/path/URL validation at I/O boundary; use typed Halt; block all intermediate update I/O. | pending integrated tests |
| `src/crates/concat-mcp/src/schema.rs` | Preserve original product schema bounds and typed safety tools; measure candidate, no automatic exposure or threshold relaxation. | pending integrated tests |
| `src/crates/concat/src/lib.rs` | Keep conditional preview refresh and measured upstream handler stages; preserve shared shortcut helper and retire old Android activity close hook (G4 lifecycle port remains required). | pending integrated tests |
| `src/crates/concat/src/panes/export.rs` | Preserve source-matched export defaults and native project epoch; adopt upstream crash-isolated export with one shared, fenced progress callback. | pending integrated tests |
| `src/crates/concat/src/panes/mod.rs` | Retain independent script workspace and add upstream server-edit draft module. | pending integrated tests |
| `src/crates/concat/src/panes/monitor.rs` | Adopt upstream proxy refinement behavior and preserve original native probe counter. | pending integrated tests |
| `src/crates/concat/src/panes/settings.rs` | Keep product defaults and model/project paths; adopt upstream staged server settings and apply semantics. | pending integrated tests |
| `src/crates/concat/src/panes/start.rs` | Preserve existing product default Documents/BK CUT/Projects location; use upstream iOS-only host cfg. | pending integrated tests |
| `src/crates/concat/src/platform.rs` | Adopt upstream desktop resize handling, preserve copy ownership/transfer contract for still-supported iOS picker. | pending integrated tests |
| `src/crates/concat/ui/app.slint` | Preserve product assistant sheet state and add upstream speech workspace sheet visibility. | pending integrated tests |
| `src/crates/concat/ui/primitives/select.slint` | Preserve product min width/stacked rows, reuse upstream side-by-side detail measurement and spacing. | pending integrated tests |


## G2 desktop compilation and checkpoint

- Desktop compile check 01: failed on E0716, temporary-session lifetime; fixed in staged source.
- Desktop compile check 02: passed (exit 0), tree 6227005fe1ea5185f3d6bb29a62d3341dbeaa616; cargo check all targets of concat, concat-api, concat-host, concat-mcp, with locked offline dependencies, static speech backend test mode. Not a release build.
- Android safety fixture: 3/3 guards passed before any ADB call; bash syntax check passed. ARM-translation inability is now an explicit failure, not a zero-exit success. No actual device acceptance.
- Focused native regression run: running, test tree 7f932b897f57bde6d07e47d80f5478b6c8271274; see focused-tests-01/result.json for actual outcomes. Never infer a pass from compilation.
- Added lent-window ownership regression, restored fetch_releases documentation. Staged source after compile check includes these incremental changes.
- Official NDK r28.2 installation initiated; not verified installed. No connected Android device at verification. Native Android build, startup, real import/edit/preview/export, full brand review, release speech-backend linking, signed release and real model service acceptance remain unpassed.
- Main dev remains frozen and clean; original upstream parent is unchanged. No merge commit, push, installation, release or real credentials touched.


## Latest actual regression and native build checkpoint

- Focused tests 01: compile failure E0277 in newly added test assertion; fixed without changing the refusal check.
- Focused tests 02: 40 pass, 2 fail on upstream recovery fixtures deleting the original manifest; corrected fixtures restore exact original bytes and now explicitly test continued refusal when the identified manifest is absent. Production identity protection has no diff against the premerge commit.
- Focused tests 03: 42 API, 6 directories, 12 updates, 14 models passed; two schema-budget tests failed. Measured original public 267323 bytes, embedded 80709, maximum tool 77410. Implemented lossless local definition packing, only in schemas already using references. Field names, constraints, annotations, defaults, tool names, tool metadata, inline-only tool schemas and original byte limits preserved. Some document-local reference identifiers shortened; Command recursion anchor preserved.
- Focused tests 04: 79 passed / 0 failed. Full MCP 26 passed / 0 failed (includes exact unpack/repack roundtrip, literal defaults, original tool/schema samples and guarded dispatch). Project identity 11 passed / 0 failed. Distinct tests counted across the successful runs: 111.
- Measured final schema: public 256679, embedded 75387, max tool 72088. Full output comparison verified unchanged ordinary inline tools and tool metadata, all local references resolve. No increase in original limits. Debug test runtime increased (full protocol suite 19.93s); actual assistant connection latency and external client integration remain to be measured; do not claim performance acceptance.
- Official SDK installer failed with invalid ZIP; independent Windows curl retry failed TLS handshake; verified HTTPS download using Python succeeded, exact 748118221 bytes, official checksum verified, SHA256 6bec98ac2354d8a919760889a1a41d020132e5e8cfa1b1fe51610a72c36a466b; 8103 entries extracted; clang 19.0.1 started successfully. Installed NDK 28.2.13676358 side by side, preserved incomplete previous directory and old r27c.
- New actual ARM64 native concat-mobile release-library build initiated in a fresh isolated target. Evidence android-native-build-01/result.json; compile status at checkpoint: running. Native APK, real-device start/import/edit/export, agent migration, desktop release dynamic speech link, full desktop suite, full source brand, independent reviews, formal signing and paid-model checks remain unpassed. G2 acceptance remains blocked until the required new native baseline tests pass. No normal merge commit yet; no main merge, push, release, installation or real credentials touched.

## Native engine and dynamic backend checkpoint (2026-11-26T00:23:15.789012+08:00)

- Android native attempt 01 failed during the speech dependency CMake configure step: empty CMAKE_GENERATOR/toolchain values and tool selectors were forwarded as cache definitions. Preserve the failed configuration and logs. Added explicit build-policy filtering, Android ABI/API/NDK selection and three focused build-policy tests; 3/3 passed.
- Desktop dynamic speech backend: one real feature query regression passed. The original public wrapper queried CPU AVX/AVX2/FMA/F16C via the actually registered backend feature interface; the native cascadelake module loaded successfully. No fixed ISA assumption or synthetic feature flags. This is not the full desktop production build/runtime acceptance.
- Android attempt 02: optimized ARM64 native concat-mobile library built with exit 0, 62301880 bytes, SHA256 A22C975C402B57CF719B3865A263FDE68B73691304CB9A3147E4624E5D300B0F; all recorded ELF LOAD segment alignments meet 16 KiB for the engine and both native dependencies. Native source tree fba35f39261e54edb1f806db0eae9559187be717. Full Android package/runtime/physical-device acceptance is separate.
- Verified Gradle 8.12 distribution SHA256 7ebdac923867a3cec0098302416d1e3c6c0c729fc4e2e05c10637a8af33a76c5. Dependency graph preflight passed. Locked bindgen dependencies match the 80 registry packages from the engine lock; real UniFFI generation passed. Staged generated Kotlin and three verified ARM64 library files are receipts, not a release.
- Isolated Android candidate: fixed temporary application ID; native-only engine required; backup disabled; gallery publishing blocked; actual native output existence checked. Smoke uses a fresh named project, exact fixture, save/close/reopen, actual decoded preview and nonempty private export. A host-side runner validates ownership of the newly created emulator, exact APK and fixture, real process and output, without global log clearing, deleting past evidence, or modifying production data.
- Verified original and all 20 derived brand resources; corrected 11 launcher resource manifest paths. Three script suites passed (5 brand-check + 5 brand-inventory + 3 upstream-stat tests). Strict source review still fails: latest inventory 756 candidate occurrences, 417 pending contexts and 388 unmatched (including stale entries); no broad exception granted. Full source brand approval and complete two-round review remain pending.
- Android package attempt 01 failed in preparation due to PowerShell reserved HOME variable collision; attempt 02 failed because the default Build Tools 34.0.0 was not installed. Verified existing Build Tools 35.0.0 and pinned it explicitly; retry 03 uses the same verified native bytes. The fresh emulator booted, x86_64 host with arm64-v8a compatibility; translated execution is not physical ARM64 acceptance.
- Current execution statuses at this checkpoint:
  - android-native-build-01: failed / compile (Android native build failed)
  - android-native-build-02: passed / complete
  - desktop-dynamic-backend-01: passed / complete
  - desktop-full-native-01: running / desktop-full-native
  - gradle-8.12-verified: passed / complete
  - android-gradle-preflight-01: passed / complete
  - android-bindgen-01: passed / complete
  - android-emulator-01: passed / booted
  - android-apk-01: failed / prepare (无法覆盖变量 HOME ，因为它是只读变量或常量。)
  - android-apk-02: failed / assemble-debug (Gradle assemble failed)
  - android-apk-03: running / assemble-debug

Main dev is unchanged and clean. Fixed merge parent unchanged, no unresolved conflict. No merge commit/push, formal signing, release, paid-model request or production credential operation. G2 native startup/edit/export, remaining G3 integration and full reviews, G3I identity and G4/G5/G6 acceptance cannot be marked passed on build evidence alone.

## Actual Android package, repeated native edit/export and desktop card repair (2026-11-26T00:35:26.427295+08:00)

- Android debug candidate attempt 03 succeeded using pinned installed Build Tools 35.0.0 and verified Gradle 8.12. File: D:\BK-CAT-sync-evidence-20261125\G2\android-apk-03\BK-CUT-SYNC-TEST-arm64.apk; bytes 55682116; SHA256 2978e5ca755449002fc6fc9ea5a1b59e170953716950f26efce2cd00ff0314ba. Temporary debug certificate only; applicationId com.beyondchenlin.bkcut.synctest; application backup disabled; release gate blocked. All five native libraries are ARM64, with >=16KiB ELF LOAD alignment; engine/C++/inference libraries exactly match native build receipts. APK archive and signature/alignment checks passed.
- Real emulator acceptance, owned AVD BKCutSync20261126 / emulator-5568, x86_64 with ARM64 translation. First install and cold launch succeeded. Original host runner attempted to decode an incomplete/not-yet-written proof and failed; retained that failure. Read-only continuation collected from the same original process without reinstalling, restarting or rewriting. Native evidence records exact input, one clip, save/close/reopen and valid 180x320 preview. Independent decoding passed: 720x1280, 2.0s, 60 frames, SHA256 28245a63abd6a8d8c3d9dcfab01b90e7ec19d972ca84d586b0446d9346f437b2. Candidate output retained privately, not published to the user's gallery.
- Repeated actual cold startup and full edit/export on the same isolated installed package, with corrected evidence readiness rule, passed. Second process generated a new project/evidence directory; verified the first preview/export hashes remained unchanged. Second output independently decoded to 60 frames over 2 seconds. This establishes the genuine-engine basic smoke path (T14a1/a2 for this isolated translated emulator); it is not G4 physical-device/full Android feature acceptance.
- Source inventory: exact current registry matches 756 candidate occurrences; approved compatibility occurrences 282; pending contexts 440; unmatched contexts 0. Frozen prior registry retained in evidence. Scoped reviews of exact resource/font/localization/effect/protocol identifiers and Android package/import syntax completed; other user-visible brand, identity, release workflow and technical contexts remain pending. Strict gate still fails by design. Neither scoped pass is the full two-round G3 review.
- Desktop full native suite (dynamic shared CPU backends, 497 tests) finished: 496 passed, 1 failed, 0 ignored. The existing test every_built_in_picture_package_ships_a_card found missing upstream concat.flash card. No assertions removed or weakened. New reusable host example bundle_missing_cards uses the production Card/Painter/WgpuCompositor and rejects software adapter, renders only missing IDs to fresh output, refuses overwrites. Actual catalogue identified 22 missing cards. All generated by the real hardware renderer and independently decoded at 360x360; admitted only these 22 JPEGs; all 107 pre-existing cards retained byte-for-byte. Evidence: desktop-missing-cards-01/result.json and admission.json.
- Desktop full retry 02: running / desktop-full-native; original failure remains recorded until the full rerun passes. After the verified Android runtime build, the only changes under src are 22 desktop card JPEGs and one host example, with no Android engine/shared runtime code changes. Android artifact provenance remains explicitly tied to its original tested tree.
- Main dev remains frozen and clean; fixed upstream merge parent unchanged; 0 unresolved conflicts. No commit of the merge, push, release, signing with production credentials, or paid model call. G3 full desktop/shared acceptance, source brand gate, two complete reviews, live model-provider checks, formal identity/migration and G4/G5/G6 remain pending.
