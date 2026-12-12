package com.takeone.studio;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyPermanentlyInvalidatedException;
import android.security.keystore.KeyProperties;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;

import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.Purchase;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.KeyStore;
import java.security.UnrecoverableKeyException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * Client-only Google Play Billing 8.3.0 entitlement engine and encrypted offline cache
 * for TakeOne Pro.
 *
 * <ul>
 *   <li>Strictly offline-first with zero backend servers; grounds all subscription and
 *       one-time purchase states exclusively in {@link Purchase} client-visible fields.</li>
 *   <li>Uses native {@code AndroidKeyStore} ({@code AES/GCM/NoPadding}) to encrypt
 *       {@code pro_entitlement.enc} inside {@code getNoBackupFilesDir()}.</li>
 *   <li>Enforces 7-day offline grace + clock-rollback defense for {@code SUBS}, while
 *       keeping verified {@code LIFETIME} valid indefinitely offline with opportunistic
 *       {@code onResume} re-verification.</li>
 *   <li>Coordinates directly with {@link AdMobManager} for cold-start entitlement gating,
 *       instant Pro ad teardown, mid-session lapse recovery, and App Open suppression
 *       around {@code launchBillingFlow()}.</li>
 * </ul>
 */
public final class ProEntitlementManager {

    private static final String TAG = "TakeOneEntitlement";
    static final String CACHE_FILE_NAME = "pro_entitlement.enc";
    private static final String KEYSTORE_PROVIDER = "AndroidKeyStore";
    private static final String KEY_ALIAS = "takeone_pro_entitlement_v1";
    private static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_IV_LENGTH_BYTES = 12;
    private static final int GCM_TAG_LENGTH_BITS = 128;

    public static final long OFFLINE_GRACE_MS = 7L * 24L * 3600_000L;
    public static final long CLOCK_ROLLBACK_TOLERANCE_MS = 60_000L;
    private static final long HIGH_WATER_PERSIST_INTERVAL_MS = 60_000L;
    public static final long RESUME_QUERY_THROTTLE_MS = 60_000L;
    public static final long FREE_RESUME_QUERY_THROTTLE_MS = 5L * 60_000L;
    public static final long IN_APP_MESSAGE_THROTTLE_MS = 24L * 3600_000L;
    public static final long DEFERRED_TOKEN_ADOPTION_WINDOW_MS = 30L * 60L * 1000L;
    static final long IN_FLIGHT_DEFERRED_TTL_MS = 5L * 60L * 1000L;
    private static final String KEY_SCHEDULED_DEFERRED_ARMED_AT_MS =
            "scheduledDeferredArmedAtEpochMs";
    static final long[] ACK_RETRY_DELAYS_MS = {5_000L, 15_000L, 45_000L};

    public enum EntitlementState {
        UNKNOWN,
        FREE,
        ACTIVE_AUTO_RENEWING,
        ACTIVE_CANCELING,
        ACTIVE_LIFETIME,
        SUSPENDED,
        PENDING
    }

    public enum EntitlementType {
        NONE,
        SUBS,
        LIFETIME
    }

    public enum CatalogLoadState {
        IDLE,
        LOADING,
        LOADED,
        FAILED
    }

    /** Injectable clock/boot-count provider for deterministic JVM unit tests. */
    public interface ClockProvider {
        long currentTimeMillis();
        long elapsedRealtimeMillis();
        int bootCount();
    }

    /** Injectable authenticated cipher for encrypting {@code pro_entitlement.enc}. */
    public interface BlobCipher {
        @NonNull
        byte[] encrypt(@NonNull byte[] plaintext) throws GeneralSecurityException, IOException;

        @NonNull
        byte[] decrypt(@NonNull byte[] ciphertext) throws GeneralSecurityException, IOException;

        default void resetKey() {}
    }

    /** Immutable snapshot of the user's current TakeOne Pro entitlement and catalog offers. */
    public static final class EntitlementSnapshot {
        @NonNull public final EntitlementState state;
        @NonNull public final EntitlementType entitlementType;
        public final boolean isPro;
        @Nullable public final String activeProductId;
        @Nullable public final String activePurchaseToken;
        @Nullable public final String pendingPurchaseToken;
        @Nullable public final String scheduledDeferredTargetSku;
        @Nullable public final String scheduledDeferredForToken;
        public final boolean hasPendingPlanChangeUpdate;
        @Nullable public final String pendingPlanChangeTargetSku;
        public final boolean needsCancelRecurringSubPrompt;
        @Nullable public final String recurringSubSkuToCancel;
        public final boolean billingUnavailable;
        public final boolean subscriptionsSupported;
        public final boolean verifiedFromPlay;
        public final long verifiedAtEpochMs;
        public final long expiryGraceUntilMs;
        @NonNull public final CatalogLoadState catalogLoadState;
        @NonNull public final Map<String, BillingGateway.ProductOfferInfo> offers;

        public EntitlementSnapshot(
                @NonNull EntitlementState state,
                @NonNull EntitlementType entitlementType,
                boolean isPro,
                @Nullable String activeProductId,
                @Nullable String activePurchaseToken,
                @Nullable String pendingPurchaseToken,
                @Nullable String scheduledDeferredTargetSku,
                @Nullable String scheduledDeferredForToken,
                boolean hasPendingPlanChangeUpdate,
                @Nullable String pendingPlanChangeTargetSku,
                boolean needsCancelRecurringSubPrompt,
                @Nullable String recurringSubSkuToCancel,
                boolean billingUnavailable,
                boolean subscriptionsSupported,
                boolean verifiedFromPlay,
                long verifiedAtEpochMs,
                long expiryGraceUntilMs,
                @NonNull CatalogLoadState catalogLoadState,
                @NonNull Map<String, BillingGateway.ProductOfferInfo> offers) {
            this.state = state;
            this.entitlementType = entitlementType;
            this.isPro = isPro;
            this.activeProductId = activeProductId;
            this.activePurchaseToken = activePurchaseToken;
            this.pendingPurchaseToken = pendingPurchaseToken;
            this.scheduledDeferredTargetSku = scheduledDeferredTargetSku;
            this.scheduledDeferredForToken = scheduledDeferredForToken;
            this.hasPendingPlanChangeUpdate = hasPendingPlanChangeUpdate;
            this.pendingPlanChangeTargetSku = pendingPlanChangeTargetSku;
            this.needsCancelRecurringSubPrompt = needsCancelRecurringSubPrompt;
            this.recurringSubSkuToCancel = recurringSubSkuToCancel;
            this.billingUnavailable = billingUnavailable;
            this.subscriptionsSupported = subscriptionsSupported;
            this.verifiedFromPlay = verifiedFromPlay;
            this.verifiedAtEpochMs = verifiedAtEpochMs;
            this.expiryGraceUntilMs = expiryGraceUntilMs;
            this.catalogLoadState = catalogLoadState;
            this.offers = Collections.unmodifiableMap(new HashMap<>(offers));
        }

        public boolean isPro() {
            return isPro;
        }

        public boolean isLifetime() {
            return state == EntitlementState.ACTIVE_LIFETIME;
        }

        public boolean isSubscriptionActive() {
            return state == EntitlementState.ACTIVE_AUTO_RENEWING
                    || state == EntitlementState.ACTIVE_CANCELING;
        }

        public boolean isSuspended() {
            return state == EntitlementState.SUSPENDED;
        }

        public boolean isPending() {
            return state == EntitlementState.PENDING;
        }

        public boolean hasPendingPurchase() {
            return isPending() || (pendingPurchaseToken != null && !pendingPurchaseToken.isEmpty());
        }

        @Nullable
        public BillingGateway.ProductOfferInfo getOffer(@NonNull String sku) {
            return offers.get(sku);
        }
    }

    public interface EntitlementListener {
        void onEntitlementChanged(@NonNull EntitlementSnapshot snapshot);

        default void onPendingPaymentDidNotComplete() {}

        default void onBillingError(int responseCode) {}
    }

    public interface PreloadCallback {
        void onPreloadComplete(@NonNull EntitlementSnapshot snapshot);
    }

    public interface RestoreCallback {
        void onRestoreResult(boolean restoredPro,
                             @NonNull EntitlementSnapshot snapshot,
                             int errorResponseCode);
    }

    private static volatile ProEntitlementManager instance;

    private final Context appCtx;
    private final BillingGateway gateway;
    private final ClockProvider clock;
    private final File storageDir;
    private final BlobCipher cipher;
    private final Executor ioExecutor;
    private final Executor mainExecutor;
    @Nullable private final Handler ackRetryHandler;
    private final CopyOnWriteArrayList<EntitlementListener> listeners =
            new CopyOnWriteArrayList<>();

    private final Object lock = new Object();

    private EntitlementState state = EntitlementState.UNKNOWN;
    private EntitlementType entitlementType = EntitlementType.NONE;
    @Nullable private String activeProductId;
    @Nullable private String activePurchaseToken;
    @Nullable private String pendingPurchaseToken;
    @Nullable private String scheduledDeferredTargetSku;
    @Nullable private String scheduledDeferredForToken;
    private boolean scheduledDeferredAwaitingTokenAdoption = false;
    private long scheduledDeferredArmedAtEpochMs = 0L;
    private boolean hasPendingPlanChangeUpdate = false;
    @Nullable private String pendingPlanChangeTargetSku;
    private boolean needsCancelRecurringSubPrompt = false;
    @Nullable private String recurringSubSkuToCancel;
    @Nullable private String activeRecurringSubToken;
    @Nullable private String dismissedRecurringSubToken;
    private boolean billingUnavailable = false;
    private boolean subscriptionsSupported = true;
    private boolean verifiedFromPlay = false;
    private long verifiedAtEpochMs = 0L;
    private long lastObservedEpochMs = 0L;
    private long lastPersistedObservedEpochMs = 0L;
    private boolean pendingHighWaterPersist = false;
    private long verifiedAtElapsedRealtimeMs = 0L;
    private int verifiedBootCount = -1;
    private long expiryGraceUntilMs = 0L;
    private final Set<String> pendingAckTokens = new LinkedHashSet<>();
    private final Set<String> inFlightAckTokens = new HashSet<>();
    private int ackRetryAttempts = 0;
    @Nullable private Runnable pendingAckRetryRunnable;
    private final Map<String, BillingGateway.ProductOfferInfo> cachedOffers = new HashMap<>();

    // Tracked across launchPurchase -> onPurchasesUpdated for committed DEFERRED switches.
    @Nullable private String inFlightDeferredTargetSku;
    @Nullable private String inFlightDeferredOldToken;
    private long inFlightDeferredArmedAtElapsedMs = 0L;

    // Last observed live purchases per product type for cross-type reconciliation.
    @Nullable private List<BillingGateway.PurchaseSnapshot> lastSubsPurchases;
    @Nullable private List<BillingGateway.PurchaseSnapshot> lastInAppPurchases;

    private CatalogLoadState catalogLoadState = CatalogLoadState.IDLE;
    private long catalogQueryGeneration = 0L;
    private long purchaseSyncGeneration = 0L;
    private boolean preloaded = false;
    private boolean preloadInFlight = false;
    private final List<PreloadCallback> pendingPreloadCallbacks = new ArrayList<>();
    private boolean inFlightConnection = false;
    private final List<SyncCallback> pendingConnectionCallbacks = new ArrayList<>();
    private long entitlementGeneration = 0L;
    private long snapshotNotificationSeq = 0L;
    private long lastNotifiedSeq = -1L;
    private long lastResumeQueryElapsedMs = Long.MIN_VALUE;
    private long lastInAppMessageElapsedMs = Long.MIN_VALUE;
    private volatile WeakReference<Activity> activeActivityRef;

    private ProEntitlementManager(@NonNull Context context,
                                  @NonNull BillingGateway gateway,
                                  @NonNull ClockProvider clock,
                                  @NonNull File storageDir,
                                  @NonNull BlobCipher cipher,
                                  @NonNull Executor ioExecutor,
                                  @NonNull Executor mainExecutor) {
        this.appCtx = context.getApplicationContext();
        this.gateway = gateway;
        this.clock = clock;
        this.storageDir = storageDir;
        this.cipher = cipher;
        this.ioExecutor = ioExecutor;
        this.mainExecutor = mainExecutor;
        Looper mainLooper = Looper.getMainLooper();
        this.ackRetryHandler = mainLooper != null ? new Handler(mainLooper) : null;
        this.gateway.setPurchasesUpdatedListener(this::handlePurchasesUpdated);
    }

    @NonNull
    public static ProEntitlementManager get(@NonNull Context context) {
        ProEntitlementManager mgr = instance;
        if (mgr == null) {
            synchronized (ProEntitlementManager.class) {
                mgr = instance;
                if (mgr == null) {
                    Context app = context.getApplicationContext();
                    File noBackup = app.getNoBackupFilesDir();
                    if (noBackup == null) {
                        noBackup = app.getFilesDir();
                    }
                    Handler mainHandler = new Handler(Looper.getMainLooper());
                    mgr = new ProEntitlementManager(
                            app,
                            new BillingGateway.PlayBillingGateway(app),
                            new SystemClockProvider(app),
                            noBackup,
                            new AndroidKeyStoreBlobCipher(),
                            Executors.newSingleThreadExecutor(r -> {
                                Thread t = new Thread(r, "takeone-entitlement-io");
                                t.setDaemon(true);
                                return t;
                            }),
                            mainHandler::post);
                    instance = mgr;
                }
            }
        }
        return mgr;
    }

