# TakeOne — Google Play readiness checklist

Research date: 29 Nov 2026. Status is based on a code/config audit of the
current working tree (`FIXES.md` applied; no commit made).

Legend: **TACKLED** · **PARTIAL** · **NOT TACKLED** · **CONSOLE ONLY** (cannot be verified from source).

## 1. AdMob identifiers

| # | Item | Status | Evidence / action |
|---|---|---|---|
| 1.1 | Real AdMob App ID | **CODE READY / ENV REQUIRED** | Manifest uses `${admobAppId}` placeholder from `TAKEONE_ADMOB_APP_ID`; default is still the demo ID. Set the env var for the release build. |
| 1.2 | Real ad unit IDs (native, banner, interstitial, App Open) | **CODE READY / ENV REQUIRED** | `app/build.gradle` reads `TAKEONE_ADMOB_NATIVE_AD_UNIT_ID`, `TAKEONE_ADMOB_BANNER_AD_UNIT_ID`, `TAKEONE_ADMOB_INTERSTITIAL_AD_UNIT_ID`, `TAKEONE_ADMOB_APP_OPEN_AD_UNIT_ID` into `BuildConfig`; `AdMobManager` uses them. Defaults remain Google demo IDs. Unused banner/rewarded test constants were removed. |
| 1.3 | Debug/release split for ad IDs | **NOT TACKLED** | No `RequestConfiguration.Builder().setTestDeviceIds(...)` anywhere. Add real test devices in AdMob console and/or gate IDs behind build flavors so release never contains demo/test-device IDs. |
| 1.4 | AdMob account setup (payments, tax, linked app) | **CONSOLE ONLY** | Verify no account-level serving alerts. |

## 2. Consent (EEA/UK and US)

| # | Item | Status | Evidence / action |
|---|---|---|---|
| 2.1 | UMP SDK present | **TACKLED (code)** | `AdMobManager` runs `requestConsentInfoUpdate()` + `loadAndShowConsentFormIfRequired()` every launch and gates SDK init and every ad load/show on `ConsentInformation.canRequestAds()`. On consent withdrawal cached ads are cleared. |
| 2.2 | EEA/UK/Switzerland message | **CODE READY / CONSOLE ONLY** | The UMP flow handles whichever message Google returns for the device's geography. Publish a European regulations message in AdMob → Privacy & messaging, targeted at EEA+UK+CH, with the privacy policy URL. |
| 2.3 | US state regulations message | **CODE READY / CONSOLE ONLY** | UMP 3.1.0 is integrated for both message types; create and publish a US state regulations message in AdMob so US users get the opt-out flow. |
| 2.4 | Consent gating | **TACKLED (code)** | `canRequestAds()` gates `MobileAds.initialize()`, native/banner/interstitial/App Open loads and all show paths. Consent Mode defaults are configured in the AdMob message, not in app code. |
| 2.5 | `showPrivacyOptionsForm()` re-entry | **TACKLED** | Added "Privacy & ad choices" to the Library Privacy & Data sheet, visible when `getPrivacyOptionsRequirementStatus() == REQUIRED`. |
| 2.6 | Under-age-of-consent handling | **PARTIAL** | `setTagForUnderAgeOfConsent(false)` hardcoded; acceptable if app is general audience, but document it. |
| 2.7 | Consent or Pay decision | **TACKLED (by removal)** | Paywall removed (`TrialAndBillingManager` always grants Pro); ads-only. Document the decision if queried. |

## 3. Privacy policy & Data Safety

| # | Item | Status | Evidence / action |
|---|---|---|---|
| 3.1 | Public privacy policy URL | **TACKLED** | `docs/privacy-policy.html`, linked as `https://drankit2029-sys.github.io/App/privacy-policy.html`; HTTP 200 at audit time. |
| 3.2 | In-app link | **TACKLED** | `LibraryFragment.java:279` opens the URL from Privacy & Data; `strings.xml:111` holds it. |
| 3.3 | Policy content (AdMob data, EEA/UK, children, choices) | **PARTIAL** | Policy has sections on audio, storage, ads, billing, diagnostics, children and choices, and mentions EEA/UK/CH UMP. Verify it names the developer entity/app and covers AdMob's IP / AAID / App Set ID / diagnostics disclosures and US state rights. |
| 3.4 | Play Console privacy policy field | **CONSOLE ONLY** | Paste the URL in App content → Privacy policy. |
| 3.5 | Data Safety form | **CONSOLE ONLY** | `docs/play-store-listing.md` has draft answers, but the form has not been completed in Console. Cross-check against policy and actual SDK behavior. |

## 4. Play policies

