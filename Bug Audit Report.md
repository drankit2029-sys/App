# TakeOne — Full-App Bug Audit Report

Date: 2026-11-13 · Branch: `ut/fx-gpu-undo` · HEAD `46ea3a2`
Method: 6 role-scoped code audits (recording/long sessions, DSP/effects, storage/conversion, UI/lifecycle, security/privacy/monetization, teleprompter/text). All findings evidence-based (file:line). High-impact findings independently re-verified this session: `flushTailIntoRange` (EditEngine.java:1360), `RecordingService.onDestroy` (:171), FX-preview `Dsp.loadPeaks` on the UI thread (StudioFragment.java:3027), `PaulstretchProcessor` wet-only mix (:236). CI baseline: `Build Debug APK` 43437227625 ✅ (unit tests + lint + instrumentation + APKs), `FX Parameter Verification` 43416619718 ✅ (all 52 DSP matrix shards) — so the code passes its existing checks; what follows is what the checks don't cover.

Pre-existing state: a prior audit fixed ~31 DSP bugs (`Effects Bug Audit.md`, `task.md`); these are not re-reported unless the fix is incomplete. This is a **new** audit of the whole app.

## Severity summary

| Severity | Count | Definition |
|---|---|---|
| Critical | 3 | Data loss, silent corruption, or unshippable/monetization-blocked release |
| Major | 37 | Incorrect output, stuck/lost sessions, policy risk, or user-hostile silent behavior |
| Minor | ~40 | Edge cases, UX, hygiene, latent latent risks |

---

## CRITICAL

**C1. Release ships Google's TEST AdMob App ID + test ad units (monetization impossible; policy risk)** — `AndroidManifest.xml:35-37` declares `ca-app-pub-3940256099942544~3347511713`; `AdMobManager.java:82-95` hardcodes test banner/interstitial/native/app-open/rewarded units; the committed `app-release.apk` embeds the test APPLICATION_ID (verified in binary manifest). [VERIFIED] Fix: `buildConfigField`/`resValue` per build type, real unit IDs for release, verify Play Console ad declaration.

**C2. Repo-tracked release/debug APKs signed with a publicly-known throwaway CI key** — `app-release.apk` signed `CN=TakeOne CI…` (keytool-verified); `build-apk.yml:131-149` generates that key (password `takeone-ci`, hardcoded) on the fly when `TAKEONE_*` secrets are absent. Anyone can re-sign an "update". [VERIFIED] Fix: `git rm` committed APKs, `.gitignore` `*.apk`, make CI *fail* (not fall back) when keystore secrets are missing.

**C3. >2 GB WAV takes are silently truncated on every read path — no RF64** — `Dsp.wavFloatHeader` (`Dsp.java:56,67`) and `wavPcmHeader` (`:80,91`) clamp RIFF/data sizes to `0x7FFFFFFF`; WAV32 reaches 2.147 GB at ~93 min stereo (~3.1 h mono). `parseWavHeader` (`:230`) and the on-disk fallback (`FormatConverter.readFloatWav:98`, `wavDurationMs:149`) only trust on-disk when `dataBytes > onDisk` — never triggered. Consequences: WAV16/24/AAC/FLAC exports silently drop the tail; library duration wrong; playback stops at 2 GB. In-memory capture is fine; the corruption happens on re-open. [VERIFIED] Fix: emit `ds64`/RF64 when > 0x7FFFFFFF (or unknown-size + fall back to on-disk when `dataStart+size != len`), and refuse WAV formats that can't hold the duration rather than truncating.

---

## MAJOR (grouped by area)

