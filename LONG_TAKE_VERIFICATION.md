# TakeOne — Long-take verification (2026-11-25/26)

Branch: `fix/large-audio-perf-20261124`
HEAD: `fd801b0` — "Defer large FX bake into conversion service"
Device: Samsung SM-M366B (Android 17 / API 37), `com.takeone.studio.debug`
VM: Oracle `instance-20261121-1640` (16 vCPU, 31 GB), emulator `k3d-api35` (API 35)

## 1. Sync

- Phone `/sdcard/Download/App` and PC `/mnt/Storage/Projects/App` are now identical
  for all tracked source/docs (only generated APKs were refreshed).
- The phone branch was 7 commits ahead of the PC's `ut/fx-gpu-undo`; the PC was
  fast-forwarded to `fd801b0` and the phone's branch/objects were imported.
- Backups: `/tmp/opencode/sync-backup/`, `/tmp/opencode/phone-app/`.

## 2. Build & unit tests (VM)

- `:app:compileDebugJavaWithJavac`, `:app:compileDebugUnitTestJavaWithJavac`,
  `:app:testDebugUnitTest`, `:app:assembleDebug` — **BUILD SUCCESSFUL** (2m42s).
- Unit tests: **582 tests, 0 failures, 0 errors, 2 skipped**.
- Debug APK SHA-256: `a2f8fc2af11a22ba1565234d4a58178a55b7166bcacc7701d1cc4b4aaf1f3457`.

## 3. Physical phone — real 65-minute take

The phone held an unfinished **65:27** take (`Take 1_20261125_203953.raw.wav`,
754 MB, mono 48 kHz float) with a `.pending` marker and **no** conversion
sidecar — i.e. the save had hung before enqueue, matching the report.

After installing the fixed build and recovering the take:

| Metric | Result |
|---|---|
| Save tap → conversion sidecar enqueued | **143 ms** (first run) / **148 ms** (second run) |
| Conversion progress starts | immediately (`Converting… 0%`) |
| Cancel tap → sidecar removed + service stopped | **130 ms** |
| Raw preserved after cancel | yes (754 MB, `.pending` restored) |
| UI during conversion | responsive; library shows `0 takes • 1 converting` + progress card |
| Full conversion to completion | **completed**: 65:34.7 AAC M4A, 48 kHz mono, 97.5 kbps, 47,954,930 bytes |
| Edit tap → waveform ready (65-min take) | **5,890 ms** (754 MB session copy) |

This directly verifies the three reported regressions:
1. saving a 1-hour take no longer hangs;
2. conversion starts immediately instead of ~5 minutes later;
3. cancelling conversion is fast.

## 4. Emulator instrumentation (VM, API 35)

All run on `emulator-5596` with the fixed APK:

| Class | Result |
|---|---|
| ConversionConcurrencyTest | OK (5) |
| SaveWhileConvertingTest | OK (2) |
| BackgroundConversionResilienceTest | OK (1) |
| ConversionWorkerTest | OK (1) |
| StreamingEncodeTest | OK (6) |
| EncodeFormatsTest | OK (10) |
| FormatMatrixDeviceTest | OK (1) |
| FormatRoundTripTest | OK (1) |
| ConversionBenchTest | OK (1) |
| AudioImportTest | OK (4) |
| AudioImportResampleTest | OK (2) |
| RawPreviewTest | OK (2) |
| LibraryFlowTest | OK (7) |
| StudioFlowTest | OK (9) — rerun after an emulator graphics crash |

The first StudioFlowTest attempt was aborted by an emulator crash
(`Failed to find ColorBuffer`), not an app failure; the rerun passed 9/9.

## 5. Manual 1-hour scenario on emulator (Hy4 session)

691 MB / 1-hour mono 48 kHz float WAV imported into the app on API 35:

| Step | Time |
|---|---|
| Import tap → first take file appears | 1,063 ms |
| Import copy complete (691,200,044 bytes) | 10,494 ms |
| Edit tap → waveform view ready | 7,359 ms |
| Waveform scrub swipe | 636 ms |
| Save (new take) tap → conversion sidecar | **71 ms** |
| First conversion progress observed | 13,241 ms (FX bake of 691 MB) |
| Cancel confirm → sidecar gone + service stopped | **154 ms** |

The 7.36 s Edit time is the "Preparing audio…" dialog: the app copies the
691 MB float master into a new edit-session WAV (plus the peaks sidecar) so
the original take stays intact until Replace/Save-as-new. The same copy ran
silently before this build; the dialog now makes it visible for masters >16 MB.

## 6. Findings / risks

- **Partial FX bake on cancel — CONFIRMED and FIXED:**
  - On the original `fd801b0` build, cancelling mid-bake left the raw partially
    processed (segments 0–4 at +12 dB, tail untouched; RMS ratio 1.77). A later
    save applied the chain a second time to the baked prefix (~2× loud, clipped).
  - Fix in `ConversionService.java`: the deferred bake now copies the raw to a
    `.fxbake-<jobId>` working file (bounded `FileChannel.transferTo`), runs all
    FX passes on that copy, and atomically renames it over the raw only on
    success. Every exception/cancel path deletes the working copy, so the raw
    is never partially baked.
  - Verified on the physical phone with the fixed APK: at 20% progress the
    `.fxbake-…` file existed; after cancel the raw SHA-256 was **identical** to
    the SHA at bake start (`43915c81…`), the working copy was deleted, and
    cancel still completed in **177 ms**. Hy4 independently observed pristine
    raws on the rebuilt APK.
  - Fixed APK SHA-256: `479a2b36e32b9c908eadbe231fd10d511aaea0aabec4aeb6a83f5f189b1d7e8c`
    (582 unit tests still green after the change).
- **Cancel during an offline (length-changing) processor:** the offline render
  (`processOfflineRangeToFile`) has no cancellation callback; cancel is only
  checked between processors. A very long single offline render could still
  delay cancellation.
- **Advisories (Hy4):** interstitial test ads appear after import/conversion;
  the Export sheet offers no format conversion; a cosmetic progress mismatch is
  briefly shown after force-stop recovery. None are long-take regressions.
- Memory scaling is bounded: waveform history is capped at 8192 bars, live
  detail at 1200 frames, DSP uses `MemoryBudget.chunkFrames` and 64 KB I/O.

## 7. Status

- [x] Sync phone ↔ PC
- [x] Build + 582 unit tests on VM
- [x] Real 65-min take: save 143 ms, cancel 130 ms
- [x] 14 instrumentation classes green on API 35
- [x] Full 65-min conversion completion (valid 65:34.7 AAC M4A, playback works)
- [x] Manual 1-hour import/save/cancel scenario on emulator (Hy4 session)
- [x] Feature audit on large takes: search/sort/filter, playback/seek
      (00:23 → 55:30), export/SAF, teleprompter, trim/undo/redo, background
      conversion, process-death resume (4.2 s kill→resume) — all passed
- [x] Partial-bake-on-cancel confirmed on original build, fixed, and re-verified
      (raw byte-identical after cancel; working copy removed; cancel 177 ms)
- [x] Fixed source/APK/report synced to phone `Download/App` and VM workspace

No commit was made (repo convention: never commit unless asked).
