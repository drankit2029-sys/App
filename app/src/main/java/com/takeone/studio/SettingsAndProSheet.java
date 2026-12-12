package com.takeone.studio;

import android.app.Activity;
import android.app.Dialog;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;

import com.android.billingclient.api.BillingClient;

/**
 * Top-level Settings &amp; TakeOne Pro sheet opened from the Library header button.
 *
 * <p>Exposes the current TakeOne Pro status card, Upgrade / Plans navigation, Restore Purchases,
 * Manage Subscription (for active or suspended subscribers), and Privacy &amp; Data.</p>
 */
public final class SettingsAndProSheet {

    private SettingsAndProSheet() {}

    /**
     * Opens the Settings &amp; TakeOne Pro dialog.
     *
     * @param activity          host activity
     * @param anchorView        optional anchor view for two-pane centering
     * @param onOpenUpgrade     callback invoked when the user taps Upgrade / Plans
     * @param onOpenPrivacy     callback invoked when the user taps Privacy &amp; Data
     * @return the shown {@link Dialog}, or {@code null} if {@code activity} is finishing/destroyed.
     */
    @Nullable
    public static Dialog show(@NonNull Activity activity,
                              @Nullable View anchorView,
                              @Nullable Runnable onOpenUpgrade,
                              @Nullable Runnable onOpenPrivacy) {
        return show(activity, anchorView, onOpenUpgrade, onOpenPrivacy, null);
    }

