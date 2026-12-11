package com.takeone.studio;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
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

    private static volatile AdMobManager instance;
    private static volatile Boolean testOverrideAdsEnabled = null;

    private volatile Context appCtx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile boolean sdkInitialized = false;
    private volatile boolean sdkInitInProgress = false;
    private final AtomicBoolean mobileAdsInitStarted = new AtomicBoolean(false);
    private volatile boolean umpFormShowing = false;
    private volatile boolean networkCallbackRegistered = false;
    private volatile boolean audioPlaybackActive = false;
    private volatile boolean showingFullScreenAd = false;
    private volatile boolean coldStartSeen = false;
    private volatile boolean wasBackgrounded = false;
    private volatile boolean suppressNextAppOpen = false;
    private volatile boolean libraryPaused = false;
    private final AtomicInteger adRequestEpoch = new AtomicInteger(0);
    private final AtomicInteger libraryBindEpoch = new AtomicInteger(0);
    private WeakReference<Activity> lastActivityRef;

    private volatile InterstitialAd cachedInterstitial;
    private volatile long interstitialLoadedAtMs = 0L;
    private boolean loadingInterstitial = false;

    private volatile AppOpenAd cachedAppOpenAd;
    private volatile long appOpenLoadedAtMs = 0L;
    private boolean loadingAppOpen = false;

    private NativeAd activeNativeAd;
    private AdView activeBannerAdView;
    private AdView pendingBannerAdView;
    private boolean libraryAdLoaded = false;
    private boolean libraryAdLoading = false;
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
        if (testOverrideAdsEnabled != null) {
            return testOverrideAdsEnabled;
        }
        if (isRunningUnderAutomatedTest()) {
            return false;
        }
        return true;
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
        unregisterNetworkReconnectCallback();
        clearCachedAds();
    }

    private void onNetworkReconnected() {
        if (!isAdsEnabled()) {
            unregisterNetworkReconnectCallback();
            return;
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
    public synchronized void init(@NonNull Context context) {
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
        Activity consentAct = context instanceof android.app.Activity
                ? (android.app.Activity) context : null;
        if (consentAct != null) {
            lastActivityRef = new WeakReference<>(consentAct);
        }
        if (consentAct == null && boundLibraryActivityRef != null) {
            consentAct = boundLibraryActivityRef.get();
        }
        if (consentAct == null && lastActivityRef != null) {
            consentAct = lastActivityRef.get();
        }
        // UMP needs an Activity to present the European or US state form.
        if (consentAct == null || consentAct.isFinishing()
                || consentAct.isDestroyed()) {
            return;
        }
        sdkInitInProgress = true;
        requestConsentThenInitialize(consentAct);
    }

    /**
     * Runs Google's UMP flow on every launch. The same SDK serves the European
     * regulations message (EEA/UK/CH) and the US state regulations message;
     * which one is shown is decided by the published AdMob messages and the
     * device's region. Ads are only initialised when {@link #canRequestAds()}
     * allows it.
     */
    private void requestConsentThenInitialize(@NonNull Activity activity) {
        ConsentRequestParameters params = new ConsentRequestParameters.Builder()
                .setTagForUnderAgeOfConsent(false)
                .build();
        ConsentInformation consent = UserMessagingPlatform
                .getConsentInformation(appCtx);
        final WeakReference<Activity> actRef = new WeakReference<>(activity);
        consent.requestConsentInfoUpdate(activity, params, () -> {
            Activity act = actRef.get();
            if (act == null || act.isFinishing() || act.isDestroyed()) {
                sdkInitInProgress = false;
                return;
            }
            final boolean formWasRequired = consent.isConsentFormAvailable()
                    && consent.getConsentStatus()
                            == ConsentInformation.ConsentStatus.REQUIRED;
            if (formWasRequired) {
                umpFormShowing = true;
            }
            UserMessagingPlatform.loadAndShowConsentFormIfRequired(act, formError -> {
                umpFormShowing = false;
                maybeInitAdsSdk(formWasRequired);
            });
            if (!formWasRequired && consent.canRequestAds()) {
                maybeInitAdsSdk(false);
            }
        }, formError -> maybeInitAdsSdk());
    }

    /** True once Google's UMP SDK says ads may be requested. */
    public boolean canRequestAds() {
        if (!isAdsEnabled()) return false;
        if (testOverrideAdsEnabled != null) return true;
        try {
            return UserMessagingPlatform.getConsentInformation(appCtx)
                    .canRequestAds();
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
            return UserMessagingPlatform.getConsentInformation(appCtx)
                    .getPrivacyOptionsRequirementStatus()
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

    /**
     * Marks genuine backgrounding from {@link MainActivity#onStop()} while
     * ignoring configuration changes, finishing, and full-screen ad/UMP modals.
     */
    public void onMainActivityStopped(boolean isChangingConfigurations,
                                      boolean isFinishing) {
        if (!isChangingConfigurations && !isFinishing
                && !showingFullScreenAd && !umpFormShowing) {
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
        try {
            umpFormShowing = true;
            UserMessagingPlatform.showPrivacyOptionsForm(activity, formError -> {
                umpFormShowing = false;
                if (formError != null) {
                    if (onResult != null) onResult.accept(false);
                    return;
                }
                // Always clear cached ads on consent form dismissal so stale
                // personalized ads are never shown if the user withdrew or
                // narrowed consent.
                clearCachedAds();
                if (canRequestAds()) {
                    if (!sdkInitialized) {
                        maybeInitAdsSdk();
                    } else {
                        reloadAdsAfterConsentChange();
                    }
                }
                if (onResult != null) onResult.accept(true);
            });
        } catch (Throwable ignored) {
            umpFormShowing = false;
            suppressNextAppOpen = false;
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
        adRequestEpoch.incrementAndGet();
        libraryBindEpoch.incrementAndGet();
        cachedInterstitial = null;
        interstitialLoadedAtMs = 0L;
        loadingInterstitial = false;
        cachedAppOpenAd = null;
        appOpenLoadedAtMs = 0L;
        loadingAppOpen = false;
        libraryAdLoaded = false;
        libraryAdLoading = false;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            clearLibraryViewsOnMainThread();
        } else {
            mainHandler.post(this::clearLibraryViewsOnMainThread);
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
            try {
                pendingBannerAdView.destroy();
            } catch (Throwable ignored) {
            }
            pendingBannerAdView = null;
        }
        if (activeBannerAdView != null) {
            try {
                activeBannerAdView.destroy();
            } catch (Throwable ignored) {
            }
            activeBannerAdView = null;
        }
    }

    private void clearLibraryViewsOnMainThread() {
        destroyLibraryAdsOnMain();
        FrameLayout container = boundLibraryContainerRef != null
                ? boundLibraryContainerRef.get() : null;
        if (container != null) {
            setContainerVisibleAnimated(container, false, container::removeAllViews);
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
        new Thread(() -> {
            try {
                applyAudioSafeSettings();
                MobileAds.initialize(appCtx, initializationStatus -> {
                    sdkInitialized = true;
                    sdkInitInProgress = false;
                    mainHandler.post(() -> {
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
            MobileAds.setAppMuted(true);
            MobileAds.setAppVolume(0f);
            RequestConfiguration config = new RequestConfiguration.Builder()
                    .setTagForChildDirectedTreatment(
                            RequestConfiguration.TAG_FOR_CHILD_DIRECTED_TREATMENT_FALSE)
                    .setTagForUnderAgeOfConsent(
                            RequestConfiguration.TAG_FOR_UNDER_AGE_OF_CONSENT_FALSE)
                    .setMaxAdContentRating(
                            RequestConfiguration.MAX_AD_CONTENT_RATING_PG)
                    .build();
            MobileAds.setRequestConfiguration(config);
        } catch (Throwable ignored) {}
    }

    private volatile boolean studioActive = false;

    public void setAudioPlaybackActive(boolean active) {
        if (this.audioPlaybackActive == active) return;
        this.audioPlaybackActive = active;
        syncBoundLibraryAdVisibilityOnMain();
    }

    public void setStudioActive(boolean active) {
        if (this.studioActive == active) return;
        this.studioActive = active;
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

        if (!sdkInitialized || !canRequestAds() || hideForUiMode) {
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
        final int bindEpoch = libraryBindEpoch.get();
        try {
            AdLoader adLoader = new AdLoader.Builder(activity, NATIVE_AD_UNIT_ID)
                    .forNativeAd(nativeAd -> {
                        boolean currentEpoch = reqEpoch == adRequestEpoch.get()
                                && bindEpoch == libraryBindEpoch.get();
                        boolean stale = !currentEpoch
                                || !canRequestAds()
                                || activity.isFinishing()
                                || activity.isDestroyed()
                                || boundLibraryContainerRef == null
                                || boundLibraryContainerRef.get() != container
                                || !container.isAttachedToWindow();
                        if (stale) {
                            if (currentEpoch) {
                                libraryAdLoading = false;
                            }
                            nativeAd.destroy();
                            return;
                        }
                        if (activeBannerAdView != null) {
                            try {
                                activeBannerAdView.destroy();
                            } catch (Throwable ignored) {}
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
                                .from(activity)
                                .inflate(R.layout.item_native_ad, container, false);
                        populateNativeAdView(nativeAd, adView);
                        container.removeAllViews();
                        container.addView(adView);
                        updateLibraryAdVisibility(container, boundLibraryHideForUiMode);
                    })
                    .withAdListener(new AdListener() {
                        @Override
                        public void onAdFailedToLoad(@NonNull LoadAdError error) {
                            if (reqEpoch != adRequestEpoch.get()
                                    || bindEpoch != libraryBindEpoch.get()) {
                                return;
                            }
                            if (boundLibraryContainerRef == null
                                    || boundLibraryContainerRef.get() != container) {
                                libraryAdLoading = false;
                                return;
                            }
                            loadAdaptiveBannerFallback(activity, container,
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
        destroyLibraryAdsOnMain();
        setContainerVisibleAnimated(container, false, container::removeAllViews);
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
                try {
                    pendingBannerAdView.destroy();
                } catch (Throwable ignored) {}
                pendingBannerAdView = null;
            }
            if (activeBannerAdView != null) {
                try {
                    activeBannerAdView.destroy();
                } catch (Throwable ignored) {}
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
            adView.setAdListener(new AdListener() {
                @Override
                public void onAdLoaded() {
                    if (pendingBannerAdView == adView) {
                        pendingBannerAdView = null;
                    }
                    boolean currentEpoch = reqEpoch == adRequestEpoch.get()
                            && bindEpoch == libraryBindEpoch.get();
                    boolean stale = !currentEpoch
                            || !canRequestAds()
                            || activity.isFinishing()
                            || activity.isDestroyed()
                            || boundLibraryContainerRef == null
                            || boundLibraryContainerRef.get() != container
                            || !container.isAttachedToWindow();
                    if (stale) {
                        if (currentEpoch) {
                            libraryAdLoading = false;
                        }
                        try {
                            adView.destroy();
                        } catch (Throwable ignored) {}
                        return;
                    }
                    if (activeNativeAd != null) {
                        try {
                            activeNativeAd.destroy();
                        } catch (Throwable ignored) {}
                        activeNativeAd = null;
                    }
                    if (activeBannerAdView != null && activeBannerAdView != adView) {
                        try {
                            activeBannerAdView.destroy();
                        } catch (Throwable ignored) {}
                    }
                    activeBannerAdView = adView;
                    libraryAdLoaded = true;
                    libraryAdLoading = false;
                    container.removeAllViews();
                    container.addView(adView, new FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT));
                    updateLibraryAdVisibility(container, boundLibraryHideForUiMode);
                }

                @Override
                public void onAdFailedToLoad(@NonNull LoadAdError loadAdError) {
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
                    if (boundLibraryContainerRef == null
                            || boundLibraryContainerRef.get() != container) {
                        return;
                    }
                    hideLibraryAd(container);
                }
            });
            adView.loadAd(buildAdRequest());
        } catch (Throwable ignored) {
            if (pendingBannerAdView != null) {
                try {
                    pendingBannerAdView.destroy();
                } catch (Throwable ignored2) {}
                pendingBannerAdView = null;
            }
            if (reqEpoch == adRequestEpoch.get() && bindEpoch == libraryBindEpoch.get()) {
                libraryAdLoading = false;
                hideLibraryAd(container);
            }
        }
    }

    private AdSize computeAnchoredAdaptiveSize(@NonNull Activity activity,
                                               @NonNull View container) {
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
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                    widthPixels = activity.getWindowManager()
                            .getCurrentWindowMetrics().getBounds().width()
                            - Math.round(32 * density);
                } else {
                    widthPixels = outMetrics.widthPixels - Math.round(32 * density);
                }
            }
            int adWidth = (int) (widthPixels / density);
            if (adWidth < 280) {
                // Container is narrower than AdMob's safe adaptive banner floor
                // (e.g. compact two-pane sidebar); skip banner rather than clip.
                return null;
            }
            return AdSize.getCurrentOrientationAnchoredAdaptiveBannerAdSize(
                    activity, adWidth);
        } catch (Throwable ignored) {
            return AdSize.BANNER;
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
        boolean shouldShow = isAdsEnabled() && !hideForUiMode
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
                        if (onHidden != null) {
                            onHidden.run();
                        }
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
        unregisterNetworkReconnectCallback();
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
        if (!sdkInitialized || !canRequestAds()
                || isInterstitialAvailable() || loadingInterstitial) {
            return;
        }
        if (!isNetworkAvailable()) {
            return;
        }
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
        long lastShown = prefs.getLong(KEY_LAST_FULLSCREEN_AD_MS, 0L);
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
        mainHandler.postDelayed(() -> {
            Activity act = actRef.get();
            if (isActivityInForeground(act)) {
                maybeShowPostActionInterstitial(act, null);
            }
        }, POST_SAVE_TRANSITION_DELAY_MS);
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
            preloadInterstitial();
        }
    }

    private void maybeShowPostActionInterstitial(@Nullable Activity activity,
                                                 @Nullable Runnable onAfterAd) {
        if (!canRequestAds()) {
            if (onAfterAd != null) onAfterAd.run();
            return;
        }
        if (!isActivityInForeground(activity)) {
            preloadInterstitial();
            if (onAfterAd != null) onAfterAd.run();
            return;
        }
        if (activity instanceof MainActivity) {
            MainActivity main = (MainActivity) activity;
            if (main.isInStudio()) {
                preloadInterstitial();
                if (onAfterAd != null) onAfterAd.run();
                return;
            }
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
        InterstitialAd ad = cachedInterstitial;
        if (ad == null) {
            if (onAfterAd != null) onAfterAd.run();
            return;
        }
        cachedInterstitial = null;
        showingFullScreenAd = true;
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
        if (!sdkInitialized || !canRequestAds()
                || isAppOpenAdAvailable() || loadingAppOpen) {
            return;
        }
        if (!isNetworkAvailable()) {
            return;
        }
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
        if (!bg || suppressed || !canRequestAds() || inStudio
                || hasActiveOrPausedRecordingOrPlayback()) {
            return false;
        }
        SharedPreferences prefs = appCtx.getSharedPreferences(
                PREFS, Context.MODE_PRIVATE);
        long lastFull = prefs.getLong(KEY_LAST_FULLSCREEN_AD_MS, 0L);
        long lastAppOpen = prefs.getLong(KEY_LAST_APP_OPEN_AD_MS, 0L);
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
    public void onMainActivityResumed(@NonNull Activity activity,
                                      boolean inStudio) {
        lastActivityRef = new WeakReference<>(activity);
        if (isAdsEnabled()) {
            registerNetworkReconnectCallback();
        } else {
            unregisterNetworkReconnectCallback();
        }
        if (!sdkInitialized && !sdkInitInProgress && isNetworkAvailable()) {
            init(activity);
        }
        long now = android.os.SystemClock.elapsedRealtime();
        preloadInterstitial();
        if (!canShowAppOpenAd(inStudio, now)) {
            preloadAppOpenAd();
            return;
        }
        if (!isAppOpenAdAvailable()
                || !isActivityInForeground(activity)) {
            preloadAppOpenAd();
            return;
        }
        AppOpenAd ad = cachedAppOpenAd;
        cachedAppOpenAd = null;
        showingFullScreenAd = true;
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
        final Runnable restoreLibraryAd = () -> {
            FrameLayout c = boundLibraryContainerRef != null
                    ? boundLibraryContainerRef.get() : null;
            if (c != null) {
                updateLibraryAdVisibility(c, boundLibraryHideForUiMode);
            }
        };
        try {
            ad.setFullScreenContentCallback(new FullScreenContentCallback() {
                @Override
                public void onAdDismissedFullScreenContent() {
                    showingFullScreenAd = false;
                    restoreLibraryAd.run();
                    preloadAppOpenAd();
                }

                @Override
                public void onAdFailedToShowFullScreenContent(
                        @NonNull AdError adError) {
                    showingFullScreenAd = false;
                    restoreLibraryAd.run();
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
            restoreLibraryAd.run();
            preloadAppOpenAd();
        }
    }

    void recordFullScreenAdShown(long nowMs, boolean isAppOpen) {
        SharedPreferences prefs = appCtx.getSharedPreferences(
                PREFS, Context.MODE_PRIVATE);
        SharedPreferences.Editor ed = prefs.edit()
                .putLong(KEY_LAST_FULLSCREEN_AD_MS, nowMs);
        if (isAppOpen) {
            ed.putLong(KEY_LAST_APP_OPEN_AD_MS, nowMs);
        }
        ed.apply();
    }

    void setSdkInitializedForTesting(boolean initialized) {
        this.sdkInitialized = initialized;
        this.mobileAdsInitStarted.set(initialized);
    }

    boolean isSdkInitializedForTesting() {
        return sdkInitialized;
    }

    int getAdRequestEpochForTesting() {
        return adRequestEpoch.get();
    }

    /** Reset state helper for deterministic unit tests. */
    @android.annotation.SuppressLint("ApplySharedPref")
    void resetForTesting() {
        sdkInitialized = false;
        sdkInitInProgress = false;
        mobileAdsInitStarted.set(false);
        umpFormShowing = false;
        coldStartSeen = false;
        wasBackgrounded = false;
        suppressNextAppOpen = false;
        libraryPaused = false;
        audioPlaybackActive = false;
        showingFullScreenAd = false;
        libraryAdLoaded = false;
        libraryAdLoading = false;
        pendingBannerAdView = null;
        cachedInterstitial = null;
        interstitialLoadedAtMs = 0L;
        loadingInterstitial = false;
        cachedAppOpenAd = null;
        appOpenLoadedAtMs = 0L;
        loadingAppOpen = false;
        adRequestEpoch.set(0);
        libraryBindEpoch.set(0);
        appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_AD_COMPLETED_ACTIONS)
                .remove(KEY_LAST_FULLSCREEN_AD_MS)
                .remove(KEY_LAST_APP_OPEN_AD_MS)
                .commit();
    }
}