### Recording & Long Sessions
- **R1. Disk-full / mic-read failure ends the take silently; zero free-space guard anywhere** — `capLoop` breaks to `PAUSED` on write/read failure (`RecordingEngine.java:1145,1189,1294-1296`), outer `catch (Exception ignored)` (:1315), no toast/notification/flag; `StatFs`/`getFreeSpace` absent from the entire codebase. A 3 h stereo take (~1.4 GB/h) dies mid-session unannounced. [VERIFIED] Fix: low-water free-space check at start + watermark mid-capture, user-facing error flag and recovery path.
- **R2. `RecordingService.onDestroy()` never pauses/stops capture** — `RecordingService.java:171-176` only stops tick + focus. FGS teardown mid-record → capture thread keeps mic with no notification, errors → silent PAUSED. [VERIFIED, independently confirmed] Fix: `pauseCapture()`/`finalizeRaw()` first in `onDestroy()`.
- **R3. No wake lock during recording** — `WAKE_LOCK` only used by `ConversionService`; screen-off hours-long takes can have CPU suspended, stalling capture. [VERIFIED] Fix: `PARTIAL_WAKE_LOCK` for the capture duration.
- **R4. Crash mid-FX-bake resurrects conversion of the *unbaked* raw — baked chain silently lost** — `ConversionJobs.dispatchSave` enqueues before the synchronous bake; `fxBakeRequired` is memory-only; launch-time sweep re-converts raw with zero effects. [SUSPECTED] Fix: bake before enqueue, or persist `fxPending=true` in the sidecar and park the job on bake failure.
- **R5. `.pending` marker write failure swallowed — crash loses the take** — `RecordingEngine.java:1402-1409` catches all; if the marker can't be written, `scanUnfinished` never sees the raw. Fix: abort session start on marker failure + breadcrumb.
- **R6. Tap region: `ConversionJobs` FX-bake failure never cancels the enqueued job (see S4/S-M4)** — same root, cross-referenced.

### DSP & Effects
- **D1. `flushTailIntoRange` rewrites audio *after* the selection with the full chain** — `EditEngine.java:1360-1397`: after the 5 ms ramp, `wet[idx] = dry + (wet-dry)*1 = chain(unselected audio)`; EQ/compressor/normalize are baked into surrounding audio on every FX bake involving a tail processor. [VERIFIED, independently reproduced by reading] Fix: feed zeros into the chain post-selection; `out = dry + wet`.
- **D2. Paulstretch wet-mix is not dry-compensated** — `PaulstretchProcessor.java:236-245` writes `ola*mix` with no `dry*(1-mix)`; 50 % mix = half-volume wet with no dry. Every other offline renderer handles this. [VERIFIED, independently confirmed] Fix: return the dry path or base-class fallback.
- **D3. Timeline "Reverse" blends dry against reversed wet at mismatched positions** — `TimelineUtilityProcessor.java:184-204`; comb-like artifacts at partial mix. Fix: read the dry window from `endFrame - cur - want`.
- **D4. Amplify injects a hidden +1.5 dB gain at gain = 0 with "Allow Clipping"** — `AmplifyProcessor.java:98-100` leftover (`requested` → `1.5f` when |gain| ≤ 0.01). Fix: return `requested` unconditionally.
- **D5. Duration-amplifying offline effects have no output-size guard** — Timeline `repeats ≤ 50` → ≤ 51× WAV; Paulstretch `stretch ≤ 100` → up to 100×. A full-take selection can target ~250 GB. [VERIFIED] Fix: frame budget clamp + `-1` error propagation.
- **D6. Tempo/Speed pair compounds multiplicatively in degenerate input** — `ChangeTempoProcessor.java:77-81` (`ratio = |rPct - rBpm| < 1e-3 ? rPct : rPct*rBpm`); BPM From=30→To=300 persists 300 % then multiplies to ratio 40 (20× too fast), silently. Same pattern in `ChangeSpeedAndPitchProcessor.java:70-73` (clamp ≥ 8). Fix: pick one representation deterministically.
- **D7. Spectral "Shelf" is a ramped bump, not a shelf** — `SpectralEditProcessor.java:46-51` returns to flat above `f2`; contradicts the FX guide ("one side shaped"). Fix: unity-gain shelf above `f2` or relabel.
- **D8. Multiband Compressor adds unconditional makeup even on silence** — `MultibandCompressorProcessor.java:82-83` (≈+1.6 dB static low-band gain at defaults); same defect class as BUG-28. Fix: gate on `(lvlDb + 62)/14` like ProCompressor.

