# TakeOne Pro — Feature Set & Paywall Implementation Guide

- **Target Codebase:** `com.takeone.studio` (Java, Android, Room `2.6.1`, 32-bit IEEE float master pipeline)  
- **Reference Folder:** [TakeOne FX Recheck 2026-11-28](https://drive.google.com/drive/folders/1WWFnpJTn2OchOK7BdkHE05yp9kmy5DPK)  
- **Goal:** Convert TakeOne from an ad-only app giving away 52 DSP effects \+ lossless 32-bit float workflows into a sustainable freemium studio app with high-converting Pro features and an ethical **"Audition-Before-Buy"** paywall.

---

## 1\. Free vs. Pro Feature Matrix & Monetization Strategy

### Core Principle: Never Gate Basic Capture — Gate Mastering, Restoration & Time-Savers

Users should be able to record, play back, trim, and experience TakeOne's audio quality immediately without hitting a wall. Gate the workflows that save creators hours or deliver broadcast/client-ready masters.

| Capability | Free (Ad-Supported) | TakeOne Pro |
| :---- | :---- | :---- |
| **Ads** | Library native/banner \+ post-save/export interstitials | **Zero ads** everywhere |
| **Recording & Capture** | Unlimited length, `M4A` & `WAV 16-bit`, Memo/Podcast/Music presets | \+ `WAV 24-bit`, `WAV 32-bit float`, `FLAC`, `OPUS` |
| **Editing** | Basic **Trim** (Delete / Keep selection), Undo/Redo | \+ **Punch-in Replace**, **Select & Replace**, **Markers & Chapters**, **2-Track Music Bed** |
| **DSP Effects Rack (52 FX)** | Full live **Audition (Play)** on all 52 FX; free **Apply** on 5 core FX (`Low-Cut`, `Noise Suppression`, `Normalize`, `Bass & Treble`, `Fade`) \+ 1 built-in preset (`Voice Polish`) | **Apply** all 52 FX (Parametric/Graphic/Filter-Curve EQ, Multiband Comp, Spectral Restoration, De-Hum, Click/Clip Fix, WSOLA Time/Pitch, Vocoder, etc.) \+ **Custom Saved FX Chains** \+ **A/B Compare** |
| **Mastering** | Preview only | **1-Tap Mastering Targets** (YouTube `-14 LUFS`, Podcast `-16 LUFS`, ACX Audiobook) \+ Compliance Report |
| **Hardware & Visuals** | Standard waveform, dB meter, Teleprompter (plain text) | **Live Headphone Monitoring**, **Input Gain Trim**, **USB/BT Mic Picker**, **Spectrogram View**, **Plotted FFT Spectrum**, `.docx` Teleprompter Import |
| **Library & Export** | Flat list, Favorites, single Share/Export | **Project Folders**, **Batch Apply FX & Export**, **YouTube/Podcast Chapter Export** |

### SKU Structure (Google Play Billing v7)

Keep the existing SKU IDs in `TrialAndBillingManager.java` and add an **Annual** tier (typically 60%+ of revenue in creator audio apps):

- `takeone_pro_monthly` — Monthly subscription (no trial, low commitment)  
- `takeone_pro_annual` — Annual subscription with **7-day free trial** (default highlighted plan, \~40–50% savings vs. monthly)  
- `takeone_pro_lifetime` — One-time in-app purchase (`BillingClient.ProductType.INAPP`) for users who hate subscriptions

### High-Converting Paywall UX: "Audition-Before-Buy"

Do **not** lock `btnDspFx` or hide the 52 effects behind padlocks on tap. Instead:

1. Let free users open the FX Rack, add any of the 52 effects, load any Mastering target, and tap **Play** to **hear their own voice transformed in real time** (using `A/B Bypass` to compare Dry vs. Wet).  
2. Show a subtle `PRO` badge on Pro effects/presets/formats.  
3. Trigger `TrialAndBillingManager.requireProOrShowPaywall(...)` **only at commitment moments**:  
   - Tapping **Apply** in the FX Rack when any Pro effect or Pro preset is enabled  
   - Selecting `WAV24`, `WAV32`, `FLAC`, or `OPUS` in Recording Settings / Export  
   - Tapping **Apply Mastering**, **Save Custom Preset**, **Add Music Bed**, **Batch Export**, or **Enable Live Monitoring**

---

## 2\. Paywall & Google Play Billing Implementation Guide

### 2.1 Gradle Dependency (`app/build.gradle`)

Add Google Play Billing Client v7:

```
def billingVersion = '7.1.1'
implementation "com.android.billingclient:billing:$billingVersion"
```

### 2.2 Re-Enabling `TrialAndBillingManager.java`

Your codebase already has **12 `requireProOrShowPaywall` / `hasProAccess` call sites** in `StudioFragment.java`. Replace the no-op stub in `TrialAndBillingManager.java` with a real `BillingClient` manager:

1. **State & Entitlement Persistence (`SharedPreferences` `"takeone_billing"`):**  
   - `KEY_PRO_ACTIVE` (`boolean`)  
   - `KEY_PRO_SKU` (`String`: monthly / annual / lifetime)  
   - `KEY_LAST_VERIFIED_MS` (`long`): allow a 7-day offline grace period for active subscriptions so creators recording on flights/in studios without Wi-Fi never lose Pro mid-session; lifetime never expires.  
2. **Play Billing Flow:**  
   - Initialize `BillingClient.newBuilder(appCtx).setListener(purchasesUpdatedListener).enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()).build()`.  
   - Query both `ProductType.SUBS` (`takeone_pro_monthly`, `takeone_pro_annual`) and `ProductType.INAPP` (`takeone_pro_lifetime`) via `queryProductDetailsAsync`.  
   - On `onPurchasesUpdated`: verify `PurchaseState.PURCHASED`, call `acknowledgePurchase` if `!purchase.isAcknowledged()`, persist entitlement, notify `onEntitlementChanged` listeners, and call `AdMobManager.onProEntitlementChanged(true)`.  
   - On app launch (`MainActivity.onCreate`) and `onResume`: call `queryPurchasesAsync` for both `SUBS` and `INAPP` to restore purchases or revoke expired subscriptions.  
3. **Feature Classification Helper (`ProGate.java`):** Keep free vs. Pro rules centralized in one pure-Java class (easy to unit test in Robolectric):

```java
public final class ProGate {
    private static final Set<DspChain.EffectType> FREE_EFFECTS = EnumSet.of(
        DspChain.EffectType.LOW_CUT_HPF,
        DspChain.EffectType.NOISE_SUPPRESSION,
        DspChain.EffectType.NORMALIZE,
        DspChain.EffectType.BASS_TREBLE,
        DspChain.EffectType.FADE
    );

    public static boolean isProEffect(DspChain.EffectType type) {
        return !FREE_EFFECTS.contains(type);
    }

    public static boolean isProFormat(SaveFormat format) {
        return format == SaveFormat.WAV24
            || format == SaveFormat.WAV32
            || format == SaveFormat.FLAC
            || format == SaveFormat.OPUS;
    }

    public static boolean chainRequiresPro(DspChain.Config cfg) {
        for (DspChain.EffectSlot slot : cfg.slots) {
            if (slot.enabled && isProEffect(slot.type)) return true;
        }
        return false;
    }
}
```

4. **Ad Suppression (`AdMobManager.java`):**  
   - At the top of `attachLibraryBanner`, `onTakeSaved`, `onExportCompleted`, and `maybeShowAppOpen`: immediately return if `TrialAndBillingManager.get(ctx).hasProAccess()` is `true`, and hide `libraryAdContainer` (`View.GONE`).  
5. **Paywall Sheet (`PaywallSheet.java` \+ `res/layout/dialog_paywall.xml`):**  
   - Context-aware headline based on the `feature` parameter passed to `requireProOrShowPaywall(activity, feature, onAllowed)` (e.g., `"Unlock Pro Mastering & All 52 Effects"`, `"Export Lossless 32-Bit Float & FLAC"`).  
   - 3 clean plan cards (Annual w/ 7-day trial pre-selected \+ `"Best Value"` badge, Monthly, Lifetime) populated with live localized prices from `ProductDetails`.  
   - Primary CTA (`"Start 7-Day Free Trial"` / `"Continue"`), `"Restore Purchases"` link, and Play Store subscription disclosure footer.

---

## 3\. Detailed Implementation Blueprints for the 8 Pro Features

### Feature 1: Custom FX Chain Presets (Save, Rename, Delete, Auto-Apply)

**Files to Add/Modify:**

- **New:** `CustomFxPreset.java`, `CustomPresetStore.java`  
- **Modify:** `StudioFragment.java`, `OptionsSheet.java`, `DspChain.java`

**Data Model & Serialization:** `DspChain.EffectSlot` already holds `type.id`, `enabled`, `value`, `wetDry`, and `extraParams` (`Map<String, Integer>`). Serialize a list of custom presets to JSON (`org.json.JSONArray` — zero new dependencies) in `filesDir/custom_fx_presets.json`:

```json
{
  "id": "uuid",
  "name": "My Shure MV7 Podcast",
  "createdAt": 1764550000000,
  "autoApplyOnSave": false,
  "slots": [
    {
      "typeId": "hpf",
      "enabled": true,
      "value": 90,
      "wetDry": 1.0,
      "extraParams": { "hpf_slope": 1 }
    }
  ]
}
```

*(Skip `noiseProfile` when saving reusable presets since noise floors are room-specific; or optionally store it behind a checkbox `"Include learned room noise profile"`.)*

**UI Integration:**

- In `fxPresetDropdown` (`StudioFragment.java`):  
  - Add a **"+ Save Current Chain…"** row at the top of the Presets sheet (gated by `ProGate` / `requireProOrShowPaywall`).  
  - Render a **"MY PRESETS"** section above the 5 built-in presets with long-press or overflow options: **Rename**, **Set as Auto-Apply Default**, **Delete**.  
- **Auto-Apply on Save:** Store `defaultAutoPresetId` in `SharedPreferences`. When a new recording finishes, if set, attach its slots to `dspConfig` and call `setFxBakeRequired(true)` before `ConversionJobs.dispatchSave()`.

---

### Feature 2: 1-Tap Mastering Targets & Compliance Card

**Files to Add/Modify:**

- **New:** `MasteringTarget.java`, `MasteringEngine.java`, `res/layout/dialog_mastering_report.xml`  
- **Modify:** `StudioFragment.java`, `AudioDiagnosticsTool.java`

**Target Profiles (`MasteringTarget.java`):**

| Target | Integrated LUFS | True Peak Ceiling | Noise Floor Goal | Built-in Chain |
| :---- | :---- | :---- | :---- | :---- |
| **YouTube / Shorts** | `-14.0 LUFS` | `-1.0 dBTP` | `< -55 dBFS` | `Low-Cut (80 Hz)` → `Noise Suppression (35%)` → `De-Esser (40%)` → `Compressor (35%)` → `Loudness Norm (-14 LUFS)` → `Brickwall Limiter (-1.0 dBTP)` |
| **Podcast (Apple/Spotify)** | `-16.0 LUFS` | `-1.0 dBTP` | `< -55 dBFS` | `Low-Cut (85 Hz)` → `Plosive/Breath` → `Noise Suppression (40%)` → `Multiband Comp` → `Loudness Norm (-16 LUFS)` → `Brickwall Limiter (-1.0 dBTP)` |
| **ACX / Audiobook** | `-20.0 LUFS` (`-18 to -23 dB RMS`) | `-3.0 dBTP` | `< -60 dBFS` | `Low-Cut (80 Hz)` → `Room Gate` → `De-Esser (45%)` → `Compressor (30%)` → `Loudness Norm (-20 LUFS)` → `Brickwall Limiter (-3.0 dBTP)` |
| **Broadcast (EBU R128)** | `-23.0 LUFS` | `-1.0 dBTP` | `< -58 dBFS` | `Low-Cut (80 Hz)` → `Loudness Norm (-23 LUFS)` → `Brickwall Limiter (-1.0 dBTP)` |

**Execution & Compliance Check:**

1. Add a **"Master"** quick button inside the FX header `Tools` menu (or top of `fxPresetDropdown`).  
2. Selecting a target loads its chain into `dspConfig` so users can immediately audition it (free users can audition; tapping **Apply** checks Pro).  
3. After applying (or via a background dry-run analysis using `AudioDiagnosticsTool.analyze()`), display a compact **Compliance Card** with green/amber pills:  
   - `Loudness`: `-16.1 LUFS` (Target `-16.0 ± 1.0` — **PASS**)  
   - `True Peak`: `-1.1 dBTP` (Ceiling `≤ -1.0` — **PASS**)  
   - `Noise Floor`: `-62.4 dBFS` (**PASS**)  
   - `Clipped Runs`: `0` (**PASS**)

---

### Feature 3: Instant A/B Compare (Dry vs. Wet) & Delta Readout

**Files to Modify:**

- `StudioFragment.java`, `RawFloatPlayer.java`, `res/layout/fragment_studio.xml`

**Implementation:**

1. Add a compact toggle/hold pill **`A/B`** (`fxAbBtn`) in the FX header bar (`FX` \= wet active, `ORIG` \= dry bypass).  
2. In `RawFloatPlayer.java`, maintain a `volatile boolean bypassFx` flag checked per audio buffer in the playback thread:  
   - For real-time `DspChain` audition: when `bypassFx == true`, skip `dspChain.process(...)` and write raw float frames directly to `AudioTrack` (zero-click 5 ms crossfade ramp between dry and wet\!).  
   - For offline temp-rendered WAV audition (time/pitch/length-changing FX): keep both raw and rendered `FileChannel`s open at synced sample positions (`pos * lenRatio`) and switch read source on toggle.  
3. Display a compact live delta pill next to `A/B` (e.g., `Peak -4.2 → -1.1 dB`) computed on audition render so users *see* and *hear* the improvement.

---

### Feature 4: 2-Track Music Bed / Intro-Outro Mixer with Auto-Ducking

**Files to Add/Modify:**

- **New:** `BedTrackConfig.java`, `BedMixEngine.java`  
- **Modify:** `StudioFragment.java`, `ConversionJobs.java`, `ConversionService.java`, `WaveformView.java`

**Architecture (Keeping Single-File Master Simplicity):** Instead of turning TakeOne into a complex 16-track DAW, add a single optional **Music Bed Track** attached to a Studio session:

1. **`BedTrackConfig`** (persisted alongside `.conv.json` sidecar):  
   - `String bedFloatWavPath` (imported & resampled to 48 kHz float via `AudioImporter.takeToFloatWav()`)  
   - `long offsetMs` (start time on the voice timeline)  
   - `float gainDb` (`-36 dB` to `0 dB`, default `-18 dB`)  
   - `int fadeInMs`, `int fadeOutMs` (default `1500 ms`)  
   - `boolean loopToFill` (loop music bed across full voiceover)  
   - `boolean autoDuckEnabled` \+ `float duckAmountDb` (`-12 dB`), `int attackMs`, `int releaseMs`  
2. **Real-Time Audition & Offline Bake (`BedMixEngine.java`):**  
   - Reuse your existing `AutoDuckProcessor.java` envelope detector fed by the **voice track** as the sidechain key\!  
   - During playback in `RawFloatPlayer`, read the aligned bed chunk, multiply by `gainLin * duckEnvelope * fadeEnvelope`, and sum into the voice output buffer (followed by soft-clip/limiter guard).  
   - During save in `ConversionService`, bake the bed mixdown right after FX baking so the final exported WAV/FLAC/M4A contains the polished voice \+ ducked music bed.  
3. **UI:** Add a **"Music Bed"** chip/button in Studio's `Tools` menu (Pro-gated on Apply/Save) opening a compact sheet: **Import Track**, **Volume slider**, **Auto-Duck toggle \+ depth**, **Fade In/Out**, **Loop**, and **Remove**. Render a subtle translucent secondary waveform ribbon at the bottom of `WaveformView`.

---

### Feature 5: Timestamped Markers & Chapter Export (Zero DB Migration\!)

**Files to Add/Modify:**

- **New:** `TakeMarker.java`  
- **Modify:** `WaveformView.java`, `StudioFragment.java`, `TakesRepository.java`, `LibraryFragment.java`

**Why This Is Fast to Ship:** `TakeEntity.java` **already reserves `public String markersJson;`** in Room v1\! Zero schema migration needed.

**JSON Schema (`TakeEntity.markersJson`):**

```json
[
  { "id": 1, "timeMs": 14200, "label": "Intro", "color": "#FF3B30" },
  { "id": 2, "timeMs": 86500, "label": "Retake line", "color": "#FF9F0A" }
]
```

**Implementation Steps:**

1. **Drop Marker During Recording or Playback:** Add a small flag button (`btnMarker`) in Studio's waveform/top bar. Tapping drops a marker at the current playhead/record timestamp with a 1-tap default label (`"Marker 1"`, `"Marker 2"`); long-press or tap on the pin opens a quick rename/delete popup.  
2. **Waveform Rendering (`WaveformView.java`):** Draw vertical hairline pins \+ small diamond/flag caps along the top edge of `WaveformView`. Tapping near a pin snaps the playhead directly to `marker.timeMs`.  
3. **Chapter Export (`LibraryFragment.java` Export Sheet):** When `take.markersJson` is non-empty, add **"Copy YouTube Chapters"** (formats `00:00 Intro\n01:26 Chapter 2...` to clipboard) and **"Export Chapters (.txt / .csv)"** to the Export menu.

---

### Feature 6: Live Headphone Monitoring, Input Gain Trim & Mic Picker

**Files to Modify:**

- `MicSupport.java`, `RecordingEngine.java`, `RecordingService.java`, `OptionsSheet.java`, `StudioFragment.java`

**Implementation Steps:**

1. **Input Device Picker (`MicSupport.java`):**  
   - Query `AudioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)` for `TYPE_BUILTIN_MIC`, `TYPE_USB_DEVICE`, `TYPE_USB_HEADSET`, `TYPE_WIRED_HEADSET`, and `TYPE_BLUETOOTH_SCO`.  
   - Expose a `"Microphone"` selector inside `OptionsSheet.showRecordingSettings`, and apply the chosen `AudioDeviceInfo` via `audioRecord.setPreferredDevice(device)` in `RecordingEngine`.  
2. **Software Input Gain Trim (`-12 dB` to `+24 dB`) \+ Clip Guard:**  
   - In `RecordingEngine.capLoop()`, multiply incoming float samples by `Dsp.dbToLin(inputGainDb)` right after the `-48 dBFS` warmup settling logic, with an optional transparent `-0.3 dBFS` soft-clip ceiling so hot mics never hard-clip the master.  
3. **Low-Latency Live Headphone Monitoring (Pro):**  
   - **Feedback Lockout (Critical):** Only allow enabling live monitoring when `AudioManager.getDevices(GET_DEVICES_OUTPUTS)` reports a **wired or USB-C headset/headphones** (`TYPE_WIRED_HEADPHONES`, `TYPE_WIRED_HEADSET`, `TYPE_USB_HEADSET`). Auto-disable immediately via `AudioDeviceCallback.onAudioDevicesRemoved` if headphones are unplugged (preventing loud speaker feedback\!).  
   - Open an `AudioTrack.Builder()` with `AudioTrack.PERFORMANCE_MODE_LOW_LATENCY` (`ENCODING_PCM_FLOAT`, `48000 Hz`, minimum buffer size) and write each captured float buffer directly inside `capLoop()` on a dedicated ring-buffer writer so disk I/O never stalls audio monitoring.

---

### Feature 7: Spectrogram View & Real Plotted FFT Curve

**Files to Add/Modify:**

- **New:** `SpectrogramCache.java`  
- **Modify:** `WaveformView.java`, `PlotSpectrumDialog.java`

**Implementation Steps:**

1. **Real Plotted FFT Curve (`PlotSpectrumDialog.java`):**  
   - Instead of showing only a 1-line text summary (`Peak: 161.1 Hz (E3)...`), compute the log-frequency magnitude spectrum (20 Hz – 20 kHz, \-90 dBFS to 0 dBFS) using your existing `StftProcessor` / FFT window and render a smooth filled Canvas curve with gridlines (`100 Hz`, `1 kHz`, `10 kHz`), peak crosshair marker, and musical note readout.  
2. **Toggleable Spectrogram in `WaveformView.java` (Pro):**  
   - Add a `Waveform | Spectrogram` toggle icon next to the Zoom control.  
   - Compute a downsampled STFT magnitude bitmap (`512`–`1024` time columns × `128` log-frequency bins, \~256 KB bitmap) on a background thread using `StftProcessor.java`, colored with a dark studio-amber/magma LUT matching TakeOne's dark UI.  
   - Render the bitmap behind the red playhead and `[ ]` selection handles so users can visually spot 50/60 Hz mains hum, plosives, and clicks before applying `DeHumProcessor` or `SpectralEditProcessor`.

---

### Feature 8: Project Folders & Batch FX / Export

**Files to Add/Modify:**

- **New:** `FolderEntity.java`, `FolderDao.java`  
- **Modify:** `TakeDatabase.java` (bump `version = 1` → `version = 2`), `TakeEntity.java`, `TakeDao.java`, `LibraryFragment.java`, `ConversionJobs.java`

**Room Schema Migration (`TakeDatabase.java`):** Your `MIGRATION_1_2` scaffold is already in `TakeDatabase.java`\! Populate it cleanly:

```java
public static final Migration MIGRATION_1_2 = new Migration(1, 2) {
    @Override
    public void migrate(@NonNull SupportSQLiteDatabase db) {
        db.execSQL("CREATE TABLE IF NOT EXISTS `folders` ("
                + "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, "
                + "`name` TEXT NOT NULL, "
                + "`colorHex` INTEGER NOT NULL DEFAULT 0, "
                + "`createdAt` INTEGER NOT NULL DEFAULT 0)");
        db.execSQL("ALTER TABLE `takes` ADD COLUMN `folderId` INTEGER NOT NULL DEFAULT 0");
    }
};
```

*(Export the new `2.json` Room schema to `app/schemas/com.takeone.studio.TakeDatabase/` and add a `MigrationTestHelper` Robolectric test to guarantee zero data loss on upgrade.)*

**Batch FX & Export (`LibraryFragment.java` Selection Mode):**

- In Selection Mode (`selectionBar`), add a **"Batch FX"** action (Pro-gated) alongside `selExport` and `selDelete`.  
- User picks any built-in or Custom FX Preset \+ target `SaveFormat` → TakeOne enqueues each selected take sequentially into `ConversionJobs.dispatchSave()` with `needsFxBake = true` under your existing Foreground Service \+ WakeLock queue.

---

## 4\. Recommended Implementation Roadmap

### Phase 1 — Monetization Foundation \+ Highest-ROI Quick Wins (1–2 Weeks)

1. Implement real Google Play Billing v7 in `TrialAndBillingManager.java`, `ProGate.java`, `PaywallSheet.java`, and Pro ad-suppression in `AdMobManager.java`.  
2. Wire **Audition-Before-Buy** gating on `commitDspFx` / `Apply` and Pro `SaveFormat`s (`WAV24`, `WAV32`, `FLAC`, `OPUS`).  
3. Ship **Feature 1 (Custom FX Presets)**, **Feature 2 (1-Tap Mastering Targets \+ Compliance Card)**, and **Feature 3 (A/B Bypass)** — all three reuse existing DSP classes with zero DB migrations and directly drive paywall conversions.

### Phase 2 — Creator Workflow Upgrades (2–3 Weeks)

4. Ship **Feature 5 (Timestamped Markers & Chapter Export)** using the already-reserved `TakeEntity.markersJson` column.  
5. Ship **Feature 8 (Project Folders & Batch FX/Export)** with `TakeDatabase` `MIGRATION_1_2`.  
6. Ship **Feature 4 (2-Track Music Bed \+ Auto-Ducking)** built on `AutoDuckProcessor.java`.

### Phase 3 — Pro Hardware & Visual Differentiation (2 Weeks)

7. Ship **Feature 6 (Live Headphone Monitoring, Input Gain Trim & Mic Picker)** with mandatory wired/USB-C headphone feedback lockout.  
8. Ship **Feature 7 (Spectrogram View & Real Plotted FFT Curve)** reusing `StftProcessor.java`.

---

## 5\. Verification Checklist Before Release

- [ ] **Robolectric Unit Tests (`sh gradlew testDebugUnitTest`):**  
  - `ProGateTest`: verify all 5 free effects, 47 Pro effects, and free vs. Pro `SaveFormat`s.  
  - `CustomPresetStoreTest`: round-trip JSON serialization of multi-slot `DspChain.Config` with `extraParams` and `wetDry`.  
  - `TakeDatabaseMigrationTest`: verify `MIGRATION_1_2` preserves existing takes, favorites, and `markersJson`.  
  - `MasteringEngineTest`: verify YouTube (`-14 LUFS`), Podcast (`-16 LUFS`), and ACX (`-20 LUFS`) targets pass `AudioDiagnosticsTool` thresholds on test speech audio.  
- [ ] **Play Billing License Tester Checks:**  
  - Verify 7-day Annual trial, Monthly, and Lifetime purchase flows \+ `Restore Purchases` after reinstall.  
  - Verify offline grace period (airplane mode after Pro purchase keeps Pro unlocked).  
  - Verify zero AdMob requests fire when `hasProAccess() == true`.  
- [ ] **Hardware Safety Check:**  
  - Verify Live Headphone Monitoring automatically shuts off within `< 100 ms` when wired/USB-C headphones are unplugged.