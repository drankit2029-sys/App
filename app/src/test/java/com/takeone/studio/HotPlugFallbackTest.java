package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;

import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.shadows.AudioDeviceInfoBuilder;
import org.robolectric.annotation.Config;

import java.io.File;
import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.util.List;

/**
 * Robolectric tests for Phase 2 hot-plug fallback invariants, 96 kHz session
 * immutability across {@code attachExisting()} / {@code renameSession()} /
 * {@code scanUnfinished()}, {@link EditEngine#spliceReplacementFile} sample-rate
 * rejection, and {@link StreamingEncoder#start} unsupported-rate fallback.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class HotPlugFallbackTest {

    private Context ctx;

    @Before
    public void setUp() {
        ctx = ApplicationProvider.getApplicationContext();
        RecordingEngine.get().abortAndDelete();
        AudioInputCatalog.resetForTesting();
    }

    @After
    public void tearDown() {
        RecordingEngine.get().abortAndDelete();
        AudioInputCatalog.resetForTesting();
    }

    private File writeSyntheticFloatWav(String name, int sampleRate, int channels,
                                        int frames) throws Exception {
        File f = new File(ctx.getCacheDir(), name);
        long payloadBytes = (long) frames * channels * 4L;
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            raf.setLength(0);
            raf.write(RecordingEngine.wavHeader(channels, sampleRate, payloadBytes));
            byte[] zeros = new byte[Math.min((int) payloadBytes, 8192)];
            long rem = payloadBytes;
            while (rem > 0) {
                int step = (int) Math.min(zeros.length, rem);
                raf.write(zeros, 0, step);
                rem -= step;
            }
        }
        return f;
    }

    @Test
    public void sessionSampleRateImmutableOnceDataWrittenAndUpdatesWhenEmpty() throws Exception {
        RecordingEngine e = RecordingEngine.get();
        e.startNewSession(ctx, "HiResTake", 2, 96000);
        try {
            assertEquals(96000, e.sessionSampleRate);
            Dsp.WavHeader h = Dsp.parseWavHeader(e.rawFile);
            assertEquals(96000, h.sampleRate);

            // Empty session allows rate change.
            assertTrue(e.updateEmptySessionSampleRate(44100));
            assertEquals(44100, e.sessionSampleRate);
            assertEquals(44100, Dsp.parseWavHeader(e.rawFile).sampleRate);

            // Write 1 second of 44.1 kHz stereo audio; rate becomes immutable.
            long payload = 44100L * 2 * 4;
            try (RandomAccessFile raf = new RandomAccessFile(e.rawFile, "rw")) {
                raf.seek(44L);
                raf.write(new byte[(int) payload]);
                raf.seek(0);
                raf.write(RecordingEngine.wavHeader(2, 44100, payload));
            }
            e.dataBytes = payload;
            assertFalse("non-empty session must reject sample-rate mutation",
                    e.updateEmptySessionSampleRate(96000));
            assertEquals(44100, e.sessionSampleRate);
            assertEquals(1000L, e.durationMs());
        } finally {
            e.abortAndDelete();
        }
    }

    @Test
    public void attachExistingPreserves96kHzHeaderAndScanUnfinishedFallsBackToWavHeader()
            throws Exception {
        RecordingEngine e = RecordingEngine.get();
        e.startNewSession(ctx, "Take96", 2, 96000);
        File raw = e.rawFile;
        long payloadBytes = 96000L * 2 * 4; // 1 second at 96 kHz stereo
        e.abortAndDelete();

        // Recreate 96 kHz WAV with stale header size (0) to verify attachExisting patches
        // without overwriting 96000 Hz with 48000 Hz.
        try (RandomAccessFile raf = new RandomAccessFile(raw, "rw")) {
            raf.setLength(0);
            raf.write(RecordingEngine.wavHeader(2, 96000, 0));
            raf.write(new byte[(int) payloadBytes]);
        }
        // Write legacy-style marker (without sampleRate field) to test WAV header fallback.
        File marker = new File(raw.getAbsolutePath() + ".pending");
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(marker)) {
            fos.write("{\"name\":\"Take96\",\"channels\":2}".getBytes("UTF-8"));
        }

        List<RecordingEngine.Unfinished> found = RecordingEngine.scanUnfinished(ctx);
        RecordingEngine.Unfinished matched = null;
        for (RecordingEngine.Unfinished u : found) {
            if (raw.getAbsolutePath().equals(u.rawFile.getAbsolutePath())) {
                matched = u;
                break;
            }
        }
        assertTrue("scanUnfinished must find Take96", matched != null);
        assertEquals("scanUnfinished must fall back to WAV header 96000 Hz",
                96000, matched.sampleRate);

        try {
            e.attachExisting(ctx, raw, "Take96", 2, payloadBytes);
            assertEquals(96000, e.sessionSampleRate);
            Dsp.WavHeader patched = Dsp.parseWavHeader(raw);
            assertEquals(96000, patched.sampleRate);
            assertEquals(payloadBytes, patched.dataBytes);

            // Rename must preserve 96000 Hz in .pending marker.
            e.renameSession(ctx, "Take96Renamed");
            assertEquals(96000, e.sessionSampleRate);
            File renamedMarker = new File(e.rawFile.getAbsolutePath() + ".pending");
            assertTrue(renamedMarker.exists());
            String markerJson = new String(
                    java.nio.file.Files.readAllBytes(renamedMarker.toPath()), "UTF-8");
            assertTrue("renamed .pending must persist 96000",
                    markerJson.contains("96000"));
        } finally {
            e.abortAndDelete();
        }
    }

    @Test
    public void spliceReplacementFileRejectsSampleRateMismatch() throws Exception {
        File parent = writeSyntheticFloatWav("parent_48k.wav", 48000, 2, 4800);
        File rep = writeSyntheticFloatWav("rep_96k.wav", 96000, 2, 4800);
        try {
            boolean threw = false;
            try {
                EditEngine.spliceReplacementFile(parent, 480, 2400, rep, null);
            } catch (IOException expected) {
                threw = expected.getMessage() != null
                        && expected.getMessage().contains("sample rate");
            }
            assertTrue("spliceReplacementFile must throw IOException on rate mismatch", threw);
        } finally {
            // noinspection ResultOfMethodCallIgnored
            parent.delete();
            // noinspection ResultOfMethodCallIgnored
            rep.delete();
        }
    }

    @Test
    public void unrelatedDeviceUnplugDoesNotAffectIdleOrActiveState() throws Exception {
        RecordingEngine e = RecordingEngine.get();
        e.startNewSession(ctx, "KeepAlive", 2, 48000);
        try {
            // Device ID 9999 does not match active capture device (-1 / built-in) while IDLE.
            e.onActiveInputDeviceRemoved(ctx, 9999, AudioDeviceInfo.TYPE_USB_DEVICE, "Unrelated USB Mic");
            assertEquals(RecordingEngine.State.IDLE, e.state);
            assertTrue(e.hasSession());

            // Also verify active State.RECORDING is uninterrupted when an unrelated device disconnects.
            e.state = RecordingEngine.State.RECORDING;
            assertFalse("Unrelated device unplug during RECORDING must return false",
                    e.onActiveInputDeviceRemoved(ctx, 9999, AudioDeviceInfo.TYPE_USB_DEVICE, "Unrelated USB Mic"));
            assertEquals(RecordingEngine.State.RECORDING, e.state);
            assertTrue(e.hasSession());
        } finally {
            e.abortAndDelete();
        }
    }

    @Test
    public void streamingEncoderReturnsNullOnNonIntegerAmrRatio() throws Exception {
        File wav441 = writeSyntheticFloatWav("amr_44100.wav", 44100, 1, 4410);
        try {
            StreamingEncoder nb = StreamingEncoder.start(
                    RecordPreset.MEMO, SaveFormat.AMR_NB, 1, 44100, wav441);
            assertNull("AMR_NB at 44100 Hz must return null for FormatConverter fallback", nb);

            StreamingEncoder wb = StreamingEncoder.start(
                    RecordPreset.MEMO, SaveFormat.AMR_WB, 1, 44100, wav441);
            assertNull("AMR_WB at 44100 Hz must return null for FormatConverter fallback", wb);
        } finally {
            // noinspection ResultOfMethodCallIgnored
            wav441.delete();
        }
    }

    @Test
    public void audioImporterNativeFloatWavSupports44100_48000_96000AndRejects192000()
            throws Exception {
        File f44 = writeSyntheticFloatWav("imp_44100.wav", 44100, 2, 1024);
        File f48 = writeSyntheticFloatWav("imp_48000.wav", 48000, 2, 1024);
        File f96 = writeSyntheticFloatWav("imp_96000.wav", 96000, 2, 1024);
        File f192 = writeSyntheticFloatWav("imp_192000.wav", 192000, 2, 1024);
        try {
            assertTrue(AudioImporter.isNativeFloatWav(f44));
            assertTrue(AudioImporter.isNativeFloatWav(f48));
            assertTrue(AudioImporter.isNativeFloatWav(f96));
            assertFalse("192 kHz must not take native float fast-path",
                    AudioImporter.isNativeFloatWav(f192));
        } finally {
            // noinspection ResultOfMethodCallIgnored
            f44.delete();
            // noinspection ResultOfMethodCallIgnored
            f48.delete();
            // noinspection ResultOfMethodCallIgnored
            f96.delete();
            // noinspection ResultOfMethodCallIgnored
            f192.delete();
        }
    }

    @Test
    public void activeDeviceRemovedDuringStartingCaptureWakesLatchAndBumpsCaptureGen()
            throws Exception {
        RecordingEngine e = RecordingEngine.get();
        e.startNewSession(ctx, "InFlightCancel", 2, 48000);

        Field fStarting = RecordingEngine.class.getDeclaredField("startingCapture");
        fStarting.setAccessible(true);
        Field fPendingBt = RecordingEngine.class.getDeclaredField("pendingHandshakeDeviceId");
        fPendingBt.setAccessible(true);
        Field fCapGen = RecordingEngine.class.getDeclaredField("captureGen");
        fCapGen.setAccessible(true);
        Field fLatchRef = RecordingEngine.class.getDeclaredField("activeSettleLatch");
        fLatchRef.setAccessible(true);

        CountDownLatch settleLatch = new CountDownLatch(1);
        @SuppressWarnings("unchecked")
        AtomicReference<CountDownLatch> latchRef =
                (AtomicReference<CountDownLatch>) fLatchRef.get(e);
        try {
            long genBefore = fCapGen.getLong(e);
            fStarting.setBoolean(e, true);
            fPendingBt.setInt(e, 777);
            latchRef.set(settleLatch);

            boolean matched = e.onActiveInputDeviceRemoved(
                    ctx, 777, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, "In-Flight BT Mic");

            assertTrue("Pending BT handshake device removal must match", matched);
            assertEquals("Active settle latch must be woken immediately",
                    0L, settleLatch.getCount());
            assertTrue("captureGen must increment to cancel in-flight start",
                    fCapGen.getLong(e) > genBefore);
        } finally {
            latchRef.set(null);
            fStarting.setBoolean(e, false);
            fPendingBt.setInt(e, AudioInputDevice.AUTO_DEVICE_ID);
            e.abortAndDelete();
        }
    }

    @Test
    public void setLiveInputGainDbClampsToSupportedRange() throws Exception {
        RecordingEngine e = RecordingEngine.get();
        Field fGain = RecordingEngine.class.getDeclaredField("liveGainDb");
        fGain.setAccessible(true);
        try {
            e.setLiveInputGainDb(-50.0f);
            assertEquals(AudioInputCatalog.MIN_GAIN_DB, fGain.getFloat(e), 0.001f);

            e.setLiveInputGainDb(50.0f);
            assertEquals(AudioInputCatalog.MAX_GAIN_DB, fGain.getFloat(e), 0.001f);

            e.setLiveInputGainDb(6.5f);
            assertEquals(6.5f, fGain.getFloat(e), 0.001f);
        } finally {
            e.setLiveInputGainDb(0.0f);
        }
    }

    @Test
    public void bluetoothEscalationAbortsWhenCallOrExternalCommIsActive() throws Exception {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        int origMode = am.getMode();
        Field fTok = HardwareApiManager.class.getDeclaredField("routingToken");
        fTok.setAccessible(true);
        long curToken = fTok.getLong(HardwareApiManager.get());
        AudioDeviceInfo btDev = AudioDeviceInfoBuilder.newBuilder()
                .setType(AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
                .build();
        HardwareApiManager.BtRouteSession dummySession =
                new HardwareApiManager.BtRouteSession(btDev, null, curToken);
        try {
            am.setMode(AudioManager.MODE_IN_CALL);
            assertEquals(HardwareApiManager.EscalationResult.ABORT_CALL_ACTIVE,
                    HardwareApiManager.get().escalateBluetoothToCommunicationMode(
                            ctx, am, dummySession, 50L, () -> true));
            assertEquals("Mode must remain untouched on active call",
                    AudioManager.MODE_IN_CALL, am.getMode());

            am.setMode(AudioManager.MODE_RINGTONE);
            assertEquals(HardwareApiManager.EscalationResult.ABORT_CALL_ACTIVE,
                    HardwareApiManager.get().escalateBluetoothToCommunicationMode(
                            ctx, am, dummySession, 50L, () -> true));
            assertEquals(AudioManager.MODE_RINGTONE, am.getMode());

            am.setMode(AudioManager.MODE_IN_COMMUNICATION);
            assertEquals(HardwareApiManager.EscalationResult.ABORT_CALL_ACTIVE,
                    HardwareApiManager.get().escalateBluetoothToCommunicationMode(
                            ctx, am, dummySession, 50L, () -> true));
            assertEquals(AudioManager.MODE_IN_COMMUNICATION, am.getMode());
        } finally {
            am.setMode(origMode);
        }
    }

    @Test
    public void recordingServiceIsCallActiveRespectsTakeOneOwnedCommunicationMode()
            throws Exception {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        int origMode = am.getMode();
        Field fOwned = HardwareApiManager.class.getDeclaredField("takeOneOwnedCommunicationMode");
        fOwned.setAccessible(true);
        try {
            am.setMode(AudioManager.MODE_IN_COMMUNICATION);
            fOwned.setBoolean(HardwareApiManager.get(), false);
            assertTrue("External MODE_IN_COMMUNICATION must report call active",
                    RecordingService.isCallActive(ctx));

            fOwned.setBoolean(HardwareApiManager.get(), true);
            assertFalse("TakeOne-owned MODE_IN_COMMUNICATION must not self-detect as call active",
                    RecordingService.isCallActive(ctx));
        } finally {
            fOwned.setBoolean(HardwareApiManager.get(), false);
            am.setMode(origMode);
        }
    }

    @Test
    public void setLiveInputGainDbSanitizesNonFiniteValuesToDefault() throws Exception {
        RecordingEngine e = RecordingEngine.get();
        Field fGain = RecordingEngine.class.getDeclaredField("liveGainDb");
        fGain.setAccessible(true);
        try {
            e.setLiveInputGainDb(Float.NaN);
            assertEquals(AudioInputCatalog.DEFAULT_GAIN_DB, fGain.getFloat(e), 0.001f);
            e.setLiveInputGainDb(Float.POSITIVE_INFINITY);
            assertEquals(AudioInputCatalog.DEFAULT_GAIN_DB, fGain.getFloat(e), 0.001f);
        } finally {
            e.setLiveInputGainDb(0.0f);
        }
    }

    @Test
    public void seamlessUnplugFallbackRefuses96kHzAndTransitionsToPausedPreservingWavHeader()
            throws Exception {
        RecordingEngine e = RecordingEngine.get();
        e.startNewSession(ctx, "Take96Unplug", 2, 96000);
        ProEntitlementManager proMgr = ProEntitlementManager.get(ctx);
        Field fProState = ProEntitlementManager.class.getDeclaredField("state");
        fProState.setAccessible(true);
        Object origProState = fProState.get(proMgr);
        Field fSelectedId = RecordingEngine.class.getDeclaredField("activeSelectedDeviceId");
        fSelectedId.setAccessible(true);
        Field fRaf = RecordingEngine.class.getDeclaredField("raf");
        fRaf.setAccessible(true);
        Field fCapThread = RecordingEngine.class.getDeclaredField("capThread");
        fCapThread.setAccessible(true);
        AudioInputCatalog catalog = AudioInputCatalog.get(ctx);
        CountDownLatch disconnectLatch = new CountDownLatch(1);
        AtomicReference<Boolean> seamlessFlag = new AtomicReference<>();
        AudioInputCatalog.Listener listener = new AudioInputCatalog.Listener() {
            @Override
            public void onDevicesChanged(List<AudioInputDevice> devices,
                                         AudioInputDevice resolvedSelected) {}

            @Override
            public void onActiveDeviceDisconnected(AudioInputDevice device,
                                                   boolean seamlessSwitched,
                                                   long pausedAtMs) {
                seamlessFlag.set(seamlessSwitched);
                disconnectLatch.countDown();
            }
        };
        catalog.addListener(listener);
        try {
            fProState.set(proMgr, ProEntitlementManager.EntitlementState.ACTIVE_LIFETIME);
            assertTrue(proMgr.isPro());
            catalog.setSeamlessUnplugFallbackEnabled(true, true);

            // Seed 1 second of 96 kHz stereo PCM float data and mark session RECORDING on USB id 42.
            long payloadBytes = 96000L * 2 * 4;
            try (RandomAccessFile seed = new RandomAccessFile(e.rawFile, "rw")) {
                seed.setLength(0);
                seed.write(RecordingEngine.wavHeader(2, 96000, payloadBytes));
                seed.write(new byte[(int) payloadBytes]);
            }
            e.dataBytes = payloadBytes;
            RandomAccessFile activeRaf = new RandomAccessFile(e.rawFile, "rw");
            fRaf.set(e, activeRaf);
            fCapThread.set(e, new Thread(() -> {}));
            fSelectedId.setInt(e, 42);
            e.state = RecordingEngine.State.RECORDING;

            AudioInputDevice usbMic = new AudioInputDevice.Builder()
                    .setDeviceId(42)
                    .setAndroidDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE)
                    .setCategory(AudioInputDevice.Category.USB_INTERFACE)
                    .setDisplayName("USB 96k Interface")
                    .setSupportedSampleRates(new int[]{48000, 96000})
                    .setSupportedChannelCounts(new int[]{1, 2})
                    .build();

            assertTrue("Active USB unplug must match active session",
                    e.onActiveInputDeviceRemoved(ctx, usbMic));
            long deadline = System.currentTimeMillis() + 5000L;
            while (disconnectLatch.getCount() > 0 && System.currentTimeMillis() < deadline) {
                org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
                if (disconnectLatch.getCount() > 0) {
                    Thread.sleep(20L);
                }
            }
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
            assertEquals("Disconnect callback must fire on main looper",
                    0L, disconnectLatch.getCount());
            assertEquals("96 kHz session must refuse seamless fallback",
                    Boolean.FALSE, seamlessFlag.get());
            assertEquals("96 kHz unplug must transition cleanly to PAUSED",
                    RecordingEngine.State.PAUSED, e.state);
            Dsp.WavHeader header = Dsp.parseWavHeader(e.rawFile);
            assertEquals("WAV header must preserve 96 kHz sample rate", 96000, header.sampleRate);
            assertEquals("WAV header must preserve stereo channel count", 2, header.channels);
        } finally {
            catalog.removeListener(listener);
            fProState.set(proMgr, origProState);
            e.abortAndDelete();
        }
    }

    @Test
    public void pauseCapturePreemptingSwitchingDeviceIncrementsGenTransitionsToPausedAndClearsFlags()
            throws Exception {
        RecordingEngine e = RecordingEngine.get();
        e.startNewSession(ctx, "TakePausePreempt", 1, 48000);
        Field fCaptureGen = RecordingEngine.class.getDeclaredField("captureGen");
        fCaptureGen.setAccessible(true);
        Field fSwitching = RecordingEngine.class.getDeclaredField("switchingDevice");
        fSwitching.setAccessible(true);
        Field fSwitchingGen = RecordingEngine.class.getDeclaredField("switchingDeviceGen");
        fSwitchingGen.setAccessible(true);
        Field fRaf = RecordingEngine.class.getDeclaredField("raf");
        fRaf.setAccessible(true);
        try {
            long genBefore = fCaptureGen.getLong(e);
            RandomAccessFile activeRaf = new RandomAccessFile(e.rawFile, "rw");
            fRaf.set(e, activeRaf);
            e.state = RecordingEngine.State.RECORDING;
            fSwitching.setBoolean(e, true);
            fSwitchingGen.setLong(e, genBefore);

            e.pauseCapture();

            long genAfter = fCaptureGen.getLong(e);
            assertTrue("pauseCapture preempting switch must increment captureGen",
                    genAfter > genBefore);
            assertEquals("pauseCapture preempting switch must transition to PAUSED",
                    RecordingEngine.State.PAUSED, e.state);
            assertFalse("switchingDevice must be cleared after pauseCapture preemption",
                    fSwitching.getBoolean(e));
            assertEquals("switchingDeviceGen must be reset to -1L after pauseCapture preemption",
                    -1L, fSwitchingGen.getLong(e));
        } finally {
            e.abortAndDelete();
        }
    }

    @Test
    public void updateEmptySessionChannelsRejectsNonEmptyOrSubSession() throws Exception {
        RecordingEngine e = RecordingEngine.get();
        e.startNewSession(ctx, "TakeChLock", 1, 48000);
        try {
            assertTrue("Empty top-level session must allow channel update",
                    e.updateEmptySessionChannels(2));
            assertEquals(2, e.channels);

            e.dataBytes = 4096L;
            assertFalse("Non-empty session must reject channel mutation",
                    e.updateEmptySessionChannels(1));
            assertEquals(2, e.channels);

            e.dataBytes = 0L;
            Field fParent = RecordingEngine.class.getDeclaredField("parentRawFile");
            fParent.setAccessible(true);
            fParent.set(e, new java.io.File(ctx.getCacheDir(), "parent.raw"));
            assertFalse("Sub-session must reject channel mutation even when dataBytes == 0",
                    e.updateEmptySessionChannels(1));
            assertEquals(2, e.channels);
        } finally {
            e.abortAndDelete();
        }
    }

    @Test
    public void seamlessFallback48kThreadStillAliveResetsMeterPeaksAndTransitionsToPaused()
            throws Exception {
        RecordingEngine e = RecordingEngine.get();
        e.startNewSession(ctx, "TakeSeamless48k", 1, 48000);
        Field fRaf = RecordingEngine.class.getDeclaredField("raf");
        fRaf.setAccessible(true);
        Field fCapThread = RecordingEngine.class.getDeclaredField("capThread");
        fCapThread.setAccessible(true);
        Field fPrePeak = RecordingEngine.class.getDeclaredField("lastPreFaderPeak");
        fPrePeak.setAccessible(true);
        Field fPostPeak = RecordingEngine.class.getDeclaredField("lastPostFaderPeak");
        fPostPeak.setAccessible(true);
        Field fClip = RecordingEngine.class.getDeclaredField("clipping");
        fClip.setAccessible(true);
        Field fGen = RecordingEngine.class.getDeclaredField("captureGen");
        fGen.setAccessible(true);
        java.lang.reflect.Method mSeamless = RecordingEngine.class.getDeclaredMethod(
                "performSeamlessFallbackToBuiltIn",
                Context.class, AudioInputDevice.class, boolean.class, long.class);
        mSeamless.setAccessible(true);

        final java.util.concurrent.CountDownLatch releaseStuck = new java.util.concurrent.CountDownLatch(1);
        Thread stuckCap = new Thread(() -> {
            try {
                releaseStuck.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                try {
                    releaseStuck.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ignored2) {}
            }
        }, "test-stuck-cap");
        try {
            fRaf.set(e, new RandomAccessFile(e.rawFile, "rw"));
            e.state = RecordingEngine.State.RECORDING;
            fPrePeak.setFloat(e, 1.0f);
            fPostPeak.setFloat(e, 0.99f);
            fClip.setBoolean(e, true);
            stuckCap.start();
            fCapThread.set(e, stuckCap);

            AudioInputDevice removedUsb = new AudioInputDevice.Builder()
                    .setDeviceId(77)
                    .setAndroidDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE)
                    .setCategory(AudioInputDevice.Category.USB_INTERFACE)
                    .setDisplayName("USB Mic 48k")
                    .build();
            mSeamless.invoke(e, ctx, removedUsb, false, fGen.getLong(e));

            assertEquals("Stuck capture thread must abort seamless switch into PAUSED",
                    RecordingEngine.State.PAUSED, e.state);
            assertEquals(0f, fPrePeak.getFloat(e), 1e-6f);
            assertEquals(0f, fPostPeak.getFloat(e), 1e-6f);
            assertFalse("clipping must be reset on seamless fallback abort", fClip.getBoolean(e));
        } finally {
            releaseStuck.countDown();
            stuckCap.join(500);
            e.abortAndDelete();
        }
    }

    @Test
    public void seamlessFallback48kHappyPathAppliesBoundaryFadeAndRespawnsRecording()
            throws Exception {
        RecordingEngine e = RecordingEngine.get();
        e.startNewSession(ctx, "TakeSeamlessHappy48k", 1, 48000);
        int fadeN = Dsp.crossfadeFrameCount(48000);
        int totalFrames = fadeN + 512;
        float[] samples = new float[totalFrames];
        java.util.Arrays.fill(samples, 0.8f);
        try (RandomAccessFile initRaf = new RandomAccessFile(e.rawFile, "rw")) {
            initRaf.seek(0);
            initRaf.write(RecordingEngine.wavHeader(1, 48000, totalFrames * 4L));
            initRaf.seek(44);
            Dsp.writeFloatsLE(initRaf, samples, 0, samples.length);
        }

        Field fRaf = RecordingEngine.class.getDeclaredField("raf");
        fRaf.setAccessible(true);
        Field fCapThread = RecordingEngine.class.getDeclaredField("capThread");
        fCapThread.setAccessible(true);
        Field fGen = RecordingEngine.class.getDeclaredField("captureGen");
        fGen.setAccessible(true);
        Field fCursor = RecordingEngine.class.getDeclaredField("cursorFrame");
        fCursor.setAccessible(true);
        Field fPunchIn = RecordingEngine.class.getDeclaredField("punchInFadeBuf");
        fPunchIn.setAccessible(true);
        java.lang.reflect.Method mSeamless = RecordingEngine.class.getDeclaredMethod(
                "performSeamlessFallbackToBuiltIn",
                Context.class, AudioInputDevice.class, boolean.class, long.class);
        mSeamless.setAccessible(true);

        final CountDownLatch stopLatch = new CountDownLatch(1);
        final java.util.concurrent.atomic.AtomicInteger openedCount =
                new java.util.concurrent.atomic.AtomicInteger(0);
        RecordingEngine.testRecorderFactory = (src, sr, chCfg, enc, bufSize) -> {
            openedCount.incrementAndGet();
            return new android.media.AudioRecord(src, sr, chCfg, enc, Math.max(4096, bufSize)) {
                private volatile boolean rec = false;
                @Override public int getState() { return STATE_INITIALIZED; }
                @Override public void startRecording() { rec = true; }
                @Override public int getRecordingState() {
                    return rec ? RECORDSTATE_RECORDING : RECORDSTATE_STOPPED;
                }
                @Override public void stop() { rec = false; stopLatch.countDown(); }
                @Override public void release() { rec = false; stopLatch.countDown(); }
                @Override public int read(float[] audioData, int offsetInFloats,
                                          int sizeInFloats, int readMode) {
                    try { stopLatch.await(20, java.util.concurrent.TimeUnit.MILLISECONDS); }
                    catch (InterruptedException ignored) {}
                    return 0;
                }
                @Override public int read(short[] audioData, int offsetInShorts, int sizeInShorts) {
                    try { stopLatch.await(20, java.util.concurrent.TimeUnit.MILLISECONDS); }
                    catch (InterruptedException ignored) {}
                    return 0;
                }
                @Override public boolean setPreferredDevice(AudioDeviceInfo deviceInfo) { return true; }
                @Override public AudioDeviceInfo getRoutedDevice() { return null; }
                @Override public void addOnRoutingChangedListener(
                        android.media.AudioRouting.OnRoutingChangedListener listener,
                        android.os.Handler handler) {}
                @Override public void removeOnRoutingChangedListener(
                        android.media.AudioRouting.OnRoutingChangedListener listener) {}
            };
        };

        try {
            e.dataBytes = totalFrames * 4L;
            fCursor.setLong(e, totalFrames);
            fRaf.set(e, new RandomAccessFile(e.rawFile, "rw"));
            e.state = RecordingEngine.State.RECORDING;
            Thread finishedThread = new Thread(() -> {}, "test-finished-cap");
            finishedThread.start();
            finishedThread.join(500);
            fCapThread.set(e, finishedThread);

            AudioInputDevice removedUsb = new AudioInputDevice.Builder()
                    .setDeviceId(88)
                    .setAndroidDeviceType(AudioDeviceInfo.TYPE_USB_DEVICE)
                    .setCategory(AudioInputDevice.Category.USB_INTERFACE)
                    .setDisplayName("USB Mic Happy")
                    .build();

            long gen = fGen.getLong(e);
            // Stale generation must be ignored without reopening.
            mSeamless.invoke(e, ctx, removedUsb, false, gen - 1L);
            assertEquals("Stale triggerGen must not reopen recorder", 0, openedCount.get());

            // Matching generation must fade tail, arm punchInFadeBuf, reopen, and preserve RECORDING.
            mSeamless.invoke(e, ctx, removedUsb, false, gen);
            assertEquals("Happy-path 48 kHz seamless switch must preserve State.RECORDING",
                    RecordingEngine.State.RECORDING, e.state);
            assertEquals("Built-in recorder should be reopened once", 1, openedCount.get());
            Thread respawned = (Thread) fCapThread.get(e);
            assertTrue("Respawned capture thread must be alive",
                    respawned != null && respawned != finishedThread && respawned.isAlive());
            float[] fadeInBuf = (float[]) fPunchIn.get(e);
            assertTrue("punchInFadeBuf must be armed for boundary fade-in",
                    fadeInBuf != null && fadeInBuf.length == fadeN);

            // Verify WAV tail boundary fade-out was written in place before respawn.
            try (RandomAccessFile verifyRaf = new RandomAccessFile(e.rawFile, "r")) {
                byte[] tailBytes = new byte[totalFrames * 4];
                verifyRaf.seek(44);
                verifyRaf.readFully(tailBytes);
                float[] actual = new float[totalFrames];
                java.nio.ByteBuffer.wrap(tailBytes)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        .asFloatBuffer().get(actual);
                assertEquals("Pre-fade sample must remain untouched at 0.8f",
                        0.8f, actual[totalFrames - fadeN - 1], 1e-4f);
                assertTrue("Final boundary sample must be faded near 0 (was "
                                + actual[totalFrames - 1] + ")",
                        actual[totalFrames - 1] < 0.05f);
            }
        } finally {
            stopLatch.countDown();
            RecordingEngine.testRecorderFactory = null;
            e.abortAndDelete();
        }
    }
}
