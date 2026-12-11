# TakeOne — fixes applied from UI_UX_FIX_CHECKLIST.md

Audited build: `cb1ed6621e79b83d169ad5beb2db9bdcea316d41c1cc75a2ee6477b39e45555a`.
Checklist source: `UI_UX_FIX_CHECKLIST.md` in `TakeOne-UI-Screenshots-20261128`.
All changes are uncommitted in the working tree.

## P0 — critical layout

| Item | Change | Verification |
|---|---|---|
| Compact phone (480×720 @240 dpi = 320×480 dp) teleprompter text over steppers; FX rack 0 dp | `StudioFragment.compactForSmallScreens()` detects height < 520 dp, compacts the transport strip/waveform, makes the teleprompter chrome opaque, and hides the transport strip while FX is open so the rack gets full height. Header title hidden and buttons narrowed. | Re-ran `UiScreenshotTourTest` at 480×720: `fx/01_rack.png` shows 3 cards and the full Preset/Tools/Apply/Close header; `studio/01_main.png` shows text clear of the steppers. |
| sw600dp two-pane starved Studio on 7" portrait | Two-pane layout moved from `layout-sw600dp/activity_main.xml` to `layout-w720dp/activity_main.xml`; library pane is weighted 0.38 with 320–400 dp clamps. | 7" portrait now renders single-pane Studio; `fx/01_rack.png` header fits without clipping. |
| Transport FABs anchored to the Library pane | In the two-pane layout the transport bar is inside `studioContainer`, bottom-centred beneath the Studio timer. | Foldable and 10" captures show the FABs in the Studio pane. |
| Compact text wrapping / dialog overflow | `maxLines=1` + ellipsize on Library title and expanded-card buttons, smaller card padding; `OptionsSheet` scroll bodies are height-capped against available screen height with the footer pinned outside the scroll. | Compact Library and info/recording-settings captures no longer wrap mid-word or clip the primary button. |

## P1 — high-impact UX

| Item | Change |
|---|---|
| Stop baked FX with no confirmation | Transport Stop in FX mode now only stops preview playback. An explicit **Apply** button was added to the FX header in both layouts and wired to `applyEffectsToSelection()`; hints now say "Apply commits". |
| Red used for safe and destructive actions | New `bg_btn_safe.xml` and `bg_icon_success.xml`; affirmative two-choice and confirm buttons use the neutral fill, destructive keep red, success banners turn green. Delete All is now a secondary text action with weight 0.6 and retains its confirmation. |
| FX chip off-screen on standard phones | `orderEditorChips()` puts FX first, shortens Select & Replace to "Replace Sel", and makes Undo/Redo icon-only. FX is visible without scrolling at 1080×2400. |
| Silent loss of unsaved teleprompter edits | `TeleDialogs` keeps `pendingScript` across rotation/tap-outside, sets `setCanceledOnTouchOutside(false)`, and confirms "Discard script changes?" on Back. |
| System Toast for Select & Replace | Replaced with an inline dark hint banner above the waveform. |
| Pencil icon on take cards | Replaced with `ic_wave` and content description "Open in Studio". |

## P2 — polish

- FAB hidden in Library selection mode via `MainActivity.setLibrarySelectionActive`; list already had bottom padding.
- Library info icon replaced with a clean Material `info_outline` vector.
- Internal "32-bit float • streaming" pill replaced with "Draft • unsaved".
- Card timestamp compacted to `Nov 28, 2:08p` and the redundant size label removed from the meta line.
- Export sheet shows "Stored privately in TakeOne" instead of a raw filesystem path.
- Top banners moved below the header (`y = 84 dp`).
- Analyzer result: Plot Spectrum renamed to "Peak Frequency"; diagnostics split into scannable lines. The redundant inspector Close/Done pair was not removed — left unchanged to avoid regressing the inspector tests.

## P3 — listing screenshot test

`PlayStoreScreenshotTest` now deletes leftover `.raw` files and dismisses the unfinished-take prompt before seeding, and waits for Studio inflation + layout idle before capturing `02_studio.png`. Verified: `store-screens/listing/02_studio.png` shows Studio (previously Library or a blank pane) with no recovery modal on the audited configs.

