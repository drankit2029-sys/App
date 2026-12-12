package com.takeone.studio;

import android.app.Activity;
import android.app.Dialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.text.BidiFormatter;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.Window;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.annotation.StringRes;
import androidx.core.view.ViewCompat;

import com.android.billingclient.api.BillingClient;

import java.text.NumberFormat;
import java.util.Currency;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Centered TakeOne Pro upgrade &amp; plan-management sheet.
 *
 * <ul>
 *   <li>Reads all prices, currencies, billing periods, and trial/intro offers strictly from
 *       {@link ProEntitlementManager.EntitlementSnapshot#getOffer(String)} — never hardcodes
 *       monetary amounts.</li>
 *   <li>Defaults to {@link ProSkuCatalog#SKU_ANNUAL} with the full annual billed price displayed
 *       most prominently, a secondary computed per-month equivalent, a single {@code BEST VALUE}
 *       badge, and a transparent trial timeline when eligible.</li>
 *   <li>Displays mandatory Google Play subscription disclosures on every recurring plan card.</li>
 *   <li>Reacts live to entitlement transitions (Lifetime, active subscription, deferred switch,
 *       pending plan change, pending payment, suspended subscription, and recurring-sub cancel
 *       prompt after Lifetime unlock).</li>
 * </ul>
 */
public final class ProUpgradeSheet {

    private static final String TAG = "ProUpgradeSheet";

    private ProUpgradeSheet() {}

    /**
     * Opens the TakeOne Pro Upgrade dialog anchored to {@code anchorView} (if any).
     *
     * @return the shown {@link Dialog}, or {@code null} if {@code activity} is finishing/destroyed.
     */
    @Nullable
    public static Dialog show(@NonNull Activity activity, @Nullable View anchorView) {
        return show(activity, anchorView, null, null, null);
    }

    @Nullable
    public static Dialog show(@NonNull Activity activity,
                              @Nullable View anchorView,
                              @Nullable Runnable onDismiss) {
        return show(activity, anchorView, onDismiss, null, null);
    }

    @Nullable
    public static Dialog show(@NonNull Activity activity,
                              @Nullable View anchorView,
                              @Nullable Runnable onDismiss,
                              @Nullable String initialSelectedSku,
                              @Nullable Consumer<String> onPlanSelected) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        ProEntitlementManager manager = ProEntitlementManager.get(activity);
        Dialog dialog = new Dialog(activity, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(activity).inflate(R.layout.dialog_pro_upgrade, null);
        dialog.setContentView(root);

        View titleView = root.findViewById(R.id.proUpgradeTitle);
        if (titleView != null) {
            ViewCompat.setAccessibilityHeading(titleView, true);
        }

        ScrollView scroll = root.findViewById(R.id.proUpgradeScroll);
        OptionsSheet.attachScrollEdgeFades(
                scroll,
                root.findViewById(R.id.proUpgradeFadeTop),
                root.findViewById(R.id.proUpgradeFadeBottom));

        View closeBtn = root.findViewById(R.id.proUpgradeClose);
        OptionsSheet.applyButtonRole(closeBtn);
        PressAnim.applySoft(closeBtn, 0.92f);
        closeBtn.setOnClickListener(v -> dialog.dismiss());

        View statusBanner = root.findViewById(R.id.proStatusBanner);
        TextView statusBannerText = root.findViewById(R.id.proStatusBannerText);
        TextView statusBannerAction = root.findViewById(R.id.proStatusBannerAction);
        OptionsSheet.applyButtonRole(statusBannerAction);
        PressAnim.apply(statusBannerAction);

        View pendingPlanChangeBanner = root.findViewById(R.id.proPendingPlanChangeBanner);
        View lifetimeActiveCard = root.findViewById(R.id.proLifetimeActiveCard);

        View billingStateBox = root.findViewById(R.id.proBillingStateBox);
        ProgressBar billingProgress = root.findViewById(R.id.proBillingProgress);
        TextView billingStateMsg = root.findViewById(R.id.proBillingStateMsg);
        TextView billingRetryBtn = root.findViewById(R.id.proBillingRetryBtn);
        OptionsSheet.applyButtonRole(billingRetryBtn);
        PressAnim.apply(billingRetryBtn);

        View plansContainer = root.findViewById(R.id.proPlansContainer);
        View annualCard = root.findViewById(R.id.proPlanAnnualCard);
        View monthlyCard = root.findViewById(R.id.proPlanMonthlyCard);
        View lifetimeCard = root.findViewById(R.id.proPlanLifetimeCard);

        View annualBestValueBadge = root.findViewById(R.id.proAnnualBestValueBadge);
        TextView annualActiveBadge = root.findViewById(R.id.proAnnualActiveBadge);
        TextView annualPrice = root.findViewById(R.id.proAnnualPrice);
        TextView annualPerMonth = root.findViewById(R.id.proAnnualPerMonth);
        TextView annualOfferSummary = root.findViewById(R.id.proAnnualOfferSummary);
        View trialTimelineBox = root.findViewById(R.id.proTrialTimelineBox);
        TextView trialTimelineHeader = root.findViewById(R.id.proTrialTimelineHeader);
        TextView trialTimelineSteps = root.findViewById(R.id.proTrialTimelineSteps);

        TextView monthlyActiveBadge = root.findViewById(R.id.proMonthlyActiveBadge);
        TextView monthlyPrice = root.findViewById(R.id.proMonthlyPrice);
        TextView monthlyOfferSummary = root.findViewById(R.id.proMonthlyOfferSummary);

        TextView lifetimePrice = root.findViewById(R.id.proLifetimePrice);
        TextView lifetimeSubtitle = root.findViewById(R.id.proLifetimeSubtitle);
        TextView subsUnsupportedNote = root.findViewById(R.id.proSubsUnsupportedNote);

        TextView primaryCta = root.findViewById(R.id.proPrimaryCta);
        TextView restoreBtn = root.findViewById(R.id.proRestorePurchasesBtn);

        OptionsSheet.applyRadioRole(annualCard);
        OptionsSheet.applyRadioRole(monthlyCard);
        OptionsSheet.applyRadioRole(lifetimeCard);
        OptionsSheet.applyButtonRole(primaryCta);
        OptionsSheet.applyButtonRole(restoreBtn);

        PressAnim.apply(annualCard);
        PressAnim.apply(monthlyCard);
        PressAnim.apply(lifetimeCard);
        PressAnim.applyWithRipple(primaryCta, R.drawable.ripple_rounded_16);
        PressAnim.applySoft(restoreBtn, 0.96f);

        final boolean hasInitialSelection = initialSelectedSku != null
                && ProSkuCatalog.isKnownProSku(initialSelectedSku);
        final String[] selectedSku = {
                hasInitialSelection ? initialSelectedSku : ProSkuCatalog.SKU_ANNUAL
        };
        final boolean[] userPickedPlan = {hasInitialSelection};
        final boolean[] restoreInFlight = {false};
        final boolean[] cancelSubPromptShown = {false};
        final boolean[] dismissingChildByParent = {false};
        final Dialog[] cancelSubDialogRef = {null};
        final ProEntitlementManager.EntitlementSnapshot[] latestSnap = {manager.getSnapshot()};

        Runnable maybeShowCancelSubPrompt = () -> {
            if (!dialog.isShowing() || activity.isFinishing() || activity.isDestroyed()) return;
            ProEntitlementManager.EntitlementSnapshot snap = latestSnap[0];
            if (snap.needsCancelRecurringSubPrompt && !cancelSubPromptShown[0]) {
                cancelSubPromptShown[0] = true;
                String subSku = snap.recurringSubSkuToCancel != null
                        ? snap.recurringSubSkuToCancel : snap.activeProductId;
                cancelSubDialogRef[0] = showCancelRecurringSubDialog(
                        activity, anchorView, subSku, dismissingChildByParent);
            }
        };

        Runnable[] bindRef = new Runnable[1];
        bindRef[0] = () -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            try {
            ProEntitlementManager.EntitlementSnapshot snap = latestSnap[0];
            BidiFormatter bidi = BidiFormatter.getInstance();

            // Pick a sensible initial default if user hasn't manually tapped a card yet.
            if (!userPickedPlan[0]) {
                if (snap.isSubscriptionActive()
                        && ProSkuCatalog.SKU_ANNUAL.equals(snap.activeProductId)) {
                    selectedSku[0] = ProSkuCatalog.SKU_LIFETIME;
                } else {
                    selectedSku[0] = ProSkuCatalog.SKU_ANNUAL;
                }
            }

            // 1. Distinct Pending Plan Change banner
            pendingPlanChangeBanner.setVisibility(
                    snap.hasPendingPlanChangeUpdate ? View.VISIBLE : View.GONE);

            // 2. Primary Status Banner (Lifetime + Uncancelled Sub / Suspended / Pending / Deferred Switch)
            if (snap.isLifetime()
                    && snap.recurringSubSkuToCancel != null
                    && !snap.recurringSubSkuToCancel.isEmpty()) {
                statusBanner.setVisibility(View.VISIBLE);
                statusBannerText.setText(activity.getString(R.string.pro_cancel_recurring_msg));
                statusBannerAction.setText(activity.getString(R.string.pro_manage_subscription));
                statusBannerAction.setVisibility(View.VISIBLE);
                statusBannerAction.setOnClickListener(v ->
                        openManageSubscription(activity, snap.recurringSubSkuToCancel));
            } else if (snap.isSuspended()) {
                statusBanner.setVisibility(View.VISIBLE);
                statusBannerText.setText(snap.hasPendingPurchase()
                        ? activity.getString(R.string.pro_suspended_banner) + "\n"
                                + activity.getString(R.string.pro_pending_banner)
                        : activity.getString(R.string.pro_suspended_banner));
                statusBannerAction.setText(activity.getString(R.string.pro_manage_subscription));
                statusBannerAction.setVisibility(View.VISIBLE);
                statusBannerAction.setOnClickListener(v ->
                        openManageSubscription(activity, snap.activeProductId));
            } else if (snap.hasPendingPurchase()) {
                statusBanner.setVisibility(View.VISIBLE);
                statusBannerText.setText(activity.getString(R.string.pro_pending_banner));
                statusBannerAction.setVisibility(View.GONE);
            } else if (snap.isSubscriptionActive()
                    && snap.scheduledDeferredTargetSku != null
                    && !snap.scheduledDeferredTargetSku.isEmpty()) {
                statusBanner.setVisibility(View.VISIBLE);
                String activeName = planDisplayName(activity, snap.activeProductId);
                String targetName = planDisplayName(activity, snap.scheduledDeferredTargetSku);
                statusBannerText.setText(activity.getString(
                        R.string.pro_deferred_switch_banner, activeName, targetName));
                statusBannerAction.setVisibility(View.GONE);
            } else if (snap.state == ProEntitlementManager.EntitlementState.ACTIVE_CANCELING) {
                statusBanner.setVisibility(View.VISIBLE);
                statusBannerText.setText(activity.getString(R.string.pro_status_canceling_sub));
                statusBannerAction.setText(activity.getString(R.string.pro_manage_subscription));
                statusBannerAction.setVisibility(View.VISIBLE);
                statusBannerAction.setOnClickListener(v ->
                        openManageSubscription(activity, snap.activeProductId));
            } else {
                statusBanner.setVisibility(View.GONE);
            }

            // 3. Explicit Recurring-Sub Cancel Prompt after Lifetime purchase (gated on showing)
            maybeShowCancelSubPrompt.run();

            // 4. Lifetime active: hide/block all subscription CTAs
            if (snap.isLifetime()) {
                lifetimeActiveCard.setVisibility(View.VISIBLE);
                billingStateBox.setVisibility(View.GONE);
                plansContainer.setVisibility(View.GONE);
                primaryCta.setVisibility(View.GONE);
                return;
            }
            lifetimeActiveCard.setVisibility(View.GONE);
            primaryCta.setVisibility(View.VISIBLE);

            BillingGateway.ProductOfferInfo annualOffer = snap.getOffer(ProSkuCatalog.SKU_ANNUAL);
            BillingGateway.ProductOfferInfo monthlyOffer = snap.getOffer(ProSkuCatalog.SKU_MONTHLY);
            BillingGateway.ProductOfferInfo lifetimeOffer = snap.getOffer(ProSkuCatalog.SKU_LIFETIME);
            boolean hasAnyOffer = annualOffer != null || monthlyOffer != null || lifetimeOffer != null;

            if (snap.billingUnavailable) {
                billingStateBox.setVisibility(View.VISIBLE);
                billingProgress.setVisibility(View.GONE);
                billingStateMsg.setText(activity.getString(R.string.pro_billing_unavailable));
                billingStateMsg.setVisibility(View.VISIBLE);
                billingRetryBtn.setVisibility(View.VISIBLE);
                plansContainer.setVisibility(View.GONE);
                setCtaEnabled(primaryCta, false, activity.getString(R.string.pro_cta_unavailable));
                return;
            }

            if (!hasAnyOffer) {
                billingStateBox.setVisibility(View.VISIBLE);
                plansContainer.setVisibility(View.GONE);
                if (snap.catalogLoadState == ProEntitlementManager.CatalogLoadState.LOADING
                        || snap.catalogLoadState == ProEntitlementManager.CatalogLoadState.IDLE) {
                    billingProgress.setVisibility(View.VISIBLE);
                    billingStateMsg.setText(activity.getString(R.string.pro_loading_plans));
                    billingStateMsg.setVisibility(View.VISIBLE);
                    billingRetryBtn.setVisibility(View.GONE);
                    setCtaEnabled(primaryCta, false, activity.getString(R.string.pro_loading_plans_short));
                } else {
                    billingProgress.setVisibility(View.GONE);
                    billingStateMsg.setText(activity.getString(R.string.pro_catalog_load_failed));
                    billingStateMsg.setVisibility(View.VISIBLE);
                    billingRetryBtn.setVisibility(View.VISIBLE);
                    setCtaEnabled(primaryCta, false, activity.getString(R.string.pro_cta_unavailable));
                }
                return;
            }

            billingStateBox.setVisibility(View.GONE);
            plansContainer.setVisibility(View.VISIBLE);

            boolean subsAllowed = snap.subscriptionsSupported;
            if (!subsAllowed) {
                subsUnsupportedNote.setText(lifetimeOffer != null
                        ? R.string.pro_subs_unsupported
                        : R.string.pro_subs_unsupported_note_no_lifetime);
            }
            subsUnsupportedNote.setVisibility(subsAllowed ? View.GONE : View.VISIBLE);
            boolean eligibleForPromo = !snap.isSubscriptionActive()
                    && !snap.isSuspended()
                    && !snap.hasPendingPurchase();

            // Bind Annual Card
            if (annualOffer != null) {
                annualCard.setVisibility(View.VISIBLE);
                annualCard.setEnabled(subsAllowed);
                annualCard.setAlpha(subsAllowed ? 1f : 0.48f);
                String wrappedAnnualPrice = bidi.unicodeWrap(annualOffer.formattedPrice);
                annualPrice.setText(activity.getString(
                        R.string.pro_price_per_year_fmt, wrappedAnnualPrice));

                String perMonthStr = formatAnnualMonthlyEquivalent(annualOffer);
                if (perMonthStr != null) {
                    annualPerMonth.setText(activity.getString(
                            R.string.pro_per_month_equiv_fmt, bidi.unicodeWrap(perMonthStr)));
                    annualPerMonth.setVisibility(View.VISIBLE);
                } else {
                    annualPerMonth.setVisibility(View.GONE);
                }

                boolean annualHasIntro = annualOffer.hasIntroOffer
                        && annualOffer.introFormattedPrice != null
                        && !annualOffer.introFormattedPrice.isEmpty();
                if (eligibleForPromo && annualOffer.hasFreeTrial && annualHasIntro) {
                    String trialDur = formatIsoPeriod(activity, annualOffer.freeTrialPeriod);
                    String introClause = formatIntroPhaseClause(activity, annualOffer, bidi);
                    if (trialDur != null) {
                        annualOfferSummary.setText(activity.getString(
                                R.string.pro_trial_intro_then_year_fmt,
                                trialDur, introClause, wrappedAnnualPrice));
                        trialTimelineHeader.setText(activity.getString(
                                R.string.pro_trial_intro_timeline_header, trialDur));
                        trialTimelineSteps.setText(activity.getString(
                                R.string.pro_trial_intro_timeline_steps,
                                trialDur, introClause, wrappedAnnualPrice));
                    } else {
                        annualOfferSummary.setText(activity.getString(
                                R.string.pro_trial_intro_then_year_fallback,
                                introClause, wrappedAnnualPrice));
                        trialTimelineHeader.setText(activity.getString(
                                R.string.pro_trial_intro_timeline_header_fallback));
                        trialTimelineSteps.setText(activity.getString(
                                R.string.pro_trial_intro_timeline_steps_fallback,
                                introClause, wrappedAnnualPrice));
                    }
                    annualOfferSummary.setVisibility(View.VISIBLE);
                    trialTimelineBox.setVisibility(View.VISIBLE);
                } else if (eligibleForPromo && annualOffer.hasFreeTrial) {
                    String trialDur = formatIsoPeriod(activity, annualOffer.freeTrialPeriod);
                    if (trialDur != null) {
                        annualOfferSummary.setText(activity.getString(
                                R.string.pro_trial_then_year_fmt, trialDur, wrappedAnnualPrice));
                        trialTimelineHeader.setText(activity.getString(
                                R.string.pro_trial_timeline_header, trialDur));
                        trialTimelineSteps.setText(activity.getString(
                                R.string.pro_trial_timeline_steps, trialDur, wrappedAnnualPrice));
                    } else {
                        annualOfferSummary.setText(activity.getString(
                                R.string.pro_trial_then_year_fallback, wrappedAnnualPrice));
                        trialTimelineHeader.setText(activity.getString(
                                R.string.pro_trial_timeline_header_fallback));
                        trialTimelineSteps.setText(activity.getString(
                                R.string.pro_trial_timeline_steps_fallback, wrappedAnnualPrice));
                    }
                    annualOfferSummary.setVisibility(View.VISIBLE);
                    trialTimelineBox.setVisibility(View.VISIBLE);
                } else if (eligibleForPromo
                        && annualOffer.hasIntroOffer
                        && annualOffer.introFormattedPrice != null
                        && !annualOffer.introFormattedPrice.isEmpty()) {
                    String wrappedIntro = bidi.unicodeWrap(annualOffer.introFormattedPrice);
                    if (annualOffer.introBillingCycleCount > 1) {
                        String cycleDur = formatIsoSingleCycleUnit(
                                activity, annualOffer.introBillingPeriod);
                        String totalDur = formatIsoDurationNoun(
                                activity,
                                annualOffer.introBillingPeriod,
                                annualOffer.introBillingCycleCount);
                        if (cycleDur != null && totalDur != null) {
                            annualOfferSummary.setText(activity.getString(
                                    R.string.pro_intro_multi_then_year_fmt,
                                    wrappedIntro, cycleDur, totalDur, wrappedAnnualPrice));
                        } else {
                            annualOfferSummary.setText(activity.getString(
                                    R.string.pro_intro_then_year_fallback,
                                    wrappedIntro, wrappedAnnualPrice));
                        }
                    } else {
                        String introDur = formatIsoDurationNoun(
                                activity, annualOffer.introBillingPeriod, 1);
                        if (introDur != null) {
                            annualOfferSummary.setText(activity.getString(
                                    R.string.pro_intro_then_year_fmt,
                                    wrappedIntro, introDur, wrappedAnnualPrice));
                        } else {
                            annualOfferSummary.setText(activity.getString(
                                    R.string.pro_intro_then_year_fallback,
                                    wrappedIntro, wrappedAnnualPrice));
                        }
                    }
                    annualOfferSummary.setVisibility(View.VISIBLE);
                    trialTimelineBox.setVisibility(View.GONE);
                } else {
                    annualOfferSummary.setVisibility(View.GONE);
                    trialTimelineBox.setVisibility(View.GONE);
                }

                boolean isActiveAnnual = snap.isSubscriptionActive()
                        && ProSkuCatalog.SKU_ANNUAL.equals(snap.activeProductId);
                annualActiveBadge.setVisibility(isActiveAnnual ? View.VISIBLE : View.GONE);
                if (annualBestValueBadge != null) {
                    annualBestValueBadge.setVisibility(isActiveAnnual ? View.GONE : View.VISIBLE);
                }
            } else {
                annualCard.setVisibility(View.GONE);
            }

            // Bind Monthly Card
            if (monthlyOffer != null) {
                monthlyCard.setVisibility(View.VISIBLE);
                monthlyCard.setEnabled(subsAllowed);
                monthlyCard.setAlpha(subsAllowed ? 1f : 0.48f);
                String wrappedMonthlyPrice = bidi.unicodeWrap(monthlyOffer.formattedPrice);
                monthlyPrice.setText(activity.getString(
                        R.string.pro_price_per_month_fmt, wrappedMonthlyPrice));

                boolean monthlyHasIntro = monthlyOffer.hasIntroOffer
                        && monthlyOffer.introFormattedPrice != null
                        && !monthlyOffer.introFormattedPrice.isEmpty();
                if (eligibleForPromo && monthlyOffer.hasFreeTrial && monthlyHasIntro) {
                    String trialDur = formatIsoPeriod(activity, monthlyOffer.freeTrialPeriod);
                    String introClause = formatIntroPhaseClause(activity, monthlyOffer, bidi);
                    if (trialDur != null) {
                        monthlyOfferSummary.setText(activity.getString(
                                R.string.pro_trial_intro_then_month_fmt,
                                trialDur, introClause, wrappedMonthlyPrice));
                    } else {
                        monthlyOfferSummary.setText(activity.getString(
                                R.string.pro_trial_intro_then_month_fallback,
                                introClause, wrappedMonthlyPrice));
                    }
                    monthlyOfferSummary.setVisibility(View.VISIBLE);
                } else if (eligibleForPromo && monthlyOffer.hasFreeTrial) {
                    String trialDur = formatIsoPeriod(activity, monthlyOffer.freeTrialPeriod);
                    if (trialDur != null) {
                        monthlyOfferSummary.setText(activity.getString(
                                R.string.pro_trial_then_month_fmt, trialDur, wrappedMonthlyPrice));
                    } else {
                        monthlyOfferSummary.setText(activity.getString(
                                R.string.pro_trial_then_month_fallback, wrappedMonthlyPrice));
                    }
                    monthlyOfferSummary.setVisibility(View.VISIBLE);
                } else if (eligibleForPromo
                        && monthlyOffer.hasIntroOffer
                        && monthlyOffer.introFormattedPrice != null
                        && !monthlyOffer.introFormattedPrice.isEmpty()) {
                    String wrappedIntro = bidi.unicodeWrap(monthlyOffer.introFormattedPrice);
                    if (monthlyOffer.introBillingCycleCount > 1) {
                        String cycleDur = formatIsoSingleCycleUnit(
                                activity, monthlyOffer.introBillingPeriod);
                        String totalDur = formatIsoDurationNoun(
                                activity,
                                monthlyOffer.introBillingPeriod,
                                monthlyOffer.introBillingCycleCount);
                        if (cycleDur != null && totalDur != null) {
                            monthlyOfferSummary.setText(activity.getString(
                                    R.string.pro_intro_multi_then_month_fmt,
                                    wrappedIntro, cycleDur, totalDur, wrappedMonthlyPrice));
                        } else {
                            monthlyOfferSummary.setText(activity.getString(
                                    R.string.pro_intro_then_month_fallback,
                                    wrappedIntro, wrappedMonthlyPrice));
                        }
                    } else {
                        String introDur = formatIsoDurationNoun(
                                activity, monthlyOffer.introBillingPeriod, 1);
                        if (introDur != null) {
                            monthlyOfferSummary.setText(activity.getString(
                                    R.string.pro_intro_then_month_fmt,
                                    wrappedIntro, introDur, wrappedMonthlyPrice));
                        } else {
                            monthlyOfferSummary.setText(activity.getString(
                                    R.string.pro_intro_then_month_fallback,
                                    wrappedIntro, wrappedMonthlyPrice));
                        }
                    }
                    monthlyOfferSummary.setVisibility(View.VISIBLE);
                } else {
                    monthlyOfferSummary.setVisibility(View.GONE);
                }

                boolean isActiveMonthly = snap.isSubscriptionActive()
                        && ProSkuCatalog.SKU_MONTHLY.equals(snap.activeProductId);
                monthlyActiveBadge.setVisibility(isActiveMonthly ? View.VISIBLE : View.GONE);
            } else {
                monthlyCard.setVisibility(View.GONE);
            }

            // Bind Lifetime Card
            if (lifetimeOffer != null) {
                lifetimeCard.setVisibility(View.VISIBLE);
                String wrappedLifetimePrice = bidi.unicodeWrap(lifetimeOffer.formattedPrice);
                lifetimePrice.setText(wrappedLifetimePrice);
                if (lifetimeSubtitle != null) {
                    lifetimeSubtitle.setText((snap.isSubscriptionActive() || snap.isSuspended())
                            ? R.string.pro_plan_lifetime_sub_active_subscriber
                            : R.string.pro_plan_lifetime_sub);
                }
            } else {
                lifetimeCard.setVisibility(View.GONE);
            }

            // Ensure selectedSku points to an available, enabled plan card
            if (!isSelectable(selectedSku[0], snap, annualOffer, monthlyOffer, lifetimeOffer)) {
                if (annualOffer != null && subsAllowed) {
                    selectedSku[0] = ProSkuCatalog.SKU_ANNUAL;
                } else if (monthlyOffer != null && subsAllowed) {
                    selectedSku[0] = ProSkuCatalog.SKU_MONTHLY;
                } else if (lifetimeOffer != null) {
                    selectedSku[0] = ProSkuCatalog.SKU_LIFETIME;
                }
            }

            boolean hasValidSelection = isSelectable(
                    selectedSku[0], snap, annualOffer, monthlyOffer, lifetimeOffer);
            applyCardSelection(annualCard, hasValidSelection && ProSkuCatalog.SKU_ANNUAL.equals(selectedSku[0]));
            applyCardSelection(monthlyCard, hasValidSelection && ProSkuCatalog.SKU_MONTHLY.equals(selectedSku[0]));
            applyCardSelection(lifetimeCard, hasValidSelection && ProSkuCatalog.SKU_LIFETIME.equals(selectedSku[0]));

            // Update Primary CTA state & copy
            updatePrimaryCta(activity, primaryCta, snap, selectedSku[0], bidi);
            } finally {
                if (dialog.isShowing()) {
                    PaneModalHelper.reclampHeight(dialog);
                }
            }
        };

        annualCard.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            userPickedPlan[0] = true;
            selectedSku[0] = ProSkuCatalog.SKU_ANNUAL;
            if (onPlanSelected != null) onPlanSelected.accept(selectedSku[0]);
            bindRef[0].run();
        });
        monthlyCard.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            userPickedPlan[0] = true;
            selectedSku[0] = ProSkuCatalog.SKU_MONTHLY;
            if (onPlanSelected != null) onPlanSelected.accept(selectedSku[0]);
            bindRef[0].run();
        });
        lifetimeCard.setOnClickListener(v -> {
            userPickedPlan[0] = true;
            selectedSku[0] = ProSkuCatalog.SKU_LIFETIME;
            if (onPlanSelected != null) onPlanSelected.accept(selectedSku[0]);
            bindRef[0].run();
        });

        billingRetryBtn.setOnClickListener(v -> {
            billingProgress.setVisibility(View.VISIBLE);
            billingStateMsg.setText(activity.getString(R.string.pro_loading_plans));
            billingStateMsg.setVisibility(View.VISIBLE);
            billingRetryBtn.setVisibility(View.GONE);
            setCtaEnabled(primaryCta, false,
                    activity.getString(R.string.pro_loading_plans_short));
            if (dialog.isShowing()) {
                PaneModalHelper.reclampHeight(dialog);
            }
            manager.refreshCatalog();
        });

        primaryCta.setOnClickListener(v -> {
            if (!v.isEnabled()) return;
            ProEntitlementManager.EntitlementSnapshot snap = latestSnap[0];
            String target = selectedSku[0];
            if (snap.isLifetime()) return;
            if (snap.hasPendingPurchase() || snap.hasPendingPlanChangeUpdate) return;
            if (snap.isSubscriptionActive() && target.equals(snap.activeProductId)) return;
            if (target.equals(snap.scheduledDeferredTargetSku)) return;
            if (snap.isSuspended() && ProSkuCatalog.isSubscriptionSku(target)) {
                openManageSubscription(activity, snap.activeProductId);
                return;
            }

            BillingGateway.GatewayResult res = manager.launchPurchase(activity, target);
            if (!res.isOk()) {
                Log.w(TAG, "launchPurchase failed: code=" + res.responseCode
                        + ", debug=" + res.debugMessage);
                int msgRes = billingErrorStringRes(res.responseCode);
                Toast.makeText(activity, msgRes, Toast.LENGTH_SHORT).show();
            }
        });

        restoreBtn.setOnClickListener(v -> {
            if (restoreInFlight[0]) return;
            restoreInFlight[0] = true;
            restoreBtn.setEnabled(false);
            restoreBtn.setAlpha(0.5f);
            restoreBtn.setText(activity.getString(R.string.pro_restoring));
            manager.restorePurchases((restoredPro, snapshot, errorResponseCode) -> {
                restoreInFlight[0] = false;
                if (!dialog.isShowing() || activity.isFinishing() || activity.isDestroyed()) return;
                restoreBtn.setEnabled(true);
                restoreBtn.setAlpha(1f);
                restoreBtn.setText(activity.getString(R.string.pro_restore_purchases));
                latestSnap[0] = snapshot;
                bindRef[0].run();
                if (errorResponseCode != BillingClient.BillingResponseCode.OK) {
                    Toast.makeText(activity,
                            billingErrorStringRes(errorResponseCode),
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

        ProEntitlementManager.EntitlementListener listener =
                new ProEntitlementManager.EntitlementListener() {
                    @Override
                    public void onEntitlementChanged(
                            @NonNull ProEntitlementManager.EntitlementSnapshot snapshot) {
                        latestSnap[0] = snapshot;
                        if (dialog.isShowing()) {
                            bindRef[0].run();
                        }
                    }

                    @Override
                    public void onBillingError(int responseCode) {
                        if (!activity.isFinishing() && !activity.isDestroyed()
                                && dialog.isShowing()) {
                            Toast.makeText(activity,
                                    billingErrorStringRes(responseCode),
                                    Toast.LENGTH_LONG).show();
                        }
                    }
                };

        dialog.setOnDismissListener(d -> {
            Dialog child = cancelSubDialogRef[0];
            cancelSubDialogRef[0] = null;
            if (child != null && child.isShowing()) {
                dismissingChildByParent[0] = true;
                try {
                    child.dismiss();
                } catch (Exception ignored) {
                }
            }
            manager.removeListener(listener);
            if (onDismiss != null) onDismiss.run();
        });

        // Initial bind, show dialog, attach listener only after show() succeeds (preventing
        // listener leak if show() throws BadTokenException), then trigger catalog fetch if needed
        // so synchronous CatalogLoadState.LOADING transitions update the visible sheet cleanly.
        bindRef[0].run();

        OptionsSheet.setAnchorView(anchorView);
        OptionsSheet.styleAsWideCentered(dialog);
        dialog.show();
        manager.addListener(listener);
        boolean catalogIncomplete = (latestSnap[0].subscriptionsSupported
                && (!latestSnap[0].offers.containsKey(ProSkuCatalog.SKU_ANNUAL)
                        || !latestSnap[0].offers.containsKey(ProSkuCatalog.SKU_MONTHLY)))
                || !latestSnap[0].offers.containsKey(ProSkuCatalog.SKU_LIFETIME);
        if (catalogIncomplete
                && !latestSnap[0].isLifetime()
                && latestSnap[0].catalogLoadState != ProEntitlementManager.CatalogLoadState.LOADING
                && !latestSnap[0].billingUnavailable) {
            manager.refreshCatalog();
        }
        maybeShowCancelSubPrompt.run();
        return dialog;
    }

    private static boolean isSelectable(@NonNull String sku,
                                        @NonNull ProEntitlementManager.EntitlementSnapshot snap,
                                        @Nullable BillingGateway.ProductOfferInfo annual,
                                        @Nullable BillingGateway.ProductOfferInfo monthly,
                                        @Nullable BillingGateway.ProductOfferInfo lifetime) {
        if (ProSkuCatalog.SKU_ANNUAL.equals(sku)) {
            return annual != null && snap.subscriptionsSupported;
        }
        if (ProSkuCatalog.SKU_MONTHLY.equals(sku)) {
            return monthly != null && snap.subscriptionsSupported;
        }
        if (ProSkuCatalog.SKU_LIFETIME.equals(sku)) {
            return lifetime != null;
        }
        return false;
    }

    private static void applyCardSelection(@NonNull View card, boolean selected) {
        card.setSelected(selected);
        card.setBackgroundResource(selected
                ? R.drawable.bg_pill_option_selected
                : R.drawable.bg_pill_option);
    }

    private static void updatePrimaryCta(@NonNull Context ctx,
                                         @NonNull TextView cta,
                                         @NonNull ProEntitlementManager.EntitlementSnapshot snap,
                                         @NonNull String selectedSku,
                                         @NonNull BidiFormatter bidi) {
        if (snap.hasPendingPurchase() || snap.hasPendingPlanChangeUpdate) {
            setCtaEnabled(cta, false, ctx.getString(R.string.pro_cta_purchase_pending));
            return;
        }
        if (snap.isSuspended() && ProSkuCatalog.isSubscriptionSku(selectedSku)) {
            setCtaEnabled(cta, true, ctx.getString(R.string.pro_manage_subscription));
            return;
        }
        BillingGateway.ProductOfferInfo offer = snap.getOffer(selectedSku);
        if (offer == null) {
            setCtaEnabled(cta, false, ctx.getString(R.string.pro_cta_unavailable));
            return;
        }
        if (ProSkuCatalog.isSubscriptionSku(selectedSku) && !snap.subscriptionsSupported) {
            setCtaEnabled(cta, false, ctx.getString(R.string.pro_cta_unavailable));
            return;
        }
        if (snap.isSubscriptionActive() && selectedSku.equals(snap.activeProductId)) {
            setCtaEnabled(cta, false, ctx.getString(R.string.pro_cta_current_plan));
            return;
        }
        if (selectedSku.equals(snap.scheduledDeferredTargetSku)) {
            setCtaEnabled(cta, false, ctx.getString(R.string.pro_cta_switch_scheduled));
            return;
        }

        String wrappedPrice = bidi.unicodeWrap(offer.formattedPrice);
        boolean eligibleForPromo = !snap.isSubscriptionActive()
                && !snap.isSuspended()
                && !snap.hasPendingPurchase();
        String label;
        if (ProSkuCatalog.SKU_LIFETIME.equals(selectedSku)) {
            label = ctx.getString(R.string.pro_cta_unlock_lifetime_fmt, wrappedPrice);
        } else if (snap.isSubscriptionActive()) {
            label = ctx.getString(R.string.pro_cta_switch_plan_fmt,
                    planDisplayName(ctx, selectedSku));
        } else if (ProSkuCatalog.isSubscriptionSku(selectedSku)
                && eligibleForPromo
                && offer.hasFreeTrial) {
            String trialDur = formatIsoPeriod(ctx, offer.freeTrialPeriod);
            label = trialDur != null
                    ? ctx.getString(R.string.pro_cta_start_trial_fmt, trialDur)
                    : ctx.getString(R.string.pro_cta_start_trial_fallback);
        } else if (ProSkuCatalog.isSubscriptionSku(selectedSku)
                && eligibleForPromo
                && offer.hasIntroOffer
                && !offer.hasFreeTrial) {
            String wrappedIntroPrice = (offer.introFormattedPrice != null
                    && !offer.introFormattedPrice.isEmpty())
                    ? bidi.unicodeWrap(offer.introFormattedPrice)
                    : wrappedPrice;
            label = ctx.getString(R.string.pro_cta_start_intro_offer, wrappedIntroPrice);
        } else if (ProSkuCatalog.SKU_ANNUAL.equals(selectedSku)) {
            label = ctx.getString(R.string.pro_cta_subscribe_annual_fmt, wrappedPrice);
        } else {
            label = ctx.getString(R.string.pro_cta_subscribe_monthly_fmt, wrappedPrice);
        }
        setCtaEnabled(cta, true, label);
    }

    private static void setCtaEnabled(@NonNull TextView cta, boolean enabled, @NonNull String text) {
        cta.setText(text);
        cta.setEnabled(enabled);
        cta.setAlpha(enabled ? 1f : 0.5f);
    }

    @StringRes
    static int billingErrorStringRes(int responseCode) {
        switch (responseCode) {
            case BillingClient.BillingResponseCode.ITEM_ALREADY_OWNED:
                return R.string.pro_purchase_already_owned;
            case BillingClient.BillingResponseCode.BILLING_UNAVAILABLE:
                return R.string.pro_billing_unavailable;
            case BillingClient.BillingResponseCode.SERVICE_UNAVAILABLE:
            case BillingClient.BillingResponseCode.NETWORK_ERROR:
            case BillingClient.BillingResponseCode.SERVICE_DISCONNECTED:
                return R.string.pro_purchase_service_unavailable;
            case BillingClient.BillingResponseCode.ITEM_UNAVAILABLE:
                return R.string.pro_purchase_item_unavailable;
            case BillingClient.BillingResponseCode.FEATURE_NOT_SUPPORTED:
                return R.string.pro_subs_unsupported;
            default:
                return R.string.pro_purchase_error_generic;
        }
    }

    @Nullable
    static Dialog showCancelRecurringSubDialog(@NonNull Activity activity,
                                               @Nullable View anchorView,
                                               @Nullable String recurringSubSku,
                                               @NonNull boolean[] dismissingChildByParent) {
        if (activity.isFinishing() || activity.isDestroyed()) return null;
        OptionsSheet.setAnchorView(anchorView);
        Dialog d = OptionsSheet.showConfirm(
                activity,
                activity.getString(R.string.pro_cancel_recurring_title),
                activity.getString(R.string.pro_cancel_recurring_msg),
                activity.getString(R.string.pro_manage_subscription),
                R.drawable.ic_warning,
                false,
                () -> openManageSubscription(activity, recurringSubSku));
        d.setOnDismissListener(dialog -> {
            if (!dismissingChildByParent[0]
                    && !activity.isChangingConfigurations()
                    && !activity.isFinishing()
                    && !activity.isDestroyed()) {
                ProEntitlementManager.get(activity).acknowledgeCancelRecurringSubPrompt();
            }
        });
        return d;
    }

    /**
     * Suppresses the next warm-resume App Open ad and launches Google Play's Manage Subscription
     * deep-link for {@code activeProductId}, with graceful {@link ActivityNotFoundException}
     * handling.
     */
    static void openManageSubscription(@NonNull Activity activity,
                                       @Nullable String activeProductId) {
        String url = ProSkuCatalog.buildManageSubscriptionUrl(activeProductId);
        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(url));
        AdMobManager.get(activity).suppressNextAppOpen();
        try {
            activity.startActivity(intent);
        } catch (ActivityNotFoundException e) {
            AdMobManager.get(activity).clearSuppressNextAppOpen();
            Toast.makeText(activity, R.string.pro_manage_sub_open_failed, Toast.LENGTH_SHORT).show();
        }
    }

    @NonNull
    static String planDisplayName(@NonNull Context ctx, @Nullable String sku) {
        if (ProSkuCatalog.SKU_ANNUAL.equals(sku)) {
            return ctx.getString(R.string.pro_plan_annual_title);
        }
        if (ProSkuCatalog.SKU_MONTHLY.equals(sku)) {
            return ctx.getString(R.string.pro_plan_monthly_title);
        }
        if (ProSkuCatalog.SKU_LIFETIME.equals(sku)) {
            return ctx.getString(R.string.pro_plan_lifetime_title);
        }
        return ctx.getString(R.string.pro_brand_name);
    }

    /**
     * Computes a secondary per-month equivalent string from an annual offer's
     * {@code priceAmountMicros / 12} using {@link NumberFormat#getCurrencyInstance(Locale)}
     * and {@link Currency#getInstance(String)}.
     */
    @Nullable
    static String formatAnnualMonthlyEquivalent(@NonNull BillingGateway.ProductOfferInfo offer) {
        if (offer.priceAmountMicros <= 0L || offer.priceCurrencyCode.isEmpty()) {
            return null;
        }
        try {
            Currency currency = Currency.getInstance(offer.priceCurrencyCode);
            NumberFormat nf = NumberFormat.getCurrencyInstance(Locale.getDefault());
            nf.setCurrency(currency);
            double monthlyAmount = (offer.priceAmountMicros / 1_000_000.0) / 12.0;
            return nf.format(monthlyAmount);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Formats the intermediate introductory offer phase (e.g. {@code "$19.99 for 1 year"} or
     * {@code "$1.99 per month for 3 months"}) with bidi-wrapped dynamic prices and durations.
     */
    @NonNull
    static String formatIntroPhaseClause(@NonNull Context ctx,
                                         @NonNull BillingGateway.ProductOfferInfo offer,
                                         @NonNull BidiFormatter bidi) {
        String wrappedIntro = bidi.unicodeWrap(offer.introFormattedPrice);
        if (offer.introBillingCycleCount > 1) {
            String cycleDur = formatIsoSingleCycleUnit(ctx, offer.introBillingPeriod);
            String totalDur = formatIsoDurationNoun(
                    ctx, offer.introBillingPeriod, offer.introBillingCycleCount);
            if (cycleDur != null && totalDur != null) {
                return ctx.getString(
                        R.string.pro_intro_phase_multi_fmt, wrappedIntro, cycleDur, totalDur);
            }
            return ctx.getString(R.string.pro_intro_phase_fallback, wrappedIntro);
        }
        String introDur = formatIsoDurationNoun(ctx, offer.introBillingPeriod, 1);
        if (introDur != null) {
            return ctx.getString(R.string.pro_intro_phase_fmt, wrappedIntro, introDur);
        }
        return ctx.getString(R.string.pro_intro_phase_fallback, wrappedIntro);
    }

    /** Formats an ISO-8601 Play Billing period (e.g. {@code P7D}, {@code P1W}, {@code P1M}). */
    @Nullable
    static String formatIsoPeriod(@NonNull Context ctx, @Nullable String isoPeriod) {
        if (isoPeriod == null || isoPeriod.length() < 3 || isoPeriod.charAt(0) != 'P') {
            return null;
        }
        char unit = isoPeriod.charAt(isoPeriod.length() - 1);
        String numPart = isoPeriod.substring(1, isoPeriod.length() - 1);
        int count;
        try {
            count = Integer.parseInt(numPart);
        } catch (NumberFormatException e) {
            return null;
        }
        if (count <= 0) {
            return null;
        }
        String formatted;
        if (unit == 'W') {
            int days = count * 7;
            formatted = ctx.getString(R.string.pro_period_days_fmt, days);
        } else if (unit == 'D') {
            formatted = ctx.getString(R.string.pro_period_days_fmt, count);
        } else if (unit == 'M') {
            formatted = count == 1
                    ? ctx.getString(R.string.pro_period_one_month)
                    : ctx.getString(R.string.pro_period_months_fmt, count);
        } else if (unit == 'Y') {
            formatted = count == 1
                    ? ctx.getString(R.string.pro_period_one_year)
                    : ctx.getString(R.string.pro_period_years_fmt, count);
        } else {
            return null;
        }
        return BidiFormatter.getInstance().unicodeWrap(formatted);
    }

    /**
     * Formats an ISO-8601 Play Billing period multiplied by {@code billingCycleCount}
     * into a grammatical noun-form duration (e.g. {@code "7 days"}, {@code "3 months"},
     * {@code "1 year"}) for introductory offer copy.
     */
    @Nullable
    static String formatIsoDurationNoun(@NonNull Context ctx,
                                        @Nullable String isoPeriod,
                                        int billingCycleCount) {
        if (isoPeriod == null || isoPeriod.length() < 3 || isoPeriod.charAt(0) != 'P') {
            return null;
        }
        char unit = isoPeriod.charAt(isoPeriod.length() - 1);
        String numPart = isoPeriod.substring(1, isoPeriod.length() - 1);
        int count;
        try {
            count = Integer.parseInt(numPart);
        } catch (NumberFormatException e) {
            return null;
        }
        if (count <= 0) {
            return null;
        }
        int cycles = Math.max(1, billingCycleCount);
        int totalCount = count * cycles;
        String formatted;
        if (unit == 'W') {
            int days = totalCount * 7;
            formatted = ctx.getResources().getQuantityString(R.plurals.pro_duration_days, days, days);
        } else if (unit == 'D') {
            formatted = ctx.getResources().getQuantityString(
                    R.plurals.pro_duration_days, totalCount, totalCount);
        } else if (unit == 'M') {
            formatted = ctx.getResources().getQuantityString(
                    R.plurals.pro_duration_months, totalCount, totalCount);
        } else if (unit == 'Y') {
            formatted = ctx.getResources().getQuantityString(
                    R.plurals.pro_duration_years, totalCount, totalCount);
        } else {
            return null;
        }
        return BidiFormatter.getInstance().unicodeWrap(formatted);
    }

    /**
     * Formats a single billing cycle unit for {@code "per %2$s"} intro copy without a leading
     * {@code "1 "} when the ISO-8601 period has count 1 (e.g. {@code P1M} -> {@code "month"}),
     * falling back to {@link #formatIsoDurationNoun(Context, String, int)} for multi-unit periods
     * (e.g. {@code P3M} -> {@code "3 months"}).
     */
    @Nullable
    static String formatIsoSingleCycleUnit(@NonNull Context ctx, @Nullable String isoPeriod) {
        if (isoPeriod == null || isoPeriod.length() < 3 || isoPeriod.charAt(0) != 'P') {
            return null;
        }
        char unit = isoPeriod.charAt(isoPeriod.length() - 1);
        String numPart = isoPeriod.substring(1, isoPeriod.length() - 1);
        int count;
        try {
            count = Integer.parseInt(numPart);
        } catch (NumberFormatException e) {
            return null;
        }
        if (count <= 0) {
            return null;
        }
        if (count == 1) {
            String formatted;
            if (unit == 'D') {
                formatted = ctx.getString(R.string.pro_unit_day);
            } else if (unit == 'W') {
                formatted = ctx.getString(R.string.pro_unit_week);
            } else if (unit == 'M') {
                formatted = ctx.getString(R.string.pro_unit_month);
            } else if (unit == 'Y') {
                formatted = ctx.getString(R.string.pro_unit_year);
            } else {
                return null;
            }
            return BidiFormatter.getInstance().unicodeWrap(formatted);
        }
        return formatIsoDurationNoun(ctx, isoPeriod, 1);
    }
}
