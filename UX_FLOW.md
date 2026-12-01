# TakeOne — UX flow

Source-derived navigation map for the current GPU-free, ads-only build
(`cb1ed6621e79b83d169ad5beb2db9bdcea316d41c1cc75a2ee6477b39e45555a`).
Identifiers below are the actual Java/resource names.

## 1. Top-level map

```
MainActivity (launcher, singleTask)
├── LibraryFragment ("LIB")                 ← initial screen
│   ├── sort / search / filters / import / info
│   ├── take card → expanded (Rename, Export, Delete)
│   ├── card pencil → Studio (edit existing take)
│   ├── fabWrap → new recording → Studio (ask for name)
│   └── selection mode → export / delete / select all
└── StudioFragment ("STU")
    ├── waveform + transport + editor chips
    ├── recording settings sheet
    ├── teleprompter panel + script editor
    ├── FX panel
    │   ├── preset menu
    │   ├── Tools → analyzers
    │   ├── + Add Effect
    │   └── effect card → inspector
    └── Save / Discard → back to Library
```

Phones are portrait-locked; `smallestScreenWidthDp >= 600` (tablets, foldables,
XR panel) uses `res/layout-sw600dp/activity_main.xml`: a 400 dp library pane plus
`R.id.studioContainer`, with `R.id.studioEmpty` as the empty state. Back is
handled by `MainActivity`'s `OnBackPressedCallback`: Studio first, then Library,
then `finish()`.

## 2. Launch and startup prompts

`MainActivity.onCreate` posts each prompt only after `TakesRepository.onReady`:

| Trigger | UI | Outcome |
|---|---|---|
| Unfinished raw found | Two-choice modal **Discard / Continue** | Continue → `attachExisting` → Studio already recording |
| Recovered files | Top banner "Takes recovered" | Informational |
| Crash report present | Confirm → **Share report** | `CrashLog.share`; reports older than 7 days cleared |
| Crashed encoder | Result dialog | Format downgraded |
| Notification `open_studio` / `OPEN_STUDIO` | — | Studio opens if a session exists |

There is no splash or onboarding screen.

## 3. Library

**Header:** `importBtn` (system picker, `audio/*` → `AudioImporter.importOriginal`),
`searchToggle` (reveals `searchBar`; second tap clears), `sortBtn` (Newest / Oldest /
Name / Longest / Shortest, persisted under `"takeone"` → `"sort"`), `infoBtn`
(privacy sheet). `librarySubtitle` shows count, sort label and active conversions.

**Filters:** chip row `chipAll`, `chipFav`, `chipDay`, `chipWeek`, `chipShort`,
`chipWav`, `chipFlac`, `chipOpus`, `chipAmr`, `chipM4a`. Search filters the same
list; empty states distinguish "No takes yet" from "No matches". The AdMob
library slot (`libraryAdContainer`) hides during search and selection.

**Take card:** tap `cardRoot` expands (scrubber + Rename / Export / Delete); long
press enters selection; `playBtn` plays/pauses with last-position resume for
long takes; `scrubber` seeks; `favIcon` toggles favourite; pencil `chevron`
(`cd_edit`) opens Studio. Converting cards are pinned above finished takes with
progress and a raw-WAV preview; they cannot be selected.

**Selection mode:** `selClose`, `selCount`, `selAll`, `selExport`, `selDelete`;
card taps become selection toggles. Delete confirms with undo Snackbar; export
offers Share N / Export N. Back exits selection, then search, then prompts
"press back again to exit". The `infoBtn` Privacy & Data sheet includes a
**Privacy & ad choices** action when Google's UMP SDK reports that a
privacy-options entry point is required (EEA/UK or US states); it opens the
UMP form.

## 4. Studio

**Open from Library:** pencil → `startEditFromFile` decodes a 32-bit float master
(`TakesRepository.resolveFloatMaster`, `AudioImporter.takeToFloatWav`), attaches
the session, saves lineage (`EditLink`), and calls `openStudioWithEdit`. The name
modal is skipped; the playhead parks at the end. Back on an untouched edit exits
immediately; a modified session stays in the background with an unsaved banner.

