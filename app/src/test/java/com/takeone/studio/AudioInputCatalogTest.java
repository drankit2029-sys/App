package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Application;
import android.content.Context;
import android.media.AudioDeviceInfo;
import android.app.Activity;
import android.media.AudioManager;
import android.os.Build;
import android.os.Looper;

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
import org.robolectric.shadows.AudioDeviceInfoBuilder;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowAudioManager;
import org.robolectric.util.ReflectionHelpers;

import java.io.File;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Robolectric unit tests for {@link AudioInputCatalog} and {@link AudioInputDevice}:
 * 9-type allowlist filtering, API 24/28/31/34 key formatting, Bluetooth redaction
 * fallback without BLUETOOTH_CONNECT, preference persistence across restarts/replug,
 * and Free vs. Pro gating / lapsed-Pro fallback.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class AudioInputCatalogTest {

    @Rule
    public TemporaryFolder tempFolder = new TemporaryFolder();

    private Context ctx;
    private Activity activity;
    private AudioManager am;
    private ShadowAudioManager shadowAm;
    private ShadowApplication shadowApp;
    private int nextId;
    private FakeBillingGateway gateway;
    private FakeClock clock;
    private FakeBlobCipher cipher;
    private File storageDir;
    private final Executor directExecutor = Runnable::run;

    @Before
    public void setUp() throws Exception {
        nextId = 100;
        ctx = ApplicationProvider.getApplicationContext();
        ProEntitlementManager.setInstanceForTesting(null);
        activity = Robolectric.buildActivity(Activity.class).setup().get();
        am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        shadowAm = Shadows.shadowOf(am);
        shadowApp = Shadows.shadowOf((Application) ctx);
        gateway = new FakeBillingGateway();
        clock = new FakeClock(1_700_000_000_000L, 100_000L, 5);
        cipher = new FakeBlobCipher();
        storageDir = tempFolder.newFolder("catalog_pro_cache");
        AudioInputCatalog.resetForTesting();
        ctx.getSharedPreferences(AudioInputCatalog.PREFS_NAME, Context.MODE_PRIVATE)
                .edit().clear().commit();
        HardwareApiManager.setTestSdkIntOverride(-1);
    }

    @After
    public void tearDown() {
        ProEntitlementManager.setInstanceForTesting(null);
        AudioInputCatalog.resetForTesting();
        HardwareApiManager.setTestSdkIntOverride(-1);
    }

    private void installProManager(boolean startAsPro) {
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
    }

    private AudioDeviceInfo deviceOfType(int type) {
        AudioDeviceInfo dev = AudioDeviceInfoBuilder.newBuilder().setType(type).build();
        Object port = ReflectionHelpers.getField(dev, "mPort");
        if (port != null) {
            if (type == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                ReflectionHelpers.setField(port, "mType", 0x80000004);
            }
            Object handle = ReflectionHelpers.getField(port, "mHandle");
            if (handle == null) {
                try {
                    handle = ReflectionHelpers.callConstructor(
                            Class.forName("android.media.AudioHandle"),
                            ReflectionHelpers.ClassParameter.from(int.class, nextId++));
                    ReflectionHelpers.setField(port, "mHandle", handle);
                } catch (ClassNotFoundException e) {
                    throw new RuntimeException(e);
                }
            } else {
                ReflectionHelpers.setField(handle, "mId", nextId++);
            }
        }
        return dev;
    }

    @Test
    public void enumeratesAllowlistedTypesAndExcludesNonAllowlistedAcrossApis() {
        List<AudioDeviceInfo> injected = Arrays.asList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC),
                deviceOfType(AudioDeviceInfo.TYPE_USB_DEVICE),
                deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADSET),
                deviceOfType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
                deviceOfType(AudioDeviceInfo.TYPE_BLE_HEADSET),
                // Non-allowlisted types that must be filtered out:
                deviceOfType(AudioDeviceInfo.TYPE_HDMI),
                deviceOfType(AudioDeviceInfo.TYPE_LINE_DIGITAL),
                deviceOfType(AudioDeviceInfo.TYPE_DOCK),
                deviceOfType(AudioDeviceInfo.TYPE_TELEPHONY),
                deviceOfType(AudioDeviceInfo.TYPE_FM_TUNER),
                deviceOfType(AudioDeviceInfo.TYPE_BUS)
        );
        shadowAm.setInputDevices(injected);
        shadowApp.grantPermissions(Manifest.permission.BLUETOOTH_CONNECT);

        for (int sdk : new int[]{Build.VERSION_CODES.N, Build.VERSION_CODES.P,
                Build.VERSION_CODES.S, Build.VERSION_CODES.UPSIDE_DOWN_CAKE}) {
            HardwareApiManager.setTestSdkIntOverride(sdk);
            List<AudioInputDevice> devices =
                    HardwareApiManager.get().enumerateInputDevices(ctx, am);
            assertFalse("sdk " + sdk + " must return non-empty list", devices.isEmpty());
            assertTrue("index 0 must be AUTO_DEFAULT", devices.get(0).isAutoDefault());
            int expectedCount = (sdk >= Build.VERSION_CODES.S) ? 6 : 5;
            assertEquals("sdk " + sdk + " allowlist count", expectedCount, devices.size());
            for (AudioInputDevice d : devices) {
                                assertNotNull(d.displayName);
                assertFalse(d.displayName.isEmpty());
                if (sdk < Build.VERSION_CODES.P && !d.isAutoDefault()) {
                    assertEquals("API 24-27 address must be empty", "", d.deviceAddress);
                }
            }
        }
    }

    @Test
    public void redactedBluetoothNameGetsFallbackWithoutPermissionAndResolvesOnRefresh() {
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.UPSIDE_DOWN_CAKE);
        shadowApp.denyPermissions(Manifest.permission.BLUETOOTH_CONNECT);
        AudioDeviceInfo btInfo = deviceOfType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO);
        Object btPort = ReflectionHelpers.getField(btInfo, "mPort");
        if (btPort != null) {
            ReflectionHelpers.setField(btPort, "mName", "Studio Buds Pro");
        }
        shadowAm.setInputDevices(Arrays.asList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC),
                btInfo
        ));

        AudioInputCatalog catalog = AudioInputCatalog.createForTesting(ctx, am);
        AudioInputDevice bt = null;
        for (AudioInputDevice d : catalog.getDevices()) {
            if (d.isBluetooth()) {
                bt = d;
                break;
            }
        }
        assertNotNull("BT device must appear in catalog", bt);
        assertTrue("BT device must flag requiresBluetoothPermission when denied",
                bt.requiresBluetoothPermission);
        assertFalse("BT fallback displayName must be non-empty", bt.displayName.isEmpty());

        // Grant permission and refresh: permission flag clears immediately.
        shadowApp.grantPermissions(Manifest.permission.BLUETOOTH_CONNECT);
        catalog.refresh();
        AudioInputDevice btAfter = null;
        for (AudioInputDevice d : catalog.getDevices()) {
            if (d.isBluetooth()) {
                btAfter = d;
                break;
            }
        }
        assertNotNull(btAfter);
        assertFalse("BT permission flag must clear after grant + refresh",
                btAfter.requiresBluetoothPermission);
        assertEquals("Unredacted BT productName must resolve after grant + refresh",
                "Studio Buds Pro", btAfter.displayName);
    }

    @Test
    public void hotPlugAddAndRemoveNotifiesListeners() {
        shadowAm.setInputDevices(Collections.singletonList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC)));
        AudioInputCatalog catalog = AudioInputCatalog.createForTesting(ctx, am);

        AtomicInteger updates = new AtomicInteger(0);
        AtomicInteger externalConnected = new AtomicInteger(0);
        AudioInputCatalog.Listener listener = new AudioInputCatalog.Listener() {
            @Override
            public void onDevicesChanged(List<AudioInputDevice> devices,
                                         AudioInputDevice resolvedSelected) {
                updates.incrementAndGet();
            }

            @Override
            public void onExternalDeviceConnected(AudioInputDevice device) {
                externalConnected.incrementAndGet();
            }
        };
        catalog.addListener(listener);
        assertEquals(2, catalog.getDevices().size()); // AUTO + BUILTIN

        // Plug in USB device via real hot-plug callback
        AudioDeviceInfo usb = deviceOfType(AudioDeviceInfo.TYPE_USB_DEVICE);
        shadowAm.setInputDevices(Arrays.asList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC), usb));
        catalog.handleDevicesAdded(new AudioDeviceInfo[]{usb});
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(3, catalog.getDevices().size());
        assertTrue("listener should have been notified", updates.get() >= 1);
        assertEquals("onExternalDeviceConnected must fire for newly plugged USB mic",
                1, externalConnected.get());

        // Enable Pro live monitoring with wired headphones present, then unplug headphones
        installProManager(true);
        AudioDeviceInfo wiredOut = deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES);
        shadowAm.setOutputDevices(Collections.singletonList(wiredOut));
        catalog.setLiveMonitorEnabled(true);
        assertTrue(catalog.isLiveMonitorEnabled());
        AtomicInteger monitorKills = new AtomicInteger(0);
        InputMonitorEngine.MonitorKillListener killListener = reason -> monitorKills.incrementAndGet();
        catalog.addMonitorKillListener(killListener);

        // Unplug USB input and wired headphones via real hot-plug removal callback
        shadowAm.setInputDevices(Collections.singletonList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC)));
        shadowAm.setOutputDevices(Collections.singletonList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)));
        catalog.handleDevicesRemoved(new AudioDeviceInfo[]{usb, wiredOut});
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
        assertEquals(2, catalog.getDevices().size());
        assertFalse("Removing last safe monitoring output must disable pref_live_monitor_enabled",
                catalog.isLiveMonitorEnabled());
        assertEquals("MonitorKillListener must fire when last safe output disconnects",
                1, monitorKills.get());
        catalog.removeMonitorKillListener(killListener);
        catalog.removeListener(listener);
    }

    @Test
    public void preferencePersistsAcrossRestartsAndReplug() {
        installProManager(true);
        AudioDeviceInfo usb = deviceOfType(AudioDeviceInfo.TYPE_USB_DEVICE);
        shadowAm.setInputDevices(Arrays.asList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC), usb));
        AudioInputCatalog catalog = AudioInputCatalog.createForTesting(ctx, am);

        AudioInputDevice usbModel = null;
        for (AudioInputDevice d : catalog.getDevices()) {
            if (d.isUsb()) {
                usbModel = d;
                break;
            }
        }
        assertNotNull(usbModel);
        assertTrue(catalog.selectDevice(usbModel, true));
        assertEquals(usbModel.inputDeviceKey, catalog.getSavedInputDeviceKey());
        assertEquals(usbModel.inputDeviceKey, catalog.getSelectedDevice().inputDeviceKey);

        // Simulate restart with USB unplugged: graceful fallback to AUTO_DEFAULT while
        // preserving persisted key so replug restores selection.
        AudioInputCatalog.resetForTesting();
        shadowAm.setInputDevices(Collections.singletonList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC)));
        AudioInputCatalog restarted = AudioInputCatalog.createForTesting(ctx, am);
        assertTrue("unplugged saved USB must resolve to AUTO_DEFAULT",
                restarted.getSelectedDevice().isAutoDefault());
        assertEquals("saved key must remain persisted",
                usbModel.inputDeviceKey, restarted.getSavedInputDeviceKey());

        // Replug USB and refresh: automatically resolves back to saved USB device.
        shadowAm.setInputDevices(Arrays.asList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC), usb));
        restarted.refresh();
        assertTrue("replugged USB must auto-restore selection",
                restarted.getSelectedDevice().isUsb());
    }

    @Test
    public void freeVsProGatingAndLapsedProFallback() {
        shadowAm.setInputDevices(Arrays.asList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC),
                deviceOfType(AudioDeviceInfo.TYPE_USB_DEVICE)));
        AudioInputCatalog catalog = AudioInputCatalog.createForTesting(ctx, am);

        AudioInputDevice usbModel = null;
        for (AudioInputDevice d : catalog.getDevices()) {
            if (d.isUsb()) {
                usbModel = d;
                break;
            }
        }
        assertNotNull(usbModel);

        // Free user cannot select explicit USB device.
        assertFalse("Free user must be blocked from explicit USB selection",
                catalog.selectDevice(usbModel, false));
        assertTrue(catalog.getSelectedDevice().isAutoDefault());
        assertTrue(catalog.getSelectedDeviceForCapture(false).isAutoDefault());

        // Pro user unlocks explicit USB, 96 kHz, gain, soft-clip, channel mode, seamless fallback.
        assertTrue(catalog.selectDevice(usbModel, true));
        assertTrue(catalog.setSessionSampleRate(96000, true));
        assertTrue(catalog.setInputGainDb(6.0f, true));
        assertTrue(catalog.setSoftClipGuardEnabled(true, true));
        assertTrue(catalog.setInputChannelMode(AudioInputDevice.InputChannelMode.MONO_CH1, true));
        assertTrue(catalog.setSeamlessUnplugFallbackEnabled(true, true));
        assertTrue(catalog.setLiveMonitorEnabled(true, true));
        assertEquals(usbModel.inputDeviceKey, catalog.getSelectedDeviceForCapture(true).inputDeviceKey);
        assertEquals(96000, catalog.getSessionSampleRate());

        // Lapsed Pro resets active capture settings safely to Free defaults while preserving
        // persisted Pro preferences for re-upgrade.
        catalog.applyLapsedProFallback();
        assertTrue(catalog.getSelectedDevice().isAutoDefault());
        assertTrue(catalog.getSelectedDeviceForCapture(false).isAutoDefault());
        assertFalse(catalog.isLiveMonitorEnabled());
        assertEquals(RecordingEngine.DEFAULT_SAMPLE_RATE, catalog.getEffectiveSessionSampleRate(false));
        assertEquals(0f, catalog.getEffectiveInputGainDb(false), 1e-4f);
        assertFalse(catalog.isEffectiveSoftClipGuardEnabled(false));
        assertEquals(AudioInputDevice.InputChannelMode.AUTO_STEREO,
                catalog.getEffectiveInputChannelMode(false));
        assertFalse(catalog.isEffectiveSeamlessUnplugFallbackEnabled(false));
    }

    @Test
    public void shouldPromptBluetoothReturnsFalseForExplicitNonBluetoothSelection() {
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.UPSIDE_DOWN_CAKE);
        shadowApp.denyPermissions(Manifest.permission.BLUETOOTH_CONNECT);
        shadowAm.setInputDevices(Arrays.asList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC),
                deviceOfType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO),
                deviceOfType(AudioDeviceInfo.TYPE_USB_DEVICE)
        ));

        AudioInputCatalog catalog = AudioInputCatalog.createForTesting(ctx, am);
        assertTrue("AUTO_DEFAULT with BT present and permission denied should prompt",
                catalog.shouldPromptBluetoothForSelection(ctx, am, true));

        AudioInputDevice usb = new AudioInputDevice.Builder()
                .setDeviceId(42)
                .setAndroidDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE)
                .setCategory(AudioInputDevice.Category.USB_INTERFACE)
                .setDisplayName("Studio USB Mic")
                .build();
        catalog.selectDevice(usb, true);
        assertFalse("Explicit non-BT selection must never prompt for BT permission",
                catalog.shouldPromptBluetoothForSelection(ctx, am, true));
    }

    @Test
    public void coldStartLapsedProForcesAutoDefaultAndClearRestoresSavedDevice() {
        AudioDeviceInfo usbInfo = deviceOfType(AudioDeviceInfo.TYPE_USB_DEVICE);
        shadowAm.setInputDevices(Arrays.asList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC),
                usbInfo
        ));

        // 1. User is Pro and saves a USB device preference
        installProManager(true);
        AudioInputCatalog proCatalog = AudioInputCatalog.createForTesting(ctx, am);
        AudioInputDevice usb = null;
        for (AudioInputDevice d : proCatalog.getDevices()) {
            if (d.category == AudioInputDevice.Category.USB_INTERFACE) {
                usb = d;
                break;
            }
        }
        assertNotNull("USB device must be enumerated", usb);
        proCatalog.selectDevice(usb, true);
        assertEquals(usb.inputDeviceKey, proCatalog.getSelectedDevice().inputDeviceKey);

        // 2. Cold start after Pro lapsed in background: getSelectedDevice() must force AUTO_DEFAULT
        AudioInputCatalog.resetForTesting();
        installProManager(false);
        AudioInputCatalog lapsedCatalog = AudioInputCatalog.createForTesting(ctx, am);
        assertTrue("Cold-start lapsed Pro must resolve to AUTO_DEFAULT",
                lapsedCatalog.getSelectedDevice().isAutoDefault());

        // 3. Pro restored: clearLapsedProFallback() must restore saved USB device
        installProManager(true);
        lapsedCatalog.clearLapsedProFallback();
        assertEquals("Restoring Pro must restore saved USB device key",
                usb.inputDeviceKey, lapsedCatalog.getSelectedDevice().inputDeviceKey);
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
}
