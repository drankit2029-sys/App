# AdMob environment variables

TakeOne reads AdMob IDs at **build time** from environment variables in `app/build.gradle`. If a variable is unset, the build uses Google's official test IDs.

| Variable | Purpose | Default (Google test ID) |
| --- | --- | --- |
| `TAKEONE_ADMOB_APP_ID` | AdMob application ID; injected into `AndroidManifest.xml` via `manifestPlaceholders` | `ca-app-pub-3940256099942544~3347511713` |
| `TAKEONE_ADMOB_NATIVE_AD_UNIT_ID` | Native ad unit ID | `ca-app-pub-3940256099942544/2247696110` |
| `TAKEONE_ADMOB_BANNER_AD_UNIT_ID` | Banner ad unit ID | `ca-app-pub-3940256099942544/9214589741` |
| `TAKEONE_ADMOB_INTERSTITIAL_AD_UNIT_ID` | Interstitial ad unit ID | `ca-app-pub-3940256099942544/1033173712` |
| `TAKEONE_ADMOB_APP_OPEN_AD_UNIT_ID` | App-open ad unit ID | `ca-app-pub-3940256099942544/9257395921` |

## Assigning values locally

```bash
export TAKEONE_ADMOB_APP_ID="ca-app-pub-XXXXXXXXXXXXXXXX~YYYYYYYYYY"
export TAKEONE_ADMOB_NATIVE_AD_UNIT_ID="ca-app-pub-XXXXXXXXXXXXXXXX/1111111111"
export TAKEONE_ADMOB_BANNER_AD_UNIT_ID="ca-app-pub-XXXXXXXXXXXXXXXX/2222222222"
export TAKEONE_ADMOB_INTERSTITIAL_AD_UNIT_ID="ca-app-pub-XXXXXXXXXXXXXXXX/3333333333"
export TAKEONE_ADMOB_APP_OPEN_AD_UNIT_ID="ca-app-pub-XXXXXXXXXXXXXXXX/4444444444"

sh gradlew assembleDebug
```

## Assigning values in OpenCode

OpenCode service environment slots are configured for the same names:

```bash
opencode service set env TAKEONE_ADMOB_APP_ID "ca-app-pub-XXXXXXXXXXXXXXXX~YYYYYYYYYY"
opencode service set env TAKEONE_ADMOB_NATIVE_AD_UNIT_ID "ca-app-pub-XXXXXXXXXXXXXXXX/1111111111"
opencode service set env TAKEONE_ADMOB_BANNER_AD_UNIT_ID "ca-app-pub-XXXXXXXXXXXXXXXX/2222222222"
opencode service set env TAKEONE_ADMOB_INTERSTITIAL_AD_UNIT_ID "ca-app-pub-XXXXXXXXXXXXXXXX/3333333333"
opencode service set env TAKEONE_ADMOB_APP_OPEN_AD_UNIT_ID "ca-app-pub-XXXXXXXXXXXXXXXX/4444444444"
```

## CI / GitHub Actions

Add the same names as repository secrets and map them into the job environment:

```yaml
env:
  TAKEONE_ADMOB_APP_ID: ${{ secrets.TAKEONE_ADMOB_APP_ID }}
  TAKEONE_ADMOB_NATIVE_AD_UNIT_ID: ${{ secrets.TAKEONE_ADMOB_NATIVE_AD_UNIT_ID }}
  TAKEONE_ADMOB_BANNER_AD_UNIT_ID: ${{ secrets.TAKEONE_ADMOB_BANNER_AD_UNIT_ID }}
  TAKEONE_ADMOB_INTERSTITIAL_AD_UNIT_ID: ${{ secrets.TAKEONE_ADMOB_INTERSTITIAL_AD_UNIT_ID }}
  TAKEONE_ADMOB_APP_OPEN_AD_UNIT_ID: ${{ secrets.TAKEONE_ADMOB_APP_OPEN_AD_UNIT_ID }}
```

## Notes

- Values are baked into the APK at compile time; rebuild after changing them.
- Release-signing variables are separate: `TAKEONE_KEYSTORE_FILE`, `TAKEONE_KEYSTORE_PASSWORD`, `TAKEONE_KEY_ALIAS`, `TAKEONE_KEY_PASSWORD`.
- App package name: `com.takeone.studio` (debug builds use `com.takeone.studio.debug`).
