package com.takeone.studio;

import android.app.Activity;
import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import com.android.billingclient.api.AcknowledgePurchaseParams;
import com.android.billingclient.api.BillingClient;
import com.android.billingclient.api.BillingClientStateListener;
import com.android.billingclient.api.BillingFlowParams;
import com.android.billingclient.api.BillingResult;
import com.android.billingclient.api.InAppMessageParams;
import com.android.billingclient.api.InAppMessageResult;
import com.android.billingclient.api.PendingPurchasesParams;
import com.android.billingclient.api.ProductDetails;
import com.android.billingclient.api.Purchase;
import com.android.billingclient.api.QueryProductDetailsParams;
import com.android.billingclient.api.QueryProductDetailsResult;
import com.android.billingclient.api.QueryPurchasesParams;
import com.android.billingclient.api.UnfetchedProduct;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Injectable abstraction over Google Play Billing Library 8.3.0 so
 * {@link ProEntitlementManager} can be unit-tested on the JVM without Play Services,
 * paired with the production {@link PlayBillingGateway} implementation.
 */
public interface BillingGateway {

    /** Replacement mode for subscription plan switches (Monthly <-> Annual). */
    enum ReplacementPlanMode {
        NONE,
        WITH_TIME_PRORATION,
        DEFERRED
    }

    /** Immutable result wrapper mirroring {@link BillingResult}. */
    final class GatewayResult {
        public final int responseCode;
        @NonNull
        public final String debugMessage;

        public GatewayResult(int responseCode, @Nullable String debugMessage) {
            this.responseCode = responseCode;
            this.debugMessage = debugMessage != null ? debugMessage : "";
        }

        public boolean isOk() {
            return responseCode == BillingClient.BillingResponseCode.OK;
        }

        @NonNull
        public static GatewayResult ok() {
            return new GatewayResult(BillingClient.BillingResponseCode.OK, "");
        }

        @NonNull
        public static GatewayResult of(int responseCode, @Nullable String debugMessage) {
            return new GatewayResult(responseCode, debugMessage);
        }

        @NonNull
        public static GatewayResult from(@NonNull BillingResult result) {
            return new GatewayResult(result.getResponseCode(), result.getDebugMessage());
        }
    }

    /** Immutable localized pricing and offer metadata for a TakeOne Pro SKU. */
    final class ProductOfferInfo {
        @NonNull public final String productId;
        @NonNull public final String productType;
        @NonNull public final String title;
        @NonNull public final String description;
        @Nullable public final String offerToken;
        @Nullable public final String basePlanId;
        @Nullable public final String offerId;
        @NonNull public final String formattedPrice;
        public final long priceAmountMicros;
        @NonNull public final String priceCurrencyCode;
        @Nullable public final String billingPeriod;
        public final boolean hasFreeTrial;
        @Nullable public final String freeTrialPeriod;
        public final boolean hasIntroOffer;
        @Nullable public final String introFormattedPrice;
        @Nullable public final String introBillingPeriod;
        public final int introBillingCycleCount;
        @Nullable public final String basePlanOfferToken;

        public ProductOfferInfo(
                @NonNull String productId,
                @NonNull String productType,
                @NonNull String title,
                @NonNull String description,
                @Nullable String offerToken,
                @Nullable String basePlanId,
                @Nullable String offerId,
                @NonNull String formattedPrice,
                long priceAmountMicros,
                @NonNull String priceCurrencyCode,
                @Nullable String billingPeriod,
                boolean hasFreeTrial,
                @Nullable String freeTrialPeriod,
                boolean hasIntroOffer,
                @Nullable String introFormattedPrice,
                @Nullable String introBillingPeriod,
                int introBillingCycleCount) {
            this(productId, productType, title, description, offerToken, basePlanId, offerId,
                    formattedPrice, priceAmountMicros, priceCurrencyCode, billingPeriod,
                    hasFreeTrial, freeTrialPeriod, hasIntroOffer, introFormattedPrice,
                    introBillingPeriod, introBillingCycleCount, null);
        }

