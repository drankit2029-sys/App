package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.lifecycle.Lifecycle;
import androidx.lifecycle.LifecycleOwner;
import androidx.lifecycle.LifecycleRegistry;
import androidx.test.core.app.ApplicationProvider;

import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowLooper;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.InvalidKeyException;
import java.security.ProviderException;
import java.security.UnrecoverableKeyException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import javax.crypto.AEADBadTagException;

/**
 * Unit tests for {@link ProEntitlementManager} and {@link ProSkuCatalog} using an
 * injectable fake {@link BillingGateway}, deterministic clock, and temp storage dir.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class ProEntitlementManagerTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private Context ctx;
    private Activity activity;
    private FakeBillingGateway gateway;
    private FakeClock clock;
    private FakeBlobCipher cipher;
    private File storageDir;
    private final Executor directExecutor = Runnable::run;

    @Before
    public void setUp() throws Exception {
        ctx = ApplicationProvider.getApplicationContext();
        AdMobManager.setTestOverrideAdsEnabled(true);
        AdMobManager.get(ctx).resetForTesting();
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        gateway = new FakeBillingGateway();
        clock = new FakeClock(1_700_000_000_000L, 100_000L, 5);
        cipher = new FakeBlobCipher();
        storageDir = tempFolder.newFolder("entitlement_cache");
    }

    @After
    public void tearDown() {
        AdMobManager.setTestOverrideAdsEnabled(null);
        AdMobManager.get(ctx).resetForTesting();
    }

    private ProEntitlementManager createManager() {
        return ProEntitlementManager.createForTesting(
                ctx, gateway, clock, storageDir, cipher, directExecutor, directExecutor);
    }

    private static BillingGateway.PurchaseSnapshot subPurchase(
            String sku, String token, boolean autoRenewing, boolean ack, boolean suspended,
            @Nullable BillingGateway.PendingUpdateSnapshot pendingUpdate) {
        return new BillingGateway.PurchaseSnapshot(
                BillingClient.ProductType.SUBS,
                Collections.singletonList(sku),
                token,
                "GPA.1234",
                1_700_000_000_000L,
                Purchase.PurchaseState.PURCHASED,
                autoRenewing,
                ack,
                suspended,
                pendingUpdate);
    }

    private static BillingGateway.PurchaseSnapshot pendingSubPurchase(String sku, String token) {
        return new BillingGateway.PurchaseSnapshot(
                BillingClient.ProductType.SUBS,
                Collections.singletonList(sku),
                token,
                null,
                1_700_000_000_000L,
                Purchase.PurchaseState.PENDING,
                true,
                false,
                false,
                null);
    }

    private static BillingGateway.PurchaseSnapshot lifetimePurchase(String token, boolean ack) {
        return new BillingGateway.PurchaseSnapshot(
                BillingClient.ProductType.INAPP,
                Collections.singletonList(ProSkuCatalog.SKU_LIFETIME),
                token,
                "GPA.LIFE",
                1_700_000_000_000L,
                Purchase.PurchaseState.PURCHASED,
                false,
                ack,
                false,
                null);
    }

    private static BillingGateway.PurchaseSnapshot pendingLifetimePurchase(String token) {
        return new BillingGateway.PurchaseSnapshot(
                BillingClient.ProductType.INAPP,
                Collections.singletonList(ProSkuCatalog.SKU_LIFETIME),
                token,
                null,
                1_700_000_000_000L,
                Purchase.PurchaseState.PENDING,
                false,
                false,
                false,
                null);
    }

    @Test
    public void activeAutoRenewingSubscriptionUnlocksProAndAcknowledges() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_1", true, false, false, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING, snap.state);
        assertEquals(ProEntitlementManager.EntitlementType.SUBS, snap.entitlementType);
        assertTrue(snap.isPro);
        assertEquals(ProSkuCatalog.SKU_ANNUAL, snap.activeProductId);
        assertTrue(gateway.acknowledgedTokens.contains("tok_ann_1"));
        assertTrue(AdMobManager.get(ctx).isProUnlocked());
    }

    @Test
    public void activeCancelingSubscriptionRemainsProUntilExpiry() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_cancel", false, true, false, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_CANCELING, snap.state);
        assertTrue(snap.isPro);
        assertEquals(ProSkuCatalog.SKU_MONTHLY, snap.activeProductId);
    }

    @Test
    public void suspendedSubscriptionRevokesProImmediately() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_susp", false, true, true, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.SUSPENDED, snap.state);
        assertFalse("Suspended subscription must immediately revoke Pro", snap.isPro);
        assertFalse(AdMobManager.get(ctx).isProUnlocked());
    }

    @Test
    public void pendingPurchaseDoesNotUnlockProAndCleansUpWhenAbandoned() {
        gateway.subsPurchases = Collections.singletonList(
                pendingSubPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_upi_pending"));

        ProEntitlementManager mgr = createManager();
        AtomicInteger didNotCompleteCount = new AtomicInteger(0);
        mgr.addListener(new ProEntitlementManager.EntitlementListener() {
            @Override
            public void onEntitlementChanged(
                    @NonNull ProEntitlementManager.EntitlementSnapshot snapshot) {}

            @Override
            public void onPendingPaymentDidNotComplete() {
                didNotCompleteCount.incrementAndGet();
            }
        });

        mgr.preloadAsync(ctx, activity, null);
        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.PENDING, snap.state);
        assertFalse("PENDING purchase must NOT unlock Pro", snap.isPro);
        assertEquals("tok_upi_pending", snap.pendingPurchaseToken);
        assertEquals(0, didNotCompleteCount.get());

        // Subsequent OK queryPurchasesAsync where pending token is absent -> clean up & notify once.
        gateway.subsPurchases = Collections.emptyList();
        mgr.refreshPurchasesFromPlay(null);

        ProEntitlementManager.EntitlementSnapshot after = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.FREE, after.state);
        assertNull(after.pendingPurchaseToken);
        assertEquals("Abandoned pending token must emit one-time notice",
                1, didNotCompleteCount.get());

        // Another OK query should not re-emit the one-time notice.
        mgr.refreshPurchasesFromPlay(null);
        assertEquals(1, didNotCompleteCount.get());
    }

    @Test
    public void freeStateWhenNoPurchasesReturned() {
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.FREE, snap.state);
        assertFalse(snap.isPro);
        assertFalse(AdMobManager.get(ctx).isProUnlocked());
    }

    @Test
    public void subsOfflineCacheEnforcesSevenDayGraceAndClockRollbackDefense() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_sub_cache", true, true, false, null));
        ProEntitlementManager first = createManager();
        first.preloadAsync(ctx, activity, null);
        assertTrue(first.isPro());

        // Offline restart within 7-day grace -> remains Pro from encrypted cache.
        gateway.failConnection = true;
        clock.epochMs += 3L * 24L * 3600_000L;
        clock.elapsedMs += 3L * 24L * 3600_000L;
        ProEntitlementManager withinGrace = createManager();
        withinGrace.preloadAsync(ctx, activity, null);
        assertTrue("SUBS cache must stay valid within 7 days offline", withinGrace.isPro());

        // Wall-clock rollback > 60s -> invalidated immediately.
        clock.epochMs = 1_700_000_000_000L - 120_000L;
        ProEntitlementManager rolledBack = createManager();
        rolledBack.preloadAsync(ctx, activity, null);
        assertFalse("SUBS cache must invalidate on wall-clock rollback", rolledBack.isPro());

        // Re-seed fresh online SUBS cache before testing same-boot elapsed expiration.
        gateway.failConnection = false;
        clock.bootCount = 5;
        clock.epochMs = 1_700_000_000_000L;
        clock.elapsedMs = 100_000L;
        ProEntitlementManager reseededForElapsed = createManager();
        reseededForElapsed.preloadAsync(ctx, activity, null);
        assertTrue("Re-seeded SUBS cache must be Pro", reseededForElapsed.isPro());

        // Same boot elapsed > 7 days -> invalidated even if wall clock is still inside 7 days.
        gateway.failConnection = true;
        clock.epochMs = 1_700_000_000_000L + 2L * 24L * 3600_000L;
        clock.elapsedMs = 100_000L + ProEntitlementManager.OFFLINE_GRACE_MS + 10_000L;
        ProEntitlementManager elapsedExpired = createManager();
        elapsedExpired.preloadAsync(ctx, activity, null);
        assertFalse("SUBS cache must invalidate when same-boot elapsed > 7d",
                elapsedExpired.isPro());

        // Re-seed fresh online SUBS cache before testing rebooted wall-clock grace expiration.
        gateway.failConnection = false;
        clock.bootCount = 5;
        clock.epochMs = 1_700_000_000_000L;
        clock.elapsedMs = 100_000L;
        ProEntitlementManager reseededForGrace = createManager();
        reseededForGrace.preloadAsync(ctx, activity, null);
        assertTrue("Re-seeded SUBS cache must be Pro", reseededForGrace.isPro());

        // Rebooted (different bootCount) but wall clock > 7 days -> invalidated.
        gateway.failConnection = true;
        clock.bootCount = 6;
        clock.elapsedMs = 5_000L;
        clock.epochMs = 1_700_000_000_000L + ProEntitlementManager.OFFLINE_GRACE_MS + 10_000L;
        ProEntitlementManager graceExpired = createManager();
        graceExpired.preloadAsync(ctx, activity, null);
        assertFalse("SUBS cache must invalidate after 7-day grace", graceExpired.isPro());
    }

    @Test
    public void lifetimeOfflineCacheRemainsValidIndefinitelyAndResistsClockRollback() {
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_life_1", true));
        ProEntitlementManager first = createManager();
        first.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                first.getSnapshot().state);
        assertTrue(first.isPro());

        // 365 days later offline -> STILL valid.
        gateway.failConnection = true;
        clock.epochMs += 365L * 24L * 3600_000L;
        clock.elapsedMs += 365L * 24L * 3600_000L;
        ProEntitlementManager oneYearLater = createManager();
        oneYearLater.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                oneYearLater.getSnapshot().state);
        assertTrue("LIFETIME cache must remain valid indefinitely offline",
                oneYearLater.isPro());

        // Wall-clock rollback -> STILL valid for LIFETIME.
        clock.epochMs = 1_600_000_000_000L;
        ProEntitlementManager rolledBack = createManager();
        rolledBack.preloadAsync(ctx, activity, null);
        assertTrue("LIFETIME cache must be exempt from clock-rollback invalidation",
                rolledBack.isPro());
    }

    @Test
    public void deferredDowngradeAcknowledgesPersistsAndAutoClears() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_old", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        // Launch Annual -> Monthly switch: must use DEFERRED + oldProductId + oldPurchaseToken.
        BillingGateway.GatewayResult launchRes =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_MONTHLY);
        assertTrue(launchRes.isOk());
        assertEquals(BillingGateway.ReplacementPlanMode.DEFERRED, gateway.lastReplacementMode);
        assertEquals(ProSkuCatalog.SKU_ANNUAL, gateway.lastOldProductId);
        assertEquals("tok_ann_old", gateway.lastOldPurchaseToken);
        assertTrue("App Open ad must be suppressed before launchBillingFlow",
                AdMobManager.get(ctx).isSuppressNextAppOpenForTesting());

        // Play Billing returns OK with NEW purchaseToken still reporting old Annual SKU.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(
                        subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_new",
                                true, false, false, null)));

        ProEntitlementManager.EntitlementSnapshot afterSwitch = mgr.getSnapshot();
        assertTrue("Committed DEFERRED downgrade token must be acknowledged immediately",
                gateway.acknowledgedTokens.contains("tok_ann_new"));
        assertEquals(ProSkuCatalog.SKU_MONTHLY, afterSwitch.scheduledDeferredTargetSku);
        assertEquals("tok_ann_new", afterSwitch.scheduledDeferredForToken);

        // Survives offline restart from encrypted cache.
        gateway.failConnection = true;
        ProEntitlementManager restarted = createManager();
        restarted.preloadAsync(ctx, activity, null);
        assertEquals(ProSkuCatalog.SKU_MONTHLY,
                restarted.getSnapshot().scheduledDeferredTargetSku);
        assertEquals("tok_ann_new",
                restarted.getSnapshot().scheduledDeferredForToken);

        // Auto-clears once Play Billing reports the new Monthly SKU.
        gateway.failConnection = false;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_ann_new", true, true, false, null));
        restarted.refreshPurchasesFromPlay(null);
        assertNull("scheduledDeferredTargetSku must auto-clear once SKU switches",
                restarted.getSnapshot().scheduledDeferredTargetSku);
        assertNull(restarted.getSnapshot().scheduledDeferredForToken);
    }

    @Test
    public void pendingPurchaseUpdateSurfacesFlagWithoutPrematureAcknowledgement() {
        BillingGateway.PendingUpdateSnapshot pendingUpdate =
                new BillingGateway.PendingUpdateSnapshot(
                        Collections.singletonList(ProSkuCatalog.SKU_ANNUAL),
                        "tok_uncommitted_upgrade");
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_ack",
                        true, true, false, pendingUpdate));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertTrue(snap.isPro);
        assertTrue(snap.hasPendingPlanChangeUpdate);
        assertEquals(ProSkuCatalog.SKU_ANNUAL, snap.pendingPlanChangeTargetSku);
        assertFalse("Uncommitted pendingPurchaseUpdate token must NEVER be acknowledged",
                gateway.acknowledgedTokens.contains("tok_uncommitted_upgrade"));
    }

    @Test
    public void userCanceledIsSilentNoOpAndItemAlreadyOwnedTriggersSync() {
        ProEntitlementManager mgr = createManager();
        AtomicInteger errorCount = new AtomicInteger(0);
        mgr.addListener(new ProEntitlementManager.EntitlementListener() {
            @Override
            public void onEntitlementChanged(
                    @NonNull ProEntitlementManager.EntitlementSnapshot snapshot) {}

            @Override
            public void onBillingError(int responseCode) {
                errorCount.incrementAndGet();
            }
        });
        mgr.preloadAsync(ctx, activity, null);
        int queriesBefore = gateway.queryPurchasesCallCount;

        // USER_CANCELED -> silent no-op.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.of(
                        BillingClient.BillingResponseCode.USER_CANCELED, "canceled"),
                Collections.emptyList());
        assertEquals(0, errorCount.get());
        assertEquals(queriesBefore, gateway.queryPurchasesCallCount);

        // ITEM_ALREADY_OWNED -> immediate queryPurchasesAsync sync.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_owned", true, true, false, null));
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.of(
                        BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED, "owned"),
                Collections.emptyList());
        assertEquals(0, errorCount.get());
        assertTrue(gateway.queryPurchasesCallCount > queriesBefore);
        assertTrue(mgr.isPro());
    }

    @Test
    public void lifetimePurchasedWhileSubscriptionActiveSetsDoubleBillWarning() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_active", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                mgr.getSnapshot().state);

        // User purchases Lifetime while monthly sub is active.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(lifetimePurchase("tok_life_new", false)));

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME, snap.state);
        assertTrue(snap.isPro);
        assertTrue("Must warn user to cancel recurring subscription",
                snap.needsCancelRecurringSubPrompt);
        assertEquals(ProSkuCatalog.SKU_MONTHLY, snap.recurringSubSkuToCancel);

        // Subscription purchase CTA must be blocked while Lifetime is active.
        BillingGateway.GatewayResult blocked =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_ANNUAL);
        assertEquals(BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED, blocked.responseCode);

        mgr.acknowledgeCancelRecurringSubPrompt();
        assertFalse(mgr.getSnapshot().needsCancelRecurringSubPrompt);

        // B-01: Subsequent refresh seeing the same recurring sub token must NOT re-arm prompt.
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_life_new", true));
        mgr.refreshPurchasesFromPlay(null);
        ProEntitlementManager.EntitlementSnapshot afterRefresh = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME, afterRefresh.state);
        assertFalse("Dismissed double-bill prompt must stay dismissed for the same sub token",
                afterRefresh.needsCancelRecurringSubPrompt);
    }

    @Test
    public void corruptedKeystoreBlobIsWipedAndRequeriedCleanly() throws Exception {
        File corrupted = new File(storageDir, ProEntitlementManager.CACHE_FILE_NAME);
        try (FileOutputStream fos = new FileOutputStream(corrupted)) {
            fos.write("NOT_VALID_CIPHERTEXT".getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(corrupted.exists());

        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_recovered", true));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        // Corrupted file was wiped and overwritten with recovered valid Play Billing state.
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                mgr.getSnapshot().state);
        assertTrue(mgr.isPro());
    }

    @Test
    public void syncNonOkLaunchBillingFlowClearsAppOpenSuppression() {
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        gateway.launchResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_DISCONNECTED, "disconnected");

        BillingGateway.GatewayResult res =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_MONTHLY);
        assertFalse(res.isOk());
        assertFalse("clearSuppressNextAppOpen must run when launchBillingFlow fails synchronously",
                AdMobManager.get(ctx).isSuppressNextAppOpenForTesting());
    }

    @Test
    public void proSkuCatalogBuildsValidManageSubscriptionUrls() {
        assertEquals(
                "https://play.google.com/store/account/subscriptions?sku=takeone_pro_annual&package=com.takeone.studio",
                ProSkuCatalog.buildManageSubscriptionUrl(ProSkuCatalog.SKU_ANNUAL));
        assertEquals(
                "https://play.google.com/store/account/subscriptions?sku=takeone_pro_monthly&package=com.takeone.studio",
                ProSkuCatalog.buildManageSubscriptionUrl(ProSkuCatalog.SKU_MONTHLY));
        assertEquals(
                "https://play.google.com/store/account/subscriptions?package=com.takeone.studio",
                ProSkuCatalog.buildManageSubscriptionUrl(ProSkuCatalog.SKU_LIFETIME));
    }


    @Test
    public void cachedLifetimeAndSubsSurvivePartialQueryFailure() {
        // 1. Cached ACTIVE_LIFETIME survives SUBS=OK([]) + INAPP=SERVICE_UNAVAILABLE.
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_life_cached", true));
        ProEntitlementManager firstLife = createManager();
        firstLife.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                firstLife.getSnapshot().state);

        gateway.subsPurchases = Collections.emptyList();
        gateway.inAppPurchases = Collections.emptyList();
        gateway.inAppQueryResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "inapp down");

        ProEntitlementManager restartedLife = createManager();
        restartedLife.preloadAsync(ctx, activity, null);
        assertEquals("Cached ACTIVE_LIFETIME must survive INAPP query failure",
                ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                restartedLife.getSnapshot().state);
        assertTrue(restartedLife.isPro());

        // Verify encrypted cache was NOT overwritten with FREE.
        gateway.failConnection = true;
        ProEntitlementManager offlineCheckLife = createManager();
        offlineCheckLife.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                offlineCheckLife.getSnapshot().state);

        // 2. Vice versa: Cached SUBS survives INAPP=OK([]) + SUBS=SERVICE_UNAVAILABLE.
        gateway.failConnection = false;
        gateway.inAppQueryResultOverride = null;
        gateway.subsQueryResultOverride = null;
        gateway.inAppPurchases = Collections.emptyList();
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_sub_cached", true, true, false, null));
        ProEntitlementManager firstSub = createManager();
        firstSub.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                firstSub.getSnapshot().state);

        gateway.subsPurchases = Collections.emptyList();
        gateway.subsQueryResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "subs down");

        ProEntitlementManager restartedSub = createManager();
        restartedSub.preloadAsync(ctx, activity, null);
        assertEquals("Cached SUBS must survive SUBS query failure",
                ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                restartedSub.getSnapshot().state);
        assertTrue(restartedSub.isPro());

        // Verify encrypted cache was NOT overwritten with FREE.
        gateway.failConnection = true;
        ProEntitlementManager offlineCheckSub = createManager();
        offlineCheckSub.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                offlineCheckSub.getSnapshot().state);
    }

    @Test
    public void preloadAsyncSecondCallPreservesLivePlayVerification() {
        // Test with ACTIVE_AUTO_RENEWING.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_live_sub", true, true, false, null));
        ProEntitlementManager subMgr = createManager();
        subMgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                subMgr.getSnapshot().state);
        assertTrue(subMgr.getSnapshot().verifiedFromPlay);

        // Delete disk cache to verify a second preloadAsync does not clobber live state.
        File cacheFile = new File(storageDir, ProEntitlementManager.CACHE_FILE_NAME);
        if (cacheFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cacheFile.delete();
        }
        final ProEntitlementManager.EntitlementSnapshot[] cbSnap = {null};
        subMgr.preloadAsync(ctx, activity, snap -> cbSnap[0] = snap);
        assertNotNull(cbSnap[0]);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING, cbSnap[0].state);
        assertTrue(cbSnap[0].verifiedFromPlay);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                subMgr.getSnapshot().state);

        // Test with ACTIVE_LIFETIME.
        gateway.subsPurchases = Collections.emptyList();
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_live_life", true));
        ProEntitlementManager lifeMgr = createManager();
        lifeMgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                lifeMgr.getSnapshot().state);
        assertTrue(lifeMgr.getSnapshot().verifiedFromPlay);

        if (cacheFile.exists()) {
            //noinspection ResultOfMethodCallIgnored
            cacheFile.delete();
        }
        cbSnap[0] = null;
        lifeMgr.preloadAsync(ctx, activity, snap -> cbSnap[0] = snap);
        assertNotNull(cbSnap[0]);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME, cbSnap[0].state);
        assertTrue(cbSnap[0].verifiedFromPlay);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                lifeMgr.getSnapshot().state);
    }

    @Test
    public void providerExceptionOnDecryptRecoversWithoutWedgingAdMobOrPreload() throws Exception {
        File existing = new File(storageDir, ProEntitlementManager.CACHE_FILE_NAME);
        try (FileOutputStream fos = new FileOutputStream(existing)) {
            fos.write("KEYSTORE_BLOB".getBytes(StandardCharsets.UTF_8));
        }
        cipher.throwProviderExceptionOnDecrypt = true;
        gateway.failConnection = true;

        AdMobManager.get(ctx).setEntitlementResolvedForTesting(false);
        final ProEntitlementManager.EntitlementSnapshot[] preloadSnap = {null};
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, snap -> preloadSnap[0] = snap);

        assertNotNull("preloadAsync callback must still fire after ProviderException",
                preloadSnap[0]);
        assertEquals(ProEntitlementManager.EntitlementState.FREE, preloadSnap[0].state);
        assertTrue("AdMobManager entitlement must be resolved even after ProviderException",
                AdMobManager.get(ctx).isEntitlementResolved());
        assertTrue("Transient ProviderException must preserve cache file for later recovery", existing.exists());
        assertEquals("Transient ProviderException must not reset Keystore key", 0, cipher.resetKeyCalls);
    }

    @Test
    public void canceledSubscriptionWithLifetimeDoesNotTriggerDoubleBillPrompt() {
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_life_only", true));
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_canceled",
                        false, true, false, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME, snap.state);
        assertFalse("Already-canceled subscription must not trigger double-bill prompt",
                snap.needsCancelRecurringSubPrompt);
    }

    @Test
    public void catalogLoadStateTracksLoadedAndFailedTransitions() {
        ProEntitlementManager mgr = createManager();
        assertEquals(ProEntitlementManager.CatalogLoadState.IDLE,
                mgr.getSnapshot().catalogLoadState);

        mgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.CatalogLoadState.LOADED,
                mgr.getSnapshot().catalogLoadState);

        gateway.failConnection = true;
        gateway.ready = false;
        ProEntitlementManager offlineMgr = createManager();
        offlineMgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.CatalogLoadState.FAILED,
                offlineMgr.getSnapshot().catalogLoadState);
    }

    @Test
    public void failedAcknowledgePersistsPendingAckTokenAndRetriesOnActivityResumed() {
        gateway.failAcknowledge = true;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ack_retry", true, false, false, null));

        ProEntitlementManager first = createManager();
        first.preloadAsync(ctx, activity, null);
        assertTrue(first.isPro());
        assertFalse("Failed acknowledge must not record token as acknowledged",
                gateway.acknowledgedTokens.contains("tok_ack_retry"));

        // Restart offline to confirm pendingAckTokens survived encrypted persistence.
        gateway.failConnection = true;
        gateway.ready = false;
        ProEntitlementManager restarted = createManager();
        restarted.preloadAsync(ctx, activity, null);
        assertTrue(restarted.isPro());

        // Reconnect and allow acknowledge to succeed on subsequent onActivityResumed().
        gateway.failConnection = false;
        gateway.ready = true;
        gateway.failAcknowledge = false;
        restarted.onActivityResumed(activity);
        assertTrue("Pending ack token must be retried and acknowledged on resume",
                gateway.acknowledgedTokens.contains("tok_ack_retry"));

        // Subsequent resume after ack succeeded must not re-acknowledge the same token.
        int ackCountAfterFirstSuccess = gateway.acknowledgedTokens.size();
        clock.elapsedMs += ProEntitlementManager.RESUME_QUERY_THROTTLE_MS + 1_000L;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ack_retry", true, true, false, null));
        restarted.onActivityResumed(activity);
        assertEquals("Cleared pendingAckTokens must not be re-acknowledged",
                ackCountAfterFirstSuccess, gateway.acknowledgedTokens.size());
    }

    @Test
    public void onActivityResumedEnforces60sQueryThrottleAnd24hInAppMessageThrottle() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_throttle", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        int queriesAfterPreload = gateway.queryPurchasesCallCount;
        // Immediate resume within 60s -> purchase query throttled, but first 24h in-app msg fires.
        clock.elapsedMs += 10_000L;
        mgr.onActivityResumed(activity);
        assertEquals("Resume query must be throttled within 60s",
                queriesAfterPreload, gateway.queryPurchasesCallCount);
        assertEquals("First eligible resume must invoke transactional in-app messages",
                1, gateway.inAppMessageCallCount);

        // Resume again at +65s (past 60s query throttle, still within 24h in-app message throttle).
        clock.elapsedMs += ProEntitlementManager.RESUME_QUERY_THROTTLE_MS + 5_000L;
        clock.epochMs += 65_000L;
        mgr.onActivityResumed(activity);
        assertTrue("Resume query must run once 60s throttle expires",
                gateway.queryPurchasesCallCount > queriesAfterPreload);
        assertEquals("Transactional in-app messages must be throttled within 24h",
                1, gateway.inAppMessageCallCount);

        // Advance to just before 24h to reset the 60s resume query throttle while keeping
        // the 24h monotonic in-app message throttle active.
        long stepBefore24h = ProEntitlementManager.IN_APP_MESSAGE_THROTTLE_MS - 75_000L;
        clock.elapsedMs += stepBefore24h;
        clock.epochMs += stepBefore24h;
        mgr.onActivityResumed(activity);
        assertEquals("Transactional in-app messages must remain throttled just before 24h",
                1, gateway.inAppMessageCallCount);

        // Advance +15s (past 24h monotonic in-app message throttle, but within 60s resume query throttle)
        // and simulate Play reporting subscription status updated -> refresh comes from in-app msg.
        int queriesBefore24h = gateway.queryPurchasesCallCount;
        clock.elapsedMs += 15_000L;
        clock.epochMs += 15_000L;
        gateway.inAppMessageStatusUpdated = true;
        mgr.onActivityResumed(activity);
        assertEquals("Transactional in-app messages must fire again after 24h",
                2, gateway.inAppMessageCallCount);
        assertTrue("SUBSCRIPTION_STATUS_UPDATED must trigger immediate purchase refresh",
                gateway.queryPurchasesCallCount > queriesBefore24h);
    }

    @Test
    public void midSessionRefundOrRevocationDemotesToFreeAndReenablesAds() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_revoked", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                mgr.getSnapshot().state);
        assertTrue(mgr.isPro());
        assertTrue(AdMobManager.get(ctx).isProUnlocked());

        // Authoritative OK query returns empty lists (refunded / revoked mid-session).
        gateway.subsPurchases = Collections.emptyList();
        gateway.inAppPurchases = Collections.emptyList();
        mgr.refreshPurchasesFromPlay(null);

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.FREE, snap.state);
        assertFalse(snap.isPro);
        assertFalse("AdMobManager must immediately clear proUnlocked on revocation",
                AdMobManager.get(ctx).isProUnlocked());
    }

    @Test
    public void restorePurchasesInvokesSuccessAndErrorCallbacksWithNumericResponseCode() {
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_restore_ok", true));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        final boolean[] restoredOut = {false};
        final int[] codeOut = {-999};
        mgr.restorePurchases((restoredPro, snapshot, errorResponseCode) -> {
            restoredOut[0] = restoredPro;
            codeOut[0] = errorResponseCode;
        });
        assertTrue(restoredOut[0]);
        assertEquals(BillingClient.BillingResponseCode.OK, codeOut[0]);

        // Simulate Play Billing network/service error during restore.
        gateway.subsQueryResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "internal debug text");
        codeOut[0] = -999;
        mgr.restorePurchases((restoredPro, snapshot, errorResponseCode) -> {
            codeOut[0] = errorResponseCode;
        });
        assertEquals(BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, codeOut[0]);
    }

    @Test
    public void monthlyToAnnualUpgradeUsesWithTimeProrationAndCatalogSelectsBestOffers()
            throws Exception {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_up", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        BillingGateway.GatewayResult upgradeRes =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_ANNUAL);
        assertTrue(upgradeRes.isOk());
        assertEquals(BillingGateway.ReplacementPlanMode.WITH_TIME_PRORATION,
                gateway.lastReplacementMode);
        assertEquals(ProSkuCatalog.SKU_MONTHLY, gateway.lastOldProductId);
        assertEquals("tok_mon_up", gateway.lastOldPurchaseToken);

        // Play Billing delivers the replacement Annual PURCHASED token via onPurchasesUpdated().
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(
                        subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_up",
                                true, false, false, null)));
        ProEntitlementManager.EntitlementSnapshot upgradedSnap = mgr.getSnapshot();
        assertEquals(ProSkuCatalog.SKU_ANNUAL, upgradedSnap.activeProductId);
        assertEquals("tok_ann_up", upgradedSnap.activePurchaseToken);

        // Verify ProSkuCatalog.selectBestSubscriptionOffer() prefers free trial > intro > base
        // on Annual, and prefers base plan on Monthly.
        Constructor<ProductDetails> ctor = ProductDetails.class.getDeclaredConstructor(String.class);
        ctor.setAccessible(true);

        String annualJson = "{"
                + "\"productId\":\"takeone_pro_annual\","
                + "\"type\":\"subs\","
                + "\"title\":\"TakeOne Pro Annual\","
                + "\"name\":\"TakeOne Pro Annual\","
                + "\"description\":\"Annual\","
                + "\"subscriptionOfferDetails\":["
                + "  {\"basePlanId\":\"annual-base\",\"offerIdToken\":\"tok_base\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"$29.99\",\"priceAmountMicros\":29990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1Y\","
                + "      \"billingCycleCount\":0,\"recurrenceMode\":1}]},"
                + "  {\"basePlanId\":\"annual-base\",\"offerId\":\"intro-offer\",\"offerIdToken\":\"tok_intro\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"$14.99\",\"priceAmountMicros\":14990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1Y\","
                + "      \"billingCycleCount\":1,\"recurrenceMode\":2},"
                + "     {\"formattedPrice\":\"$29.99\",\"priceAmountMicros\":29990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1Y\","
                + "      \"billingCycleCount\":0,\"recurrenceMode\":1}]},"
                + "  {\"basePlanId\":\"annual-base\",\"offerId\":\"free-trial\",\"offerIdToken\":\"tok_trial\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"Free\",\"priceAmountMicros\":0,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P7D\","
                + "      \"billingCycleCount\":1,\"recurrenceMode\":2},"
                + "     {\"formattedPrice\":\"$29.99\",\"priceAmountMicros\":29990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1Y\","
                + "      \"billingCycleCount\":0,\"recurrenceMode\":1}]}"
                + "]}";
        ProductDetails annualDetails = ctor.newInstance(annualJson);
        ProductDetails.SubscriptionOfferDetails bestAnnual =
                ProSkuCatalog.selectBestSubscriptionOffer(annualDetails);
        assertNotNull(bestAnnual);
        assertEquals("tok_trial", bestAnnual.getOfferToken());

        String monthlyJson = "{"
                + "\"productId\":\"takeone_pro_monthly\","
                + "\"type\":\"subs\","
                + "\"title\":\"TakeOne Pro Monthly\","
                + "\"name\":\"TakeOne Pro Monthly\","
                + "\"description\":\"Monthly\","
                + "\"subscriptionOfferDetails\":["
                + "  {\"basePlanId\":\"monthly-base\",\"offerId\":\"promo\",\"offerIdToken\":\"tok_promo\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"Free\",\"priceAmountMicros\":0,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P7D\","
                + "      \"billingCycleCount\":1,\"recurrenceMode\":2}]},"
                + "  {\"basePlanId\":\"monthly-base\",\"offerIdToken\":\"tok_mon_base\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"$4.99\",\"priceAmountMicros\":4990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1M\","
                + "      \"billingCycleCount\":0,\"recurrenceMode\":1}]}"
                + "]}";
        ProductDetails monthlyDetails = ctor.newInstance(monthlyJson);
        ProductDetails.SubscriptionOfferDetails bestMonthly =
                ProSkuCatalog.selectBestSubscriptionOffer(monthlyDetails);
        assertNotNull(bestMonthly);
        assertEquals("tok_mon_base", bestMonthly.getOfferToken());

        String lifetimeJson = "{"
                + "\"productId\":\"takeone_pro_lifetime\","
                + "\"type\":\"inapp\","
                + "\"title\":\"TakeOne Pro Lifetime\","
                + "\"name\":\"TakeOne Pro Lifetime\","
                + "\"description\":\"Lifetime\","
                + "\"oneTimePurchaseOfferDetailsList\":["
                + "  {\"formattedPrice\":\"$59.99\",\"priceAmountMicros\":59990000,"
                + "   \"priceCurrencyCode\":\"USD\",\"offerIdToken\":\"\"},"
                + "  {\"formattedPrice\":\"$59.99\",\"priceAmountMicros\":59990000,"
                + "   \"priceCurrencyCode\":\"USD\",\"offerIdToken\":\"tok_life_best\"}"
                + "]}";
        ProductDetails lifetimeDetails = ctor.newInstance(lifetimeJson);
        ProductDetails.OneTimePurchaseOfferDetails bestLifetime =
                ProSkuCatalog.selectBestOneTimeOffer(lifetimeDetails);
        assertNotNull(bestLifetime);
        assertEquals("tok_life_best", bestLifetime.getOfferToken());
    }

    @Test
    public void preloadAsyncRacingWithLivePurchaseNeverOverwritesLiveEntitlement()
            throws Exception {
        // Seed a stale FREE cache on disk so preloadAsync executes cipher.decrypt().
        gateway.subsPurchases = Collections.emptyList();
        gateway.inAppPurchases = Collections.emptyList();
        ProEntitlementManager seeder = createManager();
        seeder.preloadAsync(ctx, activity, null);
        assertFalse(seeder.isPro());

        CountDownLatch decryptEntered = new CountDownLatch(1);
        CountDownLatch allowDecryptFinish = new CountDownLatch(1);
        CountDownLatch preloadFinished = new CountDownLatch(1);
        cipher.onDecryptStartLatch = decryptEntered;
        cipher.allowDecryptFinishLatch = allowDecryptFinish;

        // Prevent connectAndSyncPlay() after preload from querying empty fake purchases.
        gateway.failConnection = true;

        ExecutorService bgExecutor = Executors.newSingleThreadExecutor();
        try {
            ProEntitlementManager mgr = ProEntitlementManager.createForTesting(
                    ctx, gateway, clock, storageDir, cipher, bgExecutor, directExecutor);
            mgr.preloadAsync(ctx, activity, snap -> preloadFinished.countDown());

            assertTrue("Expected preloadAsync to enter decrypt on background thread",
                    decryptEntered.await(5, TimeUnit.SECONDS));

            // Deliver a live Lifetime purchase while preloadAsync is paused mid-decrypt.
            gateway.emitPurchasesUpdated(
                    BillingGateway.GatewayResult.ok(),
                    Collections.singletonList(lifetimePurchase("tok_live_race", true)));
            assertTrue(mgr.isPro());
            assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                    mgr.getSnapshot().state);

            // Allow stale FREE cache load to complete; it must not clobber verified live state.
            allowDecryptFinish.countDown();
            assertTrue("Expected preloadAsync callback to complete",
                    preloadFinished.await(5, TimeUnit.SECONDS));

            ProEntitlementManager.EntitlementSnapshot finalSnap = mgr.getSnapshot();
            assertTrue(finalSnap.isPro);
            assertTrue(finalSnap.verifiedFromPlay);
            assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME, finalSnap.state);
            assertEquals("tok_live_race", finalSnap.activePurchaseToken);
        } finally {
            allowDecryptFinish.countDown();
            cipher.onDecryptStartLatch = null;
            cipher.allowDecryptFinishLatch = null;
            bgExecutor.shutdownNow();
            bgExecutor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    public void onActivityResumedBypassesThrottleWhenPendingAcksExistAndGatewayNotReady() {
        gateway.failAcknowledge = true;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_unack_resume", true, false, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertTrue(mgr.isPro());
        assertFalse(gateway.acknowledgedTokens.contains("tok_unack_resume"));

        // Disconnect gateway and allow subsequent acknowledgment to succeed.
        gateway.ready = false;
        gateway.failAcknowledge = false;
        int queriesBeforeResume = gateway.queryPurchasesCallCount;

        // Advance only 10s (well within 60s RESUME_QUERY_THROTTLE_MS).
        clock.elapsedMs += 10_000L;
        mgr.onActivityResumed(activity);

        assertTrue("Expected gateway reconnection to flush pending acks", gateway.isReady());
        assertTrue("Expected purchase sync to run bypassing 60s throttle",
                gateway.queryPurchasesCallCount > queriesBeforeResume);
        assertTrue("Expected persisted unacknowledged token to be acknowledged",
                gateway.acknowledgedTokens.contains("tok_unack_resume"));
    }

    @Test
    public void proSkuCatalogAndBillingGatewayHelpersReturnExpectedValues() {
        assertTrue(ProSkuCatalog.isSubscriptionSku(ProSkuCatalog.SKU_MONTHLY));
        assertTrue(ProSkuCatalog.isSubscriptionSku(ProSkuCatalog.SKU_ANNUAL));
        assertFalse(ProSkuCatalog.isSubscriptionSku(ProSkuCatalog.SKU_LIFETIME));
        assertFalse(ProSkuCatalog.isSubscriptionSku("unknown_sku"));
        assertFalse(ProSkuCatalog.isSubscriptionSku(null));

        assertTrue(ProSkuCatalog.isLifetimeSku(ProSkuCatalog.SKU_LIFETIME));
        assertFalse(ProSkuCatalog.isLifetimeSku(ProSkuCatalog.SKU_ANNUAL));
        assertTrue(ProSkuCatalog.isKnownProSku(ProSkuCatalog.SKU_MONTHLY));
        assertTrue(ProSkuCatalog.isKnownProSku(ProSkuCatalog.SKU_ANNUAL));
        assertTrue(ProSkuCatalog.isKnownProSku(ProSkuCatalog.SKU_LIFETIME));
        assertFalse(ProSkuCatalog.isKnownProSku("other_sku"));

        assertEquals(ProSkuCatalog.BASE_PLAN_MONTHLY,
                ProSkuCatalog.expectedBasePlanId(ProSkuCatalog.SKU_MONTHLY));
        assertEquals(ProSkuCatalog.BASE_PLAN_ANNUAL,
                ProSkuCatalog.expectedBasePlanId(ProSkuCatalog.SKU_ANNUAL));
        assertNull(ProSkuCatalog.expectedBasePlanId(ProSkuCatalog.SKU_LIFETIME));

        assertEquals(
                "https://play.google.com/store/account/subscriptions?sku=takeone_pro_annual&package=com.takeone.studio",
                ProSkuCatalog.buildManageSubscriptionUrl(ProSkuCatalog.SKU_ANNUAL));
        assertEquals(
                "https://play.google.com/store/account/subscriptions?package=com.takeone.studio",
                ProSkuCatalog.buildManageSubscriptionUrl(ProSkuCatalog.SKU_LIFETIME));
        assertEquals(
                "https://play.google.com/store/account/subscriptions?package=com.takeone.studio",
                ProSkuCatalog.buildManageSubscriptionUrl(null));

        BillingGateway.GatewayResult okRes = BillingGateway.GatewayResult.ok();
        assertTrue(okRes.isOk());
        assertEquals("", okRes.debugMessage);

        BillingGateway.GatewayResult errRes = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.NETWORK_ERROR, null);
        assertFalse(errRes.isOk());
        assertEquals("", errRes.debugMessage);

        BillingGateway.PendingUpdateSnapshot pending = new BillingGateway.PendingUpdateSnapshot(
                Collections.singletonList(ProSkuCatalog.SKU_MONTHLY), "tok_pending_upd");
        assertEquals(Collections.singletonList(ProSkuCatalog.SKU_MONTHLY), pending.products);
        assertEquals("tok_pending_upd", pending.purchaseToken);

        BillingGateway.PurchaseSnapshot mixedSnap = new BillingGateway.PurchaseSnapshot(
                BillingClient.ProductType.SUBS,
                Arrays.asList("unrelated_sku", ProSkuCatalog.SKU_ANNUAL),
                "tok_mixed", "GPA.MIX", 1_700_000_000_000L,
                Purchase.PurchaseState.PURCHASED, true, true, false, pending);
        assertEquals(ProSkuCatalog.SKU_ANNUAL, mixedSnap.primaryProProductId());

        BillingGateway.PurchaseSnapshot emptySnap = new BillingGateway.PurchaseSnapshot(
                BillingClient.ProductType.SUBS,
                Collections.emptyList(),
                "tok_empty", null, 0L,
                Purchase.PurchaseState.PURCHASED, false, false, false, null);
        assertNull(emptySnap.primaryProProductId());

        BillingGateway.ProductOfferInfo introOffer = new BillingGateway.ProductOfferInfo(
                ProSkuCatalog.SKU_ANNUAL, BillingClient.ProductType.SUBS,
                "TakeOne Pro Annual", "Annual", "tok_offer",
                ProSkuCatalog.BASE_PLAN_ANNUAL, "intro-offer",
                "$29.99", 29_990_000L, "USD", "P1Y",
                false, null, true, "$9.99", "P1M", 3);
        assertTrue(introOffer.hasIntroOffer);
        assertEquals(3, introOffer.introBillingCycleCount);
        assertEquals("P1M", introOffer.introBillingPeriod);
    }

    @Test
    public void billingUnavailableSetupFailureSetsUnavailableFlagsAndFailsCatalog() {
        gateway.setupResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.BILLING_UNAVAILABLE, "billing unavailable");
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertTrue("billingUnavailable must be true on BILLING_UNAVAILABLE setup failure",
                snap.billingUnavailable);
        assertFalse("subscriptionsSupported must be false on BILLING_UNAVAILABLE setup failure",
                snap.subscriptionsSupported);
        assertEquals(ProEntitlementManager.CatalogLoadState.FAILED, snap.catalogLoadState);
    }

    @Test
    public void nonOkNonCancelPurchasesUpdatedForwardsNumericResponseCodeToListener() {
        ProEntitlementManager mgr = createManager();
        final List<Integer> receivedCodes = new ArrayList<>();
        mgr.addListener(new ProEntitlementManager.EntitlementListener() {
            @Override
            public void onEntitlementChanged(
                    @NonNull ProEntitlementManager.EntitlementSnapshot snapshot) {}

            @Override
            public void onBillingError(int responseCode) {
                receivedCodes.add(responseCode);
            }
        });
        mgr.preloadAsync(ctx, activity, null);

        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.of(
                        BillingClient.BillingResponseCode.NETWORK_ERROR, "network error"),
                Collections.emptyList());

        assertEquals(1, receivedCodes.size());
        assertEquals(Integer.valueOf(BillingClient.BillingResponseCode.NETWORK_ERROR),
                receivedCodes.get(0));
    }

    @Test
    public void warmSessionPartialSubsFailureDoesNotExtendOfflineGraceTimestamp() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_warm_sub", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        ProEntitlementManager.EntitlementSnapshot initial = mgr.getSnapshot();
        assertTrue(initial.isPro);
        long initialVerifiedAt = initial.verifiedAtEpochMs;
        long initialGraceUntil = initial.expiryGraceUntilMs;
        assertEquals(clock.epochMs + ProEntitlementManager.OFFLINE_GRACE_MS, initialGraceUntil);

        // Advance clock by 2 days and simulate partial SUBS query failure in the same warm session.
        clock.epochMs += 2L * 24L * 3600_000L;
        clock.elapsedMs += 2L * 24L * 3600_000L;
        gateway.subsQueryResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "subs query failed");
        gateway.inAppQueryResultOverride = null;
        gateway.inAppPurchases = Collections.emptyList();

        mgr.refreshPurchasesFromPlay(null);

        ProEntitlementManager.EntitlementSnapshot afterPartialFail = mgr.getSnapshot();
        assertTrue("Warm-session partial SUBS failure must preserve Pro access",
                afterPartialFail.isPro);
        assertEquals("Partial SUBS failure must NOT refresh verifiedAtEpochMs",
                initialVerifiedAt, afterPartialFail.verifiedAtEpochMs);
        assertEquals("Partial SUBS failure must NOT extend expiryGraceUntilMs",
                initialGraceUntil, afterPartialFail.expiryGraceUntilMs);
    }

    @Test
    public void authoritativeQueryAndItemNotOwnedAckPruneRefundedPendingAckTokens() {
        // 1. Authoritative query pruning: transient ack failure keeps token queued until
        //    authoritative query omits it (refunded/expired).
        gateway.failAcknowledge = true;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_refunded_auth",
                        true, false, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertTrue(gateway.acknowledgeAttemptedTokens.contains("tok_refunded_auth"));
        assertFalse(gateway.acknowledgedTokens.contains("tok_refunded_auth"));

        // Authoritative OK query returns empty lists -> refunded token pruned & persisted.
        gateway.subsPurchases = Collections.emptyList();
        gateway.inAppPurchases = Collections.emptyList();
        mgr.refreshPurchasesFromPlay(null);

        gateway.failAcknowledge = false;
        gateway.acknowledgeAttemptedTokens.clear();
        mgr.onActivityResumed(activity);
        assertFalse("Authoritative query must prune refunded token from pendingAckTokens",
                gateway.acknowledgeAttemptedTokens.contains("tok_refunded_auth"));

        // Verify pruned queue survived encrypted persistence on restart.
        gateway.failConnection = true;
        gateway.ready = false;
        ProEntitlementManager restarted = createManager();
        restarted.preloadAsync(ctx, activity, null);
        gateway.failConnection = false;
        gateway.ready = true;
        gateway.acknowledgeAttemptedTokens.clear();
        restarted.onActivityResumed(activity);
        assertFalse("Pruned pendingAckTokens must stay empty after restart",
                gateway.acknowledgeAttemptedTokens.contains("tok_refunded_auth"));

        // 2. Terminal ITEM_NOT_OWNED ack response prunes token immediately without retry.
        gateway.acknowledgeResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.ITEM_NOT_OWNED, "item not owned");
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_item_not_owned",
                        true, false, false, null));
        ProEntitlementManager mgr2 = createManager();
        mgr2.preloadAsync(ctx, activity, null);
        assertTrue(gateway.acknowledgeAttemptedTokens.contains("tok_item_not_owned"));
        assertFalse(gateway.acknowledgedTokens.contains("tok_item_not_owned"));

        gateway.acknowledgeResultOverride = null;
        gateway.subsPurchases = Collections.emptyList();
        gateway.acknowledgeAttemptedTokens.clear();
        mgr2.onActivityResumed(activity);
        assertFalse("ITEM_NOT_OWNED ack response must prune token from pendingAckTokens",
                gateway.acknowledgeAttemptedTokens.contains("tok_item_not_owned"));
    }

    @Test
    public void writeEncryptedCacheResetsKeyAndRetriesOnceOnEncryptFailure() {
        cipher.throwOnceOnEncrypt = true;
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_retry_enc", true));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        assertEquals("Expected resetKey() to be invoked once on encrypt failure",
                1, cipher.resetKeyCalls);
        assertTrue("Expected encrypt() to retry after resetKey()",
                cipher.encryptAttempts >= 2);
        assertTrue(mgr.isPro());

        // Confirm the retried encrypted cache file is valid and readable on offline restart.
        gateway.failConnection = true;
        gateway.ready = false;
        ProEntitlementManager offline = createManager();
        offline.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                offline.getSnapshot().state);
        assertTrue(offline.isPro());
    }

    @Test
    public void writeEncryptedCacheOnlyResetsKeyOnPermanentKeyInvalidation() {
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_key_invalidation_gate", true));

        // 1. Transient RuntimeException must NOT destroy/reset the Keystore key.
        cipher.resetKeyCalls = 0;
        cipher.encryptAttempts = 0;
        cipher.nextEncryptRuntimeException = new RuntimeException("Transient Keystore binder fault");
        ProEntitlementManager mgr1 = createManager();
        mgr1.preloadAsync(ctx, activity, null);
        assertEquals("Transient RuntimeException must not call resetKey()",
                0, cipher.resetKeyCalls);
        assertEquals("Transient RuntimeException must not retry encrypt()",
                1, cipher.encryptAttempts);

        // 2. Transient IOException cause wrapped in GeneralSecurityException must NOT reset key.
        cipher.resetKeyCalls = 0;
        cipher.encryptAttempts = 0;
        cipher.nextEncryptSecurityException =
                new GeneralSecurityException("Transient IO fault", new IOException("storage busy"));
        ProEntitlementManager mgr2 = createManager();
        mgr2.preloadAsync(ctx, activity, null);
        assertEquals("Transient IOException must not call resetKey()",
                0, cipher.resetKeyCalls);
        assertEquals("Transient IOException must not retry encrypt()",
                1, cipher.encryptAttempts);

        // 3. InvalidKeyException MUST call resetKey() and retry once.
        cipher.resetKeyCalls = 0;
        cipher.encryptAttempts = 0;
        cipher.nextEncryptSecurityException = new InvalidKeyException("Key permanently invalidated");
        ProEntitlementManager mgr3 = createManager();
        mgr3.preloadAsync(ctx, activity, null);
        assertEquals("InvalidKeyException must call resetKey() once",
                1, cipher.resetKeyCalls);
        assertTrue("InvalidKeyException must retry encrypt() after resetKey()",
                cipher.encryptAttempts >= 2);

        // 4. UnrecoverableKeyException (including in cause chain) MUST call resetKey() and retry.
        cipher.resetKeyCalls = 0;
        cipher.encryptAttempts = 0;
        cipher.nextEncryptRuntimeException = new ProviderException(
                "Keystore failure", new UnrecoverableKeyException("Unrecoverable key"));
        ProEntitlementManager mgr4 = createManager();
        mgr4.preloadAsync(ctx, activity, null);
        assertEquals("UnrecoverableKeyException cause must call resetKey() once",
                1, cipher.resetKeyCalls);
        assertTrue("UnrecoverableKeyException cause must retry encrypt() after resetKey()",
                cipher.encryptAttempts >= 2);
    }

    @Test
    public void inFlightAckTokensDeduplicatesConcurrentAcknowledgeCalls() {
        gateway.deferAcknowledge = true;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_inflight_dedup",
                        true, false, false, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals("Initial purchase sync must issue one acknowledgePurchase call",
                1, gateway.acknowledgeAttemptedTokens.size());

        // Overlapping purchase sync and resume retry while first ack is still in flight.
        mgr.refreshPurchasesFromPlay(null);
        mgr.onActivityResumed(activity);
        assertEquals("Concurrent acknowledgeToken calls for same token must be deduplicated",
                1, gateway.acknowledgeAttemptedTokens.size());

        // Completing the in-flight ack with a transient error clears inFlightAckTokens so retry works.
        gateway.deferAcknowledge = false;
        gateway.completeDeferredAcknowledge(BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "transient"));
        mgr.onActivityResumed(activity);
        assertEquals("Retry after in-flight failure must issue a new acknowledgePurchase call",
                2, gateway.acknowledgeAttemptedTokens.size());
        assertTrue(gateway.acknowledgedTokens.contains("tok_inflight_dedup"));
    }

    @Test
    public void selectBestOneTimeOfferFallsBackToSingleOfferDetailsWhenListAbsent() throws Exception {
        Constructor<ProductDetails> ctor = ProductDetails.class.getDeclaredConstructor(String.class);
        ctor.setAccessible(true);

        String legacyLifetimeJson = "{"
                + "\"productId\":\"takeone_pro_lifetime\","
                + "\"type\":\"inapp\","
                + "\"title\":\"TakeOne Pro Lifetime\","
                + "\"name\":\"TakeOne Pro Lifetime\","
                + "\"description\":\"Lifetime\","
                + "\"oneTimePurchaseOfferDetails\":{"
                + "  \"formattedPrice\":\"$59.99\","
                + "  \"priceAmountMicros\":59990000,"
                + "  \"priceCurrencyCode\":\"USD\""
                + "}}";
        ProductDetails details = ctor.newInstance(legacyLifetimeJson);
        ProductDetails.OneTimePurchaseOfferDetails offer =
                ProSkuCatalog.selectBestOneTimeOffer(details);
        assertNotNull("Expected fallback to legacy oneTimePurchaseOfferDetails", offer);
        assertEquals("$59.99", offer.getFormattedPrice());
        assertEquals(59_990_000L, offer.getPriceAmountMicros());
        assertEquals("USD", offer.getPriceCurrencyCode());
    }

    @Test
    public void overlappingConnectAndSyncPlayDeduplicatesConnectionAndFansOutCallbacks() {
        gateway.deferConnection = true;
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_fanout_life", true));

        ProEntitlementManager mgr = createManager();
        final int[] cb1Code = {-999};
        final int[] cb2Code = {-999};
        final boolean[] cb1Pro = {false};
        final boolean[] cb2Pro = {false};

        mgr.restorePurchases((restoredPro, snapshot, errorResponseCode) -> {
            cb1Pro[0] = restoredPro;
            cb1Code[0] = errorResponseCode;
        });
        mgr.restorePurchases((restoredPro, snapshot, errorResponseCode) -> {
            cb2Pro[0] = restoredPro;
            cb2Code[0] = errorResponseCode;
        });

        assertEquals("Concurrent sync calls while connecting must issue only one startConnection",
                1, gateway.startConnectionCallCount);
        assertEquals("No purchase queries should run before setup finishes",
                0, gateway.queryPurchasesCallCount);
        assertEquals(-999, cb1Code[0]);
        assertEquals(-999, cb2Code[0]);

        gateway.completeDeferredConnection(BillingGateway.GatewayResult.ok());

        assertEquals(1, gateway.startConnectionCallCount);
        assertEquals("Only one SUBS + INAPP query cycle should run for overlapping sync calls",
                2, gateway.queryPurchasesCallCount);
        assertTrue(cb1Pro[0]);
        assertTrue(cb2Pro[0]);
        assertEquals(BillingClient.BillingResponseCode.OK, cb1Code[0]);
        assertEquals(BillingClient.BillingResponseCode.OK, cb2Code[0]);
    }

    @Test
    public void warmSessionPartialSubsFailureWhileSuspendedDoesNotAdvanceVerifiedTimestampOrPersist() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_susp_warm", false, true, true, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        ProEntitlementManager.EntitlementSnapshot initial = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.SUSPENDED, initial.state);
        assertFalse(initial.isPro);
        long initialVerifiedAt = initial.verifiedAtEpochMs;
        int encryptAttemptsBefore = cipher.encryptAttempts;

        // Advance clock and simulate partial SUBS failure while INAPP succeeds.
        clock.epochMs += 3_600_000L;
        clock.elapsedMs += 3_600_000L;
        gateway.subsQueryResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "subs failed");
        gateway.inAppQueryResultOverride = null;
        gateway.inAppPurchases = Collections.emptyList();

        mgr.refreshPurchasesFromPlay(null);

        ProEntitlementManager.EntitlementSnapshot after = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.SUSPENDED, after.state);
        assertFalse(after.isPro);
        assertEquals("Warm-session partial SUBS failure must not advance verifiedAtEpochMs",
                initialVerifiedAt, after.verifiedAtEpochMs);
        assertEquals("Warm-session partial SUBS failure must not overwrite persisted cache",
                encryptAttemptsBefore, cipher.encryptAttempts);
    }

    @Test
    public void synchronousRuntimeExceptionInAcknowledgeReleasesInFlightTokenForRetry() {
        gateway.throwOnceOnAcknowledge = true;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_sync_throw_ack",
                        true, false, false, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals("Initial purchase sync must attempt acknowledgePurchase once",
                1, gateway.acknowledgeAttemptedTokens.size());
        assertFalse("Thrown acknowledgePurchase must not mark token acknowledged",
                gateway.acknowledgedTokens.contains("tok_sync_throw_ack"));

        // Subsequent onActivityResumed() must retry because inFlightAckTokens was cleared.
        mgr.onActivityResumed(activity);
        assertEquals("Retry after synchronous RuntimeException must issue a new acknowledgePurchase call",
                2, gateway.acknowledgeAttemptedTokens.size());
        assertTrue("Retry must acknowledge the pending token",
                gateway.acknowledgedTokens.contains("tok_sync_throw_ack"));
    }

    @Test
    public void warmSessionPartialSubsFailureWhilePendingPreservesStateWithoutNoticeOrPersist() {
        gateway.subsPurchases = Collections.singletonList(
                pendingSubPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_pending_partial"));

        ProEntitlementManager mgr = createManager();
        AtomicInteger didNotCompleteCount = new AtomicInteger(0);
        mgr.addListener(new ProEntitlementManager.EntitlementListener() {
            @Override
            public void onEntitlementChanged(
                    @NonNull ProEntitlementManager.EntitlementSnapshot snapshot) {}

            @Override
            public void onPendingPaymentDidNotComplete() {
                didNotCompleteCount.incrementAndGet();
            }
        });

        mgr.preloadAsync(ctx, activity, null);
        ProEntitlementManager.EntitlementSnapshot initial = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.PENDING, initial.state);
        assertFalse(initial.isPro);
        assertEquals("tok_pending_partial", initial.pendingPurchaseToken);
        assertEquals(0, didNotCompleteCount.get());
        long initialVerifiedAt = initial.verifiedAtEpochMs;
        int encryptAttemptsBefore = cipher.encryptAttempts;

        // Advance clock and simulate partial SUBS failure while INAPP succeeds with empty list.
        clock.epochMs += 3_600_000L;
        clock.elapsedMs += 3_600_000L;
        gateway.subsQueryResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "subs failed");
        gateway.inAppQueryResultOverride = null;
        gateway.inAppPurchases = Collections.emptyList();

        mgr.refreshPurchasesFromPlay(null);

        ProEntitlementManager.EntitlementSnapshot after = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.PENDING, after.state);
        assertFalse(after.isPro);
        assertEquals("tok_pending_partial", after.pendingPurchaseToken);
        assertEquals("Partial query failure must NOT fire onPendingPaymentDidNotComplete",
                0, didNotCompleteCount.get());
        assertEquals("Partial query failure while PENDING must not advance verifiedAtEpochMs",
                initialVerifiedAt, after.verifiedAtEpochMs);
        assertEquals("Partial query failure while PENDING must not overwrite persisted cache",
                encryptAttemptsBefore, cipher.encryptAttempts);
    }

    @Test
    public void synchronousRuntimeExceptionInStartConnectionResetsInFlightAndAllowsRetry() {
        gateway.throwOnceOnStartConnection = true;
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_start_conn_retry", true));

        ProEntitlementManager mgr = createManager();
        final int[] firstCode = {-999};
        final boolean[] firstPro = {true};
        mgr.restorePurchases((restoredPro, snapshot, errorResponseCode) -> {
            firstPro[0] = restoredPro;
            firstCode[0] = errorResponseCode;
        });

        assertEquals(1, gateway.startConnectionCallCount);
        assertFalse(firstPro[0]);
        assertEquals(BillingClient.BillingResponseCode.ERROR, firstCode[0]);

        // Subsequent restorePurchases() must start a new connection and succeed cleanly.
        final int[] secondCode = {-999};
        final boolean[] secondPro = {false};
        mgr.restorePurchases((restoredPro, snapshot, errorResponseCode) -> {
            secondPro[0] = restoredPro;
            secondCode[0] = errorResponseCode;
        });

        assertEquals(2, gateway.startConnectionCallCount);
        assertTrue(secondPro[0]);
        assertEquals(BillingClient.BillingResponseCode.OK, secondCode[0]);
        assertTrue(mgr.isPro());
    }

    @Test
    public void alreadyAcknowledgedSubsTokenIsNotReacknowledgedOnPartialFailureOrCrossTypeUpdate() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_sub_already_ack",
                        true, false, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        assertEquals("Initial sync must acknowledge unacknowledged subscription once",
                1, gateway.acknowledgeAttemptedTokens.size());
        assertTrue(gateway.acknowledgedTokens.contains("tok_sub_already_ack"));

        // 1. Warm-session partial query failure (SUBS=SERVICE_UNAVAILABLE, INAPP=OK([])).
        gateway.acknowledgeAttemptedTokens.clear();
        gateway.subsQueryResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "subs down");
        gateway.inAppQueryResultOverride = null;
        gateway.inAppPurchases = Collections.emptyList();

        mgr.refreshPurchasesFromPlay(null);
        assertTrue("Partial SUBS failure must NOT re-acknowledge stale lastSubsPurchases token",
                gateway.acknowledgeAttemptedTokens.isEmpty());
        assertTrue(mgr.isPro());

        // 2. Cross-type onPurchasesUpdated() delivering an already-acknowledged INAPP Lifetime.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(lifetimePurchase("tok_life_cross_type", true)));
        assertTrue("Cross-type INAPP update must NOT re-acknowledge stale lastSubsPurchases token",
                gateway.acknowledgeAttemptedTokens.isEmpty());

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME, snap.state);
        assertTrue("Cross-type Lifetime + active recurring sub guard must still trigger",
                snap.needsCancelRecurringSubPrompt);
        assertEquals(ProSkuCatalog.SKU_ANNUAL, snap.recurringSubSkuToCancel);
    }

    @Test
    public void coldStartOfflineFreeRecoversCatalogAndPurchaseOnActivityResumedWithinThrottleWindow() {
        gateway.failConnection = true;
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        ProEntitlementManager.EntitlementSnapshot offlineSnap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.CatalogLoadState.FAILED, offlineSnap.catalogLoadState);
        assertFalse(offlineSnap.verifiedFromPlay);
        assertFalse(offlineSnap.isPro);

        // Network returns within the 60s resume throttle window with an active subscription
        // and catalog offers available.
        gateway.failConnection = false;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_offline_recover",
                        true, true, false, null));
        clock.elapsedMs += 10_000L; // < 60s RESUME_QUERY_THROTTLE_MS
        mgr.onActivityResumed(activity);

        ProEntitlementManager.EntitlementSnapshot recoveredSnap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.CatalogLoadState.LOADED, recoveredSnap.catalogLoadState);
        assertTrue(recoveredSnap.verifiedFromPlay);
        assertTrue(recoveredSnap.isPro);
        assertNotNull(recoveredSnap.getOffer(ProSkuCatalog.SKU_ANNUAL));
        assertNotNull(recoveredSnap.getOffer(ProSkuCatalog.SKU_LIFETIME));
    }

    @Test
    public void warmSessionOfflineSubsGraceExpiresAfterSevenDays() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_warm_grace", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertTrue(mgr.isPro());
        assertTrue(AdMobManager.get(ctx).isProUnlocked());

        final List<ProEntitlementManager.EntitlementSnapshot> notifications = new ArrayList<>();
        mgr.addListener(notifications::add);
        notifications.clear();

        // Go offline and advance warm-session clock past 7-day grace without recreating manager.
        gateway.failConnection = true;
        gateway.ready = false;
        clock.epochMs += ProEntitlementManager.OFFLINE_GRACE_MS + 10_000L;
        clock.elapsedMs += ProEntitlementManager.OFFLINE_GRACE_MS + 10_000L;

        assertFalse("Warm-session SUBS must expire to FREE after 7 days offline", mgr.isPro());
        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.FREE, snap.state);
        assertFalse(snap.isPro);
        assertFalse("AdMobManager must clear proUnlocked on warm-session expiry",
                AdMobManager.get(ctx).isProUnlocked());
        assertFalse("Listeners must be notified on warm-session expiry", notifications.isEmpty());
        assertEquals(ProEntitlementManager.EntitlementState.FREE,
                notifications.get(notifications.size() - 1).state);
    }

    @Test
    public void warmSessionOfflineSubsClockRollbackRevokesPro() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_warm_rollback", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertTrue(mgr.isPro());
        assertTrue(AdMobManager.get(ctx).isProUnlocked());

        // Roll back wall clock beyond tolerance while offline in the same warm session.
        gateway.failConnection = true;
        gateway.ready = false;
        clock.epochMs -= ProEntitlementManager.CLOCK_ROLLBACK_TOLERANCE_MS + 60_000L;

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.FREE, snap.state);
        assertFalse("Warm-session wall-clock rollback must revoke SUBS Pro", snap.isPro);
        assertFalse(mgr.isPro());
        assertFalse("AdMobManager must clear proUnlocked on warm-session rollback",
                AdMobManager.get(ctx).isProUnlocked());
    }

    @Test
    public void activeSubscriberPendingLifetimePurchaseRecordsAndNotifiesOnExpiry() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_sub_active", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        AtomicInteger didNotCompleteCount = new AtomicInteger(0);
        mgr.addListener(new ProEntitlementManager.EntitlementListener() {
            @Override
            public void onEntitlementChanged(
                    @NonNull ProEntitlementManager.EntitlementSnapshot snapshot) {}

            @Override
            public void onPendingPaymentDidNotComplete() {
                didNotCompleteCount.incrementAndGet();
            }
        });
        mgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                mgr.getSnapshot().state);
        assertNull(mgr.getSnapshot().pendingPurchaseToken);

        // Active subscriber initiates a PENDING Lifetime (INAPP) purchase.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(pendingLifetimePurchase("tok_life_pending")));

        ProEntitlementManager.EntitlementSnapshot afterEmit = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING, afterEmit.state);
        assertTrue(afterEmit.isPro);
        assertEquals("Pending Lifetime token must be recorded while subscription stays active",
                "tok_life_pending", afterEmit.pendingPurchaseToken);
        assertEquals(0, didNotCompleteCount.get());

        // Fresh authoritative query still reporting both active sub and pending Lifetime preserves token.
        gateway.inAppPurchases = Collections.singletonList(
                pendingLifetimePurchase("tok_life_pending"));
        mgr.refreshPurchasesFromPlay(null);
        ProEntitlementManager.EntitlementSnapshot whilePending = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                whilePending.state);
        assertEquals("tok_life_pending", whilePending.pendingPurchaseToken);
        assertEquals(0, didNotCompleteCount.get());

        // Later fresh INAPP query returns empty (pending Lifetime expired) -> clear token & notify.
        gateway.inAppPurchases = Collections.emptyList();
        mgr.refreshPurchasesFromPlay(null);
        ProEntitlementManager.EntitlementSnapshot afterExpiry = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                afterExpiry.state);
        assertTrue(afterExpiry.isPro);
        assertNull("Expired pending Lifetime token must be cleared",
                afterExpiry.pendingPurchaseToken);
        assertEquals("Expired pending Lifetime purchase must fire onPendingPaymentDidNotComplete",
                1, didNotCompleteCount.get());
    }

    @Test
    public void coldStartConnectedButQueryPurchasesFailedRetriesImmediatelyOnResumeWithinThrottleWindow() {
        gateway.subsQueryResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "subs query failed");
        gateway.inAppQueryResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "inapp query failed");

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        assertTrue("startConnection succeeded", gateway.isReady());
        assertFalse(mgr.isPro());
        assertFalse(mgr.getSnapshot().verifiedFromPlay);
        int queriesAfterPreload = gateway.queryPurchasesCallCount;

        // Network recovers within 10s (< 60s RESUME_QUERY_THROTTLE_MS).
        gateway.subsQueryResultOverride = null;
        gateway.inAppQueryResultOverride = null;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_query_recover", true, true, false, null));
        clock.elapsedMs += 10_000L;
        mgr.onActivityResumed(activity);

        assertTrue("onActivityResumed must retry queryPurchases immediately after failed query",
                gateway.queryPurchasesCallCount > queriesAfterPreload);
        assertTrue(mgr.isPro());
        assertTrue(mgr.getSnapshot().verifiedFromPlay);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                mgr.getSnapshot().state);
    }

    @Test
    public void activeSubscriberPendingOtherSubSkuDeltaPreservesProAndRecordsPendingToken() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_active", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        assertTrue(mgr.isPro());
        ProEntitlementManager.EntitlementSnapshot day0Snap = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                day0Snap.state);
        assertTrue(AdMobManager.get(ctx).isProUnlocked());
        int adEpochBefore = AdMobManager.get(ctx).getAdRequestEpochForTesting();

        // Advance the clock by 5 days before delivering a PENDING-only delta for another SKU.
        long fiveDaysMs = 5L * 24L * 60L * 60L * 1000L;
        clock.epochMs += fiveDaysMs;
        clock.elapsedMs += fiveDaysMs;

        // Deliver an onPurchasesUpdated() delta with only the new PENDING annual SKU.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(
                        pendingSubPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_pending")));

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertTrue("Active monthly subscriber must remain Pro on pending annual delta",
                mgr.isPro());
        assertTrue(snap.isPro);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING, snap.state);
        assertEquals(ProSkuCatalog.SKU_MONTHLY, snap.activeProductId);
        assertEquals("tok_mon_active", snap.activePurchaseToken);
        assertEquals("Pending delta token must be recorded in snapshot",
                "tok_ann_pending", snap.pendingPurchaseToken);
        assertEquals("PENDING-only delta must not advance verifiedAtEpochMs of cached activeSub",
                day0Snap.verifiedAtEpochMs, snap.verifiedAtEpochMs);
        assertEquals("PENDING-only delta must not extend expiryGraceUntilMs of cached activeSub",
                day0Snap.expiryGraceUntilMs, snap.expiryGraceUntilMs);
        assertTrue("AdMobManager must NOT revoke Pro unlock on pending delta",
                AdMobManager.get(ctx).isProUnlocked());
        assertFalse("Ads must remain disabled for active Pro subscriber",
                AdMobManager.get(ctx).isAdsEnabled());
        assertEquals("AdMobManager.setProUnlocked(false, ...) must not have been triggered",
                adEpochBefore, AdMobManager.get(ctx).getAdRequestEpochForTesting());
    }

    @Test
    public void coldStartCachedSubscriberPendingSubDeltaPreservesProAndRecordsPendingToken() {
        // Session 1: verify an active monthly subscription so encrypted cache is written.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_cached", true, true, false, null));
        ProEntitlementManager session1 = createManager();
        session1.preloadAsync(ctx, activity, null);
        assertTrue(session1.isPro());

        // Session 2: cold-start from encrypted ACTIVE_AUTO_RENEWING cache while Play is unreachable
        // (lastSubsPurchases == null), then receive a PENDING SKU_ANNUAL delta via onPurchasesUpdated().
        AdMobManager.get(ctx).resetForTesting();
        gateway = new FakeBillingGateway();
        gateway.failConnection = true;
        ProEntitlementManager session2 = createManager();
        session2.preloadAsync(ctx, activity, null);

        assertTrue("Cold-start cached subscriber must be Pro", session2.isPro());
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                session2.getSnapshot().state);
        assertTrue(AdMobManager.get(ctx).isProUnlocked());
        int adEpochBefore = AdMobManager.get(ctx).getAdRequestEpochForTesting();

        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(
                        pendingSubPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_pending_cold")));

        ProEntitlementManager.EntitlementSnapshot snap = session2.getSnapshot();
        assertTrue("Cold-start cached subscriber must remain Pro on pending sub delta",
                session2.isPro());
        assertTrue(snap.isPro);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING, snap.state);
        assertEquals("Pending delta token must be recorded in snapshot",
                "tok_ann_pending_cold", snap.pendingPurchaseToken);
        assertTrue("AdMobManager must stay Pro-unlocked on pending delta",
                AdMobManager.get(ctx).isProUnlocked());
        assertEquals("AdMobManager.setProUnlocked(false, ...) must not have been triggered",
                adEpochBefore, AdMobManager.get(ctx).getAdRequestEpochForTesting());
    }

    @Test
    public void inferProductTypeFromProductsMapsLifetimeToInAppAndSubsToSubs() {
        assertEquals(BillingClient.ProductType.INAPP,
                BillingGateway.PlayBillingGateway.inferProductTypeFromProducts(
                        Collections.singletonList(ProSkuCatalog.SKU_LIFETIME)));
        assertEquals(BillingClient.ProductType.SUBS,
                BillingGateway.PlayBillingGateway.inferProductTypeFromProducts(
                        Collections.singletonList(ProSkuCatalog.SKU_MONTHLY)));
        assertEquals(BillingClient.ProductType.SUBS,
                BillingGateway.PlayBillingGateway.inferProductTypeFromProducts(
                        Collections.singletonList(ProSkuCatalog.SKU_ANNUAL)));
        assertEquals(BillingClient.ProductType.SUBS,
                BillingGateway.PlayBillingGateway.inferProductTypeFromProducts(
                        Collections.singletonList("unknown_sku")));
        assertEquals(BillingClient.ProductType.SUBS,
                BillingGateway.PlayBillingGateway.inferProductTypeFromProducts(
                        Collections.emptyList()));
        assertEquals(BillingClient.ProductType.SUBS,
                BillingGateway.PlayBillingGateway.inferProductTypeFromProducts(null));
    }

    @Test
    public void onActivityResumedReconnectsDisconnectedGatewayForVerifiedFreeUser() {
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.FREE, mgr.getSnapshot().state);
        assertTrue(mgr.getSnapshot().verifiedFromPlay);
        assertEquals(ProEntitlementManager.CatalogLoadState.LOADED,
                mgr.getSnapshot().catalogLoadState);

        // Simulate Play Billing service disconnect on a verified FREE user.
        gateway.ready = false;
        int connectsBefore = gateway.startConnectionCallCount;
        clock.elapsedMs += ProEntitlementManager.RESUME_QUERY_THROTTLE_MS + 1_000L;
        mgr.onActivityResumed(activity);

        assertTrue("Disconnected gateway must reconnect on resume even for verified FREE",
                gateway.startConnectionCallCount > connectsBefore);
        assertTrue(gateway.isReady());
    }

    @Test
    public void isProAndGetSnapshotSkipClockQueriesForFreeAndLifetimeAndCacheSystemBootCount() {
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.FREE, mgr.getSnapshot().state);

        clock.bootCountCalls = 0;
        clock.elapsedCalls = 0;
        assertFalse(mgr.isPro());
        assertEquals(ProEntitlementManager.EntitlementState.FREE, mgr.getSnapshot().state);
        assertEquals("FREE isPro/getSnapshot must not query bootCount", 0, clock.bootCountCalls);
        assertEquals("FREE isPro/getSnapshot must not query elapsedRealtime", 0, clock.elapsedCalls);

        // Switch to ACTIVE_LIFETIME: still must not query bootCount or elapsedRealtime.
        gateway.inAppPurchases = Collections.singletonList(lifetimePurchase("tok_life_clock", true));
        mgr.refreshPurchasesFromPlay(null);
        clock.bootCountCalls = 0;
        clock.elapsedCalls = 0;
        assertTrue(mgr.isPro());
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME, mgr.getSnapshot().state);
        assertEquals("LIFETIME isPro/getSnapshot must not query bootCount", 0, clock.bootCountCalls);
        assertEquals("LIFETIME isPro/getSnapshot must not query elapsedRealtime", 0, clock.elapsedCalls);

        // Switch to SUBS: must query bootCount and elapsedRealtime for offline grace checks.
        gateway.inAppPurchases = Collections.emptyList();
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_sub_clock", true, true, false, null));
        mgr.refreshPurchasesFromPlay(null);
        clock.bootCountCalls = 0;
        clock.elapsedCalls = 0;
        assertTrue(mgr.isPro());
        assertTrue("SUBS isPro must query bootCount", clock.bootCountCalls > 0);
        assertTrue("SUBS isPro must query elapsedRealtime", clock.elapsedCalls > 0);

        // Verify SystemClockProvider caches BOOT_COUNT consistently across repeated calls.
        ProEntitlementManager.SystemClockProvider sysClock =
                new ProEntitlementManager.SystemClockProvider(ctx);
        int firstBoot = sysClock.bootCount();
        assertEquals(firstBoot, sysClock.bootCount());
    }

    @Test
    public void verifiedFreeUserSyncsOnResumeAfterFiveMinuteThrottle() {
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.FREE, mgr.getSnapshot().state);
        assertTrue(mgr.getSnapshot().verifiedFromPlay);
        assertEquals(ProEntitlementManager.CatalogLoadState.LOADED,
                mgr.getSnapshot().catalogLoadState);

        int queriesAfterPreload = gateway.queryPurchasesCallCount;
        // At +65s (< 5-minute FREE throttle), verified FREE must NOT query Play again.
        clock.elapsedMs += ProEntitlementManager.RESUME_QUERY_THROTTLE_MS + 5_000L;
        mgr.onActivityResumed(activity);
        assertEquals("Verified FREE resume sync must remain throttled before 5 minutes",
                queriesAfterPreload, gateway.queryPurchasesCallCount);

        // Simulate out-of-app promo code or multi-device purchase, then resume after 5 minutes.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_promo_sync", true, false, false, null));
        clock.elapsedMs += ProEntitlementManager.FREE_RESUME_QUERY_THROTTLE_MS;
        mgr.onActivityResumed(activity);

        assertTrue("Verified FREE resume sync must run once 5-minute throttle expires",
                gateway.queryPurchasesCallCount > queriesAfterPreload);
        assertTrue("Out-of-app purchase must unlock Pro after 5-minute resume sync",
                mgr.isPro());
    }

    @Test
    public void handlePurchasesUpdatedOkWithEmptyListRefreshesAndInAppMsgExceptionRestoresThrottle() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_b05", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        // 1. OK response with empty purchases triggers refreshPurchasesFromPlay(null).
        int queriesBefore = gateway.queryPurchasesCallCount;
        gateway.emitPurchasesUpdated(BillingGateway.GatewayResult.ok(), Collections.emptyList());
        assertTrue("OK PurchasesUpdated with empty list must trigger refreshPurchasesFromPlay",
                gateway.queryPurchasesCallCount > queriesBefore);

        // 2. Synchronous RuntimeException from showTransactionalInAppMessages restores 24h throttle.
        gateway.throwOnceOnInAppMessage = true;
        mgr.onActivityResumed(activity);
        assertEquals(1, gateway.inAppMessageCallCount);
        assertFalse("AdMob billing in-app message flag must be cleared on exception",
                AdMobManager.get(ctx).isBillingInAppMessageShowingActive());

        // Immediate next resume (within 24h) must retry because prevInAppMessageElapsedMs was restored.
        clock.elapsedMs += 1_000L;
        mgr.onActivityResumed(activity);
        assertEquals("Restored 24h throttle must allow immediate retry after synchronous throw",
                2, gateway.inAppMessageCallCount);
    }

    @Test
    public void playBillingGatewayToProductOfferInfoMapsAllOfferTypesAccurately()
            throws Exception {
        Constructor<ProductDetails> ctor = ProductDetails.class.getDeclaredConstructor(String.class);
        ctor.setAccessible(true);

        // 1. Annual (free trial + recurring)
        String annualFreeTrialJson = "{"
                + "\"productId\":\"takeone_pro_annual\","
                + "\"type\":\"subs\","
                + "\"title\":\"TakeOne Pro Annual\","
                + "\"name\":\"TakeOne Pro Annual\","
                + "\"description\":\"Annual\","
                + "\"subscriptionOfferDetails\":["
                + "  {\"basePlanId\":\"annual-base\",\"offerIdToken\":\"tok_base\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"$29.99\",\"priceAmountMicros\":29990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1Y\","
                + "      \"billingCycleCount\":0,\"recurrenceMode\":1}]},"
                + "  {\"basePlanId\":\"annual-base\",\"offerId\":\"free-trial\",\"offerIdToken\":\"tok_trial\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"Free\",\"priceAmountMicros\":0,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P7D\","
                + "      \"billingCycleCount\":1,\"recurrenceMode\":2},"
                + "     {\"formattedPrice\":\"$29.99\",\"priceAmountMicros\":29990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1Y\","
                + "      \"billingCycleCount\":0,\"recurrenceMode\":1}]}"
                + "]}";
        BillingGateway.ProductOfferInfo annualTrial =
                BillingGateway.PlayBillingGateway.toProductOfferInfo(
                        ctor.newInstance(annualFreeTrialJson));
        assertNotNull(annualTrial);
        assertEquals(ProSkuCatalog.SKU_ANNUAL, annualTrial.productId);
        assertEquals(BillingClient.ProductType.SUBS, annualTrial.productType);
        assertEquals("tok_trial", annualTrial.offerToken);
        assertEquals(ProSkuCatalog.BASE_PLAN_ANNUAL, annualTrial.basePlanId);
        assertEquals("free-trial", annualTrial.offerId);
        assertEquals("$29.99", annualTrial.formattedPrice);
        assertEquals(29_990_000L, annualTrial.priceAmountMicros);
        assertEquals("USD", annualTrial.priceCurrencyCode);
        assertEquals("P1Y", annualTrial.billingPeriod);
        assertTrue(annualTrial.hasFreeTrial);
        assertEquals("P7D", annualTrial.freeTrialPeriod);
        assertFalse(annualTrial.hasIntroOffer);
        assertNull(annualTrial.introFormattedPrice);

        // 2. Annual (intro discount + recurring)
        String annualIntroJson = "{"
                + "\"productId\":\"takeone_pro_annual\","
                + "\"type\":\"subs\","
                + "\"title\":\"TakeOne Pro Annual\","
                + "\"name\":\"TakeOne Pro Annual\","
                + "\"description\":\"Annual\","
                + "\"subscriptionOfferDetails\":["
                + "  {\"basePlanId\":\"annual-base\",\"offerIdToken\":\"tok_base\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"$29.99\",\"priceAmountMicros\":29990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1Y\","
                + "      \"billingCycleCount\":0,\"recurrenceMode\":1}]},"
                + "  {\"basePlanId\":\"annual-base\",\"offerId\":\"intro-offer\",\"offerIdToken\":\"tok_intro\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"$14.99\",\"priceAmountMicros\":14990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1Y\","
                + "      \"billingCycleCount\":1,\"recurrenceMode\":2},"
                + "     {\"formattedPrice\":\"$29.99\",\"priceAmountMicros\":29990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1Y\","
                + "      \"billingCycleCount\":0,\"recurrenceMode\":1}]}"
                + "]}";
        BillingGateway.ProductOfferInfo annualIntro =
                BillingGateway.PlayBillingGateway.toProductOfferInfo(
                        ctor.newInstance(annualIntroJson));
        assertNotNull(annualIntro);
        assertEquals("tok_intro", annualIntro.offerToken);
        assertEquals("intro-offer", annualIntro.offerId);
        assertEquals("$29.99", annualIntro.formattedPrice);
        assertFalse(annualIntro.hasFreeTrial);
        assertNull(annualIntro.freeTrialPeriod);
        assertTrue(annualIntro.hasIntroOffer);
        assertEquals("$14.99", annualIntro.introFormattedPrice);
        assertEquals("P1Y", annualIntro.introBillingPeriod);
        assertEquals(1, annualIntro.introBillingCycleCount);

        // 3. Monthly (base plan only)
        String monthlyBaseJson = "{"
                + "\"productId\":\"takeone_pro_monthly\","
                + "\"type\":\"subs\","
                + "\"title\":\"TakeOne Pro Monthly\","
                + "\"name\":\"TakeOne Pro Monthly\","
                + "\"description\":\"Monthly\","
                + "\"subscriptionOfferDetails\":["
                + "  {\"basePlanId\":\"monthly-base\",\"offerIdToken\":\"tok_mon_base\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"$4.99\",\"priceAmountMicros\":4990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1M\","
                + "      \"billingCycleCount\":0,\"recurrenceMode\":1}]}"
                + "]}";
        BillingGateway.ProductOfferInfo monthlyBase =
                BillingGateway.PlayBillingGateway.toProductOfferInfo(
                        ctor.newInstance(monthlyBaseJson));
        assertNotNull(monthlyBase);
        assertEquals(ProSkuCatalog.SKU_MONTHLY, monthlyBase.productId);
        assertEquals(BillingClient.ProductType.SUBS, monthlyBase.productType);
        assertEquals("tok_mon_base", monthlyBase.offerToken);
        assertEquals(ProSkuCatalog.BASE_PLAN_MONTHLY, monthlyBase.basePlanId);
        assertNull(monthlyBase.offerId);
        assertEquals("$4.99", monthlyBase.formattedPrice);
        assertEquals(4_990_000L, monthlyBase.priceAmountMicros);
        assertEquals("P1M", monthlyBase.billingPeriod);
        assertFalse(monthlyBase.hasFreeTrial);
        assertFalse(monthlyBase.hasIntroOffer);

        // 4. Lifetime (one-time)
        String lifetimeJson = "{"
                + "\"productId\":\"takeone_pro_lifetime\","
                + "\"type\":\"inapp\","
                + "\"title\":\"TakeOne Pro Lifetime\","
                + "\"name\":\"TakeOne Pro Lifetime\","
                + "\"description\":\"Lifetime\","
                + "\"oneTimePurchaseOfferDetailsList\":["
                + "  {\"formattedPrice\":\"$59.99\",\"priceAmountMicros\":59990000,"
                + "   \"priceCurrencyCode\":\"USD\",\"offerIdToken\":\"\"},"
                + "  {\"formattedPrice\":\"$59.99\",\"priceAmountMicros\":59990000,"
                + "   \"priceCurrencyCode\":\"USD\",\"offerIdToken\":\"tok_life_best\"}"
                + "]}";
        BillingGateway.ProductOfferInfo lifetime =
                BillingGateway.PlayBillingGateway.toProductOfferInfo(
                        ctor.newInstance(lifetimeJson));
        assertNotNull(lifetime);
        assertEquals(ProSkuCatalog.SKU_LIFETIME, lifetime.productId);
        assertEquals(BillingClient.ProductType.INAPP, lifetime.productType);
        assertEquals("tok_life_best", lifetime.offerToken);
        assertNull(lifetime.basePlanId);
        assertEquals("$59.99", lifetime.formattedPrice);
        assertEquals(59_990_000L, lifetime.priceAmountMicros);
        assertEquals("USD", lifetime.priceCurrencyCode);
        assertNull(lifetime.billingPeriod);
        assertFalse(lifetime.hasFreeTrial);
        assertFalse(lifetime.hasIntroOffer);
        assertEquals(0, lifetime.introBillingCycleCount);
    }

    @Test
    public void showTransactionalInAppMessagesRespectsAllShowTimeGuards() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_guard_sub", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals(0, gateway.inAppMessageCallCount);

        AdMobManager adMob = AdMobManager.get(ctx);
        RecordingEngine engine = RecordingEngine.get();
        try {
            // 1. studioActive blocks in-app messages.
            adMob.setStudioActive(true);
            mgr.onActivityResumed(activity);
            assertEquals("studioActive must block showTransactionalInAppMessages",
                    0, gateway.inAppMessageCallCount);
            adMob.setStudioActive(false);

            // 2. audioPlaybackActive blocks in-app messages.
            adMob.setAudioPlaybackActive(true);
            mgr.onActivityResumed(activity);
            assertEquals("audioPlaybackActive must block showTransactionalInAppMessages",
                    0, gateway.inAppMessageCallCount);
            adMob.setAudioPlaybackActive(false);

            // 3. RecordingEngine.State.RECORDING blocks in-app messages.
            engine.state = RecordingEngine.State.RECORDING;
            mgr.onActivityResumed(activity);
            assertEquals("RecordingEngine.State.RECORDING must block showTransactionalInAppMessages",
                    0, gateway.inAppMessageCallCount);
            engine.state = RecordingEngine.State.IDLE;

            // 4. umpFormShowing blocks in-app messages.
            adMob.setUmpFormShowingForTesting(true);
            mgr.onActivityResumed(activity);
            assertEquals("umpFormShowing must block showTransactionalInAppMessages",
                    0, gateway.inAppMessageCallCount);
            adMob.setUmpFormShowingForTesting(false);

            // 5. Finishing Activity blocks in-app messages.
            Activity finishingActivity = Robolectric.buildActivity(Activity.class).setup().get();
            finishingActivity.finish();
            assertTrue(finishingActivity.isFinishing());
            mgr.onActivityResumed(finishingActivity);
            assertEquals("Finishing Activity must block showTransactionalInAppMessages",
                    0, gateway.inAppMessageCallCount);

            // Once all guards clear, showTransactionalInAppMessages fires once.
            mgr.onActivityResumed(activity);
            assertEquals("showTransactionalInAppMessages must fire once all guards clear",
                    1, gateway.inAppMessageCallCount);
        } finally {
            adMob.setStudioActive(false);
            adMob.setAudioPlaybackActive(false);
            adMob.setUmpFormShowingForTesting(false);
            engine.state = RecordingEngine.State.IDLE;
        }
    }

    @Test
    public void abandonedPendingSupersededByActiveSubSuppressesPendingDidNotComplete() {
        gateway.subsPurchases = Collections.singletonList(
                pendingSubPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_pending_abandoned"));

        ProEntitlementManager mgr = createManager();
        AtomicInteger didNotCompleteCount = new AtomicInteger(0);
        mgr.addListener(new ProEntitlementManager.EntitlementListener() {
            @Override
            public void onEntitlementChanged(
                    @NonNull ProEntitlementManager.EntitlementSnapshot snapshot) {}

            @Override
            public void onPendingPaymentDidNotComplete() {
                didNotCompleteCount.incrementAndGet();
            }
        });

        mgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.PENDING, mgr.getSnapshot().state);
        assertEquals("tok_pending_abandoned", mgr.getSnapshot().pendingPurchaseToken);
        assertEquals(0, didNotCompleteCount.get());

        // User abandons pending purchase and successfully subscribes with a new token.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_sub_superseding", true, true, false, null));
        mgr.refreshPurchasesFromPlay(null);

        ProEntitlementManager.EntitlementSnapshot after = mgr.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING, after.state);
        assertTrue(after.isPro);
        assertNull(after.pendingPurchaseToken);
        assertEquals("Active subscription superseding pending must not emit pending-failed notice",
                0, didNotCompleteCount.get());
    }

    @Test
    public void dismissedRecurringSubTokenSurvivesEncryptedCacheRestart() {
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_life_b02", true));
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_b02", true, true, false, null));

        ProEntitlementManager first = createManager();
        first.preloadAsync(ctx, activity, null);
        assertTrue("Double-bill prompt must initially arm",
                first.getSnapshot().needsCancelRecurringSubPrompt);

        first.acknowledgeCancelRecurringSubPrompt();
        assertFalse("Prompt must dismiss in-memory",
                first.getSnapshot().needsCancelRecurringSubPrompt);

        // Simulate process restart with fresh manager reading encrypted cache + live Play state.
        ProEntitlementManager restarted = createManager();
        restarted.preloadAsync(ctx, activity, null);
        ProEntitlementManager.EntitlementSnapshot afterRestart = restarted.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME, afterRestart.state);
        assertFalse("Dismissed double-bill prompt must stay dismissed across process restart",
                afterRestart.needsCancelRecurringSubPrompt);

        // If recurring sub is later removed and a new recurring sub appears, prompt re-arms.
        gateway.subsPurchases = Collections.emptyList();
        restarted.refreshPurchasesFromPlay(null);
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_b02_new", true, true, false, null));
        restarted.refreshPurchasesFromPlay(null);
        assertTrue("New recurring sub token after cleanup must re-arm double-bill prompt",
                restarted.getSnapshot().needsCancelRecurringSubPrompt);
    }

    @Test
    public void pendingSubSupersededByPurchasedDeltaAndAuthoritativeQueryDoesNotEmitPendingFailed() {
        gateway.subsPurchases = Collections.singletonList(
                pendingSubPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_pending_delta"));

        ProEntitlementManager mgr = createManager();
        AtomicInteger didNotCompleteCount = new AtomicInteger(0);
        mgr.addListener(new ProEntitlementManager.EntitlementListener() {
            @Override
            public void onEntitlementChanged(
                    @NonNull ProEntitlementManager.EntitlementSnapshot snapshot) {}

            @Override
            public void onPendingPaymentDidNotComplete() {
                didNotCompleteCount.incrementAndGet();
            }
        });

        mgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.PENDING, mgr.getSnapshot().state);
        assertFalse(mgr.getSnapshot().isPro);
        assertEquals("tok_pending_delta", mgr.getSnapshot().pendingPurchaseToken);
        assertEquals(0, didNotCompleteCount.get());

        // Superseding PURCHASED subscription delivered via onPurchasesUpdated() (isDeltaUpdate = true).
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(
                        subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_active_delta",
                                true, false, false, null)));

        ProEntitlementManager.EntitlementSnapshot afterDelta = mgr.getSnapshot();
        assertTrue("Purchased delta must unlock Pro", afterDelta.isPro);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING, afterDelta.state);
        assertNull("Superseded pending token must be cleared on purchased delta",
                afterDelta.pendingPurchaseToken);
        assertEquals(0, didNotCompleteCount.get());

        // Subsequent authoritative queryPurchases where the old pending token is absent.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_active_delta",
                        true, true, false, null));
        mgr.refreshPurchasesFromPlay(null);

        ProEntitlementManager.EntitlementSnapshot afterQuery = mgr.getSnapshot();
        assertTrue(afterQuery.isPro);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING, afterQuery.state);
        assertNull(afterQuery.pendingPurchaseToken);
        assertEquals("Authoritative query after superseded pending delta must not emit pending-failed notice",
                0, didNotCompleteCount.get());
    }

    @Test
    public void launchPurchaseWithUnknownSkuReturnsDeveloperErrorWithoutSuppressingAppOpen() {
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertFalse(AdMobManager.get(ctx).isSuppressNextAppOpenForTesting());

        BillingGateway.GatewayResult res =
                mgr.launchPurchase(activity, "com.takeone.studio.unknown_sku");
        assertEquals(BillingClient.BillingResponseCode.DEVELOPER_ERROR, res.responseCode);
        assertFalse("Unknown SKU must not suppress App Open ads",
                AdMobManager.get(ctx).isSuppressNextAppOpenForTesting());
    }

    @Test
    public void synchronousRuntimeExceptionInLaunchPurchaseFlowClearsAppOpenSuppressionAndDeferredState() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_orig", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertTrue(mgr.isPro());

        // Launch Annual -> Monthly (DEFERRED downgrade) while launchPurchaseFlow throws synchronously.
        gateway.throwOnceOnLaunchPurchaseFlow = true;
        BillingGateway.GatewayResult res =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_MONTHLY);
        assertEquals(BillingClient.BillingResponseCode.ERROR, res.responseCode);
        assertFalse("clearSuppressNextAppOpen must run when launchPurchaseFlow throws synchronously",
                AdMobManager.get(ctx).isSuppressNextAppOpenForTesting());

        // Subsequent unrelated Annual token update must NOT be mistaken for a committed DEFERRED downgrade.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(
                        subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_renewed",
                                true, false, false, null)));
        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertNull("In-flight deferred target SKU must be cleared when launchPurchaseFlow throws",
                snap.scheduledDeferredTargetSku);
        assertNull("In-flight deferred token must be cleared when launchPurchaseFlow throws",
                snap.scheduledDeferredForToken);
    }

    @Test
    public void deferredDowngradeEmptyPurchasesUpdatedAdoptsRotatedTokenOnSubsequentSubsQuery() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_orig", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        BillingGateway.GatewayResult launchRes =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_MONTHLY);
        assertTrue(launchRes.isOk());
        assertEquals(BillingGateway.ReplacementPlanMode.DEFERRED, gateway.lastReplacementMode);

        // Next queryPurchases(SUBS) triggered by empty onPurchasesUpdated returns a rotated token on SKU_ANNUAL.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_rotated", true, false, false, null));
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.emptyList());

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals("scheduledDeferredTargetSku must remain SKU_MONTHLY after token adoption",
                ProSkuCatalog.SKU_MONTHLY, snap.scheduledDeferredTargetSku);
        assertEquals("scheduledDeferredForToken must adopt the rotated token",
                "tok_ann_rotated", snap.scheduledDeferredForToken);

        // Adopted token must be persisted across offline restart.
        gateway.failConnection = true;
        ProEntitlementManager restarted = createManager();
        restarted.preloadAsync(ctx, activity, null);
        assertEquals(ProSkuCatalog.SKU_MONTHLY,
                restarted.getSnapshot().scheduledDeferredTargetSku);
        assertEquals("tok_ann_rotated",
                restarted.getSnapshot().scheduledDeferredForToken);
    }

    @Test
    public void deferredDowngradeEmptyPurchasesUpdatedAdoptsRotatedTokenAcrossColdRestart() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_orig", true, true, false, null));
        ProEntitlementManager first = createManager();
        first.preloadAsync(ctx, activity, null);

        BillingGateway.GatewayResult launchRes =
                first.launchPurchase(activity, ProSkuCatalog.SKU_MONTHLY);
        assertTrue(launchRes.isOk());
        assertEquals(BillingGateway.ReplacementPlanMode.DEFERRED, gateway.lastReplacementMode);

        // Simulate process death before the follow-up SUBS query succeeds after empty onPurchasesUpdated.
        gateway.subsQueryResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "offline");
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.emptyList());

        assertEquals(ProSkuCatalog.SKU_MONTHLY, first.getSnapshot().scheduledDeferredTargetSku);
        assertEquals("tok_ann_orig", first.getSnapshot().scheduledDeferredForToken);

        // Simulate cold restart: fresh manager restores persisted scheduledDeferredAwaitingTokenAdoption,
        // then live SUBS query returns active Annual with a rotated purchaseToken.
        gateway.subsQueryResultOverride = null;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_rotated_cold", true, false, false, null));
        ProEntitlementManager restarted = createManager();
        restarted.preloadAsync(ctx, activity, null);

        ProEntitlementManager.EntitlementSnapshot snap = restarted.getSnapshot();
        assertEquals("scheduledDeferredTargetSku must survive cold restart and rotated token adoption",
                ProSkuCatalog.SKU_MONTHLY, snap.scheduledDeferredTargetSku);
        assertEquals("scheduledDeferredForToken must adopt rotated token after cold restart",
                "tok_ann_rotated_cold", snap.scheduledDeferredForToken);
    }

    @Test
    public void deferredDowngradePreservesTokenAdoptionWhenImmediateQueryReturnsUnrotatedToken() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_orig", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        BillingGateway.GatewayResult launchRes =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_MONTHLY);
        assertTrue(launchRes.isOk());
        assertEquals(BillingGateway.ReplacementPlanMode.DEFERRED, gateway.lastReplacementMode);

        // First SUBS query triggered by empty onPurchasesUpdated(OK, []) still returns the cached
        // pre-rotation token. Adoption flag must remain armed instead of being cleared prematurely.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.emptyList());

        ProEntitlementManager.EntitlementSnapshot afterFirstQuery = mgr.getSnapshot();
        assertEquals("scheduledDeferredTargetSku must remain intact after unrotated query",
                ProSkuCatalog.SKU_MONTHLY, afterFirstQuery.scheduledDeferredTargetSku);
        assertEquals("scheduledDeferredForToken must still hold pre-rotation token",
                "tok_ann_orig", afterFirstQuery.scheduledDeferredForToken);

        // Second SUBS query returns the rotated token from Play; it must be adopted without wiping
        // scheduledDeferredTargetSku.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_rotated_second", true, false, false, null));
        clock.elapsedMs += ProEntitlementManager.RESUME_QUERY_THROTTLE_MS + 1_000L;
        mgr.onActivityResumed(activity);

        ProEntitlementManager.EntitlementSnapshot afterSecondQuery = mgr.getSnapshot();
        assertEquals("scheduledDeferredTargetSku must remain SKU_MONTHLY after delayed token adoption",
                ProSkuCatalog.SKU_MONTHLY, afterSecondQuery.scheduledDeferredTargetSku);
        assertEquals("scheduledDeferredForToken must adopt the rotated token on second query",
                "tok_ann_rotated_second", afterSecondQuery.scheduledDeferredForToken);
    }

    @Test
    public void deferredDowngradeNonEmptyUnrotatedPurchasesUpdatedAdoptsRotatedTokenOnSubsequentSubsQuery() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_old", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        BillingGateway.GatewayResult launchRes =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_MONTHLY);
        assertTrue(launchRes.isOk());
        assertEquals(BillingGateway.ReplacementPlanMode.DEFERRED, gateway.lastReplacementMode);

        // Play returns a non-empty onPurchasesUpdated containing the pre-rotation Annual token.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(
                        subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_old", true, true, false, null)));

        ProEntitlementManager.EntitlementSnapshot afterUpdate = mgr.getSnapshot();
        assertEquals("scheduledDeferredTargetSku must be recorded even when token is unrotated",
                ProSkuCatalog.SKU_MONTHLY, afterUpdate.scheduledDeferredTargetSku);
        assertEquals("scheduledDeferredForToken must hold pre-rotation token until adopted",
                "tok_old", afterUpdate.scheduledDeferredForToken);

        // Subsequent SUBS query returns the rotated token; adoption must update the token
        // without wiping scheduledDeferredTargetSku.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_rotated", true, false, false, null));
        clock.elapsedMs += ProEntitlementManager.RESUME_QUERY_THROTTLE_MS + 1_000L;
        mgr.onActivityResumed(activity);

        ProEntitlementManager.EntitlementSnapshot afterSync = mgr.getSnapshot();
        assertEquals("scheduledDeferredTargetSku must remain SKU_MONTHLY after rotated token adoption",
                ProSkuCatalog.SKU_MONTHLY, afterSync.scheduledDeferredTargetSku);
        assertEquals("scheduledDeferredForToken must adopt tok_rotated",
                "tok_rotated", afterSync.scheduledDeferredForToken);
    }

    @Test
    public void transientAcknowledgeFailureSchedulesBoundedBackoffRetryWithoutResume() {
        gateway.failAcknowledge = true;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ack_backoff_ok", true, false, false, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals("Initial acknowledge attempt must have run once",
                1, gateway.acknowledgeAttemptedTokens.size());
        assertFalse("Token must not be acknowledged after SERVICE_UNAVAILABLE",
                gateway.acknowledgedTokens.contains("tok_ack_backoff_ok"));

        // Allow next acknowledge attempt to succeed and advance main looper by first backoff (5s)
        // without calling onActivityResumed().
        gateway.failAcknowledge = false;
        ShadowLooper.idleMainLooper(
                ProEntitlementManager.ACK_RETRY_DELAYS_MS[0], TimeUnit.MILLISECONDS);

        assertTrue("Scheduled backoff retry must acknowledge token without onActivityResumed()",
                gateway.acknowledgedTokens.contains("tok_ack_backoff_ok"));
        assertEquals("Exactly one retry attempt should be made before success",
                2, gateway.acknowledgeAttemptedTokens.size());

        // Verify retries are strictly capped at 3 attempts per session (5s, 15s, 45s).
        gateway.failAcknowledge = true;
        gateway.acknowledgedTokens.clear();
        gateway.acknowledgeAttemptedTokens.clear();
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ack_backoff_cap", true, false, false, null));

        ProEntitlementManager cappedMgr = createManager();
        cappedMgr.preloadAsync(ctx, activity, null);
        assertEquals(1, gateway.acknowledgeAttemptedTokens.size());

        ShadowLooper.idleMainLooper(5_000L, TimeUnit.MILLISECONDS);
        assertEquals("Retry #1 at 5s", 2, gateway.acknowledgeAttemptedTokens.size());
        ShadowLooper.idleMainLooper(15_000L, TimeUnit.MILLISECONDS);
        assertEquals("Retry #2 at 15s", 3, gateway.acknowledgeAttemptedTokens.size());
        ShadowLooper.idleMainLooper(45_000L, TimeUnit.MILLISECONDS);
        assertEquals("Retry #3 at 45s", 4, gateway.acknowledgeAttemptedTokens.size());
        ShadowLooper.idleMainLooper(120_000L, TimeUnit.MILLISECONDS);
        assertEquals("Retries must be capped at 3 attempts per session",
                4, gateway.acknowledgeAttemptedTokens.size());
    }

    @Test
    public void multiTokenAckSuccessPreservesPendingTokenBackoffRetry() {
        gateway.failAcknowledgeTokens.add("tokA");
        gateway.subsPurchases = Arrays.asList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tokA", true, false, false, null),
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tokB", true, false, false, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        assertTrue("tokB must be acknowledged on initial attempt",
                gateway.acknowledgedTokens.contains("tokB"));
        assertFalse("tokA must remain unacknowledged after SERVICE_UNAVAILABLE",
                gateway.acknowledgedTokens.contains("tokA"));

        // Allow tokA to succeed on the scheduled 5s backoff retry; tokB's OK must NOT cancel it.
        gateway.failAcknowledgeTokens.clear();
        ShadowLooper.idleMainLooper(
                ProEntitlementManager.ACK_RETRY_DELAYS_MS[0], TimeUnit.MILLISECONDS);

        assertTrue("Scheduled 5s backoff retry must still run and acknowledge tokA",
                gateway.acknowledgedTokens.contains("tokA"));
    }

    @Test
    public void transientStartConnectionFailureDuringAckRetryReschedulesNextBackoffAttempt() {
        gateway.failAcknowledge = true;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ack_conn_retry", true, false, false, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals(1, gateway.acknowledgeAttemptedTokens.size());
        assertFalse(gateway.acknowledgedTokens.contains("tok_ack_conn_retry"));

        // Disconnect Play and fail the 5s retry's startConnection() with SERVICE_UNAVAILABLE.
        gateway.ready = false;
        gateway.failConnection = true;
        int connectsBeforeRetry1 = gateway.startConnectionCallCount;
        ShadowLooper.idleMainLooper(
                ProEntitlementManager.ACK_RETRY_DELAYS_MS[0], TimeUnit.MILLISECONDS);
        assertEquals("5s retry must attempt startConnection()",
                connectsBeforeRetry1 + 1, gateway.startConnectionCallCount);
        assertFalse(gateway.acknowledgedTokens.contains("tok_ack_conn_retry"));

        // Restore connection and allow ack to succeed on the 15s backoff retry.
        gateway.failConnection = false;
        gateway.failAcknowledge = false;
        ShadowLooper.idleMainLooper(
                ProEntitlementManager.ACK_RETRY_DELAYS_MS[1], TimeUnit.MILLISECONDS);
        assertEquals("15s backoff retry must be re-scheduled after transient startConnection() failure",
                connectsBeforeRetry1 + 2, gateway.startConnectionCallCount);
        assertTrue("Pending token must be acknowledged once reconnection succeeds",
                gateway.acknowledgedTokens.contains("tok_ack_conn_retry"));
    }

    @Test
    public void legacyServiceTimeoutMinusThreeIsTransientAndSchedulesAckBackoffRetry() {
        assertTrue("Legacy Play Billing SERVICE_TIMEOUT (-3) must be treated as transient",
                ProEntitlementManager.isTransientAckFailure(-3));

        gateway.acknowledgeResultOverride = BillingGateway.GatewayResult.of(-3, "legacy SERVICE_TIMEOUT");
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ack_legacy_timeout", true, false, false, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals("Initial acknowledge attempt must have run once",
                1, gateway.acknowledgeAttemptedTokens.size());
        assertFalse("Token must remain unacknowledged after legacy -3 timeout",
                gateway.acknowledgedTokens.contains("tok_ack_legacy_timeout"));

        // Clear override and advance main looper by first backoff delay (5s); retry must succeed.
        gateway.acknowledgeResultOverride = null;
        ShadowLooper.idleMainLooper(
                ProEntitlementManager.ACK_RETRY_DELAYS_MS[0], TimeUnit.MILLISECONDS);

        assertEquals("Backoff retry must run after legacy -3 timeout",
                2, gateway.acknowledgeAttemptedTokens.size());
        assertTrue("Pending token must be acknowledged on backoff retry after -3 timeout",
                gateway.acknowledgedTokens.contains("tok_ack_legacy_timeout"));
    }

    @Test
    public void nonAuthoritativeSubsDeltaDoesNotClearDismissedRecurringSubTokenForLifetimeUser() {
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_life_delta", true));
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_delta", true, true, false, null));

        ProEntitlementManager first = createManager();
        first.preloadAsync(ctx, activity, null);
        assertTrue(first.getSnapshot().needsCancelRecurringSubPrompt);

        first.acknowledgeCancelRecurringSubPrompt();
        assertFalse(first.getSnapshot().needsCancelRecurringSubPrompt);

        // Cold-restart offline so lastSubsPurchases is null while cached Lifetime +
        // dismissedRecurringSubToken ("tok_mon_delta") are restored from encrypted cache.
        gateway.failConnection = true;
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME, mgr.getSnapshot().state);

        // Emit a partial non-authoritative SUBS delta (isDeltaUpdate == true) containing only
        // a non-auto-renewing sub; dismissedRecurringSubToken must NOT be cleared.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(
                        subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_canceled_delta",
                                false, true, false, null)));
        assertFalse("Partial SUBS delta must not clear dismissedRecurringSubToken",
                mgr.getSnapshot().needsCancelRecurringSubPrompt);

        // Subsequent authoritative refresh returning the same recurring sub must keep prompt dismissed.
        gateway.failConnection = false;
        mgr.refreshPurchasesFromPlay(null);
        assertFalse("Prompt must stay dismissed after partial SUBS delta + authoritative refresh",
                mgr.getSnapshot().needsCancelRecurringSubPrompt);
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
    public void coldStartSuspendedConfirmationTriggersTransactionalInAppMessages() {
        LifecycleTestActivity resumedActivity =
                Robolectric.buildActivity(LifecycleTestActivity.class)
                        .create().start().resume().get();
        resumedActivity.setLifecycleState(Lifecycle.State.RESUMED);

        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_cold_suspended", true, true, true, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, resumedActivity, null);
        ShadowLooper.idleMainLooper();

        assertEquals(ProEntitlementManager.EntitlementState.SUSPENDED, mgr.getSnapshot().state);
        assertEquals("Cold-start SUSPENDED confirmation must trigger transactional in-app messages when resumed",
                1, gateway.inAppMessageCallCount);
    }

    @Test
    public void coldStartSuspendedConfirmationSkipsTransactionalInAppMessagesWhenActivityStopped() {
        LifecycleTestActivity stoppedActivity =
                Robolectric.buildActivity(LifecycleTestActivity.class)
                        .create().start().get();
        stoppedActivity.setLifecycleState(Lifecycle.State.CREATED);

        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_cold_suspended_bg", true, true, true, null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, stoppedActivity, null);
        ShadowLooper.idleMainLooper();

        assertEquals(ProEntitlementManager.EntitlementState.SUSPENDED, mgr.getSnapshot().state);
        assertEquals("Backgrounded/stopped Activity must not trigger async cold-start transactional in-app messages",
                0, gateway.inAppMessageCallCount);

        // Once the Activity actually resumes, onActivityResumed triggers transactional in-app messages.
        stoppedActivity.setLifecycleState(Lifecycle.State.STARTED);
        mgr.onActivityResumed(stoppedActivity);
        assertEquals("Subsequent onActivityResumed must trigger transactional in-app messages",
                1, gateway.inAppMessageCallCount);
    }

    @Test
    public void showTransactionalInAppMessagesLaunchFailureRestores24hThrottle() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_iam_launch_fail", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        gateway.failLaunchOnceOnInAppMessage = true;
        mgr.onActivityResumed(activity);
        assertEquals(1, gateway.inAppMessageCallCount);
        assertFalse("AdMob billing in-app message flag must be cleared on launch failure",
                AdMobManager.get(ctx).isBillingInAppMessageShowingActive());

        // Immediate retry within 24h must be allowed because throttle timestamp was restored.
        clock.elapsedMs += 1_000L;
        mgr.onActivityResumed(activity);
        assertEquals("Restored 24h throttle must allow immediate retry after non-OK launch failure",
                2, gateway.inAppMessageCallCount);
    }

    @Test
    public void selectBestSubscriptionOfferSkipsEmptyOfferToken() throws Exception {
        Constructor<ProductDetails> ctor = ProductDetails.class.getDeclaredConstructor(String.class);
        ctor.setAccessible(true);

        String annualJson = "{"
                + "\"productId\":\"takeone_pro_annual\","
                + "\"type\":\"subs\","
                + "\"title\":\"TakeOne Pro Annual\","
                + "\"name\":\"TakeOne Pro Annual\","
                + "\"description\":\"Annual\","
                + "\"subscriptionOfferDetails\":["
                + "  {\"basePlanId\":\"annual-base\",\"offerId\":\"free-trial\",\"offerIdToken\":\"\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"Free\",\"priceAmountMicros\":0,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P7D\","
                + "      \"billingCycleCount\":1,\"recurrenceMode\":2}]},"
                + "  {\"basePlanId\":\"annual-base\",\"offerIdToken\":\"tok_valid_annual\","
                + "   \"offerTags\":[],\"pricingPhases\":["
                + "     {\"formattedPrice\":\"$29.99\",\"priceAmountMicros\":29990000,"
                + "      \"priceCurrencyCode\":\"USD\",\"billingPeriod\":\"P1Y\","
                + "      \"billingCycleCount\":0,\"recurrenceMode\":1}]}"
                + "]}";
        ProductDetails pd = ctor.newInstance(annualJson);
        ProductDetails.SubscriptionOfferDetails selected =
                ProSkuCatalog.selectBestSubscriptionOffer(pd);
        assertNotNull("Expected valid subscription offer to be selected", selected);
        assertEquals("Offer with empty offerToken must be skipped",
                "tok_valid_annual", selected.getOfferToken());
    }

    @Test
    public void clearedDismissedRecurringSubTokenPersistsDuringPreserveCachedLifetimeBranch() {
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_life_f05", true));
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_f05", true, true, false, null));

        ProEntitlementManager first = createManager();
        first.preloadAsync(ctx, activity, null);
        assertTrue(first.getSnapshot().needsCancelRecurringSubPrompt);

        first.acknowledgeCancelRecurringSubPrompt();
        assertFalse(first.getSnapshot().needsCancelRecurringSubPrompt);

        // Transient INAPP failure enters preserveCachedLifetime while SUBS reports no recurring sub.
        gateway.inAppQueryResultOverride = BillingGateway.GatewayResult.of(
                BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "inapp offline");
        gateway.subsPurchases = Collections.emptyList();
        first.refreshPurchasesFromPlay(null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                first.getSnapshot().state);
        assertFalse(first.getSnapshot().needsCancelRecurringSubPrompt);

        // After cold restart, if the recurring sub token reappears, the prompt must re-arm
        // because clearing dismissedRecurringSubToken was persisted to the encrypted cache.
        gateway.inAppQueryResultOverride = null;
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_f05", true, true, false, null));
        ProEntitlementManager restarted = createManager();
        restarted.preloadAsync(ctx, activity, null);

        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                restarted.getSnapshot().state);
        assertTrue("Cleared dismissedRecurringSubToken must persist across preserveCachedLifetime restart",
                restarted.getSnapshot().needsCancelRecurringSubPrompt);
    }

    @Test
    public void showTransactionalInAppMessagesSuppressedWhileTrackedModalDialogIsShowing() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_modal_guard_sub", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals(0, gateway.inAppMessageCallCount);

        Dialog modal = new Dialog(activity);
        PaneModalHelper.centerOverPane(modal, (View) null, false);
        modal.show();
        try {
            assertTrue("Tracked raw Dialog must register as an active modal",
                    AdMobManager.hasShowingModal(activity));
            mgr.onActivityResumed(activity);
            assertEquals("Tracked raw Dialog must suppress showTransactionalInAppMessages",
                    0, gateway.inAppMessageCallCount);
        } finally {
            if (modal.isShowing()) {
                modal.dismiss();
            }
        }

        assertFalse("Dismissed raw Dialog must clear hasShowingModal",
                AdMobManager.hasShowingModal(activity));
        mgr.onActivityResumed(activity);
        assertEquals("showTransactionalInAppMessages must fire once modal Dialog is dismissed",
                1, gateway.inAppMessageCallCount);
    }

    @Test
    public void deferredDowngradeTokenAdoptionSucceedsWithinThirtyMinuteWindow() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_orig", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        BillingGateway.GatewayResult launchRes =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_MONTHLY);
        assertTrue(launchRes.isOk());
        assertEquals(BillingGateway.ReplacementPlanMode.DEFERRED, gateway.lastReplacementMode);

        // Empty onPurchasesUpdated arms scheduledDeferredAwaitingTokenAdoption while SUBS still
        // returns the pre-rotation token.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.emptyList());
        assertEquals(ProSkuCatalog.SKU_MONTHLY, mgr.getSnapshot().scheduledDeferredTargetSku);
        assertEquals("tok_ann_orig", mgr.getSnapshot().scheduledDeferredForToken);

        // Advance clock to just inside the 30-minute adoption window (29m59s).
        long deltaMs = ProEntitlementManager.DEFERRED_TOKEN_ADOPTION_WINDOW_MS - 1_000L;
        clock.epochMs += deltaMs;
        clock.elapsedMs += deltaMs;

        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_rotated_within_window",
                        true, false, false, null));
        mgr.onActivityResumed(activity);

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertEquals("Rotated token within 30-minute window must preserve scheduledDeferredTargetSku",
                ProSkuCatalog.SKU_MONTHLY, snap.scheduledDeferredTargetSku);
        assertEquals("Rotated token within 30-minute window must be adopted",
                "tok_ann_rotated_within_window", snap.scheduledDeferredForToken);
    }

    @Test
    public void deferredDowngradeTokenAdoptionExpiresAfterThirtyMinutesAndClearsStaleDowngrade() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_orig", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        BillingGateway.GatewayResult launchRes =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_MONTHLY);
        assertTrue(launchRes.isOk());
        assertEquals(BillingGateway.ReplacementPlanMode.DEFERRED, gateway.lastReplacementMode);

        // Empty onPurchasesUpdated arms scheduledDeferredAwaitingTokenAdoption while SUBS still
        // returns the pre-rotation token.
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.emptyList());
        assertEquals(ProSkuCatalog.SKU_MONTHLY, mgr.getSnapshot().scheduledDeferredTargetSku);
        assertEquals("tok_ann_orig", mgr.getSnapshot().scheduledDeferredForToken);

        // Advance clock past the 30-minute adoption window (30m01s).
        long deltaMs = ProEntitlementManager.DEFERRED_TOKEN_ADOPTION_WINDOW_MS + 1_000L;
        clock.epochMs += deltaMs;
        clock.elapsedMs += deltaMs;

        // A later token change after window expiry must clear the stale scheduled downgrade
        // instead of adopting the new token.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_after_expiry",
                        true, false, false, null));
        mgr.onActivityResumed(activity);

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertNull("Expired adoption window must clear stale scheduledDeferredTargetSku",
                snap.scheduledDeferredTargetSku);
        assertNull("Expired adoption window must clear stale scheduledDeferredForToken",
                snap.scheduledDeferredForToken);

        // Cleared state must persist across offline restart.
        gateway.failConnection = true;
        ProEntitlementManager restarted = createManager();
        restarted.preloadAsync(ctx, activity, null);
        assertNull(restarted.getSnapshot().scheduledDeferredTargetSku);
        assertNull(restarted.getSnapshot().scheduledDeferredForToken);
    }

    @Test
    public void inFlightDeferredStateExpiresAfterFiveMinuteTtlInHandlePurchasesUpdated() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_orig", true, true, false, null));
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        BillingGateway.GatewayResult launchRes =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_MONTHLY);
        assertTrue(launchRes.isOk());
        assertEquals(BillingGateway.ReplacementPlanMode.DEFERRED, gateway.lastReplacementMode);

        // Simulate a killed ProxyBillingActivity where onPurchasesUpdated never arrived in time;
        // advance elapsedRealtime past the 5-minute TTL before a later unrelated update arrives.
        long deltaMs = ProEntitlementManager.IN_FLIGHT_DEFERRED_TTL_MS + 1_000L;
        clock.elapsedMs += deltaMs;
        clock.epochMs += deltaMs;

        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(
                        subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_orig",
                                true, true, false, null)));

        ProEntitlementManager.EntitlementSnapshot snap = mgr.getSnapshot();
        assertNull("Expired in-flight deferred target must be discarded in handlePurchasesUpdated",
                snap.scheduledDeferredTargetSku);
        assertNull("Expired in-flight deferred token must not be persisted",
                snap.scheduledDeferredForToken);
    }

    @Test
    public void monthlyToAnnualPlanSwitchNeverSubmitsTrialOfferTokenWhenBasePlanTokenNull() {
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_month_active",
                        true, true, false, null));
        gateway.customProductOffers = Arrays.asList(
                new BillingGateway.ProductOfferInfo(
                        ProSkuCatalog.SKU_MONTHLY,
                        BillingClient.ProductType.SUBS,
                        "Monthly",
                        "Monthly Pro",
                        "offer_monthly_base",
                        ProSkuCatalog.BASE_PLAN_MONTHLY,
                        null,
                        "$4.99",
                        4_990_000L,
                        "USD",
                        "P1M",
                        false,
                        null,
                        false,
                        null,
                        null,
                        0,
                        "offer_monthly_base"),
                new BillingGateway.ProductOfferInfo(
                        ProSkuCatalog.SKU_ANNUAL,
                        BillingClient.ProductType.SUBS,
                        "Annual",
                        "Annual Pro",
                        "offer_annual_free_trial",
                        ProSkuCatalog.BASE_PLAN_ANNUAL,
                        "free_trial_7d",
                        "$39.99",
                        39_990_000L,
                        "USD",
                        "P1Y",
                        true,
                        "P7D",
                        false,
                        null,
                        null,
                        0,
                        null));

        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);

        BillingGateway.GatewayResult launchRes =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_ANNUAL);
        assertTrue(launchRes.isOk());
        assertEquals(BillingGateway.ReplacementPlanMode.WITH_TIME_PRORATION,
                gateway.lastReplacementMode);
        assertNull("Monthly -> Annual replacement must never submit a trial offerToken when basePlanOfferToken is null",
                gateway.lastOfferToken);

        // When basePlanOfferToken IS present alongside a trial offer, pass the basePlanOfferToken.
        gateway.customProductOffers = Collections.singletonList(
                new BillingGateway.ProductOfferInfo(
                        ProSkuCatalog.SKU_ANNUAL,
                        BillingClient.ProductType.SUBS,
                        "Annual",
                        "Annual Pro",
                        "offer_annual_free_trial",
                        ProSkuCatalog.BASE_PLAN_ANNUAL,
                        "free_trial_7d",
                        "$39.99",
                        39_990_000L,
                        "USD",
                        "P1Y",
                        true,
                        "P7D",
                        false,
                        null,
                        null,
                        0,
                        "offer_annual_base_only"));
        mgr.refreshCatalog();
        BillingGateway.GatewayResult launchResWithBase =
                mgr.launchPurchase(activity, ProSkuCatalog.SKU_ANNUAL);
        assertTrue(launchResWithBase.isOk());
        assertEquals("offer_annual_base_only", gateway.lastOfferToken);
    }

    @Test
    public void staleInFlightQueryPurchasesDoesNotDemoteOrPrunePendingAckAfterPurchasesUpdated()
            throws Exception {
        ProEntitlementManager mgr = createManager();
        mgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.FREE, mgr.getSnapshot().state);

        // Start a restore/sync query whose SUBS & INAPP responses stay in-flight.
        gateway.deferQueryPurchases = true;
        gateway.failAcknowledge = true;
        final boolean[] restoreCallbackFired = {false};
        final boolean[] restoreProFlag = {false};
        final int[] restoreErrCode = {-1};
        mgr.restorePurchases((restoredPro, snapshot, errorResponseCode) -> {
            restoreCallbackFired[0] = true;
            restoreProFlag[0] = restoredPro;
            restoreErrCode[0] = errorResponseCode;
        });
        assertNotNull("SUBS query should be in-flight", gateway.pendingDeferredSubsQueryCallback);
        assertNotNull("INAPP query should be in-flight", gateway.pendingDeferredInAppQueryCallback);

        // Newer live purchase arrives via PurchasesUpdatedListener while query is still in-flight.
        BillingGateway.PurchaseSnapshot newSub = subPurchase(
                ProSkuCatalog.SKU_ANNUAL, "tok_fresh_purchase", true, false, false, null);
        gateway.emitPurchasesUpdated(
                BillingGateway.GatewayResult.ok(),
                Collections.singletonList(newSub));

        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                mgr.getSnapshot().state);
        assertTrue(mgr.isPro());
        assertEquals("tok_fresh_purchase", mgr.getSnapshot().activePurchaseToken);

        Field pendingAckField = ProEntitlementManager.class.getDeclaredField("pendingAckTokens");
        pendingAckField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Set<String> pendingAckBefore = (Set<String>) pendingAckField.get(mgr);
        assertNotNull(pendingAckBefore);
        assertTrue("Unacknowledged token must be queued in pendingAckTokens",
                pendingAckBefore.contains("tok_fresh_purchase"));

        // Older in-flight query now returns OK with empty lists -> must be discarded as stale,
        // without demoting to FREE or pruning pendingAckTokens, while still completing callback.
        gateway.completeDeferredQueries(
                BillingGateway.GatewayResult.ok(), Collections.emptyList(),
                BillingGateway.GatewayResult.ok(), Collections.emptyList());

        assertTrue("restorePurchases callback must still fire so callers never hang",
                restoreCallbackFired[0]);
        assertTrue("restorePurchases callback must reflect current Pro state",
                restoreProFlag[0]);
        assertEquals(BillingClient.BillingResponseCode.OK, restoreErrCode[0]);
        assertEquals("Stale empty query must NOT demote active Pro user back to FREE",
                ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                mgr.getSnapshot().state);
        assertTrue(mgr.isPro());
        assertEquals("tok_fresh_purchase", mgr.getSnapshot().activePurchaseToken);
        @SuppressWarnings("unchecked")
        Set<String> pendingAckAfter = (Set<String>) pendingAckField.get(mgr);
        assertNotNull(pendingAckAfter);
        assertTrue("Stale empty query must NOT prune pendingAckTokens",
                pendingAckAfter.contains("tok_fresh_purchase"));
    }

    @Test
    public void loadEncryptedCachePreservesFileAndKeyOnTransientFaultAndWipesOnPermanentCorruption()
            throws Exception {
        // Seed a valid encrypted LIFETIME cache file.
        gateway.inAppPurchases = Collections.singletonList(
                lifetimePurchase("tok_life_f05_cache", true));
        ProEntitlementManager seeder = createManager();
        seeder.preloadAsync(ctx, activity, null);
        assertTrue(seeder.isPro());

        File cacheFile = new File(storageDir, ProEntitlementManager.CACHE_FILE_NAME);
        assertTrue("Encrypted cache file should exist after seeding", cacheFile.exists());

        // Subsequent startups are offline so loadEncryptedCache() outcome is directly observable.
        gateway.failConnection = true;
        gateway.ready = false;

        // 1. Transient RuntimeException: fail closed in memory, preserve file & key.
        cipher.resetKeyCalls = 0;
        cipher.nextDecryptRuntimeException =
                new RuntimeException("Transient KeyStore binder timeout");
        ProEntitlementManager transientMgr = createManager();
        transientMgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.FREE,
                transientMgr.getSnapshot().state);
        assertFalse(transientMgr.isPro());
        assertTrue("Transient RuntimeException must NOT delete pro_entitlement.enc",
                cacheFile.exists());
        assertEquals("Transient RuntimeException must NOT call resetKey()",
                0, cipher.resetKeyCalls);

        // Next startup without fault still recovers the preserved encrypted cache.
        ProEntitlementManager recoveredMgr = createManager();
        recoveredMgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                recoveredMgr.getSnapshot().state);
        assertTrue(recoveredMgr.isPro());

        // 2. AEADBadTagException: fail closed, delete cache file, and reset key.
        cipher.resetKeyCalls = 0;
        cipher.nextDecryptSecurityException = new AEADBadTagException("GCM tag mismatch");
        ProEntitlementManager badTagMgr = createManager();
        badTagMgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.FREE, badTagMgr.getSnapshot().state);
        assertFalse(badTagMgr.isPro());
        assertFalse("AEADBadTagException must delete pro_entitlement.enc", cacheFile.exists());
        assertEquals("AEADBadTagException must call resetKey()", 1, cipher.resetKeyCalls);

        // 3. InvalidKeyException: fail closed, delete cache file, and reset key.
        try (FileOutputStream fos = new FileOutputStream(cacheFile)) {
            fos.write("RE_SEEDED_BLOB".getBytes(StandardCharsets.UTF_8));
        }
        assertTrue(cacheFile.exists());
        cipher.resetKeyCalls = 0;
        cipher.nextDecryptSecurityException = new InvalidKeyException("Key permanently invalidated");
        ProEntitlementManager invalidKeyMgr = createManager();
        invalidKeyMgr.preloadAsync(ctx, activity, null);
        assertEquals(ProEntitlementManager.EntitlementState.FREE,
                invalidKeyMgr.getSnapshot().state);
        assertFalse(invalidKeyMgr.isPro());
        assertFalse("InvalidKeyException must delete pro_entitlement.enc", cacheFile.exists());
        assertEquals("InvalidKeyException must call resetKey()", 1, cipher.resetKeyCalls);
    }

    // ---- Test Doubles ----

    private static final class FakeClock implements ProEntitlementManager.ClockProvider {
        long epochMs;
        long elapsedMs;
        int bootCount;
        int elapsedCalls;
        int bootCountCalls;

        FakeClock(long epochMs, long elapsedMs, int bootCount) {
            this.epochMs = epochMs;
            this.elapsedMs = elapsedMs;
            this.bootCount = bootCount;
        }

        @Override public long currentTimeMillis() { return epochMs; }
        @Override public long elapsedRealtimeMillis() { elapsedCalls++; return elapsedMs; }
        @Override public int bootCount() { bootCountCalls++; return bootCount; }
    }

    /** Deterministic reversible cipher with magic header to simulate GCM auth failure. */
    private static final class FakeBlobCipher implements ProEntitlementManager.BlobCipher {
        private static final byte[] MAGIC = new byte[]{0x54, 0x4F, 0x32, 0x01};
        boolean throwProviderExceptionOnDecrypt = false;
        boolean throwOnceOnEncrypt = false;
        @Nullable GeneralSecurityException nextEncryptSecurityException = null;
        @Nullable RuntimeException nextEncryptRuntimeException = null;
        @Nullable GeneralSecurityException nextDecryptSecurityException = null;
        @Nullable RuntimeException nextDecryptRuntimeException = null;
        int encryptAttempts = 0;
        int resetKeyCalls = 0;
        @Nullable volatile CountDownLatch onDecryptStartLatch;
        @Nullable volatile CountDownLatch allowDecryptFinishLatch;

        @NonNull
        @Override
        public byte[] encrypt(@NonNull byte[] plaintext) throws GeneralSecurityException {
            encryptAttempts++;
            if (nextEncryptRuntimeException != null) {
                RuntimeException err = nextEncryptRuntimeException;
                nextEncryptRuntimeException = null;
                throw err;
            }
            if (nextEncryptSecurityException != null) {
                GeneralSecurityException err = nextEncryptSecurityException;
                nextEncryptSecurityException = null;
                throw err;
            }
            if (throwOnceOnEncrypt) {
                throwOnceOnEncrypt = false;
                throw new InvalidKeyException("Simulated Keystore key invalidation");
            }
            byte[] out = new byte[MAGIC.length + plaintext.length];
            System.arraycopy(MAGIC, 0, out, 0, MAGIC.length);
            for (int i = 0; i < plaintext.length; i++) {
                out[MAGIC.length + i] = (byte) (plaintext[i] ^ 0x5A);
            }
            return out;
        }

        @NonNull
        @Override
        public byte[] decrypt(@NonNull byte[] ciphertext) throws GeneralSecurityException {
            CountDownLatch startLatch = onDecryptStartLatch;
            if (startLatch != null) {
                startLatch.countDown();
            }
            CountDownLatch proceedLatch = allowDecryptFinishLatch;
            if (proceedLatch != null) {
                try {
                    proceedLatch.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (nextDecryptRuntimeException != null) {
                RuntimeException err = nextDecryptRuntimeException;
                nextDecryptRuntimeException = null;
                throw err;
            }
            if (nextDecryptSecurityException != null) {
                GeneralSecurityException err = nextDecryptSecurityException;
                nextDecryptSecurityException = null;
                throw err;
            }
            if (throwProviderExceptionOnDecrypt) {
                throw new ProviderException("Simulated AndroidKeyStore failure");
            }
            if (ciphertext.length < MAGIC.length) {
                throw new IllegalArgumentException("Truncated");
            }
            for (int i = 0; i < MAGIC.length; i++) {
                if (ciphertext[i] != MAGIC[i]) {
                    throw new AEADBadTagException("Bad GCM tag / corrupted blob");
                }
            }
            byte[] plain = new byte[ciphertext.length - MAGIC.length];
            for (int i = 0; i < plain.length; i++) {
                plain[i] = (byte) (ciphertext[MAGIC.length + i] ^ 0x5A);
            }
            return plain;
        }

        @Override
        public void resetKey() {
            resetKeyCalls++;
        }
    }

    private static final class FakeBillingGateway implements BillingGateway {
        boolean failConnection = false;
        boolean deferConnection = false;
        boolean deferQueryPurchases = false;
        boolean throwOnceOnStartConnection = false;
        boolean failAcknowledge = false;
        boolean deferAcknowledge = false;
        boolean throwOnceOnAcknowledge = false;
        boolean ready = false;
        int startConnectionCallCount = 0;
        @Nullable ConnectionListener pendingDeferredConnectionListener;
        @Nullable PurchasesCallback pendingDeferredSubsQueryCallback;
        @Nullable PurchasesCallback pendingDeferredInAppQueryCallback;
        @Nullable String pendingDeferredAckToken;
        @Nullable AcknowledgeCallback pendingDeferredAckCallback;
        boolean inAppMessageStatusUpdated = false;
        boolean throwOnceOnInAppMessage = false;
        boolean failLaunchOnceOnInAppMessage = false;
        boolean throwOnceOnLaunchPurchaseFlow = false;
        List<PurchaseSnapshot> subsPurchases = Collections.emptyList();
        List<PurchaseSnapshot> inAppPurchases = Collections.emptyList();
        @Nullable GatewayResult setupResultOverride;
        @Nullable GatewayResult subsQueryResultOverride;
        @Nullable GatewayResult inAppQueryResultOverride;
        @Nullable GatewayResult acknowledgeResultOverride;
        final List<String> acknowledgedTokens = new ArrayList<>();
        final List<String> acknowledgeAttemptedTokens = new ArrayList<>();
        final List<String> failAcknowledgeTokens = new ArrayList<>();
        int queryPurchasesCallCount = 0;
        int inAppMessageCallCount = 0;
        @Nullable PurchasesListener listener;
        @Nullable GatewayResult launchResultOverride;
        @Nullable List<ProductOfferInfo> customProductOffers;
        @Nullable String lastOfferToken;
        @Nullable String lastOldPurchaseToken;
        @Nullable String lastOldProductId;
        @Nullable ReplacementPlanMode lastReplacementMode;

        @Override
        public void setPurchasesUpdatedListener(@Nullable PurchasesListener listener) {
            this.listener = listener;
        }

        @Override
        public void startConnection(@NonNull ConnectionListener listener) {
            startConnectionCallCount++;
            if (throwOnceOnStartConnection) {
                throwOnceOnStartConnection = false;
                throw new RuntimeException("Simulated synchronous startConnection failure");
            }
            if (deferConnection) {
                pendingDeferredConnectionListener = listener;
                return;
            }
            if (setupResultOverride != null) {
                ready = setupResultOverride.isOk();
                listener.onSetupFinished(setupResultOverride);
            } else if (failConnection) {
                ready = false;
                listener.onSetupFinished(GatewayResult.of(
                        BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "offline"));
            } else {
                ready = true;
                listener.onSetupFinished(GatewayResult.ok());
            }
        }

        @Override public boolean isReady() { return ready && !failConnection; }
        @Override public boolean isSubscriptionsSupported() { return isReady(); }

        @Override
        public void queryProductDetails(@NonNull String productType,
                                        @NonNull List<String> productIds,
                                        @NonNull ProductDetailsCallback callback) {
            if (customProductOffers != null) {
                List<ProductOfferInfo> filtered = new ArrayList<>();
                for (ProductOfferInfo info : customProductOffers) {
                    if (productType.equals(info.productType)
                            && productIds.contains(info.productId)) {
                        filtered.add(info);
                    }
                }
                callback.onProductDetailsResult(GatewayResult.ok(), filtered);
                return;
            }
            List<ProductOfferInfo> offers = new ArrayList<>();
            for (String id : productIds) {
                offers.add(new ProductOfferInfo(
                        id, productType, id, id, "offer_" + id,
                        ProSkuCatalog.expectedBasePlanId(id), null,
                        "$4.99", 4_990_000L, "USD",
                        ProSkuCatalog.SKU_ANNUAL.equals(id) ? "P1Y" : "P1M",
                        false, null, false, null, null, 0));
            }
            callback.onProductDetailsResult(GatewayResult.ok(), offers);
        }

        @Override
        public void queryPurchases(@NonNull String productType,
                                   @NonNull PurchasesCallback callback) {
            queryPurchasesCallCount++;
            if (deferQueryPurchases) {
                if (BillingClient.ProductType.SUBS.equals(productType)) {
                    pendingDeferredSubsQueryCallback = callback;
                } else {
                    pendingDeferredInAppQueryCallback = callback;
                }
                return;
            }
            if (BillingClient.ProductType.SUBS.equals(productType)) {
                GatewayResult res = subsQueryResultOverride != null
                        ? subsQueryResultOverride : GatewayResult.ok();
                callback.onPurchasesResult(res, res.isOk() ? subsPurchases : Collections.emptyList());
            } else {
                GatewayResult res = inAppQueryResultOverride != null
                        ? inAppQueryResultOverride : GatewayResult.ok();
                callback.onPurchasesResult(res, res.isOk() ? inAppPurchases : Collections.emptyList());
            }
        }

        @NonNull
        @Override
        public GatewayResult launchPurchaseFlow(@NonNull Activity activity,
                                                @NonNull String productId,
                                                @NonNull String productType,
                                                @Nullable String offerToken,
                                                @Nullable String oldPurchaseToken,
                                                @Nullable String oldProductId,
                                                @NonNull ReplacementPlanMode replacementMode) {
            this.lastOfferToken = offerToken;
            this.lastOldPurchaseToken = oldPurchaseToken;
            this.lastOldProductId = oldProductId;
            this.lastReplacementMode = replacementMode;
            if (throwOnceOnLaunchPurchaseFlow) {
                throwOnceOnLaunchPurchaseFlow = false;
                throw new RuntimeException("Simulated synchronous launchPurchaseFlow failure");
            }
            return launchResultOverride != null ? launchResultOverride : GatewayResult.ok();
        }

        @Override
        public void acknowledgePurchase(@NonNull String purchaseToken,
                                        @NonNull AcknowledgeCallback callback) {
            acknowledgeAttemptedTokens.add(purchaseToken);
            if (throwOnceOnAcknowledge) {
                throwOnceOnAcknowledge = false;
                throw new RuntimeException("Simulated synchronous acknowledgePurchase failure");
            }
            if (deferAcknowledge) {
                pendingDeferredAckToken = purchaseToken;
                pendingDeferredAckCallback = callback;
                return;
            }
            if (acknowledgeResultOverride != null) {
                if (acknowledgeResultOverride.isOk()) {
                    acknowledgedTokens.add(purchaseToken);
                }
                callback.onAcknowledgeResult(acknowledgeResultOverride);
                return;
            }
            if (failAcknowledge || failAcknowledgeTokens.contains(purchaseToken)) {
                callback.onAcknowledgeResult(GatewayResult.of(
                        BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE, "ack failed"));
                return;
            }
            acknowledgedTokens.add(purchaseToken);
            callback.onAcknowledgeResult(GatewayResult.ok());
        }

        @Override
        public void showTransactionalInAppMessages(@NonNull Activity activity,
                                                   @NonNull InAppMessageCallback callback) {
            inAppMessageCallCount++;
            if (throwOnceOnInAppMessage) {
                throwOnceOnInAppMessage = false;
                throw new RuntimeException("Simulated synchronous showTransactionalInAppMessages failure");
            }
            if (failLaunchOnceOnInAppMessage) {
                failLaunchOnceOnInAppMessage = false;
                callback.onInAppMessageLaunchFailed();
                return;
            }
            callback.onInAppMessageResult(inAppMessageStatusUpdated, null);
        }

        @Override
        public void endConnection() {
            ready = false;
        }

        void completeDeferredConnection(@NonNull GatewayResult result) {
            ConnectionListener l = pendingDeferredConnectionListener;
            pendingDeferredConnectionListener = null;
            if (l != null) {
                ready = result.isOk();
                l.onSetupFinished(result);
            }
        }

        void completeDeferredAcknowledge(@NonNull GatewayResult result) {
            AcknowledgeCallback cb = pendingDeferredAckCallback;
            String token = pendingDeferredAckToken;
            pendingDeferredAckCallback = null;
            pendingDeferredAckToken = null;
            if (cb != null) {
                if (result.isOk() && token != null) {
                    acknowledgedTokens.add(token);
                }
                cb.onAcknowledgeResult(result);
            }
        }

        void completeDeferredQueries(@NonNull GatewayResult subsResult,
                                     @NonNull List<PurchaseSnapshot> subsList,
                                     @NonNull GatewayResult inAppResult,
                                     @NonNull List<PurchaseSnapshot> inAppList) {
            PurchasesCallback subsCb = pendingDeferredSubsQueryCallback;
            PurchasesCallback inAppCb = pendingDeferredInAppQueryCallback;
            pendingDeferredSubsQueryCallback = null;
            pendingDeferredInAppQueryCallback = null;
            if (subsCb != null) {
                subsCb.onPurchasesResult(subsResult, subsList);
            }
            if (inAppCb != null) {
                inAppCb.onPurchasesResult(inAppResult, inAppList);
            }
        }

        void emitPurchasesUpdated(@NonNull GatewayResult result,
                                  @NonNull List<PurchaseSnapshot> purchases) {
            if (listener != null) {
                listener.onPurchasesUpdated(result, purchases);
            }
        }
    }
}