    /** Factory for deterministic JVM / Robolectric unit tests with injected dependencies. */
    @NonNull
    public static ProEntitlementManager createForTesting(
            @NonNull Context context,
            @NonNull BillingGateway gateway,
            @NonNull ClockProvider clock,
            @NonNull File storageDir,
            @NonNull BlobCipher cipher,
            @NonNull Executor ioExecutor,
            @NonNull Executor mainExecutor) {
        return new ProEntitlementManager(
                context, gateway, clock, storageDir, cipher, ioExecutor, mainExecutor);
    }

    /** Overrides the singleton instance for Robolectric UI tests; pass {@code null} in tearDown. */
    static void setInstanceForTesting(@Nullable ProEntitlementManager testInstance) {
        synchronized (ProEntitlementManager.class) {
            instance = testInstance;
        }
    }

    int getListenerCountForTesting() {
        return listeners.size();
    }

    public void addListener(@NonNull EntitlementListener listener) {
        listeners.addIfAbsent(listener);
        mainExecutor.execute(() -> {
            if (listeners.contains(listener)) {
                listener.onEntitlementChanged(getSnapshot());
            }
        });
    }

    public void removeListener(@NonNull EntitlementListener listener) {
        listeners.remove(listener);
    }

    public boolean isPro() {
        boolean result;
        boolean expired = false;
        boolean persistHighWater = false;
        long gen = 0L;
        long seq = 0L;
        EntitlementSnapshot expiredSnap = null;
        synchronized (lock) {
            if (entitlementType == EntitlementType.SUBS && isProState(state)) {
                expired = enforceInMemorySubsGraceLocked(
                        clock.currentTimeMillis(),
                        clock.elapsedRealtimeMillis(),
                        clock.bootCount());
                if (expired) {
                    gen = entitlementGeneration;
                    seq = ++snapshotNotificationSeq;
                    expiredSnap = buildSnapshotLocked();
                } else {
                    persistHighWater = consumePendingHighWaterPersistLocked();
                }
            }
            result = isProState(state);
        }
        if (expired && expiredSnap != null) {
            handleInMemorySubsGraceExpired(gen, seq, expiredSnap);
        } else if (persistHighWater) {
            persistEncryptedCacheAsync();
        }
        return result;
    }

    @NonNull
    public EntitlementSnapshot getSnapshot() {
        boolean expired = false;
        boolean persistHighWater = false;
        long gen = 0L;
        long seq = 0L;
        EntitlementSnapshot snap;
        synchronized (lock) {
            if (entitlementType == EntitlementType.SUBS && isProState(state)) {
                expired = enforceInMemorySubsGraceLocked(
                        clock.currentTimeMillis(),
                        clock.elapsedRealtimeMillis(),
                        clock.bootCount());
                if (expired) {
                    gen = entitlementGeneration;
                    seq = ++snapshotNotificationSeq;
                } else {
                    persistHighWater = consumePendingHighWaterPersistLocked();
                }
            }
            snap = buildSnapshotLocked();
        }
        if (expired) {
            handleInMemorySubsGraceExpired(gen, seq, snap);
        } else if (persistHighWater) {
            persistEncryptedCacheAsync();
        }
        return snap;
    }

    public void acknowledgeCancelRecurringSubPrompt() {
        EntitlementSnapshot snap;
        long seq;
        synchronized (lock) {
            if (!needsCancelRecurringSubPrompt) return;
            if (activeRecurringSubToken != null) {
                dismissedRecurringSubToken = activeRecurringSubToken;
            }
            needsCancelRecurringSubPrompt = false;
            seq = ++snapshotNotificationSeq;
            snap = buildSnapshotLocked();
        }
        persistEncryptedCacheAsync();
        notifySnapshotChanged(snap, seq);
    }

    /**
     * Loads and decrypts {@code pro_entitlement.enc} off the main thread, resolves
     * {@link AdMobManager#setEntitlementResolved(boolean, Activity)}, and kicks off
     * Google Play Billing connection + product/purchase synchronization.
     */
    public void preloadAsync(@NonNull Context context, @Nullable PreloadCallback callback) {
        Activity act = context instanceof Activity ? (Activity) context : null;
        preloadAsync(context, act, callback);
    }

    public void preloadAsync(@NonNull Context context,
                             @Nullable Activity activeActivity,
                             @Nullable PreloadCallback callback) {
        if (activeActivity != null) {
            activeActivityRef = new WeakReference<>(activeActivity);
        }
        EntitlementSnapshot existingSnap = null;
        boolean expired = false;
        boolean persistHighWater = false;
        long expiredGen = 0L;
        long expiredSeq = 0L;
        synchronized (lock) {
            if (preloaded || verifiedFromPlay) {
                expired = enforceInMemorySubsGraceLocked(
                        clock.currentTimeMillis(),
                        clock.elapsedRealtimeMillis(),
                        clock.bootCount());
                if (expired) {
                    expiredGen = entitlementGeneration;
                    expiredSeq = ++snapshotNotificationSeq;
                } else {
                    persistHighWater = consumePendingHighWaterPersistLocked();
                }
                existingSnap = buildSnapshotLocked();
            } else {
                if (callback != null) {
                    pendingPreloadCallbacks.add(callback);
                }
                if (preloadInFlight) {
                    return;
                }
                preloadInFlight = true;
            }
        }
        if (existingSnap != null) {
            if (expired) {
                handleInMemorySubsGraceExpired(expiredGen, expiredSeq, existingSnap);
            } else if (persistHighWater) {
                persistEncryptedCacheAsync();
            }
            final EntitlementSnapshot snap = existingSnap;
            if (callback != null) {
                mainExecutor.execute(() -> callback.onPreloadComplete(snap));
            }
            return;
        }
        ioExecutor.execute(() -> {
            boolean needsCachePersist = loadEncryptedCache();
            EntitlementSnapshot initialSnap;
            List<PreloadCallback> callbacksToNotify;
            String updatedCacheJson = null;
            final long gen;
            final long seq;
            synchronized (lock) {
                preloaded = true;
                preloadInFlight = false;
                callbacksToNotify = new ArrayList<>(pendingPreloadCallbacks);
                pendingPreloadCallbacks.clear();
                gen = ++entitlementGeneration;
                seq = ++snapshotNotificationSeq;
                initialSnap = buildSnapshotLocked();
                if (needsCachePersist && !verifiedFromPlay) {
                    updatedCacheJson = serializeCacheLocked();
                }
            }
            if (updatedCacheJson != null) {
                writeEncryptedCache(updatedCacheJson);
            }
            Activity resolvedAct = activeActivityRef != null ? activeActivityRef.get() : null;
            if (resolvedAct == null) resolvedAct = activeActivity;
            AdMobManager.get(appCtx).setEntitlementResolved(
                    initialSnap.isPro, gen, resolvedAct);
            if (!callbacksToNotify.isEmpty()) {
                final EntitlementSnapshot snap = initialSnap;
                mainExecutor.execute(() -> {
                    for (PreloadCallback cb : callbacksToNotify) {
                        cb.onPreloadComplete(snap);
                    }
                });
            }
            notifySnapshotChanged(initialSnap, seq);
            connectAndSyncPlay(null);
        });
    }

    /**
     * Throttled foreground resume hook (min 60s between purchase queries for cached Pro,
     * suspended, or pending users; once per 24h for transactional Play in-app messages).
     */
    public void onActivityResumed(@NonNull Activity activity) {
        activeActivityRef = new WeakReference<>(activity);
        resetAckRetryBackoff();
        boolean shouldQueryPurchases;
        boolean hasPendingAcks;
        boolean graceExpired = false;
        boolean persistHighWater = false;
        long expiredGen = 0L;
        long expiredSeq = 0L;
        EntitlementSnapshot expiredSnap = null;
        long nowElapsed = clock.elapsedRealtimeMillis();

        boolean gatewayReady = gateway.isReady();
        synchronized (lock) {
            if (entitlementType == EntitlementType.SUBS && isProState(state)) {
                graceExpired = enforceInMemorySubsGraceLocked(
                        clock.currentTimeMillis(), nowElapsed, clock.bootCount());
                if (graceExpired) {
                    expiredGen = entitlementGeneration;
                    expiredSeq = ++snapshotNotificationSeq;
                    expiredSnap = buildSnapshotLocked();
                } else {
                    persistHighWater = consumePendingHighWaterPersistLocked();
                }
            }

            boolean catalogIncomplete = (subscriptionsSupported
                    && (!cachedOffers.containsKey(ProSkuCatalog.SKU_MONTHLY)
                            || !cachedOffers.containsKey(ProSkuCatalog.SKU_ANNUAL)))
                    || !cachedOffers.containsKey(ProSkuCatalog.SKU_LIFETIME);
            boolean eligibleForResumeSync = isProState(state)
                    || state == EntitlementState.PENDING
                    || state == EntitlementState.SUSPENDED
                    || pendingPurchaseToken != null
                    || !verifiedFromPlay
                    || !gatewayReady
                    || catalogLoadState == CatalogLoadState.FAILED
                    || (!billingUnavailable && catalogIncomplete);
            boolean eligibleForFreeResumeSync = !eligibleForResumeSync
                    && verifiedFromPlay
                    && state == EntitlementState.FREE
                    && catalogLoadState == CatalogLoadState.LOADED;
            long resumeThrottleMs = eligibleForFreeResumeSync
                    ? FREE_RESUME_QUERY_THROTTLE_MS
                    : RESUME_QUERY_THROTTLE_MS;
            boolean throttleExpired = lastResumeQueryElapsedMs == Long.MIN_VALUE
                    || (nowElapsed - lastResumeQueryElapsedMs) >= resumeThrottleMs;
            hasPendingAcks = !pendingAckTokens.isEmpty();
            boolean bypassThrottleForPendingAcks = hasPendingAcks && !gatewayReady;
            shouldQueryPurchases = !preloadInFlight
                    && (((eligibleForResumeSync || eligibleForFreeResumeSync) && throttleExpired)
                            || bypassThrottleForPendingAcks);
            if (shouldQueryPurchases) {
                lastResumeQueryElapsedMs = nowElapsed;
            }
        }

        if (graceExpired && expiredSnap != null) {
            handleInMemorySubsGraceExpired(expiredGen, expiredSeq, expiredSnap);
        } else if (persistHighWater) {
            persistEncryptedCacheAsync();
        }
        if (hasPendingAcks && !(shouldQueryPurchases && gatewayReady)) {
            retryPendingAcknowledgements();
        }
        if (shouldQueryPurchases) {
            connectAndSyncPlay(null);
        }
        maybeTriggerTransactionalInAppMessagesOnMain(activity, false);
    }

    private void maybeTriggerTransactionalInAppMessagesOnMain(@Nullable Activity activity,
                                                              boolean requireResumed) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        if (requireResumed
                && activity instanceof LifecycleOwner
                && !((LifecycleOwner) activity).getLifecycle().getCurrentState()
                        .isAtLeast(Lifecycle.State.RESUMED)) {
            return;
        }
        if (!gateway.isReady()) {
            return;
        }
        AdMobManager adMob = appCtx != null ? AdMobManager.get(appCtx) : AdMobManager.get(activity);
        boolean adOrUmpShowing = adMob != null
                && (adMob.isShowingFullScreenAd() || adMob.isUmpFormShowing()
                        || adMob.isBillingInAppMessageShowingActive());
        boolean modalShowing = AdMobManager.hasShowingModal(activity);
        boolean audioPlaybackActive = adMob != null && adMob.isAudioPlaybackActive();
        boolean studioActive = adMob != null && adMob.isStudioActive();
        RecordingEngine recEngine = RecordingEngine.get();
        boolean recordingOrSessionActive = recEngine.state == RecordingEngine.State.RECORDING
                || recEngine.hasSession();
        if (adOrUmpShowing || modalShowing || recordingOrSessionActive
                || audioPlaybackActive || studioActive) {
            return;
        }

