package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

import java.util.concurrent.atomic.AtomicInteger;

import androidx.annotation.NonNull;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleRegistry;
import androidx.test.core.app.ApplicationProvider;

import com.google.android.gms.ads.AdSize;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import java.util.function.Consumer;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowNetworkCapabilities;
import org.robolectric.shadows.ShadowSystemClock;

/**
 * Verifies cold-start entitlement gating, instant Pro ad teardown, targeted
 * {@code pendingPostSaveAdRunnable} cancellation, mid-session lapse recovery,
 * and {@code isAdsEnabled()} precedence over {@code testOverrideAdsEnabled}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class AdMobProTeardownTest {

    private Context ctx;
    private AdMobManager adMob;
    private Activity activity;

    private static final AdMobManager.UmpConsentGateway NO_OP_UMP_GATEWAY =
            new AdMobManager.UmpConsentGateway() {
                @Override
                public void requestConsentInfoUpdate(
                        @NonNull Context appContext,
                        @NonNull Activity activity,
                        @NonNull ConsentRequestParameters params,
                        @NonNull Runnable onSuccess,
                        @NonNull Consumer<Throwable> onFailure) {
                }

                @Override
                public boolean isConsentFormAvailable(@NonNull Context appContext) {
                    return false;
                }

                @Override
                public int getConsentStatus(@NonNull Context appContext) {
                    return ConsentInformation.ConsentStatus.UNKNOWN;
                }

                @Override
                public boolean canRequestAds(@NonNull Context appContext) {
                    return true;
                }

                @NonNull
                @Override
                public ConsentInformation.PrivacyOptionsRequirementStatus
                getPrivacyOptionsRequirementStatus(@NonNull Context appContext) {
                    return ConsentInformation.PrivacyOptionsRequirementStatus.NOT_REQUIRED;
                }

                @Override
                public void loadConsentForm(
                        @NonNull Context appContext,
                        @NonNull Consumer<ConsentFormHandle> onFormLoaded,
                        @NonNull Consumer<Throwable> onLoadFailure) {
                }

                @Override
                public void showPrivacyOptionsForm(
                        @NonNull Activity activity,
                        @NonNull Consumer<Throwable> onDismissed) {
                    onDismissed.accept(null);
                }
            };

    @Before
    public void setUp() {
        ctx = ApplicationProvider.getApplicationContext();
        ConnectivityManager cm = (ConnectivityManager)
                ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
        if (cm != null) {
            Network activeNetwork = cm.getActiveNetwork();
            if (activeNetwork != null) {
                NetworkCapabilities caps = ShadowNetworkCapabilities.newInstance();
                Shadows.shadowOf(caps).addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
                Shadows.shadowOf(cm).setNetworkCapabilities(activeNetwork, caps);
            }
        }
        AdMobManager.setTestOverrideAdsEnabled(true);
        adMob = AdMobManager.get(ctx);
        adMob.resetForTesting();
        adMob.setUmpConsentGatewayForTesting(NO_OP_UMP_GATEWAY);
        activity = Robolectric.buildActivity(Activity.class).setup().get();
    }

    @After
    public void tearDown() {
        RecordingEngine.get().state = RecordingEngine.State.IDLE;
        AdMobManager.setTestOverrideAdsEnabled(null);
        if (adMob != null) {
            adMob.resetForTesting();
        }
    }

    @Test
    public void coldStartEntitlementUnresolvedBlocksAdsEvenWithTestOverride() {
        adMob.setEntitlementResolvedForTesting(false);
        AdMobManager.setTestOverrideAdsEnabled(true);

        assertFalse("isAdsEnabled must be false while entitlementResolved == false",
                adMob.isAdsEnabled());
        assertFalse(adMob.canRequestAds());

        FrameLayout container = new FrameLayout(activity);
        adMob.setSdkInitializedForTesting(true);
        adMob.bindLibraryAd(activity, container, false);
        assertEquals(View.GONE, container.getVisibility());
        assertEquals(0, container.getChildCount());
        assertFalse(adMob.isLibraryAdLoading());
    }

    @Test
    public void setEntitlementResolvedTrueKeepsUmpAndAdsDormant() {
        adMob.setEntitlementResolvedForTesting(false);
        adMob.setEntitlementResolved(true, activity);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertTrue(adMob.isEntitlementResolved());
        assertTrue(adMob.isProUnlocked());
        assertFalse("Pro unlock must take precedence over testOverrideAdsEnabled",
                adMob.isAdsEnabled());
        assertFalse(adMob.canRequestAds());
        assertFalse(adMob.isSdkInitInProgressForTesting());
    }

    @Test
    public void setEntitlementResolvedFalseEnablesAdsAndDispatchesDeferredInit() {
        adMob.setEntitlementResolvedForTesting(false);
        assertFalse(adMob.isAdsEnabled());

        adMob.setEntitlementResolved(false, activity);
        assertTrue(adMob.isEntitlementResolved());
        assertFalse(adMob.isProUnlocked());
        assertTrue(adMob.isAdsEnabled());

        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(adMob.canRequestAds());
    }

    @Test
    public void setProUnlockedTrueCancelsOnlyPendingPostSaveRunnableAndTearsDownViews() {
        adMob.setEntitlementResolved(false, activity);
        adMob.setSdkInitializedForTesting(true);

        FrameLayout container = new FrameLayout(activity);
        container.addView(new View(activity));
        container.setVisibility(View.VISIBLE);
        adMob.bindLibraryAd(activity, container, false);

        // Schedule both a post-save ad runnable and an unrelated mainHandler runnable.
        adMob.onTakeSaved(activity);
        assertTrue("onTakeSaved must schedule pendingPostSaveAdRunnable",
                adMob.isPendingPostSaveAdScheduledForTesting());

        final boolean[] unrelatedRan = {false};
        adMob.postOnMainHandlerForTesting(
                () -> unrelatedRan[0] = true, 200L);

        int epochBefore = adMob.getAdRequestEpochForTesting();
        adMob.setProUnlocked(true, activity);

        assertFalse("pendingPostSaveAdRunnable must be cancelled specifically",
                adMob.isPendingPostSaveAdScheduledForTesting());
        assertTrue("adRequestEpoch must increment to invalidate in-flight loads",
                adMob.getAdRequestEpochForTesting() > epochBefore);
        assertFalse(adMob.isAdsEnabled());

        // Drain main looper: container is torn down AND unrelated runnable still executes.
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(500));
        assertTrue("Unrelated main-thread runnables must NOT be dropped",
                unrelatedRan[0]);
        assertEquals(View.GONE, container.getVisibility());
        assertEquals(0, container.getChildCount());
    }

    @Test
    public void setProUnlockedFalseRecoversMidSessionLapse() {
        adMob.onMainActivityResumed(activity, false);
        adMob.setProUnlocked(true, activity);
        assertFalse(adMob.isAdsEnabled());

        // Simulate mid-session subscription lapse with null explicit activity
        // (falls back to lastActivityRef).
        adMob.setProUnlocked(false, null);
        assertFalse(adMob.isProUnlocked());
        assertTrue(adMob.isAdsEnabled());
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue(adMob.canRequestAds());
    }

    @Test
    public void onShareRequestedRunsCallbackWithoutPreloadingWhenProUnlocked() {
        adMob.setProUnlocked(true, activity);
        final boolean[] shared = {false};
        adMob.onShareRequested(activity, () -> shared[0] = true);
        assertTrue("Share callback must still execute for Pro users", shared[0]);
        assertTrue(adMob.isSuppressNextAppOpenForTesting());
        adMob.clearSuppressNextAppOpen();
        assertFalse(adMob.isSuppressNextAppOpenForTesting());
    }

    @Test
    public void resetForTestingRestoresResolvedFreeStateForLegacyTests() {
        adMob.setProUnlocked(true, activity);
        assertFalse(adMob.isAdsEnabled());

        adMob.resetForTesting();
        assertTrue(adMob.isEntitlementResolved());
        assertFalse(adMob.isProUnlocked());
        assertTrue(adMob.isAdsEnabled());
    }

    @Test
    public void staleOlderGenerationEntitlementResolvedIsIgnoredAfterNewerProUnlock() {
        adMob.setEntitlementResolvedForTesting(false);
        adMob.setProUnlocked(true, 5L, activity);
        assertTrue(adMob.isEntitlementResolved());
        assertTrue(adMob.isProUnlocked());
        assertFalse(adMob.isAdsEnabled());

        // Stale older-generation preload resolution must be ignored.
        adMob.setEntitlementResolved(false, 2L, activity);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertTrue("Stale setEntitlementResolved(false, olderGen) must not clobber Pro unlock",
                adMob.isProUnlocked());
        assertTrue(adMob.isEntitlementResolved());
        assertFalse("Ads must remain disabled when stale older-generation update is ignored",
                adMob.isAdsEnabled());
        assertFalse(adMob.canRequestAds());

        // Newer generation still applies cleanly.
        adMob.setProUnlocked(false, 6L, activity);
        assertFalse(adMob.isProUnlocked());
        assertTrue(adMob.isAdsEnabled());
    }

    @Test
    public void isPrivacyOptionsRequiredReturnsFalseWhenUnresolvedOrProUnlocked() {
        adMob.setEntitlementResolvedForTesting(false);
        assertFalse("isPrivacyOptionsRequired must be false while entitlementResolved == false",
                adMob.isPrivacyOptionsRequired());

        adMob.setEntitlementResolved(true, activity);
        assertTrue(adMob.isEntitlementResolved());
        assertTrue(adMob.isProUnlocked());
        assertFalse("isPrivacyOptionsRequired must be false when proUnlocked == true",
                adMob.isPrivacyOptionsRequired());

        adMob.setEntitlementResolved(false, activity);
        adMob.setProUnlocked(true, activity);
        assertTrue(adMob.isProUnlocked());
        assertFalse("isPrivacyOptionsRequired must remain false after mid-session Pro unlock",
                adMob.isPrivacyOptionsRequired());
    }

    @Test
    public void clearCachedAdsFollowedByOnLibraryDestroyedCancelsHideAnimAndDestroysOnce() {
        adMob.setEntitlementResolved(false, activity);
        adMob.setSdkInitializedForTesting(true);

        final View adChild = new View(activity);
        final AtomicInteger removeCount = new AtomicInteger(0);
        FrameLayout container = new FrameLayout(activity) {
            @Override
            public void removeView(View view) {
                if (view == adChild) {
                    removeCount.incrementAndGet();
                }
                super.removeView(view);
            }
        };
        container.setLayoutParams(new ViewGroup.MarginLayoutParams(400, 120));
        container.addView(adChild);
        activity.setContentView(container);
        container.measure(
                View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(120, View.MeasureSpec.EXACTLY));
        container.layout(0, 0, 400, 120);
        container.setVisibility(View.VISIBLE);
        adMob.setLibraryAdLoadedForTesting(true);

        adMob.bindLibraryAd(activity, container, false);
        container.setVisibility(View.VISIBLE);
        container.layout(0, 0, 400, 120);

        adMob.clearCachedAds();
        Object animTag = container.getTag(R.id.tag_ad_height_anim);
        assertNotNull("Expected in-flight hide animation tag after clearCachedAds()", animTag);
        assertTrue("Expected ValueAnimator on tag_ad_height_anim",
                animTag instanceof ValueAnimator);
        assertEquals("Captured ad view should not be removed before hide animation ends or cancels",
                0, removeCount.get());

        // Destroy library while hide animation is still in-flight.
        adMob.onLibraryDestroyed();
        assertNull("onLibraryDestroyed() must cancel in-flight hide animation and clear tag",
                container.getTag(R.id.tag_ad_height_anim));
        assertEquals("Captured ad view must be destroyed/removed exactly once",
                1, removeCount.get());
        assertEquals(0, container.getChildCount());

        // Drain main looper past hide animation duration to verify no double-destroy.
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(300));
        assertEquals("Captured ad view must NOT be double-destroyed after looper drain",
                1, removeCount.get());
        assertNull(container.getTag(R.id.tag_ad_height_anim));
    }

    @Test
    public void bindLibraryAdWhileLibraryPausedSkipsLoadAndKeepsContainerHidden() {
        adMob.setEntitlementResolved(false, activity);
        adMob.setSdkInitializedForTesting(true);
        adMob.onLibraryPaused();

        FrameLayout container = new FrameLayout(activity);
        container.setVisibility(View.VISIBLE);
        adMob.bindLibraryAd(activity, container, false);

        assertFalse("bindLibraryAd must not start loading while libraryPaused == true",
                adMob.isLibraryAdLoading());
        assertEquals("Container must remain hidden while libraryPaused == true",
                View.GONE, container.getVisibility());
        assertEquals(0, container.getChildCount());
    }

    @Test
    public void billingInAppMessageBlocksAppOpenAndStopFlagWith180sFailsafeExpiry() {
        adMob.setEntitlementResolved(false, activity);
        // Consume cold start.
        assertFalse(adMob.canShowAppOpenAd(false, 1_000_000L));

        // While Play transactional in-app message is showing, onMainActivityStopped must not mark backgrounded.
        adMob.setBillingInAppMessageShowing(true);
        assertTrue(adMob.isBillingInAppMessageShowingActive());
        adMob.onMainActivityStopped(false, false);
        assertFalse("onMainActivityStopped must ignore stops during Play billing in-app message",
                adMob.isWasBackgroundedForTesting());

        // Even if backgrounded before billing in-app message opened, canShowAppOpenAd must be blocked.
        adMob.setBillingInAppMessageShowing(false);
        adMob.onMainActivityStopped(false, false);
        assertTrue(adMob.isWasBackgroundedForTesting());
        adMob.setBillingInAppMessageShowing(true);
        assertFalse("App Open must be blocked while Play billing in-app message is showing",
                adMob.canShowAppOpenAd(false, 1_000_000L));

        // Advance SystemClock past 180s failsafe: flag must auto-expire so ads recover.
        ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(181));
        assertFalse("Billing in-app message flag must auto-expire after 180s failsafe",
                adMob.isBillingInAppMessageShowingActive());
        adMob.onMainActivityStopped(false, false);
        assertTrue("After 180s failsafe expiry, warm-resume App Open must be allowed again",
                adMob.canShowAppOpenAd(false, 1_000_000L));
    }

    @Test
    public void canShowAppOpenAdEnforcesAllLifecycleModalAndCooldownGuards() {
        adMob.setEntitlementResolved(false, activity);
        long now = 10_000_000L;

        // 1. Cold start is always skipped.
        assertFalse("Cold start must never show App Open ad",
                adMob.canShowAppOpenAd(false, now));

        // 2. Without a real background transition, App Open is blocked.
        assertFalse("Foreground resume without backgrounding must not show App Open ad",
                adMob.canShowAppOpenAd(false, now));

        // 3. inStudio == true blocks App Open.
        adMob.onMainActivityStopped(false, false);
        assertFalse("App Open must be blocked in Studio",
                adMob.canShowAppOpenAd(true, now));

        // 4. suppressNextAppOpen blocks once and self-clears.
        adMob.onMainActivityStopped(false, false);
        adMob.suppressNextAppOpen();
        assertFalse("suppressNextAppOpen must block warm-resume App Open",
                adMob.canShowAppOpenAd(false, now));
        assertFalse(adMob.isSuppressNextAppOpenForTesting());

        // 5. umpFormShowing blocks App Open.
        adMob.onMainActivityStopped(false, false);
        adMob.setUmpFormShowingForTesting(true);
        assertFalse("umpFormShowing must block App Open",
                adMob.canShowAppOpenAd(false, now));
        adMob.setUmpFormShowingForTesting(false);

        // 6. Eligible warm resume succeeds when all guards clear.
        adMob.onMainActivityStopped(false, false);
        assertTrue("Eligible warm resume in Library must allow App Open",
                adMob.canShowAppOpenAd(false, now));

        // 7. 60s full-screen cooldown blocks App Open after an interstitial.
        adMob.recordFullScreenAdShown(now, false);
        adMob.onMainActivityStopped(false, false);
        assertFalse("App Open must respect 60s full-screen cooldown",
                adMob.canShowAppOpenAd(false, now + AdMobManager.INTERSTITIAL_COOLDOWN_MS - 1_000L));
        adMob.onMainActivityStopped(false, false);
        assertTrue("App Open must be allowed after 60s full-screen cooldown expires",
                adMob.canShowAppOpenAd(false, now + AdMobManager.INTERSTITIAL_COOLDOWN_MS + 1_000L));

        // 8. 10-minute App Open cooldown blocks back-to-back App Open ads.
        long appOpenShownAt = now + AdMobManager.INTERSTITIAL_COOLDOWN_MS + 1_000L;
        adMob.recordFullScreenAdShown(appOpenShownAt, true);
        adMob.onMainActivityStopped(false, false);
        assertFalse("App Open must respect 10-minute App Open cooldown",
                adMob.canShowAppOpenAd(false, appOpenShownAt + AdMobManager.APP_OPEN_COOLDOWN_MS - 1_000L));
        adMob.onMainActivityStopped(false, false);
        assertTrue("App Open must be allowed once 10-minute cooldown expires",
                adMob.canShowAppOpenAd(false, appOpenShownAt + AdMobManager.APP_OPEN_COOLDOWN_MS + 1_000L));
    }

    @Test
    public void recordActionAndEvaluateInterstitialEligibilityEnforcesCooldownAndCaptureGuards() {
        adMob.setEntitlementResolved(false, activity);
        long now = 5_000_000L;

        // 1. Audio playback blocks interstitial eligibility.
        adMob.setAudioPlaybackActive(true);
        assertFalse("Interstitial must be blocked while audio playback is active",
                adMob.recordActionAndEvaluateInterstitialEligibility(now));
        adMob.setAudioPlaybackActive(false);

        // 2. Active microphone capture blocks interstitial eligibility.
        RecordingEngine.get().state = RecordingEngine.State.RECORDING;
        try {
            assertFalse("Interstitial must be blocked while actively recording",
                    adMob.recordActionAndEvaluateInterstitialEligibility(now));
        } finally {
            RecordingEngine.get().state = RecordingEngine.State.IDLE;
        }

        // 3. Eligible when idle and outside cooldown.
        assertTrue("Completed action when idle must be eligible for interstitial",
                adMob.recordActionAndEvaluateInterstitialEligibility(now));

        // 4. 60-second cooldown blocks back-to-back interstitials and allows once expired.
        adMob.recordFullScreenAdShown(now, false);
        assertFalse("Interstitial must be blocked within 60s cooldown",
                adMob.recordActionAndEvaluateInterstitialEligibility(
                        now + AdMobManager.INTERSTITIAL_COOLDOWN_MS - 1_000L));
        assertTrue("Interstitial must be allowed once 60s cooldown expires",
                adMob.recordActionAndEvaluateInterstitialEligibility(
                        now + AdMobManager.INTERSTITIAL_COOLDOWN_MS + 1_000L));
    }

    @Test
    public void initDefersWhenStudioOrRecordingActiveAndPrivacyFormGuardsDestroyedActivity() {
        adMob.setStudioActive(true);
        adMob.setEntitlementResolved(false, activity);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        adMob.init(activity);
        assertFalse("init() must defer and reset sdkInitInProgress while Studio is active",
                adMob.isSdkInitInProgressForTesting());
        int initAttemptsBeforeLeaveStudio = adMob.getInitAttemptsForTesting();
        adMob.setStudioActive(false);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue("Leaving Studio after deferred init must trigger recovery init()",
                adMob.getInitAttemptsForTesting() > initAttemptsBeforeLeaveStudio);
        adMob.setSdkInitInProgressForTesting(false);

        RecordingEngine.get().state = RecordingEngine.State.RECORDING;
        try {
            adMob.init(activity);
            assertFalse("init() must defer and reset sdkInitInProgress while recording",
                    adMob.isSdkInitInProgressForTesting());
        } finally {
            RecordingEngine.get().state = RecordingEngine.State.IDLE;
        }

        // A-03: finishing activity returns false immediately without clearing suppressNextAppOpen.
        adMob.suppressNextAppOpen();
        activity.finish();
        final boolean[] callbackResult = {true};
        adMob.showPrivacyOptionsForm(activity, ok -> callbackResult[0] = ok);
        assertFalse("Finishing activity must fail privacy options form early with false",
                callbackResult[0]);
        assertTrue("showPrivacyOptionsForm failure must preserve unrelated suppressNextAppOpen",
                adMob.isSuppressNextAppOpenForTesting());
    }

    public static class LifecycleTestActivity extends Activity implements LifecycleOwner {
        private final LifecycleRegistry lifecycleRegistry = new LifecycleRegistry(this);

        @NonNull
        @Override
        public Lifecycle getLifecycle() {
            return lifecycleRegistry;
        }

        void setLifecycleState(@NonNull Lifecycle.State state) {
            lifecycleRegistry.setCurrentState(state);
        }
    }

    @Test
    public void onMainActivityResumedHandlesStartedLifecycleAndDefersRecoveryInitUntilResumed() {
        LifecycleTestActivity lifecycleActivity =
                Robolectric.buildActivity(LifecycleTestActivity.class).setup().get();
        lifecycleActivity.setLifecycleState(Lifecycle.State.STARTED);

        adMob.setEntitlementResolved(false, lifecycleActivity);
        // Drain any runnable posted by setEntitlementResolved while still STARTED (init defers).
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        int initAttemptsBefore = adMob.getInitAttemptsForTesting();
        assertFalse("coldStartSeen should start false before first resume",
                adMob.isColdStartSeenForTesting());

        // Simulate MainActivity.onResume() when AppCompatActivity Lifecycle is still STARTED.
        adMob.onMainActivityResumed(lifecycleActivity, false);
        assertTrue("coldStartSeen must be consumed even when Lifecycle is STARTED during onResume()",
                adMob.isColdStartSeenForTesting());
        assertEquals("Recovery init() must be deferred via mainHandler instead of running synchronously in STARTED",
                initAttemptsBefore, adMob.getInitAttemptsForTesting());

        // Advance Lifecycle to RESUMED (as ReportFragment dispatches ON_RESUME after onResume returns).
        lifecycleActivity.setLifecycleState(Lifecycle.State.RESUMED);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue("Deferred recovery init() must execute once Lifecycle reaches RESUMED",
                adMob.getInitAttemptsForTesting() > initAttemptsBefore);

        // Simulate genuine backgrounding followed by warm-resume while Lifecycle is STARTED.
        adMob.setSdkInitInProgressForTesting(false);
        adMob.setSdkInitializedForTesting(true);
        adMob.onMainActivityStopped(false, false);
        assertTrue("onMainActivityStopped must mark wasBackgrounded",
                adMob.isWasBackgroundedForTesting());

        lifecycleActivity.setLifecycleState(Lifecycle.State.STARTED);
        adMob.onMainActivityResumed(lifecycleActivity, false);
        assertFalse("Warm-resume must process and consume wasBackgrounded even while Lifecycle is STARTED",
                adMob.isWasBackgroundedForTesting());
    }

    @Test
    public void bindLibraryAdInStudioWithAlreadyLoadedBannerPreservesBindEpoch() {
        adMob.setEntitlementResolved(false, activity);
        adMob.setSdkInitializedForTesting(true);

        FrameLayout container = new FrameLayout(activity);
        container.addView(new View(activity));
        container.setVisibility(View.VISIBLE);
        adMob.setLibraryAdLoadedForTesting(true);
        adMob.setLibraryAdLoadingForTesting(false);

        int epochBefore = adMob.getLibraryBindEpochForTesting();

        // Entering Studio with an already-loaded banner pauses/hides without bumping libraryBindEpoch.
        adMob.setStudioActive(true);
        adMob.bindLibraryAd(activity, container, false);
        assertEquals("bindLibraryAd in Studio with already-loaded banner must NOT bump libraryBindEpoch",
                epochBefore, adMob.getLibraryBindEpochForTesting());
        assertEquals(View.GONE, container.getVisibility());

        // Leaving Studio re-shows the live banner with the same valid bindEpoch.
        adMob.setStudioActive(false);
        adMob.bindLibraryAd(activity, container, false);
        assertEquals("Returning from Studio must keep the live banner's libraryBindEpoch valid",
                epochBefore, adMob.getLibraryBindEpochForTesting());
        assertEquals(View.VISIBLE, container.getVisibility());

        // In contrast, an in-flight load during Studio MUST bump libraryBindEpoch and clear loading.
        adMob.setLibraryAdLoadingForTesting(true);
        adMob.setStudioActive(true);
        adMob.bindLibraryAd(activity, container, false);
        assertEquals("In-flight load during Studio must bump libraryBindEpoch to invalidate it",
                epochBefore + 1, adMob.getLibraryBindEpochForTesting());
        assertFalse(adMob.isLibraryAdLoading());
    }

    public static class FocusedTestActivity extends Activity {
        @Override
        public boolean hasWindowFocus() {
            return true;
        }
    }

    @Test
    public void trackedModalDialogSuppressesPostActionInterstitialAndAllowsAfterDismiss() {
        FocusedTestActivity focusedActivity =
                Robolectric.buildActivity(FocusedTestActivity.class).setup().get();
        adMob.setEntitlementResolved(false, focusedActivity);
        adMob.setSdkInitializedForTesting(true);

        assertFalse(AdMobManager.hasShowingModal(focusedActivity));

        Dialog modal = new Dialog(focusedActivity);
        PaneModalHelper.centerOverPane(modal, (View) null, false);
        modal.show();
        try {
            assertTrue("Showing tracked Dialog must be reported by hasShowingModal",
                    AdMobManager.hasShowingModal(focusedActivity));

            // Even when Activity reports window focus, the tracked modal must suppress
            // maybeShowPostActionInterstitial() before action-count evaluation.
            adMob.onExportCompleted(focusedActivity);
            int actionsWhileModalOpen = ctx.getSharedPreferences("takeone", Context.MODE_PRIVATE)
                    .getInt(AdMobManager.KEY_AD_COMPLETED_ACTIONS, 0);
            assertEquals("Post-action interstitial must be suppressed while a tracked modal Dialog is showing",
                    0, actionsWhileModalOpen);
        } finally {
            if (modal.isShowing()) {
                modal.dismiss();
            }
        }

        assertFalse("Dismissing tracked Dialog must clear hasShowingModal",
                AdMobManager.hasShowingModal(focusedActivity));
        adMob.onExportCompleted(focusedActivity);
        int actionsAfterDismiss = ctx.getSharedPreferences("takeone", Context.MODE_PRIVATE)
                .getInt(AdMobManager.KEY_AD_COMPLETED_ACTIONS, 0);
        assertEquals("Post-action interstitial evaluation must resume after modal Dialog is dismissed",
                1, actionsAfterDismiss);
    }

    @Test
    public void showPrivacyOptionsFormRejectsReentryWhenUmpFormAlreadyShowing() {
        adMob.setEntitlementResolved(false, activity);
        adMob.setUmpFormShowingForTesting(true);

        final boolean[] callbackResult = {true};
        adMob.showPrivacyOptionsForm(activity, ok -> callbackResult[0] = ok);

        assertFalse("showPrivacyOptionsForm must return false when a UMP form is already showing",
                callbackResult[0]);
        assertTrue("Rejecting re-entrant showPrivacyOptionsForm must preserve active umpFormShowing",
                adMob.isUmpFormShowing());
    }

    @Test
    public void unregisterModalDialogTriggersRecoveryInitWhenNoOtherModalShowing() {
        adMob.setEntitlementResolved(false, activity);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        adMob.setSdkInitializedForTesting(false);
        adMob.setSdkInitInProgressForTesting(false);

        Dialog firstModal = new Dialog(activity);
        Dialog secondModal = new Dialog(activity);
        AdMobManager.registerModalDialog(firstModal);
        AdMobManager.registerModalDialog(secondModal);
        firstModal.show();
        secondModal.show();
        try {
            int initAttemptsBefore = adMob.getInitAttemptsForTesting();

            // Dismissing one modal while another tracked modal is still showing must not trigger recovery.
            firstModal.dismiss();
            AdMobManager.unregisterModalDialog(firstModal);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertEquals("Recovery init() must wait until all tracked modal dialogs are dismissed",
                    initAttemptsBefore, adMob.getInitAttemptsForTesting());

            // Dismissing and unregistering the last tracked modal must post recovery init().
            secondModal.dismiss();
            AdMobManager.unregisterModalDialog(secondModal);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue("Dismissing the last tracked modal dialog must trigger recovery init()",
                    adMob.getInitAttemptsForTesting() > initAttemptsBefore);
        } finally {
            if (firstModal.isShowing()) firstModal.dismiss();
            if (secondModal.isShowing()) secondModal.dismiss();
            AdMobManager.unregisterModalDialog(firstModal);
            AdMobManager.unregisterModalDialog(secondModal);
        }
    }

    @Test
    public void paneModalHelperDismissUnregistersModalAndTriggersRecoveryInit() {
        adMob.setEntitlementResolved(false, activity);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        adMob.setSdkInitializedForTesting(false);
        adMob.setSdkInitInProgressForTesting(false);

        Dialog modal = new Dialog(activity);
        modal.show();
        PaneModalHelper.centerOverPane(modal, (View) null);
        // Second call verifies deduplicated attach listener registration.
        PaneModalHelper.centerOverPane(modal, (View) null);
        try {
            int initAttemptsBefore = adMob.getInitAttemptsForTesting();

            // Normal dismiss alone (without manual unregisterModalDialog) must unregister and recover init().
            modal.dismiss();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse("Dismissed PaneModalHelper dialog must no longer be tracked as showing",
                    AdMobManager.hasShowingModal(activity));
            assertTrue("Normal PaneModalHelper modal dismiss must trigger recovery init()",
                    adMob.getInitAttemptsForTesting() > initAttemptsBefore);
        } finally {
            if (modal.isShowing()) modal.dismiss();
            AdMobManager.unregisterModalDialog(modal);
        }
    }

    @Test
    public void setAudioPlaybackActiveFalseTriggersDeferredRecoveryInit() {
        adMob.setEntitlementResolved(false, activity);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        adMob.setAudioPlaybackActive(true);
        adMob.setSdkInitializedForTesting(false);
        adMob.setSdkInitInProgressForTesting(false);

        int initAttemptsBefore = adMob.getInitAttemptsForTesting();

        // Active Library audio playback must suppress consent/SDK init().
        adMob.init(activity);
        assertEquals("Active audio playback must suppress consent/SDK init()",
                initAttemptsBefore, adMob.getInitAttemptsForTesting());

        // Stopping audio playback must post deferred recovery init().
        adMob.setAudioPlaybackActive(false);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertTrue("Stopping audio playback must trigger deferred recovery init()",
                adMob.getInitAttemptsForTesting() > initAttemptsBefore);
    }

    @Test
    public void computeAnchoredAdaptiveSizeEnforces280dpFloorAndReturnsSizeAtOrAbove280dp() {
        float density = activity.getResources().getDisplayMetrics().density;
        if (density <= 0f) density = 1f;

        FrameLayout narrowContainer = new FrameLayout(activity);
        int narrowPx = Math.round(240f * density);
        narrowContainer.layout(0, 0, narrowPx, 100);
        assertNull("Container narrower than 280dp must return null adaptive AdSize",
                adMob.computeAnchoredAdaptiveSize(activity, narrowContainer));

        FrameLayout wideContainer = new FrameLayout(activity);
        int widePx = Math.round(360f * density);
        wideContainer.layout(0, 0, widePx, 100);
        AdSize wideSize = adMob.computeAnchoredAdaptiveSize(activity, wideContainer);
        assertNotNull("Container at or above 280dp must return a non-null adaptive AdSize",
                wideSize);
    }

    @Test
    @Config(qualifiers = "w840dp-h560dp")
    public void computeAnchoredAdaptiveSizeReturnsNullForUnmeasuredTwoPaneContainer() {
        MainActivity main = Robolectric.buildActivity(MainActivity.class).create().get();
        assertTrue("MainActivity must be in two-pane mode under w840dp-h560dp",
                main.isTwoPane());

        FrameLayout unmeasuredContainer = new FrameLayout(main);
        assertEquals(0, unmeasuredContainer.getWidth());
        assertNull("Unmeasured container in two-pane mode must return null instead of full-window width",
                adMob.computeAnchoredAdaptiveSize(main, unmeasuredContainer));
    }

    public static class FocusToggleLifecycleActivity extends LifecycleTestActivity {
        private boolean windowFocused = true;

        @Override
        public boolean hasWindowFocus() {
            return windowFocused;
        }

        void setWindowFocused(boolean focused) {
            this.windowFocused = focused;
        }
    }

    @Test
    public void showCheckAbortPreservesNewlyArmedSuppressNextAppOpenAndPreExistingFastPaths() {
        FocusToggleLifecycleActivity act =
                Robolectric.buildActivity(FocusToggleLifecycleActivity.class).setup().get();
        act.setLifecycleState(Lifecycle.State.RESUMED);
        act.setWindowFocused(true);

        adMob.setEntitlementResolved(false, act);
        adMob.setSdkInitializedForTesting(true);
        adMob.setAppOpenAdAvailableForTesting(true);
        // Consume cold start.
        assertFalse(adMob.canShowAppOpenAd(false, 1_000_000L));

        // 1. Focus loss during the 120 ms showCheck window must preserve newly armed suppressNextAppOpen.
        adMob.onMainActivityStopped(false, false);
        adMob.onMainActivityResumed(act, false);
        assertTrue("Warm resume with cached App Open ad must schedule deferred showCheck",
                adMob.isPendingAppOpenAdScheduledForTesting());

        adMob.suppressNextAppOpen();
        act.setWindowFocused(false);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(150));

        assertFalse(adMob.isPendingAppOpenAdScheduledForTesting());
        assertFalse(adMob.isWasBackgroundedForTesting());
        assertTrue("Focus-loss abort in showCheck must NOT wipe newly armed suppressNextAppOpen",
                adMob.isSuppressNextAppOpenForTesting());

        // 2. Lifecycle pause before onStop() during the 120 ms showCheck window must also preserve it.
        adMob.clearSuppressNextAppOpen();
        act.setWindowFocused(true);
        adMob.onMainActivityStopped(false, false);
        adMob.onMainActivityResumed(act, false);
        assertTrue(adMob.isPendingAppOpenAdScheduledForTesting());

        adMob.suppressNextAppOpen();
        act.setLifecycleState(Lifecycle.State.STARTED);
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(150));

        assertFalse(adMob.isPendingAppOpenAdScheduledForTesting());
        assertFalse(adMob.isWasBackgroundedForTesting());
        assertTrue("Pause abort in showCheck must NOT wipe newly armed suppressNextAppOpen",
                adMob.isSuppressNextAppOpenForTesting());

        // 3. Subsequent warm resume with pre-existing suppressNextAppOpen consumes it immediately on the fast path.
        act.setLifecycleState(Lifecycle.State.RESUMED);
        adMob.onMainActivityStopped(false, false);
        adMob.onMainActivityResumed(act, false);
        assertFalse("Pre-existing suppressNextAppOpen must take fast path without scheduling showCheck",
                adMob.isPendingAppOpenAdScheduledForTesting());
        assertFalse("Pre-existing suppressNextAppOpen must be consumed immediately on resume",
                adMob.isSuppressNextAppOpenForTesting());
        assertFalse(adMob.isWasBackgroundedForTesting());
    }

    @Test
    public void topPopupSetsNotFocusableAndDoesNotBlockForegroundPostActionAds() {
        FocusToggleLifecycleActivity act =
                Robolectric.buildActivity(FocusToggleLifecycleActivity.class).setup().get();
        act.setLifecycleState(Lifecycle.State.RESUMED);
        act.setWindowFocused(true);

        adMob.setEntitlementResolved(false, act);
        adMob.setSdkInitializedForTesting(true);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        Dialog popup = OptionsSheet.showResult(act, true, "Take saved", null, null);
        try {
            assertNotNull("Top popup dialog must be created", popup);
            assertNotNull("Top popup dialog must have a Window", popup.getWindow());
            int flags = popup.getWindow().getAttributes().flags;
            assertTrue("Top popup must set FLAG_NOT_FOCUSABLE so it never steals Activity window focus",
                    (flags & WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0);
            assertTrue("Top popup must set FLAG_NOT_TOUCH_MODAL so outside touches pass through",
                    (flags & WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) != 0);

            assertTrue("Focused Activity must remain in foreground while top popup is showing",
                    AdMobManager.isActivityInForeground(act));
            assertFalse("Non-blocking top popup must not register as a blocking modal dialog",
                    AdMobManager.hasShowingModal(act));

            android.content.SharedPreferences prefs =
                    ctx.getSharedPreferences("takeone", Context.MODE_PRIVATE);
            int actionsBefore = prefs.getInt(AdMobManager.KEY_AD_COMPLETED_ACTIONS, 0);

            adMob.onTakeSaved(act);
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(400));
            assertTrue("Top popup must still be showing during 350ms post-save window",
                    popup.isShowing());
            int actionsAfterSave = prefs.getInt(AdMobManager.KEY_AD_COMPLETED_ACTIONS, 0);
            assertEquals("onTakeSaved must proceed past foreground gate while top popup is showing",
                    actionsBefore + 1, actionsAfterSave);

            adMob.onExportCompleted(act);
            int actionsAfterExport = prefs.getInt(AdMobManager.KEY_AD_COMPLETED_ACTIONS, 0);
            assertEquals("onExportCompleted must proceed past foreground gate while top popup is showing",
                    actionsAfterSave + 1, actionsAfterExport);
        } finally {
            OptionsSheet.dismissTopPopupIfShowing();
        }
    }

    @Test
    public void umpDeniedCanRequestAdsFalseResolvesSessionWithoutRetriggerLoop() {
        FocusToggleLifecycleActivity act =
                Robolectric.buildActivity(FocusToggleLifecycleActivity.class).setup().get();
        act.setLifecycleState(Lifecycle.State.RESUMED);
        act.setWindowFocused(true);

        AtomicInteger consentUpdateCalls = new AtomicInteger(0);
        adMob.setUmpConsentGatewayForTesting(new AdMobManager.UmpConsentGateway() {
            @Override
            public void requestConsentInfoUpdate(
                    @NonNull Context appContext,
                    @NonNull Activity activity,
                    @NonNull ConsentRequestParameters params,
                    @NonNull Runnable onSuccess,
                    @NonNull Consumer<Throwable> onFailure) {
                consentUpdateCalls.incrementAndGet();
                onSuccess.run();
            }

            @Override
            public boolean isConsentFormAvailable(@NonNull Context appContext) {
                return false;
            }

            @Override
            public int getConsentStatus(@NonNull Context appContext) {
                return ConsentInformation.ConsentStatus.OBTAINED;
            }

            @Override
            public boolean canRequestAds(@NonNull Context appContext) {
                return false;
            }

            @NonNull
            @Override
            public ConsentInformation.PrivacyOptionsRequirementStatus
            getPrivacyOptionsRequirementStatus(@NonNull Context appContext) {
                return ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
            }

            @Override
            public void loadConsentForm(
                    @NonNull Context appContext,
                    @NonNull Consumer<ConsentFormHandle> onFormLoaded,
                    @NonNull Consumer<Throwable> onLoadFailure) {
                onLoadFailure.accept(new RuntimeException("unexpected loadConsentForm"));
            }

            @Override
            public void showPrivacyOptionsForm(
                    @NonNull Activity activity,
                    @NonNull Consumer<Throwable> onDismissed) {
                onDismissed.accept(null);
            }
        });

        adMob.init(act);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("Initial UMP consent check must run once", 1, consentUpdateCalls.get());
        assertTrue("UMP session must be marked resolved even when canRequestAds() == false",
                adMob.isConsentSessionResolvedForTesting());
        assertFalse("Ads SDK must NOT initialize when canRequestAds() == false",
                adMob.isSdkInitializedForTesting());
        assertFalse("canRequestAds() must reflect UMP denial", adMob.canRequestAds());

        // Routine UI/lifecycle events must NOT re-trigger requestConsentInfoUpdate().
        Dialog modal = new Dialog(act);
        AdMobManager.registerModalDialog(modal);
        AdMobManager.unregisterModalDialog(modal);
        adMob.setStudioActive(true);
        adMob.setStudioActive(false);
        adMob.setLibraryAudioPlaybackActive(true);
        adMob.setLibraryAudioPlaybackActive(false);
        adMob.setBillingInAppMessageShowing(true);
        adMob.setBillingInAppMessageShowing(false);
        adMob.onMainActivityResumed(act, false);
        adMob.triggerNetworkReconnectedForTesting();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("Routine dismissals, Studio exits, audio stops, and resumes must not re-trigger UMP",
                1, consentUpdateCalls.get());
        assertFalse(adMob.isSdkInitializedForTesting());
    }

    @Test
    public void umpErrorAppliesExponentialBackoffAndClearsOnNetworkReconnect() {
        FocusToggleLifecycleActivity act =
                Robolectric.buildActivity(FocusToggleLifecycleActivity.class).setup().get();
        act.setLifecycleState(Lifecycle.State.RESUMED);
        act.setWindowFocused(true);

        AtomicInteger consentUpdateCalls = new AtomicInteger(0);
        adMob.setUmpConsentGatewayForTesting(new AdMobManager.UmpConsentGateway() {
            @Override
            public void requestConsentInfoUpdate(
                    @NonNull Context appContext,
                    @NonNull Activity activity,
                    @NonNull ConsentRequestParameters params,
                    @NonNull Runnable onSuccess,
                    @NonNull Consumer<Throwable> onFailure) {
                consentUpdateCalls.incrementAndGet();
                onFailure.accept(new RuntimeException("Simulated offline UMP failure"));
            }

            @Override
            public boolean isConsentFormAvailable(@NonNull Context appContext) {
                return false;
            }

            @Override
            public int getConsentStatus(@NonNull Context appContext) {
                return ConsentInformation.ConsentStatus.UNKNOWN;
            }

            @Override
            public boolean canRequestAds(@NonNull Context appContext) {
                return false;
            }

            @NonNull
            @Override
            public ConsentInformation.PrivacyOptionsRequirementStatus
            getPrivacyOptionsRequirementStatus(@NonNull Context appContext) {
                return ConsentInformation.PrivacyOptionsRequirementStatus.NOT_REQUIRED;
            }

            @Override
            public void loadConsentForm(
                    @NonNull Context appContext,
                    @NonNull Consumer<ConsentFormHandle> onFormLoaded,
                    @NonNull Consumer<Throwable> onLoadFailure) {
                onLoadFailure.accept(new RuntimeException("unexpected"));
            }

            @Override
            public void showPrivacyOptionsForm(
                    @NonNull Activity activity,
                    @NonNull Consumer<Throwable> onDismissed) {
                onDismissed.accept(null);
            }
        });

        adMob.init(act);
        assertEquals(1, consentUpdateCalls.get());
        assertFalse(adMob.isConsentSessionResolvedForTesting());
        assertEquals(1, adMob.getConsentErrorAttemptsForTesting());
        assertTrue(adMob.getConsentErrorBackoffUntilElapsedMsForTesting()
                > android.os.SystemClock.elapsedRealtime());

        // Subsequent init() calls inside the 15s backoff window must NOT spin UMP.
        adMob.init(act);
        ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(5));
        adMob.init(act);
        assertEquals("init() within UMP error backoff window must not spin requestConsentInfoUpdate",
                1, consentUpdateCalls.get());

        // Advancing past the 15s backoff window allows a single retry (now backed off to 30s).
        ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(11));
        adMob.init(act);
        assertEquals(2, consentUpdateCalls.get());
        assertEquals(2, adMob.getConsentErrorAttemptsForTesting());

        // Still throttled inside the 30s backoff window.
        ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(10));
        adMob.init(act);
        assertEquals(2, consentUpdateCalls.get());

        // Network reconnect after offline UMP failure clears backoff and retries once cleanly.
        adMob.triggerNetworkReconnectedForTesting();
        assertEquals("Network reconnect must clear UMP error backoff and retry once",
                3, consentUpdateCalls.get());
    }

    @Test
    public void asyncUmpNoFormCallbackWhileStudioActiveDefersSdkInitUntilStudioExitWithoutRecallingUmp() {
        FocusToggleLifecycleActivity act =
                Robolectric.buildActivity(FocusToggleLifecycleActivity.class).setup().get();
        act.setLifecycleState(Lifecycle.State.RESUMED);
        act.setWindowFocused(true);

        AtomicInteger consentUpdateCalls = new AtomicInteger(0);
        final Runnable[] pendingOnSuccess = {null};
        adMob.setUmpConsentGatewayForTesting(new AdMobManager.UmpConsentGateway() {
            @Override
            public void requestConsentInfoUpdate(
                    @NonNull Context appContext,
                    @NonNull Activity activity,
                    @NonNull ConsentRequestParameters params,
                    @NonNull Runnable onSuccess,
                    @NonNull Consumer<Throwable> onFailure) {
                consentUpdateCalls.incrementAndGet();
                pendingOnSuccess[0] = onSuccess;
            }

            @Override
            public boolean isConsentFormAvailable(@NonNull Context appContext) {
                return false;
            }

            @Override
            public int getConsentStatus(@NonNull Context appContext) {
                return ConsentInformation.ConsentStatus.OBTAINED;
            }

            @Override
            public boolean canRequestAds(@NonNull Context appContext) {
                return true;
            }

            @NonNull
            @Override
            public ConsentInformation.PrivacyOptionsRequirementStatus
            getPrivacyOptionsRequirementStatus(@NonNull Context appContext) {
                return ConsentInformation.PrivacyOptionsRequirementStatus.NOT_REQUIRED;
            }

            @Override
            public void loadConsentForm(
                    @NonNull Context appContext,
                    @NonNull Consumer<ConsentFormHandle> onFormLoaded,
                    @NonNull Consumer<Throwable> onLoadFailure) {
                onLoadFailure.accept(new RuntimeException("unexpected loadConsentForm"));
            }

            @Override
            public void showPrivacyOptionsForm(
                    @NonNull Activity activity,
                    @NonNull Consumer<Throwable> onDismissed) {
                onDismissed.accept(null);
            }
        });

        adMob.init(act);
        assertEquals("Initial UMP consent check must run once", 1, consentUpdateCalls.get());
        assertNotNull("Deferred UMP callback must be captured", pendingOnSuccess[0]);
        assertEquals(0, adMob.getMobileAdsInitAttemptsForTesting());

        // User enters Studio before async UMP callback arrives.
        adMob.setStudioActive(true);
        pendingOnSuccess[0].run();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertTrue("Consent session must be marked resolved even when SDK init is deferred",
                adMob.isConsentSessionResolvedForTesting());
        assertEquals("MobileAds.initialize() must NOT run while Studio is active",
                0, adMob.getMobileAdsInitAttemptsForTesting());
        assertFalse("sdkInitInProgress must reset when SDK init is deferred for Studio",
                adMob.isSdkInitInProgressForTesting());

        // Leaving Studio triggers deferred MobileAds.initialize() without re-calling UMP.
        adMob.setStudioActive(false);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("Leaving Studio must NOT re-call UMP requestConsentInfoUpdate()",
                1, consentUpdateCalls.get());
        assertEquals("Leaving Studio must trigger deferred MobileAds.initialize() directly",
                1, adMob.getMobileAdsInitAttemptsForTesting());
    }

    @Test
    public void preloadInterstitialAndAppOpenSkippedDuringStudioOrAudioPlaybackAndResumeOnIdle() {
        FocusToggleLifecycleActivity act =
                Robolectric.buildActivity(FocusToggleLifecycleActivity.class).setup().get();
        act.setLifecycleState(Lifecycle.State.RESUMED);
        act.setWindowFocused(true);

        adMob.setSdkInitializedForTesting(true);
        AdMobManager.setTestOverrideCanRequestAds(true);

        // 1. Studio active blocks direct preloads and onMainActivityResumed(..., true).
        adMob.setStudioActive(true);
        adMob.preloadInterstitial();
        adMob.preloadAppOpenAd();
        adMob.onMainActivityResumed(act, true);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("preloadInterstitial() must be skipped while Studio is active",
                0, adMob.getInterstitialPreloadAttemptsForTesting());
        assertEquals("preloadAppOpenAd() must be skipped while Studio is active",
                0, adMob.getAppOpenPreloadAttemptsForTesting());

        // Exiting Studio resumes deferred preloads cleanly.
        adMob.setStudioActive(false);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("Exiting Studio must resume interstitial preload when SDK is initialized",
                1, adMob.getInterstitialPreloadAttemptsForTesting());
        assertEquals("Exiting Studio must resume App Open preload when SDK is initialized",
                1, adMob.getAppOpenPreloadAttemptsForTesting());

        // 2. Active audio playback blocks preloads and resumes cleanly once playback stops.
        adMob.resetForTesting();
        adMob.setSdkInitializedForTesting(true);
        AdMobManager.setTestOverrideCanRequestAds(true);

        adMob.setLibraryAudioPlaybackActive(true);
        adMob.preloadInterstitial();
        adMob.preloadAppOpenAd();
        assertEquals("preloadInterstitial() must be skipped during audio playback",
                0, adMob.getInterstitialPreloadAttemptsForTesting());
        assertEquals("preloadAppOpenAd() must be skipped during audio playback",
                0, adMob.getAppOpenPreloadAttemptsForTesting());

        adMob.setLibraryAudioPlaybackActive(false);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("Stopping audio playback must resume interstitial preload",
                1, adMob.getInterstitialPreloadAttemptsForTesting());
        assertEquals("Stopping audio playback must resume App Open preload",
                1, adMob.getAppOpenPreloadAttemptsForTesting());

        // 3. Active recording blocks preloads.
        adMob.resetForTesting();
        adMob.setSdkInitializedForTesting(true);
        AdMobManager.setTestOverrideCanRequestAds(true);
        RecordingEngine.get().state = RecordingEngine.State.RECORDING;
        try {
            adMob.preloadInterstitial();
            adMob.preloadAppOpenAd();
            assertEquals("preloadInterstitial() must be skipped while recording",
                    0, adMob.getInterstitialPreloadAttemptsForTesting());
            assertEquals("preloadAppOpenAd() must be skipped while recording",
                    0, adMob.getAppOpenPreloadAttemptsForTesting());
        } finally {
            RecordingEngine.get().state = RecordingEngine.State.IDLE;
        }
    }

    @Test
    public void transientSdkInitFailureWithResolvedConsentRetriesOnSafeResumeWithoutRecallingUmp() {
        FocusToggleLifecycleActivity act =
                Robolectric.buildActivity(FocusToggleLifecycleActivity.class).setup().get();
        act.setLifecycleState(Lifecycle.State.RESUMED);
        act.setWindowFocused(true);

        AtomicInteger consentUpdateCalls = new AtomicInteger(0);
        adMob.setUmpConsentGatewayForTesting(new AdMobManager.UmpConsentGateway() {
            @Override
            public void requestConsentInfoUpdate(
                    @NonNull Context appContext,
                    @NonNull Activity activity,
                    @NonNull ConsentRequestParameters params,
                    @NonNull Runnable onSuccess,
                    @NonNull Consumer<Throwable> onFailure) {
                consentUpdateCalls.incrementAndGet();
                onSuccess.run();
            }

            @Override
            public boolean isConsentFormAvailable(@NonNull Context appContext) {
                return false;
            }

            @Override
            public int getConsentStatus(@NonNull Context appContext) {
                return ConsentInformation.ConsentStatus.OBTAINED;
            }

            @Override
            public boolean canRequestAds(@NonNull Context appContext) {
                return true;
            }

            @NonNull
            @Override
            public ConsentInformation.PrivacyOptionsRequirementStatus
            getPrivacyOptionsRequirementStatus(@NonNull Context appContext) {
                return ConsentInformation.PrivacyOptionsRequirementStatus.NOT_REQUIRED;
            }

            @Override
            public void loadConsentForm(
                    @NonNull Context appContext,
                    @NonNull Consumer<ConsentFormHandle> onFormLoaded,
                    @NonNull Consumer<Throwable> onLoadFailure) {
                onLoadFailure.accept(new RuntimeException("unexpected loadConsentForm"));
            }

            @Override
            public void showPrivacyOptionsForm(
                    @NonNull Activity activity,
                    @NonNull Consumer<Throwable> onDismissed) {
                onDismissed.accept(null);
            }
        });

        adMob.init(act);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(1, consentUpdateCalls.get());
        assertTrue(adMob.isConsentSessionResolvedForTesting());
        assertEquals(1, adMob.getMobileAdsInitAttemptsForTesting());

        // Simulate transient MobileAds.initialize() failure (resets mobileAdsInitStarted + sdkInitInProgress).
        adMob.setSdkInitializedForTesting(false);
        adMob.setSdkInitInProgressForTesting(false);

        // Safe resume must retry MobileAds.initialize() directly without re-calling UMP.
        adMob.onMainActivityResumed(act, false);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("Safe resume retry must NOT re-call UMP requestConsentInfoUpdate()",
                1, consentUpdateCalls.get());
        assertEquals("Safe resume must retry MobileAds.initialize() after transient failure",
                2, adMob.getMobileAdsInitAttemptsForTesting());
    }

    @Test
    public void bindLibraryAdSkipsLoadDuringAudioPlaybackAndResumesOnIdle() {
        adMob.setEntitlementResolved(false, activity);
        adMob.setSdkInitializedForTesting(true);
        AdMobManager.setTestOverrideCanRequestAds(true);

        FrameLayout container = new FrameLayout(activity);
        container.setVisibility(View.VISIBLE);
        int epochBefore = adMob.getLibraryBindEpochForTesting();

        adMob.setLibraryAudioPlaybackActive(true);
        adMob.bindLibraryAd(activity, container, false);

        assertFalse("bindLibraryAd must not start loading while audioPlaybackActive == true",
                adMob.isLibraryAdLoading());
        assertEquals("bindLibraryAd must not bump libraryBindEpoch while audioPlaybackActive == true",
                epochBefore, adMob.getLibraryBindEpochForTesting());
        assertEquals(View.GONE, container.getVisibility());

        adMob.setLibraryAudioPlaybackActive(false);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("Stopping Library audio playback must resume bindLibraryAd()",
                epochBefore + 1, adMob.getLibraryBindEpochForTesting());
    }

    @Test
    public void umpFormAndPrivacyOptionsDismissalWhileStudioOrPlaybackActiveDefersSdkInitUntilIdle() {
        FocusToggleLifecycleActivity act =
                Robolectric.buildActivity(FocusToggleLifecycleActivity.class).setup().get();
        act.setLifecycleState(Lifecycle.State.RESUMED);
        act.setWindowFocused(true);

        // Part 1: consentForm.show() dismissal while Studio is active must defer MobileAds.initialize().
        AtomicInteger consentUpdateCalls = new AtomicInteger(0);
        @SuppressWarnings("unchecked")
        final Consumer<Throwable>[] capturedConsentDismiss = new Consumer[1];
        adMob.setUmpConsentGatewayForTesting(new AdMobManager.UmpConsentGateway() {
            @Override
            public void requestConsentInfoUpdate(
                    @NonNull Context appContext,
                    @NonNull Activity activity,
                    @NonNull ConsentRequestParameters params,
                    @NonNull Runnable onSuccess,
                    @NonNull Consumer<Throwable> onFailure) {
                consentUpdateCalls.incrementAndGet();
                onSuccess.run();
            }

            @Override
            public boolean isConsentFormAvailable(@NonNull Context appContext) {
                return true;
            }

            @Override
            public int getConsentStatus(@NonNull Context appContext) {
                return ConsentInformation.ConsentStatus.REQUIRED;
            }

            @Override
            public boolean canRequestAds(@NonNull Context appContext) {
                return true;
            }

            @NonNull
            @Override
            public ConsentInformation.PrivacyOptionsRequirementStatus
            getPrivacyOptionsRequirementStatus(@NonNull Context appContext) {
                return ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
            }

            @Override
            public void loadConsentForm(
                    @NonNull Context appContext,
                    @NonNull Consumer<ConsentFormHandle> onFormLoaded,
                    @NonNull Consumer<Throwable> onLoadFailure) {
                onFormLoaded.accept((formAct, onDismissed) -> capturedConsentDismiss[0] = onDismissed);
            }

            @Override
            public void showPrivacyOptionsForm(
                    @NonNull Activity activity,
                    @NonNull Consumer<Throwable> onDismissed) {
                onDismissed.accept(null);
            }
        });

        adMob.init(act);
        assertEquals("Initial UMP consent check must run once", 1, consentUpdateCalls.get());
        assertNotNull("Consent form dismissal callback must be captured", capturedConsentDismiss[0]);
        assertTrue("umpFormShowing must be true while consent form is open", adMob.isUmpFormShowing());
        assertEquals(0, adMob.getMobileAdsInitAttemptsForTesting());

        // Enter Studio before the consent form dismisses.
        adMob.setStudioActive(true);
        capturedConsentDismiss[0].accept(null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertFalse("umpFormShowing must clear on consent form dismissal", adMob.isUmpFormShowing());
        assertTrue("Consent session must be marked resolved on clean consent form dismissal",
                adMob.isConsentSessionResolvedForTesting());
        assertFalse("sdkInitInProgress must reset when consent form dismissal defers SDK init",
                adMob.isSdkInitInProgressForTesting());
        assertEquals("MobileAds.initialize() must NOT run when consent form dismisses during Studio",
                0, adMob.getMobileAdsInitAttemptsForTesting());

        // Leaving Studio triggers deferred MobileAds.initialize() without re-calling UMP.
        adMob.setStudioActive(false);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("Leaving Studio must NOT re-call UMP requestConsentInfoUpdate()",
                1, consentUpdateCalls.get());
        assertEquals("Leaving Studio must trigger deferred MobileAds.initialize()",
                1, adMob.getMobileAdsInitAttemptsForTesting());

        // Part 2: showPrivacyOptionsForm() dismissal while audio playback is active must defer SDK init.
        adMob.resetForTesting();
        @SuppressWarnings("unchecked")
        final Consumer<Throwable>[] capturedPrivacyDismiss = new Consumer[1];
        adMob.setUmpConsentGatewayForTesting(new AdMobManager.UmpConsentGateway() {
            @Override
            public void requestConsentInfoUpdate(
                    @NonNull Context appContext,
                    @NonNull Activity activity,
                    @NonNull ConsentRequestParameters params,
                    @NonNull Runnable onSuccess,
                    @NonNull Consumer<Throwable> onFailure) {
                onSuccess.run();
            }

            @Override
            public boolean isConsentFormAvailable(@NonNull Context appContext) {
                return false;
            }

            @Override
            public int getConsentStatus(@NonNull Context appContext) {
                return ConsentInformation.ConsentStatus.OBTAINED;
            }

            @Override
            public boolean canRequestAds(@NonNull Context appContext) {
                return true;
            }

            @NonNull
            @Override
            public ConsentInformation.PrivacyOptionsRequirementStatus
            getPrivacyOptionsRequirementStatus(@NonNull Context appContext) {
                return ConsentInformation.PrivacyOptionsRequirementStatus.REQUIRED;
            }

            @Override
            public void loadConsentForm(
                    @NonNull Context appContext,
                    @NonNull Consumer<ConsentFormHandle> onFormLoaded,
                    @NonNull Consumer<Throwable> onLoadFailure) {
                onLoadFailure.accept(new RuntimeException("unexpected"));
            }

            @Override
            public void showPrivacyOptionsForm(
                    @NonNull Activity activity,
                    @NonNull Consumer<Throwable> onDismissed) {
                capturedPrivacyDismiss[0] = onDismissed;
            }
        });

        final boolean[] privacyFormResult = {false};
        adMob.showPrivacyOptionsForm(act, ok -> privacyFormResult[0] = ok);
        assertNotNull("Privacy options dismissal callback must be captured", capturedPrivacyDismiss[0]);
        assertTrue("umpFormShowing must be true while privacy options form is open",
                adMob.isUmpFormShowing());
        assertEquals(0, adMob.getMobileAdsInitAttemptsForTesting());

        // Start audio playback before the privacy options form dismisses.
        adMob.setLibraryAudioPlaybackActive(true);
        capturedPrivacyDismiss[0].accept(null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertTrue("Privacy options callback must still report true on clean dismissal",
                privacyFormResult[0]);
        assertFalse("umpFormShowing must clear on privacy options dismissal", adMob.isUmpFormShowing());
        assertTrue("Consent session must be marked resolved on privacy options dismissal",
                adMob.isConsentSessionResolvedForTesting());
        assertFalse("sdkInitInProgress must reset when privacy options dismissal defers SDK init",
                adMob.isSdkInitInProgressForTesting());
        assertEquals("MobileAds.initialize() must NOT run when privacy options dismisses during audio playback",
                0, adMob.getMobileAdsInitAttemptsForTesting());

        // Stopping audio playback triggers deferred MobileAds.initialize() cleanly.
        adMob.setLibraryAudioPlaybackActive(false);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals("Stopping audio playback must trigger deferred MobileAds.initialize()",
                1, adMob.getMobileAdsInitAttemptsForTesting());
    }
}