**Transport (shared `MainActivity` FAB):** `fabWrap` / `fabIcon` morphs between
mic, pause and play; `fabStopWrap` appears only with an active session.
- No session → `askForName` → **Start**.
- Recording → pause.
- Paused → resume: audition FX if the panel is open, overwrite in Replace mode,
  append at the end, or dry-preview from the playhead.
- Permission chain: `RECORD_AUDIO` → `POST_NOTIFICATIONS` → `BLUETOOTH_CONNECT`.
  Capture is blocked during a call or when the speaker is engaged.

**Stop:** pauses first, then:
- FX open → `applyEffectsToSelection` / `commitDspFx(true)` (no confirmation).
- Select & Replace → "Replace selection?" **Discard / Apply**.
- Normal → "Finish take?" **Discard / Save**.
- Editing a take → "Save edits?" **Replace / New**.

**Waveform and edits:** tap moves the playhead, double-tap toggles selection,
horizontal drag scrubs, vertical drag zooms, red `[ ]` handles resize the
selection. Editor chips: Replace (punch-in), Select, Select & Replace
(sub-session with its own timer), Trim (Delete selection / Keep selection),
Undo / Redo via `EditEngine.UndoJournal`. Every edit shows a banner and marks the
session dirty; large edits use a non-cancelable progress dialog.

**Recording settings:** `settingsRow` → `OptionsSheet.showRecordingSettings`:
preset (Memo / Podcast / Music), format chips (Auto, M4A, WAV16/24/32, AMR-NB/WB,
FLAC, OPUS) with per-minute size labels, then **Done**. Presets lock while
recording or once the session has bytes; format locks while saving. Stereo
presets fall back to mono with a confirmation when the mic is mono.

## 5. Teleprompter

The panel (`telePanel`, `TeleprompterView`) is visible in Studio unless FX is
open. `teleEditBtn` opens the script editor; only **Save script** commits to
`"takeone_script"` → `"tele_script"` — back, outside tap and rotation discard
edits. `teleImportBtn` picks a text/docx file; if the editor is open the text is
dropped in with "Imported into the editor. Save to keep it." Inline `TeleValue`s
control size, speed and words-per-line; `telePauseBtn` pauses/resumes,
`teleMirrorBtn` mirrors. Auto-scroll stops while dragging and at the bottom;
a fresh capture rewinds and unpauses the script, pausing when capture pauses.

## 6. FX

