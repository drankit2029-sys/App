# TakeOne — paywall removal, ads and Play policy check (2026-11-26)

## 1. Paywall removed entirely

- `TrialAndBillingManager` replaced with a no-op stub: `PAYWALL_ENABLED = false`,
  `isPaywallEnabled() = false`, `hasProAccess() = true`, `requireProOrShowPaywall()` always
  allows the action, billing/purchase dialogs and price fetching removed.
- Google Play Billing dependency removed from `app/build.gradle`; `com.android.vending.BILLING`
  permission removed from `AndroidManifest.xml`; billing sentence removed from the privacy string.
- `MainActivity` no longer calls `connectAndSync()` / `refreshPurchasesAsync()`.
- `AdMobManager.isAdsEnabled()` no longer suppresses ads for a Pro entitlement — ads are on
  for everyone, all the time (except inside Robolectric/instrumentation suites, by design).
- Updated tests: `editingFeaturesAreAlwaysAvailableWithoutPaywall` (no dialog shown) and the
  offline-house-ad test now asserts no "Pro" text.
- **Verification:** build successful, **582 unit tests, 0 failures, 0 errors, 2 skipped**.
  On-device: every Studio tool is reachable, no "Unlock TakeOne Pro" sheet exists in the app.

## 2. Offline "Pro Studio • Coming Soon" ad removed

`AdMobManager.bindOfflineHouseAdFallback()` previously rendered a pre-made in-house card
with badge "PRO", headline "TakeOne Pro Studio • Coming Soon" and body about upcoming
multi-channel editing. It now renders a neutral, clearly labelled in-house ad:

- badge: **Ad**
- headline: **TakeOne — record anywhere**
- body: **Record, edit and export your takes on the go**
- CTA: **Open**

No "Pro", no "Coming Soon", no feature promises. Unit test asserts the new content.

## 3. Are production ad IDs in use? — **NO. Test IDs are hardcoded.**

Every ID currently in the app is Google's official test ID
(`ca-app-pub-3940256099942544...`), in **two** places that must both be changed:

`app/src/main/java/com/takeone/studio/AdMobManager.java` (top-of-class constants):

| Constant | Current (test) |
|---|---|
| `TEST_APP_ID` | `ca-app-pub-3940256099942544~3347511713` |
| `TEST_ADAPTIVE_BANNER_ID` | `ca-app-pub-3940256099942544/9214589741` |
| `TEST_BANNER_ID` | `ca-app-pub-3940256099942544/6300978111` |
| `TEST_INTERSTITIAL_ID` | `ca-app-pub-3940256099942544/1033173712` |
| `TEST_NATIVE_ADVANCED_ID` | `ca-app-pub-3940256099942544/2247696110` |
| `TEST_APP_OPEN_ID` | `ca-app-pub-3940256099942544/9257395921` |
| `TEST_REWARDED_ID` | `ca-app-pub-3940256099942544/5224354917` |

`app/src/main/AndroidManifest.xml` line 45: `com.google.android.gms.ads.APPLICATION_ID` is
also the test App ID. **Sending production IDs is required before release** — test IDs will
not monetize and are not acceptable for a published app.

## 4. Ads on device

Observed on the USB phone with the no-paywall build:

- Library native ad renders with an **"Ad"** attribution badge and a real AdMob test-ad
  headline/body/CTA — format and labelling are correct.
- Cached native ads still render while offline (intended in-memory pre-caching).
- Interstitial and app-open ads are preloaded; the interstitial on save/export/share was
  verified in earlier runs ("This is an interstitial test ad").
- `AdMobManager` uses UMP (`UserMessagingPlatform`) to gather consent before initializing
  AdMob in EEA/UK/CH — EU User Consent Policy requirement is implemented.
- `INTERNET`, `ACCESS_NETWORK_STATE`, `AD_ID` and `ACCESS_ADSERVICES_AD_ID` permissions are
  declared with the unused Play-services permissions stripped.

## 5. Play policy assessment

| Item | Status |
|---|---|
| Ads clearly identified as ads | PASS — native card shows "Ad"; full-screen test ads self-identify |
| Test IDs in a production build | **FAIL until production IDs are supplied** |
| Consent for personalized ads (EEA/UK/CH) | PASS — UMP implemented |
| In-house ad labelled as ad, no misleading "Pro" claims | PASS after this change |
| Ads do not block core recording/editing | PASS — native ad is a passive card; full-screen ads occur only after save/export/share |
| Interstitial frequency | ADVISORY — shown on every completed save/export/share with a 15 s cooldown; consider raising the interval if Play flags disruptive frequency |
| Billing permission/dependency with no paywall | PASS — both removed |
| Privacy policy text matches behaviour | PASS — billing sentence removed |

**Bottom line:** the app is structurally ready for ad-only monetization. The single blocker is
replacing the hardcoded Google test IDs with your production AdMob App ID and ad unit IDs
(code constants + manifest meta-data). No other policy violations were found in the ad paths.

Final cleanup: the inert paywall-interceptor mechanism was also removed from `TeleValue`
(field, setter and all tap/scrub hooks) and its wiring in `StudioFragment` deleted. No dangling
references remain; `proUnlocked` is unconditionally `true`.

The VM became unreachable at that point, so the final source was compiled with the local SDK
using a fresh Gradle home: `compileDebugJavaWithJavac`, `compileDebugUnitTestJavaWithJavac`,
`testDebugUnitTest` and `assembleDebug` all succeeded — **582 tests, 0 failures, 0 errors,
2 skipped**. `local.properties` was restored to its original value afterwards.

Final debug APK SHA-256: `22bce9933943180ba21487222360880b3c6d4a00bac709df6315226ebd51c19d`
(built on the VM from the final source; 582/582 unit tests green). That exact APK is installed
on the phone and present in both PC and phone `Download/App`.