        public ProductOfferInfo(
                @NonNull String productId,
                @NonNull String productType,
                @NonNull String title,
                @NonNull String description,
                @Nullable String offerToken,
                @Nullable String basePlanId,
                @Nullable String offerId,
                @NonNull String formattedPrice,
                long priceAmountMicros,
                @NonNull String priceCurrencyCode,
                @Nullable String billingPeriod,
                boolean hasFreeTrial,
                @Nullable String freeTrialPeriod,
                boolean hasIntroOffer,
                @Nullable String introFormattedPrice,
                @Nullable String introBillingPeriod,
                int introBillingCycleCount,
                @Nullable String basePlanOfferToken) {
            this.productId = productId;
            this.productType = productType;
            this.title = title;
            this.description = description;
            this.offerToken = offerToken;
            this.basePlanId = basePlanId;
            this.offerId = offerId;
            this.formattedPrice = formattedPrice;
            this.priceAmountMicros = priceAmountMicros;
            this.priceCurrencyCode = priceCurrencyCode;
            this.billingPeriod = billingPeriod;
            this.hasFreeTrial = hasFreeTrial;
            this.freeTrialPeriod = freeTrialPeriod;
            this.hasIntroOffer = hasIntroOffer;
            this.introFormattedPrice = introFormattedPrice;
            this.introBillingPeriod = introBillingPeriod;
            this.introBillingCycleCount = introBillingCycleCount;
            this.basePlanOfferToken = basePlanOfferToken;
        }
    }

    /** Immutable snapshot of {@link Purchase.PendingPurchaseUpdate}. */
    final class PendingUpdateSnapshot {
        @NonNull public final List<String> products;
        @NonNull public final String purchaseToken;

        public PendingUpdateSnapshot(@NonNull List<String> products,
                                     @NonNull String purchaseToken) {
            this.products = Collections.unmodifiableList(new ArrayList<>(products));
            this.purchaseToken = purchaseToken;
        }
    }

    /** Immutable snapshot of {@link Purchase} grounded strictly in client-visible fields. */
    final class PurchaseSnapshot {
        @NonNull public final String productType;
        @NonNull public final List<String> products;
        @NonNull public final String purchaseToken;
        @Nullable public final String orderId;
        public final long purchaseTimeMs;
        public final int purchaseState;
        public final boolean autoRenewing;
        public final boolean acknowledged;
        public final boolean suspended;
        @Nullable public final PendingUpdateSnapshot pendingPurchaseUpdate;

        public PurchaseSnapshot(
                @NonNull String productType,
                @NonNull List<String> products,
                @NonNull String purchaseToken,
                @Nullable String orderId,
                long purchaseTimeMs,
                int purchaseState,
                boolean autoRenewing,
                boolean acknowledged,
                boolean suspended,
                @Nullable PendingUpdateSnapshot pendingPurchaseUpdate) {
            this.productType = productType;
            this.products = Collections.unmodifiableList(new ArrayList<>(products));
            this.purchaseToken = purchaseToken;
            this.orderId = orderId;
            this.purchaseTimeMs = purchaseTimeMs;
            this.purchaseState = purchaseState;
            this.autoRenewing = autoRenewing;
            this.acknowledged = acknowledged;
            this.suspended = suspended;
            this.pendingPurchaseUpdate = pendingPurchaseUpdate;
        }

        @Nullable
        public String primaryProProductId() {
            for (String p : products) {
                if (ProSkuCatalog.isKnownProSku(p)) {
                    return p;
                }
            }
            return products.isEmpty() ? null : products.get(0);
        }
    }

    interface ConnectionListener {
        void onSetupFinished(@NonNull GatewayResult result);
        void onDisconnected();
    }

    interface PurchasesListener {
        void onPurchasesUpdated(@NonNull GatewayResult result,
                                @NonNull List<PurchaseSnapshot> purchases);
    }

