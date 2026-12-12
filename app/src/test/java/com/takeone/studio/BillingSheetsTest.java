package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.os.Looper;
import android.view.View;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ApplicationProvider;

import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.Purchase;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowDialog;

import java.io.File;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;

/**
 * Robolectric UI tests for {@link ProUpgradeSheet} and {@link SettingsAndProSheet}
 * covering all TakeOne Pro entitlement states, dynamic offer rendering, F-01 pending
 * purchase guards for active/suspended subscribers, and listener lifecycle cleanup.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BillingSheetsTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private Context ctx;
    private Activity activity;
    private SheetFakeBillingGateway gateway;
    private SheetFakeClock clock;
    private SheetFakeBlobCipher cipher;
    private File storageDir;
    private final Executor directExecutor = Runnable::run;

    @Before
    public void setUp() throws Exception {
        ctx = ApplicationProvider.getApplicationContext();
        AdMobManager.setTestOverrideAdsEnabled(true);
        AdMobManager.get(ctx).resetForTesting();
        ProEntitlementManager.setInstanceForTesting(null);
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        activity.setTheme(R.style.Theme_TakeOne);
        gateway = new SheetFakeBillingGateway();
        clock = new SheetFakeClock(1_700_000_000_000L, 100_000L, 5);
        cipher = new SheetFakeBlobCipher();
        storageDir = tempFolder.newFolder("billing_sheets_cache");
    }

    @After
    public void tearDown() {
        for (Dialog d : ShadowDialog.getShownDialogs()) {
            if (d != null && d.isShowing()) {
                d.dismiss();
            }
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        ProEntitlementManager.setInstanceForTesting(null);
        AdMobManager.setTestOverrideAdsEnabled(null);
        AdMobManager.get(ctx).resetForTesting();
    }

    private ProEntitlementManager installManagerWithPreload() {
        ProEntitlementManager mgr = ProEntitlementManager.createForTesting(
                ctx, gateway, clock, storageDir, cipher, directExecutor, directExecutor);
        ProEntitlementManager.setInstanceForTesting(mgr);
        mgr.preloadAsync(ctx, activity, null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        return mgr;
    }

    private static List<BillingGateway.ProductOfferInfo> dynamicEuroOffersWithAnnualTrial() {
        BillingGateway.ProductOfferInfo annual = new BillingGateway.ProductOfferInfo(
                ProSkuCatalog.SKU_ANNUAL,
                BillingClient.ProductType.SUBS,
                "Pro Annual",
                "Annual subscription",
                "offer_annual_trial",
                ProSkuCatalog.BASE_PLAN_ANNUAL,
                "trial-7d",
                "€34.99",
                34_990_000L,
                "EUR",
                "P1Y",
                true,
                "P7D",
                false,
                null,
                null,
                0,
                "offer_annual_base");
        BillingGateway.ProductOfferInfo monthly = new BillingGateway.ProductOfferInfo(
                ProSkuCatalog.SKU_MONTHLY,
                BillingClient.ProductType.SUBS,
                "Pro Monthly",
                "Monthly subscription",
                "offer_monthly_base",
                ProSkuCatalog.BASE_PLAN_MONTHLY,
                null,
                "€4.49",
                4_490_000L,
                "EUR",
                "P1M",
                false,
                null,
                false,
                null,
                null,
                0,
                "offer_monthly_base");
        BillingGateway.ProductOfferInfo lifetime = new BillingGateway.ProductOfferInfo(
                ProSkuCatalog.SKU_LIFETIME,
                BillingClient.ProductType.INAPP,
                "Pro Lifetime",
                "One-time unlock",
                null,
                null,
                null,
                "€89.99",
                89_990_000L,
                "EUR",
                null,
                false,
                null,
                false,
                null,
                null,
                0);
        return Arrays.asList(annual, monthly, lifetime);
    }

    private static BillingGateway.PurchaseSnapshot subPurchase(
            @NonNull String sku,
            @NonNull String token,
            boolean autoRenewing,
            boolean acknowledged,
            boolean suspended,
            @Nullable BillingGateway.PendingUpdateSnapshot pendingUpdate) {
        return new BillingGateway.PurchaseSnapshot(
                BillingClient.ProductType.SUBS,
                Collections.singletonList(sku),
                token,
                "GPA.SUB.1",
                1_700_000_000_000L,
                Purchase.PurchaseState.PURCHASED,
                autoRenewing,
                acknowledged,
                suspended,
                pendingUpdate);
    }

    private static BillingGateway.PurchaseSnapshot pendingSubPurchase(
            @NonNull String sku, @NonNull String token) {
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

    private static BillingGateway.PurchaseSnapshot lifetimePurchase(
            @NonNull String token, boolean acknowledged) {
        return new BillingGateway.PurchaseSnapshot(
                BillingClient.ProductType.INAPP,
                Collections.singletonList(ProSkuCatalog.SKU_LIFETIME),
                token,
                "GPA.LIFE.1",
                1_700_000_000_000L,
                Purchase.PurchaseState.PURCHASED,
                false,
                acknowledged,
                false,
                null);
    }

    private static BillingGateway.PurchaseSnapshot pendingLifetimePurchase(@NonNull String token) {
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

    private static String stripBidi(@NonNull CharSequence cs) {
        return cs.toString()
                .replace("\u202A", "")
                .replace("\u202B", "")
                .replace("\u202C", "")
                .replace("\u202D", "")
                .replace("\u202E", "")
                .replace("\u2066", "")
                .replace("\u2067", "")
                .replace("\u2068", "")
                .replace("\u2069", "")
                .replace("\u200E", "")
                .replace("\u200F", "");
    }

    @Test
    public void freeStateRendersDynamicOffersAndSevenDayAnnualTrialCopy() {
        gateway.customProductOffers = dynamicEuroOffersWithAnnualTrial();
        ProEntitlementManager mgr = installManagerWithPreload();
        assertEquals(ProEntitlementManager.EntitlementState.FREE, mgr.getSnapshot().state);

        Dialog upgrade = ProUpgradeSheet.show(activity, null);
        assertNotNull(upgrade);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(View.GONE, upgrade.findViewById(R.id.proStatusBanner).getVisibility());
        assertEquals(View.GONE, upgrade.findViewById(R.id.proLifetimeActiveCard).getVisibility());
        assertEquals(View.VISIBLE, upgrade.findViewById(R.id.proPlansContainer).getVisibility());

        String annualPrice = stripBidi(((TextView) upgrade.findViewById(R.id.proAnnualPrice)).getText());
        String monthlyPrice = stripBidi(((TextView) upgrade.findViewById(R.id.proMonthlyPrice)).getText());
        String lifetimePrice = stripBidi(((TextView) upgrade.findViewById(R.id.proLifetimePrice)).getText());
        assertTrue("Annual price must reflect dynamic EUR offer", annualPrice.contains("€34.99"));
        assertTrue("Monthly price must reflect dynamic EUR offer", monthlyPrice.contains("€4.49"));
        assertTrue("Lifetime price must reflect dynamic EUR offer", lifetimePrice.contains("€89.99"));
        assertFalse("Prices must not be hardcoded USD", annualPrice.contains("$"));

        assertEquals(View.VISIBLE, upgrade.findViewById(R.id.proTrialTimelineBox).getVisibility());
        String ctaText = stripBidi(((TextView) upgrade.findViewById(R.id.proPrimaryCta)).getText());
        assertTrue("Default Annual CTA must show 7-day free trial copy",
                ctaText.contains("7-day") && ctaText.contains("Free Trial"));
        assertTrue(upgrade.findViewById(R.id.proPrimaryCta).isEnabled());
        upgrade.dismiss();

        Dialog settings = SettingsAndProSheet.show(activity, null, null, null);
        assertNotNull(settings);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(activity.getString(R.string.pro_badge_free),
                ((TextView) settings.findViewById(R.id.settingsProStatusBadge)).getText().toString());
        assertEquals(activity.getString(R.string.settings_row_upgrade_title),
                ((TextView) settings.findViewById(R.id.settingsRowUpgradeTitle)).getText().toString());
        assertEquals(View.GONE, settings.findViewById(R.id.settingsRowManageSub).getVisibility());
        settings.dismiss();
    }

    @Test
    public void activeAutoRenewingMonthlyAllowsSwitchToAnnualOrLifetime() {
        gateway.customProductOffers = dynamicEuroOffersWithAnnualTrial();
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_1", true, true, false, null));
        ProEntitlementManager mgr = installManagerWithPreload();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING,
                mgr.getSnapshot().state);

        Dialog upgrade = ProUpgradeSheet.show(activity, null);
        assertNotNull(upgrade);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(View.VISIBLE, upgrade.findViewById(R.id.proMonthlyActiveBadge).getVisibility());
        assertEquals(View.GONE, upgrade.findViewById(R.id.proAnnualActiveBadge).getVisibility());

        // Default selection for Monthly subscriber is Annual -> Switch CTA enabled.
        TextView cta = upgrade.findViewById(R.id.proPrimaryCta);
        assertTrue(cta.isEnabled());
        assertEquals(activity.getString(R.string.pro_cta_switch_plan_fmt,
                activity.getString(R.string.pro_plan_annual_title)),
                cta.getText().toString());

        // Selecting current Monthly plan disables CTA with "Current plan".
        upgrade.findViewById(R.id.proPlanMonthlyCard).performClick();
        assertFalse(cta.isEnabled());
        assertEquals(activity.getString(R.string.pro_cta_current_plan), cta.getText().toString());

        // Selecting Lifetime enables Unlock Lifetime CTA with dynamic price.
        upgrade.findViewById(R.id.proPlanLifetimeCard).performClick();
        assertTrue(cta.isEnabled());
        assertTrue(stripBidi(cta.getText()).contains("€89.99"));
        upgrade.dismiss();

        Dialog settings = SettingsAndProSheet.show(activity, null, null, null);
        assertNotNull(settings);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(activity.getString(R.string.pro_badge_pro),
                ((TextView) settings.findViewById(R.id.settingsProStatusBadge)).getText().toString());
        assertEquals(activity.getString(R.string.settings_row_switch_plans_title),
                ((TextView) settings.findViewById(R.id.settingsRowUpgradeTitle)).getText().toString());
        assertEquals(View.VISIBLE, settings.findViewById(R.id.settingsRowManageSub).getVisibility());
        settings.dismiss();
    }

    @Test
    public void activeCancelingStateShowsCancelingBannerAndManageSub() {
        gateway.customProductOffers = dynamicEuroOffersWithAnnualTrial();
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_cancel", false, true, false, null));
        ProEntitlementManager mgr = installManagerWithPreload();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_CANCELING,
                mgr.getSnapshot().state);

        Dialog upgrade = ProUpgradeSheet.show(activity, null);
        assertNotNull(upgrade);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(View.VISIBLE, upgrade.findViewById(R.id.proStatusBanner).getVisibility());
        assertEquals(activity.getString(R.string.pro_status_canceling_sub),
                ((TextView) upgrade.findViewById(R.id.proStatusBannerText)).getText().toString());
        assertEquals(View.VISIBLE, upgrade.findViewById(R.id.proStatusBannerAction).getVisibility());
        upgrade.dismiss();

        Dialog settings = SettingsAndProSheet.show(activity, null, null, null);
        assertNotNull(settings);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(activity.getString(R.string.pro_status_canceling_sub),
                ((TextView) settings.findViewById(R.id.settingsProStatusSub)).getText().toString());
        assertEquals(View.VISIBLE, settings.findViewById(R.id.settingsRowManageSub).getVisibility());
        settings.dismiss();
    }

    @Test
    public void activeLifetimeBlocksSubscriptionCtasAndWarnsWhenRecurringSubActive() {
        gateway.customProductOffers = dynamicEuroOffersWithAnnualTrial();
        gateway.inAppPurchases = Collections.singletonList(lifetimePurchase("tok_life_1", true));
        ProEntitlementManager mgr = installManagerWithPreload();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME,
                mgr.getSnapshot().state);

        Dialog upgrade = ProUpgradeSheet.show(activity, null);
        assertNotNull(upgrade);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(View.VISIBLE, upgrade.findViewById(R.id.proLifetimeActiveCard).getVisibility());
        assertEquals(View.GONE, upgrade.findViewById(R.id.proPlansContainer).getVisibility());
        assertEquals(View.GONE, upgrade.findViewById(R.id.proPrimaryCta).getVisibility());
        assertEquals(View.GONE, upgrade.findViewById(R.id.proStatusBanner).getVisibility());
        upgrade.dismiss();

        // Now simulate Lifetime + uncancelled auto-renewing subscription.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_still_active", true, true, false, null));
        ProEntitlementManager mgr2 = installManagerWithPreload();
        assertTrue(mgr2.getSnapshot().isLifetime());
        assertTrue(mgr2.getSnapshot().needsCancelRecurringSubPrompt);
        assertEquals(ProSkuCatalog.SKU_ANNUAL, mgr2.getSnapshot().recurringSubSkuToCancel);

        Dialog upgradeWithWarn = ProUpgradeSheet.show(activity, null);
        assertNotNull(upgradeWithWarn);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(View.VISIBLE, upgradeWithWarn.findViewById(R.id.proLifetimeActiveCard).getVisibility());
        assertEquals(View.GONE, upgradeWithWarn.findViewById(R.id.proPlansContainer).getVisibility());
        assertEquals(View.GONE, upgradeWithWarn.findViewById(R.id.proPrimaryCta).getVisibility());
        assertEquals(View.VISIBLE, upgradeWithWarn.findViewById(R.id.proStatusBanner).getVisibility());
        assertEquals(activity.getString(R.string.pro_cancel_recurring_msg),
                ((TextView) upgradeWithWarn.findViewById(R.id.proStatusBannerText)).getText().toString());

        // Cancel-recurring confirmation dialog must be opened automatically.
        Dialog latest = ShadowDialog.getLatestDialog();
        assertNotNull(latest);
        assertTrue(latest.isShowing());
        assertTrue("Expected cancel-recurring confirm dialog distinct from upgrade sheet",
                latest != upgradeWithWarn);
        assertEquals(activity.getString(R.string.pro_cancel_recurring_title),
                ((TextView) latest.findViewById(R.id.dialogTitle)).getText().toString());
        upgradeWithWarn.dismiss();

        Dialog settings = SettingsAndProSheet.show(activity, null, null, null);
        assertNotNull(settings);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(activity.getString(R.string.pro_badge_action_needed),
                ((TextView) settings.findViewById(R.id.settingsProStatusBadge)).getText().toString());
        assertEquals(activity.getString(R.string.pro_cancel_recurring_msg),
                ((TextView) settings.findViewById(R.id.settingsProStatusSub)).getText().toString());
        assertEquals(View.VISIBLE, settings.findViewById(R.id.settingsRowManageSub).getVisibility());
        settings.dismiss();
    }

    @Test
    public void suspendedStateShowsAccountHoldBannerAndManageSubscription() {
        gateway.customProductOffers = dynamicEuroOffersWithAnnualTrial();
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_susp", true, true, true, null));
        ProEntitlementManager mgr = installManagerWithPreload();
        assertEquals(ProEntitlementManager.EntitlementState.SUSPENDED, mgr.getSnapshot().state);

        Dialog upgrade = ProUpgradeSheet.show(activity, null);
        assertNotNull(upgrade);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(View.VISIBLE, upgrade.findViewById(R.id.proStatusBanner).getVisibility());
        assertEquals(activity.getString(R.string.pro_suspended_banner),
                ((TextView) upgrade.findViewById(R.id.proStatusBannerText)).getText().toString());
        TextView cta = upgrade.findViewById(R.id.proPrimaryCta);
        assertTrue(cta.isEnabled());
        assertEquals(activity.getString(R.string.pro_manage_subscription), cta.getText().toString());
        upgrade.dismiss();

        Dialog settings = SettingsAndProSheet.show(activity, null, null, null);
        assertNotNull(settings);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(activity.getString(R.string.pro_status_suspended_title),
                ((TextView) settings.findViewById(R.id.settingsProStatusTitle)).getText().toString());
        assertEquals(activity.getString(R.string.pro_badge_action_needed),
                ((TextView) settings.findViewById(R.id.settingsProStatusBadge)).getText().toString());
        assertEquals(activity.getString(R.string.pro_suspended_banner),
                ((TextView) settings.findViewById(R.id.settingsProStatusSub)).getText().toString());
        assertEquals(View.VISIBLE, settings.findViewById(R.id.settingsRowManageSub).getVisibility());
        settings.dismiss();
    }

    @Test
    public void pendingAndPendingPlanChangeStatesDisableCtaAndShowBanners() {
        gateway.customProductOffers = dynamicEuroOffersWithAnnualTrial();
        gateway.subsPurchases = Collections.singletonList(
                pendingSubPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_pend_1"));
        ProEntitlementManager mgr = installManagerWithPreload();
        assertEquals(ProEntitlementManager.EntitlementState.PENDING, mgr.getSnapshot().state);

        Dialog upgrade = ProUpgradeSheet.show(activity, null);
        assertNotNull(upgrade);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(View.VISIBLE, upgrade.findViewById(R.id.proStatusBanner).getVisibility());
        assertEquals(activity.getString(R.string.pro_pending_banner),
                ((TextView) upgrade.findViewById(R.id.proStatusBannerText)).getText().toString());
        TextView cta = upgrade.findViewById(R.id.proPrimaryCta);
        assertFalse(cta.isEnabled());
        assertEquals(activity.getString(R.string.pro_cta_purchase_pending), cta.getText().toString());
        cta.performClick();
        assertEquals("Pending purchase must block launchPurchaseFlow", 0, gateway.launchCallCount);
        upgrade.dismiss();

        Dialog settings = SettingsAndProSheet.show(activity, null, null, null);
        assertNotNull(settings);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(activity.getString(R.string.pro_badge_pending),
                ((TextView) settings.findViewById(R.id.settingsProStatusBadge)).getText().toString());
        assertEquals(activity.getString(R.string.pro_pending_banner),
                ((TextView) settings.findViewById(R.id.settingsProStatusSub)).getText().toString());
        settings.dismiss();

        // Pending plan change update on active subscription.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_upd", true, true, false,
                        new BillingGateway.PendingUpdateSnapshot(
                                Collections.singletonList(ProSkuCatalog.SKU_ANNUAL), "tok_ann_next")));
        ProEntitlementManager mgr2 = installManagerWithPreload();
        assertTrue(mgr2.getSnapshot().hasPendingPlanChangeUpdate);

        Dialog upgrade2 = ProUpgradeSheet.show(activity, null);
        assertNotNull(upgrade2);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(View.VISIBLE, upgrade2.findViewById(R.id.proPendingPlanChangeBanner).getVisibility());
        TextView cta2 = upgrade2.findViewById(R.id.proPrimaryCta);
        assertFalse(cta2.isEnabled());
        assertEquals(activity.getString(R.string.pro_cta_purchase_pending), cta2.getText().toString());
        cta2.performClick();
        assertEquals("Pending plan change must block launchPurchaseFlow", 0, gateway.launchCallCount);
        upgrade2.dismiss();

        Dialog settings2 = SettingsAndProSheet.show(activity, null, null, null);
        assertNotNull(settings2);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals(activity.getString(R.string.pro_pending_plan_change_banner),
                ((TextView) settings2.findViewById(R.id.settingsProStatusSub)).getText().toString());
        settings2.dismiss();
    }

    @Test
    public void activeOrSuspendedSubscriberWithPendingLifetimeShowsNoticeAndBlocksDuplicateLaunch() {
        gateway.customProductOffers = dynamicEuroOffersWithAnnualTrial();

        // 1. Active Monthly subscriber with pending Lifetime purchase.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_MONTHLY, "tok_mon_active", true, true, false, null));
        gateway.inAppPurchases = Collections.singletonList(
                pendingLifetimePurchase("tok_life_pending_1"));
        ProEntitlementManager mgrActive = installManagerWithPreload();
        ProEntitlementManager.EntitlementSnapshot activeSnap = mgrActive.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.ACTIVE_AUTO_RENEWING, activeSnap.state);
        assertEquals("tok_life_pending_1", activeSnap.pendingPurchaseToken);
        assertTrue("hasPendingPurchase() must be true for active sub with pending Lifetime",
                activeSnap.hasPendingPurchase());

        Dialog upgradeActive = ProUpgradeSheet.show(activity, null);
        assertNotNull(upgradeActive);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(View.VISIBLE, upgradeActive.findViewById(R.id.proStatusBanner).getVisibility());
        assertEquals(activity.getString(R.string.pro_pending_banner),
                ((TextView) upgradeActive.findViewById(R.id.proStatusBannerText)).getText().toString());
        TextView ctaActive = upgradeActive.findViewById(R.id.proPrimaryCta);
        assertFalse("Primary CTA must be disabled while pending Lifetime purchase is unresolved",
                ctaActive.isEnabled());
        assertEquals(activity.getString(R.string.pro_cta_purchase_pending),
                ctaActive.getText().toString());
        upgradeActive.findViewById(R.id.proPlanLifetimeCard).performClick();
        assertFalse("Selecting Lifetime must keep primary CTA disabled while pending",
                ctaActive.isEnabled());
        ctaActive.performClick();
        assertEquals("Duplicate Play Billing launch must be blocked", 0, gateway.launchCallCount);
        upgradeActive.dismiss();

        final boolean[] openedUpgradeActive = {false};
        Dialog settingsActive = SettingsAndProSheet.show(
                activity, null, () -> openedUpgradeActive[0] = true, null);
        assertNotNull(settingsActive);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(activity.getString(R.string.pro_badge_pending),
                ((TextView) settingsActive.findViewById(R.id.settingsProStatusBadge)).getText().toString());
        assertEquals(activity.getString(R.string.pro_pending_banner),
                ((TextView) settingsActive.findViewById(R.id.settingsProStatusSub)).getText().toString());
        View rowUpgradeActive = settingsActive.findViewById(R.id.settingsRowUpgrade);
        assertFalse("Upgrade row must be disabled for active sub with pending Lifetime",
                rowUpgradeActive.isEnabled());
        rowUpgradeActive.performClick();
        assertFalse("Disabled upgrade row must not launch ProUpgradeSheet", openedUpgradeActive[0]);
        settingsActive.dismiss();

        // 2. Suspended Annual subscriber with pending Lifetime purchase.
        gateway.subsPurchases = Collections.singletonList(
                subPurchase(ProSkuCatalog.SKU_ANNUAL, "tok_ann_susp_2", true, true, true, null));
        gateway.inAppPurchases = Collections.singletonList(
                pendingLifetimePurchase("tok_life_pending_2"));
        ProEntitlementManager mgrSusp = installManagerWithPreload();
        ProEntitlementManager.EntitlementSnapshot suspSnap = mgrSusp.getSnapshot();
        assertEquals(ProEntitlementManager.EntitlementState.SUSPENDED, suspSnap.state);
        assertEquals("tok_life_pending_2", suspSnap.pendingPurchaseToken);
        assertTrue("hasPendingPurchase() must be true for suspended sub with pending Lifetime",
                suspSnap.hasPendingPurchase());

        Dialog upgradeSusp = ProUpgradeSheet.show(activity, null);
        assertNotNull(upgradeSusp);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertEquals(View.VISIBLE, upgradeSusp.findViewById(R.id.proStatusBanner).getVisibility());
        String suspBanner = ((TextView) upgradeSusp.findViewById(R.id.proStatusBannerText))
                .getText().toString();
        assertTrue("Suspended banner must retain suspended notice",
                suspBanner.contains(activity.getString(R.string.pro_suspended_banner)));
        assertTrue("Suspended banner must include pending-payment notice",
                suspBanner.contains(activity.getString(R.string.pro_pending_banner)));
        assertEquals(View.VISIBLE, upgradeSusp.findViewById(R.id.proStatusBannerAction).getVisibility());
        TextView ctaSusp = upgradeSusp.findViewById(R.id.proPrimaryCta);
        assertFalse("Primary CTA must be disabled for suspended sub with pending Lifetime",
                ctaSusp.isEnabled());
        assertEquals(activity.getString(R.string.pro_cta_purchase_pending),
                ctaSusp.getText().toString());
        ctaSusp.performClick();
        assertEquals("Duplicate Play Billing launch must be blocked for suspended sub",
                0, gateway.launchCallCount);
        upgradeSusp.dismiss();

        final boolean[] openedUpgradeSusp = {false};
        Dialog settingsSusp = SettingsAndProSheet.show(
                activity, null, () -> openedUpgradeSusp[0] = true, null);
        assertNotNull(settingsSusp);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        String settingsSuspSub = ((TextView) settingsSusp.findViewById(R.id.settingsProStatusSub))
                .getText().toString();
        assertTrue(settingsSuspSub.contains(activity.getString(R.string.pro_suspended_banner)));
        assertTrue(settingsSuspSub.contains(activity.getString(R.string.pro_pending_banner)));
        View rowUpgradeSusp = settingsSusp.findViewById(R.id.settingsRowUpgrade);
        assertFalse("Upgrade row must be disabled for suspended sub with pending Lifetime",
                rowUpgradeSusp.isEnabled());
        rowUpgradeSusp.performClick();
        assertFalse("Disabled upgrade row must not launch ProUpgradeSheet", openedUpgradeSusp[0]);
        settingsSusp.dismiss();
    }

    @Test
    public void dialogDismissalDetachesEntitlementListenersWithZeroLeaks() {
        gateway.customProductOffers = dynamicEuroOffersWithAnnualTrial();
        ProEntitlementManager mgr = installManagerWithPreload();
        assertEquals(0, mgr.getListenerCountForTesting());

        Dialog upgrade = ProUpgradeSheet.show(activity, null);
        assertNotNull(upgrade);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("ProUpgradeSheet must attach exactly 1 EntitlementListener",
                1, mgr.getListenerCountForTesting());
        upgrade.dismiss();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("Dismissing ProUpgradeSheet must detach its EntitlementListener",
                0, mgr.getListenerCountForTesting());

        Dialog settings = SettingsAndProSheet.show(activity, null, null, null);
        assertNotNull(settings);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("SettingsAndProSheet must attach exactly 1 EntitlementListener",
                1, mgr.getListenerCountForTesting());
        settings.dismiss();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("Dismissing SettingsAndProSheet must detach its EntitlementListener",
                0, mgr.getListenerCountForTesting());
    }

    // ---- Test Doubles ----

    private static final class SheetFakeClock implements ProEntitlementManager.ClockProvider {
        long epochMs;
        long elapsedMs;
        int bootCount;

        SheetFakeClock(long epochMs, long elapsedMs, int bootCount) {
            this.epochMs = epochMs;
            this.elapsedMs = elapsedMs;
            this.bootCount = bootCount;
        }

        @Override public long currentTimeMillis() { return epochMs; }
        @Override public long elapsedRealtimeMillis() { return elapsedMs; }
        @Override public int bootCount() { return bootCount; }
    }

    private static final class SheetFakeBlobCipher implements ProEntitlementManager.BlobCipher {
        private static final byte[] MAGIC = new byte[]{0x54, 0x4F, 0x32, 0x01};

        @NonNull
        @Override
        public byte[] encrypt(@NonNull byte[] plaintext) {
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
            if (ciphertext.length < MAGIC.length) {
                throw new GeneralSecurityException("Truncated");
            }
            for (int i = 0; i < MAGIC.length; i++) {
                if (ciphertext[i] != MAGIC[i]) {
                    throw new GeneralSecurityException("Bad magic");
                }
            }
            byte[] plain = new byte[ciphertext.length - MAGIC.length];
            for (int i = 0; i < plain.length; i++) {
                plain[i] = (byte) (ciphertext[MAGIC.length + i] ^ 0x5A);
            }
            return plain;
        }
    }

    private static final class SheetFakeBillingGateway implements BillingGateway {
        boolean ready = false;
        int launchCallCount = 0;
        List<PurchaseSnapshot> subsPurchases = Collections.emptyList();
        List<PurchaseSnapshot> inAppPurchases = Collections.emptyList();
        @Nullable List<ProductOfferInfo> customProductOffers;
        @Nullable PurchasesListener listener;

        @Override
        public void setPurchasesUpdatedListener(@Nullable PurchasesListener listener) {
            this.listener = listener;
        }

        @Override
        public void startConnection(@NonNull ConnectionListener listener) {
            ready = true;
            listener.onSetupFinished(GatewayResult.ok());
        }

        @Override public boolean isReady() { return ready; }
        @Override public boolean isSubscriptionsSupported() { return ready; }

        @Override
        public void queryProductDetails(@NonNull String productType,
                                        @NonNull List<String> productIds,
                                        @NonNull ProductDetailsCallback callback) {
            List<ProductOfferInfo> filtered = new ArrayList<>();
            if (customProductOffers != null) {
                for (ProductOfferInfo info : customProductOffers) {
                    if (productType.equals(info.productType)
                            && productIds.contains(info.productId)) {
                        filtered.add(info);
                    }
                }
            }
            callback.onProductDetailsResult(GatewayResult.ok(), filtered);
        }

        @Override
        public void queryPurchases(@NonNull String productType,
                                   @NonNull PurchasesCallback callback) {
            if (BillingClient.ProductType.SUBS.equals(productType)) {
                callback.onPurchasesResult(GatewayResult.ok(), subsPurchases);
            } else {
                callback.onPurchasesResult(GatewayResult.ok(), inAppPurchases);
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
            launchCallCount++;
            return GatewayResult.ok();
        }

        @Override
        public void acknowledgePurchase(@NonNull String purchaseToken,
                                        @NonNull AcknowledgeCallback callback) {
            callback.onAcknowledgeResult(GatewayResult.ok());
        }

        @Override
        public void showTransactionalInAppMessages(@NonNull Activity activity,
                                                   @NonNull InAppMessageCallback callback) {
            callback.onInAppMessageResult(false, null);
        }

        @Override
        public void endConnection() {
            ready = false;
        }
    }
}
