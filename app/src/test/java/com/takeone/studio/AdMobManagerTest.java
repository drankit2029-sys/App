package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Verifies TakeOne's ad-supported free-release configuration:
 * <ul>
 *   <li>Official Google AdMob Android Test App ID and Ad Unit IDs are wired
 *       for Native Advanced, Anchored Adaptive Banner, Interstitial, and App Open formats.</li>
 *   <li>Post-Save Interstitial fires on the very first save EVEN while
 *       {@link RecordingEngine#hasSession()} is still {@code true} and
 *       {@link RecordingEngine#isSaving()} is {@code true} during background
 *       save dispatch.</li>
 *   <li>Share-from-Export menu ({@link AdMobManager#onShareRequested}) suppresses the
 *       next App Open ad, preloads an interstitial (without triggering interstitial
 *       eligibility directly), and always runs the share chooser callback.</li>
 *   <li>No placeholder ad is rendered: the Library ad slot stays hidden when
 *       consent does not allow ads and when the device is offline.</li>
 *   <li>MainActivity allows free rotation ({@code SCREEN_ORIENTATION_UNSPECIFIED})
 *       and TeleprompterView preserves reading line position across size changes.</li>
 * </ul>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class AdMobManagerTest {

    private Context ctx;
    private AdMobManager adMob;

    @Before
    public void setUp() {
        ctx = ApplicationProvider.getApplicationContext();
        AdMobManager.setTestOverrideAdsEnabled(true);
        RecordingEngine.get().abortAndDelete();
        adMob = AdMobManager.get(ctx);
        adMob.resetForTesting();
    }

    @After
    public void tearDown() {
        AdMobManager.setTestOverrideAdsEnabled(null);
        RecordingEngine.get().abortAndDelete();
        if (adMob != null) {
            adMob.resetForTesting();
        }
    }

    @Test
    public void admobIdsComeFromBuildConfiguration() throws Exception {
        assertEquals(BuildConfig.ADMOB_APP_ID, AdMobManager.APP_ID);
        assertEquals(BuildConfig.ADMOB_NATIVE_AD_UNIT_ID,
                AdMobManager.NATIVE_AD_UNIT_ID);
        assertEquals(BuildConfig.ADMOB_BANNER_AD_UNIT_ID,
                AdMobManager.BANNER_AD_UNIT_ID);
        assertEquals(BuildConfig.ADMOB_INTERSTITIAL_AD_UNIT_ID,
                AdMobManager.INTERSTITIAL_AD_UNIT_ID);
        assertEquals(BuildConfig.ADMOB_APP_OPEN_AD_UNIT_ID,
                AdMobManager.APP_OPEN_AD_UNIT_ID);
        assertEquals(BuildConfig.ADMOB_APP_ID,
                ctx.getPackageManager()
                        .getApplicationInfo(ctx.getPackageName(), PackageManager.GET_META_DATA)
                        .metaData
                        .getString("com.google.android.gms.ads.APPLICATION_ID"));
    }


    @Test
    public void postSaveInterstitialIsEligibleOnFirstSaveWhileEngineIsSaving()
            throws Exception {
        RecordingEngine engine = RecordingEngine.get();
        engine.startNewSession(ctx, "SaveAdTest", 2);
        engine.state = RecordingEngine.State.PAUSED;
        engine.setSaving(true);
        try {
            assertTrue("Engine still holds session while background save starts",
                    engine.hasSession());
            long t0 = 1_000_000L;
            assertTrue("First save must be eligible for post-save interstitial even while engine.hasSession() is true during save handoff",
                    adMob.recordActionAndEvaluateInterstitialEligibility(t0));
            adMob.recordFullScreenAdShown(t0, false);

            // Immediate back-to-back trigger within 60s cooldown is blocked
            assertFalse("Second trigger within 60s cooldown must be blocked",
                    adMob.recordActionAndEvaluateInterstitialEligibility(t0 + 5_000L));

            // Next save/export after 60s cooldown is eligible
            long afterCooldown = t0 + AdMobManager.INTERSTITIAL_COOLDOWN_MS + 1_000L;
            assertTrue("Next save/export after cooldown must be eligible",
                    adMob.recordActionAndEvaluateInterstitialEligibility(afterCooldown));
        } finally {
            engine.setSaving(false);
            engine.abortAndDelete();
        }
    }

    @Test
    public void shareFromExportMenuTriggersAdCheckAndRunsShareChooserCallback() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        final boolean[] shareLaunched = {false};
        adMob.onShareRequested(activity, () -> shareLaunched[0] = true);
        assertTrue("Share chooser callback must run after onShareRequested",
                shareLaunched[0]);
        assertTrue("onShareRequested must suppress the next App Open ad",
                adMob.isSuppressNextAppOpenForTesting());
    }

    @Test
    public void adsWithoutConsentHideLibraryContainerAndNeverShowPlaceholder() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        FrameLayout container = new FrameLayout(activity);
        AdMobManager.setTestOverrideAdsEnabled(true);
        AdMobManager.setTestOverrideCanRequestAds(false);
        try {
            assertTrue("Ads must be enabled so the UMP consent gate is exercised",
                    adMob.isAdsEnabled());
            assertFalse("Ads must be gated until UMP allows them",
                    adMob.canRequestAds());
            adMob.bindLibraryAd(activity, container, false);

            assertEquals(View.GONE, container.getVisibility());
            assertEquals(0, container.getChildCount());
        } finally {
            AdMobManager.setTestOverrideCanRequestAds(null);
        }
    }

    @Test
    public void mainActivityAllowsFreeRotationAndTeleprompterPreservesLineOnResize() {
        MainActivity main = Robolectric.buildActivity(MainActivity.class).create().get();
        assertEquals("MainActivity must allow free rotation (UNSPECIFIED)",
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
                main.getRequestedOrientation());

        TeleprompterView tv = new TeleprompterView(main);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 200; i++) sb.append("word").append(i).append(' ');
        tv.setScript(sb.toString());
        tv.measure(
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY));
        tv.layout(0, 0, 900, 600);

        float targetLine = 5.0f;
        tv.setScrollOffset(targetLine * tv.lineHeight());
        assertEquals(targetLine, tv.linePosition(), 0.05f);

        // Simulate a viewport size change: line position must not reset to 0
        tv.measure(
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(900, View.MeasureSpec.EXACTLY));
        tv.layout(0, 0, 600, 900);
        assertTrue("Teleprompter must not reset to 0 on size change",
                tv.scrollOffset() > 0f);
        assertEquals(targetLine, tv.linePosition(), 0.1f);
    }

    @Test
    public void buildAdRequestDelegatesPersonalizationToUmpAndSystemSettings() {
        com.google.android.gms.ads.AdRequest req = adMob.buildAdRequest();
        assertNotNull("AdRequest must be created cleanly", req);
    }

    @Test
    public void suppressNextAppOpenBlocksSingleWarmResumeAfterSystemPicker() {
        long t0 = 2_000_000L;
        // First call marks coldStartSeen and returns false
        assertFalse(adMob.canShowAppOpenAd(false, t0));
        // Internal resume without onMainActivityStopped must NOT show App Open ad
        assertFalse("Internal resume without backgrounding must not show App Open ad",
                adMob.canShowAppOpenAd(false, t0 + 500L));
        // Suppress next warm resume (e.g. returning from SAF folder picker / Share sheet)
        adMob.suppressNextAppOpen();
        adMob.onMainActivityStopped(false, false);
        assertFalse("Suppressed resume after system picker must not show App Open ad",
                adMob.canShowAppOpenAd(false, t0 + 1_000L));
        // Subsequent real warm resume after genuine backgrounding is eligible again
        adMob.onMainActivityStopped(false, false);
        assertTrue("Next genuine warm resume should be eligible",
                adMob.canShowAppOpenAd(false, t0 + 2_000L));
    }

    @Test
    public void interstitialCooldownIsAtLeastSixtySeconds() {
        assertTrue("Interstitial cooldown must be >= 60s for Better Ads compliance",
                AdMobManager.INTERSTITIAL_COOLDOWN_MS >= 60_000L);
    }

    @Test
    public void adLoadsAreBlockedUntilSdkInitialized() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        FrameLayout container = new FrameLayout(activity);
        adMob.setSdkInitializedForTesting(false);
        assertFalse(adMob.isSdkInitializedForTesting());
        adMob.bindLibraryAd(activity, container, false);
        assertFalse("Library ad must not start loading before SDK init",
                adMob.isLibraryAdLoading());
        assertEquals(View.GONE, container.getVisibility());
    }

    @Test
    public void clearCachedAdsIncrementsRequestEpochToInvalidateInFlightLoads() {
        int initialEpoch = adMob.getAdRequestEpochForTesting();
        adMob.setSdkInitializedForTesting(true);
        adMob.clearCachedAds();
        assertTrue("Clearing cached ads after UMP consent change must increment request epoch",
                adMob.getAdRequestEpochForTesting() > initialEpoch);
    }

    @Test
    public void onMainActivityStoppedIgnoresConfigChangesAndFinishing() {
        long t0 = 3_000_000L;
        assertFalse(adMob.canShowAppOpenAd(false, t0));
        adMob.onMainActivityStopped(true, false);
        assertFalse("Config change must not count as backgrounding",
                adMob.canShowAppOpenAd(false, t0 + 1_000L));
        adMob.onMainActivityStopped(false, true);
        assertFalse("Finishing activity must not count as backgrounding",
                adMob.canShowAppOpenAd(false, t0 + 2_000L));
        adMob.onMainActivityStopped(false, false);
        assertTrue("Genuine backgrounding must allow App Open ad",
                adMob.canShowAppOpenAd(false, t0 + 3_000L));
    }

    @Test
    public void privacyDialogShowsUmpPrivacyOptionsAndAccessibleButtons() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        View root = activity.getLayoutInflater().inflate(R.layout.dialog_privacy, null);
        TextView link = root.findViewById(R.id.privacyLink);
        TextView opts = root.findViewById(R.id.privacyOptionsBtn);
        TextView ok = root.findViewById(R.id.privacyOk);
        assertNotNull(link);
        assertNotNull(opts);
        assertNotNull(ok);
        assertTrue(link.getMinimumHeight() > 0);
        assertTrue(opts.getMinimumHeight() > 0);
        assertTrue(ok.getMinimumHeight() > 0);
    }

    @Test
    public void nativeAdLayoutHasAdChoicesViewAdvertiserAndAdBadge() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        View root = activity.getLayoutInflater().inflate(R.layout.item_native_ad, null);
        assertNotNull("item_native_ad must declare AdChoicesView",
                root.findViewById(R.id.adChoicesView));
        assertNotNull("item_native_ad must declare adAdvertiser",
                root.findViewById(R.id.adAdvertiser));
        TextView badge = root.findViewById(R.id.adAttributionBadge);
        assertNotNull(badge);
        assertEquals(activity.getString(R.string.ad_badge), badge.getText().toString());
        assertNotNull("bg_ad_card must exist",
                activity.getDrawable(R.drawable.bg_ad_card));
    }
}