    interface ProductDetailsCallback {
        void onProductDetailsResult(@NonNull GatewayResult result,
                                    @NonNull List<ProductOfferInfo> offers);
    }

    interface PurchasesCallback {
        void onPurchasesResult(@NonNull GatewayResult result,
                               @NonNull List<PurchaseSnapshot> purchases);
    }

    interface AcknowledgeCallback {
        void onAcknowledgeResult(@NonNull GatewayResult result);
    }

    interface InAppMessageCallback {
        void onInAppMessageResult(boolean subscriptionStatusUpdated,
                                  @Nullable String purchaseToken);

        default void onInAppMessageLaunchFailed() {
            onInAppMessageResult(false, null);
        }
    }

    void setPurchasesUpdatedListener(@Nullable PurchasesListener listener);

    void startConnection(@NonNull ConnectionListener listener);

    boolean isReady();

    boolean isSubscriptionsSupported();

    void queryProductDetails(@NonNull String productType,
                             @NonNull List<String> productIds,
                             @NonNull ProductDetailsCallback callback);

    void queryPurchases(@NonNull String productType,
                        @NonNull PurchasesCallback callback);

    @NonNull
    GatewayResult launchPurchaseFlow(@NonNull Activity activity,
                                     @NonNull String productId,
                                     @NonNull String productType,
                                     @Nullable String offerToken,
                                     @Nullable String oldPurchaseToken,
                                     @Nullable String oldProductId,
                                     @NonNull ReplacementPlanMode replacementMode);

    void acknowledgePurchase(@NonNull String purchaseToken,
                             @NonNull AcknowledgeCallback callback);

    void showTransactionalInAppMessages(@NonNull Activity activity,
                                        @NonNull InAppMessageCallback callback);

    void endConnection();

    /**
     * Production {@link BillingGateway} backed by Google Play Billing Library 8.3.0.
     *
     * <ul>
     *   <li>Uses {@code enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build())}
     *       without {@code enablePrepaidPlans()}.</li>
     *   <li>Uses {@code enableAutoServiceReconnection()} so {@code onBillingServiceDisconnected()}
     *       strictly logs and updates connection state with no manual reconnect retry loop.</li>
     *   <li>Uses {@code QueryPurchasesParams.Builder.includeSuspendedSubscriptions(true)} for {@code SUBS}.</li>
     *   <li>Uses PBL 8.1+/8.3.0 {@code SubscriptionProductReplacementParams} for subscription plan switches.</li>
     * </ul>
     */
    final class PlayBillingGateway implements BillingGateway {

        private static final String TAG = "TakeOneBilling";

        private final Context appCtx;
        private final Map<String, ProductDetails> cachedProductDetails = new ConcurrentHashMap<>();
        private volatile BillingClient billingClient;
        private volatile PurchasesListener purchasesListener;

        public PlayBillingGateway(@NonNull Context context) {
            this.appCtx = context.getApplicationContext();
        }

        @NonNull
        private synchronized BillingClient ensureClient() {
            if (billingClient == null) {
                billingClient = BillingClient.newBuilder(appCtx)
                        .setListener(this::handlePlayPurchasesUpdated)
                        .enablePendingPurchases(
                                PendingPurchasesParams.newBuilder()
                                        .enableOneTimeProducts()
                                        .build())
                        .enableAutoServiceReconnection()
                        .build();
            }
            return billingClient;
        }

        @Override
        public void setPurchasesUpdatedListener(@Nullable PurchasesListener listener) {
            this.purchasesListener = listener;
        }

