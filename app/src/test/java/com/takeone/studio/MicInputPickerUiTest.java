package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.os.Looper;
import android.view.LayoutInflater;
import android.view.View;
import java.lang.reflect.Field;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.view.ViewCompat;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Robolectric 4.13 UI &amp; Pro-gating unit tests for {@link InputPickerSheet},
 * {@link DbMeterView}, and Studio input-selector layouts.
 *
 * <p>Covers Free vs. Pro gating, lapsed-Pro automatic fallback, TalkBack
 * accessibility ({@code contentDescription}, {@code stateDescription},
 * {@code ACCESSIBILITY_LIVE_REGION_POLITE}, and {@code >= 48dp} touch targets),
 * feedback-safe headphone-only monitoring guard, and modal lifecycle tracking
 * with {@link PaneModalHelper} and {@link AdMobManager}.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class MicInputPickerUiTest {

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
        ProEntitlementManager.setInstanceForTesting(null);
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        activity.setTheme(R.style.Theme_TakeOne);
        gateway = new FakeBillingGateway();
        clock = new FakeClock(1_700_000_000_000L, 100_000L, 5);
        cipher = new FakeBlobCipher();
        storageDir = tempFolder.newFolder("mic_picker_ui_cache");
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
        AudioInputCatalog.resetForTesting();
        HardwareApiManager.setTestSdkIntOverride(-1);
    }

    private ProEntitlementManager installProManager(boolean startAsPro) {
        if (startAsPro) {
            gateway.ownedSubs = Collections.singletonList(
                    new BillingGateway.PurchaseSnapshot(
                            BillingClient.ProductType.SUBS,
                            Collections.singletonList(ProSkuCatalog.SKU_ANNUAL),
                            "tok_annual_1",
                            "GPA.1234-5678",
                            1_700_000_000_000L,
                            Purchase.PurchaseState.PURCHASED,
                            true,
                            true,
                            false,
                            null));
        } else {
            gateway.ownedSubs = Collections.emptyList();
        }
        ProEntitlementManager mgr = ProEntitlementManager.createForTesting(
                ctx, gateway, clock, storageDir, cipher, directExecutor, directExecutor);
        ProEntitlementManager.setInstanceForTesting(mgr);
        mgr.preloadAsync(ctx, activity, null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        return mgr;
    }

    private List<InputPickerSheet.DeviceOption> sampleDevices() {
        return Arrays.asList(
                new InputPickerSheet.DeviceOption(
                        -1, -1, null,
                        AudioInputDevice.Category.AUTO_DEFAULT,
                        "System Default",
                        new int[]{48000}, new int[]{1, 2}, false, false, null),
                new InputPickerSheet.DeviceOption(
                        10, 11, "USB_INTERFACE|11||Scarlett Solo",
                        AudioInputDevice.Category.USB_INTERFACE,
                        "Scarlett Solo",
                        new int[]{44100, 48000, 96000}, new int[]{1, 2}, false, false, null),
                new InputPickerSheet.DeviceOption(
                        20, 26, "BLUETOOTH_BLE|26|AA:BB|Studio Buds",
                        AudioInputDevice.Category.BLUETOOTH_BLE,
                        "Studio Buds",
                        new int[]{32000, 48000, 16000}, new int[]{1}, false, false, null));
    }

    @Test
    public void freeUserSeesProBadgesAndTappingUsbOrBtLaunchesUpgradeWithoutMutating() {
        installProManager(false);
        TestHostCallbacks callbacks = new TestHostCallbacks(sampleDevices());

        Dialog dialog = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull("InputPickerSheet should open when idle", dialog);
        assertTrue(dialog.isShowing());

        View proSectionBadge = dialog.findViewById(R.id.inputProSectionBadge);
        assertEquals(View.VISIBLE, proSectionBadge.getVisibility());

        LinearLayout list = dialog.findViewById(R.id.inputDeviceListContainer);
        assertEquals(3, list.getChildCount());

        // Row 0: System Default is Free (no PRO badge) and selected
        View defaultRow = list.getChildAt(0);
        assertEquals(View.GONE, defaultRow.findViewById(R.id.inputDeviceProBadge).getVisibility());
        assertTrue("Selected default row must report isSelected() == true", defaultRow.isSelected());

        // Row 1: USB interface is Pro-locked and never selected
        View usbRow = list.getChildAt(1);
        assertEquals(View.VISIBLE, usbRow.findViewById(R.id.inputDeviceProBadge).getVisibility());
        assertFalse("Pro-locked row must report isSelected() == false", usbRow.isSelected());
        assertTrue(String.valueOf(usbRow.getContentDescription()).contains("TakeOne Pro feature"));
        assertEquals("Locked", String.valueOf(ViewCompat.getStateDescription(usbRow)));

        // Tapping USB launches ProUpgradeSheet without changing selection
        usbRow.performClick();
        assertEquals(1, callbacks.proUpgradeCalls.get());
        assertEquals(AudioInputDevice.Category.AUTO_DEFAULT, callbacks.state.selectedCategory);

        // Tapping 96 kHz launches ProUpgradeSheet without changing sample rate
        dialog.findViewById(R.id.inputRate960).performClick();
        assertEquals(2, callbacks.proUpgradeCalls.get());
        assertEquals(48000, callbacks.state.sampleRate);

        // Tapping Ch 1 launches ProUpgradeSheet without changing channel mode
        dialog.findViewById(R.id.inputChMono1).performClick();
        assertEquals(3, callbacks.proUpgradeCalls.get());
        assertEquals(AudioInputDevice.InputChannelMode.AUTO_STEREO, callbacks.state.channelMode);
    }

    @Test
    public void proUserUnlocksHardwareDevicesSampleRatesGainAndMonitoring() {
        installProManager(true);
        TestHostCallbacks callbacks = new TestHostCallbacks(sampleDevices());
        callbacks.state.hasSafeMonitoringOutput = true;

        Dialog dialog = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(dialog);
        assertEquals(View.GONE, dialog.findViewById(R.id.inputProSectionBadge).getVisibility());

        LinearLayout list = dialog.findViewById(R.id.inputDeviceListContainer);
        View usbRow = list.getChildAt(1);
        assertEquals(View.GONE, usbRow.findViewById(R.id.inputDeviceProBadge).getVisibility());

        // Select USB DAC
        usbRow.performClick();
        assertEquals(0, callbacks.proUpgradeCalls.get());
        assertEquals(AudioInputDevice.Category.USB_INTERFACE, callbacks.state.selectedCategory);
        assertTrue("Newly selected USB row must report isSelected() == true",
                list.getChildAt(1).isSelected());
        assertFalse("Unselected default row must report isSelected() == false",
                list.getChildAt(0).isSelected());

        // Select 96 kHz
        dialog.findViewById(R.id.inputRate960).performClick();
        assertEquals(96000, callbacks.state.sampleRate);

        // Select Ch 1
        dialog.findViewById(R.id.inputChMono1).performClick();
        assertEquals(AudioInputDevice.InputChannelMode.MONO_CH1, callbacks.state.channelMode);

        // Enable headphone-guarded live monitoring
        dialog.findViewById(R.id.inputMonitorRow).performClick();
        assertTrue(callbacks.state.liveMonitorEnabled);

        // Enable seamless fallback
        dialog.findViewById(R.id.inputSeamlessRow).performClick();
        assertTrue(callbacks.state.seamlessFallbackEnabled);
    }

    @Test
    public void lapsedProEntitlementRebindsSheetToFreeLockedState() {
        ProEntitlementManager mgr = installProManager(true);
        TestHostCallbacks callbacks = new TestHostCallbacks(sampleDevices());
        callbacks.state.hasSafeMonitoringOutput = true;
        callbacks.state.gainDb = 6.0f;
        callbacks.state.liveMonitorEnabled = true;
        callbacks.state.seamlessFallbackEnabled = true;

        Dialog dialog = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(dialog);
        assertEquals(View.GONE, dialog.findViewById(R.id.inputProSectionBadge).getVisibility());

        // Simulate Pro subscription lapse -> FREE
        gateway.ownedSubs = Collections.emptyList();
        mgr.refreshPurchasesFromPlay(null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertFalse("Manager should now be Free", mgr.isPro());
        assertEquals(View.VISIBLE, dialog.findViewById(R.id.inputProSectionBadge).getVisibility());
        SeekBar slider = dialog.findViewById(R.id.inputGainSlider);
        assertFalse("Gain slider must disable on lapse", slider.isEnabled());
        assertEquals(InputPickerSheet.gainDbToProgress(0.0f), slider.getProgress());

        SwitchCompat monSwitch = dialog.findViewById(R.id.inputMonitorSwitch);
        SwitchCompat seamlessSwitch = dialog.findViewById(R.id.inputSeamlessSwitch);
        assertFalse("Monitoring switch must turn off on lapse", monSwitch.isChecked());
        assertFalse("Seamless fallback switch must turn off on lapse", seamlessSwitch.isChecked());

        View gainCard = dialog.findViewById(R.id.inputGainCard);
        View micDirCard = dialog.findViewById(R.id.inputMicDirectionCard);
        assertTrue("Gain card must restore clickable on Pro lapse", gainCard.isClickable());
        assertTrue("Gain card must restore focusable on Pro lapse", gainCard.isFocusable());
        assertTrue("Mic direction card must restore clickable on Pro lapse", micDirCard.isClickable());
        assertTrue("Mic direction card must restore focusable on Pro lapse", micDirCard.isFocusable());
    }

    @Test
    public void accessibilityContentDescriptionsStateDescriptionsAnd48dpTouchTargets() {
        installProManager(true);
        TestHostCallbacks callbacks = new TestHostCallbacks(sampleDevices());
        callbacks.state.sessionLocked = true;
        callbacks.state.sampleRate = 96000;
        callbacks.state.gainDb = 6.0f;

        Dialog dialog = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(dialog);

        int min48Px = Math.round(48f * activity.getResources().getDisplayMetrics().density);

        // Locked sample-rate helper & stateDescription
        TextView lockedHint = dialog.findViewById(R.id.inputRateLockedHint);
        assertEquals(View.VISIBLE, lockedHint.getVisibility());
        View rateRow = dialog.findViewById(R.id.inputRatePillRow);
        assertTrue(String.valueOf(ViewCompat.getStateDescription(rateRow)).contains("96 kHz"));

        // Gain slider signed dB stateDescription
        SeekBar gainSlider = dialog.findViewById(R.id.inputGainSlider);
        assertTrue(String.valueOf(ViewCompat.getStateDescription(gainSlider)).contains("+6.0"));

        // 48dp touch targets inside InputPickerSheet
        int[] pickerTargets = {
                R.id.inputPickerClose, R.id.inputPickerDoneBtn,
                R.id.inputRate441, R.id.inputRate480, R.id.inputRate960,
                R.id.inputChStereo, R.id.inputChMonoMix, R.id.inputChMono1, R.id.inputChMono2,
                R.id.inputGainResetBtn,
                R.id.inputDirAuto, R.id.inputDirFront, R.id.inputDirBack
        };
        for (int id : pickerTargets) {
            View v = dialog.findViewById(id);
            assertNotNull("Missing view " + id, v);
            assertTrue("minHeight < 48dp for view " + id, v.getMinimumHeight() >= min48Px);
            assertTrue("minWidth < 48dp for view " + id, v.getMinimumWidth() >= min48Px);
        }
        int[] fullWidthRowTargets = {
                R.id.inputSoftClipRow, R.id.inputMonitorRow, R.id.inputSeamlessRow
        };
        for (int id : fullWidthRowTargets) {
            View v = dialog.findViewById(id);
            assertNotNull("Missing row view " + id, v);
            assertTrue("minHeight < 48dp for row " + id, v.getMinimumHeight() >= min48Px);
        }

        // Studio layout touch target, contentDescription, and polite live regions
        View studioRoot = LayoutInflater.from(activity)
                .inflate(R.layout.fragment_studio, null, false);
        View inputBtn = studioRoot.findViewById(R.id.inputSourceBtn);
        assertNotNull(inputBtn);
        assertTrue(inputBtn.getMinimumWidth() >= min48Px);
        assertTrue(inputBtn.getMinimumHeight() >= min48Px);
        assertNotNull(inputBtn.getContentDescription());

        View clipBadge = studioRoot.findViewById(R.id.clipBadge);
        assertNotNull(clipBadge);
        assertEquals(ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE,
                ViewCompat.getAccessibilityLiveRegion(clipBadge));

        View statusBanner = studioRoot.findViewById(R.id.inputStatusBanner);
        assertNotNull(statusBanner);
        assertEquals(ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE,
                ViewCompat.getAccessibilityLiveRegion(statusBanner));

        View bannerDismiss = studioRoot.findViewById(R.id.inputBannerDismiss);
        assertNotNull(bannerDismiss);
        assertTrue(bannerDismiss.getMinimumWidth() >= min48Px);
        assertTrue(bannerDismiss.getMinimumHeight() >= min48Px);
    }

    @Test
    public void modalRegistersWithAdMobAndPaneModalHelperAndBlocksMidRecording() {
        installProManager(false);
        TestHostCallbacks callbacks = new TestHostCallbacks(sampleDevices());

        // Mid-recording: zero modals or paywalls allowed
        callbacks.captureActive.set(true);
        Dialog blocked = InputPickerSheet.show(activity, null, callbacks);
        assertNull("Picker must not open while capture/handshake is active", blocked);
        assertFalse(AdMobManager.hasActiveTrackedModalDialog());

        // Idle: opens cleanly, tracks with AdMobManager & PaneModalHelper, dismisses cleanly
        callbacks.captureActive.set(false);
        Dialog dialog = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(dialog);
        assertTrue(dialog.isShowing());
        assertTrue("Modal must register with AdMobManager",
                AdMobManager.hasActiveTrackedModalDialog());

        PaneModalHelper.dismissAllForActivity(activity);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertFalse("Modal must dismiss on PaneModalHelper.dismissAllForActivity",
                dialog.isShowing());
        assertFalse("Modal must unregister from AdMobManager on dismiss",
                AdMobManager.hasActiveTrackedModalDialog());
        assertTrue("onDismissed callback must run", callbacks.dismissed.get());
    }

    @Test
    public void liveMonitoringBlockedWithoutSafeHeadphonesAndDbMeterClipsAtThreshold() {
        installProManager(true);
        TestHostCallbacks callbacks = new TestHostCallbacks(sampleDevices());
        callbacks.state.hasSafeMonitoringOutput = false;

        Dialog dialog = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(dialog);
        dialog.findViewById(R.id.inputMonitorRow).performClick();
        assertFalse("Monitoring must not enable without wired/USB headphones",
                callbacks.state.liveMonitorEnabled);

        DbMeterView meter = new DbMeterView(activity);
        meter.setLevels(0.50f, 0.50f, false);
        assertFalse(meter.isClipping());
        meter.setLevels(0.95f, 0.50f, true);
        assertTrue("Meter must flag clipping at >= -0.5 dBFS (0.944)", meter.isClipping());
        meter.reset();
        assertFalse(meter.isClipping());
    }

    @Test
    public void usbMonitoringShowsConfirmationDialogBeforeEnabling() {
        installProManager(true);
        ctx.getSharedPreferences(InputPickerSheet.PREFS_INPUT_ROUTING, Context.MODE_PRIVATE)
                .edit().clear().commit();
        TestHostCallbacks callbacks = new TestHostCallbacks(sampleDevices());
        callbacks.state.hasSafeMonitoringOutput = true;
        callbacks.state.monitoringOutputIsUsb = true;

        Dialog picker = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(picker);

        picker.findViewById(R.id.inputMonitorRow).performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertFalse("USB monitoring must wait for confirmation before enabling",
                callbacks.state.liveMonitorEnabled);

        Dialog confirmDialog = ShadowDialog.getLatestDialog();
        assertNotNull("USB warning confirmation dialog must be shown", confirmDialog);
        assertTrue(confirmDialog.isShowing());
        assertFalse("Latest dialog should be confirmation dialog, not picker",
                confirmDialog == picker);

        View confirmBtn = confirmDialog.findViewById(R.id.dialogConfirm);
        assertNotNull("Confirm button must exist in USB warning dialog", confirmBtn);
        confirmBtn.performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(100));

        assertTrue("Confirming USB warning must enable live monitoring",
                callbacks.state.liveMonitorEnabled);
    }

    @Test
    public void fieldZoomSliderVisibleOnApi29AndProGated() {
        HardwareApiManager.setTestSdkIntOverride(29);
        installProManager(false);
        TestHostCallbacks freeCallbacks = new TestHostCallbacks(sampleDevices());
        freeCallbacks.state.micDirectionSupported = true;

        Dialog freeDialog = InputPickerSheet.show(activity, null, freeCallbacks);
        assertNotNull(freeDialog);
        assertEquals(View.VISIBLE, freeDialog.findViewById(R.id.inputMicDirectionCard).getVisibility());
        SeekBar freeZoom = freeDialog.findViewById(R.id.inputMicFieldDimSlider);
        assertNotNull(freeZoom);
        assertFalse("Field zoom slider must be disabled for Free users", freeZoom.isEnabled());
        freeDialog.dismiss();

        installProManager(true);
        TestHostCallbacks proCallbacks = new TestHostCallbacks(sampleDevices());
        proCallbacks.state.micDirectionSupported = true;
        proCallbacks.state.micFieldDim = 0.5f;

        Dialog proDialog = InputPickerSheet.show(activity, null, proCallbacks);
        assertNotNull(proDialog);
        SeekBar proZoom = proDialog.findViewById(R.id.inputMicFieldDimSlider);
        assertNotNull(proZoom);
        assertTrue("Field zoom slider must be enabled for Pro users", proZoom.isEnabled());
        assertEquals(InputPickerSheet.micFieldDimToProgress(0.5f), proZoom.getProgress());
        TextView zoomVal = proDialog.findViewById(R.id.inputMicFieldDimValue);
        assertTrue(String.valueOf(zoomVal.getText()).contains("50%"));
    }

    @Test
    public void redactedBluetoothRowTriggersUpgradeForFreeAndPermissionCallbackForPro() {
        List<InputPickerSheet.DeviceOption> devices = new ArrayList<>();
        devices.add(new InputPickerSheet.DeviceOption(
                AudioInputDevice.AUTO_DEVICE_ID,
                -1,
                null,
                AudioInputDevice.Category.AUTO_DEFAULT,
                "System Default",
                new int[] { 48000 },
                new int[] { 1 },
                false,
                false,
                null));
        devices.add(new InputPickerSheet.DeviceOption(
                7,
                android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                "BLUETOOTH_SCO|7|redacted|Bluetooth Mic",
                AudioInputDevice.Category.BLUETOOTH_SCO,
                "Bluetooth Mic (SCO)",
                new int[] { 16000 },
                new int[] { 1 },
                false,
                true,
                null));

        installProManager(false);
        TestHostCallbacks freeCb = new TestHostCallbacks(devices);
        Dialog freeDlg = InputPickerSheet.show(activity, null, freeCb);
        assertNotNull(freeDlg);
        LinearLayout freeList = freeDlg.findViewById(R.id.inputDeviceListContainer);
        assertNotNull(freeList);
        assertEquals(2, freeList.getChildCount());
        freeList.getChildAt(1).performClick();
        assertEquals("Free tap on redacted BT row must request Pro upgrade",
                1, freeCb.proUpgradeCalls.get());
        assertEquals("Free tap on redacted BT row must not request BT permission",
                0, freeCb.btPermissionCalls.get());
        assertEquals(AudioInputDevice.Category.AUTO_DEFAULT, freeCb.state.selectedCategory);
        freeDlg.dismiss();

        installProManager(true);
        TestHostCallbacks proCb = new TestHostCallbacks(devices);
        Dialog proDlg = InputPickerSheet.show(activity, null, proCb);
        assertNotNull(proDlg);
        LinearLayout proList = proDlg.findViewById(R.id.inputDeviceListContainer);
        assertNotNull(proList);
        assertEquals(2, proList.getChildCount());
        proList.getChildAt(1).performClick();
        assertEquals("Pro tap on redacted BT row must invoke BT permission callback",
                1, proCb.btPermissionCalls.get());
        assertEquals(0, proCb.proUpgradeCalls.get());
        assertEquals("Selection must wait for BT permission grant",
                AudioInputDevice.Category.AUTO_DEFAULT, proCb.state.selectedCategory);
        proDlg.dismiss();
    }

    // ---- Test Doubles ----

    private static final class TestHostCallbacks implements InputPickerSheet.HostCallbacks {
        final InputPickerSheet.PickerState state = new InputPickerSheet.PickerState();
        final AtomicBoolean captureActive = new AtomicBoolean(false);
        final AtomicInteger proUpgradeCalls = new AtomicInteger(0);
        final AtomicInteger btPermissionCalls = new AtomicInteger(0);
        final AtomicBoolean dismissed = new AtomicBoolean(false);

        TestHostCallbacks(List<InputPickerSheet.DeviceOption> devices) {
            state.devices = new ArrayList<>(devices);
        }

        @Override public boolean isCaptureActive() { return captureActive.get(); }
        @NonNull @Override public InputPickerSheet.PickerState loadState() { return state; }

        @Override
        public void onSelectDevice(@NonNull InputPickerSheet.DeviceOption option) {
            state.selectedDeviceKey = option.inputDeviceKey;
            state.selectedCategory = option.category;
            state.activeRoutedName = option.displayName;
        }

        @Override public void onSelectSampleRate(int sampleRate) { state.sampleRate = sampleRate; }

        @Override
        public void onSelectChannelMode(@NonNull AudioInputDevice.InputChannelMode mode) {
            state.channelMode = mode;
        }

        @Override public void onGainChanged(float gainDb) { state.gainDb = gainDb; }
        @Override public void onSoftClipChanged(boolean enabled) { state.softClipGuard = enabled; }
        @Override public void onMicDirectionChanged(int direction) { state.micDirection = direction; }
        @Override public void onMicFieldDimChanged(float dim) { state.micFieldDim = dim; }
        @Override public void onLiveMonitorChanged(boolean enabled) { state.liveMonitorEnabled = enabled; }
        @Override public void onSeamlessFallbackChanged(boolean enabled) { state.seamlessFallbackEnabled = enabled; }
        @Override public void onRequestBluetoothPermission(@NonNull InputPickerSheet.DeviceOption option) {
            btPermissionCalls.incrementAndGet();
        }

        @Nullable
        @Override
        public Dialog onRequestProUpgrade(@NonNull Activity activity, @Nullable View anchorView) {
            proUpgradeCalls.incrementAndGet();
            return null;
        }

        @Override public void onDismissed() { dismissed.set(true); }
    }

    private static final class FakeBillingGateway implements BillingGateway {
        List<PurchaseSnapshot> ownedSubs = Collections.emptyList();
        List<PurchaseSnapshot> ownedInApp = Collections.emptyList();

        @Override public void setPurchasesUpdatedListener(@Nullable PurchasesListener listener) {}
        @Override public void startConnection(@NonNull ConnectionListener listener) {
            listener.onSetupFinished(GatewayResult.ok());
        }
        @Override public boolean isReady() { return true; }
        @Override public boolean isSubscriptionsSupported() { return true; }
        @Override
        public void queryProductDetails(@NonNull String productType,
                                        @NonNull List<String> productIds,
                                        @NonNull ProductDetailsCallback callback) {
            callback.onProductDetailsResult(GatewayResult.ok(), Collections.emptyList());
        }
        @Override
        public void queryPurchases(@NonNull String productType,
                                   @NonNull PurchasesCallback callback) {
            callback.onPurchasesResult(
                    GatewayResult.ok(),
                    BillingClient.ProductType.SUBS.equals(productType) ? ownedSubs : ownedInApp);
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
        @Override public void endConnection() {}
    }

    private static final class FakeClock implements ProEntitlementManager.ClockProvider {
        long wallMs;
        long elapsedMs;
        int bootCount;
        FakeClock(long w, long e, int b) { wallMs = w; elapsedMs = e; bootCount = b; }
        @Override public long currentTimeMillis() { return wallMs; }
        @Override public long elapsedRealtimeMillis() { return elapsedMs; }
        @Override public int bootCount() { return bootCount; }
    }

    private static final class FakeBlobCipher implements ProEntitlementManager.BlobCipher {
        @Override public byte[] encrypt(@NonNull byte[] plaintext) { return plaintext; }
        @Override public byte[] decrypt(@NonNull byte[] ciphertext) { return ciphertext; }
    }

    @Test
    public void inSessionProUpgradeUnlocksOpenPickerSheet() {
        ProEntitlementManager mgr = installProManager(false);
        TestHostCallbacks callbacks = new TestHostCallbacks(sampleDevices());
        callbacks.state.hasSafeMonitoringOutput = true;
        callbacks.state.micDirectionSupported = true;

        Dialog dialog = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(dialog);
        View proBadge = dialog.findViewById(R.id.inputProSectionBadge);
        SeekBar slider = dialog.findViewById(R.id.inputGainSlider);
        View gainCard = dialog.findViewById(R.id.inputGainCard);
        View micDirCard = dialog.findViewById(R.id.inputMicDirectionCard);
        assertEquals(View.VISIBLE, proBadge.getVisibility());
        assertFalse(slider.isEnabled());
        assertTrue(gainCard.isClickable());
        assertTrue(gainCard.isFocusable());

        // Simulate Free -> Pro purchase while InputPickerSheet is open
        gateway.ownedSubs = Collections.singletonList(
                new BillingGateway.PurchaseSnapshot(
                        BillingClient.ProductType.SUBS,
                        Collections.singletonList(ProSkuCatalog.SKU_ANNUAL),
                        "tok_annual_upgrade_1",
                        "GPA.1234-9999",
                        1_700_000_000_000L,
                        Purchase.PurchaseState.PURCHASED,
                        true,
                        true,
                        false,
                        null));
        mgr.refreshPurchasesFromPlay(null);
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertTrue("Manager should now be Pro", mgr.isPro());
        assertEquals(View.GONE, proBadge.getVisibility());
        assertTrue("Gain slider must enable after in-session Pro upgrade", slider.isEnabled());
        assertFalse("Gain card must clear clickable when unlocked", gainCard.isClickable());
        assertFalse("Gain card must clear focusable when unlocked", gainCard.isFocusable());
        assertFalse("Mic direction card must clear clickable when unlocked", micDirCard.isClickable());
        assertFalse("Mic direction card must clear focusable when unlocked", micDirCard.isFocusable());
    }

    @Test
    public void bluetoothPermissionSheetTransitionsInPlaceToPermanentlyDenied() {
        java.util.concurrent.atomic.AtomicInteger reqCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger settingsCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger secondaryCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        OptionsSheet.PermissionConfig cfg = PermissionsHelper.buildBluetoothConfig(
                activity,
                false,
                false,
                reqCalls::incrementAndGet,
                settingsCalls::incrementAndGet,
                secondaryCalls::incrementAndGet);
        OptionsSheet.PermissionSheetHandle handle =
                OptionsSheet.showPermissionSheet(activity, cfg);
        assertNotNull(handle);
        Dialog dlg = handle.getDialog();
        assertNotNull(dlg);
        assertTrue(dlg.isShowing());
        try {
            TextView title = dlg.findViewById(R.id.permTitle);
            TextView primary = dlg.findViewById(R.id.permPrimaryBtn);
            View callout = dlg.findViewById(R.id.permCalloutCard);
            View steps = dlg.findViewById(R.id.permStepsCard);
            assertNotNull(title);
            assertNotNull(primary);
            assertNotNull(callout);
            assertNotNull(steps);
            assertEquals(View.VISIBLE, callout.getVisibility());
            assertEquals(View.GONE, steps.getVisibility());

            // Rapid double-tap on State A primary CTA (dismissOnPrimary=false) must fire once
            primary.performClick();
            primary.performClick();
            assertEquals("State A primary CTA must suppress rapid double-tap", 1, reqCalls.get());
            assertFalse("Primary CTA must disable while permission request is in flight",
                    primary.isEnabled());

            handle.transitionToPermanentlyDenied();
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(300L, java.util.concurrent.TimeUnit.MILLISECONDS);
            assertTrue("Sheet must stay showing after State A -> State B transition", dlg.isShowing());
            assertEquals(cfg.deniedTitle, title.getText().toString());
            assertEquals(cfg.deniedPrimaryLabel, primary.getText().toString());
            assertTrue("Primary CTA must re-enable in State B", primary.isEnabled());
            assertEquals(View.GONE, callout.getVisibility());
            assertEquals(View.VISIBLE, steps.getVisibility());

            primary.performClick();
            assertEquals("State B primary CTA must invoke onOpenSettings", 1, settingsCalls.get());
            assertEquals("State B primary CTA must not invoke system permission", 1, reqCalls.get());
            assertEquals(0, secondaryCalls.get());
        } finally {
            handle.dismiss();
        }
    }

    @Test
    public void permissionSheetCancelInvokesSecondaryNeverSystemPermission() {
        java.util.concurrent.atomic.AtomicInteger reqCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        java.util.concurrent.atomic.AtomicInteger secondaryCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        OptionsSheet.PermissionConfig cfg = PermissionsHelper.buildBluetoothConfig(
                activity,
                false,
                false,
                reqCalls::incrementAndGet,
                () -> {},
                secondaryCalls::incrementAndGet);
        OptionsSheet.PermissionSheetHandle handle =
                OptionsSheet.showPermissionSheet(activity, cfg);
        assertNotNull(handle);
        Dialog dlg = handle.getDialog();
        assertNotNull(dlg);
        dlg.cancel();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        assertEquals("Cancelling disclosure dialog must invoke onSecondary", 1, secondaryCalls.get());
        assertEquals("Cancelling disclosure dialog must never invoke system permission", 0, reqCalls.get());
    }

    @Test
    public void deviceSelectionReusesRowViewsInPlaceForTalkBackFocus() {
        installProManager(true);
        List<InputPickerSheet.DeviceOption> opts = java.util.Arrays.asList(
                new InputPickerSheet.DeviceOption(
                        AudioInputDevice.AUTO_DEVICE_ID,
                        AudioInputDevice.AUTO_DEVICE_TYPE,
                        "auto",
                        AudioInputDevice.Category.AUTO_DEFAULT,
                        "Auto (System Default)",
                        new int[]{48000}, new int[]{1, 2}, false, false, null),
                new InputPickerSheet.DeviceOption(
                        101,
                        android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
                        "usb:focus",
                        AudioInputDevice.Category.USB_INTERFACE,
                        "USB Interface",
                        new int[]{48000, 96000}, new int[]{1, 2}, false, false, null));
        TestHostCallbacks callbacks = new TestHostCallbacks(opts);
        Dialog dialog = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(dialog);
        try {
            android.widget.LinearLayout list = dialog.findViewById(R.id.inputDeviceListContainer);
            assertNotNull(list);
            View usbRowBefore = list.getChildAt(1);
            usbRowBefore.performClick();
            View usbRowAfter = list.getChildAt(1);
            org.junit.Assert.assertSame(
                    "Selecting a device must reuse row View in-place to preserve TalkBack focus",
                    usbRowBefore, usbRowAfter);
        } finally {
            dialog.dismiss();
        }
    }

    @Test
    public void waveformViewA11yTimeFormattingAndScrubbingRespects96kHzSampleRate()
            throws Exception {
        WaveformView wv = new WaveformView(activity);
        wv.setSampleRate(96000);

        // Configure 100 bars at 9600 frames/bar = 960,000 frames = 10.0 seconds at 96 kHz.
        Field fCount = WaveformView.class.getDeclaredField("count");
        fCount.setAccessible(true);
        Field fFpb = WaveformView.class.getDeclaredField("framesPerBar");
        fFpb.setAccessible(true);
        Field fLive = WaveformView.class.getDeclaredField("live");
        fLive.setAccessible(true);
        Field fPlayheadPos = WaveformView.class.getDeclaredField("playheadPos");
        fPlayheadPos.setAccessible(true);

        fCount.setInt(wv, 100);
        fFpb.setFloat(wv, 9600f);
        fLive.setBoolean(wv, false);
        fPlayheadPos.setFloat(wv, 0f);

        AccessibilityNodeInfo info = AccessibilityNodeInfo.obtain();
        try {
            wv.onInitializeAccessibilityNodeInfo(info);
            String desc = String.valueOf(wv.getContentDescription());
            assertTrue("96 kHz duration should format 10 seconds, got: " + desc,
                    desc.contains("10"));
        } finally {
            info.recycle();
        }

        // Scrubbing forward should advance by at least 1 second (10 bars at 96000 / 9600).
        boolean scrubbed = wv.performAccessibilityAction(
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD, null);
        assertTrue("ACTION_SCROLL_FORWARD must advance playhead", scrubbed);
        assertEquals(10f, fPlayheadPos.getFloat(wv), 0.5f);
    }

    @Test
    public void bluetoothPermissionConfigReflectsFirstAskAndPermanentDenialStates() {
        OptionsSheet.PermissionConfig firstAsk = PermissionsHelper.buildBluetoothConfig(
                activity, false, () -> {}, () -> {}, () -> {});
        assertNotNull(firstAsk);
        assertFalse("First-ask BT config must not start permanently denied",
                firstAsk.startsPermanentlyDenied);

        OptionsSheet.PermissionConfig permDenied = PermissionsHelper.buildBluetoothConfig(
                activity, true, () -> {}, () -> {}, () -> {});
        assertNotNull(permDenied);
        assertTrue("Permanently-denied BT config must route to Settings flow",
                permDenied.startsPermanentlyDenied);

        // Quick-dismiss without rationale flags permanent denial for BLUETOOTH_CONNECT.
        PermissionsHelper.evaluatePermanentDenialAfterResult(
                activity, android.Manifest.permission.BLUETOOTH_CONNECT,
                false, false, false, 50L);
        assertTrue("Quick denial without rationale must mark BT permanently denied",
                PermissionsHelper.isBluetoothPermanentlyDenied(activity));

        // Grant clears permanent-denial state.
        PermissionsHelper.onPermissionGranted(
                activity, android.Manifest.permission.BLUETOOTH_CONNECT);
        assertFalse("Granting BT must clear permanent-denial state",
                PermissionsHelper.isBluetoothPermanentlyDenied(activity));
    }

    @Test
    public void rtlDeviceNameIsBidiWrappedInPickerRowLabelAndContentDescription() {
        installProManager(true);
        String rtlName = "\u0645\u064a\u0643\u0631\u0648\u0641\u0648\u0646 USB Pro";
        List<InputPickerSheet.DeviceOption> opts = Arrays.asList(
                new InputPickerSheet.DeviceOption(
                        AudioInputDevice.AUTO_DEVICE_ID,
                        AudioInputDevice.AUTO_DEVICE_TYPE,
                        null,
                        AudioInputDevice.Category.AUTO_DEFAULT,
                        AudioInputDevice.DEFAULT_AUTO_DISPLAY_NAME,
                        new int[]{48000}, new int[]{1, 2}, false, false, null),
                new InputPickerSheet.DeviceOption(
                        77,
                        android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
                        "usb:rtl",
                        AudioInputDevice.Category.USB_INTERFACE,
                        rtlName,
                        new int[]{48000, 96000}, new int[]{1, 2}, false, false, null));
        TestHostCallbacks callbacks = new TestHostCallbacks(opts);
        Dialog dialog = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(dialog);
        try {
            android.widget.LinearLayout list = dialog.findViewById(R.id.inputDeviceListContainer);
            assertNotNull(list);
            assertEquals(2, list.getChildCount());
            View usbRow = list.getChildAt(1);
            TextView nameTv = usbRow.findViewById(R.id.inputDeviceName);
            String expectedWrapped = android.text.BidiFormatter.getInstance().unicodeWrap(rtlName);
            assertEquals("Row label must apply BidiFormatter.unicodeWrap",
                    expectedWrapped, String.valueOf(nameTv.getText()));
            assertTrue("Row contentDescription must include Bidi-wrapped device name",
                    String.valueOf(usbRow.getContentDescription()).contains(expectedWrapped));
        } finally {
            dialog.dismiss();
        }
    }

    @Test
    @Config(sdk = 34, qualifiers = "w360dp-h640dp")
    public void compactPortrait360dpLayoutExposes48dpInputControls() {
        assertLayoutQualifierInputControlsAnd48dpTargets(false);
    }

    @Test
    @Config(sdk = 34, qualifiers = "sw600dp-w840dp")
    public void sw600dpW840dpLayoutExposes48dpInputControls() {
        assertLayoutQualifierInputControlsAnd48dpTargets(true);
    }

    @Test
    @Config(sdk = 34, qualifiers = "w1000dp-h560dp")
    public void w1000dpH560dpLayoutExposes48dpInputControls() {
        assertLayoutQualifierInputControlsAnd48dpTargets(true);
    }

    @Test
    @Config(sdk = 34, qualifiers = "sw600dp")
    public void sw600dpLayoutExposes48dpInputControls() {
        assertLayoutQualifierInputControlsAnd48dpTargets(true);
    }

    @Test
    @Config(sdk = 34, qualifiers = "w840dp-h560dp")
    public void w840dpH560dpLayoutExposes48dpInputControls() {
        assertLayoutQualifierInputControlsAnd48dpTargets(true);
    }

    @Test
    @Config(sdk = 34, qualifiers = "sw600dp-w1000dp")
    public void sw600dpW1000dpLayoutExposes48dpInputControls() {
        assertLayoutQualifierInputControlsAnd48dpTargets(true);
    }

    private void assertLayoutQualifierInputControlsAnd48dpTargets(boolean expectWideChip) {
        View root = LayoutInflater.from(activity).inflate(R.layout.fragment_studio, null, false);
        View inputSourceBtn = root.findViewById(R.id.inputSourceBtn);
        View banner = root.findViewById(R.id.inputStatusBanner);
        View bannerAction = root.findViewById(R.id.inputBannerAction);
        View bannerDismiss = root.findViewById(R.id.inputBannerDismiss);
        View clipBadge = root.findViewById(R.id.clipBadge);
        View settingsRow = root.findViewById(R.id.settingsRow);
        assertNotNull(inputSourceBtn);
        assertNotNull(banner);
        assertNotNull(bannerAction);
        assertNotNull(bannerDismiss);
        assertNotNull(clipBadge);
        assertNotNull(settingsRow);
        if (expectWideChip) {
            assertNotNull("Wide qualifier must expose inputSourceLabel",
                    root.findViewById(R.id.inputSourceLabel));
            assertNotNull("Wide qualifier must expose inputSourceRate",
                    root.findViewById(R.id.inputSourceRate));
        } else {
            org.junit.Assert.assertNull("Compact 360dp layout must use icon-only button without inputSourceLabel",
                    root.findViewById(R.id.inputSourceLabel));
            org.junit.Assert.assertNull("Compact 360dp layout must use icon-only button without inputSourceRate",
                    root.findViewById(R.id.inputSourceRate));
        }
        int min48Px = Math.round(48f * activity.getResources().getDisplayMetrics().density);
        for (View v : new View[]{inputSourceBtn, bannerAction, bannerDismiss, settingsRow}) {
            assertTrue("minWidth < 48dp", v.getMinimumWidth() >= min48Px);
            assertTrue("minHeight < 48dp", v.getMinimumHeight() >= min48Px);
        }
        assertEquals(ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE,
                ViewCompat.getAccessibilityLiveRegion(clipBadge));
        assertEquals(ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE,
                ViewCompat.getAccessibilityLiveRegion(banner));
    }

    @Test
    public void dismissingPickerDismissesOpenUsbMonitoringConfirmDialog() {
        installProManager(true);
        ctx.getSharedPreferences(InputPickerSheet.PREFS_INPUT_ROUTING, Context.MODE_PRIVATE)
                .edit().clear().commit();
        TestHostCallbacks callbacks = new TestHostCallbacks(sampleDevices());
        callbacks.state.hasSafeMonitoringOutput = true;
        callbacks.state.monitoringOutputIsUsb = true;

        Dialog picker = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(picker);

        picker.findViewById(R.id.inputMonitorRow).performClick();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        Dialog confirmDialog = ShadowDialog.getLatestDialog();
        assertNotNull("USB warning confirmation dialog must be open", confirmDialog);
        assertTrue(confirmDialog.isShowing());
        assertFalse(confirmDialog == picker);

        picker.dismiss();
        Shadows.shadowOf(Looper.getMainLooper()).idle();

        assertFalse("Parent picker dismissal must dismiss open USB confirmation dialog",
                confirmDialog.isShowing());
    }

    @Test
    public void lockedProCardsHideAllDirectChildrenFromTalkBack() {
        installProManager(false);
        TestHostCallbacks callbacks = new TestHostCallbacks(sampleDevices());
        callbacks.state.micDirectionSupported = true;
        Dialog dialog = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(dialog);
        try {
            android.view.ViewGroup gainCard = dialog.findViewById(R.id.inputGainCard);
            android.view.ViewGroup micDirCard = dialog.findViewById(R.id.inputMicDirectionCard);
            assertNotNull(gainCard);
            assertNotNull(micDirCard);
            for (int i = 0; i < gainCard.getChildCount(); i++) {
                assertEquals("Locked gainCard child must be hidden from TalkBack",
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                        gainCard.getChildAt(i).getImportantForAccessibility());
            }
            for (int i = 0; i < micDirCard.getChildCount(); i++) {
                assertEquals("Locked micDirCard child must be hidden from TalkBack",
                        View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS,
                        micDirCard.getChildAt(i).getImportantForAccessibility());
            }
        } finally {
            dialog.dismiss();
        }
    }

    @Test
    public void matchDeviceByKeyOrBluetoothFallbackResolvesUnredactedKeyAfterPermissionGrant() {
        AudioInputDevice unredactedBt = new AudioInputDevice.Builder()
                .setDeviceId(15)
                .setAndroidDeviceType(android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
                .setCategory(AudioInputDevice.Category.BLUETOOTH_SCO)
                .setInputDeviceKey("BLUETOOTH_SCO|7|AA:BB:CC|Studio Buds Pro")
                .setDisplayName("Studio Buds Pro")
                .build();
        List<AudioInputDevice> refreshed = java.util.Arrays.asList(
                AudioInputDevice.autoDefault(),
                unredactedBt);
        String redactedKeyBeforeGrant = "BLUETOOTH_SCO|7||Bluetooth Mic";
        AudioInputDevice matched = StudioFragment.matchDeviceByKeyOrBluetoothFallback(
                refreshed, redactedKeyBeforeGrant);
        assertNotNull("Fallback matcher must resolve unredacted BT device after grant", matched);
        assertEquals(unredactedBt.inputDeviceKey, matched.inputDeviceKey);
    }

    @Test
    public void permissionSheetStateBPrimaryDoubleTapFiresOpenSettingsOnce() {
        java.util.concurrent.atomic.AtomicInteger settingsCalls =
                new java.util.concurrent.atomic.AtomicInteger(0);
        OptionsSheet.PermissionConfig cfg = PermissionsHelper.buildBluetoothConfig(
                activity, true, false,
                () -> {}, settingsCalls::incrementAndGet, () -> {});
        OptionsSheet.PermissionSheetHandle handle =
                OptionsSheet.showPermissionSheet(activity, cfg);
        assertNotNull(handle);
        try {
            View primary = handle.getDialog().findViewById(R.id.permPrimaryBtn);
            assertNotNull(primary);
            primary.performClick();
            primary.performClick();
            assertEquals("State B primary double-tap must fire onOpenSettings exactly once",
                    1, settingsCalls.get());
        } finally {
            if (handle.getDialog().isShowing()) {
                handle.getDialog().dismiss();
            }
        }
    }

    @Test
    public void nonDangerConfirmDialogWithHeadphonesIconDoesNotUseRedDangerBadge() {
        Dialog confirm = OptionsSheet.showConfirm(
                activity,
                activity.getString(R.string.input_live_monitor_usb_warn_title),
                activity.getString(R.string.input_live_monitor_usb_warn_msg),
                activity.getString(R.string.input_live_monitor_usb_warn_confirm),
                R.drawable.ic_headphones,
                false,
                () -> {});
        assertNotNull(confirm);
        try {
            View iconBg = confirm.findViewById(R.id.dialogIconBg);
            assertNotNull(iconBg);
            assertNotNull(iconBg.getBackground());
            assertEquals("Non-danger advisory dialog must use bg_icon_info instead of bg_icon_danger",
                    R.drawable.bg_icon_info,
                    org.robolectric.Shadows.shadowOf(iconBg.getBackground()).getCreatedFromResId());
            View confirmBtn = confirm.findViewById(R.id.dialogConfirm);
            assertNotNull(confirmBtn);
            assertEquals("Non-danger advisory dialog must use bg_btn_safe",
                    R.drawable.bg_btn_safe,
                    org.robolectric.Shadows.shadowOf(confirmBtn.getBackground()).getCreatedFromResId());
        } finally {
            if (confirm.isShowing()) {
                confirm.dismiss();
            }
        }
    }

    @Test
    public void studioFragmentPersistsPickerAndBtDeviceKeyAcrossSaveInstanceState()
            throws Exception {
        StudioFragment frag = new StudioFragment();
        java.lang.reflect.Field fPicker =
                StudioFragment.class.getDeclaredField("inputPickerOpen");
        fPicker.setAccessible(true);
        java.lang.reflect.Field fBtKey =
                StudioFragment.class.getDeclaredField("pendingBtSelectDeviceKey");
        fBtKey.setAccessible(true);
        java.lang.reflect.Field fBtRat =
                StudioFragment.class.getDeclaredField("btRationaleBeforeAsk");
        fBtRat.setAccessible(true);
        java.lang.reflect.Field fBtStart =
                StudioFragment.class.getDeclaredField("btAskStartedAtMs");
        fBtStart.setAccessible(true);
        java.lang.reflect.Field fKind =
                StudioFragment.class.getDeclaredField("permSheetKind");
        fKind.setAccessible(true);
        fPicker.setBoolean(frag, true);
        String expectedKey = "BLUETOOTH_SCO|7||Bluetooth Mic";
        fBtKey.set(frag, expectedKey);
        fBtRat.setBoolean(frag, true);
        fBtStart.setLong(frag, 1234567L);
        fKind.set(frag, "bt_select");

        android.os.Bundle out = new android.os.Bundle();
        frag.onSaveInstanceState(out);
        assertTrue("stu_input_picker_open must be saved",
                out.getBoolean("stu_input_picker_open", false));
        assertEquals("stu_perm_bt_device_key must be saved independently of permSheetKind",
                expectedKey, out.getString("stu_perm_bt_device_key"));
        assertTrue("stu_bt_rationale_before_ask must be saved",
                out.getBoolean("stu_bt_rationale_before_ask", false));
        assertEquals("stu_bt_ask_started_ms must be saved",
                1234567L, out.getLong("stu_bt_ask_started_ms", 0L));
        assertEquals("stu_perm_sheet_kind must be saved",
                "bt_select", out.getString("stu_perm_sheet_kind"));
    }

    @Test
    public void animatorScaleZeroDisablesPressAnimAndTransitionsPermissionAndConfirmImmediately() {
        float prevScale = android.provider.Settings.Global.getFloat(
                activity.getContentResolver(),
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        android.provider.Settings.Global.putFloat(
                activity.getContentResolver(),
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
        try {
            assertFalse("PressAnim must detect animator_duration_scale == 0",
                    PressAnim.areAnimatorsEnabled(activity));

            // PressAnim.reveal must snap immediately to visible + targetAlpha when animators are off.
            View probe = new View(activity);
            probe.setVisibility(View.GONE);
            PressAnim.reveal(probe, 0.85f, 1.0f, 180L);
            assertEquals(View.VISIBLE, probe.getVisibility());
            assertEquals(1.0f, probe.getScaleX(), 1e-4f);
            assertEquals(1.0f, probe.getAlpha(), 1e-4f);

            // State A -> State B transition with animators disabled must immediately swap cards.
            OptionsSheet.PermissionConfig cfg = PermissionsHelper.buildBluetoothConfig(
                    activity, false, false, () -> {}, () -> {}, () -> {});
            OptionsSheet.PermissionSheetHandle handle =
                    OptionsSheet.showPermissionSheet(activity, cfg);
            assertNotNull(handle);
            try {
                handle.transitionToPermanentlyDenied();
                View callout = handle.getDialog().findViewById(R.id.permCalloutCard);
                View steps = handle.getDialog().findViewById(R.id.permStepsCard);
                assertEquals(View.GONE, callout.getVisibility());
                assertEquals(View.VISIBLE, steps.getVisibility());
            } finally {
                handle.dismiss();
            }

            // showConfirm with animators disabled must fire onConfirm immediately without delayed post.
            java.util.concurrent.atomic.AtomicInteger confirmed =
                    new java.util.concurrent.atomic.AtomicInteger(0);
            Dialog confirm = OptionsSheet.showConfirm(
                    activity,
                    activity.getString(R.string.input_live_monitor_usb_warn_title),
                    activity.getString(R.string.input_live_monitor_usb_warn_msg),
                    activity.getString(R.string.input_live_monitor_usb_warn_confirm),
                    R.drawable.ic_headphones,
                    false,
                    confirmed::incrementAndGet);
            assertNotNull(confirm);
            try {
                confirm.findViewById(R.id.dialogConfirm).performClick();
                assertEquals("Confirm callback must run immediately when animators are disabled",
                        1, confirmed.get());
            } finally {
                if (confirm.isShowing()) confirm.dismiss();
            }
        } finally {
            android.provider.Settings.Global.putFloat(
                    activity.getContentResolver(),
                    android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, prevScale);
        }
    }

    @Test
    public void dismissingPickerDismissesOpenProUpgradeSheet() {
        installProManager(false);
        final Dialog[] spawnedPro = {null};
        TestHostCallbacks base = new TestHostCallbacks(sampleDevices());
        InputPickerSheet.HostCallbacks callbacks = new InputPickerSheet.HostCallbacks() {
            @Override public boolean isCaptureActive() { return base.isCaptureActive(); }
            @NonNull @Override public InputPickerSheet.PickerState loadState() { return base.loadState(); }
            @Override public void onSelectDevice(@NonNull InputPickerSheet.DeviceOption o) {}
            @Override public void onSelectSampleRate(int sr) {}
            @Override public void onSelectChannelMode(@NonNull AudioInputDevice.InputChannelMode m) {}
            @Override public void onGainChanged(float g) {}
            @Override public void onSoftClipChanged(boolean e) {}
            @Override public void onMicDirectionChanged(int d) {}
            @Override public void onMicFieldDimChanged(float d) {}
            @Override public void onLiveMonitorChanged(boolean e) {}
            @Override public void onSeamlessFallbackChanged(boolean e) {}
            @Override public void onRequestBluetoothPermission(@NonNull InputPickerSheet.DeviceOption o) {}
            @Nullable @Override public Dialog onRequestProUpgrade(@NonNull Activity act, @Nullable View anchor) {
                Dialog d = ProUpgradeSheet.show(act, anchor);
                spawnedPro[0] = d;
                return d;
            }
        };
        Dialog picker = InputPickerSheet.show(activity, null, callbacks);
        assertNotNull(picker);
        try {
            View rate96 = picker.findViewById(R.id.inputRate960);
            assertNotNull(rate96);
            rate96.performClick();
            assertNotNull("Tapping Pro-locked 96 kHz pill must open ProUpgradeSheet", spawnedPro[0]);
            assertTrue("ProUpgradeSheet must be showing", spawnedPro[0].isShowing());
            picker.dismiss();
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse("Dismissing InputPickerSheet must dismiss stacked ProUpgradeSheet",
                    spawnedPro[0].isShowing());
        } finally {
            if (spawnedPro[0] != null && spawnedPro[0].isShowing()) spawnedPro[0].dismiss();
            if (picker.isShowing()) picker.dismiss();
        }
    }
}