    @Nullable
    public static Dialog show(@NonNull Activity activity,
                              @Nullable View anchorView,
                              @Nullable Runnable onOpenUpgrade,
                              @Nullable Runnable onOpenPrivacy,
                              @Nullable Runnable onDismiss) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        ProEntitlementManager manager = ProEntitlementManager.get(activity);
        Dialog dialog = new Dialog(activity, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(activity).inflate(R.layout.dialog_settings_pro, null);
        dialog.setContentView(root);

        View titleView = root.findViewById(R.id.settingsProTitle);
        if (titleView != null) {
            ViewCompat.setAccessibilityHeading(titleView, true);
        }

        ScrollView scroll = root.findViewById(R.id.settingsProScroll);
        OptionsSheet.attachScrollEdgeFades(
                scroll,
                root.findViewById(R.id.settingsProFadeTop),
                root.findViewById(R.id.settingsProFadeBottom));

        View statusCard = root.findViewById(R.id.settingsProStatusCard);
        TextView statusTitle = root.findViewById(R.id.settingsProStatusTitle);
        TextView statusBadge = root.findViewById(R.id.settingsProStatusBadge);
        TextView statusSub = root.findViewById(R.id.settingsProStatusSub);

        View rowUpgrade = root.findViewById(R.id.settingsRowUpgrade);
        TextView rowUpgradeTitle = root.findViewById(R.id.settingsRowUpgradeTitle);
        TextView rowUpgradeSub = root.findViewById(R.id.settingsRowUpgradeSub);

        View rowManageSub = root.findViewById(R.id.settingsRowManageSub);
        View rowRestore = root.findViewById(R.id.settingsRowRestore);
        TextView rowRestoreTitle = root.findViewById(R.id.settingsRowRestoreTitle);
        TextView rowRestoreSub = root.findViewById(R.id.settingsRowRestoreSub);

        View rowPrivacy = root.findViewById(R.id.settingsRowPrivacy);
        TextView rowPrivacySub = root.findViewById(R.id.settingsRowPrivacySub);

        View closeBtn = root.findViewById(R.id.settingsProClose);

        OptionsSheet.applyButtonRole(rowUpgrade);
        OptionsSheet.applyButtonRole(rowManageSub);
        OptionsSheet.applyButtonRole(rowRestore);
        OptionsSheet.applyButtonRole(rowPrivacy);
        OptionsSheet.applyButtonRole(closeBtn);

        PressAnim.apply(rowUpgrade);
        PressAnim.apply(rowManageSub);
        PressAnim.applySoft(rowRestore, 0.96f);
        PressAnim.apply(rowPrivacy);
        PressAnim.apply(closeBtn);

        final boolean[] restoreInFlight = {false};
        final ProEntitlementManager.EntitlementSnapshot[] latestSnap = {manager.getSnapshot()};

        Runnable bind = () -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            ProEntitlementManager.EntitlementSnapshot snap = latestSnap[0];

            boolean hasRecurringSubToCancel = snap.recurringSubSkuToCancel != null
                    && !snap.recurringSubSkuToCancel.isEmpty();

            // Status Card
            if (snap.isLifetime() && hasRecurringSubToCancel) {
                statusCard.setBackgroundResource(R.drawable.bg_callout_warning);
                statusTitle.setText(activity.getString(R.string.pro_status_lifetime_title));
                statusBadge.setText(activity.getString(R.string.pro_badge_action_needed));
                statusBadge.setTextColor(ContextCompat.getColor(activity, R.color.perm_warning));
                statusSub.setText(activity.getString(R.string.pro_cancel_recurring_msg));
            } else if (snap.isLifetime()) {
                statusCard.setBackgroundResource(R.drawable.bg_pro_status_active);
                statusTitle.setText(activity.getString(R.string.pro_status_lifetime_title));
                statusBadge.setText(activity.getString(R.string.pro_badge_pro));
                statusBadge.setTextColor(ContextCompat.getColor(activity, R.color.ok));
                statusSub.setText(activity.getString(R.string.pro_status_lifetime_sub));
            } else if (snap.isSubscriptionActive()) {
                statusCard.setBackgroundResource(snap.hasPendingPurchase()
                        ? R.drawable.bg_callout_warning
                        : R.drawable.bg_pro_status_active);
                String planName = ProUpgradeSheet.planDisplayName(activity, snap.activeProductId);
                statusTitle.setText(activity.getString(R.string.pro_status_sub_title_fmt, planName));
                if (snap.hasPendingPurchase()) {
                    statusBadge.setText(activity.getString(R.string.pro_badge_pending));
                    statusBadge.setTextColor(ContextCompat.getColor(activity, R.color.perm_warning));
                    statusSub.setText(activity.getString(R.string.pro_pending_banner));
                } else {
                    statusBadge.setText(activity.getString(R.string.pro_badge_pro));
                    statusBadge.setTextColor(ContextCompat.getColor(activity, R.color.ok));
                    if (snap.hasPendingPlanChangeUpdate) {
                        statusSub.setText(activity.getString(R.string.pro_pending_plan_change_banner));
                    } else if (snap.scheduledDeferredTargetSku != null
                            && !snap.scheduledDeferredTargetSku.isEmpty()) {
                        String targetName = ProUpgradeSheet.planDisplayName(
                                activity, snap.scheduledDeferredTargetSku);
                        statusSub.setText(activity.getString(
                                R.string.pro_deferred_switch_banner, planName, targetName));
                    } else if (snap.state == ProEntitlementManager.EntitlementState.ACTIVE_CANCELING) {
                        statusSub.setText(activity.getString(R.string.pro_status_canceling_sub));
                    } else {
                        statusSub.setText(activity.getString(R.string.pro_status_active_sub));
                    }
                }
            } else if (snap.isPending()) {
                statusCard.setBackgroundResource(R.drawable.bg_callout_warning);
                statusTitle.setText(activity.getString(R.string.pro_status_pending_title));
                statusBadge.setText(activity.getString(R.string.pro_badge_pending));
                statusBadge.setTextColor(ContextCompat.getColor(activity, R.color.perm_warning));
                statusSub.setText(activity.getString(R.string.pro_pending_banner));
            } else if (snap.isSuspended()) {
                statusCard.setBackgroundResource(R.drawable.bg_callout_warning);
                statusTitle.setText(activity.getString(R.string.pro_status_suspended_title));
                statusBadge.setText(activity.getString(R.string.pro_badge_action_needed));
                statusBadge.setTextColor(ContextCompat.getColor(activity, R.color.perm_warning));
                statusSub.setText(snap.hasPendingPurchase()
                        ? activity.getString(R.string.pro_suspended_banner) + "\n"
                                + activity.getString(R.string.pro_pending_banner)
                        : activity.getString(R.string.pro_suspended_banner));
            } else {
                statusCard.setBackgroundResource(R.drawable.bg_callout_card);
                statusTitle.setText(activity.getString(R.string.pro_status_free_title));
                statusBadge.setText(activity.getString(R.string.pro_badge_free));
                statusBadge.setTextColor(ContextCompat.getColor(activity, R.color.text_secondary));
                statusSub.setText(activity.getString(R.string.pro_status_free_sub));
            }

            // Upgrade / Plans Row
            if (snap.isLifetime()) {
                rowUpgrade.setBackgroundResource(R.drawable.bg_pill_option);
                rowUpgrade.setEnabled(true);
                rowUpgrade.setAlpha(1f);
                rowUpgradeTitle.setText(activity.getString(R.string.settings_row_view_plans_title));
                rowUpgradeSub.setText(activity.getString(R.string.pro_lifetime_active_title));
            } else if ((snap.isSubscriptionActive() || snap.isSuspended())
                    && snap.hasPendingPurchase()) {
                rowUpgrade.setBackgroundResource(R.drawable.bg_pill_option);
                rowUpgrade.setEnabled(false);
                rowUpgrade.setAlpha(0.5f);
                rowUpgradeTitle.setText(activity.getString(R.string.pro_cta_purchase_pending));
                rowUpgradeSub.setText(activity.getString(R.string.pro_pending_banner));
            } else if (snap.isSubscriptionActive()) {
                rowUpgrade.setBackgroundResource(R.drawable.bg_pill_option);
                rowUpgrade.setEnabled(true);
                rowUpgrade.setAlpha(1f);
                rowUpgradeTitle.setText(activity.getString(R.string.settings_row_switch_plans_title));
                rowUpgradeSub.setText(activity.getString(R.string.settings_row_switch_plans_sub));
            } else if (snap.isPending() || snap.isSuspended()) {
                rowUpgrade.setBackgroundResource(R.drawable.bg_pill_option);
                rowUpgrade.setEnabled(true);
                rowUpgrade.setAlpha(1f);
                rowUpgradeTitle.setText(activity.getString(R.string.settings_row_view_plans_title));
                rowUpgradeSub.setText(activity.getString(R.string.settings_row_upgrade_sub));
            } else {
                rowUpgrade.setBackgroundResource(R.drawable.bg_pill_option_selected);
                rowUpgrade.setEnabled(true);
                rowUpgrade.setAlpha(1f);
                rowUpgradeTitle.setText(activity.getString(R.string.settings_row_upgrade_title));
                rowUpgradeSub.setText(activity.getString(R.string.settings_row_upgrade_sub));
            }

            // Manage Subscription Row (visible for active/suspended subscribers or Lifetime users
            // who still have an uncancelled recurring subscription)
            boolean showManageSub = snap.isSubscriptionActive()
                    || snap.isSuspended()
                    || hasRecurringSubToCancel;
            rowManageSub.setVisibility(showManageSub ? View.VISIBLE : View.GONE);
            rowManageSub.setOnClickListener(v -> ProUpgradeSheet.openManageSubscription(
                    activity,
                    hasRecurringSubToCancel ? snap.recurringSubSkuToCancel : snap.activeProductId));

            // Privacy subtitle reflects ad-free Pro state
            if (snap.isPro()) {
                rowPrivacySub.setText(activity.getString(R.string.privacy_pro_ads_disabled));
            } else {
                rowPrivacySub.setText(activity.getString(R.string.settings_row_privacy_sub));
            }
            if (dialog.isShowing()) {
                PaneModalHelper.reclampHeight(dialog);
            }
        };