        @Override
        public void startConnection(@NonNull ConnectionListener listener) {
            BillingClient client = ensureClient();
            if (client.isReady()) {
                listener.onSetupFinished(GatewayResult.ok());
                return;
            }
            client.startConnection(new BillingClientStateListener() {
                @Override
                public void onBillingSetupFinished(@NonNull BillingResult billingResult) {
                    GatewayResult res = GatewayResult.from(billingResult);
                    if (!res.isOk()) {
                        Log.w(TAG, "Billing setup failed: code=" + res.responseCode
                                + " msg=" + res.debugMessage);
                    }
                    listener.onSetupFinished(res);
                }

                @Override
                public void onBillingServiceDisconnected() {
                    // enableAutoServiceReconnection() handles automatic reconnection;
                    // strictly log and update state with no manual retry loop.
                    Log.w(TAG, "Billing service disconnected; awaiting auto reconnection.");
                    listener.onDisconnected();
                }
            });
        }

        @Override
        public boolean isReady() {
            BillingClient client = billingClient;
            return client != null && client.isReady();
        }

        @Override
        public boolean isSubscriptionsSupported() {
            BillingClient client = billingClient;
            if (client == null || !client.isReady()) {
                return false;
            }
            BillingResult res = client.isFeatureSupported(BillingClient.FeatureType.SUBSCRIPTIONS);
            return res.getResponseCode() == BillingClient.BillingResponseCode.OK;
        }

        @Override
        public void queryProductDetails(@NonNull String productType,
                                        @NonNull List<String> productIds,
                                        @NonNull ProductDetailsCallback callback) {
            if (productIds.isEmpty()) {
                callback.onProductDetailsResult(GatewayResult.ok(), Collections.emptyList());
                return;
            }
            BillingClient client = ensureClient();
            List<QueryProductDetailsParams.Product> productList = new ArrayList<>(productIds.size());
            for (String id : productIds) {
                productList.add(QueryProductDetailsParams.Product.newBuilder()
                        .setProductId(id)
                        .setProductType(productType)
                        .build());
            }
            QueryProductDetailsParams params = QueryProductDetailsParams.newBuilder()
                    .setProductList(productList)
                    .build();
            client.queryProductDetailsAsync(params, (billingResult, productDetailsResult) -> {
                GatewayResult res = GatewayResult.from(billingResult);
                if (!res.isOk() || productDetailsResult == null) {
                    Log.w(TAG, "queryProductDetailsAsync(" + productType + ") failed: code="
                            + res.responseCode + " msg=" + res.debugMessage);
                    callback.onProductDetailsResult(res, Collections.emptyList());
                    return;
                }
                logUnfetchedProducts(productDetailsResult);
                List<ProductDetails> fetched = productDetailsResult.getProductDetailsList();
                List<ProductOfferInfo> offers = new ArrayList<>();
                if (fetched != null) {
                    for (ProductDetails pd : fetched) {
                        if (pd == null) continue;
                        cachedProductDetails.put(pd.getProductId(), pd);
                        ProductOfferInfo info = toProductOfferInfo(pd);
                        if (info != null) {
                            offers.add(info);
                        }
                    }
                }
                callback.onProductDetailsResult(res, offers);
            });
        }