        long nowElapsed = clock.elapsedRealtimeMillis();
        long prevInAppMessageElapsedMs;
        boolean shouldShowInAppMessage;
        synchronized (lock) {
            boolean eligibleForInAppMsg = state == EntitlementState.ACTIVE_AUTO_RENEWING
                    || state == EntitlementState.ACTIVE_CANCELING
                    || state == EntitlementState.SUSPENDED;
            boolean dailyExpired = lastInAppMessageElapsedMs == Long.MIN_VALUE
                    || (nowElapsed - lastInAppMessageElapsedMs) >= IN_APP_MESSAGE_THROTTLE_MS;
            shouldShowInAppMessage = eligibleForInAppMsg && dailyExpired;
            prevInAppMessageElapsedMs = lastInAppMessageElapsedMs;
            if (shouldShowInAppMessage) {
                lastInAppMessageElapsedMs = nowElapsed;
            }
        }
        if (!shouldShowInAppMessage) {
            return;
        }
        final AdMobManager adMobForInAppMsg = adMob;
        final long appliedElapsedMs = nowElapsed;
        final long restoreElapsedMs = prevInAppMessageElapsedMs;
        if (adMobForInAppMsg != null) {
            adMobForInAppMsg.setBillingInAppMessageShowing(true);
        }
        final AtomicBoolean finished = new AtomicBoolean(false);
        try {
            gateway.showTransactionalInAppMessages(activity, new BillingGateway.InAppMessageCallback() {
                @Override
                public void onInAppMessageResult(boolean statusUpdated,
                                                 @Nullable String token) {
                    if (!finished.compareAndSet(false, true)) {
                        return;
                    }
                    if (adMobForInAppMsg != null) {
                        adMobForInAppMsg.setBillingInAppMessageShowing(false);
                    }
                    if (statusUpdated) {
                        refreshPurchasesFromPlay(null);
                    }
                }

                @Override
                public void onInAppMessageLaunchFailed() {
                    if (!finished.compareAndSet(false, true)) {
                        return;
                    }
                    synchronized (lock) {
                        if (lastInAppMessageElapsedMs == appliedElapsedMs) {
                            lastInAppMessageElapsedMs = restoreElapsedMs;
                        }
                    }
                    if (adMobForInAppMsg != null) {
                        adMobForInAppMsg.setBillingInAppMessageShowing(false);
                    }
                }
            });
        } catch (RuntimeException e) {
            Log.w(TAG, "showTransactionalInAppMessages threw synchronously", e);
            if (finished.compareAndSet(false, true)) {
                synchronized (lock) {
                    if (lastInAppMessageElapsedMs == appliedElapsedMs) {
                        lastInAppMessageElapsedMs = restoreElapsedMs;
                    }
                }
                if (adMobForInAppMsg != null) {
                    adMobForInAppMsg.setBillingInAppMessageShowing(false);
                }
            }
        }
    }

    /**
     * Runs an unthrottled fresh {@code SUBS} + {@code INAPP} Play Billing round-trip
     * for "Restore Purchases" in Settings and Paywall footer.
     */
    public void restorePurchases(@NonNull RestoreCallback callback) {
        connectAndSyncPlay((ok, responseCode) -> {
            EntitlementSnapshot snap = getSnapshot();
            int errCode = ok ? BillingClient.BillingResponseCode.OK : responseCode;
            mainExecutor.execute(() ->
                    callback.onRestoreResult(snap.isPro, snap, errCode));
        });
    }

    /**
     * Fetches fresh localized {@link BillingGateway.ProductOfferInfo} for all TakeOne Pro SKUs.
     */
    public void refreshCatalog() {
        if (!gateway.isReady()) {
            connectAndSyncPlay(null);
            return;
        }
        queryAllProductDetails();
    }

    /**
     * Launches Google Play Billing purchase flow for a new subscription, Lifetime one-time
     * unlock, or subscription plan switch ({@code Monthly <-> Annual}).
     *
     * <p>Always suppresses the next warm-resume App Open ad immediately prior to launching
     * Play Billing, clearing suppression only if {@code launchPurchaseFlow} synchronously
     * returns a non-{@code OK} response.</p>
     */
    @NonNull
    public BillingGateway.GatewayResult launchPurchase(@NonNull Activity activity,
                                                       @NonNull String targetSku) {
        activeActivityRef = new WeakReference<>(activity);
        if (!ProSkuCatalog.isKnownProSku(targetSku)) {
            return BillingGateway.GatewayResult.of(
                    BillingClient.BillingResponseCode.DEVELOPER_ERROR,
                    "Unknown TakeOne Pro SKU: " + targetSku);
        }
        String productType = ProSkuCatalog.isLifetimeSku(targetSku)
                ? BillingClient.ProductType.INAPP
                : BillingClient.ProductType.SUBS;

        String offerToken;
        String oldPurchaseToken = null;
        String oldProductId = null;
        BillingGateway.ReplacementPlanMode replacementMode =
                BillingGateway.ReplacementPlanMode.NONE;

        synchronized (lock) {
            // Lifetime + Subscription guard: block subscription CTA if Lifetime is owned.
            if (state == EntitlementState.ACTIVE_LIFETIME
                    && ProSkuCatalog.isSubscriptionSku(targetSku)) {
                return BillingGateway.GatewayResult.of(
                        BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED,
                        "TakeOne Pro Lifetime is already active");
            }
            BillingGateway.ProductOfferInfo offer = cachedOffers.get(targetSku);
            offerToken = offer != null ? offer.offerToken : null;

            if (ProSkuCatalog.isSubscriptionSku(targetSku)
                    && (state == EntitlementState.ACTIVE_AUTO_RENEWING
                            || state == EntitlementState.ACTIVE_CANCELING)
                    && ProSkuCatalog.isSubscriptionSku(activeProductId)
                    && !targetSku.equals(activeProductId)
                    && activePurchaseToken != null && !activePurchaseToken.isEmpty()) {
                oldPurchaseToken = activePurchaseToken;
                oldProductId = activeProductId;
                replacementMode = ProSkuCatalog.SKU_ANNUAL.equals(targetSku)
                        ? BillingGateway.ReplacementPlanMode.WITH_TIME_PRORATION
                        : BillingGateway.ReplacementPlanMode.DEFERRED;
                if (replacementMode == BillingGateway.ReplacementPlanMode.DEFERRED) {
                    inFlightDeferredTargetSku = targetSku;
                    inFlightDeferredOldToken = oldPurchaseToken;
                    inFlightDeferredArmedAtElapsedMs = clock.elapsedRealtimeMillis();
                } else {
                    inFlightDeferredTargetSku = null;
                    inFlightDeferredOldToken = null;
                    inFlightDeferredArmedAtElapsedMs = 0L;
                }
            } else {
                inFlightDeferredTargetSku = null;
                inFlightDeferredOldToken = null;
                inFlightDeferredArmedAtElapsedMs = 0L;
            }
            if (replacementMode != BillingGateway.ReplacementPlanMode.NONE) {
                if (offer != null
                        && offer.basePlanOfferToken != null
                        && !offer.basePlanOfferToken.isEmpty()) {
                    offerToken = offer.basePlanOfferToken;
                } else if (offer != null
                        && !offer.hasFreeTrial
                        && !offer.hasIntroOffer
                        && (offer.offerId == null || offer.offerId.isEmpty())) {
                    offerToken = offer.offerToken;
                } else {
                    // Never pass a promotional/trial offerToken on subscription replacement;
                    // let PlayBillingGateway resolve the base-plan offer token cleanly.
                    offerToken = null;
                }
            }
        }

        AdMobManager adMob = AdMobManager.get(activity);
        adMob.suppressNextAppOpen();
        BillingGateway.GatewayResult res;
        try {
            res = gateway.launchPurchaseFlow(
                    activity,
                    targetSku,
                    productType,
                    offerToken,
                    oldPurchaseToken,
                    oldProductId,
                    replacementMode);
        } catch (RuntimeException e) {
            Log.w(TAG, "launchPurchaseFlow threw for sku=" + targetSku, e);
            adMob.clearSuppressNextAppOpen();
            synchronized (lock) {
                inFlightDeferredTargetSku = null;
                inFlightDeferredOldToken = null;
                inFlightDeferredArmedAtElapsedMs = 0L;
            }
            return BillingGateway.GatewayResult.of(
                    BillingClient.BillingResponseCode.ERROR,
                    e.getMessage() != null ? e.getMessage() : "launchPurchaseFlow threw");
        }
        if (!res.isOk()) {
            adMob.clearSuppressNextAppOpen();
            synchronized (lock) {
                inFlightDeferredTargetSku = null;
                inFlightDeferredOldToken = null;
                inFlightDeferredArmedAtElapsedMs = 0L;
            }
            if (res.responseCode == BillingClient.BillingResponseCode.SERVICE_DISCONNECTED) {
                connectAndSyncPlay(null);
            }
        }
        return res;
    }

    /** Forces an immediate Play Billing query for both {@code SUBS} and {@code INAPP}. */
    public void refreshPurchasesFromPlay(@Nullable SyncCallback onDone) {
        if (!gateway.isReady()) {
            connectAndSyncPlay(onDone);
            return;
        }
        queryBothPurchaseTypes(onDone);
    }

    public interface SyncCallback {
        void onSyncComplete(boolean ok, int responseCode);
    }

    private void connectAndSyncPlay(@Nullable SyncCallback onDone) {
        resetAckRetryBackoff();
        connectAndSyncPlayInternal(onDone);
    }

    private void connectAndSyncPlayInternal(@Nullable SyncCallback onDone) {
        if (gateway.isReady()) {
            synchronized (lock) {
                lastResumeQueryElapsedMs = clock.elapsedRealtimeMillis();
            }
            refreshFeatureSupport();
            queryAllProductDetails();
            queryBothPurchaseTypes(onDone);
            return;
        }
        synchronized (lock) {
            if (onDone != null) {
                pendingConnectionCallbacks.add(onDone);
            }
            if (inFlightConnection) {
                return;
            }
            inFlightConnection = true;
        }
        try {
            gateway.startConnection(new BillingGateway.ConnectionListener() {
                @Override
                public void onSetupFinished(@NonNull BillingGateway.GatewayResult result) {
                    List<SyncCallback> callbacksToNotify;
                    synchronized (lock) {
                        inFlightConnection = false;
                        callbacksToNotify = new ArrayList<>(pendingConnectionCallbacks);
                        pendingConnectionCallbacks.clear();
                        if (result.isOk()) {
                            lastResumeQueryElapsedMs = clock.elapsedRealtimeMillis();
                        } else {
                            lastResumeQueryElapsedMs = Long.MIN_VALUE;
                        }
                    }
                    if (!result.isOk()) {
                        boolean unavailable = result.responseCode
                                == BillingClient.BillingResponseCode.BILLING_UNAVAILABLE;
                        EntitlementSnapshot snap;
                        long seq;
                        boolean shouldRetryAck;
                        synchronized (lock) {
                            billingUnavailable = unavailable;
                            if (unavailable) {
                                subscriptionsSupported = false;
                            }
                            catalogLoadState = (unavailable || cachedOffers.isEmpty())
                                    ? CatalogLoadState.FAILED : CatalogLoadState.LOADED;
                            seq = ++snapshotNotificationSeq;
                            snap = buildSnapshotLocked();
                            shouldRetryAck = !pendingAckTokens.isEmpty()
                                    && isTransientAckFailure(result.responseCode);
                        }
                        notifySnapshotChanged(snap, seq);
                        logBillingError(result.responseCode, result.debugMessage);
                        for (SyncCallback cb : callbacksToNotify) {
                            cb.onSyncComplete(false, result.responseCode);
                        }
                        if (shouldRetryAck) {
                            scheduleAckRetry();
                        }
                        return;
                    }
                    refreshFeatureSupport();
                    queryAllProductDetails();
                    SyncCallback fanOut = callbacksToNotify.isEmpty() ? null : (ok, responseCode) -> {
                        for (SyncCallback cb : callbacksToNotify) {
                            cb.onSyncComplete(ok, responseCode);
                        }
                    };
                    queryBothPurchaseTypes(fanOut);
                }

                @Override
                public void onDisconnected() {
                    // enableAutoServiceReconnection() handles reconnection; state-only callback.
                    Log.w(TAG, "BillingGateway disconnected.");
                }
            });
        } catch (RuntimeException e) {
            Log.w(TAG, "BillingGateway.startConnection threw synchronously", e);
            List<SyncCallback> callbacksToNotify;
            EntitlementSnapshot snap;
            long seq;
            boolean shouldRetryAck;
            synchronized (lock) {
                inFlightConnection = false;
                lastResumeQueryElapsedMs = Long.MIN_VALUE;
                catalogLoadState = cachedOffers.isEmpty()
                        ? CatalogLoadState.FAILED : CatalogLoadState.LOADED;
                seq = ++snapshotNotificationSeq;
                snap = buildSnapshotLocked();
                callbacksToNotify = new ArrayList<>(pendingConnectionCallbacks);
                pendingConnectionCallbacks.clear();
                shouldRetryAck = !pendingAckTokens.isEmpty();
            }
            notifySnapshotChanged(snap, seq);
            for (SyncCallback cb : callbacksToNotify) {
                cb.onSyncComplete(false, BillingClient.BillingResponseCode.ERROR);
            }
            if (shouldRetryAck) {
                scheduleAckRetry();
            }
        }
    }

    private void refreshFeatureSupport() {
        boolean subsSupported = false;
        try {
            subsSupported = gateway.isSubscriptionsSupported();
        } catch (RuntimeException e) {
            Log.w(TAG, "isSubscriptionsSupported threw synchronously", e);
        }
        EntitlementSnapshot snap;
        long seq;
        synchronized (lock) {
            billingUnavailable = false;
            subscriptionsSupported = subsSupported;
            seq = ++snapshotNotificationSeq;
            snap = buildSnapshotLocked();
        }
        notifySnapshotChanged(snap, seq);
    }

    private void queryAllProductDetails() {
        EntitlementSnapshot startSnap = null;
        long startSeq = 0L;
        boolean unavailable;
        final long queryGen;
        synchronized (lock) {
            queryGen = ++catalogQueryGeneration;
            unavailable = billingUnavailable;
            if (unavailable) {
                catalogLoadState = CatalogLoadState.FAILED;
                startSeq = ++snapshotNotificationSeq;
                startSnap = buildSnapshotLocked();
            } else if (cachedOffers.isEmpty()) {
                catalogLoadState = CatalogLoadState.LOADING;
                startSeq = ++snapshotNotificationSeq;
                startSnap = buildSnapshotLocked();
            }
        }
        if (startSnap != null) {
            notifySnapshotChanged(startSnap, startSeq);
        }
        if (unavailable) {
            return;
        }

        final Object joinLock = new Object();
        final boolean[] subsDone = {false};
        final boolean[] inAppDone = {false};
        final boolean[] anyOfferLoaded = {false};

        Runnable onQueryUpdate = () -> {
            boolean bothDone;
            boolean loadedAny;
            synchronized (joinLock) {
                bothDone = subsDone[0] && inAppDone[0];
                loadedAny = anyOfferLoaded[0];
            }
            EntitlementSnapshot snap = null;
            long seq = 0L;
            synchronized (lock) {
                if (queryGen == catalogQueryGeneration) {
                    if (billingUnavailable) {
                        catalogLoadState = CatalogLoadState.FAILED;
                        seq = ++snapshotNotificationSeq;
                        snap = buildSnapshotLocked();
                    } else if (!cachedOffers.isEmpty() && (loadedAny || bothDone)) {
                        catalogLoadState = CatalogLoadState.LOADED;
                        seq = ++snapshotNotificationSeq;
                        snap = buildSnapshotLocked();
                    } else if (bothDone) {
                        catalogLoadState = CatalogLoadState.FAILED;
                        seq = ++snapshotNotificationSeq;
                        snap = buildSnapshotLocked();
                    }
                }
            }
            if (snap != null) {
                notifySnapshotChanged(snap, seq);
            }
        };

        try {
            gateway.queryProductDetails(
                    BillingClient.ProductType.SUBS,
                    ProSkuCatalog.ALL_SUBSCRIPTION_SKUS,
                    (res, offers) -> {
                        boolean ok = res.isOk();
                        boolean hasOffers = ok && !offers.isEmpty();
                        if (hasOffers) {
                            synchronized (lock) {
                                for (BillingGateway.ProductOfferInfo o : offers) {
                                    cachedOffers.put(o.productId, o);
                                }
                            }
                        }
                        synchronized (joinLock) {
                            if (hasOffers) anyOfferLoaded[0] = true;
                            subsDone[0] = true;
                        }
                        onQueryUpdate.run();
                    });
        } catch (RuntimeException e) {
            Log.w(TAG, "queryProductDetails(SUBS) threw synchronously", e);
            synchronized (joinLock) {
                subsDone[0] = true;
            }
            onQueryUpdate.run();
        }
        try {
            gateway.queryProductDetails(
                    BillingClient.ProductType.INAPP,
                    ProSkuCatalog.ALL_INAPP_SKUS,
                    (res, offers) -> {
                        boolean ok = res.isOk();
                        boolean hasOffers = ok && !offers.isEmpty();
                        if (hasOffers) {
                            synchronized (lock) {
                                for (BillingGateway.ProductOfferInfo o : offers) {
                                    cachedOffers.put(o.productId, o);
                                }
                            }
                        }
                        synchronized (joinLock) {
                            if (hasOffers) anyOfferLoaded[0] = true;
                            inAppDone[0] = true;
                        }
                        onQueryUpdate.run();
                    });
        } catch (RuntimeException e) {
            Log.w(TAG, "queryProductDetails(INAPP) threw synchronously", e);
            synchronized (joinLock) {
                inAppDone[0] = true;
            }
            onQueryUpdate.run();
        }
    }

    private void queryBothPurchaseTypes(@Nullable SyncCallback onDone) {
        final long queryGen;
        synchronized (lock) {
            queryGen = ++purchaseSyncGeneration;
        }
        final Object joinLock = new Object();
        final boolean[] subsDone = {false};
        final boolean[] inAppDone = {false};
        final boolean[] finalized = {false};
        final BillingGateway.GatewayResult[] subsRes = {null};
        final BillingGateway.GatewayResult[] inAppRes = {null};
        final List<BillingGateway.PurchaseSnapshot>[] subsList = new List[]{Collections.emptyList()};
        final List<BillingGateway.PurchaseSnapshot>[] inAppList = new List[]{Collections.emptyList()};

        Runnable tryFinalize = () -> {
            final BillingGateway.GatewayResult snapSubsRes;
            final BillingGateway.GatewayResult snapInAppRes;
            final List<BillingGateway.PurchaseSnapshot> snapSubsList;
            final List<BillingGateway.PurchaseSnapshot> snapInAppList;
            synchronized (joinLock) {
                if (finalized[0] || !subsDone[0] || !inAppDone[0]) return;
                finalized[0] = true;
                snapSubsRes = subsRes[0];
                snapInAppRes = inAppRes[0];
                snapSubsList = subsList[0];
                snapInAppList = inAppList[0];
            }

            boolean subsUnsupported = snapSubsRes != null
                    && snapSubsRes.responseCode
                            == BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED;
            if (subsUnsupported) {
                synchronized (lock) {
                    subscriptionsSupported = false;
                }
            }
            boolean subsOk = snapSubsRes != null && (snapSubsRes.isOk() || subsUnsupported);
            boolean inAppOk = snapInAppRes != null && snapInAppRes.isOk();
            boolean staleQuery;
            synchronized (lock) {
                staleQuery = (queryGen != purchaseSyncGeneration);
                if (!staleQuery && (!subsOk || !inAppOk)) {
                    lastResumeQueryElapsedMs = Long.MIN_VALUE;
                }
            }
            Set<String> attemptedAckTokens = Collections.emptySet();
            if (!staleQuery && (subsOk || inAppOk)) {
                attemptedAckTokens = reconcilePurchases(
                        subsOk ? snapSubsList : null,
                        inAppOk ? snapInAppList : null,
                        subsOk && inAppOk,
                        false,
                        queryGen);
            }
            if (!staleQuery && !(subsOk && inAppOk)) {
                retryPendingAcknowledgementsExcluding(attemptedAckTokens);
            }
            if (onDone != null) {
                if (subsOk && inAppOk) {
                    onDone.onSyncComplete(true, BillingClient.BillingResponseCode.OK);
                } else {
                    BillingGateway.GatewayResult err = !subsOk ? snapSubsRes : snapInAppRes;
                    int code = err != null ? err.responseCode
                            : BillingClient.BillingResponseCode.ERROR;
                    String msg = err != null ? err.debugMessage : "";
                    logBillingError(code, msg);
                    onDone.onSyncComplete(false, code);
                }
            }
        };

        try {
            gateway.queryPurchases(BillingClient.ProductType.SUBS, (result, purchases) -> {
                synchronized (joinLock) {
                    subsRes[0] = result;
                    subsList[0] = purchases != null ? purchases : Collections.emptyList();
                    subsDone[0] = true;
                }
                tryFinalize.run();
            });
        } catch (RuntimeException e) {
            Log.w(TAG, "queryPurchases(SUBS) threw synchronously", e);
            synchronized (joinLock) {
                if (!subsDone[0]) {
                    subsRes[0] = BillingGateway.GatewayResult.of(
                            BillingClient.BillingResponseCode.ERROR,
                            e.getMessage() != null ? e.getMessage() : "queryPurchases(SUBS) threw");
                    subsList[0] = Collections.emptyList();
                    subsDone[0] = true;
                }
            }
            tryFinalize.run();
        }

        try {
            gateway.queryPurchases(BillingClient.ProductType.INAPP, (result, purchases) -> {
                synchronized (joinLock) {
                    inAppRes[0] = result;
                    inAppList[0] = purchases != null ? purchases : Collections.emptyList();
                    inAppDone[0] = true;
                }
                tryFinalize.run();
            });
        } catch (RuntimeException e) {
            Log.w(TAG, "queryPurchases(INAPP) threw synchronously", e);
            synchronized (joinLock) {
                if (!inAppDone[0]) {
                    inAppRes[0] = BillingGateway.GatewayResult.of(
                            BillingClient.BillingResponseCode.ERROR,
                            e.getMessage() != null ? e.getMessage() : "queryPurchases(INAPP) threw");
                    inAppList[0] = Collections.emptyList();
                    inAppDone[0] = true;
                }
            }
            tryFinalize.run();
        }
    }

    private void handlePurchasesUpdated(@NonNull BillingGateway.GatewayResult result,
                                        @NonNull List<BillingGateway.PurchaseSnapshot> purchases) {
        int code = result.responseCode;
        if (code == BillingClient.BillingResponseCode.USER_CANCELED) {
            synchronized (lock) {
                inFlightDeferredTargetSku = null;
                inFlightDeferredOldToken = null;
                inFlightDeferredArmedAtElapsedMs = 0L;
            }
            // Silent no-op: do not emit error callbacks on user cancel.
            return;
        }
        if (code == BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED) {
            synchronized (lock) {
                inFlightDeferredTargetSku = null;
                inFlightDeferredOldToken = null;
                inFlightDeferredArmedAtElapsedMs = 0L;
            }
            refreshPurchasesFromPlay(null);
            return;
        }
        if (!result.isOk()) {
            synchronized (lock) {
                inFlightDeferredTargetSku = null;
                inFlightDeferredOldToken = null;
                inFlightDeferredArmedAtElapsedMs = 0L;
            }
            logBillingError(code, result.debugMessage);
            mainExecutor.execute(() -> {
                for (EntitlementListener l : listeners) {
                    l.onBillingError(code);
                }
            });
            return;
        }

        // OK response from PurchasesUpdatedListener.
        List<BillingGateway.PurchaseSnapshot> subsUpdates = new ArrayList<>();
        List<BillingGateway.PurchaseSnapshot> inAppUpdates = new ArrayList<>();
        String deferredTarget;
        String deferredOldToken;
        synchronized (lock) {
            if (inFlightDeferredTargetSku != null) {
                long elapsedSinceArmed =
                        clock.elapsedRealtimeMillis() - inFlightDeferredArmedAtElapsedMs;
                if (inFlightDeferredArmedAtElapsedMs <= 0L
                        || elapsedSinceArmed < 0L
                        || elapsedSinceArmed > IN_FLIGHT_DEFERRED_TTL_MS) {
                    inFlightDeferredTargetSku = null;
                    inFlightDeferredOldToken = null;
                    inFlightDeferredArmedAtElapsedMs = 0L;
                }
            }
            deferredTarget = inFlightDeferredTargetSku;
            deferredOldToken = inFlightDeferredOldToken;
            inFlightDeferredTargetSku = null;
            inFlightDeferredOldToken = null;
            inFlightDeferredArmedAtElapsedMs = 0L;
        }

        if (purchases == null || purchases.isEmpty()) {
            if (deferredTarget != null) {
                EntitlementSnapshot snap;
                long seq;
                synchronized (lock) {
                    ++purchaseSyncGeneration;
                    scheduledDeferredTargetSku = deferredTarget;
                    scheduledDeferredForToken = deferredOldToken;
                    scheduledDeferredAwaitingTokenAdoption = true;
                    scheduledDeferredArmedAtEpochMs = clock.currentTimeMillis();
                    seq = ++snapshotNotificationSeq;
                    snap = buildSnapshotLocked();
                }
                persistEncryptedCacheAsync();
                notifySnapshotChanged(snap, seq);
            }
            refreshPurchasesFromPlay(null);
            return;
        }

        for (BillingGateway.PurchaseSnapshot p : purchases) {
            String sku = p.primaryProProductId();
            if (!ProSkuCatalog.isKnownProSku(sku)) continue;

            if (ProSkuCatalog.isLifetimeSku(sku)
                    || BillingClient.ProductType.INAPP.equals(p.productType)) {
                inAppUpdates.add(p);
            } else {
                subsUpdates.add(p);
                // Detect committed ReplacementMode.DEFERRED downgrade:
                // purchase still reporting old SKU -> persist target; arm token adoption if
                // Play returned the pre-rotation purchaseToken instead of a rotated one.
                if (deferredTarget != null
                        && p.purchaseState == Purchase.PurchaseState.PURCHASED
                        && !p.suspended
                        && sku != null
                        && !deferredTarget.equals(sku)) {
                    synchronized (lock) {
                        scheduledDeferredTargetSku = deferredTarget;
                        scheduledDeferredForToken = p.purchaseToken;
                        boolean awaitingAdoption =
                                deferredOldToken != null && deferredOldToken.equals(p.purchaseToken);
                        scheduledDeferredAwaitingTokenAdoption = awaitingAdoption;
                        scheduledDeferredArmedAtEpochMs =
                                awaitingAdoption ? clock.currentTimeMillis() : 0L;
                    }
                }
            }
        }

        if (subsUpdates.isEmpty() && inAppUpdates.isEmpty()) {
            return;
        }
        synchronized (lock) {
            ++purchaseSyncGeneration;
        }
        List<BillingGateway.PurchaseSnapshot> mergedSubs =
                subsUpdates.isEmpty() ? null : subsUpdates;
        List<BillingGateway.PurchaseSnapshot> mergedInApp =
                inAppUpdates.isEmpty() ? null : inAppUpdates;
        reconcilePurchases(mergedSubs, mergedInApp, false, true, -1L);
    }

    @NonNull
    private static List<BillingGateway.PurchaseSnapshot> mergePurchaseDelta(
            @Nullable List<BillingGateway.PurchaseSnapshot> existing,
            @NonNull List<BillingGateway.PurchaseSnapshot> delta) {
        boolean deltaHasActivePurchased = false;
        Set<String> deltaTokens = new HashSet<>();
        for (BillingGateway.PurchaseSnapshot incoming : delta) {
            if (incoming == null) continue;
            if (incoming.purchaseToken != null) {
                deltaTokens.add(incoming.purchaseToken);
            }
            if (incoming.purchaseState == Purchase.PurchaseState.PURCHASED
                    && !incoming.suspended) {
                deltaHasActivePurchased = true;
            }
        }
        List<BillingGateway.PurchaseSnapshot> merged = new ArrayList<>();
        if (existing != null) {
            for (BillingGateway.PurchaseSnapshot cur : existing) {
                if (cur == null) continue;
                if (deltaHasActivePurchased
                        && (cur.purchaseState == Purchase.PurchaseState.PURCHASED
                                || cur.purchaseState == Purchase.PurchaseState.PENDING
                                || cur.suspended)
                        && (cur.purchaseToken == null || !deltaTokens.contains(cur.purchaseToken))) {
                    continue;
                }
                merged.add(cur);
            }
        }
        for (BillingGateway.PurchaseSnapshot incoming : delta) {
            if (incoming == null) continue;
            boolean replaced = false;
            for (int i = 0; i < merged.size(); i++) {
                BillingGateway.PurchaseSnapshot cur = merged.get(i);
                if (cur != null && cur.purchaseToken != null
                        && cur.purchaseToken.equals(incoming.purchaseToken)) {
                    merged.set(i, incoming);
                    replaced = true;
                    break;
                }
            }
            if (!replaced) {
                merged.add(incoming);
            }
        }
        return merged;
    }

    private static boolean containsPurchaseToken(
            @Nullable List<BillingGateway.PurchaseSnapshot> list,
            @Nullable String token) {
        if (list == null || token == null) return false;
        for (BillingGateway.PurchaseSnapshot p : list) {
            if (p != null && token.equals(p.purchaseToken)) {
                return true;
            }
        }
        return false;
    }

    @NonNull
    private Set<String> reconcilePurchases(
            @Nullable List<BillingGateway.PurchaseSnapshot> subsPurchases,
            @Nullable List<BillingGateway.PurchaseSnapshot> inAppPurchases,
            boolean isAuthoritativeQueryResult,
            boolean isDeltaUpdate,
            long expectedSyncGeneration) {
        List<String> tokensToAckNow = new ArrayList<>();
        boolean emitPendingDidNotComplete = false;
        boolean proChanged;
        boolean newIsPro;
        long gen;
        long seq;
        EntitlementSnapshot snapshot;
        boolean shouldPersist;
        boolean pendingAcksEmptyAfterReconcile = false;
        boolean shouldTriggerColdStartSuspendedInAppMsg;

        synchronized (lock) {
            if (expectedSyncGeneration >= 0L && expectedSyncGeneration != purchaseSyncGeneration) {
                return Collections.emptySet();
            }
            if (subsPurchases != null) {
                lastSubsPurchases = isDeltaUpdate
                        ? mergePurchaseDelta(lastSubsPurchases, subsPurchases)
                        : new ArrayList<>(subsPurchases);
            }
            if (inAppPurchases != null) {
                lastInAppPurchases = isDeltaUpdate
                        ? mergePurchaseDelta(lastInAppPurchases, inAppPurchases)
                        : new ArrayList<>(inAppPurchases);
            }

            List<BillingGateway.PurchaseSnapshot> effectiveSubs =
                    lastSubsPurchases != null ? lastSubsPurchases : Collections.emptyList();
            List<BillingGateway.PurchaseSnapshot> effectiveInApp =
                    lastInAppPurchases != null ? lastInAppPurchases : Collections.emptyList();

            boolean prevIsPro = isProState(state);

            // Collect all tokens seen in this reconciliation pass for pending cleanup.
            Set<String> allReturnedTokens = new HashSet<>();
            BillingGateway.PurchaseSnapshot purchasedLifetime = null;
            BillingGateway.PurchaseSnapshot activeSub = null;
            BillingGateway.PurchaseSnapshot suspendedSub = null;
            BillingGateway.PurchaseSnapshot pendingPurchase = null;
            boolean pendingFromFreshQuery = false;
            boolean pendingAcksMutated = false;

            for (BillingGateway.PurchaseSnapshot p : effectiveInApp) {
                allReturnedTokens.add(p.purchaseToken);
                String sku = p.primaryProProductId();
                if (!ProSkuCatalog.isLifetimeSku(sku)) continue;
                if (p.purchaseState == Purchase.PurchaseState.PURCHASED) {
                    purchasedLifetime = p;
                } else if (p.purchaseState == Purchase.PurchaseState.PENDING) {
                    boolean pFromFreshQuery = (inAppPurchases != null)
                            && (!isDeltaUpdate || containsPurchaseToken(inAppPurchases, p.purchaseToken));
                    if (pendingPurchase == null
                            || (!pendingFromFreshQuery && pFromFreshQuery)) {
                        pendingPurchase = p;
                        pendingFromFreshQuery = pFromFreshQuery;
                    }
                }
            }

            if (inAppPurchases != null) {
                for (BillingGateway.PurchaseSnapshot p : inAppPurchases) {
                    String sku = p.primaryProProductId();
                    if (!ProSkuCatalog.isLifetimeSku(sku)) continue;
                    if (p.purchaseState == Purchase.PurchaseState.PURCHASED) {
                        if (!p.acknowledged) {
                            if (pendingAckTokens.add(p.purchaseToken)) {
                                pendingAcksMutated = true;
                            }
                            tokensToAckNow.add(p.purchaseToken);
                        } else {
                            if (pendingAckTokens.remove(p.purchaseToken)) {
                                pendingAcksMutated = true;
                            }
                        }
                    }
                }
            }

            for (BillingGateway.PurchaseSnapshot p : effectiveSubs) {
                allReturnedTokens.add(p.purchaseToken);
                String sku = p.primaryProProductId();
                if (!ProSkuCatalog.isSubscriptionSku(sku)) continue;
                if (p.purchaseState == Purchase.PurchaseState.PURCHASED) {
                    if (p.suspended) {
                        if (suspendedSub == null) {
                            suspendedSub = p;
                        }
                    } else {
                        if (activeSub == null || (!activeSub.autoRenewing && p.autoRenewing)) {
                            activeSub = p;
                        }
                    }
                } else if (p.purchaseState == Purchase.PurchaseState.PENDING) {
                    boolean pFromFreshQuery = (subsPurchases != null)
                            && (!isDeltaUpdate || containsPurchaseToken(subsPurchases, p.purchaseToken));
                    if (pendingPurchase == null
                            || (!pendingFromFreshQuery && pFromFreshQuery)) {
                        pendingPurchase = p;
                        pendingFromFreshQuery = pFromFreshQuery;
                    }
                }
            }

            if (subsPurchases != null) {
                for (BillingGateway.PurchaseSnapshot p : subsPurchases) {
                    String sku = p.primaryProProductId();
                    if (!ProSkuCatalog.isSubscriptionSku(sku)) continue;
                    if (p.suspended) {
                        if (p.purchaseToken != null && pendingAckTokens.remove(p.purchaseToken)) {
                            pendingAcksMutated = true;
                        }
                        continue;
                    }
                    if (p.purchaseState == Purchase.PurchaseState.PURCHASED) {
                        if (!p.acknowledged) {
                            if (pendingAckTokens.add(p.purchaseToken)) {
                                pendingAcksMutated = true;
                            }
                            tokensToAckNow.add(p.purchaseToken);
                        } else {
                            if (pendingAckTokens.remove(p.purchaseToken)) {
                                pendingAcksMutated = true;
                            }
                        }
                    }
                }
            }

            // Abandoned/expired PENDING cleanup on authoritative OK queryPurchasesAsync().
            if (isAuthoritativeQueryResult && pendingPurchaseToken != null
                    && !allReturnedTokens.contains(pendingPurchaseToken)) {
                pendingPurchaseToken = null;
                emitPendingDidNotComplete = true;
            }

            long nowEpoch = clock.currentTimeMillis();
            long nowElapsed = clock.elapsedRealtimeMillis();
            int nowBoot = clock.bootCount();

            // Never downgrade a cached/active entitlement of a product type whose query failed.
            boolean preserveCachedLifetime = (inAppPurchases == null)
                    && state == EntitlementState.ACTIVE_LIFETIME;
            boolean preserveCachedSubs =
                    (subsPurchases == null || (isDeltaUpdate && activeSub == null && suspendedSub == null))
                    && (state == EntitlementState.ACTIVE_AUTO_RENEWING
                            || state == EntitlementState.ACTIVE_CANCELING);

            if (inAppPurchases != null && purchasedLifetime != null) {
                hasPendingPlanChangeUpdate = false;
                pendingPlanChangeTargetSku = null;
                state = EntitlementState.ACTIVE_LIFETIME;
                entitlementType = EntitlementType.LIFETIME;
                activeProductId = ProSkuCatalog.SKU_LIFETIME;
                activePurchaseToken = purchasedLifetime.purchaseToken;
                verifiedFromPlay = true;
                verifiedAtEpochMs = nowEpoch;
                lastObservedEpochMs = nowEpoch;
                lastPersistedObservedEpochMs = nowEpoch;
                pendingHighWaterPersist = false;
                verifiedAtElapsedRealtimeMs = nowElapsed;
                verifiedBootCount = nowBoot;
                expiryGraceUntilMs = Long.MAX_VALUE;
                pendingPurchaseToken = null;
                emitPendingDidNotComplete = false;
                scheduledDeferredTargetSku = null;
                scheduledDeferredForToken = null;
                scheduledDeferredAwaitingTokenAdoption = false;
                scheduledDeferredArmedAtEpochMs = 0L;

                // Lifetime + auto-renewing or suspended recurring subscription guard.
                BillingGateway.PurchaseSnapshot recurringSub =
                        (activeSub != null && activeSub.autoRenewing) ? activeSub : suspendedSub;
                if (recurringSub != null) {
                    activeRecurringSubToken = recurringSub.purchaseToken;
                    needsCancelRecurringSubPrompt =
                            !recurringSub.purchaseToken.equals(dismissedRecurringSubToken);
                    recurringSubSkuToCancel = recurringSub.primaryProProductId();
                } else if (subsPurchases != null && !isDeltaUpdate) {
                    activeRecurringSubToken = null;
                    dismissedRecurringSubToken = null;
                    needsCancelRecurringSubPrompt = false;
                    recurringSubSkuToCancel = null;
                }
                shouldPersist = true;
            } else if (preserveCachedLifetime) {
                BillingGateway.PurchaseSnapshot recurringSub =
                        (activeSub != null && activeSub.autoRenewing) ? activeSub : suspendedSub;
                boolean clearedDismissed = false;
                if (recurringSub != null) {
                    activeRecurringSubToken = recurringSub.purchaseToken;
                    needsCancelRecurringSubPrompt =
                            !recurringSub.purchaseToken.equals(dismissedRecurringSubToken);
                    recurringSubSkuToCancel = recurringSub.primaryProProductId();
                } else if (subsPurchases != null && !isDeltaUpdate) {
                    activeRecurringSubToken = null;
                    clearedDismissed = dismissedRecurringSubToken != null;
                    dismissedRecurringSubToken = null;
                    needsCancelRecurringSubPrompt = false;
                    recurringSubSkuToCancel = null;
                }
                shouldPersist = clearedDismissed;
            } else if (subsPurchases != null && activeSub != null) {
                boolean activeSubFreshlyVerified = !isDeltaUpdate
                        || containsPurchaseToken(subsPurchases, activeSub.purchaseToken);
                hasPendingPlanChangeUpdate = false;
                pendingPlanChangeTargetSku = null;
                String subSku = activeSub.primaryProProductId();
                state = activeSub.autoRenewing
                        ? EntitlementState.ACTIVE_AUTO_RENEWING
                        : EntitlementState.ACTIVE_CANCELING;
                entitlementType = EntitlementType.SUBS;
                activeProductId = subSku;
                activePurchaseToken = activeSub.purchaseToken;
                if (activeSubFreshlyVerified) {
                    verifiedFromPlay = true;
                    verifiedAtEpochMs = nowEpoch;
                    lastObservedEpochMs = nowEpoch;
                    lastPersistedObservedEpochMs = nowEpoch;
                    pendingHighWaterPersist = false;
                    verifiedAtElapsedRealtimeMs = nowElapsed;
                    verifiedBootCount = nowBoot;
                    expiryGraceUntilMs = nowEpoch + OFFLINE_GRACE_MS;
                }
                needsCancelRecurringSubPrompt = false;
                recurringSubSkuToCancel = null;
                if (pendingPurchase != null && pendingFromFreshQuery) {
                    pendingPurchaseToken = pendingPurchase.purchaseToken;
                } else if (pendingPurchaseToken != null
                        && (pendingPurchaseToken.equals(activeSub.purchaseToken)
                                || (!prevIsPro && pendingPurchase == null))) {
                    pendingPurchaseToken = null;
                }
                if (!prevIsPro) {
                    emitPendingDidNotComplete = false;
                }

                // Surface uncommitted PendingPurchaseUpdate without acknowledging its token.
                if (activeSub.pendingPurchaseUpdate != null) {
                    hasPendingPlanChangeUpdate = true;
                    List<String> updProds = activeSub.pendingPurchaseUpdate.products;
                    pendingPlanChangeTargetSku = updProds.isEmpty() ? null : updProds.get(0);
                }

                // Auto-clear persisted DEFERRED downgrade once SKU switches, token changes,
                // or subscription is canceled; adopt rotated token within the 30-minute window.
                boolean deferredTokenAdopted = false;
                boolean deferredStateCleared = false;
                if (scheduledDeferredTargetSku != null) {
                    boolean skuSwitched = scheduledDeferredTargetSku.equals(subSku);
                    boolean tokenChanged = scheduledDeferredForToken != null
                            && !scheduledDeferredForToken.equals(activeSub.purchaseToken);
                    boolean canceled = !activeSub.autoRenewing;
                    boolean adoptionWindowValid = scheduledDeferredAwaitingTokenAdoption
                            && scheduledDeferredArmedAtEpochMs > 0L
                            && nowEpoch >= (scheduledDeferredArmedAtEpochMs - CLOCK_ROLLBACK_TOLERANCE_MS)
                            && (nowEpoch - scheduledDeferredArmedAtEpochMs)
                                    <= DEFERRED_TOKEN_ADOPTION_WINDOW_MS;
                    if (scheduledDeferredAwaitingTokenAdoption && !adoptionWindowValid) {
                        scheduledDeferredAwaitingTokenAdoption = false;
                        scheduledDeferredArmedAtEpochMs = 0L;
                        deferredStateCleared = true;
                    }
                    if (scheduledDeferredAwaitingTokenAdoption && !skuSwitched && !canceled) {
                        if (tokenChanged) {
                            scheduledDeferredForToken = activeSub.purchaseToken;
                            scheduledDeferredAwaitingTokenAdoption = false;
                            scheduledDeferredArmedAtEpochMs = 0L;
                            deferredTokenAdopted = true;
                        }
                    } else if (skuSwitched || tokenChanged || canceled) {
                        scheduledDeferredTargetSku = null;
                        scheduledDeferredForToken = null;
                        scheduledDeferredAwaitingTokenAdoption = false;
                        scheduledDeferredArmedAtEpochMs = 0L;
                        deferredStateCleared = true;
                    }
                }
                shouldPersist = activeSubFreshlyVerified
                        || deferredTokenAdopted
                        || deferredStateCleared
                        || (pendingPurchase != null && pendingFromFreshQuery);
            } else if (preserveCachedSubs) {
                if (pendingPurchase != null && pendingFromFreshQuery) {
                    pendingPurchaseToken = pendingPurchase.purchaseToken;
                    shouldPersist = true;
                } else {
                    shouldPersist = false;
                }
            } else if (suspendedSub != null) {
                if (subsPurchases != null) {
                    hasPendingPlanChangeUpdate = false;
                    pendingPlanChangeTargetSku = null;
                    state = EntitlementState.SUSPENDED;
                    entitlementType = EntitlementType.NONE;
                    activeProductId = suspendedSub.primaryProProductId();
                    activePurchaseToken = suspendedSub.purchaseToken;
                    verifiedFromPlay = true;
                    verifiedAtEpochMs = nowEpoch;
                    lastObservedEpochMs = nowEpoch;
                    lastPersistedObservedEpochMs = nowEpoch;
                    pendingHighWaterPersist = false;
                    verifiedAtElapsedRealtimeMs = nowElapsed;
                    verifiedBootCount = nowBoot;
                    expiryGraceUntilMs = 0L;
                    scheduledDeferredTargetSku = null;
                    scheduledDeferredForToken = null;
                    scheduledDeferredAwaitingTokenAdoption = false;
                    scheduledDeferredArmedAtEpochMs = 0L;
                    needsCancelRecurringSubPrompt = false;
                    recurringSubSkuToCancel = null;
                    if (pendingPurchase != null && pendingFromFreshQuery) {
                        pendingPurchaseToken = pendingPurchase.purchaseToken;
                    }
                    shouldPersist = true;
                } else if (pendingPurchase != null && pendingFromFreshQuery) {
                    pendingPurchaseToken = pendingPurchase.purchaseToken;
                    shouldPersist = true;
                } else {
                    shouldPersist = false;
                }
            } else if (pendingPurchase != null) {
                if (pendingFromFreshQuery) {
                    hasPendingPlanChangeUpdate = false;
                    pendingPlanChangeTargetSku = null;
                    state = EntitlementState.PENDING;
                    entitlementType = EntitlementType.NONE;
                    activeProductId = pendingPurchase.primaryProProductId();
                    activePurchaseToken = null;
                    pendingPurchaseToken = pendingPurchase.purchaseToken;
                    verifiedFromPlay = true;
                    verifiedAtEpochMs = nowEpoch;
                    lastObservedEpochMs = nowEpoch;
                    lastPersistedObservedEpochMs = nowEpoch;
                    pendingHighWaterPersist = false;
                    verifiedAtElapsedRealtimeMs = nowElapsed;
                    verifiedBootCount = nowBoot;
                    expiryGraceUntilMs = 0L;
                    scheduledDeferredTargetSku = null;
                    scheduledDeferredForToken = null;
                    scheduledDeferredAwaitingTokenAdoption = false;
                    scheduledDeferredArmedAtEpochMs = 0L;
                    needsCancelRecurringSubPrompt = false;
                    recurringSubSkuToCancel = null;
                    shouldPersist = true;
                } else {
                    shouldPersist = false;
                }
            } else if (isAuthoritativeQueryResult) {
                hasPendingPlanChangeUpdate = false;
                pendingPlanChangeTargetSku = null;
                state = EntitlementState.FREE;
                entitlementType = EntitlementType.NONE;
                activeProductId = null;
                activePurchaseToken = null;
                verifiedFromPlay = true;
                verifiedAtEpochMs = nowEpoch;
                lastObservedEpochMs = nowEpoch;
                lastPersistedObservedEpochMs = nowEpoch;
                pendingHighWaterPersist = false;
                verifiedAtElapsedRealtimeMs = nowElapsed;
                verifiedBootCount = nowBoot;
                expiryGraceUntilMs = 0L;
                scheduledDeferredTargetSku = null;
                scheduledDeferredForToken = null;
                scheduledDeferredAwaitingTokenAdoption = false;
                scheduledDeferredArmedAtEpochMs = 0L;
                needsCancelRecurringSubPrompt = false;
                recurringSubSkuToCancel = null;
                shouldPersist = true;
            } else {
                // Partial query failure: never demote to FREE or wipe pro_entitlement.enc.
                shouldPersist = false;
            }

            if (isAuthoritativeQueryResult && pendingAckTokens.retainAll(allReturnedTokens)) {
                pendingAcksMutated = true;
            }
            shouldPersist = shouldPersist || pendingAcksMutated;
            pendingAcksEmptyAfterReconcile = pendingAckTokens.isEmpty();

            shouldTriggerColdStartSuspendedInAppMsg =
                    state == EntitlementState.SUSPENDED
                    && lastInAppMessageElapsedMs == Long.MIN_VALUE;
            newIsPro = isProState(state);
            proChanged = (prevIsPro != newIsPro) || !preloaded;
            gen = ++entitlementGeneration;
            seq = ++snapshotNotificationSeq;
            snapshot = buildSnapshotLocked();
        }

        if (pendingAcksEmptyAfterReconcile) {
            resetAckRetryBackoff();
        }
        if (shouldPersist) {
            persistEncryptedCacheAsync();
        }
        if (proChanged) {
            Activity act = activeActivityRef != null ? activeActivityRef.get() : null;
            AdMobManager.get(appCtx).setProUnlocked(newIsPro, gen, act);
        }
        for (String token : tokensToAckNow) {
            acknowledgeToken(token);
        }
        notifySnapshotChanged(snapshot, seq);
        if (shouldTriggerColdStartSuspendedInAppMsg) {
            mainExecutor.execute(() -> {
                Activity act = activeActivityRef != null ? activeActivityRef.get() : null;
                maybeTriggerTransactionalInAppMessagesOnMain(act, true);
            });
        }
        if (emitPendingDidNotComplete) {
            mainExecutor.execute(() -> {
                for (EntitlementListener l : listeners) {
                    l.onPendingPaymentDidNotComplete();
                }
            });
        }
        return tokensToAckNow.isEmpty()
                ? Collections.emptySet()
                : new HashSet<>(tokensToAckNow);
    }

    private void retryPendingAcknowledgements() {
        retryPendingAcknowledgementsExcluding(Collections.emptySet());
    }

    private void retryPendingAcknowledgementsExcluding(@NonNull Set<String> excludedTokens) {
        List<String> tokens;
        synchronized (lock) {
            if (pendingAckTokens.isEmpty()) return;
            tokens = new ArrayList<>(pendingAckTokens.size());
            for (String token : pendingAckTokens) {
                if (!excludedTokens.contains(token)) {
                    tokens.add(token);
                }
            }
        }
        if (tokens.isEmpty() || !gateway.isReady()) return;
        for (String token : tokens) {
            acknowledgeToken(token);
        }
    }

    /**
     * Legacy Play Billing {@code SERVICE_TIMEOUT} ({@code -3}) response code.
     * Play Billing Library 7.0.0+ (including 8.3.0) removed the
     * {@code BillingClient.BillingResponseCode.SERVICE_TIMEOUT} constant, but
     * older Play Store IPC paths may still surface {@code -3} on transient
     * timeouts.
     */
    private static final int LEGACY_BILLING_SERVICE_TIMEOUT = -3;

    static boolean isTransientAckFailure(int responseCode) {
        return responseCode == BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE
                || responseCode == BillingClient.BillingResponseCode.NETWORK_ERROR
                || responseCode == BillingClient.BillingResponseCode.SERVICE_DISCONNECTED
                || responseCode == BillingClient.BillingResponseCode.ERROR
                || responseCode == LEGACY_BILLING_SERVICE_TIMEOUT;
    }

    private void resetAckRetryBackoff() {
        Runnable toCancel;
        synchronized (lock) {
            ackRetryAttempts = 0;
            toCancel = pendingAckRetryRunnable;
            pendingAckRetryRunnable = null;
        }
        if (toCancel != null && ackRetryHandler != null) {
            ackRetryHandler.removeCallbacks(toCancel);
        }
    }

    private void scheduleAckRetry() {
        if (ackRetryHandler == null) return;
        final Runnable retryTask;
        final long delayMs;
        synchronized (lock) {
            if (pendingAckTokens.isEmpty()
                    || pendingAckRetryRunnable != null
                    || ackRetryAttempts >= ACK_RETRY_DELAYS_MS.length) {
                return;
            }
            delayMs = ACK_RETRY_DELAYS_MS[ackRetryAttempts];
            ackRetryAttempts++;
            final Runnable[] holder = new Runnable[1];
            retryTask = () -> {
                boolean hasPending;
                synchronized (lock) {
                    if (pendingAckRetryRunnable != holder[0]) {
                        return;
                    }
                    pendingAckRetryRunnable = null;
                    hasPending = !pendingAckTokens.isEmpty();
                }
                if (!hasPending) {
                    resetAckRetryBackoff();
                    return;
                }
                if (gateway.isReady()) {
                    retryPendingAcknowledgements();
                } else {
                    connectAndSyncPlayInternal(null);
                }
            };
            holder[0] = retryTask;
            pendingAckRetryRunnable = retryTask;
        }
        ackRetryHandler.postDelayed(retryTask, delayMs);
    }

    private void acknowledgeToken(@NonNull String purchaseToken) {
        synchronized (lock) {
            if (!inFlightAckTokens.add(purchaseToken)) {
                return;
            }
        }
        try {
            gateway.acknowledgePurchase(purchaseToken, result -> {
                boolean terminalNonRetryable =
                        result.responseCode == BillingClient.BillingResponseCode.ITEM_NOT_OWNED
                                || result.responseCode == BillingClient.BillingResponseCode.DEVELOPER_ERROR;
                boolean removed = false;
                boolean shouldResetBackoff = false;
                boolean shouldScheduleRetry = false;
                synchronized (lock) {
                    inFlightAckTokens.remove(purchaseToken);
                    if (result.isOk() || terminalNonRetryable) {
                        removed = pendingAckTokens.remove(purchaseToken);
                        if (pendingAckTokens.isEmpty()) {
                            shouldResetBackoff = true;
                        } else if (result.isOk()) {
                            ackRetryAttempts = 0;
                            if (pendingAckRetryRunnable == null && inFlightAckTokens.isEmpty()) {
                                shouldScheduleRetry = true;
                            }
                        }
                    } else if (isTransientAckFailure(result.responseCode)
                            && !pendingAckTokens.isEmpty()) {
                        shouldScheduleRetry = true;
                    }
                }
                if (shouldResetBackoff) {
                    resetAckRetryBackoff();
                }
                if (result.isOk() || terminalNonRetryable) {
                    if (!result.isOk()) {
                        Log.w(TAG, "acknowledgePurchase terminal error (pruning from retry queue): code="
                                + result.responseCode + " msg=" + result.debugMessage);
                    }
                    if (removed) {
                        persistEncryptedCacheAsync();
                    }
                    if (shouldScheduleRetry) {
                        scheduleAckRetry();
                    }
                } else {
                    Log.w(TAG, "acknowledgePurchase failed (kept in retry queue): code="
                            + result.responseCode + " msg=" + result.debugMessage);
                    if (shouldScheduleRetry) {
                        scheduleAckRetry();
                    }
                }
            });
        } catch (RuntimeException e) {
            boolean hasPending;
            synchronized (lock) {
                inFlightAckTokens.remove(purchaseToken);
                hasPending = !pendingAckTokens.isEmpty();
            }
            Log.w(TAG, "acknowledgePurchase threw synchronously", e);
            if (hasPending) {
                scheduleAckRetry();
            }
        }
    }

    /**
     * Reads and decrypts {@code pro_entitlement.enc}. Returns {@code true} if a cached
     * {@code SUBS} entitlement was invalidated offline (grace expired or wall clock rolled back)
     * so the caller can immediately overwrite the cache file with the cleared state.
     */
    private boolean loadEncryptedCache() {
        synchronized (lock) {
            if (verifiedFromPlay) return false;
        }
        File cacheFile = new File(storageDir, CACHE_FILE_NAME);
        if (!cacheFile.exists()) {
            synchronized (lock) {
                if (verifiedFromPlay) return false;
                state = EntitlementState.FREE;
                entitlementType = EntitlementType.NONE;
            }
            return false;
        }
        try {
            byte[] encrypted = readAllBytes(cacheFile);
            byte[] plain = cipher.decrypt(encrypted);
            JSONObject obj = new JSONObject(new String(plain, StandardCharsets.UTF_8));
            return applyLoadedJson(obj);
        } catch (Exception e) {
            if (isPermanentCacheCorruption(e)) {
                Log.w(TAG, "Encrypted entitlement cache corrupted or key invalidated; wiping.", e);
                //noinspection ResultOfMethodCallIgnored
                cacheFile.delete();
                cipher.resetKey();
            } else {
                Log.w(TAG, "Transient failure reading encrypted entitlement cache; preserving file and key.", e);
            }
            synchronized (lock) {
                if (verifiedFromPlay) return false;
                resetToFreeLocked();
            }
            return false;
        }
    }

    private boolean applyLoadedJson(@NonNull JSONObject obj) {
        String typeStr = obj.optString("entitlementType", EntitlementType.NONE.name());
        EntitlementType loadedType = parseEntitlementType(typeStr);
        String stateStr = obj.optString("state", EntitlementState.FREE.name());
        EntitlementState loadedState = parseEntitlementState(stateStr);

        String prodId = optNullableString(obj, "activeProductId");
        String token = optNullableString(obj, "activePurchaseToken");
        long vEpoch = obj.optLong("verifiedAtEpochMs", 0L);
        long persistedLastObserved = obj.optLong("lastObservedEpochMs", vEpoch);
        if (persistedLastObserved <= 0L) {
            persistedLastObserved = vEpoch;
        }
        long vElapsed = obj.optLong("verifiedAtElapsedRealtimeMs", 0L);
        int vBoot = obj.optInt("verifiedBootCount", -1);
        long graceUntil = obj.optLong("expiryGraceUntilMs", 0L);
        String pendingTok = optNullableString(obj, "pendingPurchaseToken");
        String defTarget = optNullableString(obj, "scheduledDeferredTargetSku");
        String defToken = optNullableString(obj, "scheduledDeferredForToken");
        boolean defAwaitingAdoption = obj.optBoolean("scheduledDeferredAwaitingTokenAdoption", false);
        long defArmedAtEpochMs = obj.optLong(KEY_SCHEDULED_DEFERRED_ARMED_AT_MS, 0L);
        String dismissedRecToken = optNullableString(obj, "dismissedRecurringSubToken");
        JSONArray ackArr = obj.optJSONArray("pendingAckTokens");

        long nowEpoch = clock.currentTimeMillis();
        long nowElapsed = clock.elapsedRealtimeMillis();
        int nowBoot = clock.bootCount();

        synchronized (lock) {
            if (verifiedFromPlay) return false;
            pendingAckTokens.clear();
            if (ackArr != null) {
                for (int i = 0; i < ackArr.length(); i++) {
                    String t = ackArr.optString(i, null);
                    if (t != null && !t.isEmpty()) {
                        pendingAckTokens.add(t);
                    }
                }
            }
            pendingPurchaseToken = pendingTok;
            dismissedRecurringSubToken = dismissedRecToken;

            if (loadedType == EntitlementType.LIFETIME
                    && loadedState == EntitlementState.ACTIVE_LIFETIME) {
                // LIFETIME remains valid indefinitely offline (exempt from 7-day grace & rollback).
                state = EntitlementState.ACTIVE_LIFETIME;
                entitlementType = EntitlementType.LIFETIME;
                activeProductId = prodId != null ? prodId : ProSkuCatalog.SKU_LIFETIME;
                activePurchaseToken = token;
                verifiedAtEpochMs = vEpoch;
                lastObservedEpochMs = persistedLastObserved;
                lastPersistedObservedEpochMs = persistedLastObserved;
                pendingHighWaterPersist = false;
                verifiedAtElapsedRealtimeMs = vElapsed;
                verifiedBootCount = vBoot;
                expiryGraceUntilMs = Long.MAX_VALUE;
                verifiedFromPlay = false;
                scheduledDeferredTargetSku = null;
                scheduledDeferredForToken = null;
                scheduledDeferredAwaitingTokenAdoption = false;
                scheduledDeferredArmedAtEpochMs = 0L;
            } else if (loadedType == EntitlementType.SUBS
                    && (loadedState == EntitlementState.ACTIVE_AUTO_RENEWING
                            || loadedState == EntitlementState.ACTIVE_CANCELING)) {
                long highWaterEpoch = Math.max(vEpoch, persistedLastObserved);
                boolean wallClockRolledBack =
                        nowEpoch < (highWaterEpoch - CLOCK_ROLLBACK_TOLERANCE_MS);
                boolean sameBootElapsedExpired = nowBoot >= 0 && vBoot >= 0
                        && nowBoot == vBoot
                        && (nowElapsed - vElapsed) > OFFLINE_GRACE_MS;
                boolean wallClockGraceExpired = nowEpoch > graceUntil;

                if (wallClockRolledBack || sameBootElapsedExpired || wallClockGraceExpired) {
                    Log.w(TAG, "Cached SUBS entitlement invalidated offline (rollback="
                            + wallClockRolledBack + ", elapsedExpired=" + sameBootElapsedExpired
                            + ", graceExpired=" + wallClockGraceExpired + ").");
                    state = EntitlementState.FREE;
                    entitlementType = EntitlementType.NONE;
                    activeProductId = null;
                    activePurchaseToken = null;
                    verifiedAtEpochMs = 0L;
                    lastObservedEpochMs = 0L;
                    lastPersistedObservedEpochMs = 0L;
                    pendingHighWaterPersist = false;
                    verifiedAtElapsedRealtimeMs = 0L;
                    verifiedBootCount = -1;
                    expiryGraceUntilMs = 0L;
                    scheduledDeferredTargetSku = null;
                    scheduledDeferredForToken = null;
                    scheduledDeferredAwaitingTokenAdoption = false;
                    scheduledDeferredArmedAtEpochMs = 0L;
                    verifiedFromPlay = false;
                    return true;
                } else {
                    state = loadedState;
                    entitlementType = EntitlementType.SUBS;
                    activeProductId = prodId;
                    activePurchaseToken = token;
                    verifiedAtEpochMs = vEpoch;
                    long updatedObserved = Math.max(highWaterEpoch, nowEpoch);
                    lastObservedEpochMs = updatedObserved;
                    boolean highWaterAdvanced = updatedObserved > persistedLastObserved;
                    lastPersistedObservedEpochMs = updatedObserved;
                    pendingHighWaterPersist = false;
                    verifiedAtElapsedRealtimeMs = vElapsed;
                    verifiedBootCount = vBoot;
                    expiryGraceUntilMs = graceUntil;
                    scheduledDeferredTargetSku = defTarget;
                    scheduledDeferredForToken = defToken;
                    boolean restoredAwaitingAdoption = defAwaitingAdoption
                            && defTarget != null && !defTarget.isEmpty()
                            && defToken != null && !defToken.isEmpty()
                            && defArmedAtEpochMs > 0L
                            && nowEpoch >= (defArmedAtEpochMs - CLOCK_ROLLBACK_TOLERANCE_MS)
                            && (nowEpoch - defArmedAtEpochMs) <= DEFERRED_TOKEN_ADOPTION_WINDOW_MS;
                    scheduledDeferredAwaitingTokenAdoption = restoredAwaitingAdoption;
                    scheduledDeferredArmedAtEpochMs =
                            restoredAwaitingAdoption ? defArmedAtEpochMs : 0L;
                    verifiedFromPlay = false;
                    return highWaterAdvanced;
                }
            } else if (loadedState == EntitlementState.PENDING && pendingTok != null) {
                state = EntitlementState.PENDING;
                entitlementType = EntitlementType.NONE;
                activeProductId = prodId;
                activePurchaseToken = null;
                verifiedAtEpochMs = vEpoch;
                lastObservedEpochMs = persistedLastObserved;
                lastPersistedObservedEpochMs = persistedLastObserved;
                pendingHighWaterPersist = false;
                verifiedAtElapsedRealtimeMs = vElapsed;
                verifiedBootCount = vBoot;
                expiryGraceUntilMs = 0L;
                scheduledDeferredTargetSku = null;
                scheduledDeferredForToken = null;
                scheduledDeferredAwaitingTokenAdoption = false;
                scheduledDeferredArmedAtEpochMs = 0L;
                verifiedFromPlay = false;
            } else if (loadedState == EntitlementState.SUSPENDED) {
                state = EntitlementState.SUSPENDED;
                entitlementType = EntitlementType.NONE;
                activeProductId = prodId;
                activePurchaseToken = token;
                verifiedAtEpochMs = vEpoch;
                lastObservedEpochMs = persistedLastObserved;
                lastPersistedObservedEpochMs = persistedLastObserved;
                pendingHighWaterPersist = false;
                verifiedAtElapsedRealtimeMs = vElapsed;
                verifiedBootCount = vBoot;
                expiryGraceUntilMs = 0L;
                scheduledDeferredTargetSku = null;
                scheduledDeferredForToken = null;
                scheduledDeferredAwaitingTokenAdoption = false;
                scheduledDeferredArmedAtEpochMs = 0L;
                verifiedFromPlay = false;
            } else {
                resetToFreeLocked();
                pendingPurchaseToken = pendingTok;
            }
        }
        return false;
    }

    private boolean enforceInMemorySubsGraceLocked(long nowEpoch, long nowElapsed, int nowBoot) {
        if (entitlementType != EntitlementType.SUBS || !isProState(state)) {
            return false;
        }
        long highWaterEpoch = Math.max(verifiedAtEpochMs, lastObservedEpochMs);
        boolean wallClockRolledBack =
                nowEpoch < (highWaterEpoch - CLOCK_ROLLBACK_TOLERANCE_MS);
        boolean sameBootElapsedExpired = nowBoot >= 0 && verifiedBootCount >= 0
                && nowBoot == verifiedBootCount
                && (nowElapsed - verifiedAtElapsedRealtimeMs) > OFFLINE_GRACE_MS;
        boolean wallClockGraceExpired =
                expiryGraceUntilMs > 0L && nowEpoch > expiryGraceUntilMs;
        if (!wallClockRolledBack && !sameBootElapsedExpired && !wallClockGraceExpired) {
            if (nowEpoch > lastObservedEpochMs) {
                lastObservedEpochMs = nowEpoch;
                if ((nowEpoch - lastPersistedObservedEpochMs) >= HIGH_WATER_PERSIST_INTERVAL_MS) {
                    lastPersistedObservedEpochMs = nowEpoch;
                    pendingHighWaterPersist = true;
                }
            }
            return false;
        }
        Log.w(TAG, "Warm-session SUBS entitlement expired offline (rollback="
                + wallClockRolledBack + ", elapsedExpired=" + sameBootElapsedExpired
                + ", graceExpired=" + wallClockGraceExpired + ").");
        state = EntitlementState.FREE;
        entitlementType = EntitlementType.NONE;
        activeProductId = null;
        activePurchaseToken = null;
        verifiedFromPlay = false;
        verifiedAtEpochMs = 0L;
        lastObservedEpochMs = 0L;
        lastPersistedObservedEpochMs = 0L;
        pendingHighWaterPersist = false;
        verifiedAtElapsedRealtimeMs = 0L;
        verifiedBootCount = -1;
        expiryGraceUntilMs = 0L;
        scheduledDeferredTargetSku = null;
        scheduledDeferredForToken = null;
        scheduledDeferredAwaitingTokenAdoption = false;
        scheduledDeferredArmedAtEpochMs = 0L;
        hasPendingPlanChangeUpdate = false;
        pendingPlanChangeTargetSku = null;
        needsCancelRecurringSubPrompt = false;
        recurringSubSkuToCancel = null;
        lastSubsPurchases = null;
        entitlementGeneration++;
        return true;
    }

    private boolean consumePendingHighWaterPersistLocked() {
        if (!pendingHighWaterPersist) return false;
        pendingHighWaterPersist = false;
        return true;
    }

    private void handleInMemorySubsGraceExpired(long gen, long seq, @NonNull EntitlementSnapshot snap) {
        if (appCtx != null) {
            try {
                Activity act = activeActivityRef != null ? activeActivityRef.get() : null;
                AdMobManager.get(appCtx).setProUnlocked(false, gen, act);
            } catch (RuntimeException e) {
                Log.w(TAG, "Failed to propagate warm-session SUBS expiry to AdMobManager", e);
            }
        }
        persistEncryptedCacheAsync();
        notifySnapshotChanged(snap, seq);
    }

    private void resetToFreeLocked() {
        state = EntitlementState.FREE;
        entitlementType = EntitlementType.NONE;
        activeProductId = null;
        activePurchaseToken = null;
        pendingPurchaseToken = null;
        scheduledDeferredTargetSku = null;
        scheduledDeferredForToken = null;
        scheduledDeferredAwaitingTokenAdoption = false;
        scheduledDeferredArmedAtEpochMs = 0L;
        hasPendingPlanChangeUpdate = false;
        pendingPlanChangeTargetSku = null;
        needsCancelRecurringSubPrompt = false;
        recurringSubSkuToCancel = null;
        verifiedFromPlay = false;
        verifiedAtEpochMs = 0L;
        lastObservedEpochMs = 0L;
        lastPersistedObservedEpochMs = 0L;
        pendingHighWaterPersist = false;
        verifiedAtElapsedRealtimeMs = 0L;
        verifiedBootCount = -1;
        expiryGraceUntilMs = 0L;
        lastSubsPurchases = null;
        lastInAppPurchases = null;
        entitlementGeneration++;
    }

    private void persistEncryptedCacheAsync() {
        ioExecutor.execute(() -> {
            final String jsonPayload;
            synchronized (lock) {
                jsonPayload = serializeCacheLocked();
            }
            writeEncryptedCache(jsonPayload);
        });
    }

    @NonNull
    private String serializeCacheLocked() {
        JSONObject obj = new JSONObject();
        try {
            obj.put("entitlementType", entitlementType.name());
            obj.put("state", state.name());
            if (activeProductId != null) obj.put("activeProductId", activeProductId);
            if (activePurchaseToken != null) obj.put("activePurchaseToken", activePurchaseToken);
            obj.put("verifiedAtEpochMs", verifiedAtEpochMs);
            obj.put("lastObservedEpochMs", lastObservedEpochMs);
            obj.put("verifiedAtElapsedRealtimeMs", verifiedAtElapsedRealtimeMs);
            obj.put("verifiedBootCount", verifiedBootCount);
            obj.put("expiryGraceUntilMs", expiryGraceUntilMs);
            if (pendingPurchaseToken != null) {
                obj.put("pendingPurchaseToken", pendingPurchaseToken);
            }
            if (scheduledDeferredTargetSku != null) {
                obj.put("scheduledDeferredTargetSku", scheduledDeferredTargetSku);
            }
            if (scheduledDeferredForToken != null) {
                obj.put("scheduledDeferredForToken", scheduledDeferredForToken);
            }
            if (scheduledDeferredAwaitingTokenAdoption
                    && scheduledDeferredTargetSku != null
                    && scheduledDeferredForToken != null
                    && scheduledDeferredArmedAtEpochMs > 0L) {
                obj.put("scheduledDeferredAwaitingTokenAdoption", true);
                obj.put(KEY_SCHEDULED_DEFERRED_ARMED_AT_MS, scheduledDeferredArmedAtEpochMs);
            }
            if (dismissedRecurringSubToken != null) {
                obj.put("dismissedRecurringSubToken", dismissedRecurringSubToken);
            }
            JSONArray ackArr = new JSONArray();
            for (String t : pendingAckTokens) {
                ackArr.put(t);
            }
            obj.put("pendingAckTokens", ackArr);
        } catch (JSONException ignored) {
        }
        return obj.toString();
    }

    private void writeEncryptedCache(@NonNull String jsonPayload) {
        try {
            if (!storageDir.exists()) {
                //noinspection ResultOfMethodCallIgnored
                storageDir.mkdirs();
            }
            byte[] plainBytes = jsonPayload.getBytes(StandardCharsets.UTF_8);
            byte[] encrypted;
            try {
                encrypted = cipher.encrypt(plainBytes);
            } catch (Exception firstEncryptErr) {
                if (!isPermanentKeyInvalidation(firstEncryptErr)) {
                    throw firstEncryptErr;
                }
                Log.w(TAG, "Encrypt failed due to permanent key invalidation; resetting keystore key and retrying once.",
                        firstEncryptErr);
                cipher.resetKey();
                encrypted = cipher.encrypt(plainBytes);
            }
            File target = new File(storageDir, CACHE_FILE_NAME);
            File tmp = new File(storageDir, CACHE_FILE_NAME + ".tmp");
            try (FileOutputStream fos = new FileOutputStream(tmp)) {
                fos.write(encrypted);
                fos.getFD().sync();
            }
            if (!tmp.renameTo(target)) {
                try (FileOutputStream fos = new FileOutputStream(target)) {
                    fos.write(encrypted);
                    fos.getFD().sync();
                }
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
        } catch (Exception e) {
            Log.w(TAG, "Failed to persist encrypted entitlement cache.", e);
        }
    }

    static boolean isPermanentKeyInvalidation(@Nullable Throwable throwable) {
        Throwable cur = throwable;
        for (int depth = 0; cur != null && depth < 8; depth++) {
            if (cur instanceof KeyPermanentlyInvalidatedException
                    || cur instanceof InvalidKeyException
                    || cur instanceof UnrecoverableKeyException) {
                return true;
            }
            Throwable next = cur.getCause();
            if (next == cur) {
                break;
            }
            cur = next;
        }
        return false;
    }

    static boolean isPermanentCacheCorruption(@Nullable Throwable throwable) {
        if (isPermanentKeyInvalidation(throwable)) {
            return true;
        }
        Throwable cur = throwable;
        for (int depth = 0; cur != null && depth < 8; depth++) {
            if (cur instanceof AEADBadTagException
                    || cur instanceof JSONException
                    || cur instanceof IllegalArgumentException) {
                return true;
            }
            Throwable next = cur.getCause();
            if (next == cur) {
                break;
            }
            cur = next;
        }
        return false;
    }

    @NonNull
    private EntitlementSnapshot buildSnapshotLocked() {
        return new EntitlementSnapshot(
                state,
                entitlementType,
                isProState(state),
                activeProductId,
                activePurchaseToken,
                pendingPurchaseToken,
                scheduledDeferredTargetSku,
                scheduledDeferredForToken,
                hasPendingPlanChangeUpdate,
                pendingPlanChangeTargetSku,
                needsCancelRecurringSubPrompt,
                recurringSubSkuToCancel,
                billingUnavailable,
                subscriptionsSupported,
                verifiedFromPlay,
                verifiedAtEpochMs,
                expiryGraceUntilMs,
                catalogLoadState,
                cachedOffers);
    }

    private void notifySnapshotChanged(@NonNull EntitlementSnapshot snapshot, long seq) {
        mainExecutor.execute(() -> {
            if (seq < lastNotifiedSeq) return;
            lastNotifiedSeq = seq;
            for (EntitlementListener l : listeners) {
                l.onEntitlementChanged(snapshot);
            }
        });
    }

    private static boolean isProState(@NonNull EntitlementState s) {
        return s == EntitlementState.ACTIVE_AUTO_RENEWING
                || s == EntitlementState.ACTIVE_CANCELING
                || s == EntitlementState.ACTIVE_LIFETIME;
    }

    @Nullable
    private static String optNullableString(@NonNull JSONObject obj, @NonNull String key) {
        if (!obj.has(key) || obj.isNull(key)) return null;
        String v = obj.optString(key, "");
        return v.isEmpty() ? null : v;
    }

    @NonNull
    private static EntitlementType parseEntitlementType(@Nullable String raw) {
        if (raw == null) return EntitlementType.NONE;
        try {
            return EntitlementType.valueOf(raw);
        } catch (IllegalArgumentException ignored) {
            return EntitlementType.NONE;
        }
    }

    @NonNull
    private static EntitlementState parseEntitlementState(@Nullable String raw) {
        if (raw == null) return EntitlementState.FREE;
        try {
            return EntitlementState.valueOf(raw);
        } catch (IllegalArgumentException ignored) {
            return EntitlementState.FREE;
        }
    }

    @NonNull
    private static byte[] readAllBytes(@NonNull File file) throws IOException {
        try (FileInputStream fis = new FileInputStream(file);
             ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = fis.read(buf)) != -1) {
                bos.write(buf, 0, n);
            }
            return bos.toByteArray();
        }
    }

    private static void logBillingError(int responseCode, @Nullable String debugMessage) {
        if (debugMessage != null && !debugMessage.isEmpty()) {
            Log.w(TAG, "Play Billing error code=" + responseCode + " debug=" + debugMessage);
        } else {
            Log.w(TAG, "Play Billing error code=" + responseCode);
        }
    }

    /** Resets mutable runtime state for deterministic unit tests. */
    void resetForTesting() {
        resetAckRetryBackoff();
        synchronized (lock) {
            state = EntitlementState.UNKNOWN;
            entitlementType = EntitlementType.NONE;
            activeProductId = null;
            activePurchaseToken = null;
            pendingPurchaseToken = null;
            scheduledDeferredTargetSku = null;
            scheduledDeferredForToken = null;
            scheduledDeferredAwaitingTokenAdoption = false;
            scheduledDeferredArmedAtEpochMs = 0L;
            hasPendingPlanChangeUpdate = false;
            pendingPlanChangeTargetSku = null;
            needsCancelRecurringSubPrompt = false;
            recurringSubSkuToCancel = null;
            activeRecurringSubToken = null;
            dismissedRecurringSubToken = null;
            billingUnavailable = false;
            subscriptionsSupported = true;
            verifiedFromPlay = false;
            verifiedAtEpochMs = 0L;
            lastObservedEpochMs = 0L;
            lastPersistedObservedEpochMs = 0L;
            pendingHighWaterPersist = false;
            verifiedAtElapsedRealtimeMs = 0L;
            verifiedBootCount = -1;
            expiryGraceUntilMs = 0L;
            pendingAckTokens.clear();
            inFlightAckTokens.clear();
            cachedOffers.clear();
            inFlightDeferredTargetSku = null;
            inFlightDeferredOldToken = null;
            inFlightDeferredArmedAtElapsedMs = 0L;
            lastSubsPurchases = null;
            lastInAppPurchases = null;
            catalogLoadState = CatalogLoadState.IDLE;
            catalogQueryGeneration = 0L;
            purchaseSyncGeneration = 0L;
            preloaded = false;
            preloadInFlight = false;
            pendingPreloadCallbacks.clear();
            inFlightConnection = false;
            pendingConnectionCallbacks.clear();
            entitlementGeneration = 0L;
            snapshotNotificationSeq = 0L;
            lastNotifiedSeq = -1L;
            lastResumeQueryElapsedMs = Long.MIN_VALUE;
            lastInAppMessageElapsedMs = Long.MIN_VALUE;
        }
        activeActivityRef = null;
        listeners.clear();
    }

    /** Default production clock backed by Android system clocks and {@code BOOT_COUNT}. */
    static final class SystemClockProvider implements ClockProvider {
        private final Context appCtx;
        private volatile Integer cachedBootCount;

        SystemClockProvider(@NonNull Context appCtx) {
            this.appCtx = appCtx;
        }

        @Override
        public long currentTimeMillis() {
            return System.currentTimeMillis();
        }

        @Override
        public long elapsedRealtimeMillis() {
            return SystemClock.elapsedRealtime();
        }

        @Override
        public int bootCount() {
            Integer cached = cachedBootCount;
            if (cached != null) {
                return cached;
            }
            int resolved;
            try {
                resolved = Settings.Global.getInt(
                        appCtx.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
            } catch (Throwable ignored) {
                resolved = -1;
            }
            cachedBootCount = resolved;
            return resolved;
        }
    }

    /** Native AndroidKeyStore AES-256-GCM cipher (zero external crypto dependencies). */
    public static final class AndroidKeyStoreBlobCipher implements BlobCipher {

        @NonNull
        private SecretKey getOrCreateKey() throws GeneralSecurityException, IOException {
            KeyStore ks = KeyStore.getInstance(KEYSTORE_PROVIDER);
            ks.load(null);
            if (ks.containsAlias(KEY_ALIAS)) {
                KeyStore.Entry entry = ks.getEntry(KEY_ALIAS, null);
                if (entry instanceof KeyStore.SecretKeyEntry) {
                    return ((KeyStore.SecretKeyEntry) entry).getSecretKey();
                }
            }
            KeyGenerator kg = KeyGenerator.getInstance(
                    KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER);
            KeyGenParameterSpec spec = new KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256)
                    .build();
            kg.init(spec);
            return kg.generateKey();
        }

        @NonNull
        @Override
        public byte[] encrypt(@NonNull byte[] plaintext)
                throws GeneralSecurityException, IOException {
            SecretKey key = getOrCreateKey();
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key);
            byte[] iv = cipher.getIV();
            if (iv == null || iv.length != GCM_IV_LENGTH_BYTES) {
                throw new GeneralSecurityException("Unexpected GCM IV length");
            }
            byte[] ciphertext = cipher.doFinal(plaintext);
            byte[] out = new byte[iv.length + ciphertext.length];
            System.arraycopy(iv, 0, out, 0, iv.length);
            System.arraycopy(ciphertext, 0, out, iv.length, ciphertext.length);
            return out;
        }

        @NonNull
        @Override
        public byte[] decrypt(@NonNull byte[] ciphertext)
                throws GeneralSecurityException, IOException {
            if (ciphertext.length <= GCM_IV_LENGTH_BYTES) {
                throw new IllegalArgumentException("Truncated ciphertext");
            }
            SecretKey key = getOrCreateKey();
            Cipher cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION);
            GCMParameterSpec spec = new GCMParameterSpec(
                    GCM_TAG_LENGTH_BITS, ciphertext, 0, GCM_IV_LENGTH_BYTES);
            cipher.init(Cipher.DECRYPT_MODE, key, spec);
            return cipher.doFinal(
                    ciphertext, GCM_IV_LENGTH_BYTES, ciphertext.length - GCM_IV_LENGTH_BYTES);
        }

        @Override
        public void resetKey() {
            try {
                KeyStore ks = KeyStore.getInstance(KEYSTORE_PROVIDER);
                ks.load(null);
                if (ks.containsAlias(KEY_ALIAS)) {
                    ks.deleteEntry(KEY_ALIAS);
                }
            } catch (Exception e) {
                Log.w(TAG, "Failed to reset AndroidKeyStore key alias.", e);
            }
        }
    }
}