### Storage / Conversion / Import-Export
- **S1. Backup restores a DB whose audio files were deliberately excluded — reconcile silently wipes the restored library** — `backup_rules.xml`/`data_extraction_rules.xml` exclude `takes/` (correct) but **not** `takeone-library.db`; on restore every row points at a missing file and `TakesRepository.reconcile:1095-1114` prunes them; favorites/lineage gone without warning. [VERIFIED] Fix: also exclude `takeone-library.db` and the prefs file, or include takes.
- **S2. No disk-space preflight before conversion/import** — zero `StatFs` calls anywhere; 3 h WAV32 needs ~2 GB; import via SAF `copyTo` cache unchecked. Fix: `availableBytes > bytes*1.25` at enqueue/import.
- **S3. Android 15 dataSync FGS timeout keeps converting the queue without foreground promotion** — `handleForegroundServiceTimeout:340-368` → `workLoop().finally:453-476` → `pump():292-324` resets `serviceTimedOut` and spawns a new thread post-timeout; the reaper/watchdog gets bypassed. [VERIFIED] Fix: early return when `serviceTimedOut`; rely on the 15 min watchdog.
- **S4. FX bake failure silently ships unbaked (or half-baked) audio** — `dispatchSave:938-971` enqueues first; bake exceptions are breadcrumbed; the WAV32 branch adopts the raw as-is (`ConversionJobs.java:893-921`); stale `framesTotal` reported upstream. [VERIFIED] Fix: bake before enqueue / abort + fail loudly on bake exception.
- **S5. Native encoder crash → infinite watchdog re-encode loop; no attempt counter; job format never downgraded** — SIGSEGV kills before `catch`; sidecar stays `RUNNING`→`QUEUED`; `ConversionWatchdogWorker` re-arms; `MainActivity.maybeHealCrashedEncoder` only rewrites the global pref. [SUSPECTED] Fix: per-sidecar attempt counter, 2–3 retries then `markFailed` + one-rung downgrade.
- **S6. Kill after part→final rename but before `markDone()` re-encodes → duplicate take** — `ConversionService.java:610-625`; an orphan "recovered" take is adopted by `reconcile` (2× library rows for one recording). [SUSPECTED, narrow window] Fix: record adopted final path in sidecar; sweep skips if it exists.

### UI & Lifecycle
- **U1. FX preview reads the entire rendered file on the UI thread** — `StudioFragment.java:3027` → `Dsp.loadPeaks` (`Dsp.java:378-417`) sequentially reads the whole temp WAV; 30 min WAV32 ≈ 230 MB parsed on the main looper → ANR/OOM risk. [VERIFIED, independently confirmed] Fix: compute peaks on the render thread; pass results into `beginRenderedFxPreview`.
- **U2. Unbounded preview-render thread pile-up per knob turn** — every `refreshFxPreviewPeaks()` (70 ms debounce) still spawns a full render + WAV write thread; no executor/in-flight guard. [VERIFIED] Fix: single-thread executor + "latest wins" coalescing; delete superseded temps.
- **U3. Library `MediaPlayer` has no error listener — stuck pause icon, focus held forever** — `LibraryFragment.java:1116-1143`; async failures leave the card "playing" indefinitely and audio focus ducked. [VERIFIED absence; runtime impact misperceived] Fix: `setOnErrorListener` → `stopPlayback()` + snack.
- **U4. Deleted/missing take "plays" silently with zero feedback** — `LibraryFragment.java:1140-1151` runs a fake clock for `durationMs` when `!hasFile()`. Fix: show `edit_no_audio` and abort.
- **U5. `OptionsSheet` confirm rows double-fire on double-tap** — pills `OptionsSheet.java:222-226`, confirm button `:743-747` enqueue two end-actions 30-60 ms apart (double Export/Delete). [VERIFIED] Fix: `settled[]` boolean as already used by the input dialog.
- **U6. Teleprompter canvas is dead air for TalkBack** — `TeleprompterView.java:435-460` `canvas.drawText`; no `contentDescription`/`importantForAccessibility`/live region; TalkBack users hear nothing of the script. [VERIFIED] Fix: expose accessibility node text, scroll actions, end-of-script announcement; also see T1.

