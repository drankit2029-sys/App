package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRouting;
import android.media.AudioTrack;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.AudioDeviceInfoBuilder;
import org.robolectric.util.ReflectionHelpers;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Deterministic Robolectric unit tests for {@link InputMonitorEngine} using its
 * package-private {@link InputMonitorEngine.TrackFactory} seam:
 * <ul>
 *   <li>Muted start when {@code getRoutedDevice()} initially returns {@code null}</li>
 *   <li>250 ms activation timeout kill-switch when no safe output device routes</li>
 *   <li>Safe-device unmute when routed to wired headphones or USB headset</li>
 *   <li>{@code ACTION_AUDIO_BECOMING_NOISY} off-main-thread kill-switch</li>
 *   <li>Two-phase teardown with deferred consumer {@code release()}</li>
 * </ul>
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class InputMonitorEngineTest {

    private Context ctx;
    private AudioManager am;
    private int nextDeviceId;
    private final List<InputMonitorEngine> startedEngines = new ArrayList<>();
    private final List<FakeAudioTrack> createdTracks = new ArrayList<>();

    @Before
    public void setUp() {
        nextDeviceId = 500;
        ctx = ApplicationProvider.getApplicationContext();
        am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        HardwareApiManager.setTestSdkIntOverride(-1);
        startedEngines.clear();
        createdTracks.clear();
    }

    @After
    public void tearDown() {
        for (FakeAudioTrack track : createdTracks) {
            track.unblockWrite();
        }
        for (InputMonitorEngine engine : startedEngines) {
            try {
                engine.stop();
            } catch (Throwable ignored) {}
        }
        startedEngines.clear();
        createdTracks.clear();
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        HardwareApiManager.setTestSdkIntOverride(-1);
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
                            ReflectionHelpers.ClassParameter.from(int.class, nextDeviceId++));
                    ReflectionHelpers.setField(port, "mHandle", handle);
                } catch (ClassNotFoundException e) {
                    throw new RuntimeException(e);
                }
            } else {
                ReflectionHelpers.setField(handle, "mId", nextDeviceId++);
            }
        }
        return dev;
    }

    private InputMonitorEngine createEngine(@NonNull FloatRingBuffer ring,
                                            int sessionSampleRate,
                                            int channels,
                                            @NonNull AudioDeviceInfo targetOut,
                                            @Nullable InputMonitorEngine.MonitorKillListener listener,
                                            @NonNull FakeAudioTrack fakeTrack) {
        createdTracks.add(fakeTrack);
        InputMonitorEngine engine = new InputMonitorEngine(
                ctx, am, ring, sessionSampleRate, channels, targetOut, listener,
                (sr, ch, bufBytes) -> fakeTrack);
        startedEngines.add(engine);
        return engine;
    }

    private static boolean awaitCondition(long timeoutMs, BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle();
            if (condition.getAsBoolean()) {
                return true;
            }
            Thread.sleep(15);
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        return condition.getAsBoolean();
    }

    private interface BooleanSupplier {
        boolean getAsBoolean();
    }

    /**
     * Deterministic test double for {@link AudioTrack} capturing volume, routing,
     * lifecycle calls, listener removal order, and optional blocking-write simulation.
     */
    private static final class FakeAudioTrack extends AudioTrack {
        volatile AudioDeviceInfo routedDevice;
        volatile AudioDeviceInfo preferredDevice;
        volatile float lastVolume = -1f;
        volatile AudioRouting.OnRoutingChangedListener routingListener;
        volatile Handler routingHandler;

        final AtomicInteger playCount = new AtomicInteger(0);
        final AtomicInteger pauseCount = new AtomicInteger(0);
        final AtomicInteger flushCount = new AtomicInteger(0);
        final AtomicInteger stopCount = new AtomicInteger(0);
        final AtomicInteger removeListenerCount = new AtomicInteger(0);
        final AtomicBoolean released = new AtomicBoolean(false);
        final AtomicBoolean listenerRemovedBeforeRelease = new AtomicBoolean(false);
        final CountDownLatch releaseLatch = new CountDownLatch(1);

        // Optional blocking-write controls for deferred consumer release verification
        private final AtomicBoolean blockBlockingWrites = new AtomicBoolean(false);
        private final AtomicBoolean allowWriteExit = new AtomicBoolean(false);
        final CountDownLatch blockingWriteEntered = new CountDownLatch(1);
        private final CountDownLatch blockingWriteRelease = new CountDownLatch(1);

        FakeAudioTrack(int sampleRate, int channels, @Nullable AudioDeviceInfo initialRoute) {
            super(
                    new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build(),
                    new AudioFormat.Builder()
                            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(channels == 2
                                    ? AudioFormat.CHANNEL_OUT_STEREO
                                    : AudioFormat.CHANNEL_OUT_MONO)
                            .build(),
                    4096,
                    AudioTrack.MODE_STREAM,
                    0);
            this.routedDevice = initialRoute;
        }

        void enableBlockingWriteHold() {
            allowWriteExit.set(false);
            blockBlockingWrites.set(true);
        }

        void unblockWrite() {
            allowWriteExit.set(true);
            blockBlockingWrites.set(false);
            blockingWriteRelease.countDown();
        }

        void triggerRoutingChanged(@Nullable AudioDeviceInfo newRoute) {
            this.routedDevice = newRoute;
            AudioRouting.OnRoutingChangedListener l = this.routingListener;
            Handler h = this.routingHandler;
            if (l != null) {
                if (h != null) {
                    h.post(() -> l.onRoutingChanged(this));
                } else {
                    l.onRoutingChanged(this);
                }
            }
        }

        @Override
        public int getState() {
            return AudioTrack.STATE_INITIALIZED;
        }

        @Override
        public boolean setPreferredDevice(AudioDeviceInfo deviceInfo) {
            this.preferredDevice = deviceInfo;
            return true;
        }

        @Override
        public AudioDeviceInfo getRoutedDevice() {
            return routedDevice;
        }

        @Override
        public int setVolume(float gain) {
            this.lastVolume = gain;
            return AudioTrack.SUCCESS;
        }

        @Override
        public void addOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener listener,
                                                Handler handler) {
            this.routingListener = listener;
            this.routingHandler = handler;
        }

        @Override
        public void removeOnRoutingChangedListener(AudioRouting.OnRoutingChangedListener listener) {
            if (listener != null) {
                removeListenerCount.incrementAndGet();
                if (this.routingListener == listener) {
                    this.routingListener = null;
                }
            }
        }

        @Override
        public void play() {
            playCount.incrementAndGet();
        }

        @Override
        public void pause() {
            pauseCount.incrementAndGet();
        }

        @Override
        public void flush() {
            flushCount.incrementAndGet();
        }

        @Override
        public void stop() {
            stopCount.incrementAndGet();
        }

        @Override
        public void release() {
            if (released.compareAndSet(false, true)) {
                listenerRemovedBeforeRelease.set(removeListenerCount.get() > 0);
                releaseLatch.countDown();
            }
        }

        @Override
        public int write(@NonNull float[] audioData, int offsetInFloats,
                         int sizeInFloats, int writeMode) {
            if (writeMode == AudioTrack.WRITE_BLOCKING && blockBlockingWrites.get()) {
                blockingWriteEntered.countDown();
                long deadline = System.currentTimeMillis() + 3000L;
                while (!allowWriteExit.get() && System.currentTimeMillis() < deadline) {
                    try {
                        long rem = deadline - System.currentTimeMillis();
                        if (rem > 0) {
                            blockingWriteRelease.await(rem, TimeUnit.MILLISECONDS);
                        }
                    } catch (InterruptedException ignored) {
                        // Simulate native AudioTrack.write() that ignores Java thread interrupt
                        // until AudioTrack stop/unblock completes.
                    }
                }
                return sizeInFloats;
            }
            return sizeInFloats;
        }
    }

    @Test
    public void mutedStartWhenRoutedDeviceReturnsNull() {
        AudioDeviceInfo headphones = deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES);
        FakeAudioTrack track = new FakeAudioTrack(48000, 1, null);
        FloatRingBuffer ring = new FloatRingBuffer(48000, 1);

        InputMonitorEngine engine = createEngine(ring, 48000, 1, headphones, null, track);
        assertTrue("start() must succeed when targetOut is safe", engine.start());
        assertEquals(headphones, track.preferredDevice);
        assertEquals(1, track.playCount.get());
        assertEquals("track must start muted when getRoutedDevice() is null",
                0f, track.lastVolume, 1e-6f);
        assertFalse("engine must stay muted until a safe route activates", engine.isUnmuted());
        assertFalse("engine must remain running while awaiting activation", engine.isStopped());

        engine.stop();
        assertTrue(engine.isStopped());
        assertTrue(track.released.get());
    }

    @Test
    public void activationTimeoutKillSwitchWhenNoSafeDeviceRoutes() throws Exception {
        AudioDeviceInfo headphones = deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES);
        FakeAudioTrack track = new FakeAudioTrack(48000, 1, null);
        FloatRingBuffer ring = new FloatRingBuffer(48000, 1);

        AtomicReference<String> killReason = new AtomicReference<>();
        CountDownLatch killLatch = new CountDownLatch(1);

        InputMonitorEngine engine = createEngine(ring, 48000, 1, headphones, reason -> {
            killReason.set(reason);
            killLatch.countDown();
        }, track);

        assertTrue(engine.start());
        assertFalse(engine.isUnmuted());

        // 250 ms activation timeout must fire kill-switch because getRoutedDevice() stays null.
        android.os.HandlerThread cbThread = ReflectionHelpers.getField(engine, "monitorHandlerThread");
        if (cbThread != null && cbThread.getLooper() != null) {
            Shadows.shadowOf(cbThread.getLooper()).idleFor(300L, TimeUnit.MILLISECONDS);
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle();
        boolean killed = awaitCondition(2500L,
                () -> engine.isStopped() && killLatch.getCount() == 0 && track.released.get());
        assertTrue("activation timeout must kill monitoring and release track", killed);
        assertFalse("engine must never unmute when no safe device routed", engine.isUnmuted());
        assertEquals(0f, track.lastVolume, 1e-6f);
        assertNotNull("kill listener must receive a reason", killReason.get());
        assertTrue("kill reason should mention safe route activation",
                killReason.get().toLowerCase().contains("route"));
        assertTrue("routing listener must be removed before release()",
                track.listenerRemovedBeforeRelease.get());
    }

    @Test
    public void safeDeviceUnmuteWhenRoutedToWiredHeadphonesAndUsbHeadset() throws Exception {
        // 1. Immediate safe route on start() with wired headphones.
        AudioDeviceInfo wired = deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES);
        FakeAudioTrack wiredTrack = new FakeAudioTrack(48000, 2, wired);
        FloatRingBuffer ring1 = new FloatRingBuffer(48000, 2);

        InputMonitorEngine wiredEngine = createEngine(ring1, 48000, 2, wired, null, wiredTrack);
        assertTrue(wiredEngine.start());
        assertTrue("immediate safe wired route must unmute", wiredEngine.isUnmuted());
        assertEquals(1f, wiredTrack.lastVolume, 1e-6f);
        assertFalse(wiredEngine.isStopped());
        wiredEngine.stop();

        // 2. Deferred safe route via OnRoutingChangedListener with USB headset.
        AudioDeviceInfo usbHeadset = deviceOfType(AudioDeviceInfo.TYPE_USB_HEADSET);
        FakeAudioTrack usbTrack = new FakeAudioTrack(48000, 2, null);
        FloatRingBuffer ring2 = new FloatRingBuffer(48000, 2);

        InputMonitorEngine usbEngine = createEngine(ring2, 48000, 2, usbHeadset, null, usbTrack);
        assertTrue(usbEngine.start());
        assertFalse("must start muted when initial route is null", usbEngine.isUnmuted());
        assertEquals(0f, usbTrack.lastVolume, 1e-6f);

        usbTrack.triggerRoutingChanged(usbHeadset);
        boolean unmuted = awaitCondition(1500L, usbEngine::isUnmuted);
        assertTrue("safe USB headset routing callback must unmute engine", unmuted);
        assertEquals(1f, usbTrack.lastVolume, 1e-6f);
        assertFalse(usbEngine.isStopped());
        usbEngine.stop();
    }

    @Test
    public void actionAudioBecomingNoisyTriggersKillSwitch() throws Exception {
        AudioDeviceInfo wired = deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES);
        FakeAudioTrack track = new FakeAudioTrack(48000, 1, wired);
        FloatRingBuffer ring = new FloatRingBuffer(48000, 1);

        AtomicReference<String> killReason = new AtomicReference<>();
        CountDownLatch killLatch = new CountDownLatch(1);

        InputMonitorEngine engine = createEngine(ring, 48000, 1, wired, reason -> {
            killReason.set(reason);
            killLatch.countDown();
        }, track);

        assertTrue(engine.start());
        assertTrue(engine.isUnmuted());
        assertEquals(1f, track.lastVolume, 1e-6f);

        ctx.sendBroadcast(new Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY));

        boolean killed = awaitCondition(2500L,
                () -> engine.isStopped() && killLatch.getCount() == 0 && track.released.get());
        assertTrue("ACTION_AUDIO_BECOMING_NOISY must trigger kill-switch and release track", killed);
        assertEquals(0f, track.lastVolume, 1e-6f);
        assertTrue("track.stop() must be called on kill-switch", track.stopCount.get() >= 1);
        assertEquals("Headphones disconnected", killReason.get());
        assertTrue("routing listener must be removed before release()",
                track.listenerRemovedBeforeRelease.get());
    }

    @Test
    public void twoPhaseTeardownWithDeferredConsumerRelease() throws Exception {
        AudioDeviceInfo wired = deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES);
        FakeAudioTrack track = new FakeAudioTrack(48000, 1, wired);
        track.enableBlockingWriteHold();
        FloatRingBuffer ring = new FloatRingBuffer(48000, 1);

        InputMonitorEngine engine = createEngine(ring, 48000, 1, wired, null, track);
        assertTrue(engine.start());

        // Feed audio frames so consumerLoop enters blocking AudioTrack.write().
        float[] burst = new float[256];
        for (int i = 0; i < burst.length; i++) {
            burst[i] = 0.25f;
        }
        assertEquals(256, ring.offer(burst, 0, 256));
        assertTrue("consumer thread must enter WRITE_BLOCKING",
                track.blockingWriteEntered.await(2, TimeUnit.SECONDS));

        // Phase 1: immediate non-blocking mute/pause/flush/stop without releasing.
        engine.stopPhase1();
        assertTrue(engine.isStopped());
        assertEquals(0f, track.lastVolume, 1e-6f);
        assertEquals(1, track.pauseCount.get());
        assertEquals(1, track.flushCount.get());
        assertEquals(1, track.stopCount.get());
        assertFalse("Phase 1 must not release track", track.released.get());

        // Phase 2: join times out (500 ms) while consumer is still inside write();
        // must remove routing listener and defer track.release() to consumer finally block.
        engine.stopPhase2();
        assertTrue("Phase 2 must remove routing listener before deferring release",
                track.removeListenerCount.get() >= 1);
        assertFalse("Phase 2 must defer release() while consumer thread has not exited",
                track.released.get());

        // Unblock consumer write: consumer finally block must now release the track.
        track.unblockWrite();
        assertTrue("consumer finally block must execute deferred release()",
                track.releaseLatch.await(2, TimeUnit.SECONDS));
        assertTrue(track.released.get());
        assertTrue("routing listener must have been removed prior to release()",
                track.listenerRemovedBeforeRelease.get());
    }

    @Test
    public void floatRingBufferWraparoundOverrunAndClear() {
        // 48000 / 25 = 1920 -> clamped to min 2048 -> power of two 2048 frames (stereo = 4096 floats).
        FloatRingBuffer ring = new FloatRingBuffer(48000, 2);
        assertEquals(2048, ring.capacityFrames());
        assertEquals(2, ring.channels());
        assertEquals(0, ring.availableReadFrames());
        assertEquals(2048, ring.availableWriteFrames());

        // Write 1500 stereo frames, read 1000 frames -> advances read/write indices past halfway.
        float[] src = new float[1500 * 2];
        for (int i = 0; i < src.length; i++) src[i] = i + 1f;
        assertEquals(1500, ring.offer(src, 0, 1500));
        assertEquals(1500, ring.availableReadFrames());

        float[] dst = new float[1000 * 2];
        assertEquals(1000, ring.poll(dst, 0, 1000));
        for (int i = 0; i < dst.length; i++) {
            assertEquals(i + 1f, dst[i], 0.0f);
        }
        assertEquals(500, ring.availableReadFrames());
        assertEquals(1548, ring.availableWriteFrames());

        // Offer 1800 frames when only 1548 free -> wraps across capacityMask and drops 252 newest frames.
        float[] wrapSrc = new float[1800 * 2];
        for (int i = 0; i < wrapSrc.length; i++) wrapSrc[i] = 10000f + i;
        assertEquals(1548, ring.offer(wrapSrc, 0, 1800));
        assertEquals(252L, ring.overrunDrops());
        assertEquals(2048, ring.availableReadFrames());
        assertEquals(0, ring.availableWriteFrames());

        // Drain all 2048 frames and verify exact FIFO continuity across the wraparound boundary.
        float[] drained = new float[2048 * 2];
        assertEquals(2048, ring.poll(drained, 0, 2048));
        for (int i = 0; i < 500 * 2; i++) {
            assertEquals(1000 * 2 + i + 1f, drained[i], 0.0f);
        }
        for (int i = 0; i < 1548 * 2; i++) {
            assertEquals(10000f + i, drained[500 * 2 + i], 0.0f);
        }
        assertEquals(0, ring.availableReadFrames());

        // Verify clear() resets unread data to empty.
        assertEquals(100, ring.offer(src, 0, 100));
        assertEquals(100, ring.availableReadFrames());
        ring.clear();
        assertEquals(0, ring.availableReadFrames());
        assertEquals(2048, ring.availableWriteFrames());
    }

    @Test
    public void startReturnsFalseGracefullyWhenTrackFactoryThrows() {
        android.media.AudioDeviceInfo safeOut =
                org.robolectric.shadows.AudioDeviceInfoBuilder.newBuilder()
                        .setType(android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES).build();
        FloatRingBuffer ring = new FloatRingBuffer(48000, 1);
        InputMonitorEngine engine = new InputMonitorEngine(
                ctx,
                am,
                ring,
                48000,
                1,
                safeOut,
                reason -> {},
                (rate, ch, bytes) -> {
                    throw new IllegalArgumentException("Simulated HAL AudioTrack rejection");
                });
        assertFalse("Track factory exception must disable monitoring gracefully without throwing",
                engine.start());
    }

    @Test
    public void unsafeRuntimeRoutingCallbackTriggersKillSwitchAndReleasesTrack() throws Exception {
        AudioDeviceInfo wiredPhones = deviceOfType(AudioDeviceInfo.TYPE_WIRED_HEADPHONES);
        AudioDeviceInfo speaker = deviceOfType(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER);
        FakeAudioTrack track = new FakeAudioTrack(48000, 1, wiredPhones);
        FloatRingBuffer ring = new FloatRingBuffer(48000, 1);
        java.util.concurrent.atomic.AtomicBoolean killed = new java.util.concurrent.atomic.AtomicBoolean(false);
        InputMonitorEngine engine = createEngine(
                ring, 48000, 1, wiredPhones, reason -> killed.set(true), track);
        assertTrue(engine.start());
        assertTrue("Safe wired route should unmute", engine.isUnmuted());

        track.triggerRoutingChanged(speaker);
        boolean didKill = awaitCondition(1500L, () -> killed.get() && track.released.get());
        assertTrue("Unsafe TYPE_BUILTIN_SPEAKER route change must kill monitor and release track", didKill);
        assertTrue(engine.isStopped());
    }
}