        @Override
        public void queryPurchases(@NonNull String productType,
                                   @NonNull PurchasesCallback callback) {
            BillingClient client = ensureClient();
            QueryPurchasesParams.Builder paramsBuilder = QueryPurchasesParams.newBuilder()
                    .setProductType(productType);
            if (BillingClient.ProductType.SUBS.equals(productType)) {
                paramsBuilder.includeSuspendedSubscriptions(true);
            }
            client.queryPurchasesAsync(paramsBuilder.build(), (billingResult, purchases) -> {
                GatewayResult res = GatewayResult.from(billingResult);
                if (!res.isOk() || purchases == null) {
                    callback.onPurchasesResult(res, Collections.emptyList());
                    return;
                }
                List<PurchaseSnapshot> snapshots = new ArrayList<>(purchases.size());
                for (Purchase p : purchases) {
                    if (p != null) {
                        snapshots.add(toPurchaseSnapshot(productType, p));
                    }
                }
                callback.onPurchasesResult(res, snapshots);
            });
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
            BillingClient client = ensureClient();
            ProductDetails details = cachedProductDetails.get(productId);
            if (details == null) {
                return GatewayResult.of(BillingClient.BillingResponseCode.ITEM_UNAVAILABLE,
                        "ProductDetails not cached for " + productId);
            }

            BillingFlowParams.ProductDetailsParams.Builder pdParams =
                    BillingFlowParams.ProductDetailsParams.newBuilder()
                            .setProductDetails(details);

            boolean isSubscriptionReplacement = oldPurchaseToken != null
                    && !oldPurchaseToken.isEmpty()
                    && oldProductId != null && !oldProductId.isEmpty();

            if (BillingClient.ProductType.SUBS.equals(productType)) {
                boolean isReplacement = isSubscriptionReplacement
                        && replacementMode != ReplacementPlanMode.NONE;
                String effectiveToken = offerToken;
                if (effectiveToken == null || effectiveToken.isEmpty()) {
                    ProductDetails.SubscriptionOfferDetails offer = isReplacement
                            ? ProSkuCatalog.selectBasePlanSubscriptionOffer(details)
                            : ProSkuCatalog.selectBestSubscriptionOffer(details);
                    if (offer != null) {
                        effectiveToken = offer.getOfferToken();
                    }
                }
                if (effectiveToken == null || effectiveToken.isEmpty()) {
                    return GatewayResult.of(BillingClient.BillingResponseCode.ITEM_UNAVAILABLE,
                            isReplacement
                                    ? "Missing base-plan subscription offerToken for replacement "
                                            + productId
                                    : "Missing subscription offerToken for " + productId);
                }
                pdParams.setOfferToken(effectiveToken);

                if (isSubscriptionReplacement
                        && replacementMode != ReplacementPlanMode.NONE) {
                    int mode = replacementMode == ReplacementPlanMode.DEFERRED
                            ? BillingFlowParams.ProductDetailsParams
                                    .SubscriptionProductReplacementParams.ReplacementMode.DEFERRED
                            : BillingFlowParams.ProductDetailsParams
                                    .SubscriptionProductReplacementParams.ReplacementMode.WITH_TIME_PRORATION;
                    BillingFlowParams.ProductDetailsParams.SubscriptionProductReplacementParams
                            replacementParams = BillingFlowParams.ProductDetailsParams
                            .SubscriptionProductReplacementParams.newBuilder()
                            .setOldProductId(oldProductId)
                            .setReplacementMode(mode)
                            .build();
                    pdParams.setSubscriptionProductReplacementParams(replacementParams);
                }
            } else {
                String effectiveToken = offerToken;
                if (effectiveToken == null || effectiveToken.isEmpty()) {
                    ProductDetails.OneTimePurchaseOfferDetails oneTime =
                            ProSkuCatalog.selectBestOneTimeOffer(details);
                    if (oneTime != null) {
                        effectiveToken = oneTime.getOfferToken();
                    }
                }
                if (effectiveToken != null && !effectiveToken.isEmpty()) {
                    pdParams.setOfferToken(effectiveToken);
                }
            }

            BillingFlowParams.Builder flowBuilder = BillingFlowParams.newBuilder()
                    .setProductDetailsParamsList(Collections.singletonList(pdParams.build()));

            if (BillingClient.ProductType.SUBS.equals(productType)
                    && isSubscriptionReplacement
                    && replacementMode != ReplacementPlanMode.NONE) {
                // PBL 8.1+/8.3.0: SubscriptionUpdateParams carries ONLY oldPurchaseToken;
                // replacement mode is supplied via SubscriptionProductReplacementParams above.
                flowBuilder.setSubscriptionUpdateParams(
                        BillingFlowParams.SubscriptionUpdateParams.newBuilder()
                                .setOldPurchaseToken(oldPurchaseToken)
                                .build());
            }

            BillingResult res = client.launchBillingFlow(activity, flowBuilder.build());
            return GatewayResult.from(res);
        }