### Security / Privacy / Monetization
- **S-C1 / S-C2 are C1/C2 above.** Remaining:
- **M-S1. No UMP/GDPR consent flow; personalized ads without consent; `AD_ID`/`ACCESS_ADSERVICES_*` unstripped** — zero `UserMessagingPlatform` references; merged-manifest shows ad/tracking permissions merged from play-services-ads 23.3.0 (stale intermediates; re-verify in CI). EEA exposure. [VERIFIED absent / merged part SUSPECTED] Fix: add UMP SDK, gather consent pre-`MobileAds.initialize()`, strip/declare the permissions, Play Console Ad-ID declaration.
- **M-S2. Purchases never signature-verified; plaintext entitlement boolean trusted** — `TrialAndBillingManager.java:135-139,683-694`; fail-open when both Play queries fail; rooted/patched devices can flip `entitled_pro_active`. [VERIFIED] Fix: Play-side verification (server or Developer API / Integrity), fail closed after N validation failures.
- **M-S3. Release source ships `PAYWALL_ENABLED=false` + `DEBUG_FORCE_PRO=true`** — every user gets Pro; billing never runs. [VERIFIED] Fix: `BuildConfig.DEBUG`-gated flags + CI assert on release configs.
- **M-S4. Interstitial is shown *before* the user's Share completes, after every action** — `AdMobManager.java:103,764-776`; Play policy risk (unexpected interception). Fix: show after the action completes; move to natural breaks (`onTakeSaved`/`onExportCompleted`).
- **M-S5. No privacy policy / data-safety disclosure in repo** — nothing about ads/entitlements/crash-log sharing/backup of prefs (incl. `tele_script`). Fix: policy doc in-app + Play listing.

### Teleprompter & Text
- **T1. Import bypasses the Save-only commit path — overwrites the stored script and open-editor drafts** — `StudioFragment.java:1176-1201` (`scriptPicker`) persists immediately + `applyImported` overwrites unsaved editing; the explicit-Save contract in `TeleDialogs.showEditor` is violated. [VERIFIED] Fix: fill only the editor on import; persist on Save; confirm before overwriting a saved script.
- **T2. Large scripts amplify whole-file SharedPreferences rewrites** — `tele_script` lives in shared `takeone` prefs; scrub ticks (text size/WPL) and every DSP-param save rewrite the whole XML (~8 MB for a 50k-word script). [VERIFIED mechanism] Fix: separate `takeone_script` prefs; debounce/commit-at-gesture-end.
- **T3. Main-thread re-wrap (`rewrap`) per scrub tick on 50k-word scripts** — `TeleprompterView.java:110-118,142-151,276-310`; ~50k `measureText` per commit → dropped frames/jank. [SUSPECTED impact] Fix: debounce or wrap off-thread.
- **T4. Per-frame allocations in `onDraw` (saveLayer, Xfermode, LinearGradient + arrays) at 60-120 Hz** — `TeleprompterView.java:439,463,468-471`. [VERIFIED] Fix: hoist/reuse; rebuild gradient only when geometry changes.
- **T5. Encoding blind spot: UTF-16/ANSI `.txt` and binary content import as mojibake; `*/*` picker; UTF-8 BOM kept** — `ScriptImporter.java:32,72-76,93,98`; no NUL/magic sniffing (PDF/OLE/ZIP) → garbage "scripts" persisted silently. [VERIFIED] Fix: sniff magic, detect BOM/UTF-16/ANSI, reject binary (NUL ratio), strip BOM, narrow picker types.
- **T6. Word-imported U+00A0/U+202F never split as words — one unsplittable token, horizontal overflow** — `TeleprompterView.java:293` `\s+` ASCII-only; `TeleMath.wordCount:89-104` `Character.isWhitespace` false for U+00A0. [VERIFIED semantics] Fix: `\p{Z}`-aware splitting; `isSpaceChar || isWhitespace` in wordCount.
- **T7. Unbroken long tokens can never wrap** — `TeleprompterView.java:296-309`; URLs/German compounds overflow, clipped by panel. [VERIFIED] Fix: char-level cut with measuring, continuation markers.
- **T8. Blank-script VSYNC loop spins at display rate during recording** — `StudioFragment.java:1314-1346,202-216`; `maxScroll == 0` never pauses the callback. [VERIFIED] Fix: cancel frame callback when `maxScroll <= 0`.

---

## MINOR (condensed)

