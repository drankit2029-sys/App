package com.takeone.studio;

import android.net.Uri;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.billingclient.api.ProductDetails;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Canonical catalog of TakeOne Pro Google Play Billing product IDs, base plan IDs,
 * offer-selection helpers, and Play Console Manage Subscription URL builders.
 *
 * <p>Two distinct subscription Product IDs ({@link #SKU_MONTHLY} and {@link #SKU_ANNUAL})
 * allow client-only entitlement identification directly from {@code Purchase.getProducts()}
 * without a backend server. All prices are always fetched dynamically from Google Play
 * {@link ProductDetails} and are never hardcoded.</p>
 */
public final class ProSkuCatalog {

    public static final String PACKAGE_NAME = "com.takeone.studio";

    public static final String SKU_MONTHLY = "takeone_pro_monthly";
    public static final String BASE_PLAN_MONTHLY = "monthly-base";

    public static final String SKU_ANNUAL = "takeone_pro_annual";
    public static final String BASE_PLAN_ANNUAL = "annual-base";

    public static final String SKU_LIFETIME = "takeone_pro_lifetime";

    public static final List<String> ALL_SUBSCRIPTION_SKUS =
            Collections.unmodifiableList(Arrays.asList(SKU_MONTHLY, SKU_ANNUAL));

    public static final List<String> ALL_INAPP_SKUS =
            Collections.unmodifiableList(Collections.singletonList(SKU_LIFETIME));

    private static final String PLAY_SUBSCRIPTIONS_BASE_URL =
            "https://play.google.com/store/account/subscriptions";

    private ProSkuCatalog() {}

    public static boolean isSubscriptionSku(@Nullable String productId) {
        return SKU_MONTHLY.equals(productId) || SKU_ANNUAL.equals(productId);
    }

    public static boolean isLifetimeSku(@Nullable String productId) {
        return SKU_LIFETIME.equals(productId);
    }

    public static boolean isKnownProSku(@Nullable String productId) {
        return isSubscriptionSku(productId) || isLifetimeSku(productId);
    }

    @Nullable
    public static String expectedBasePlanId(@Nullable String productId) {
        if (SKU_MONTHLY.equals(productId)) {
            return BASE_PLAN_MONTHLY;
        }
        if (SKU_ANNUAL.equals(productId)) {
            return BASE_PLAN_ANNUAL;
        }
        return null;
    }

    /**
     * Selects the best {@link ProductDetails.SubscriptionOfferDetails} for a subscription
     * product. On {@link #SKU_ANNUAL}, prefers an eligible free-trial offer first, then an
     * introductory discounted offer, then the base plan offer ({@code offerId == null}).
     * On {@link #SKU_MONTHLY} (or when no promo offer is available), falls back to the
     * matching base plan offer, or the first offer returned by Play Billing.
     */
    @Nullable
    public static ProductDetails.SubscriptionOfferDetails selectBestSubscriptionOffer(
            @NonNull ProductDetails productDetails) {
        List<ProductDetails.SubscriptionOfferDetails> offers =
                productDetails.getSubscriptionOfferDetails();
        if (offers == null || offers.isEmpty()) {
            return null;
        }
        String productId = productDetails.getProductId();
        String targetBasePlan = expectedBasePlanId(productId);
        boolean preferTrialOrIntro = SKU_ANNUAL.equals(productId);

        ProductDetails.SubscriptionOfferDetails bestFreeTrial = null;
        ProductDetails.SubscriptionOfferDetails bestIntroOffer = null;
        ProductDetails.SubscriptionOfferDetails basePlanOffer = null;
        ProductDetails.SubscriptionOfferDetails anyMatchingBasePlan = null;
        ProductDetails.SubscriptionOfferDetails firstNonNullOffer = null;

        for (ProductDetails.SubscriptionOfferDetails offer : offers) {
            if (offer == null) continue;
            String token = offer.getOfferToken();
            if (token == null || token.isEmpty()) continue;
            if (firstNonNullOffer == null) {
                firstNonNullOffer = offer;
            }
            if (targetBasePlan != null && !targetBasePlan.equals(offer.getBasePlanId())) {
                continue;
            }
            if (anyMatchingBasePlan == null) {
                anyMatchingBasePlan = offer;
            }
            if (offer.getOfferId() == null) {
                if (basePlanOffer == null) {
                    basePlanOffer = offer;
                }
            } else if (preferTrialOrIntro) {
                if (offer.getPricingPhases() == null) continue;
                List<ProductDetails.PricingPhase> phases =
                        offer.getPricingPhases().getPricingPhaseList();
                if (hasFreeTrialPhase(phases)) {
                    if (bestFreeTrial == null) {
                        bestFreeTrial = offer;
                    }
                } else if (hasIntroDiscountPhase(phases)) {
                    if (bestIntroOffer == null) {
                        bestIntroOffer = offer;
                    }
                }
            }
        }

        if (bestFreeTrial != null) return bestFreeTrial;
        if (bestIntroOffer != null) return bestIntroOffer;
        if (basePlanOffer != null) return basePlanOffer;
        if (anyMatchingBasePlan != null) return anyMatchingBasePlan;
        return firstNonNullOffer;
    }

    /**
     * Selects the base-plan {@link ProductDetails.SubscriptionOfferDetails}
     * ({@code offerId == null}) matching the expected base plan ID for the product
     * (e.g., {@link #BASE_PLAN_ANNUAL} or {@link #BASE_PLAN_MONTHLY}), used for
     * subscription plan switches where introductory or free-trial offers should not
     * be passed.
     */
    @Nullable
    public static ProductDetails.SubscriptionOfferDetails selectBasePlanSubscriptionOffer(
            @NonNull ProductDetails productDetails) {
        List<ProductDetails.SubscriptionOfferDetails> offers =
                productDetails.getSubscriptionOfferDetails();
        if (offers == null || offers.isEmpty()) {
            return null;
        }
        String targetBasePlan = expectedBasePlanId(productDetails.getProductId());
        ProductDetails.SubscriptionOfferDetails anyBasePlanOffer = null;
        for (ProductDetails.SubscriptionOfferDetails offer : offers) {
            if (offer == null) continue;
            String token = offer.getOfferToken();
            if (token == null || token.isEmpty()) continue;
            if (offer.getOfferId() != null) continue;
            if (targetBasePlan == null || targetBasePlan.equals(offer.getBasePlanId())) {
                return offer;
            }
            if (anyBasePlanOffer == null) {
                anyBasePlanOffer = offer;
            }
        }
        return anyBasePlanOffer;
    }

    /**
     * Selects the best {@link ProductDetails.OneTimePurchaseOfferDetails} using Play Billing
     * Library 8.x's {@code getOneTimePurchaseOfferDetailsList()}, preferring an offer with
     * a non-empty {@code offerToken}.
     */
    @Nullable
    @SuppressWarnings("deprecation")
    public static ProductDetails.OneTimePurchaseOfferDetails selectBestOneTimeOffer(
            @NonNull ProductDetails productDetails) {
        List<ProductDetails.OneTimePurchaseOfferDetails> offers =
                productDetails.getOneTimePurchaseOfferDetailsList();
        if (offers == null || offers.isEmpty()) {
            return productDetails.getOneTimePurchaseOfferDetails();
        }
        ProductDetails.OneTimePurchaseOfferDetails firstNonNull = null;
        for (ProductDetails.OneTimePurchaseOfferDetails offer : offers) {
            if (offer == null) continue;
            if (firstNonNull == null) {
                firstNonNull = offer;
            }
            if (offer.getOfferToken() != null && !offer.getOfferToken().isEmpty()) {
                return offer;
            }
        }
        return firstNonNull;
    }

    /**
     * Builds the Google Play Manage Subscription deep-link URL for the active subscription SKU.
     * When {@code activeProductId} is a known subscription SKU, links directly to that SKU;
     * otherwise links to the package subscriptions page.
     */
    @NonNull
    public static String buildManageSubscriptionUrl(@Nullable String activeProductId) {
        if (isSubscriptionSku(activeProductId)) {
            String encodedSku = Uri.encode(activeProductId);
            return PLAY_SUBSCRIPTIONS_BASE_URL
                    + "?sku=" + encodedSku
                    + "&package=" + PACKAGE_NAME;
        }
        return PLAY_SUBSCRIPTIONS_BASE_URL + "?package=" + PACKAGE_NAME;
    }

    private static boolean hasFreeTrialPhase(@Nullable List<ProductDetails.PricingPhase> phases) {
        if (phases == null || phases.isEmpty()) return false;
        for (ProductDetails.PricingPhase phase : phases) {
            if (phase != null && phase.getPriceAmountMicros() == 0L) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasIntroDiscountPhase(
            @Nullable List<ProductDetails.PricingPhase> phases) {
        if (phases == null || phases.size() < 2) return false;
        ProductDetails.PricingPhase first = phases.get(0);
        ProductDetails.PricingPhase last = phases.get(phases.size() - 1);
        return first != null && last != null
                && first.getPriceAmountMicros() > 0L
                && first.getPriceAmountMicros() < last.getPriceAmountMicros();
    }
}