        @Override
        public void acknowledgePurchase(@NonNull String purchaseToken,
                                        @NonNull AcknowledgeCallback callback) {
            BillingClient client = ensureClient();
            AcknowledgePurchaseParams params = AcknowledgePurchaseParams.newBuilder()
                    .setPurchaseToken(purchaseToken)
                    .build();
            client.acknowledgePurchase(params, billingResult ->
                    callback.onAcknowledgeResult(GatewayResult.from(billingResult)));
        }

        @Override
        public void showTransactionalInAppMessages(@NonNull Activity activity,
                                                   @NonNull InAppMessageCallback callback) {
            BillingClient client = billingClient;
            if (client == null || !client.isReady()) {
                callback.onInAppMessageLaunchFailed();
                return;
            }
            InAppMessageParams params = InAppMessageParams.newBuilder()
                    .addInAppMessageCategoryToShow(
                            InAppMessageParams.InAppMessageCategoryId.TRANSACTIONAL)
                    .build();
            final java.util.concurrent.atomic.AtomicBoolean delivered =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            BillingResult br = client.showInAppMessages(activity, params, result -> {
                if (delivered.compareAndSet(false, true)) {
                    boolean updated = result != null
                            && result.getResponseCode()
                                    == InAppMessageResult.InAppMessageResponseCode
                                            .SUBSCRIPTION_STATUS_UPDATED;
                    String token = result != null ? result.getPurchaseToken() : null;
                    callback.onInAppMessageResult(updated, token);
                }
            });
            if (br == null || br.getResponseCode() != BillingClient.BillingResponseCode.OK) {
                if (delivered.compareAndSet(false, true)) {
                    callback.onInAppMessageLaunchFailed();
                }
            }
        }

        @Override
        public synchronized void endConnection() {
            cachedProductDetails.clear();
            if (billingClient != null) {
                try {
                    billingClient.endConnection();
                } catch (Throwable ignored) {}
                billingClient = null;
            }
        }

        private void handlePlayPurchasesUpdated(@NonNull BillingResult billingResult,
                                                @Nullable List<Purchase> purchases) {
            PurchasesListener listener = purchasesListener;
            if (listener == null) return;
            GatewayResult res = GatewayResult.from(billingResult);
            List<PurchaseSnapshot> snapshots = new ArrayList<>();
            if (purchases != null) {
                for (Purchase p : purchases) {
                    if (p == null) continue;
                    String type = inferProductType(p);
                    snapshots.add(toPurchaseSnapshot(type, p));
                }
            }
            listener.onPurchasesUpdated(res, snapshots);
        }

        private static void logUnfetchedProducts(@NonNull QueryProductDetailsResult result) {
            List<UnfetchedProduct> unfetched = result.getUnfetchedProductList();
            if (unfetched == null || unfetched.isEmpty()) return;
            for (UnfetchedProduct u : unfetched) {
                if (u == null) continue;
                Log.w(TAG, "Unfetched Play product: id=" + u.getProductId()
                        + " type=" + u.getProductType()
                        + " statusCode=" + u.getStatusCode());
            }
        }

        @NonNull
        static String inferProductType(@NonNull Purchase purchase) {
            return inferProductTypeFromProducts(purchase.getProducts());
        }

        @NonNull
        static String inferProductTypeFromProducts(@Nullable List<String> products) {
            if (products != null) {
                for (String p : products) {
                    if (ProSkuCatalog.isLifetimeSku(p)) {
                        return BillingClient.ProductType.INAPP;
                    }
                    if (ProSkuCatalog.isSubscriptionSku(p)) {
                        return BillingClient.ProductType.SUBS;
                    }
                }
            }
            return BillingClient.ProductType.SUBS;
        }