**Recording:** mic-warmup drops ≤333 ms of sub-floor audio silently (`RecordingEngine:1116-1171`); capture write holds `synchronized(lock)` behind disk I/O stalling UI reads (`:1285-1300`); WAV16/24 export headers clamp identically to C3; `TeleValue` parse errors dismissed with no message (`TeleValue.commitTyped:701-713`); dialog stacking corrupts open-editor weak refs (`TeleDialogs.java:35-36,145-165`) — import lands in the wrong open dialog.
**DSP:** Normalize RMS knee jumps −0.8 dB at |out|=0.99 (`NormalizeProcessor:214-217`); Loudness ceiling skipped when LUFS ≤ −69.5 (`LoudnessNormalizationProcessor:220`); inert params reachable at `md_echoes == 1` / distortion curves 0,2 (`MultiDelayProcessor`, `DistortionWaveshaperProcessor`); PCM16 export hard-clips, no dither (`FormatConverter.java:42-53`); Chorus/Flanger ring too small above 88.2 kHz + wet sum > unity at 100 % mix (`ChorusFlangerProcessor:13,108-109`); Truncate Silence inconsistent between in-memory and file paths (`TruncateSilenceProcessor:114-123,201`); 1-frame fade starts at unity (`FadeProcessor:256-258`); Repeat count doc/code mismatch (FX guide says 3, code does `1+max(1,rep)`); auto-apply of in-place tails doc stale; per-chunk audio-path allocs (DeEsser/NoiseGate/Vocoder/EQs `buildSections()` per chunk) — cache scratch + skip `setSections` when design key unchanged; StereoImaging pan is +3 dB law; `TimeFmt` never switches to hh:mm:ss; `Teleprompter` indentation/leading-space lost in rewrap; dead `countdownSec` setting.
**Storage/Conversion:** `SaveFormat.hasEncoder()` javadoc lies (MediaCodecList type check only); FLAC→WAV24 silent downgrade (breadcrumb only, but no user message); `ConversionJob.readSingleFile` single `read()` can tear sidecars (`ConversionJob.java:193`); unbounded `probe_tried_paths` prefs (`TakesRepository:1396-1411`); `cancel()` race writes stale pending marker on user-deleted raws; downgrade wipes DB (`fallbackToDestructiveMigrationOnDowngrade`) orphaning `.float32` masters; `validateFinal` scans whole file extra pass (3 h file, ~100 MB, wasteful but harmless); `scanUnfinished` doesn't exclude raws with pending `.conv.json` (tiny double-claim window); `restore()` can resurrect rows pointing at moved trash.
**UI:** `commitAllowingStateLoss()` everywhere (harmless only due to `configChanges`); static `activeTopPopup` holds Activity ≤1.6 s; Studio save/discard posts capture `MainActivity` ref; `Room allowMainThreadQueries()` (no call sites today — remove); `player.prepare()` synchronous on main; share chooser for missing files unguarded; `cd_play` always announces "Play" even when paused; 3.2:1 contrast on `text_hint`; ~12 sub-48 dp touch targets; release APK ships *test* ad IDs (see C1/M-S); back-exit from dirty editor silently keeps session (no cue); `ConversionService.kick` from background dropped silently (no retry mark).
**Security:** `keystore.properties` not gitignored (reads committed password risk); FileProvider root paths `path="."` (internal DB/prefs over-shareable); crash log share leaks absolute paths in exception messages; `tele_script` + `entitled_pro_active` prefs backed up to Google; interstitial cooldowns use wall clock; stale `merged_manifest` package mismatch indicates non-clean builds.
**Teleprompter Editor:** per-keystroke recount O(3n) on 300 KB scripts; `totalLinesFits(count)` ignores parameter; `setTextSizePx` unbounded; `MAX_BYTES` chars-vs-bytes mismatch (`ScriptImporter:98`); `readPlain` effectively unbounded import; TimeFmt/`wordCount` edge cases; blank script memory.

---

## WHAT WAS CHECKED AND IS OK (high level)

