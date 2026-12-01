package com.takeone.studio;

import android.app.Activity;
import android.content.Context;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

/**
 * The app is ad-supported: every Studio editing and DSP tool is free and there
 * is no paywall or in-app purchase. This class remains only as a no-op so that
 * existing call sites keep compiling; none of them gate any feature or ad.
 */
public final class TrialAndBillingManager {

    /** Kept for source compatibility with older call sites and tests. */
    public static final String SKU_MONTHLY = "takeone_pro_monthly";
    /** Kept for source compatibility with older call sites and tests. */
    public static final String SKU_LIFETIME = "takeone_pro_lifetime";

    public static final boolean PAYWALL_ENABLED = false;

    private static volatile TrialAndBillingManager instance;
    private static volatile Boolean testOverridePro = null;

    private TrialAndBillingManager(Context ctx) {}

    public static TrialAndBillingManager get(Context ctx) {
        TrialAndBillingManager mgr = instance;
        if (mgr == null) {
            synchronized (TrialAndBillingManager.class) {
                mgr = instance;
                if (mgr == null) {
                    mgr = new TrialAndBillingManager(ctx);
                    instance = mgr;
                }
            }
        }
        return mgr;
    }

    public static boolean isPaywallEnabled() {
        return false;
    }

    /** Test hook retained for compatibility; it has no effect. */
    public static void setTestOverridePro(@Nullable Boolean override) {
        testOverridePro = override;
    }

    /** Test hook retained for compatibility; it has no effect. */
    public void setOnEntitlementChanged(@Nullable Runnable listener) {}

    public boolean isPaidPro() {
        return false;
    }

    boolean evaluateEntitlement() {
        return testOverridePro != null ? testOverridePro : false;
    }

    public boolean hasProAccess() {
        return true;
    }

    public String statusBadgeText() {
        return "";
    }

    public static boolean requireProOrShowPaywall(@NonNull Activity activity,
                                                   @NonNull String feature,
                                                   @Nullable Runnable onAllowed) {
        if (onAllowed != null) onAllowed.run();
        return true;
    }

    /** Test hook retained for compatibility; it has no effect. */
    public void onBuyPressed(@NonNull Activity activity, @NonNull String sku) {}

    /** Test hook retained for compatibility; it has no effect. */
    public synchronized void initBilling() {}

    /** Test hook retained for compatibility; it has no effect. */
    public synchronized void connectAndSync() {}

    /** Test hook retained for compatibility; it has no effect. */
    public synchronized void connectAndFetchPricing(
            @Nullable Runnable onLoaded,
            @Nullable java.util.function.Consumer<RuntimeException> onError) {
        if (onLoaded != null) onLoaded.run();
    }

    /** Test hook retained for compatibility; it has no effect. */
    public void refreshPurchasesAsync() {}

    /** Test hook retained for compatibility; it has no effect. */
    public void setEntitledPro(boolean active, @Nullable String planSku) {}

    static String formatBillingPeriod(@Nullable String iso) {
        if (iso == null || iso.length() < 2) return null;
        char unit = iso.charAt(iso.length() - 1);
        int count;
        try {
            count = Integer.parseInt(iso.substring(1, iso.length() - 1));
        } catch (NumberFormatException e) {
            return null;
        }
        if (count <= 0) return null;
        switch (unit) {
            case 'D':
                return count + (count == 1 ? " day" : " days");
            case 'W':
                int days = count * 7;
                return days + (days == 1 ? " day" : " days");
            case 'M':
                return count + (count == 1 ? " month" : " months");
            case 'Y':
                return count + (count == 1 ? " year" : " years");
            default:
                return null;
        }
    }
}