        @NonNull
        private static PurchaseSnapshot toPurchaseSnapshot(@NonNull String productType,
                                                           @NonNull Purchase purchase) {
            List<String> products = purchase.getProducts();
            if (products == null) {
                products = Collections.emptyList();
            }
            Purchase.PendingPurchaseUpdate rawPending = purchase.getPendingPurchaseUpdate();
            PendingUpdateSnapshot pendingSnapshot = null;
            if (rawPending != null && rawPending.getPurchaseToken() != null) {
                List<String> pendingProducts = rawPending.getProducts();
                pendingSnapshot = new PendingUpdateSnapshot(
                        pendingProducts != null ? pendingProducts : Collections.emptyList(),
                        rawPending.getPurchaseToken());
            }
            return new PurchaseSnapshot(
                    productType,
                    products,
                    purchase.getPurchaseToken(),
                    purchase.getOrderId(),
                    purchase.getPurchaseTime(),
                    purchase.getPurchaseState(),
                    purchase.isAutoRenewing(),
                    purchase.isAcknowledged(),
                    purchase.isSuspended(),
                    pendingSnapshot);
        }

        @Nullable
        static ProductOfferInfo toProductOfferInfo(@NonNull ProductDetails pd) {
            String type = pd.getProductType();
            if (BillingClient.ProductType.SUBS.equals(type)) {
                ProductDetails.SubscriptionOfferDetails offer =
                        ProSkuCatalog.selectBestSubscriptionOffer(pd);
                if (offer == null) return null;
                if (offer.getPricingPhases() == null) return null;
                List<ProductDetails.PricingPhase> phases =
                        offer.getPricingPhases().getPricingPhaseList();
                if (phases == null || phases.isEmpty()) return null;

                ProductDetails.PricingPhase recurring = phases.get(phases.size() - 1);
                if (recurring == null) return null;
                boolean hasFreeTrial = false;
                String freeTrialPeriod = null;
                boolean hasIntro = false;
                String introPrice = null;
                String introPeriod = null;
                int introCycles = 0;

                for (int i = 0; i < phases.size() - 1; i++) {
                    ProductDetails.PricingPhase p = phases.get(i);
                    if (p == null) continue;
                    if (p.getPriceAmountMicros() == 0L) {
                        hasFreeTrial = true;
                        freeTrialPeriod = p.getBillingPeriod();
                    } else if (p.getPriceAmountMicros() < recurring.getPriceAmountMicros()) {
                        hasIntro = true;
                        introPrice = p.getFormattedPrice();
                        introPeriod = p.getBillingPeriod();
                        introCycles = p.getBillingCycleCount();
                    }
                }

                ProductDetails.SubscriptionOfferDetails basePlanOffer =
                        ProSkuCatalog.selectBasePlanSubscriptionOffer(pd);
                String basePlanOfferToken =
                        basePlanOffer != null ? basePlanOffer.getOfferToken() : null;
                return new ProductOfferInfo(
                        pd.getProductId(),
                        type,
                        pd.getTitle(),
                        pd.getDescription(),
                        offer.getOfferToken(),
                        offer.getBasePlanId(),
                        offer.getOfferId(),
                        recurring.getFormattedPrice(),
                        recurring.getPriceAmountMicros(),
                        recurring.getPriceCurrencyCode(),
                        recurring.getBillingPeriod(),
                        hasFreeTrial,
                        freeTrialPeriod,
                        hasIntro,
                        introPrice,
                        introPeriod,
                        introCycles,
                        basePlanOfferToken);
            } else {
                ProductDetails.OneTimePurchaseOfferDetails oneTime =
                        ProSkuCatalog.selectBestOneTimeOffer(pd);
                if (oneTime == null) return null;
                return new ProductOfferInfo(
                        pd.getProductId(),
                        type,
                        pd.getTitle(),
                        pd.getDescription(),
                        oneTime.getOfferToken(),
                        null,
                        oneTime.getOfferId(),
                        oneTime.getFormattedPrice(),
                        oneTime.getPriceAmountMicros(),
                        oneTime.getPriceCurrencyCode(),
                        null,
                        false,
                        null,
                        false,
                        null,
                        null,
                        0);
            }
        }
    }
}