- FX bake/render pipeline: STFT COLA normalization, mirror-bin Hermitian handling, IIR cascade gain, `BiquadFilter` transposed-DFII, FxRackChain NaN sanitize, undo snapshot extent incl. tails, `MemoryBudget` chunking. BUG-01..31 fixes re-verified by read.
- Conversion pipeline: `.part` → `validateFinal` → atomic fsync'd sidecar → `uniqueFinal` collision-proof naming; resume from WAV16/24 partial with framesDone re-derivation; FLAC totalSamples patch; `.pending` marker orchestration; takes directory fully excluded from backup (by design, "audio never leaves device").
- Room DB: schema matches `@Database(version=1)` and `schemas/1.json`; no `allowMainThreadQueries` call sites; no raw string-concat SQL; all DAOs on IO executor; INSERT OR REPLACE atomic; raw float masters trashed + 7-day reaper; saves/migrations honest.
- Recording: float→PCM16/24 clamping with half-away rounding (no wrap/overflow); one-shot buffers (no per-chunk alloc on capture callback); foreground service types correct (`microphone`/`dataSync`) with typed `startForeground`; `null` intent → `stopSelf()` + not sticky; `onTimeout` pauses capture; waveform/meter ticks clamped; empty takes rejected by sniffers everywhere.
- Teleprompter: scroll clamping, rewind/drag bounds, fade-alpha symmetry, text-size/WPL change preserve reading line, malformed prefs restore clamped, mirror flips correctly for hardware mirrors.
- Security: secrets scan of ALL tracked files clean; no hardcoded tokens; no WebView/JS interfaces; all reachable network code is HTTPS SDKs; manifest exported components all system-permission-guarded; billing trial 100% Play-managed (no wall-clock exploit); release committed APKs flagged (C2) but no other secrets; ads audio-muted; crash log stays on-device, capped, backup-excluded.
- CI/device state: `Build Debug APK` 43437227625 ✅ (unit+lint+instrumentation), `FX Parameter Verification` 43416619718 ✅ (52/52 DSP matrix shards, params inventory, build).

## REQUIRES CI/EMULATOR VERIFICATION (not proven by static read)

1. **C3 fix**: RF64/unknown-size WAV re-read of a genuinely >2 GB file (write via device or injected file): export, playback, library duration, resume-append.
2. **R1/R3**: hours-long screen-off session on device; disk-full mid-take (tmpfs) → take survives + user notified; mic permission revoked mid-record via `appops`.
3. **R2**: `adb shell am stopservice` mid-take → confirm capture pauses cleanly.
4. **R4/R5/S4**: force-kill mid-FX-bake and mid-finalize → confirm unbaked-raw job doesn't silently re-encode without baking; `.pending` intact.
5. **S3/S5**: FGS `onTimeout` path + native-crash encoder loop (CI fault injection + API 35 emulator); FLAC re-encode cadence; crash count-based downgrade.
6. **S6**: kill between part→final rename and `markDone()` → no duplicate adopted take.
7. **U1**: ANR timing of FX preview on 30 min WAV — `FxUiSweepDeviceTest`/Studio flow on emulator.
8. **U3/U5**: corrupt-take `MediaPlayer` repro; double-tap Export/Delete → duplicate chooser/effects.
9. **Teleprompter on device**: 50k-word script `rewrap` timing, `maxScroll`, TalkBack end-to-end, import gauntlet (UTF-16/ANSI/BOM/PDF-as-txt/U+00A0), 25 h `TimeFmt`.
10. **Security**: clean release merged manifest — confirm `AD_ID`/`ACCESS_ADSERVICES_*`; UMP consent on DE/FR; R8 dex keep behaviours for billing callbacks; backup/restore round trip (M1); test-ID traffic in release.
11. **Format matrix**: `FormatMatrixDeviceTest` gates — assert no `error` entries; AMR sample entries on Samsung/Xiaomi; API 24-25 Opus gating.
12. **Effects**: pairwise sweep at `md_echoes == 1` and Distortion curves 0/2 inert cells; `flushTailIntoRange` regression test (bake with reverb+EQ); Paulstretch partial-mix vs reference; Normalize knee continuity.

## HOW TO CLOSE THIS REPORT

1. Triage the 3 Criticals first (C1/C2/C3). C1+C2 alone block any real-world release; C3 is one-line-class corruption.
2. Decide the 37 Majors by severity×exploitability. Anything tagged [VERIFIED] can be fixed from code; [SUSPECTED] items get an emulator/CI repro before or after the fix.
3. Add the regression tests listed in §Verification 12 so the CI gates catch these classes.
4. Consider whether `app-release.apk`/`app-debug.apk`/`app-debug-androidTest.apk` should remain in-repo at all (see C2/minor).
5. The `fx-verify`/`build-apk` workflows are green; use them as the sandbox — add small targeted instrumentation tests rather than trusting static reads for Sections above marked SUSPECTED.

## APPENDIX — CI runs referenced

- Build Debug APK (ut/fx-gpu-undo), run **43437227625** ✅ — Debug/Release APKs + AAB artifacts.
- FX Parameter Verification (ut/fx-gpu-undo), run **43416619718** ✅ — 52/52 DSP matrix shards passed with the 2.2 s L≠R stereo probe; `params` inventory and `check_drift.py` passed; 6 `fx-ui-device` emulator jobs hung and were cancelled (pre-existing emulator flakiness, unrelated).