**Open:** FX chip (`btnDspFx`) requires a paused session with audio. Opening
auto-enables Select if needed, freezes the apply range, hides the teleprompter
and rebuilds the rack. Header: `fxTitle`, `fxPresetDropdown`, `Tools`, `Close`,
`fxHint` ("Play previews the effect-applied audio · Stop applies it to the
selection"). `Close` or back exits without baking.

- **Presets:** Voice Polish, Podcast Broadcast, Noisy Room, Warm Vocal, Crisp
  Clarity, Clear All. Applying resets the baked flag and refreshes the preview.
- **Tools → Audio Analyzers:** Plot Spectrum (peak frequency, note, FFT size)
  and Audio Diagnostics (peak, true peak, RMS, LUFS, DR, DC, contrast, clipped
  runs). Both analyse the selection or 65,536 frames around the playhead on a
  background thread and show a centered, scrollable summary with **Close**.
- **+ Add Effect:** searchable catalog with category chips (All, EQ & Filters,
  Dynamics, Restoration, Spatial, Pitch & Time, Creative, Tools, Analyzers);
  tapping a row adds/focuses the effect and refreshes the live preview.
- **Rack card:** enable check, title/subtitle, expand, delete; body holds the
  primary control, EQ/dynamics curves, noise-profile Learn/Clear, and advanced
  controls. Expand opens the inspector: Enable/Bypass, full parameter set,
  Wet-Dry Mix, **Reset effect** and **Done**.
- **Preview vs apply:** Play auditions only (in-place via `DspChain`, or a temp
  rendered WAV for offline/length-changing FX). **Stop** bakes into the real raw
  with an undo snapshot, shows "Effects applied" and closes the panel. Unbaked
  chains are baked during save/conversion via `setFxBakeRequired`.

## 7. Save, conversion, export

**Studio save:** Stop → Save → `ConversionJobs.dispatchSave`; Studio exits and a
banner reports "Take saved" / "Take replaced". Background conversion shows a
notification with Pause/Save/Cancel actions; a tap reopens Studio. Failure shows
a result dialog and writes a `.pending` recovery marker. Discard exits and
deletes the session.

**Library conversion cards:** raw-WAV preview, progress, Rename, Export (Share
WAV / View conversions / Cancel), Delete (cancel confirmation). Completion is
delivered by `ConversionJobs` listener and `BROADCAST_CONVERSION_DONE`.

**Export (no re-encode):** expanded card or selection → **Share** (system
chooser, `FileProvider`) or **Export to another folder** (SAF `OpenDocumentTree`,
copied with unique names). Converting rows offer Share WAV of a stable cache
snapshot.

## 8. Monetisation and modal behaviour

Paywall is removed: `TrialAndBillingManager` always grants Pro, so editing chips,
zoom and FX tools are never gated. The app is ad-supported: a library native/banner
slot, interstitials after save/export/share (cooldown and one-per-action limits),
and a warm-resume App Open ad on Library only. Ads are suppressed during
recording/playback and in Studio; offline shows a neutral house ad.

`OptionsSheet` supplies the shared modal vocabulary: pill menus with **Cancel**,
two-choice modals, confirm/input/info sheets, top banners (auto-dismiss ~1.6 s),
and non-cancelable progress dialogs. Effect detail, Add Effect, analyzer summary
and teleprompter editor are standalone dialogs with explicit Close/Cancel/Done/Save.

## 9. Screenshot index

Each of the 16 configurations in `TakeOne-UI-Screenshots-20261128` on Drive
contains the same 20 captures (paths relative to the configuration folder):

| Flow step | Screenshot |
|---|---|
| Library | `ui-screens/library/01_library.png` |
| Sort menu | `ui-screens/library/02_sort_menu.png` |
| Search | `ui-screens/library/03_search.png` |
| Pre-studio | `ui-screens/library/04_before_studio.png` |
| Studio main | `ui-screens/studio/01_main.png` |
| Recording settings | `ui-screens/studio/02_recording_settings.png` |
| Teleprompter editor | `ui-screens/studio/03_teleprompter_editor.png` |
| Finish-take modal | `ui-screens/studio/04_finish_take_modal.png` |
| FX rack | `ui-screens/fx/01_rack.png` |
| FX preset menu | `ui-screens/fx/02_presets_menu.png` |
| Tools menu | `ui-screens/fx/03_tools_menu.png` |
| Add Effect dialog | `ui-screens/fx/04_add_effect_dialog.png` |
| Effect added | `ui-screens/fx/05_effect_added.png` |
| Effect inspector | `ui-screens/fx/06_effect_detail.png` |
| Notification overlay | `ui-screens/system/01_notification_overlay.png` |
| Back navigation | `ui-screens/system/02_navigation_back.png` |
| Listing — library | `store-screens/listing/01_library.png` |
| Listing — studio | `store-screens/listing/02_studio.png` |
| Listing — FX rack | `store-screens/listing/03_fx_rack.png` |
| Listing — teleprompter | `store-screens/listing/04_teleprompter.png` |

A second pass in the same Drive folder (`menus-<id>.zip`, 16 configurations,
13 PNGs each) covers the dialogs the first tour missed: info sheet, import
picker, expanded card, rename dialog, export menu, selection mode, conversion
card, trim popup, Replace armed, Select & Replace, "Save edits?" modal, and both
analyzer result dialogs. `MENUS_README.txt` lists the exact files, and
`MENU_SHA256SUMS.txt` holds their checksums. Runtime permission prompts and the
file-picker result after import are still not captured.

Key source files: `app/src/main/java/com/takeone/studio/{MainActivity,LibraryFragment,
TakesAdapter,StudioFragment,OptionsSheet,TeleDialogs,TeleValue,TeleprompterView,
WaveformView,AdMobManager,TrialAndBillingManager,RecordingService,ConversionService,
ConversionJobs,PlotSpectrumDialog}.java`; layouts in `app/src/main/res/layout/` and
`layout-sw600dp/`; manifest `app/src/main/AndroidManifest.xml`; strings
`app/src/main/res/values/strings.xml`.
