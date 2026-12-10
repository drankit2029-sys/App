package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Notification;
import android.content.Context;
import android.content.pm.ServiceInfo;
import android.media.MediaMuxer;
import android.os.Build;

import androidx.test.core.app.ApplicationProvider;
import androidx.work.ForegroundInfo;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * Unit tests for {@link HardwareApiManager} verifying Android version-specific
 * API routing across SDK tiers (API 24..36) and chunked SIMD DSP kernels.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class HardwareApiManagerTest {

    @After
    public void tearDown() {
        HardwareApiManager.setTestSdkIntOverride(-1);
    }

    @Test
    public void sdkVersionRoutingAdaptsAcrossAndroidVersions() {
        HardwareApiManager mgr = HardwareApiManager.get();
        Context ctx = ApplicationProvider.getApplicationContext();
        Notification notif = new Notification.Builder(ctx, "test_ch").build();

        // API 24 (Android 7.0 Nougat — minSdk)
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.N);
        assertEquals(24, HardwareApiManager.sdkInt());
        assertFalse(mgr.isOpusMuxerSupported());
        assertEquals("webm", mgr.getOpusFileExtension());
        assertEquals(MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM,
                mgr.getOpusMuxerOutputFormat());
        assertEquals(-1, mgr.getPhysicalMicrophoneCount(null));
        assertTrue(mgr.hasBluetoothConnectPermission(null));
        assertFalse(mgr.requiresPostNotificationsPermission(ctx));
        assertFalse(mgr.isAndroid15OrAbove());
        assertEquals(0, mgr.getConversionFgsType());
        assertEquals(0, mgr.createForegroundInfo(1, notif, true).getForegroundServiceType());
        assertEquals(0, mgr.createForegroundInfo(2, notif, false).getForegroundServiceType());

        // API 26 (Android 8.0 Oreo — Opus WebM muxer, NotificationChannel, AudioFocusRequest)
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.O);
        assertEquals(26, HardwareApiManager.sdkInt());
        assertTrue(mgr.isOpusMuxerSupported());
        assertEquals("webm", mgr.getOpusFileExtension());
        assertEquals(MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM,
                mgr.getOpusMuxerOutputFormat());
        assertEquals(0, mgr.getConversionFgsType());
        assertEquals(0, mgr.createForegroundInfo(1, notif, false).getForegroundServiceType());

        // API 28 (Android 9 Pie — MicrophoneInfo cliff, still pre-Q untyped FGS)
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.P);
        assertEquals(28, HardwareApiManager.sdkInt());
        assertTrue(mgr.isOpusMuxerSupported());
        assertEquals("webm", mgr.getOpusFileExtension());
        assertEquals(0, mgr.getConversionFgsType());
        assertEquals(0, mgr.createForegroundInfo(1, notif, true).getForegroundServiceType());
        assertTrue(mgr.hasBluetoothConnectPermission(null));

        // API 29 (Android 10 Q — OGG Opus muxer + typed microphone FGS, untyped conversion FGS)
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.Q);
        assertEquals(29, HardwareApiManager.sdkInt());
        assertTrue(mgr.isOpusMuxerSupported());
        assertEquals("opus", mgr.getOpusFileExtension());
        assertEquals(MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG,
                mgr.getOpusMuxerOutputFormat());
        assertFalse(mgr.isAndroid15OrAbove());
        assertTrue(mgr.hasBluetoothConnectPermission(null));
        assertFalse(mgr.requiresPostNotificationsPermission(ctx));
        assertEquals(0, mgr.getConversionFgsType());
        ForegroundInfo micFgs29 = mgr.createForegroundInfo(1, notif, true);
        ForegroundInfo convFgs29 = mgr.createForegroundInfo(2, notif, false);
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                micFgs29.getForegroundServiceType());
        assertEquals(0, convFgs29.getForegroundServiceType());

        // API 31 (Android 12 S — BLUETOOTH_CONNECT runtime permission cliff)
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.S);
        assertEquals(31, HardwareApiManager.sdkInt());
        assertFalse(mgr.hasBluetoothConnectPermission(null));
        assertFalse(mgr.hasBluetoothConnectPermission(ctx));
        assertFalse(mgr.shouldRequestBluetoothConnectPermission(null, null));
        assertFalse(mgr.requiresPostNotificationsPermission(ctx));
        assertFalse(mgr.isAndroid15OrAbove());
        assertEquals(0, mgr.getConversionFgsType());

        // API 33 (Android 13 Tiramisu — POST_NOTIFICATIONS runtime permission cliff)
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.TIRAMISU);
        assertEquals(33, HardwareApiManager.sdkInt());
        assertFalse(mgr.hasBluetoothConnectPermission(null));
        assertFalse(mgr.hasBluetoothConnectPermission(ctx));
        assertTrue(mgr.requiresPostNotificationsPermission(ctx));
        assertFalse(mgr.requiresPostNotificationsPermission(null));
        assertFalse(mgr.isAndroid15OrAbove());
        assertEquals(0, mgr.getConversionFgsType());

        // API 34 (Android 14 Upside Down Cake — strict typed FGS: microphone / shortService)
        HardwareApiManager.setTestSdkIntOverride(Build.VERSION_CODES.UPSIDE_DOWN_CAKE);
        assertEquals(34, HardwareApiManager.sdkInt());
        assertFalse(mgr.isAndroid15OrAbove());
        assertFalse(mgr.hasBluetoothConnectPermission(null));
        assertFalse(mgr.hasBluetoothConnectPermission(ctx));
        assertTrue(mgr.requiresPostNotificationsPermission(ctx));
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
                mgr.getConversionFgsType());
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                mgr.createForegroundInfo(1, notif, true).getForegroundServiceType());
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE,
                mgr.createForegroundInfo(2, notif, false).getForegroundServiceType());

        // API 35 (Android 15 Vanilla Ice Cream — mediaProcessing FGS)
        HardwareApiManager.setTestSdkIntOverride(35);
        assertEquals(35, HardwareApiManager.sdkInt());
        assertTrue(mgr.isAndroid15OrAbove());
        assertFalse(mgr.hasBluetoothConnectPermission(null));
        assertFalse(mgr.hasBluetoothConnectPermission(ctx));
        assertFalse(mgr.shouldRequestBluetoothConnectPermission(null, null));
        assertTrue(mgr.requiresPostNotificationsPermission(ctx));
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
                mgr.getConversionFgsType());
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                mgr.createForegroundInfo(1, notif, true).getForegroundServiceType());
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
                mgr.createForegroundInfo(2, notif, false).getForegroundServiceType());

        // API 36 (Android 16 — targetSdk 36, mediaProcessing FGS)
        HardwareApiManager.setTestSdkIntOverride(36);
        assertEquals(36, HardwareApiManager.sdkInt());
        assertTrue(mgr.isAndroid15OrAbove());
        assertTrue(mgr.isOpusMuxerSupported());
        assertEquals("opus", mgr.getOpusFileExtension());
        assertEquals(MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG,
                mgr.getOpusMuxerOutputFormat());
        assertFalse(mgr.hasBluetoothConnectPermission(null));
        assertFalse(mgr.hasBluetoothConnectPermission(ctx));
        assertTrue(mgr.requiresPostNotificationsPermission(ctx));
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
                mgr.getConversionFgsType());
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE,
                mgr.createForegroundInfo(1, notif, true).getForegroundServiceType());
        assertEquals(ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING,
                mgr.createForegroundInfo(2, notif, false).getForegroundServiceType());
    }

    @Test
    public void chunkedGainClipMixAndSanitizationAreExact() {
        HardwareApiManager mgr = HardwareApiManager.get();
        int n = 10000;
        float[] wet = new float[n];
        float[] dry = new float[n];
        for (int i = 0; i < n; i++) {
            wet[i] = 0.8f;
            dry[i] = 0.2f;
        }
        wet[500] = Float.NaN;
        wet[501] = Float.POSITIVE_INFINITY;

        // Gain = 2.0 (1.6 -> clamped to 0.9 ceiling), then 50% mix with dry (0.2):
        // expected = 0.5 * 0.2 + 0.5 * 0.9 = 0.55
        mgr.processGainClipMixChunked(wet, dry, n, 2.0f, 0.9f, 0.5f);
        assertEquals(0.55f, wet[0], 1e-4f);
        assertEquals(0.55f, wet[n - 1], 1e-4f);
        assertTrue(Float.isFinite(wet[500]));
        assertTrue(Float.isFinite(wet[501]));
    }

    @Test
    public void complexMultiplyAndWsolaCorrelationProduceExpectedResults() {
        HardwareApiManager mgr = HardwareApiManager.get();

        float[] xRe = {1f, 2f, 3f, -1f};
        float[] xIm = {0.5f, -1f, 2f, 0.5f};
        float[] hRe = {2f, 0.5f, -1f, 3f};
        float[] hIm = {-1f, 1.5f, 0.5f, -2f};
        mgr.complexMultiplyInPlace(xRe, xIm, hRe, hIm, 4);
        // k=0: (1 + 0.5i)*(2 - 1i) = 2.5 + 0i
        assertEquals(2.5f, xRe[0], 1e-5f);
        assertEquals(0.0f, xIm[0], 1e-5f);

        int frames = 512;
        float[] signal = new float[frames];
        for (int i = 0; i < frames; i++) {
            signal[i] = (float) Math.sin(2.0 * Math.PI * i / 32.0);
        }
        int best = mgr.findBestWsolaCandidate(signal, frames, 1,
                120, 140, 64, 64, 1, 128);
        // Period is 32 samples, so 64 + 2*32 = 128 has correlation 1.0
        assertEquals(128, best);
    }
}