        rowUpgrade.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            ProEntitlementManager.EntitlementSnapshot snap = latestSnap[0];
            if ((snap.isSubscriptionActive() || snap.isSuspended())
                    && snap.hasPendingPurchase()) {
                return;
            }
            dialog.dismiss();
            if (onOpenUpgrade != null) {
                onOpenUpgrade.run();
            } else {
                ProUpgradeSheet.show(activity, anchorView);
            }
        });

        rowRestore.setOnClickListener(v -> {
            if (restoreInFlight[0]) return;
            restoreInFlight[0] = true;
            rowRestore.setEnabled(false);
            rowRestore.setAlpha(0.5f);
            rowRestoreTitle.setText(activity.getString(R.string.pro_restoring));
            rowRestoreSub.setText(activity.getString(R.string.settings_row_restore_checking));
            manager.restorePurchases((restoredPro, snapshot, errorResponseCode) -> {
                restoreInFlight[0] = false;
                if (!dialog.isShowing() || activity.isFinishing() || activity.isDestroyed()) return;
                rowRestore.setEnabled(true);
                rowRestore.setAlpha(1f);
                rowRestoreTitle.setText(activity.getString(R.string.pro_restore_purchases));
                rowRestoreSub.setText(activity.getString(R.string.settings_row_restore_sub));
                latestSnap[0] = snapshot;
                bind.run();
                if (errorResponseCode != BillingClient.BillingResponseCode.OK) {
                    Toast.makeText(activity,
                            ProUpgradeSheet.billingErrorStringRes(errorResponseCode),
                            Toast.LENGTH_LONG).show();
                } else if (restoredPro) {
                    OptionsSheet.showTopPopup(activity,
                            activity.getString(R.string.pro_restore_success));
                } else {
                    Toast.makeText(activity,
                            R.string.pro_restore_none_found,
                            Toast.LENGTH_SHORT).show();
                }
            });
        });

        rowPrivacy.setOnClickListener(v -> {
            dialog.dismiss();
            if (onOpenPrivacy != null) {
                onOpenPrivacy.run();
            }
        });

        closeBtn.setOnClickListener(v -> dialog.dismiss());

        ProEntitlementManager.EntitlementListener listener =
                snapshot -> {
                    latestSnap[0] = snapshot;
                    if (dialog.isShowing()) {
                        bind.run();
                    }
                };
        dialog.setOnDismissListener(d -> {
            manager.removeListener(listener);
            if (onDismiss != null) onDismiss.run();
        });

        bind.run();

        OptionsSheet.setAnchorView(anchorView);
        OptionsSheet.styleAsWideCentered(dialog);
        dialog.show();
        manager.addListener(listener);
        return dialog;
    }
}
