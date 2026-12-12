package com.takeone.studio;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.google.android.gms.ads.AdError;
import com.google.android.gms.ads.AdListener;
import com.google.android.gms.ads.AdLoader;
import com.google.android.gms.ads.AdRequest;
import com.google.android.ump.ConsentInformation;
import com.google.android.ump.ConsentRequestParameters;
import com.google.android.ump.UserMessagingPlatform;
import com.google.android.ump.ConsentInformation.PrivacyOptionsRequirementStatus;
import com.google.android.gms.ads.AdSize;
import com.google.android.gms.ads.AgeRestrictedTreatment;
import com.google.android.gms.ads.AdView;
import com.google.android.gms.ads.FullScreenContentCallback;
import com.google.android.gms.ads.LoadAdError;
import com.google.android.gms.ads.MobileAds;
import com.google.android.gms.ads.RequestConfiguration;
import com.google.android.gms.ads.VideoOptions;
import com.google.android.gms.ads.appopen.AppOpenAd;
import com.google.android.gms.ads.interstitial.InterstitialAd;
import com.google.android.gms.ads.interstitial.InterstitialAdLoadCallback;
import com.google.android.gms.ads.nativead.NativeAd;
import com.google.android.gms.ads.nativead.NativeAdOptions;
import com.google.android.gms.ads.nativead.AdChoicesView;
import com.google.android.gms.ads.nativead.NativeAdView;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Centralized, audio-safe Google AdMob controller for TakeOne with UMP consent
 * gating, offline caching and automatic network-reconnect recovery.
 *
 * <ul>
 *   <li><b>Build-time AdMob IDs:</b> App ID and the four active ad unit IDs are
 *       injected from TAKEONE_ADMOB_* environment variables; local/CI builds
 *       fall back to Google's official Android test IDs.</li>
 *   <li><b>Strict Audio-Studio Safety:</b> Mutes all ad audio globally
 *       ({@code MobileAds.setAppMuted(true)} and {@code setAppVolume(0f)}) so
 *       ads never hijack {@code AudioFocus}, bleed into a live microphone, or
 *       blast into studio monitoring headphones. Never renders ads inside
 *       {@link StudioFragment} while recording, pausing, scrubbing, or using
 *       the Teleprompter / 52-effect DSP Rack.</li>
 *   <li><b>Post-Save &amp; Post-Export Interstitials:</b> Fires
 *       reliably on take saves ({@link #onTakeSaved(Activity)}) and folder
 *       exports ({@link #onExportCompleted(Activity)}), while Share sheet
 *       launches ({@link #onShareRequested(Activity, Runnable)}) suppress
 *       warm-resume App Open ads and preload for the next break-point. Allows
 *       post-save interstitials while {@link RecordingEngine#isSaving()} is
 *       handing the raw file off to the background conversion worker thread.</li>
 *   <li><b>Offline Pre-Caching &amp; Auto-Reconnect:</b>
 *       <ul>
 *         <li>Preloads {@link InterstitialAd} and {@link AppOpenAd} into RAM
 *             while online (and on entering {@link StudioFragment}) so if the
 *             user switches to Airplane Mode mid-recording, the cached
 *             post-save interstitial still displays offline (valid for up to
 *             1 hour in RAM; 4 hours for App Open).</li>
 *         <li>Registers a {@link ConnectivityManager.NetworkCallback} so when
 *             the device reconnects to the internet after starting offline,
 *             AdMob automatically initializes, reloads the Library card, and
 *             preloads interstitials without restarting the app.</li>
 *         <li>Hides {@code libraryAdContainer} when offline or when consent
 *             does not allow ads; no placeholder ad is ever shown.</li>
 *       </ul>
 *   </li>
 * </ul>
 */
public final class AdMobManager {

    // ---- AdMob IDs from build-time environment variables ----
    // See app/build.gradle: TAKEONE_ADMOB_* (defaults to Google test IDs).
    public static final String APP_ID = BuildConfig.ADMOB_APP_ID;
    public static final String NATIVE_AD_UNIT_ID =
            BuildConfig.ADMOB_NATIVE_AD_UNIT_ID;
    public static final String BANNER_AD_UNIT_ID =
            BuildConfig.ADMOB_BANNER_AD_UNIT_ID;
    public static final String INTERSTITIAL_AD_UNIT_ID =
            BuildConfig.ADMOB_INTERSTITIAL_AD_UNIT_ID;
    public static final String APP_OPEN_AD_UNIT_ID =
            BuildConfig.ADMOB_APP_OPEN_AD_UNIT_ID;

    // ---- Non-intrusive Frequency Cap & Cooldown Constants ----
    /**
     * Completed user workflows (take saved, folder exported, or shared) per
     * interstitial. Set to 1 so every completed save, export, or share is
     * eligible (each workflow already involves multiple user actions).
     */
    public static final int INTERSTITIAL_ACTION_INTERVAL = 1;

    /** Minimum 60-second cooldown between back-to-back full-screen ads. */
    public static final long INTERSTITIAL_COOLDOWN_MS = 60_000L;

    /** Minimum 10-minute cooldown between App Open ads on warm resume. */
    public static final long APP_OPEN_COOLDOWN_MS = 10L * 60_000L;

    /** Google AdMob Interstitial ads cached in RAM expire after 1 hour. */
    public static final long INTERSTITIAL_EXPIRY_MS = 60L * 60_000L;

    /** Google AdMob App Open cached ads expire after 4 hours. */
    public static final long APP_OPEN_EXPIRY_MS = 4L * 3600_000L;

    /** Delay after Studio -> Library transition before launching Interstitial AdActivity. */
    private static final long POST_SAVE_TRANSITION_DELAY_MS = 350L;

    private static final String PREFS = "takeone";
    static final String KEY_AD_COMPLETED_ACTIONS = "ad_completed_actions";
    static final String KEY_LAST_FULLSCREEN_AD_MS = "ad_last_fullscreen_ms";
    static final String KEY_LAST_APP_OPEN_AD_MS = "ad_last_app_open_ms";
    static final String KEY_LAST_FULLSCREEN_BOOT_COUNT = "ad_last_fullscreen_boot_count";
    static final String KEY_LAST_APP_OPEN_BOOT_COUNT = "ad_last_app_open_boot_count";

    /** Package-private seam over Google UMP static calls for deterministic unit tests. */
    interface UmpConsentGateway {
        interface ConsentFormHandle {
            void show(@NonNull Activity activity, @NonNull Consumer<Throwable> onDismissed);
        }

        void requestConsentInfoUpdate(
                @NonNull Context appContext,
                @NonNull Activity activity,
                @NonNull ConsentRequestParameters params,
                @NonNull Runnable onSuccess,
                @NonNull Consumer<Throwable> onFailure);

        boolean isConsentFormAvailable(@NonNull Context appContext);

        int getConsentStatus(@NonNull Context appContext);

        boolean canRequestAds(@NonNull Context appContext);

        @NonNull
        PrivacyOptionsRequirementStatus getPrivacyOptionsRequirementStatus(
                @NonNull Context appContext);

        void loadConsentForm(
                @NonNull Context appContext,
                @NonNull Consumer<ConsentFormHandle> onFormLoaded,
                @NonNull Consumer<Throwable> onLoadFailure);

        void showPrivacyOptionsForm(
                @NonNull Activity activity,
                @NonNull Consumer<Throwable> onDismissed);
    }

    private static final UmpConsentGateway DEFAULT_UMP_CONSENT_GATEWAY = new UmpConsentGateway() {
        @Override
        public void requestConsentInfoUpdate(
                @NonNull Context appContext,
                @NonNull Activity activity,
                @NonNull ConsentRequestParameters params,
                @NonNull Runnable onSuccess,
                @NonNull Consumer<Throwable> onFailure) {
            ConsentInformation consent = UserMessagingPlatform.getConsentInformation(appContext);
            consent.requestConsentInfoUpdate(
                    activity,
                    params,
                    onSuccess::run,
                    formError -> onFailure.accept(new RuntimeException(
                            formError != null ? formError.getMessage() : "UMP consent update failed")));
        }

        @Override
        public boolean isConsentFormAvailable(@NonNull Context appContext) {
            return UserMessagingPlatform.getConsentInformation(appContext).isConsentFormAvailable();
        }

        @Override
        public int getConsentStatus(@NonNull Context appContext) {
            return UserMessagingPlatform.getConsentInformation(appContext).getConsentStatus();
        }

        @Override
        public boolean canRequestAds(@NonNull Context appContext) {
            return UserMessagingPlatform.getConsentInformation(appContext).canRequestAds();
        }

        @NonNull
        @Override
        public PrivacyOptionsRequirementStatus getPrivacyOptionsRequirementStatus(
                @NonNull Context appContext) {
            return UserMessagingPlatform.getConsentInformation(appContext)
                    .getPrivacyOptionsRequirementStatus();
        }

        @Override
        public void loadConsentForm(
                @NonNull Context appContext,
                @NonNull Consumer<ConsentFormHandle> onFormLoaded,
                @NonNull Consumer<Throwable> onLoadFailure) {
            UserMessagingPlatform.loadConsentForm(
                    appContext,
                    consentForm -> onFormLoaded.accept((act, onDismissed) ->
                            consentForm.show(act, formError -> onDismissed.accept(
                                    formError != null
                                            ? new RuntimeException(formError.getMessage())
                                            : null))),
                    loadError -> onLoadFailure.accept(new RuntimeException(
                            loadError != null ? loadError.getMessage() : "UMP loadConsentForm failed")));
        }

        @Override
        public void showPrivacyOptionsForm(
                @NonNull Activity activity,
                @NonNull Consumer<Throwable> onDismissed) {
            UserMessagingPlatform.showPrivacyOptionsForm(activity, formError ->
                    onDismissed.accept(formError != null
                            ? new RuntimeException(formError.getMessage())
                            : null));
        }
    };

    private static final long CONSENT_ERROR_BACKOFF_BASE_MS = 15_000L;
    private static final long CONSENT_ERROR_BACKOFF_MAX_MS = 5L * 60_000L;

    private static volatile AdMobManager instance;
    private static volatile Boolean testOverrideAdsEnabled = null;
    private static volatile Boolean testOverrideCanRequestAds = null;

    private volatile Context appCtx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private volatile UmpConsentGateway umpConsentGateway = DEFAULT_UMP_CONSENT_GATEWAY;

    private volatile boolean entitlementResolved = false;
    private volatile boolean proUnlocked = false;
    private long lastAppliedEntitlementGeneration = -1L;
    private volatile boolean sdkInitialized = false;
    private volatile boolean sdkInitInProgress = false;
    private boolean consentSessionResolved = false;
    private long consentErrorBackoffUntilElapsedMs = 0L;
    private int consentErrorAttempts = 0;
    private final AtomicBoolean mobileAdsInitStarted = new AtomicBoolean(false);
    private volatile boolean umpFormShowing = false;
    private volatile boolean billingInAppMessageShowing = false;
    private volatile long billingInAppMessageShownAtElapsedMs = 0L;
    private volatile boolean networkCallbackRegistered = false;
    private volatile boolean audioPlaybackActive = false;
    private volatile boolean genericAudioPlaybackActive = false;
    private volatile boolean libraryAudioPlaybackActive = false;
    private volatile boolean studioAudioPlaybackActive = false;
    private volatile boolean showingFullScreenAd = false;
    private volatile boolean coldStartSeen = false;
    private volatile boolean wasBackgrounded = false;
    private volatile boolean suppressNextAppOpen = false;
    private volatile boolean libraryPaused = false;
    private final AtomicInteger adRequestEpoch = new AtomicInteger(0);
    private final AtomicInteger libraryBindEpoch = new AtomicInteger(0);
    private final AtomicInteger testResetEpoch = new AtomicInteger(0);
    private WeakReference<Activity> lastActivityRef;
    @Nullable private Runnable pendingPostSaveAdRunnable;
    private static final long APP_OPEN_FOCUS_SETTLE_DELAY_MS = 120L;
    @Nullable private Runnable pendingAppOpenAdRunnable;

    private volatile InterstitialAd cachedInterstitial;
    private volatile long interstitialLoadedAtMs = 0L;
    private boolean loadingInterstitial = false;

    private volatile AppOpenAd cachedAppOpenAd;
    private volatile long appOpenLoadedAtMs = 0L;
    private boolean loadingAppOpen = false;

    private NativeAd activeNativeAd;
    private AdView activeBannerAdView;
    private AdView pendingBannerAdView;
    private volatile boolean libraryAdLoaded = false;
    private volatile boolean libraryAdLoading = false;
    private WeakReference<Activity> boundLibraryActivityRef;
    private WeakReference<FrameLayout> boundLibraryContainerRef;
    private boolean boundLibraryHideForUiMode = false;

    private AdMobManager(Context ctx) {
        this.appCtx = ctx.getApplicationContext();
    }

    public static AdMobManager get(@NonNull Context ctx) {
        AdMobManager mgr = instance;
        if (mgr == null) {
            synchronized (AdMobManager.class) {
                mgr = instance;
                if (mgr == null) {
                    mgr = new AdMobManager(ctx);
                    instance = mgr;
                }
            }
        }
        if (ctx.getApplicationContext() != mgr.appCtx) {
            mgr.appCtx = ctx.getApplicationContext();
        }
        return mgr;
    }

    /** Test hook for unit/instrumentation tests to force-enable or disable ads. */
    public static void setTestOverrideAdsEnabled(@Nullable Boolean override) {
        testOverrideAdsEnabled = override;
        AdMobManager mgr = instance;
        if (Boolean.FALSE.equals(override) && mgr != null) {
            mgr.unregisterNetworkReconnectCallback();
        }
    }

    /**
     * Returns true when ads should be served. Automatically suppresses all ads
     * when running inside automated Robolectric/Instrumentation suites unless
     * explicitly overridden in {@link #setTestOverrideAdsEnabled(Boolean)}.
     */
    public boolean isAdsEnabled() {
        if (!entitlementResolved || proUnlocked) {
            return false;
        }
        if (testOverrideAdsEnabled != null) {
            return testOverrideAdsEnabled;
        }
        if (isRunningUnderAutomatedTest()) {
            return false;
        }
        return true;
    }

    public boolean isEntitlementResolved() {
        return entitlementResolved;
    }

    public boolean isProUnlocked() {
        return proUnlocked;
    }

    @Nullable
    private Activity resolveLiveActivity(@Nullable Activity candidate) {
        if (candidate != null && !candidate.isFinishing() && !candidate.isDestroyed()) {
            return candidate;
        }
        Activity last = lastActivityRef != null ? lastActivityRef.get() : null;
        if (last != null && !last.isFinishing() && !last.isDestroyed()) {
            return last;
        }
        return null;
    }

    /**
     * Resolves the cold-start entitlement gate once {@link ProEntitlementManager#preloadAsync}
     * finishes on a background thread. Keeps UMP/AdMob permanently dormant for Pro users and
     * dispatches deferred AdMob/UMP initialization + attached Library ad binding on the main
     * thread for Free users.
     */
    public void setEntitlementResolved(boolean isPro, @Nullable Activity activeActivity) {
        synchronized (this) {
            long nextGen = nextEntitlementGenerationLocked();
            if (!applyEntitlementLocked(isPro, nextGen)) {
                return;
            }
        }
        dispatchDeferredFreeAdInitOnMain(activeActivity);
    }

    /**
     * Generation-aware overload of {@link #setEntitlementResolved(boolean, Activity)} that
     * ignores stale out-of-order updates where {@code generation < lastAppliedEntitlementGeneration}.
     */
    public void setEntitlementResolved(boolean isPro, long generation,
                                       @Nullable Activity activeActivity) {
        synchronized (this) {
            if (!applyEntitlementLocked(isPro, generation)) {
                return;
            }
        }
        dispatchDeferredFreeAdInitOnMain(activeActivity);
    }

    /**
     * Updates live Pro entitlement state mid-session.
     * <ul>
     *   <li>{@code unlocked == true}: immediately disables ads, unregisters network reconnect,
     *       cancels any pending post-save interstitial runnable specifically, bumps epochs,
     *       clears cached full-screen ads, and tears down bound Library ad views.</li>
     *   <li>{@code unlocked == false}: re-enables ads and marshals {@link #init(Context)} +
     *       attached Library ad binding onto the main thread using a live Activity guard.</li>
     * </ul>
     */
    public void setProUnlocked(boolean unlocked, @Nullable Activity activeActivity) {
        synchronized (this) {
            long nextGen = nextEntitlementGenerationLocked();
            if (!applyEntitlementLocked(unlocked, nextGen)) {
                return;
            }
        }
        dispatchDeferredFreeAdInitOnMain(activeActivity);
    }

    /**
     * Generation-aware overload of {@link #setProUnlocked(boolean, Activity)} that ignores
     * stale out-of-order updates where {@code generation < lastAppliedEntitlementGeneration}.
     */
    public void setProUnlocked(boolean unlocked, long generation,
                               @Nullable Activity activeActivity) {
        synchronized (this) {
            if (!applyEntitlementLocked(unlocked, generation)) {
                return;
            }
        }
        dispatchDeferredFreeAdInitOnMain(activeActivity);
    }

    private long nextEntitlementGenerationLocked() {
        return lastAppliedEntitlementGeneration == Long.MAX_VALUE
                ? Long.MAX_VALUE
                : lastAppliedEntitlementGeneration + 1L;
    }

    private boolean applyEntitlementLocked(boolean isPro, long generation) {
        if (generation < lastAppliedEntitlementGeneration) {
            return false;
        }
        this.lastAppliedEntitlementGeneration = generation;
        this.proUnlocked = isPro;
        this.entitlementResolved = true;
        if (isPro) {
            unregisterNetworkReconnectCallback();
            clearCachedAds();
            return false;
        }
        return true;
    }

    private void dispatchDeferredFreeAdInitOnMain(@Nullable Activity activeActivity) {
        final WeakReference<Activity> candidateRef = activeActivity != null
                ? new WeakReference<>(activeActivity) : null;
        mainHandler.post(() -> {
            if (!isAdsEnabled()) return;
            Activity liveAct = resolveLiveActivity(
                    candidateRef != null ? candidateRef.get() : null);
            if (liveAct == null) return;
            init(liveAct);
            FrameLayout container = boundLibraryContainerRef != null
                    ? boundLibraryContainerRef.get() : null;
            if (container != null && container.isAttachedToWindow()) {
                bindLibraryAd(liveAct, container, boundLibraryHideForUiMode);
            }
        });
    }

    private static boolean isRunningUnderAutomatedTest() {
        try {
            Class.forName("org.robolectric.Robolectric");
            return true;
        } catch (ClassNotFoundException ignored) {}
        try {
            Class<?> reg = Class.forName(
                    "androidx.test.platform.app.InstrumentationRegistry");
            Object instr = reg.getMethod("getInstrumentation").invoke(null);
            if (instr != null) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Checks whether the device currently has an active internet-capable network.
     */
    public boolean isNetworkAvailable() {
        return HardwareApiManager.get().isNetworkAvailable(appCtx);
    }

    /**
     * Registers a system network listener so if the app starts without internet,
     * the moment Wi-Fi or mobile data connects, AdMob automatically initializes,
     * preloads full-screen ads, and loads the Library card once live inventory
     * is available.
     */
    private synchronized void registerNetworkReconnectCallback() {
        if (networkCallbackRegistered) return;
        if (HardwareApiManager.get().registerDefaultNetworkCallback(
                appCtx, () -> mainHandler.post(this::onNetworkReconnected))) {
            networkCallbackRegistered = true;
        }
    }

    private synchronized void unregisterNetworkReconnectCallback() {
        if (!networkCallbackRegistered) return;
        networkCallbackRegistered = false;
        HardwareApiManager.get().unregisterDefaultNetworkCallback(appCtx);
    }

    /** Tears down network listeners and cached ad state. */
    public synchronized void teardown() {
        lastAppliedEntitlementGeneration = -1L;
        unregisterNetworkReconnectCallback();
        clearCachedAds();
    }

    private void onNetworkReconnected() {
        if (!isAdsEnabled()) {
            unregisterNetworkReconnectCallback();
            return;
        }
        synchronized (this) {
            if (!consentSessionResolved && consentErrorAttempts > 0) {
                consentErrorBackoffUntilElapsedMs = 0L;
            }
        }
        if (!sdkInitialized && !sdkInitInProgress) {
            init(appCtx);
        } else {
            preloadInterstitial();
            preloadAppOpenAd();
        }
        Activity act = boundLibraryActivityRef != null
                ? boundLibraryActivityRef.get() : null;
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        FrameLayout container = boundLibraryContainerRef != null
                ? boundLibraryContainerRef.get() : null;
        if (container != null && !libraryAdLoaded) {
            bindLibraryAd(act, container, boundLibraryHideForUiMode);
        }
    }

    /**
     * Initializes the Google Mobile Ads SDK, registers the automatic
     * network-reconnect listener, enforces global ad audio muting so ads never
     * disrupt microphone capture or audio focus, and preloads background
     * Interstitial and App Open inventory into RAM.
     */
    public void init(@NonNull Context context) {
        final Activity consentAct;
        final boolean shouldStartConsent;
        final boolean shouldRetryDeferredSdkInit;
        synchronized (this) {
            this.appCtx = context.getApplicationContext();
            if (!isAdsEnabled()) {
                unregisterNetworkReconnectCallback();
                return;
            }
            registerNetworkReconnectCallback();
            if (sdkInitialized) {
                applyAudioSafeSettings();
                preloadInterstitial();
                preloadAppOpenAd();
                return;
            }
            if (sdkInitInProgress) return;
            Activity candidateAct = context instanceof android.app.Activity
                    ? (android.app.Activity) context : null;
            if (candidateAct != null) {
                lastActivityRef = new WeakReference<>(candidateAct);
            }
            Activity preferredAct = candidateAct != null
                    ? candidateAct
                    : (boundLibraryActivityRef != null ? boundLibraryActivityRef.get() : null);
            Activity resolvedAct = resolveLiveActivity(preferredAct);
            if (shouldSkipConsentInitLocked()) {
                shouldStartConsent = false;
                shouldRetryDeferredSdkInit = consentSessionResolved && resolvedAct != null;
                consentAct = resolvedAct;
            } else {
                // UMP needs a resumed Library Activity (never while in Studio or actively recording).
                if (resolvedAct == null || resolvedAct.isFinishing()
                        || resolvedAct.isDestroyed()
                        || !isSafeForConsentAndSdkInit(resolvedAct)) {
                    sdkInitInProgress = false;
                    return;
                }
                sdkInitInProgress = true;
                initAttemptsForTesting.incrementAndGet();
                consentAct = resolvedAct;
                shouldStartConsent = true;
                shouldRetryDeferredSdkInit = false;
            }
        }
        if (shouldStartConsent && consentAct != null) {
            requestConsentThenInitialize(consentAct);
        } else if (shouldRetryDeferredSdkInit) {
            maybeRetryDeferredOrFailedSdkInit(consentAct);
        }
    }

    private boolean isStudioRecordingOrAudioPlaybackActive() {
        if (studioActive || audioPlaybackActive) {
            return true;
        }
        try {
            if (RecordingEngine.get().state == RecordingEngine.State.RECORDING) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean isSafeForConsentAndSdkInit(@Nullable Activity act) {
        return isActivityResumed(act) && !isStudioRecordingOrAudioPlaybackActive();
    }

    /**
     * Runs Google's UMP flow on every launch. The same SDK serves the European
     * regulations message (EEA/UK/CH) and the US state regulations message;
     * which one is shown is decided by the published AdMob messages and the
     * device's region. Ads are only initialised when {@link #canRequestAds()}
     * allows it.
     */
    private boolean shouldSkipConsentInitLocked() {
        if (consentSessionResolved) {
            return true;
        }
        return consentErrorBackoffUntilElapsedMs > 0L
                && SystemClock.elapsedRealtime() < consentErrorBackoffUntilElapsedMs;
    }

    private synchronized boolean shouldSkipConsentInit() {
        return shouldSkipConsentInitLocked();
    }

    private synchronized boolean isConsentSessionResolved() {
        return consentSessionResolved;
    }

    /**
     * Retries a deferred or transiently failed {@code MobileAds.initialize()} once
     * consent for the current session is already resolved and the app is in a safe
     * idle state, without re-calling UMP {@code requestConsentInfoUpdate()}.
     */
    private boolean maybeRetryDeferredOrFailedSdkInit(@Nullable Activity act) {
        if (!isAdsEnabled() || sdkInitialized || sdkInitInProgress) {
            return false;
        }
        if (!isConsentSessionResolved()) {
            return false;
        }
        Activity resolvedAct = resolveLiveActivity(act);
        if (resolvedAct == null || !isSafeForConsentAndSdkInit(resolvedAct)) {
            return false;
        }
        if (!canRequestAds()) {
            return false;
        }
        synchronized (this) {
            if (!isAdsEnabled() || sdkInitialized || sdkInitInProgress
                    || !consentSessionResolved) {
                return false;
            }
            sdkInitInProgress = true;
        }
        maybeInitAdsSdk(false);
        return true;
    }

    private synchronized void markConsentSessionResolved() {
        consentSessionResolved = true;
        consentErrorBackoffUntilElapsedMs = 0L;
        consentErrorAttempts = 0;
    }

    private synchronized void recordConsentErrorBackoff() {
        long delayMs = Math.min(
                CONSENT_ERROR_BACKOFF_MAX_MS,
                CONSENT_ERROR_BACKOFF_BASE_MS * (1L << Math.min(consentErrorAttempts, 4)));
        if (consentErrorAttempts < 30) {
            consentErrorAttempts++;
        }
        consentErrorBackoffUntilElapsedMs = SystemClock.elapsedRealtime() + delayMs;
    }

    private void requestConsentThenInitialize(@NonNull Activity activity) {
        try {
            ConsentRequestParameters params = new ConsentRequestParameters.Builder()
                    .setTagForUnderAgeOfConsent(false)
                    .build();
            final UmpConsentGateway gateway = umpConsentGateway;
            final WeakReference<Activity> actRef = new WeakReference<>(activity);
            final int resetEpoch = testResetEpoch.get();
            gateway.requestConsentInfoUpdate(appCtx, activity, params, () -> {
                if (resetEpoch != testResetEpoch.get()) {
                    return;
                }
                if (!isAdsEnabled()) {
                    sdkInitInProgress = false;
                    return;
                }
                final boolean formWasRequired = gateway.isConsentFormAvailable(appCtx)
                        && gateway.getConsentStatus(appCtx)
                                == ConsentInformation.ConsentStatus.REQUIRED;
                if (formWasRequired) {
                    Activity act = actRef.get();
                    if (act == null || act.isFinishing() || act.isDestroyed()
                            || !isSafeForConsentAndSdkInit(act)
                            || hasShowingModal(act)
                            || isBillingInAppMessageShowingActive()
                            || umpFormShowing) {
                        sdkInitInProgress = false;
                        return;
                    }
                    gateway.loadConsentForm(
                            appCtx,
                            consentForm -> {
                                if (resetEpoch != testResetEpoch.get()) {
                                    return;
                                }
                                if (!isAdsEnabled()) {
                                    sdkInitInProgress = false;
                                    return;
                                }
                                Activity showAct = actRef.get();
                                if (showAct == null || showAct.isFinishing()
                                        || showAct.isDestroyed()
                                        || !isSafeForConsentAndSdkInit(showAct)
                                        || isBillingInAppMessageShowingActive()
                                        || hasShowingModal(showAct)) {
                                    sdkInitInProgress = false;
                                    return;
                                }
                                boolean acquiredUmpSlot;
                                synchronized (AdMobManager.this) {
                                    if (umpFormShowing) {
                                        acquiredUmpSlot = false;
                                        sdkInitInProgress = false;
                                    } else {
                                        umpFormShowing = true;
                                        acquiredUmpSlot = true;
                                    }
                                }
                                if (!acquiredUmpSlot) {
                                    return;
                                }
                                try {
                                    consentForm.show(showAct, formError -> {
                                        if (resetEpoch != testResetEpoch.get()) {
                                            return;
                                        }
                                        synchronized (AdMobManager.this) {
                                            umpFormShowing = false;
                                        }
                                        if (!isAdsEnabled()) {
                                            sdkInitInProgress = false;
                                            return;
                                        }
                                        Activity liveAct = actRef.get();
                                        boolean safeToInit = liveAct != null
                                                && !liveAct.isFinishing()
                                                && !liveAct.isDestroyed()
                                                && isSafeForConsentAndSdkInit(liveAct);
                                        if (formError != null) {
                                            recordConsentErrorBackoff();
                                            if (canRequestAds() && safeToInit) {
                                                maybeInitAdsSdk(true);
                                            } else {
                                                sdkInitInProgress = false;
                                            }
                                            return;
                                        }
                                        markConsentSessionResolved();
                                        if (canRequestAds() && safeToInit) {
                                            maybeInitAdsSdk(true);
                                        } else {
                                            sdkInitInProgress = false;
                                            if (!canRequestAds()) {
                                                clearCachedAds();
                                            }
                                        }
                                    });
                                } catch (Throwable ignored) {
                                    synchronized (AdMobManager.this) {
                                        umpFormShowing = false;
                                    }
                                    recordConsentErrorBackoff();
                                    sdkInitInProgress = false;
                                }
                            },
                            loadError -> {
                                if (resetEpoch != testResetEpoch.get()) {
                                    return;
                                }
                                if (!isAdsEnabled()) {
                                    sdkInitInProgress = false;
                                    return;
                                }
                                recordConsentErrorBackoff();
                                Activity errAct = actRef.get();
                                if (canRequestAds()
                                        && errAct != null
                                        && !errAct.isFinishing()
                                        && !errAct.isDestroyed()
                                        && isSafeForConsentAndSdkInit(errAct)) {
                                    maybeInitAdsSdk(false);
                                } else {
                                    sdkInitInProgress = false;
                                }
                            });
                } else {
                    Activity act = actRef.get();
                    if (act == null || act.isFinishing() || act.isDestroyed()) {
                        sdkInitInProgress = false;
                        return;
                    }
                    markConsentSessionResolved();
                    if (isAdsEnabled() && canRequestAds()) {
                        if (isSafeForConsentAndSdkInit(act)) {
                            maybeInitAdsSdk(false);
                        } else {
                            sdkInitInProgress = false;
                        }
                    } else {
                        sdkInitInProgress = false;
                        clearCachedAds();
                    }
                }
            }, formError -> {
                if (resetEpoch != testResetEpoch.get()) {
                    return;
                }
                if (!isAdsEnabled()) {
                    sdkInitInProgress = false;
                    return;
                }
                recordConsentErrorBackoff();
                Activity errAct = actRef.get();
                if (errAct != null
                        && !errAct.isFinishing()
                        && !errAct.isDestroyed()
                        && isSafeForConsentAndSdkInit(errAct)) {
                    maybeInitAdsSdk();
                } else {
                    sdkInitInProgress = false;
                }
            });
        } catch (Throwable ignored) {
            recordConsentErrorBackoff();
            sdkInitInProgress = false;
        }
    }

    /** True once Google's UMP SDK says ads may be requested. */
    public boolean canRequestAds() {
        if (!isAdsEnabled()) return false;
        Boolean canRequestOverride = testOverrideCanRequestAds;
        if (canRequestOverride != null) return canRequestOverride;
        UmpConsentGateway gateway = umpConsentGateway;
        if (gateway != DEFAULT_UMP_CONSENT_GATEWAY) {
            try {
                return gateway.canRequestAds(appCtx);
            } catch (Throwable ignored) {
                return false;
            }
        }
        if (testOverrideAdsEnabled != null) return true;
        try {
            return gateway.canRequestAds(appCtx);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * True when a privacy-options entry point must be visible so users can
     * change or withdraw consent (EU) or opt out (US states).
     */
    public boolean isPrivacyOptionsRequired() {
        if (!isAdsEnabled()) return false;
        try {
            return umpConsentGateway.getPrivacyOptionsRequirementStatus(appCtx)
                    == PrivacyOptionsRequirementStatus.REQUIRED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Builds an {@link AdRequest}. Google's Mobile Ads SDK automatically reads
     * the IAB TCF v2.2 and US Privacy / GPP strings written by UMP (serving
     * personalized, non-personalized, or limited ads according to user consent)
     * as well as Android's system-level Advertising ID settings.
     */
    @NonNull
    public AdRequest buildAdRequest() {
        return new AdRequest.Builder().build();
    }

    /**
     * Suppresses the next warm-resume App Open ad (used right before launching
     * an in-app system file picker or share sheet so returning from the picker
     * never triggers an unexpected full-screen ad).
     */
    public void suppressNextAppOpen() {
        suppressNextAppOpen = true;
    }

    public void clearSuppressNextAppOpen() {
        suppressNextAppOpen = false;
    }

    static boolean isActivityInForeground(@Nullable Activity act) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return false;
        if (act instanceof androidx.appcompat.app.AppCompatActivity) {
            return ((androidx.appcompat.app.AppCompatActivity) act)
                    .getLifecycle().getCurrentState()
                    .isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
                    && act.hasWindowFocus();
        }
        return act.hasWindowFocus();
    }

    private boolean isActivityResumed(@Nullable Activity act) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return false;
        if (act instanceof androidx.lifecycle.LifecycleOwner) {
            return ((androidx.lifecycle.LifecycleOwner) act)
                    .getLifecycle().getCurrentState()
                    .isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED);
        }
        return true;
    }

    /**
     * Marks whether Google Play's transactional in-app message is currently showing.
     */
    public void setBillingInAppMessageShowing(boolean showing) {
        this.billingInAppMessageShowing = showing;
        this.billingInAppMessageShownAtElapsedMs = showing ? SystemClock.elapsedRealtime() : 0L;
        if (!showing && !sdkInitialized && !sdkInitInProgress
                && isAdsEnabled()
                && (!shouldSkipConsentInit() || isConsentSessionResolved())) {
            mainHandler.post(() -> {
                if (isBillingInAppMessageShowingActive() || sdkInitialized
                        || sdkInitInProgress || !isAdsEnabled()) {
                    return;
                }
                Activity liveAct = resolveLiveActivity(null);
                if (liveAct == null) {
                    return;
                }
                if (shouldSkipConsentInit()) {
                    maybeRetryDeferredOrFailedSdkInit(liveAct);
                } else {
                    init(liveAct);
                }
            });
        }
    }

    boolean isBillingInAppMessageShowingActive() {
        if (!billingInAppMessageShowing) {
            return false;
        }
        if (SystemClock.elapsedRealtime() - billingInAppMessageShownAtElapsedMs > 180_000L) {
            billingInAppMessageShowing = false;
            billingInAppMessageShownAtElapsedMs = 0L;
            return false;
        }
        return true;
    }

    /**
     * Returns whether a full-screen ad (interstitial or app-open) is currently showing.
     */
    public boolean isShowingFullScreenAd() {
        return showingFullScreenAd;
    }

    /**
     * Returns whether Google's UMP consent or privacy options form is currently showing.
     */
    public boolean isUmpFormShowing() {
        return umpFormShowing;
    }

    /**
     * Marks genuine backgrounding from {@link MainActivity#onStop()} while
     * ignoring configuration changes, finishing, and full-screen ad/UMP/billing modals.
     */
    private synchronized void cancelPendingAppOpenRunnable() {
        Runnable r = pendingAppOpenAdRunnable;
        pendingAppOpenAdRunnable = null;
        if (r != null) {
            mainHandler.removeCallbacks(r);
        }
    }

    public void onMainActivityStopped(boolean isChangingConfigurations,
                                      boolean isFinishing) {
        cancelPendingAppOpenRunnable();
        if (!isChangingConfigurations && !isFinishing
                && !showingFullScreenAd && !umpFormShowing
                && !isBillingInAppMessageShowingActive()) {
            wasBackgrounded = true;
        }
    }

    /** Presents Google's privacy options form from a user-initiated tap. */
    public void showPrivacyOptionsForm(@NonNull Activity activity,
                                       @Nullable Runnable onDismissed) {
        showPrivacyOptionsForm(activity,
                ok -> { if (onDismissed != null) onDismissed.run(); });
    }

    /**
     * Presents Google's UMP privacy options form and reports {@code true} on
     * normal dismissal or {@code false} if loading/presenting failed.
     */
    public void showPrivacyOptionsForm(@NonNull Activity activity,
                                       @Nullable Consumer<Boolean> onResult) {
        if (!isAdsEnabled()) {
            if (onResult != null) onResult.accept(false);
            return;
        }
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            if (onResult != null) onResult.accept(false);
            return;
        }
        boolean acquiredUmpSlot;
        synchronized (this) {
            if (umpFormShowing) {
                acquiredUmpSlot = false;
            } else {
                umpFormShowing = true;
                acquiredUmpSlot = true;
            }
        }
        if (!acquiredUmpSlot) {
            if (onResult != null) onResult.accept(false);
            return;
        }
        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final int resetEpoch = testResetEpoch.get();
        lastActivityRef = actRef;
        try {
            umpConsentGateway.showPrivacyOptionsForm(activity, formError -> {
                if (resetEpoch != testResetEpoch.get()) {
                    return;
                }
                synchronized (AdMobManager.this) {
                    umpFormShowing = false;
                }
                if (formError != null) {
                    if (onResult != null) onResult.accept(false);
                    return;
                }
                markConsentSessionResolved();
                // Always clear cached ads on consent form dismissal so stale
                // personalized ads are never shown if the user withdrew or
                // narrowed consent.
                clearCachedAds();
                if (canRequestAds()) {
                    if (!sdkInitialized) {
                        Activity liveAct = resolveLiveActivity(actRef.get());
                        if (liveAct != null
                                && !liveAct.isFinishing()
                                && !liveAct.isDestroyed()
                                && isSafeForConsentAndSdkInit(liveAct)) {
                            maybeInitAdsSdk();
                        } else {
                            sdkInitInProgress = false;
                        }
                    } else {
                        reloadAdsAfterConsentChange();
                    }
                }
                if (onResult != null) onResult.accept(true);
            });
        } catch (Throwable ignored) {
            synchronized (this) {
                umpFormShowing = false;
            }
            if (onResult != null) onResult.accept(false);
        }
    }

    private void reloadAdsAfterConsentChange() {
        mainHandler.post(() -> {
            if (!sdkInitialized || !canRequestAds()) return;
            preloadInterstitial();
            preloadAppOpenAd();
            Activity act = boundLibraryActivityRef != null
                    ? boundLibraryActivityRef.get() : null;
            FrameLayout container = boundLibraryContainerRef != null
                    ? boundLibraryContainerRef.get() : null;
            if (act != null && container != null
                    && !act.isFinishing() && !act.isDestroyed()) {
                bindLibraryAd(act, container, boundLibraryHideForUiMode);
            }
        });
    }

    synchronized void clearCachedAds() {
        cancelPendingAppOpenRunnable();
        if (pendingPostSaveAdRunnable != null) {
            mainHandler.removeCallbacks(pendingPostSaveAdRunnable);
            pendingPostSaveAdRunnable = null;
        }
        adRequestEpoch.incrementAndGet();
        final int expectedBindEpoch = libraryBindEpoch.incrementAndGet();
        cachedInterstitial = null;
        interstitialLoadedAtMs = 0L;
        loadingInterstitial = false;
        cachedAppOpenAd = null;
        appOpenLoadedAtMs = 0L;
        loadingAppOpen = false;
        libraryAdLoaded = false;
        libraryAdLoading = false;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearLibraryViewsOnMainThread(expectedBindEpoch);
        } else {
            mainHandler.post(() -> clearLibraryViewsOnMainThread(expectedBindEpoch));
        }
    }

    private static void detachAndDestroyBanner(@Nullable AdView view) {
        if (view == null) return;
        try {
            ViewParent parent = view.getParent();
            if (parent instanceof ViewGroup) {
                ((ViewGroup) parent).removeView(view);
            }
        } catch (Throwable ignored) {
        }
        try {
            view.destroy();
        } catch (Throwable ignored) {
        }
    }

    private void destroyLibraryAdsOnMain() {
        if (activeNativeAd != null) {
            try {
                activeNativeAd.destroy();
            } catch (Throwable ignored) {
            }
            activeNativeAd = null;
        }
        if (pendingBannerAdView != null) {
            detachAndDestroyBanner(pendingBannerAdView);
            pendingBannerAdView = null;
        }
        if (activeBannerAdView != null) {
            detachAndDestroyBanner(activeBannerAdView);
            activeBannerAdView = null;
        }
    }

    @NonNull
    private Runnable captureLibraryAdsForCleanup(@Nullable FrameLayout container) {
        final NativeAd capturedNative = activeNativeAd;
        final AdView capturedPendingBanner = pendingBannerAdView;
        final AdView capturedActiveBanner = activeBannerAdView;
        activeNativeAd = null;
        pendingBannerAdView = null;
        activeBannerAdView = null;

        if (capturedPendingBanner != null) {
            detachAndDestroyBanner(capturedPendingBanner);
        }
        if (capturedActiveBanner != null) {
            try {
                capturedActiveBanner.pause();
            } catch (RuntimeException ignored) {
            }
        }

        final List<View> capturedChildren;
        if (container != null && container.getChildCount() > 0) {
            capturedChildren = new ArrayList<>(container.getChildCount());
            for (int i = 0; i < container.getChildCount(); i++) {
                capturedChildren.add(container.getChildAt(i));
            }
        } else {
            capturedChildren = Collections.emptyList();
        }

        final boolean[] ran = {false};
        return () -> {
            if (ran[0]) return;
            ran[0] = true;
            for (View child : capturedChildren) {
                ViewParent parent = child.getParent();
                if (parent instanceof ViewGroup) {
                    ((ViewGroup) parent).removeView(child);
                }
            }
            if (capturedNative != null) {
                try {
                    capturedNative.destroy();
                } catch (Throwable ignored) {
                }
            }
            if (capturedActiveBanner != null) {
                detachAndDestroyBanner(capturedActiveBanner);
            }
        };
    }

    private void clearLibraryViewsOnMainThread(int expectedBindEpoch) {
        if (canRequestAds() && libraryBindEpoch.get() != expectedBindEpoch) {
            return;
        }
        libraryAdLoaded = false;
        libraryAdLoading = false;
        FrameLayout container = boundLibraryContainerRef != null
                ? boundLibraryContainerRef.get() : null;
        Runnable destroyCaptured = captureLibraryAdsForCleanup(container);
        if (container != null) {
            setContainerVisibleAnimated(container, false, destroyCaptured);
        } else {
            destroyCaptured.run();
        }
    }

    private void maybeInitAdsSdk() {
        maybeInitAdsSdk(false);
    }

    private void maybeInitAdsSdk(boolean consentChanged) {
        if (!canRequestAds()) {
            sdkInitInProgress = false;
            clearCachedAds();
            return;
        }
        initAdsSdk(consentChanged);
    }

    private void initAdsSdk() {
        initAdsSdk(false);
    }

    private void initAdsSdk(boolean consentChanged) {
        if (!canRequestAds()) {
            sdkInitInProgress = false;
            return;
        }
        if (sdkInitialized) {
            sdkInitInProgress = false;
            if (consentChanged) {
                clearCachedAds();
                reloadAdsAfterConsentChange();
            }
            return;
        }
        if (!mobileAdsInitStarted.compareAndSet(false, true)) {
            return;
        }
        mobileAdsInitAttemptsForTesting.incrementAndGet();
        synchronized (this) {
            sdkInitInProgress = true;
        }
        final int resetEpoch = testResetEpoch.get();
        new Thread(() -> {
            try {
                if (resetEpoch != testResetEpoch.get()) return;
                applyAudioSafeSettings();
                MobileAds.initialize(appCtx, initializationStatus -> {
                    if (resetEpoch != testResetEpoch.get()) return;
                    sdkInitialized = true;
                    sdkInitInProgress = false;
                    mainHandler.post(() -> {
                        if (resetEpoch != testResetEpoch.get()) return;
                        applyAudioSafeSettings();
                        if (!canRequestAds()) {
                            clearCachedAds();
                            return;
                        }
                        preloadInterstitial();
                        preloadAppOpenAd();
                        Activity act = boundLibraryActivityRef != null
                                ? boundLibraryActivityRef.get() : null;
                        FrameLayout container = boundLibraryContainerRef != null
                                ? boundLibraryContainerRef.get() : null;
                        if (act != null && container != null
                                && !act.isFinishing() && !act.isDestroyed()
                                && !libraryAdLoaded && !libraryAdLoading
                                && isNetworkAvailable()) {
                            bindLibraryAd(act, container, boundLibraryHideForUiMode);
                        }
                    });
                });
            } catch (Throwable ignored) {
                if (resetEpoch != testResetEpoch.get()) return;
                mobileAdsInitStarted.set(false);
                sdkInitInProgress = false;
            }
        }, "takeone-admob-init").start();
    }

    /**
     * Globally mutes AdMob video/rich-media audio so an ad never steals
     * Android AudioFocus or plays over the device speaker in an audio studio.
     */
    public void applyAudioSafeSettings() {
        try {
            RequestConfiguration config = new RequestConfiguration.Builder()
                    .setAgeRestrictedTreatment(AgeRestrictedTreatment.UNSPECIFIED)
                    .setMaxAdContentRating(
                            RequestConfiguration.MAX_AD_CONTENT_RATING_PG)
                    .build();
            MobileAds.setRequestConfiguration(config);
        } catch (Throwable ignored) {}
        try {
            MobileAds.setAppMuted(true);
            MobileAds.setAppVolume(0f);
        } catch (Throwable ignored) {}
    }

    private volatile boolean studioActive = false;

    public void setAudioPlaybackActive(boolean active) {
        if (this.genericAudioPlaybackActive == active) return;
        this.genericAudioPlaybackActive = active;
        applyAudioPlaybackActive(genericAudioPlaybackActive
                || libraryAudioPlaybackActive || studioAudioPlaybackActive);
    }

    public void setLibraryAudioPlaybackActive(boolean active) {
        if (this.libraryAudioPlaybackActive == active) return;
        this.libraryAudioPlaybackActive = active;
        applyAudioPlaybackActive(genericAudioPlaybackActive
                || libraryAudioPlaybackActive || studioAudioPlaybackActive);
    }

    public void setStudioAudioPlaybackActive(boolean active) {
        if (this.studioAudioPlaybackActive == active) return;
        this.studioAudioPlaybackActive = active;
        applyAudioPlaybackActive(genericAudioPlaybackActive
                || libraryAudioPlaybackActive || studioAudioPlaybackActive);
    }

    private void applyAudioPlaybackActive(boolean active) {
        if (this.audioPlaybackActive == active) return;
        this.audioPlaybackActive = active;
        if (!active && isAdsEnabled()) {
            if (!sdkInitialized && !sdkInitInProgress
                    && (!shouldSkipConsentInit() || isConsentSessionResolved())) {
                mainHandler.post(() -> {
                    if (audioPlaybackActive || sdkInitialized || sdkInitInProgress
                            || !isAdsEnabled()) {
                        return;
                    }
                    Activity liveAct = resolveLiveActivity(null);
                    if (liveAct == null || hasShowingModal(liveAct)) {
                        return;
                    }
                    if (shouldSkipConsentInit()) {
                        maybeRetryDeferredOrFailedSdkInit(liveAct);
                    } else {
                        init(liveAct);
                    }
                });
            } else if (sdkInitialized) {
                mainHandler.post(() -> {
                    if (audioPlaybackActive || !sdkInitialized || !isAdsEnabled()) {
                        return;
                    }
                    preloadInterstitial();
                    preloadAppOpenAd();
                    FrameLayout container = boundLibraryContainerRef != null
                            ? boundLibraryContainerRef.get() : null;
                    Activity act = boundLibraryActivityRef != null
                            ? boundLibraryActivityRef.get() : null;
                    if (!studioActive && !libraryAdLoaded && !libraryAdLoading
                            && !libraryPaused && !boundLibraryHideForUiMode
                            && act != null && !act.isFinishing() && !act.isDestroyed()
                            && container != null) {
                        bindLibraryAd(act, container, false);
                    }
                });
            }
        }
        syncBoundLibraryAdVisibilityOnMain();
    }

    boolean isStudioActive() {
        return studioActive;
    }

    public void setStudioActive(boolean active) {
        if (this.studioActive == active) return;
        this.studioActive = active;
        if (!active) {
            mainHandler.post(() -> {
                if (studioActive) return;
                FrameLayout container = boundLibraryContainerRef != null
                        ? boundLibraryContainerRef.get() : null;
                Activity act = boundLibraryActivityRef != null
                        ? boundLibraryActivityRef.get() : null;
                if (!sdkInitialized && !sdkInitInProgress && isAdsEnabled()) {
                    Activity liveAct = resolveLiveActivity(act);
                    if (liveAct != null) {
                        if (shouldSkipConsentInit()) {
                            maybeRetryDeferredOrFailedSdkInit(liveAct);
                        } else {
                            init(liveAct);
                        }
                    }
                } else if (sdkInitialized && isAdsEnabled()) {
                    preloadInterstitial();
                    preloadAppOpenAd();
                }
                if (!libraryAdLoaded && !libraryAdLoading && !libraryPaused
                        && !boundLibraryHideForUiMode && isAdsEnabled()
                        && act != null && !act.isFinishing() && !act.isDestroyed()
                        && container != null) {
                    bindLibraryAd(act, container, false);
                    return;
                }
                if (container != null) {
                    updateLibraryAdVisibility(container, boundLibraryHideForUiMode);
                }
            });
            return;
        }
        syncBoundLibraryAdVisibilityOnMain();
    }

    public boolean isAudioPlaybackActive() {
        return audioPlaybackActive;
    }

    private void syncBoundLibraryAdVisibilityOnMain() {
        mainHandler.post(() -> {
            FrameLayout c = boundLibraryContainerRef != null
                    ? boundLibraryContainerRef.get() : null;
            if (c != null) {
                updateLibraryAdVisibility(c, boundLibraryHideForUiMode);
            }
        });
    }

    // ---- Placement 1: Library Native Advanced Card (with Adaptive Banner + Offline House Fallback) ----

    /**
     * Loads a non-intrusive Native Advanced ad styled like a TakeOne library
     * card into {@code container} (positioned as a bottom footer below the
     * scrollable takes list in {@link LibraryFragment}, with explicit bottom
     * margin clearance above the floating Record FAB on single-pane phones).
     * <ul>
     *   <li>If Native Advanced fails to load while online, falls back to an
     *       Anchored Adaptive Banner.</li>
     *   <li>If the device is offline (or both online requests fail), hides the
     *       ad slot cleanly (no placeholder) and automatically loads a live
     *       AdMob ad as soon as internet reconnects.</li>
     * </ul>
     */
    public void bindLibraryAd(@NonNull Activity activity,
                              @Nullable FrameLayout container,
                              boolean hideForUiMode) {
        if (container == null) return;
        boundLibraryActivityRef = new WeakReference<>(activity);
        boundLibraryContainerRef = new WeakReference<>(container);
        boundLibraryHideForUiMode = hideForUiMode;

        if (isStudioRecordingOrAudioPlaybackActive()) {
            if (libraryAdLoading) {
                libraryBindEpoch.incrementAndGet();
                libraryAdLoading = false;
            }
            pauseActiveBanner();
            setContainerVisibleAnimated(container, false, null);
            return;
        }
        if (!sdkInitialized || !canRequestAds() || hideForUiMode || libraryPaused) {
            pauseActiveBanner();
            setContainerVisibleAnimated(container, false, null);
            return;
        }
        if (libraryAdLoaded && container.getChildCount() > 0) {
            updateLibraryAdVisibility(container, hideForUiMode);
            return;
        }
        if (!isNetworkAvailable()) {
            hideLibraryAd(container);
            return;
        }
        if (libraryAdLoading) {
            return;
        }
        if (container.getChildCount() == 0) {
            setContainerVisibleAnimated(container, false, null);
        }
        libraryAdLoading = true;
        final int reqEpoch = adRequestEpoch.get();
        final int bindEpoch = libraryBindEpoch.incrementAndGet();
        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final WeakReference<FrameLayout> containerRef = new WeakReference<>(container);
        try {
            AdLoader adLoader = new AdLoader.Builder(activity, NATIVE_AD_UNIT_ID)
                    .forNativeAd(nativeAd -> {
                        Activity act = actRef.get();
                        FrameLayout cont = containerRef.get();
                        boolean currentEpoch = reqEpoch == adRequestEpoch.get()
                                && bindEpoch == libraryBindEpoch.get();
                        boolean stale = !currentEpoch
                                || !canRequestAds()
                                || act == null
                                || cont == null
                                || act.isFinishing()
                                || act.isDestroyed()
                                || boundLibraryContainerRef == null
                                || boundLibraryContainerRef.get() != cont
                                || !cont.isAttachedToWindow();
                        if (stale) {
                            if (currentEpoch) {
                                libraryAdLoading = false;
                            }
                            nativeAd.destroy();
                            return;
                        }
                        if (activeBannerAdView != null) {
                            detachAndDestroyBanner(activeBannerAdView);
                            activeBannerAdView = null;
                        }
                        if (activeNativeAd != null && activeNativeAd != nativeAd) {
                            try {
                                activeNativeAd.destroy();
                            } catch (Throwable ignored) {}
                        }
                        activeNativeAd = nativeAd;
                        libraryAdLoaded = true;
                        libraryAdLoading = false;
                        NativeAdView adView = (NativeAdView) LayoutInflater
                                .from(act)
                                .inflate(R.layout.item_native_ad, cont, false);
                        populateNativeAdView(nativeAd, adView);
                        cont.removeAllViews();
                        cont.addView(adView);
                        updateLibraryAdVisibility(cont, boundLibraryHideForUiMode);
                    })
                    .withAdListener(new AdListener() {
                        @Override
                        public void onAdFailedToLoad(@NonNull LoadAdError error) {
                            if (reqEpoch != adRequestEpoch.get()
                                    || bindEpoch != libraryBindEpoch.get()) {
                                return;
                            }
                            Activity act = actRef.get();
                            FrameLayout cont = containerRef.get();
                            if (act == null || cont == null
                                    || act.isFinishing() || act.isDestroyed()
                                    || boundLibraryContainerRef == null
                                    || boundLibraryContainerRef.get() != cont) {
                                libraryAdLoading = false;
                                return;
                            }
                            loadAdaptiveBannerFallback(act, cont,
                                    reqEpoch, bindEpoch);
                        }
                    })
                    .withNativeAdOptions(new NativeAdOptions.Builder()
                            .setRequestMultipleImages(false)
                            .setAdChoicesPlacement(NativeAdOptions.ADCHOICES_TOP_RIGHT)
                            .setVideoOptions(new VideoOptions.Builder()
                                    .setStartMuted(true)
                                    .build())
                            .build())
                    .build();
            adLoader.loadAd(buildAdRequest());
        } catch (Throwable ignored) {
            loadAdaptiveBannerFallback(activity, container, reqEpoch, bindEpoch);
        }
    }

    public boolean isLibraryAdLoaded() {
        return libraryAdLoaded;
    }

    public boolean isLibraryAdLoading() {
        return libraryAdLoading;
    }

    /** Hides the Library ad slot; no placeholder is shown when offline. */
    private void hideLibraryAd(@NonNull FrameLayout container) {
        libraryAdLoaded = false;
        libraryAdLoading = false;
        Runnable destroyCaptured = captureLibraryAdsForCleanup(container);
        setContainerVisibleAnimated(container, false, destroyCaptured);
    }

    void populateNativeAdView(@NonNull NativeAd nativeAd,
                              @NonNull NativeAdView adView) {
        TextView headlineView = adView.findViewById(R.id.adHeadline);
        TextView bodyView = adView.findViewById(R.id.adBody);
        TextView advertiserView = adView.findViewById(R.id.adAdvertiser);
        TextView ctaView = adView.findViewById(R.id.adCallToAction);
        ImageView iconView = adView.findViewById(R.id.adAppIcon);
        AdChoicesView choicesView = adView.findViewById(R.id.adChoicesView);

        adView.setHeadlineView(headlineView);
        adView.setBodyView(bodyView);
        adView.setAdvertiserView(advertiserView);
        adView.setCallToActionView(ctaView);
        adView.setIconView(iconView);
        if (choicesView != null) {
            adView.setAdChoicesView(choicesView);
        }

        if (headlineView != null) {
            headlineView.setText(nativeAd.getHeadline());
        }
        if (advertiserView != null) {
            String advertiser = nativeAd.getAdvertiser();
            if (advertiser != null && !advertiser.trim().isEmpty()) {
                advertiserView.setText(advertiser.trim());
                advertiserView.setVisibility(View.VISIBLE);
            } else {
                advertiserView.setText("");
                advertiserView.setVisibility(View.GONE);
            }
        }
        if (bodyView != null) {
            String body = nativeAd.getBody();
            if (body != null && !body.trim().isEmpty()) {
                bodyView.setText(body.trim());
                bodyView.setVisibility(View.VISIBLE);
            } else {
                bodyView.setText("");
                bodyView.setVisibility(View.GONE);
            }
        }
        if (ctaView != null) {
            androidx.core.view.ViewCompat.setAccessibilityDelegate(ctaView,
                    new androidx.core.view.AccessibilityDelegateCompat() {
                        @Override
                        public void onInitializeAccessibilityNodeInfo(
                                @NonNull View host,
                                @NonNull androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                            super.onInitializeAccessibilityNodeInfo(host, info);
                            info.setClassName(android.widget.Button.class.getName());
                        }
                    });
            String cta = nativeAd.getCallToAction();
            if (cta != null && !cta.trim().isEmpty()) {
                ctaView.setText(cta.trim());
                ctaView.setVisibility(View.VISIBLE);
            } else {
                ctaView.setVisibility(View.GONE);
            }
        }
        if (iconView != null) {
            NativeAd.Image icon = nativeAd.getIcon();
            if (icon != null && icon.getDrawable() != null) {
                iconView.setImageDrawable(icon.getDrawable());
                iconView.setVisibility(View.VISIBLE);
            } else {
                iconView.setImageDrawable(null);
                iconView.setVisibility(View.GONE);
            }
        }
        adView.setNativeAd(nativeAd);
    }

    private void loadAdaptiveBannerFallback(@NonNull Activity activity,
                                            @NonNull FrameLayout container,
                                            int reqEpoch,
                                            int bindEpoch) {
        if (reqEpoch != adRequestEpoch.get() || bindEpoch != libraryBindEpoch.get()) {
            return;
        }
        if (activity.isFinishing()
                || activity.isDestroyed()
                || !sdkInitialized
                || !canRequestAds()
                || libraryPaused
                || isStudioRecordingOrAudioPlaybackActive()
                || boundLibraryHideForUiMode
                || boundLibraryContainerRef == null
                || boundLibraryContainerRef.get() != container) {
            libraryAdLoading = false;
            return;
        }
        if (!isNetworkAvailable()) {
            hideLibraryAd(container);
            return;
        }
        try {
            if (pendingBannerAdView != null) {
                detachAndDestroyBanner(pendingBannerAdView);
                pendingBannerAdView = null;
            }
            if (activeBannerAdView != null) {
                detachAndDestroyBanner(activeBannerAdView);
                activeBannerAdView = null;
            }
            AdSize adSize = computeAnchoredAdaptiveSize(activity, container);
            if (adSize == null) {
                libraryAdLoading = false;
                hideLibraryAd(container);
                return;
            }
            AdView adView = new AdView(activity);
            pendingBannerAdView = adView;
            adView.setAdUnitId(BANNER_AD_UNIT_ID);
            adView.setAdSize(adSize);
            final WeakReference<Activity> actRef = new WeakReference<>(activity);
            final WeakReference<FrameLayout> containerRef = new WeakReference<>(container);
            adView.setAdListener(new AdListener() {
                @Override
                public void onAdLoaded() {
                    if (pendingBannerAdView == adView) {
                        pendingBannerAdView = null;
                    }
                    Activity act = actRef.get();
                    FrameLayout cont = containerRef.get();
                    boolean currentEpoch = reqEpoch == adRequestEpoch.get()
                            && bindEpoch == libraryBindEpoch.get();
                    boolean stale = !currentEpoch
                            || !canRequestAds()
                            || act == null
                            || cont == null
                            || act.isFinishing()
                            || act.isDestroyed()
                            || boundLibraryContainerRef == null
                            || boundLibraryContainerRef.get() != cont
                            || !cont.isAttachedToWindow();
                    if (stale) {
                        if (currentEpoch) {
                            libraryAdLoading = false;
                        }
                        if (activeBannerAdView == adView) {
                            activeBannerAdView = null;
                            if (activeNativeAd == null) {
                                libraryAdLoaded = false;
                            }
                        }
                        detachAndDestroyBanner(adView);
                        return;
                    }
                    if (activeNativeAd != null) {
                        try {
                            activeNativeAd.destroy();
                        } catch (Throwable ignored) {}
                        activeNativeAd = null;
                    }
                    if (activeBannerAdView != null && activeBannerAdView != adView) {
                        detachAndDestroyBanner(activeBannerAdView);
                    }
                    activeBannerAdView = adView;
                    libraryAdLoaded = true;
                    libraryAdLoading = false;
                    if (adView.getParent() != cont || cont.getChildCount() != 1) {
                        cont.removeAllViews();
                        cont.addView(adView, new FrameLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT));
                    }
                    updateLibraryAdVisibility(cont, boundLibraryHideForUiMode);
                }

                @Override
                public void onAdFailedToLoad(@NonNull LoadAdError loadAdError) {
                    if (adView == activeBannerAdView) {
                        return;
                    }
                    if (pendingBannerAdView == adView) {
                        pendingBannerAdView = null;
                    }
                    try {
                        adView.destroy();
                    } catch (Throwable ignored) {}
                    if (reqEpoch != adRequestEpoch.get() || bindEpoch != libraryBindEpoch.get()) {
                        return;
                    }
                    libraryAdLoading = false;
                    Activity act = actRef.get();
                    FrameLayout cont = containerRef.get();
                    if (act == null || cont == null
                            || act.isFinishing() || act.isDestroyed()
                            || boundLibraryContainerRef == null
                            || boundLibraryContainerRef.get() != cont) {
                        return;
                    }
                    hideLibraryAd(cont);
                }
            });
            adView.loadAd(buildAdRequest());
        } catch (Throwable ignored) {
            if (pendingBannerAdView != null) {
                detachAndDestroyBanner(pendingBannerAdView);
                pendingBannerAdView = null;
            }
            if (reqEpoch == adRequestEpoch.get() && bindEpoch == libraryBindEpoch.get()) {
                libraryAdLoading = false;
                hideLibraryAd(container);
            }
        }
    }

    @Nullable
    AdSize computeAnchoredAdaptiveSize(@NonNull Activity activity,
                                       @NonNull View container) {
        int adWidth = 0;
        try {
            DisplayMetrics outMetrics = activity.getResources().getDisplayMetrics();
            float density = outMetrics.density > 0 ? outMetrics.density : 1f;
            int widthPixels = container.getWidth();
            if (widthPixels <= 0 && container.getParent() instanceof View) {
                View p = (View) container.getParent();
                int pw = p.getWidth() - p.getPaddingLeft() - p.getPaddingRight();
                if (pw > 0) widthPixels = pw - Math.round(32 * density);
            }
            if (widthPixels <= 0) {
                if (activity instanceof MainActivity && ((MainActivity) activity).isTwoPane()) {
                    return null;
                }
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    widthPixels = activity.getWindowManager()
                            .getCurrentWindowMetrics().getBounds().width()
                            - Math.round(32 * density);
                } else {
                    widthPixels = outMetrics.widthPixels - Math.round(32 * density);
                }
            }
            adWidth = (int) (widthPixels / density);
            if (adWidth < 280) {
                // Container is narrower than AdMob's safe adaptive banner floor
                // (e.g. compact two-pane sidebar); skip banner rather than clip.
                return null;
            }
            return AdSize.getLargeAnchoredAdaptiveBannerAdSize(
                    activity, adWidth);
        } catch (Throwable ignored) {
            return adWidth >= 320 ? AdSize.BANNER : null;
        }
    }

    /**
     * Updates the visibility of the Library ad slot so it hides cleanly when
     * the user is searching or multi-selecting takes.
     */
    public void updateLibraryAdVisibility(@Nullable FrameLayout container,
                                          boolean hideForUiMode) {
        boundLibraryHideForUiMode = hideForUiMode;
        if (container == null) return;
        boolean studioOrRecording = studioActive
                || RecordingEngine.get().state == RecordingEngine.State.RECORDING;
        boolean shouldShow = canRequestAds() && !hideForUiMode
                && !libraryPaused
                && !showingFullScreenAd
                && !audioPlaybackActive && !studioOrRecording
                && libraryAdLoaded && container.getChildCount() > 0;
        if (shouldShow) {
            resumeActiveBanner();
        } else {
            pauseActiveBanner();
        }
        setContainerVisibleAnimated(container, shouldShow, null);
    }

    private void resumeActiveBanner() {
        if (activeBannerAdView != null) {
            try {
                activeBannerAdView.resume();
            } catch (Throwable ignored) {}
        }
    }

    private void pauseActiveBanner() {
        if (activeBannerAdView != null) {
            try {
                activeBannerAdView.pause();
            } catch (Throwable ignored) {}
        }
    }

    private void cancelLibraryContainerAnimator(@Nullable FrameLayout container) {
        if (container == null) return;
        Object prior = container.getTag(R.id.tag_ad_height_anim);
        if (prior instanceof ValueAnimator) {
            ((ValueAnimator) prior).cancel();
            container.setTag(R.id.tag_ad_height_anim, null);
        }
    }

    /**
     * Resolves and caches the container's target top and bottom vertical margins
     * in its default view tag so expand/collapse animations smoothly interpolate
     * margins in sync with height (avoiding a 1-frame vertical margin snap).
     */
    @NonNull
    private int[] resolveTargetVerticalMargins(@NonNull FrameLayout container,
                                               @NonNull ViewGroup.MarginLayoutParams mlp) {
        Object tag = container.getTag();
        int[] stored = (tag instanceof int[] && ((int[]) tag).length >= 2)
                ? (int[]) tag : null;
        if (stored == null) {
            stored = new int[]{Math.max(0, mlp.topMargin), Math.max(0, mlp.bottomMargin)};
            container.setTag(stored);
        } else if (container.getTag(R.id.tag_ad_height_anim) == null) {
            if (mlp.topMargin > 0) stored[0] = mlp.topMargin;
            if (mlp.bottomMargin > 0) stored[1] = mlp.bottomMargin;
        }
        return stored;
    }

    private void setContainerVisibleAnimated(@NonNull FrameLayout container,
                                             boolean visible,
                                             @Nullable Runnable onHidden) {
        cancelLibraryContainerAnimator(container);
        ViewGroup.LayoutParams lp = container.getLayoutParams();
        ViewGroup.MarginLayoutParams mlp = (lp instanceof ViewGroup.MarginLayoutParams)
                ? (ViewGroup.MarginLayoutParams) lp : null;
        int[] targetMargins = mlp != null ? resolveTargetVerticalMargins(container, mlp) : null;
        if (!container.isLaidOut() || !PressAnim.areAnimatorsEnabled(container.getContext())
                || lp == null) {
            if (lp != null) {
                boolean changed = false;
                if (lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    changed = true;
                }
                if (mlp != null && targetMargins != null) {
                    int desiredTop = visible ? targetMargins[0] : 0;
                    int desiredBottom = visible ? targetMargins[1] : 0;
                    if (mlp.topMargin != desiredTop || mlp.bottomMargin != desiredBottom) {
                        mlp.topMargin = desiredTop;
                        mlp.bottomMargin = desiredBottom;
                        changed = true;
                    }
                }
                if (changed) {
                    container.setLayoutParams(lp);
                }
            }
            container.setAlpha(1f);
            container.setVisibility(visible ? View.VISIBLE : View.GONE);
            if (!visible && onHidden != null) {
                onHidden.run();
            }
            return;
        }
        if (visible) {
            final int endTop = targetMargins != null ? targetMargins[0] : 0;
            final int endBottom = targetMargins != null ? targetMargins[1] : 0;
            if (container.getVisibility() == View.VISIBLE
                    && container.getAlpha() >= 0.99f
                    && lp.height == ViewGroup.LayoutParams.WRAP_CONTENT
                    && (mlp == null || (mlp.topMargin == endTop && mlp.bottomMargin == endBottom))) {
                return;
            }
            int width = container.getWidth();
            if (width <= 0 && container.getParent() instanceof View) {
                width = ((View) container.getParent()).getWidth();
            }
            if (width <= 0) {
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                if (mlp != null) {
                    mlp.topMargin = endTop;
                    mlp.bottomMargin = endBottom;
                }
                container.setLayoutParams(lp);
                container.setAlpha(1f);
                container.setVisibility(View.VISIBLE);
                return;
            }
            int widthSpec = View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY);
            int heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
            container.measure(widthSpec, heightSpec);
            int targetH = container.getMeasuredHeight();
            if (targetH <= 0) {
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                if (mlp != null) {
                    mlp.topMargin = endTop;
                    mlp.bottomMargin = endBottom;
                }
                container.setLayoutParams(lp);
                container.setAlpha(1f);
                container.setVisibility(View.VISIBLE);
                return;
            }
            boolean wasVisible = container.getVisibility() == View.VISIBLE;
            int startH = wasVisible ? Math.max(0, container.getHeight()) : 0;
            final int startTop = (mlp != null && wasVisible) ? Math.max(0, mlp.topMargin) : 0;
            final int startBottom = (mlp != null && wasVisible) ? Math.max(0, mlp.bottomMargin) : 0;
            lp.height = startH;
            if (mlp != null) {
                mlp.topMargin = startTop;
                mlp.bottomMargin = startBottom;
            }
            container.setLayoutParams(lp);
            if (!wasVisible) {
                container.setAlpha(0f);
                container.setVisibility(View.VISIBLE);
            }
            final float startAlpha = container.getAlpha();
            final boolean[] cancelled = {false};
            ValueAnimator anim = ValueAnimator.ofInt(startH, targetH);
            anim.setDuration(200L);
            anim.setInterpolator(PressAnim.SMOOTH_OUT);
            anim.addUpdateListener(a -> {
                float f = a.getAnimatedFraction();
                ViewGroup.LayoutParams cur = container.getLayoutParams();
                if (cur != null) {
                    cur.height = (Integer) a.getAnimatedValue();
                    if (cur instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams curMlp = (ViewGroup.MarginLayoutParams) cur;
                        curMlp.topMargin = Math.round(startTop + (endTop - startTop) * f);
                        curMlp.bottomMargin = Math.round(startBottom + (endBottom - startBottom) * f);
                    }
                    container.setLayoutParams(cur);
                }
                container.setAlpha(startAlpha + (1f - startAlpha) * f);
            });
            anim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationCancel(Animator animation) {
                    cancelled[0] = true;
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    if (container.getTag(R.id.tag_ad_height_anim) == animation) {
                        container.setTag(R.id.tag_ad_height_anim, null);
                    }
                    if (!cancelled[0]) {
                        ViewGroup.LayoutParams cur = container.getLayoutParams();
                        if (cur != null) {
                            cur.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                            if (cur instanceof ViewGroup.MarginLayoutParams) {
                                ViewGroup.MarginLayoutParams curMlp = (ViewGroup.MarginLayoutParams) cur;
                                curMlp.topMargin = endTop;
                                curMlp.bottomMargin = endBottom;
                            }
                            container.setLayoutParams(cur);
                        }
                        container.setAlpha(1f);
                    }
                }
            });
            container.setTag(R.id.tag_ad_height_anim, anim);
            anim.start();
        } else {
            if (container.getVisibility() == View.GONE) {
                boolean changed = false;
                if (lp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    changed = true;
                }
                if (mlp != null && (mlp.topMargin != 0 || mlp.bottomMargin != 0)) {
                    mlp.topMargin = 0;
                    mlp.bottomMargin = 0;
                    changed = true;
                }
                if (changed) {
                    container.setLayoutParams(lp);
                }
                container.setAlpha(1f);
                if (onHidden != null) onHidden.run();
                return;
            }
            int startH = container.getHeight();
            if (startH <= 0) {
                lp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                if (mlp != null) {
                    mlp.topMargin = 0;
                    mlp.bottomMargin = 0;
                }
                container.setLayoutParams(lp);
                container.setAlpha(1f);
                container.setVisibility(View.GONE);
                if (onHidden != null) onHidden.run();
                return;
            }
            final int startTop = mlp != null ? Math.max(0, mlp.topMargin) : 0;
            final int startBottom = mlp != null ? Math.max(0, mlp.bottomMargin) : 0;
            final float startAlpha = container.getAlpha();
            final boolean[] cancelled = {false};
            ValueAnimator anim = ValueAnimator.ofInt(startH, 0);
            anim.setDuration(160L);
            anim.setInterpolator(PressAnim.FAST_OUT_SLOW_IN);
            anim.addUpdateListener(a -> {
                float f = a.getAnimatedFraction();
                ViewGroup.LayoutParams cur = container.getLayoutParams();
                if (cur != null) {
                    cur.height = (Integer) a.getAnimatedValue();
                    if (cur instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams curMlp = (ViewGroup.MarginLayoutParams) cur;
                        curMlp.topMargin = Math.round(startTop * (1f - f));
                        curMlp.bottomMargin = Math.round(startBottom * (1f - f));
                    }
                    container.setLayoutParams(cur);
                }
                container.setAlpha(startAlpha * (1f - f));
            });
            anim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationCancel(Animator animation) {
                    cancelled[0] = true;
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    if (container.getTag(R.id.tag_ad_height_anim) == animation) {
                        container.setTag(R.id.tag_ad_height_anim, null);
                    }
                    if (!cancelled[0]) {
                        container.setVisibility(View.GONE);
                        ViewGroup.LayoutParams cur = container.getLayoutParams();
                        if (cur != null) {
                            cur.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                            if (cur instanceof ViewGroup.MarginLayoutParams) {
                                ViewGroup.MarginLayoutParams curMlp = (ViewGroup.MarginLayoutParams) cur;
                                curMlp.topMargin = 0;
                                curMlp.bottomMargin = 0;
                            }
                            container.setLayoutParams(cur);
                        }
                        container.setAlpha(1f);
                    }
                    if (onHidden != null) {
                        onHidden.run();
                    }
                }
            });
            container.setTag(R.id.tag_ad_height_anim, anim);
            anim.start();
        }
    }

    public void onLibraryPaused() {
        libraryPaused = true;
        pauseActiveBanner();
    }

    public void onLibraryResumed() {
        libraryPaused = false;
        FrameLayout container = boundLibraryContainerRef != null
                ? boundLibraryContainerRef.get() : null;
        Activity act = boundLibraryActivityRef != null
                ? boundLibraryActivityRef.get() : null;
        if (!libraryAdLoaded && !libraryAdLoading && !boundLibraryHideForUiMode
                && act != null && !act.isFinishing() && !act.isDestroyed()
                && container != null) {
            bindLibraryAd(act, container, false);
            return;
        }
        if (container != null) {
            updateLibraryAdVisibility(container, boundLibraryHideForUiMode);
        }
    }

    public void onLibraryDestroyed() {
        FrameLayout container = boundLibraryContainerRef != null
                ? boundLibraryContainerRef.get() : null;
        cancelLibraryContainerAnimator(container);
        libraryBindEpoch.incrementAndGet();
        libraryAdLoaded = false;
        libraryAdLoading = false;
        boundLibraryActivityRef = null;
        boundLibraryContainerRef = null;
        destroyLibraryAdsOnMain();
    }

    // ---- Placement 2, 3 & 4: Post-Save, Post-Export & Share Interstitial Ads ----

    private boolean isInterstitialAvailable() {
        if (cachedInterstitial == null) return false;
        long age = android.os.SystemClock.elapsedRealtime() - interstitialLoadedAtMs;
        if (age >= INTERSTITIAL_EXPIRY_MS) {
            cachedInterstitial = null;
            return false;
        }
        return true;
    }

    public synchronized void preloadInterstitial() {
        if (isStudioRecordingOrAudioPlaybackActive()) {
            return;
        }
        if (!sdkInitialized || !canRequestAds()
                || isInterstitialAvailable() || loadingInterstitial) {
            return;
        }
        if (!isNetworkAvailable()) {
            return;
        }
        interstitialPreloadAttemptsForTesting.incrementAndGet();
        loadingInterstitial = true;
        final int reqEpoch = adRequestEpoch.get();
        try {
            InterstitialAd.load(appCtx, INTERSTITIAL_AD_UNIT_ID,
                    buildAdRequest(),
                    new InterstitialAdLoadCallback() {
                        @Override
                        public void onAdLoaded(@NonNull InterstitialAd ad) {
                            synchronized (AdMobManager.this) {
                                if (reqEpoch != adRequestEpoch.get()) {
                                    return;
                                }
                                loadingInterstitial = false;
                                if (!canRequestAds()) {
                                    return;
                                }
                                cachedInterstitial = ad;
                                interstitialLoadedAtMs = android.os.SystemClock.elapsedRealtime();
                            }
                        }

                        @Override
                        public void onAdFailedToLoad(@NonNull LoadAdError err) {
                            synchronized (AdMobManager.this) {
                                if (reqEpoch != adRequestEpoch.get()) {
                                    return;
                                }
                                loadingInterstitial = false;
                                cachedInterstitial = null;
                            }
                        }
                    });
        } catch (Throwable ignored) {
            loadingInterstitial = false;
        }
    }

    /**
     * Evaluates whether a post-action Interstitial ad is allowed to show right
     * now based on frequency capping ({@link #INTERSTITIAL_ACTION_INTERVAL}),
     * minimum cooldown ({@link #INTERSTITIAL_COOLDOWN_MS}), and audio-studio
     * safety.
     *
     * <p><b>Why Post-Save Previously Failed:</b> During
     * {@code StudioFragment.runSaveDispatch()}, {@link #onTakeSaved(Activity)}
     * runs on the UI thread while {@code ConversionJobs.dispatchSave()} is
     * still starting on a background thread—meaning
     * {@code RecordingEngine.get().hasSession()} is still {@code true} with
     * {@code engine.isSaving() == true}. Checking {@code hasSession()} blocked
     * every save while allowing exports. We now check
     * {@link #isActivelyCapturingOrPlaying()}, which allows the post-save ad
     * as soon as capture has stopped or entered saving state!
     */
    public boolean recordActionAndEvaluateInterstitialEligibility(long nowMs) {
        if (!canRequestAds()) return false;
        SharedPreferences prefs = appCtx.getSharedPreferences(
                PREFS, Context.MODE_PRIVATE);
        int count = prefs.getInt(KEY_AD_COMPLETED_ACTIONS, 0) + 1;
        long lastShown = readBootScopedTimestamp(
                prefs, KEY_LAST_FULLSCREEN_AD_MS, KEY_LAST_FULLSCREEN_BOOT_COUNT);
        prefs.edit().putInt(KEY_AD_COMPLETED_ACTIONS, count).apply();

        if (isActivelyCapturingOrPlaying()) {
            return false;
        }
        if (count % INTERSTITIAL_ACTION_INTERVAL != 0) {
            return false;
        }
        if (withinCooldown(lastShown, nowMs, INTERSTITIAL_COOLDOWN_MS)) {
            return false;
        }
        return true;
    }

    /** True when the persisted timestamp is recent (clock-skew safe). */
    private static boolean withinCooldown(long last, long nowMs, long cooldownMs) {
        // A persisted wall-clock value from an older build is always in the
        // far future relative to a fresh elapsedRealtime: treat it as expired.
        return last > 0L && nowMs >= last && (nowMs - last) < cooldownMs;
    }

    /**
     * True only when the user is actively recording audio into the microphone
     * (and NOT in the middle of saving/exiting Studio) or actively playing a
     * take in the Library.
     */
    private boolean isActivelyCapturingOrPlaying() {
        if (showingFullScreenAd || audioPlaybackActive) return true;
        try {
            RecordingEngine engine = RecordingEngine.get();
            if (engine.state == RecordingEngine.State.RECORDING
                    && !engine.isSaving()) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Stricter check used only by Warm-Resume App Open ads so an App Open ad
     * does not cover an unfinalised paused recording session.
     */
    private boolean hasActiveOrPausedRecordingOrPlayback() {
        if (showingFullScreenAd || audioPlaybackActive) return true;
        try {
            if (RecordingEngine.get().hasSession()
                    && !RecordingEngine.get().isSaving()) {
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Called when a take is saved in {@link StudioFragment} and transitions
     * back to {@link LibraryFragment}. Dispatches after a brief 350ms UI beat
     * so the {@code STU -> LIB} fragment transaction and "Take saved" banner
     * settle cleanly before {@code AdActivity} launches.
     */
    public void onTakeSaved(@Nullable Activity activity) {
        if (activity == null) return;
        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final Runnable runnable = new Runnable() {
            @Override
            public void run() {
                synchronized (AdMobManager.this) {
                    if (pendingPostSaveAdRunnable == this) {
                        pendingPostSaveAdRunnable = null;
                    }
                }
                if (!isAdsEnabled()) return;
                Activity act = actRef.get();
                if (isActivityInForeground(act)) {
                    maybeShowPostActionInterstitial(act, null);
                }
            }
        };
        synchronized (this) {
            if (!isAdsEnabled()) return;
            if (pendingPostSaveAdRunnable != null) {
                mainHandler.removeCallbacks(pendingPostSaveAdRunnable);
            }
            pendingPostSaveAdRunnable = runnable;
            mainHandler.postDelayed(runnable, POST_SAVE_TRANSITION_DELAY_MS);
        }
    }

    /**
     * Called when an audio export to a folder completes in
     * {@link LibraryFragment}.
     */
    public void onExportCompleted(@Nullable Activity activity) {
        maybeShowPostActionInterstitial(activity, null);
    }

    /**
     * Called when the user selects <b>Share</b> on the Export menu in
     * {@link LibraryFragment}. The share sheet always launches immediately;
     * a post-action interstitial may follow it at natural break-points
     * (never before the user's action), subject to frequency capping.
     */
    public void onShareRequested(@Nullable Activity activity,
                                 @NonNull Runnable onProceedToShare) {
        suppressNextAppOpen();
        try {
            onProceedToShare.run();
        } finally {
            if (isAdsEnabled()) {
                preloadInterstitial();
            }
        }
    }

    private void maybeShowPostActionInterstitial(@Nullable Activity activity,
                                                 @Nullable Runnable onAfterAd) {
        if (!canRequestAds() || umpFormShowing || isBillingInAppMessageShowingActive()) {
            if (onAfterAd != null) onAfterAd.run();
            return;
        }
        if (!isActivityInForeground(activity)) {
            preloadInterstitial();
            if (onAfterAd != null) onAfterAd.run();
            return;
        }
        boolean inStudio = studioActive
                || (activity instanceof MainActivity && ((MainActivity) activity).isInStudio());
        if (inStudio || hasShowingModal(activity)) {
            preloadInterstitial();
            if (onAfterAd != null) onAfterAd.run();
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        boolean eligible = recordActionAndEvaluateInterstitialEligibility(now);
        if (!eligible || !isInterstitialAvailable()) {
            preloadInterstitial();
            if (onAfterAd != null) onAfterAd.run();
            return;
        }
        showCachedInterstitialNow(activity, now, onAfterAd);
    }

    private void showCachedInterstitialNow(@NonNull Activity activity,
                                           long now,
                                           @Nullable Runnable onAfterAd) {
        final InterstitialAd ad;
        synchronized (this) {
            if (!canRequestAds() || !isInterstitialAvailable() || showingFullScreenAd
                    || umpFormShowing || isBillingInAppMessageShowingActive()) {
                ad = null;
            } else {
                ad = cachedInterstitial;
                cachedInterstitial = null;
                showingFullScreenAd = true;
            }
        }
        if (ad == null) {
            if (onAfterAd != null) onAfterAd.run();
            return;
        }
        applyAudioSafeSettings();
        FrameLayout libContainer = boundLibraryContainerRef != null
                ? boundLibraryContainerRef.get() : null;
        if (libContainer != null) {
            cancelLibraryContainerAnimator(libContainer);
            if (libContainer.getVisibility() == View.VISIBLE) {
                ViewGroup.LayoutParams curLp = libContainer.getLayoutParams();
                if (curLp instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams curMlp = (ViewGroup.MarginLayoutParams) curLp;
                    resolveTargetVerticalMargins(libContainer, curMlp);
                    curMlp.topMargin = 0;
                    curMlp.bottomMargin = 0;
                    curMlp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    libContainer.setLayoutParams(curMlp);
                }
                libContainer.setVisibility(View.GONE);
            }
        }
        pauseActiveBanner();
        OptionsSheet.dismissTopPopupIfShowing();
        final boolean[] callbackRan = {false};
        final Runnable fireAfter = () -> {
            if (callbackRan[0]) return;
            callbackRan[0] = true;
            if (onAfterAd != null) {
                try {
                    onAfterAd.run();
                } catch (Throwable ignored) {}
            }
        };
        try {
            ad.setFullScreenContentCallback(new FullScreenContentCallback() {
                @Override
                public void onAdDismissedFullScreenContent() {
                    showingFullScreenAd = false;
                    syncBoundLibraryAdVisibilityOnMain();
                    preloadInterstitial();
                    fireAfter.run();
                }

                @Override
                public void onAdFailedToShowFullScreenContent(
                        @NonNull AdError adError) {
                    showingFullScreenAd = false;
                    syncBoundLibraryAdVisibilityOnMain();
                    preloadInterstitial();
                    fireAfter.run();
                }

                @Override
                public void onAdShowedFullScreenContent() {
                    showingFullScreenAd = true;
                    recordFullScreenAdShown(
                            android.os.SystemClock.elapsedRealtime(), false);
                }
            });
            ad.show(activity);
        } catch (Throwable ignored) {
            showingFullScreenAd = false;
            syncBoundLibraryAdVisibilityOnMain();
            preloadInterstitial();
            fireAfter.run();
        }
    }

    // ---- Placement 5: Warm-Resume App Open Ad (Library Only) ----

    public synchronized void preloadAppOpenAd() {
        if (isStudioRecordingOrAudioPlaybackActive()) {
            return;
        }
        if (!sdkInitialized || !canRequestAds()
                || isAppOpenAdAvailable() || loadingAppOpen) {
            return;
        }
        if (!isNetworkAvailable()) {
            return;
        }
        appOpenPreloadAttemptsForTesting.incrementAndGet();
        loadingAppOpen = true;
        final int reqEpoch = adRequestEpoch.get();
        try {
            AppOpenAd.load(appCtx, APP_OPEN_AD_UNIT_ID,
                    buildAdRequest(),
                    new AppOpenAd.AppOpenAdLoadCallback() {
                        @Override
                        public void onAdLoaded(@NonNull AppOpenAd ad) {
                            synchronized (AdMobManager.this) {
                                if (reqEpoch != adRequestEpoch.get()) {
                                    return;
                                }
                                loadingAppOpen = false;
                                if (!canRequestAds()) {
                                    return;
                                }
                                cachedAppOpenAd = ad;
                                appOpenLoadedAtMs = android.os.SystemClock.elapsedRealtime();
                            }
                        }

                        @Override
                        public void onAdFailedToLoad(@NonNull LoadAdError err) {
                            synchronized (AdMobManager.this) {
                                if (reqEpoch != adRequestEpoch.get()) {
                                    return;
                                }
                                loadingAppOpen = false;
                                cachedAppOpenAd = null;
                            }
                        }
                    });
        } catch (Throwable ignored) {
            loadingAppOpen = false;
        }
    }

    private boolean isAppOpenAdAvailable() {
        if (appOpenAdAvailableForTesting) return true;
        if (cachedAppOpenAd == null) return false;
        long age = android.os.SystemClock.elapsedRealtime() - appOpenLoadedAtMs;
        if (age >= APP_OPEN_EXPIRY_MS) {
            cachedAppOpenAd = null;
            return false;
        }
        return true;
    }

    /**
     * Evaluates whether a warm-resume App Open ad is eligible to be shown.
     * Requires a true background-to-foreground transition, skips cold start,
     * and blocks whenever the user is in Studio, recording, or playing audio.
     */
    public boolean canShowAppOpenAd(boolean inStudio, long nowMs) {
        if (!coldStartSeen) {
            coldStartSeen = true;
            wasBackgrounded = false;
            return false;
        }
        boolean bg = wasBackgrounded;
        wasBackgrounded = false;
        boolean suppressed = suppressNextAppOpen;
        suppressNextAppOpen = false;
        if (!bg || suppressed || umpFormShowing || isBillingInAppMessageShowingActive()
                || !canRequestAds() || inStudio || studioActive
                || hasActiveOrPausedRecordingOrPlayback()) {
            return false;
        }
        SharedPreferences prefs = appCtx.getSharedPreferences(
                PREFS, Context.MODE_PRIVATE);
        long lastFull = readBootScopedTimestamp(
                prefs, KEY_LAST_FULLSCREEN_AD_MS, KEY_LAST_FULLSCREEN_BOOT_COUNT);
        long lastAppOpen = readBootScopedTimestamp(
                prefs, KEY_LAST_APP_OPEN_AD_MS, KEY_LAST_APP_OPEN_BOOT_COUNT);
        if (withinCooldown(lastFull, nowMs, INTERSTITIAL_COOLDOWN_MS)) {
            return false;
        }
        if (withinCooldown(lastAppOpen, nowMs, APP_OPEN_COOLDOWN_MS)) {
            return false;
        }
        return true;
    }

    /**
     * Called from {@link MainActivity#onResume()} to show an App Open ad on
     * warm foreground returns when the user is on the Library screen and no
     * recording or playback is active.
     */
    private static final WeakHashMap<Dialog, Boolean> TRACKED_MODAL_DIALOGS =
            new WeakHashMap<>();

    /**
     * Registers a raw {@link Dialog} modal so full-screen ads and Play transactional
     * in-app messages are suppressed while {@link Dialog#isShowing()} is {@code true}.
     * Uses weak keys so dismissed or garbage-collected dialogs never leak or skew state.
     */
    static void registerModalDialog(@Nullable Dialog dialog) {
        if (dialog == null) return;
        synchronized (TRACKED_MODAL_DIALOGS) {
            TRACKED_MODAL_DIALOGS.put(dialog, Boolean.TRUE);
        }
    }

    /** Removes a previously registered modal dialog from active tracking. */
    static void unregisterModalDialog(@Nullable Dialog dialog) {
        if (dialog == null) return;
        synchronized (TRACKED_MODAL_DIALOGS) {
            TRACKED_MODAL_DIALOGS.remove(dialog);
        }
        AdMobManager mgr = instance;
        if (mgr != null && !mgr.sdkInitialized && !mgr.sdkInitInProgress
                && mgr.isAdsEnabled()
                && (!mgr.shouldSkipConsentInit() || mgr.isConsentSessionResolved())
                && !hasActiveTrackedModalDialog()) {
            mgr.mainHandler.post(() -> {
                if (mgr.sdkInitialized || mgr.sdkInitInProgress
                        || !mgr.isAdsEnabled() || hasActiveTrackedModalDialog()) {
                    return;
                }
                Activity liveAct = mgr.resolveLiveActivity(null);
                if (liveAct == null || hasShowingModal(liveAct)) {
                    return;
                }
                if (mgr.shouldSkipConsentInit()) {
                    mgr.maybeRetryDeferredOrFailedSdkInit(liveAct);
                } else {
                    mgr.init(liveAct);
                }
            });
        }
    }

    /** Returns {@code true} if any tracked raw {@link Dialog} is currently showing. */
    static boolean hasActiveTrackedModalDialog() {
        return hasActiveTrackedModalDialog(null);
    }

    static boolean hasActiveTrackedModalDialog(@Nullable Activity activity) {
        synchronized (TRACKED_MODAL_DIALOGS) {
            for (Dialog d : TRACKED_MODAL_DIALOGS.keySet()) {
                if (d == null) continue;
                try {
                    if (!d.isShowing()) continue;
                    if (activity == null) {
                        return true;
                    }
                    Activity owner = d.getOwnerActivity();
                    if (owner == null) {
                        owner = PaneModalHelper.resolveActivity(d.getContext());
                    }
                    if (owner == null || owner == activity) {
                        return true;
                    }
                } catch (Throwable ignored) {}
            }
        }
        return false;
    }

    /**
     * Returns {@code true} when any {@link androidx.fragment.app.DialogFragment} or
     * tracked raw {@link Dialog} modal is currently showing on {@code activity}.
     */
    static boolean hasShowingModal(@Nullable Activity activity) {
        return hasShowingDialogFragment(activity) || hasActiveTrackedModalDialog(activity);
    }

    static void clearTrackedModalDialogsForTesting() {
        synchronized (TRACKED_MODAL_DIALOGS) {
            TRACKED_MODAL_DIALOGS.clear();
        }
    }

    static boolean hasShowingDialogFragment(@Nullable Activity activity) {
        if (!(activity instanceof androidx.fragment.app.FragmentActivity)) {
            return false;
        }
        try {
            androidx.fragment.app.FragmentManager fm =
                    ((androidx.fragment.app.FragmentActivity) activity)
                            .getSupportFragmentManager();
            for (androidx.fragment.app.Fragment f : fm.getFragments()) {
                if (f instanceof androidx.fragment.app.DialogFragment) {
                    Dialog d =
                            ((androidx.fragment.app.DialogFragment) f).getDialog();
                    if (d != null && d.isShowing()) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public void onMainActivityResumed(@NonNull Activity activity,
                                      boolean inStudio) {
        lastActivityRef = new WeakReference<>(activity);
        cancelPendingAppOpenRunnable();
        if (isAdsEnabled()) {
            registerNetworkReconnectCallback();
        } else {
            unregisterNetworkReconnectCallback();
        }
        if (!sdkInitialized && !sdkInitInProgress
                && (!shouldSkipConsentInit() || isConsentSessionResolved())
                && isNetworkAvailable() && isAdsEnabled()) {
            final WeakReference<Activity> initActRef = new WeakReference<>(activity);
            mainHandler.post(() -> {
                Activity liveAct = initActRef.get();
                if (liveAct != null && !liveAct.isFinishing() && !liveAct.isDestroyed()
                        && !sdkInitialized && !sdkInitInProgress
                        && isNetworkAvailable() && isAdsEnabled()) {
                    if (shouldSkipConsentInit()) {
                        maybeRetryDeferredOrFailedSdkInit(liveAct);
                    } else {
                        init(liveAct);
                    }
                }
            });
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (!inStudio) {
            preloadInterstitial();
        }
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        // Cold start, non-backgrounded resume, pre-existing suppression, or an already-showing
        // DialogFragment consumes the warm-resume flags immediately without scheduling a deferred check.
        if (!coldStartSeen || !wasBackgrounded || hasShowingModal(activity) || suppressNextAppOpen) {
            canShowAppOpenAd(inStudio, now);
            if (!inStudio) {
                preloadAppOpenAd();
            }
            return;
        }
        if (!isAppOpenAdAvailable()) {
            canShowAppOpenAd(inStudio, now);
            if (!inStudio) {
                preloadAppOpenAd();
            }
            return;
        }
        // Defer briefly on mainHandler (120ms) so WindowManagerService delivers
        // onWindowFocusChanged(true) on warm resume while still blocking Dialog/Sheet overlays.
        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        final Runnable[] holder = new Runnable[1];
        final Runnable showCheck = () -> {
            synchronized (AdMobManager.this) {
                if (pendingAppOpenAdRunnable != holder[0]) {
                    return;
                }
                pendingAppOpenAdRunnable = null;
            }
            Activity act = actRef.get();
            if (!isActivityResumed(act)) {
                wasBackgrounded = false;
                if (!inStudio) {
                    preloadAppOpenAd();
                }
                return;
            }
            if (!act.hasWindowFocus() || hasShowingModal(act)) {
                wasBackgrounded = false;
                if (!inStudio) {
                    preloadAppOpenAd();
                }
                return;
            }
            long showNow = android.os.SystemClock.elapsedRealtime();
            if (!canShowAppOpenAd(inStudio, showNow)) {
                if (!inStudio) {
                    preloadAppOpenAd();
                }
                return;
            }
            showCachedAppOpenAdNow(act);
        };
        holder[0] = showCheck;
        cancelPendingAppOpenRunnable();
        synchronized (this) {
            pendingAppOpenAdRunnable = showCheck;
        }
        mainHandler.postDelayed(showCheck, APP_OPEN_FOCUS_SETTLE_DELAY_MS);
    }

    private void showCachedAppOpenAdNow(@NonNull Activity activity) {
        final AppOpenAd ad;
        synchronized (this) {
            if (!canRequestAds() || !isAppOpenAdAvailable() || cachedAppOpenAd == null
                    || showingFullScreenAd || umpFormShowing
                    || isBillingInAppMessageShowingActive()) {
                ad = null;
            } else {
                ad = cachedAppOpenAd;
                cachedAppOpenAd = null;
                showingFullScreenAd = true;
            }
        }
        if (ad == null) {
            preloadAppOpenAd();
            return;
        }
        applyAudioSafeSettings();
        // Never display an App Open ad on top of a visible Library ad or floating popup.
        FrameLayout libContainer = boundLibraryContainerRef != null
                ? boundLibraryContainerRef.get() : null;
        if (libContainer != null) {
            cancelLibraryContainerAnimator(libContainer);
            if (libContainer.getVisibility() == View.VISIBLE) {
                ViewGroup.LayoutParams curLp = libContainer.getLayoutParams();
                if (curLp instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams curMlp = (ViewGroup.MarginLayoutParams) curLp;
                    resolveTargetVerticalMargins(libContainer, curMlp);
                    curMlp.topMargin = 0;
                    curMlp.bottomMargin = 0;
                    curMlp.height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    libContainer.setLayoutParams(curMlp);
                }
                libContainer.setVisibility(View.GONE);
            }
        }
        pauseActiveBanner();
        OptionsSheet.dismissTopPopupIfShowing();
        try {
            ad.setFullScreenContentCallback(new FullScreenContentCallback() {
                @Override
                public void onAdDismissedFullScreenContent() {
                    showingFullScreenAd = false;
                    syncBoundLibraryAdVisibilityOnMain();
                    preloadAppOpenAd();
                }

                @Override
                public void onAdFailedToShowFullScreenContent(
                        @NonNull AdError adError) {
                    showingFullScreenAd = false;
                    syncBoundLibraryAdVisibilityOnMain();
                    preloadAppOpenAd();
                }

                @Override
                public void onAdShowedFullScreenContent() {
                    showingFullScreenAd = true;
                    recordFullScreenAdShown(
                            android.os.SystemClock.elapsedRealtime(), true);
                }
            });
            ad.show(activity);
        } catch (Throwable ignored) {
            showingFullScreenAd = false;
            syncBoundLibraryAdVisibilityOnMain();
            preloadAppOpenAd();
        }
    }

    private volatile int cachedBootCount = Integer.MIN_VALUE;

    private int getCurrentBootCount() {
        int cached = cachedBootCount;
        if (cached != Integer.MIN_VALUE) {
            return cached;
        }
        int bc = -1;
        try {
            bc = android.provider.Settings.Global.getInt(
                    appCtx.getContentResolver(),
                    android.provider.Settings.Global.BOOT_COUNT, -1);
        } catch (Throwable ignored) {
            bc = -1;
        }
        cachedBootCount = bc;
        return bc;
    }

    private long readBootScopedTimestamp(SharedPreferences prefs,
                                         String tsKey, String bootKey) {
        long ts = prefs.getLong(tsKey, 0L);
        if (ts <= 0L) return 0L;
        int currentBoot = getCurrentBootCount();
        int savedBoot = prefs.getInt(bootKey, -1);
        if (currentBoot >= 0 && savedBoot >= 0 && savedBoot != currentBoot) {
            return 0L;
        }
        return ts;
    }

    void recordFullScreenAdShown(long nowMs, boolean isAppOpen) {
        int currentBoot = getCurrentBootCount();
        SharedPreferences prefs = appCtx.getSharedPreferences(
                PREFS, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = prefs.edit()
                .putLong(KEY_LAST_FULLSCREEN_AD_MS, nowMs)
                .putInt(KEY_LAST_FULLSCREEN_BOOT_COUNT, currentBoot);
        if (isAppOpen) {
            ed.putLong(KEY_LAST_APP_OPEN_AD_MS, nowMs)
                    .putInt(KEY_LAST_APP_OPEN_BOOT_COUNT, currentBoot);
        }
        ed.apply();
    }

    void setSdkInitializedForTesting(boolean initialized) {
        if (!initialized) {
            this.testResetEpoch.incrementAndGet();
        }
        this.sdkInitialized = initialized;
        this.mobileAdsInitStarted.set(initialized);
    }

    boolean isSdkInitializedForTesting() {
        return sdkInitialized;
    }

    int getAdRequestEpochForTesting() {
        return adRequestEpoch.get();
    }

    int getLibraryBindEpochForTesting() {
        return libraryBindEpoch.get();
    }

    void setLibraryAdLoadedForTesting(boolean loaded) {
        this.libraryAdLoaded = loaded;
    }

    void setLibraryAdLoadingForTesting(boolean loading) {
        this.libraryAdLoading = loading;
    }

    private volatile boolean appOpenAdAvailableForTesting;

    void setAppOpenAdAvailableForTesting(boolean available) {
        this.appOpenAdAvailableForTesting = available;
    }

    boolean isSuppressNextAppOpenForTesting() {
        return suppressNextAppOpen;
    }

    boolean isPendingAppOpenAdScheduledForTesting() {
        synchronized (this) {
            return pendingAppOpenAdRunnable != null;
        }
    }

    boolean isPendingPostSaveAdScheduledForTesting() {
        synchronized (this) {
            return pendingPostSaveAdRunnable != null;
        }
    }

    private final AtomicInteger initAttemptsForTesting = new AtomicInteger(0);
    private final AtomicInteger mobileAdsInitAttemptsForTesting = new AtomicInteger(0);
    private final AtomicInteger interstitialPreloadAttemptsForTesting = new AtomicInteger(0);
    private final AtomicInteger appOpenPreloadAttemptsForTesting = new AtomicInteger(0);

    int getInitAttemptsForTesting() {
        return initAttemptsForTesting.get();
    }

    int getMobileAdsInitAttemptsForTesting() {
        return mobileAdsInitAttemptsForTesting.get();
    }

    int getInterstitialPreloadAttemptsForTesting() {
        return interstitialPreloadAttemptsForTesting.get();
    }

    int getAppOpenPreloadAttemptsForTesting() {
        return appOpenPreloadAttemptsForTesting.get();
    }

    boolean isSdkInitInProgressForTesting() {
        return sdkInitInProgress;
    }

    void setSdkInitInProgressForTesting(boolean inProgress) {
        this.sdkInitInProgress = inProgress;
    }

    void setEntitlementResolvedForTesting(boolean resolved) {
        this.entitlementResolved = resolved;
    }

    void setUmpFormShowingForTesting(boolean showing) {
        this.umpFormShowing = showing;
    }

    boolean isColdStartSeenForTesting() {
        return coldStartSeen;
    }

    boolean isWasBackgroundedForTesting() {
        return wasBackgrounded;
    }

    void setUmpConsentGatewayForTesting(@Nullable UmpConsentGateway gateway) {
        this.umpConsentGateway = gateway != null ? gateway : DEFAULT_UMP_CONSENT_GATEWAY;
    }

    static void setTestOverrideCanRequestAds(@Nullable Boolean override) {
        testOverrideCanRequestAds = override;
    }

    synchronized boolean isConsentSessionResolvedForTesting() {
        return consentSessionResolved;
    }

    synchronized int getConsentErrorAttemptsForTesting() {
        return consentErrorAttempts;
    }

    synchronized long getConsentErrorBackoffUntilElapsedMsForTesting() {
        return consentErrorBackoffUntilElapsedMs;
    }

    void triggerNetworkReconnectedForTesting() {
        onNetworkReconnected();
    }

    void postOnMainHandlerForTesting(@NonNull Runnable r, long delayMs) {
        mainHandler.postDelayed(r, delayMs);
    }

    /** Reset state helper for deterministic unit tests. */
    @android.annotation.SuppressLint("ApplySharedPref")
    void resetForTesting() {
        synchronized (this) {
            testResetEpoch.incrementAndGet();
            lastAppliedEntitlementGeneration = -1L;
            consentSessionResolved = false;
            consentErrorBackoffUntilElapsedMs = 0L;
            consentErrorAttempts = 0;
            cancelPendingAppOpenRunnable();
            if (pendingPostSaveAdRunnable != null) {
                mainHandler.removeCallbacks(pendingPostSaveAdRunnable);
                pendingPostSaveAdRunnable = null;
            }
            mainHandler.removeCallbacksAndMessages(null);
        }
        testOverrideCanRequestAds = null;
        umpConsentGateway = DEFAULT_UMP_CONSENT_GATEWAY;
        unregisterNetworkReconnectCallback();
        proUnlocked = false;
        entitlementResolved = true;
        sdkInitialized = false;
        sdkInitInProgress = false;
        initAttemptsForTesting.set(0);
        mobileAdsInitAttemptsForTesting.set(0);
        interstitialPreloadAttemptsForTesting.set(0);
        appOpenPreloadAttemptsForTesting.set(0);
        mobileAdsInitStarted.set(false);
        umpFormShowing = false;
        clearTrackedModalDialogsForTesting();
        billingInAppMessageShowing = false;
        billingInAppMessageShownAtElapsedMs = 0L;
        coldStartSeen = false;
        wasBackgrounded = false;
        suppressNextAppOpen = false;
        libraryPaused = false;
        audioPlaybackActive = false;
        genericAudioPlaybackActive = false;
        libraryAudioPlaybackActive = false;
        studioAudioPlaybackActive = false;
        studioActive = false;
        showingFullScreenAd = false;
        libraryAdLoaded = false;
        libraryAdLoading = false;
        lastActivityRef = null;
        boundLibraryActivityRef = null;
        boundLibraryContainerRef = null;
        boundLibraryHideForUiMode = false;
        activeNativeAd = null;
        activeBannerAdView = null;
        pendingBannerAdView = null;
        cachedInterstitial = null;
        interstitialLoadedAtMs = 0L;
        loadingInterstitial = false;
        cachedAppOpenAd = null;
        appOpenAdAvailableForTesting = false;
        appOpenLoadedAtMs = 0L;
        loadingAppOpen = false;
        adRequestEpoch.set(0);
        libraryBindEpoch.set(0);
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_AD_COMPLETED_ACTIONS)
                .remove(KEY_LAST_FULLSCREEN_AD_MS)
                .remove(KEY_LAST_APP_OPEN_AD_MS)
                .remove(KEY_LAST_FULLSCREEN_BOOT_COUNT)
                .remove(KEY_LAST_APP_OPEN_BOOT_COUNT)
                .commit();
    }
}