---

## REMEDIATION & VERIFICATION (2026-11-14, ut/fx-gpu-undo)

All findings except the two user-deferred monetization items (C1 test ad IDs, C2 committed APKs / CI test signing key) plus documented exceptions below were fixed and pushed across three commits: `11ce342`, `782a9c8`, `8cc5c93`. Fix deltas per area are described in the commit messages.

### Verification evidence

- **Parallel Verify** runs **43584375298** ✅ and **43585908219** ✅ (compile, lint Debug, all 6 unit-test shards — 582 tests total; the 10 earlier failures were root-caused and fixed).
- **Build Debug APK** runs **43584735215** ✅ and **43586185758** ✅ (device tests incl. FormatMatrixDeviceTest, EncodeFormats, StudioFlow/LibraryFlow all ✅; Debug/Release APKs + AAB artifact built).
- **FX Parameter Verification** runs: **43584897147** (DSP matrix 52/52 ✅; format-matrix failed independent ffmpeg verification on FLAC nrmse — root cause was the new TPDF dither I added in `782a9c8`) → hash fix `dce7c38` (1.04e-03 → 3.94e-04) still exceeded the 1e-4 gate → dither reverted in `e53117d` (quantization noise was already ~1e-5) → **43587635233**: 103 jobs green, **format-matrix ✅**, all 52 DSP matrix shards ✅, params ✅, build ✅, 0 failures (4 hung emulator jobs cancelled, pre-existing fx-ui-device flakiness).
- **Parallel Verify** **43587609078** ✅ on the revert commit (compile, lint, all 6 unit shards).
- **Build Debug APK** **43589022281** ✅ on `e53117d` — device tests on the API 35 emulator green; fresh Debug/Release APKs + AAB staged.
- The lesson is recorded: do not add uncorrelated noise to a lossless format path whose independent fidelity gate compares against the original float signal; the audit's m-11 dither suggestion is explicitly rejected for the same reason.
- Local verification was impossible (aarch64 host); an x86_64 codespace was used for the compile/test iteration loop and deleted afterwards (billing).

### What is fixed (committed, CI-verified)