| # | Item | Status | Evidence / action |
|---|---|---|---|
| 4.1 | Ads policy (no accidental clicks, no disruptive full-screen) | **PARTIAL / REVIEW** | Interstitials fire only after save/export/share with cooldown; App Open only on warm Library resume with cooldown and Studio suppression. Ads are globally muted. The fake offline house ad with a dead "Open" CTA was removed; the ad slot now hides when offline or when consent disallows ads. Still needs a recorded device journey audit for accidental-click layouts and App Open timing. |
| 4.2 | Microphone / FGS declarations | **PARTIAL** | Manifest declares `RECORD_AUDIO`, `FOREGROUND_SERVICE_MICROPHONE`, `POST_NOTIFICATIONS`, `BLUETOOTH_CONNECT`, FGS types `microphone`/`dataSync`. Need prominent in-app disclosure before the mic prompt and the FGS declaration in Play Console. Bluetooth is runtime-gated; remove if no real headset feature is shipped. |
| 4.3 | Target SDK 36 | **NOT TACKLED (BLOCKING)** | `app/build.gradle:28` `targetSdk 35`. Since 31 Aug 2026 new apps/updates must target 36; extension ended 1 Nov 2026. Bump to 36, rebuild, retest. |
| 4.4 | Content rating / IARC / target audience | **CONSOLE ONLY** | Draft "Everyone" answers exist in `docs/play-store-listing.md`; questionnaire not submitted. |
| 4.5 | App access declaration | **CONSOLE ONLY** | No login gates; declare "no access restrictions". |
| 4.6 | Developer verification / package registration | **CONSOLE ONLY** | Since 30 Sep 2026 packages must be registered under Android developer verification. Confirm `com.takeone.studio` registration and identity status. |
| 4.7 | Audio content not used for ads | **TACKLED (code)** | All DSP is on-device; network activity is ads/consent only. Policy should state recordings never leave the device. |

## 5. Technical store readiness

| # | Item | Status | Evidence / action |
|---|---|---|---|
| 5.1 | Release-signed AAB | **PARTIAL** | `app/build.gradle` reads keystore from `keystore.properties`/env and defines a release signing config. Do NOT ship the CI test-key build; produce a signed AAB with the production keystore. |
| 5.2 | Versioning | **TACKLED / REVIEW** | `versionCode 4`, `versionName 1.3.0`; bump for the store build if needed. |
| 5.3 | Store assets and metadata | **PARTIAL** | `fastlane/metadata/android/en-US/` and `store-assets/` exist; 4 listing screenshots per class captured. Localize EN-GB if targeting UK. Verify name ≤30, short description ≤80, feature graphic 1024×500. |
| 5.4 | Closed testing gate | **NOT TACKLED / CONSOLE ONLY** | Personal accounts created after 13 Nov 2023 need ≥12 testers for ≥14 days before production access. Start this early — it is calendar time. |
| 5.5 | Internal track smoke test + Ad Inspector | **CONSOLE ONLY** | Install release candidate from Play; verify consent, ads, recording, export, notifications and vitals. |
| 5.6 | AAID discipline / ad fraud | **TACKLED (code) / REVIEW** | No IMEI/SSID/MAC use for ads observed; no incentivized clicks. Confirm in the network audit. |

## Critical path (do first)

1. Set the five `TAKEONE_ADMOB_*` environment variables for the release build and add the device to AdMob test devices (blocking). Defaults are test IDs.
2. Bump `targetSdk` to 36 and rebuild (blocking).
3. Add `canRequestAds()` gating, Consent Mode defaults and privacy-options re-entry; create and publish EEA/UK **and** US messages in AdMob (blocking for ad monetization).
4. Complete Data Safety, IARC, FGS/microphone declarations, developer verification/package registration in Console.
5. Start the 12-tester/14-day closed test now; audit ad placement on a real device journey.

## Sources

- AdMob quick start / test ads / test devices: https://developers.google.com/admob/android/quick-start , https://developers.google.com/admob/android/test-ads , https://support.google.com/admob/answer/9691433
- UMP and GDPR: https://developers.google.com/admob/android/privacy , https://support.google.com/admob/answer/10113207 , https://www.google.com/about/company/user-consent-policy/
- US state messages / CCPA: https://support.google.com/admob/answer/10862202 , https://oag.ca.gov/privacy/ccpa , https://cppa.ca.gov/
- Consent Mode: https://support.google.com/google-ads/answer/10000067 , https://developers.google.com/tag-platform/security/guides/app-consent
- Privacy policy / Data Safety: https://support.google.com/googleplay/android-developer/answer/10144311 , https://support.google.com/googleplay/android-developer/answer/10787469 , https://developers.google.com/admob/android/privacy/play-data-disclosure
- Ads / FGS / sensitive permissions: https://support.google.com/googleplay/android-developer/answer/9857753 , https://support.google.com/googleplay/android-developer/answer/13392821 , https://support.google.com/googleplay/android-developer/answer/16558241
- Target API: https://support.google.com/googleplay/android-developer/answer/11926878
- Testing gate / verification: https://support.google.com/googleplay/android-developer/answer/14151465 , https://developer.android.com/developer-verification
