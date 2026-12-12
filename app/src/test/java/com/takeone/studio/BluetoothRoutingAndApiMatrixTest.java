package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.AudioDeviceInfoBuilder;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowAudioManager;
import org.robolectric.util.ReflectionHelpers;

import java.util.Arrays;
import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/**
 * Robolectric API-matrix tests for Phase 2 Bluetooth routing (API 24–30 SCO vs.
 * API 31+ CommunicationDevice), {@code isTakeOneOwnedCommunicationMode()} vs.
 * {@link RecordingService#isCallActive(Context)}, strict 4-type monitoring
 * allowlist, API 24–32 vs. API 33+ noisy receiver registration, and in-flight
 * start cancellation / generation tracking.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class BluetoothRoutingAndApiMatrixTest {

    private Context ctx;
    private AudioManager am;
    private ShadowAudioManager shadowAm;
    private ShadowApplication shadowApp;
    private int nextId;

    @Before
    public void setUp() {
        nextId = 100;
        ctx = ApplicationProvider.getApplicationContext();
        am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        shadowAm = Shadows.shadowOf(am);
        shadowApp = Shadows.shadowOf((Application) ctx);
        HardwareApiManager.setTestSdkIntOverride(-1);
        HardwareApiManager.get().clearBluetoothMicRouting(am);
        AudioInputCatalog.resetForTesting();
        RecordingEngine.get().abortAndDelete();
    }

    @After
    public void tearDown() {
        HardwareApiManager.get().clearBluetoothMicRouting(am);
        HardwareApiManager.setTestSdkIntOverride(-1);
        AudioInputCatalog.resetForTesting();
        RecordingEngine.get().abortAndDelete();
    }

    private AudioDeviceInfo deviceOfType(int type) {
        AudioDeviceInfo dev = AudioDeviceInfoBuilder.newBuilder().setType(type).build();
        Object port = ReflectionHelpers.getField(dev, "mPort");
        if (port != null) {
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
    public void monitoringAllowlistAcceptsOnlyFourSafeTypesAndPrioritizesCorrectly() {
        HardwareApiManager hw = HardwareApiManager.get();
        // Safe 4-type allowlist:
        assertTrue(hw.isSafeMonitoringOutput(deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES)));
        assertTrue(hw.isSafeMonitoringOutput(deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADSET)));
        assertTrue(hw.isSafeMonitoringOutput(deviceOfType(AudioDeviceInfo.TYPE_USB_HEADSET)));
        assertTrue(hw.isSafeMonitoringOutput(deviceOfType(AudioDeviceInfo.TYPE_USB_DEVICE)));

        // Unsafe types (feedback risk or high latency):
        assertFalse(hw.isSafeMonitoringOutput(null));
        assertFalse(hw.isSafeMonitoringOutput(deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)));
        assertFalse(hw.isSafeMonitoringOutput(deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE)));
        assertFalse(hw.isSafeMonitoringOutput(deviceOfType(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP)));
        assertFalse(hw.isSafeMonitoringOutput(deviceOfType(AudioDeviceInfo.TYPE_HDMI)));

        // Priority: USB_HEADSET > USB_DEVICE > WIRED_HEADSET > WIRED_HEADPHONES
        shadowAm.setOutputDevices(Arrays.asList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER),
                deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES),
                deviceOfType(AudioDeviceInfo.TYPE_USB_HEADSET)));
        AudioDeviceInfo best = hw.findBestSafeMonitoringOutput(am);
        assertNotNull(best);
        assertEquals(AudioDeviceInfo.TYPE_USB_HEADSET, best.getType());

        // Speaker-only returns null.
        shadowAm.setOutputDevices(Collections.singletonList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)));
        assertNull(hw.findBestSafeMonitoringOutput(am));
    }

    @Test
    public void registerNoisyReceiverWorksAcrossApi24To34() {
        java.util.concurrent.atomic.AtomicInteger receivedCount =
                new java.util.concurrent.atomic.AtomicInteger(0);
        BroadcastReceiver rx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                    receivedCount.incrementAndGet();
                }
            }
        };
        Handler h = new Handler(Looper.getMainLooper());
        for (int sdk : new int[]{Build.VERSION_CODES.N, Build.VERSION_CODES.S,
                Build.VERSION_CODES.TIRAMISU, Build.VERSION_CODES.UPSIDE_DOWN_CAKE}) {
            HardwareApiManager.setTestSdkIntOverride(sdk);
            int before = receivedCount.get();
            HardwareApiManager.get().registerNoisyReceiver(
                    ctx, rx, new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY), h);
            try {
                ctx.sendBroadcast(new Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY));
                org.robolectric.Shadows.shadowOf(Looper.getMainLooper()).idle();
                assertEquals("Receiver must receive ACTION_AUDIO_BECOMING_NOISY on API " + sdk,
                        before + 1, receivedCount.get());
            } finally {
                ctx.unregisterReceiver(rx);
            }
        }
    }

    @Test
    public void nonBluetoothSelectionNeverPromptsBluetoothPermission() {
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.UPSIDE_DOWN_CAKE);
        shadowApp.denyPermissions(Manifest.permission.BLUETOOTH_CONNECT);
        shadowAm.setInputDevices(Arrays.asList(
                deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_MIC),
                deviceOfType(AudioDeviceInfo.TYPE_USB_DEVICE),
                deviceOfType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)));

        AudioInputCatalog catalog = AudioInputCatalog.createForTesting(ctx, am);
        AudioInputDevice usb = null;
        for (AudioInputDevice d : catalog.getDevices()) {
            if (d.isUsb()) {
                usb = d;
                break;
            }
        }
        assertNotNull(usb);
        catalog.selectDevice(usb, true);
        assertFalse("USB selection must never prompt BLUETOOTH_CONNECT",
                catalog.shouldPromptBluetoothForSelection(ctx, am, true));

        // Even with AUTO_DEFAULT, if BT is connected on API 31+ without permission,
        // shouldPromptBluetoothForSelection returns true only when BT is present.
        catalog.selectDevice(AudioInputDevice.autoDefault(), false);
        assertTrue(catalog.shouldPromptBluetoothForSelection(ctx, am, false));
    }

    @Test
    public void step5EscalationAbortsImmediatelyWhenExternalCallIsActive() {
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.UPSIDE_DOWN_CAKE);
        shadowApp.grantPermissions(Manifest.permission.BLUETOOTH_CONNECT);

        AudioDeviceInfo btIn = deviceOfType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO);
        AudioDeviceInfo btSink = deviceOfType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO);
        shadowAm.setInputDevices(Collections.singletonList(btIn));
        shadowAm.setAvailableCommunicationDevices(Collections.singletonList(btSink));
        HardwareApiManager.BtRouteSession session = HardwareApiManager.get()
                .routeBluetoothForCapture(ctx, am, AudioInputDevice.autoDefault(), 200L, () -> true);
        assertNotNull(session);

        // External call in MODE_IN_CALL must abort escalation without modifying mode.
        am.setMode(AudioManager.MODE_IN_CALL);
        HardwareApiManager.EscalationResult resCall = HardwareApiManager.get()
                .escalateBluetoothToCommunicationMode(ctx, am, session, 200L, () -> true);
        assertEquals(HardwareApiManager.EscalationResult.ABORT_CALL_ACTIVE, resCall);
        assertFalse(HardwareApiManager.get().isTakeOneOwnedCommunicationMode());
        assertTrue(RecordingService.isCallActive(ctx));

        // External VoIP call in MODE_IN_COMMUNICATION (not TakeOne-owned) must also abort.
        am.setMode(AudioManager.MODE_IN_COMMUNICATION);
        HardwareApiManager.EscalationResult resVoip = HardwareApiManager.get()
                .escalateBluetoothToCommunicationMode(ctx, am, session, 200L, () -> true);
        assertEquals(HardwareApiManager.EscalationResult.ABORT_CALL_ACTIVE, resVoip);
        assertFalse(HardwareApiManager.get().isTakeOneOwnedCommunicationMode());
        assertTrue(RecordingService.isCallActive(ctx));

        // When mode is NORMAL, escalation succeeds and TakeOne-owned MODE_IN_COMMUNICATION
        // does NOT trigger RecordingService.isCallActive().
        am.setMode(AudioManager.MODE_NORMAL);
        HardwareApiManager.EscalationResult resOk = HardwareApiManager.get()
                .escalateBluetoothToCommunicationMode(ctx, am, session, 200L, () -> true);
        assertEquals(HardwareApiManager.EscalationResult.SUCCESS, resOk);
        assertTrue(HardwareApiManager.get().isTakeOneOwnedCommunicationMode());
        assertFalse("TakeOne-owned MODE_IN_COMMUNICATION must not self-block isCallActive()",
                RecordingService.isCallActive(ctx));

        // Clearing BT routing restores mode and ownership flag.
        HardwareApiManager.get().clearBluetoothMicRouting(am);
        assertFalse(HardwareApiManager.get().isTakeOneOwnedCommunicationMode());
    }

    @Test
    public void api31PlusMatchesExplicitScoFirstAndAutoDefaultPrefersBle() {
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.UPSIDE_DOWN_CAKE);
        shadowApp.grantPermissions(Manifest.permission.BLUETOOTH_CONNECT);

        AudioDeviceInfo scoIn = deviceOfType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO);
        AudioDeviceInfo bleIn = deviceOfType(AudioDeviceInfo.TYPE_BLE_HEADSET);
        shadowAm.setInputDevices(Arrays.asList(scoIn, bleIn));

        AudioDeviceInfo scoSink = deviceOfType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO);
        AudioDeviceInfo bleSink = deviceOfType(AudioDeviceInfo.TYPE_BLE_HEADSET);
        shadowAm.setAvailableCommunicationDevices(Arrays.asList(scoSink, bleSink));

        // AUTO_DEFAULT prefers BLE > SCO
        HardwareApiManager.BtRouteSession autoSession = HardwareApiManager.get()
                .routeBluetoothForCapture(ctx, am, AudioInputDevice.autoDefault(), 200L, () -> true);
        assertNotNull(autoSession);
        assertNotNull(autoSession.commSinkDevice);
        assertEquals("AUTO_DEFAULT should prefer BLE over SCO",
                AudioDeviceInfo.TYPE_BLE_HEADSET, autoSession.commSinkDevice.getType());
        HardwareApiManager.get().clearBluetoothMicRouting(am);

        // Explicit SCO selection strictly selects SCO, never BLE
        AudioInputDevice explicitSco = new AudioInputDevice.Builder()
                .setDeviceId(scoIn.getId())
                .setAndroidDeviceType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
                .setDeviceAddress("")
                .setCategory(AudioInputDevice.Category.BLUETOOTH_SCO)
                .setDisplayName("BT Headset")
                .build();
        HardwareApiManager.BtRouteSession scoSession = HardwareApiManager.get()
                .routeBluetoothForCapture(ctx, am, explicitSco, 200L, () -> true);
        assertNotNull(scoSession);
        assertNotNull(scoSession.commSinkDevice);
        assertEquals("Explicit SCO must select SCO sink, never BLE",
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO, scoSession.commSinkDevice.getType());
        HardwareApiManager.get().clearBluetoothMicRouting(am);
    }

    private static void safeIdleHandler(Object schedulerObj, long delayMs) {
        if (!(schedulerObj instanceof Handler)) return;
        try {
            Looper looper = ((Handler) schedulerObj).getLooper();
            if (looper != null) {
                if (delayMs > 0L) {
                    Shadows.shadowOf(looper).idleFor(delayMs, TimeUnit.MILLISECONDS);
                } else {
                    Shadows.shadowOf(looper).idle();
                }
            }
        } catch (IllegalStateException ignored) {
            // Looper already quit cleanly after handshake completed or aborted.
        }
    }

    @Test
    public void api30ScoDismissesStaleStickyBroadcastAndCompletesOnFreshConnected() throws Exception {
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.R);
        shadowAm.setIsBluetoothScoAvailableOffCall(true);
        am.setBluetoothScoOn(false);
        shadowAm.setInputDevices(Collections.singletonList(
                deviceOfType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)));

        // Seed a stale sticky CONNECTED broadcast while SCO is off.
        Intent stickyConnected = new Intent(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
        stickyConnected.putExtra(
                AudioManager.EXTRA_SCO_AUDIO_STATE,
                AudioManager.SCO_AUDIO_STATE_CONNECTED);
        ctx.sendStickyBroadcast(stickyConnected);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            Future<HardwareApiManager.BtRouteSession> future = exec.submit(() ->
                    HardwareApiManager.get().routeBluetoothForCapture(
                            ctx, am, AudioInputDevice.autoDefault(), 1500L, () -> true));

            // Wait deterministically for routeBluetoothApi24To30 to register its SCO receiver.
            ShadowApplication.Wrapper scoWrapper = null;
            long deadline = System.currentTimeMillis() + 500L;
            while (System.currentTimeMillis() < deadline && scoWrapper == null) {
                for (ShadowApplication.Wrapper w : shadowApp.getRegisteredReceivers()) {
                    if (w.getIntentFilter() != null
                            && w.getIntentFilter().hasAction(
                                    AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)) {
                        scoWrapper = w;
                        break;
                    }
                }
                if (scoWrapper == null) {
                    Thread.sleep(5L);
                }
            }
            assertNotNull("SCO broadcast receiver must be registered on API 30", scoWrapper);

            Object schedulerObj = null;
            try {
                schedulerObj = ReflectionHelpers.getField(scoWrapper, "scheduler");
            } catch (Throwable ignored) {}
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            safeIdleHandler(schedulerObj, 0L);
            Thread.sleep(50L);

            assertFalse("Stale sticky CONNECTED must be dismissed when SCO was not already on",
                    future.isDone());
            assertFalse("SCO must remain off after dismissing stale sticky broadcast",
                    am.isBluetoothScoOn());

            // Emit a fresh non-sticky SCO_AUDIO_STATE_CONNECTED broadcast.
            Intent freshConnected = new Intent(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
            freshConnected.putExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_CONNECTED);
            ctx.sendBroadcast(freshConnected);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            safeIdleHandler(schedulerObj, 0L);

            HardwareApiManager.BtRouteSession session = future.get(1500L, TimeUnit.MILLISECONDS);
            assertNotNull("Fresh SCO_AUDIO_STATE_CONNECTED must complete API 30 handshake", session);
            assertNotNull(session.inputDevice);
            assertNull("API 30 SCO route must not attach an API 31+ comm sink", session.commSinkDevice);
            assertTrue("AudioManager SCO must be enabled upon fresh CONNECTED",
                    am.isBluetoothScoOn());
        } finally {
            try {
                ctx.removeStickyBroadcast(stickyConnected);
            } catch (Throwable ignored) {}
            HardwareApiManager.get().clearBluetoothMicRouting(am);
            exec.shutdownNow();
        }
    }

    @Test
    public void cancelInFlightStartIncrementsGenerationAndWakesLatch() throws Exception {
        RecordingEngine e = RecordingEngine.get();
        long genBefore = e.currentCaptureGen();
        e.cancelInFlightStartIfAny();
        // When not starting, cancelInFlightStartIfAny is a safe no-op.
        assertEquals(genBefore, e.currentCaptureGen());
        assertFalse(e.isStartingOrRecording());

        // When a start is in flight with a waiting settle latch, cancelInFlightStartIfAny()
        // must increment captureGen and unblock the waiting latch.
        long inFlightGen = genBefore + 10L;
        CountDownLatch settleLatch = new CountDownLatch(1);
        e.setStartingCaptureForTesting(true, inFlightGen, settleLatch);
        try {
            assertTrue(e.isStartingOrRecording());
            assertEquals(inFlightGen, e.currentCaptureGen());

            e.cancelInFlightStartIfAny();

            assertEquals("cancelInFlightStartIfAny must increment captureGen when starting",
                    inFlightGen + 1L, e.currentCaptureGen());
            assertTrue("cancelInFlightStartIfAny must wake active settle latch",
                    settleLatch.await(200, TimeUnit.MILLISECONDS));
        } finally {
            e.setStartingCaptureForTesting(false, 0L, null);
        }
    }

    @Test
    public void conversionJob10ArgCompatAnd11ArgSampleRateRoundTrip() {
        ConversionJob legacy = new ConversionJob(
                "j1", "Legacy", "/tmp/a.wav", "/tmp/a.part",
                "memo", "m4a", 2, 128000, 5000L, 240000L);
        assertEquals(RecordingEngine.DEFAULT_SAMPLE_RATE, legacy.sampleRate);

        ConversionJob hiRes = new ConversionJob(
                "j2", "HiRes", "/tmp/b.wav", "/tmp/b.part",
                "music", "flac", 2, 96000, 128000, 5000L, 480000L);
        assertEquals(96000, hiRes.sampleRate);
    }

    @Test
    public void api30ScoAlreadyOnVerifiesStickyBroadcastAfter75msAndCancelsOnDisconnect()
            throws Exception {
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.R);
        shadowAm.setIsBluetoothScoAvailableOffCall(true);
        shadowAm.setInputDevices(Collections.singletonList(
                deviceOfType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)));

        Intent stickyConnected = new Intent(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
        stickyConnected.putExtra(
                AudioManager.EXTRA_SCO_AUDIO_STATE,
                AudioManager.SCO_AUDIO_STATE_CONNECTED);

        ExecutorService exec = Executors.newSingleThreadExecutor();
        try {
            // Part A: SCO already on + sticky CONNECTED stays stable across 75ms verify window.
            am.setBluetoothScoOn(true);
            ctx.sendStickyBroadcast(stickyConnected);

            Future<HardwareApiManager.BtRouteSession> stableFuture = exec.submit(() ->
                    HardwareApiManager.get().routeBluetoothForCapture(
                            ctx, am, AudioInputDevice.autoDefault(), 1500L, () -> true));

            ShadowApplication.Wrapper scoWrapper = null;
            long deadline = System.currentTimeMillis() + 500L;
            while (System.currentTimeMillis() < deadline && scoWrapper == null) {
                for (ShadowApplication.Wrapper w : shadowApp.getRegisteredReceivers()) {
                    if (w.getIntentFilter() != null
                            && w.getIntentFilter().hasAction(
                                    AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)) {
                        scoWrapper = w;
                        break;
                    }
                }
                if (scoWrapper == null) Thread.sleep(5L);
            }
            assertNotNull("SCO receiver must register when SCO already on", scoWrapper);
            Object schedulerObj = null;
            try {
                schedulerObj = ReflectionHelpers.getField(scoWrapper, "scheduler");
            } catch (Throwable ignored) {}
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            safeIdleHandler(schedulerObj, 80L);

            HardwareApiManager.BtRouteSession session =
                    stableFuture.get(600L, TimeUnit.MILLISECONDS);
            assertNotNull("Stable sticky SCO must complete via 75ms verifyHolder", session);
            assertTrue(am.isBluetoothScoOn());
            HardwareApiManager.get().clearBluetoothMicRouting(am);

            // Part B: Intervening DISCONNECTED cancels verifyHolder without completing.
            am.setBluetoothScoOn(true);
            ctx.sendStickyBroadcast(stickyConnected);
            Future<HardwareApiManager.BtRouteSession> cancelFuture = exec.submit(() ->
                    HardwareApiManager.get().routeBluetoothForCapture(
                            ctx, am, AudioInputDevice.autoDefault(), 300L, () -> true));

            scoWrapper = null;
            deadline = System.currentTimeMillis() + 500L;
            while (System.currentTimeMillis() < deadline && scoWrapper == null) {
                for (ShadowApplication.Wrapper w : shadowApp.getRegisteredReceivers()) {
                    if (w.getIntentFilter() != null
                            && w.getIntentFilter().hasAction(
                                    AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)) {
                        scoWrapper = w;
                        break;
                    }
                }
                if (scoWrapper == null) Thread.sleep(5L);
            }
            assertNotNull(scoWrapper);
            schedulerObj = null;
            try {
                schedulerObj = ReflectionHelpers.getField(scoWrapper, "scheduler");
            } catch (Throwable ignored) {}
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            safeIdleHandler(schedulerObj, 0L);

            Intent disconnected = new Intent(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
            disconnected.putExtra(
                    AudioManager.EXTRA_SCO_AUDIO_STATE,
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED);
            am.setBluetoothScoOn(false);
            ctx.sendBroadcast(disconnected);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            safeIdleHandler(schedulerObj, 80L);

            HardwareApiManager.BtRouteSession cancelledSession =
                    cancelFuture.get(800L, TimeUnit.MILLISECONDS);
            assertNull("Intervening DISCONNECTED must cancel sticky verifyHolder", cancelledSession);
            assertFalse("SCO must remain off after cancelled verifyHolder", am.isBluetoothScoOn());
        } finally {
            try {
                ctx.removeStickyBroadcast(stickyConnected);
            } catch (Throwable ignored) {}
            HardwareApiManager.get().clearBluetoothMicRouting(am);
            exec.shutdownNow();
        }
    }

    @Test
    public void clearBluetoothMicRoutingUnconditionallyClearsCommDeviceWhenOwned() throws Exception {
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.UPSIDE_DOWN_CAKE);
        HardwareApiManager ham = HardwareApiManager.get();
        java.lang.reflect.Field fOwned = HardwareApiManager.class
                .getDeclaredField("takeOneSetCommunicationDevice");
        fOwned.setAccessible(true);
        AudioDeviceInfo nonBtComm = deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_EARPIECE);
        shadowAm.setAvailableCommunicationDevices(Collections.singletonList(nonBtComm));
        am.setCommunicationDevice(nonBtComm);
        assertNotNull("Precondition: non-BT communication device should be active",
                am.getCommunicationDevice());
        try {
            fOwned.setBoolean(ham, true);
            ham.clearBluetoothMicRouting(am);
            assertNull("clearCommunicationDevice must run unconditionally when TakeOne owned it",
                    am.getCommunicationDevice());
            assertFalse("takeOneSetCommunicationDevice flag must clear", fOwned.getBoolean(ham));
        } finally {
            fOwned.setBoolean(ham, false);
        }
    }

    @Test
    public void detachSessionForDiscardRunsPhase1SynchronouslyAndPhase2InDeleteFiles() throws Exception {
        RecordingEngine e = RecordingEngine.get();
        e.startNewSession(ctx, "TakeDiscard2Phase", 1, 48000);
        try {
            java.lang.reflect.Field fMon = RecordingEngine.class.getDeclaredField("activeMonitorEngine");
            fMon.setAccessible(true);
            InputMonitorEngine mon = new InputMonitorEngine(
                    ctx, am, new FloatRingBuffer(48000, 1), 48000, 1,
                    deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES), null);
            fMon.set(e, mon);

            RecordingEngine.DetachedSession detached = e.detachSessionForDiscard();
            assertNotNull("DetachedSession must be returned", detached);
            assertTrue("Phase 1 must mark monitor stopped synchronously", mon.isStopped());
            assertNull("activeMonitorEngine must be cleared synchronously", fMon.get(e));

            assertTrue("deleteFiles must complete Phase 2 teardown and delete files",
                    detached.deleteFiles(e));
            assertFalse("Detached raw file must be deleted", e.hasSession());
        } finally {
            e.abortAndDelete();
        }
    }

    @Test
    public void focusListenerSuppressesTransientRippleWithinGraceWindowButPreemptsOnPermanentLoss()
            throws Exception {
        RecordingService svc = org.robolectric.Robolectric.buildService(RecordingService.class)
                .create().get();
        RecordingEngine e = RecordingEngine.get();
        e.startNewSession(ctx, "TakeFocusGrace", 1, 48000);
        try {
            java.lang.reflect.Method mReq = RecordingService.class.getDeclaredMethod(
                    "registerFocus");
            mReq.setAccessible(true);
            java.lang.reflect.Field fListener = RecordingService.class.getDeclaredField("focusListener");
            fListener.setAccessible(true);
            java.lang.reflect.Field fStartedAt = RecordingService.class.getDeclaredField("captureStartedAt");
            fStartedAt.setAccessible(true);
            java.lang.reflect.Field fCancelled = RecordingService.class.getDeclaredField(
                    "pendingServiceStartCancelled");
            fCancelled.setAccessible(true);
            java.lang.reflect.Field fInFlight = RecordingService.class.getDeclaredField(
                    "inFlightServiceStart");
            fInFlight.setAccessible(true);

            mReq.invoke(svc);
            AudioManager.OnAudioFocusChangeListener listener =
                    (AudioManager.OnAudioFocusChangeListener) fListener.get(svc);
            assertNotNull("focusListener must be initialized", listener);

            fStartedAt.setLong(svc, android.os.SystemClock.elapsedRealtime());
            fInFlight.setBoolean(svc, true);
            fCancelled.setBoolean(svc, false);

            // Transient ripple within FOCUS_GRACE_MS without external call must be suppressed
            listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertFalse("Transient ripple inside FOCUS_GRACE_MS must be suppressed",
                    fCancelled.getBoolean(svc));

            // TakeOne-owned MODE_IN_COMMUNICATION inside FOCUS_GRACE_MS must still suppress transient ripple
            java.lang.reflect.Field fOwnedComm = HardwareApiManager.class
                    .getDeclaredField("takeOneOwnedCommunicationMode");
            fOwnedComm.setAccessible(true);
            try {
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                fOwnedComm.setBoolean(HardwareApiManager.get(), true);
                listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                assertFalse("TakeOne-owned MODE_IN_COMMUNICATION transient ripple must be suppressed",
                        fCancelled.getBoolean(svc));

                // External call (MODE_IN_CALL) inside FOCUS_GRACE_MS must preempt immediately on transient loss
                fOwnedComm.setBoolean(HardwareApiManager.get(), false);
                am.setMode(AudioManager.MODE_IN_CALL);
                listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);
                Shadows.shadowOf(Looper.getMainLooper()).idle();
                assertTrue("Active external call transient loss must preempt inside FOCUS_GRACE_MS",
                        fCancelled.getBoolean(svc));
            } finally {
                fOwnedComm.setBoolean(HardwareApiManager.get(), false);
                am.setMode(AudioManager.MODE_NORMAL);
            }

            // Permanent AUDIOFOCUS_LOSS must preempt immediately even inside FOCUS_GRACE_MS
            fInFlight.setBoolean(svc, true);
            fCancelled.setBoolean(svc, false);
            listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS);
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            assertTrue("Permanent AUDIOFOCUS_LOSS must preempt immediately",
                    fCancelled.getBoolean(svc));
        } finally {
            e.abortAndDelete();
        }
    }
}