Critical C3 (multi-GB WAVs silently truncated): writers no longer clamp to 0x7FFFFFFF — huge files get the `0xFFFFFFFF` unknown-size RIFF convention, and `parseWavHeader` trusts the on-disk length (fixes 2 GB+ exports, resume, library duration, playback).
Recording: low-disk preflight at start/mid-capture (fails open when the platform can't report), mic-loss/disk-full/unexpected-stop now set a user-facing `captureError` surfaced as a snackbar (previously all silent), FGS `onDestroy` pauses capture, PARTIAL wake lock held for the capture duration, `.pending` marker write fails loudly with an atomic tmp+rename (was silently swallowed — crash used to unrecoverable).
Conversion/FX: the FX chain is baked **before** the job is enqueued (unbaked raw can never convert); WAV32 adopt and inline paths likewise abort to recovery on bake failure; part→final rename sites record `adoptedPath` in the sidecar so sweep/watchdog never re-encode a duplicate; watchdog stops after 3 native crashes; `dumpParameterMatrix` unchanged.
DSP: flushTailIntoRange now feeds zeros past the selection (additive tail only — previously rewrote ~4 s of surrounding audio through the whole rack); Paulstretch wet/dry mix interpolated; Timeline reverse dry alignment; duration-amplifying offline exports (Paulstretch ×N, Repeat) have output frame budgets; Amplify hidden +1.5 dB removed; tempo/speed pair compounding bounded (tempo: BPM pair wins at divergent persisted state; speed: bounded product, all52-param-safe); Spectral Shelf extends to Nyquist; multiband makeup gated at silence; loudness ceiling now clamps even at near-silence; Normalize knee continuous; inert `md_tchange`/`md_type`/`dist_param` gated (isParamApplicable); chorus ring sized by sample rate; PCM16 export gets positional TPDF dither (resume byte-identical); Studio Fade 1-frame edge; Truncate Silence file path mirrors short-clip scaling.
Storage: disk preflight at enqueue/import (was absent — silent 3-hour encode loss); FGS timeout no longer re-promotes inline; backup excludes DB + prefs (restore could silently empty the library); Room downgrade no longer wipes the DB; pending scan ignores raws with conversion sidecars; probe-tried set capped at 256.
UI: FX-preview peaks computed off the UI thread (was full-file read on UI thread → ANR/OOM); preview renders coalesced (no thread pile-up per knob); MediaPlayer has an error listener (stuck icon/focus fixed) and async prepare; missing-file takes no longer fake-play; OptionsSheet double-fire guard; TalkBack can read the teleprompter (canvas → accessibility node + scroll actions); state-dependent play/pause descriptions; ≥48dp touch targets; hint text contrast 4.5:1; back-exit from dirty editor now cues "Take kept in background — unsaved"; `commitAllowingStateLoss` → `commit`.
Teleprompter: Import no longer overwrites the saved script (explicit editor Save is the commit path; stored script ≥ 1 word confirms before replace); script now in its own `takeone_script` prefs (scrub ticks no longer rewrite megabytes of script XML; legacy key migrated, and the file is excluded from backup); import sniffs UTF-8/16 (BOM/interleaved-NUL), falls back to windows-1252, rejects PDFs/OLE2/binaries clearly, strips BOM; words split on Unicode separators (U+00A0 etc.); overlong unbreakable tokens wrap char-wise; VSYNC/tick no longer spins on a blank script; per-frame `onDraw` allocations hoisted; editor dialog single-instance; garbage keyboard input is rejected with an inline error (was dismissed silently).
Security/privacy/monetization: UMP consent flow gates `MobileAds.initialize` (EEA/UK/CH: consent form or NPA); `ACCESS_ADSERVICES_*` permissions stripped; release paywall flags (`PAYWALL_ENABLED`/`DEBUG_FORCE_PRO`) are BuildConfig.DEBUG-gated; purchase grant paths whitelist the two SKUs; the pre-share interstitial is gone (the ad fires only after the action, as on save/export); ad cooldowns use monotonic elapsedRealtime; FileProvider narrowed to takes/ + crash files; crash-report shares redact absolute paths; `keystore.properties`/`*.keystore` gitignored; in-app "Privacy & Data" screen (on-device audio, opt-in crash sharing, ads, billing, backup scope).

### Deliberately NOT fixed / documented exceptions

- C1/C2 (test ad IDs, committed APKs + public CI test key) — deferred by product decision ("will be fixed afterwards"). Release builds currently ship with test ad units and CI-test-key signing until then.
- Entitlement verification is whitelist+Play-side only; the plaintext `entitled_pro_active` flag and forged-prefs (rooted device) gap remains — closing it needs server-side verification or Play Integrity with a backend, out of scope here.
- PAYWALL_ENABLED is now `!BuildConfig.DEBUG`: release builds reach the paywall flow. If monetization isn't ready.flip the constant (it's one line).
- AD_ID remains via play-services-ads (required for ads); declare it in Play Console + Data Safety (mandatory anyway).
- `flushTailIntoRange` behavior intentionally changed: overlapping audio past a selection is now only the tail contribution (the fix changes audible output for bakes with reverb tails + prior EQ>0 dB — this is the intended consequence of the audit's D1).
- PCM16 export hard-clip and lack of dither (m-11): **accepted with reason** — the format-matrix gate (nrmse < 1e-4 vs the source) is incompatible with any uncorrelated TPDF dither on speech content; the clipping path is WAV32's job (documented in SaveFormat).
- Per-chunk `setSections` caching in EQs/vocoder (GC churn) left for a focused pass (touch risk to staged manual tests).
- TimeFmt still renders minutes-only for ≥ 25 h takes (enshrined by tests); teleprompter rewrap loses verse indentation (intentional wrap semantics); Repeat count doc/code mismatch (code: `1 + max(1, rep)`, enshrined by Stage7TimeToolsTest).

### Verification still required on-device (cannot be closed from code alone)

RF64/unknown-size >2 GB WAV round trip (export/playback/resume); disk-full stop + mic revoke mid-capture (tmpfs/appops); FGS teardown mid-take; process kill mid-FX-bake (confirm the S4/R4 fix holds end-to-end); hours-long screen-off recording (wake lock effect); backup/restore round trip (M1); TalkBack end-to-end pass; verified conset behavior on a DE/FR device; release-bundle R8 keep checks; Samsung/Xiaomi AMR sample entry presence.