## 7. Ads and consent (this pass)

- Removed the offline in-house "Ad" card (fake label + non-functional "Open" CTA). The Library ad slot now hides when offline or when consent does not allow ads; real native ads and the adaptive-banner fallback are unaffected.
- Integrated Google UMP for both message types: `requestConsentInfoUpdate()` + `loadAndShowConsentFormIfRequired()` on every launch, gating `MobileAds.initialize()` and every ad load/show on `ConsentInformation.canRequestAds()`.
- Added a "Privacy & ad choices" entry point in the Library Privacy & Data sheet, shown when `getPrivacyOptionsRequirementStatus() == REQUIRED`, which calls `UserMessagingPlatform.showPrivacyOptionsForm()`. Cached ads are cleared if consent is withdrawn.
- Publishing the European and US state messages in AdMob Console remains a console-only step; the app code is ready for both.
- Also tightened `OptionsSheet` scroll caps so the Privacy & Data sheet keeps its Close button visible at 480×720.

## 8. Build-time AdMob IDs and large-screen layout (this pass)

- Added five build-time environment variables so release IDs never need source edits: `TAKEONE_ADMOB_APP_ID`, `TAKEONE_ADMOB_NATIVE_AD_UNIT_ID`, `TAKEONE_ADMOB_BANNER_AD_UNIT_ID`, `TAKEONE_ADMOB_INTERSTITIAL_AD_UNIT_ID`, `TAKEONE_ADMOB_APP_OPEN_AD_UNIT_ID`. Defaults remain Google's official test IDs for local/CI builds. The App ID flows into the manifest via `${admobAppId}`; the four unit IDs are exposed through `BuildConfig` and consumed by `AdMobManager`. Unused banner/rewarded test constants were removed.
- Two-pane layout (`layout-w680dp`, lowered from `w720dp` so 7" portrait at 686 dp and 1:1 foldable open at 701 dp split again): Library pane is now capped at half the screen width and is collapsible; opening Studio collapses it so Studio uses the full width, with a "Show library" handle (bottom-left of Studio, elevated above the fragment) to restore it. Transport FABs live in the Studio pane. Studio empty-state content is explicitly centred. Library list bottom padding is removed in two-pane mode because no FAB overlays that pane. Studio bottom padding uses `@dimen/studio_bottom_padding` (114 dp default, 190 dp at `sw600dp`/`w680dp`), and on short screens the timer is moved above the editor chips; the transport FAB no longer overlaps it.
- Removed the stale `layout-sw600dp/activity_main.xml`: because `sw` outranks `w` in Android resource selection, it had been silently overriding `layout-w720dp`, so two-pane mode never actually engaged. The screenshot refresh after removal confirms the half-width collapsible Library, centred Studio empty state and Studio-pane FAB.

## Verification summary

- Closed-foldable screenshot fix: the previous on-device sweep showed the Android lock screen for `fold11_closed` and `fold43_closed` because `adb emu fold` re-engages the keyguard after the script dismisses it. Replaced those captures with emulator-free Robolectric Native Graphics + Roborazzi renders of the real Library/Studio layouts at the exact closed widths (432 dp @390 dpi and 480 dp @420 dpi). Added `RoborazziCapture` + `Fold11ClosedSweep`/`Fold43ClosedSweep` and the Roborazzi plugin/deps.
- JVM suite on VM: **590 tests, 0 failures, 0 errors, 2 skipped** (includes the 4 new Roborazzi captures).
- Device screenshot sweep re-run on 9 configurations — compact phone, 1080×2400 phone, 7" tablet portrait, 10" tablet landscape, XR, 1:1 foldable open/closed and 4:3 foldable open/closed — 20 screenshots each, zero issues.
- Targeted two-pane verification after removing the `sw600dp` override confirmed the half-width collapsible Library, centred Studio empty state, Studio-pane transport FABs, visible "Show library" handle and un-obstructed timer on 10" landscape tablet and XR.
- Visual inspection of the FX rack, Studio main and listing screenshots confirmed the P0/P1 layout fixes.
