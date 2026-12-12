package com.takeone.studio;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRouting;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Feedback-safe low-latency live input monitor for TakeOne Pro.
 *
 * <p>Consumes float frames from a lock-free {@link FloatRingBuffer} on a
 * dedicated {@code THREAD_PRIORITY_URGENT_AUDIO} thread, resamples via a
 * pre-allocated {@link StreamingResampler} whenever {@code monitorRate != sessionSampleRate}
 * (strictly for headphone monitoring, never altering the recorded WAV), and
 * enforces a {@code < 10 ms} off-main-thread feedback kill-switch via
 * {@code AudioTrack.OnRoutingChangedListener} and {@code ACTION_AUDIO_BECOMING_NOISY}.
 *
 * <p>Teardown follows a strict two-phase contract behind {@code trackLock}:
 * Phase 1 (under {@code trackLock}) mutes, pauses, flushes, stops, and detaches
 * references without joining; Phase 2 (outside {@code trackLock}) joins
 * {@code consumerThread} (bounded 500 ms), removes the routing listener before
 * {@code release()}, unregisters the noisy receiver, and quits the handler thread.
 */
public final class InputMonitorEngine {

    public static final long ACTIVATION_TIMEOUT_MS = 250L;
    private static final long JOIN_TIMEOUT_MS = 500L;

    public interface MonitorKillListener {
        void onMonitoringKilled(@Nullable String reason);
    }

    /** Package-private factory hook for unit tests. */
    interface TrackFactory {
        @Nullable
        AudioTrack create(int sampleRate, int channels, int bufferBytes);
    }

    private final Context appContext;
    private final AudioManager audioManager;
    private final FloatRingBuffer ringBuffer;
    private final int sessionSampleRate;
    private final int channels;
    private final AudioDeviceInfo targetOut;
    @Nullable
    private final MonitorKillListener killListener;
    private final TrackFactory trackFactory;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private final Object trackLock = new Object();
    private final AtomicBoolean stopped = new AtomicBoolean(false);
    private final AtomicBoolean unmuted = new AtomicBoolean(false);
    private final AtomicBoolean killNotified = new AtomicBoolean(false);
    private final AtomicBoolean phase2Started = new AtomicBoolean(false);
    private final java.util.concurrent.CountDownLatch phase2DoneLatch =
            new java.util.concurrent.CountDownLatch(1);

    private HandlerThread monitorHandlerThread;
    private Handler monitorCallbackHandler;
    private AudioTrack monitorTrack;
    private AudioRouting.OnRoutingChangedListener routingListener;
    private BroadcastReceiver noisyReceiver;
    private boolean noisyRegistered = false;
    private Thread consumerThread;
    private int monitorRate;
    private volatile boolean lowLatencyActive;

    public boolean isLowLatencyActive() {
        return lowLatencyActive;
    }
    private int burstFrames;

    // Snapshotted in Phase 1 for Phase 2 teardown outside trackLock
    private AudioTrack teardownTrack;
    private AudioRouting.OnRoutingChangedListener teardownRoutingListener;
    private Thread teardownConsumerThread;
    private boolean deferReleaseToConsumer = false;
    private boolean consumerExited = false;

    private final Runnable activationTimeoutRunnable = () -> {
        if (stopped.get() || unmuted.get()) return;
        AudioDeviceInfo routed = null;
        synchronized (trackLock) {
            if (stopped.get() || unmuted.get()) return;
            if (monitorTrack != null) {
                try {
                    routed = monitorTrack.getRoutedDevice();
                } catch (Throwable ignored) {}
            }
        }
        if (routed != null && HardwareApiManager.get().isSafeMonitoringOutput(routed)) {
            unmuteIfStillSafeLocked(routed);
        } else {
            triggerKillSwitch("Safe headphone route did not activate");
        }
    };

    public InputMonitorEngine(@NonNull Context ctx,
                              @NonNull AudioManager am,
                              @NonNull FloatRingBuffer ringBuffer,
                              int sessionSampleRate,
                              int channels,
                              @NonNull AudioDeviceInfo targetOut,
                              @Nullable MonitorKillListener killListener) {
        this(ctx, am, ringBuffer, sessionSampleRate, channels, targetOut, killListener, null);
    }

    InputMonitorEngine(@NonNull Context ctx,
                       @NonNull AudioManager am,
                       @NonNull FloatRingBuffer ringBuffer,
                       int sessionSampleRate,
                       int channels,
                       @NonNull AudioDeviceInfo targetOut,
                       @Nullable MonitorKillListener killListener,
                       @Nullable TrackFactory trackFactory) {
        this.appContext = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        this.audioManager = am;
        this.ringBuffer = ringBuffer;
        this.sessionSampleRate = sessionSampleRate > 0
                ? sessionSampleRate : RecordingEngine.DEFAULT_SAMPLE_RATE;
        this.channels = Math.max(1, channels);
        this.targetOut = targetOut;
        this.killListener = killListener;
        this.trackFactory = trackFactory != null ? trackFactory : InputMonitorEngine::defaultCreateTrack;
    }

    /** Returns the recommended low-latency capture burst in [128, 256] frames. */
    public static int resolveLowLatencyBurstFrames(@Nullable AudioManager am) {
        int raw = parsePositiveIntProperty(am, AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER, 256);
        return Math.max(128, Math.min(256, raw));
    }

    /** Returns the platform's native output sample rate (defaulting to 48000 Hz). */
    public static int resolveNativeOutputSampleRate(@Nullable AudioManager am) {
        return parsePositiveIntProperty(am, AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE, 48000);
    }

    private static int parsePositiveIntProperty(@Nullable AudioManager am,
                                                @NonNull String key,
                                                int fallback) {
        if (am == null) return fallback;
        try {
            String val = am.getProperty(key);
            if (val != null) {
                int parsed = Integer.parseInt(val.trim());
                if (parsed > 0) return parsed;
            }
        } catch (Throwable ignored) {}
        return fallback;
    }

    @SuppressLint({"NewApi", "InlinedApi"})
    @Nullable
    private static AudioTrack defaultCreateTrack(int sampleRate, int channels, int bufferBytes) {
        int mask = channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO : AudioFormat.CHANNEL_OUT_MONO;
        int minBytes = AudioTrack.getMinBufferSize(sampleRate, mask, AudioFormat.ENCODING_PCM_FLOAT);
        if (minBytes <= 0) minBytes = Math.max(4096, bufferBytes);
        int finalBytes = Math.max(minBytes, bufferBytes);

        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioFormat fmt = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(sampleRate)
                .setChannelMask(mask)
                .build();

        if (HardwareApiManager.sdkInt() >= Build.VERSION_CODES.O) {
            try {
                return new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(finalBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build();
            } catch (Throwable ignored) {}
        }
        try {
            return new AudioTrack(attrs, fmt, finalBytes, AudioTrack.MODE_STREAM, 0);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Starts live input monitoring strictly non-blockingly.
     *
     * @return {@code true} if the monitor track and consumer thread started;
     *         {@code false} if {@code targetOut} is unsafe or track creation failed.
     */
    @SuppressLint({"NewApi", "InlinedApi"})
    public boolean start() {
        if (!HardwareApiManager.get().isSafeMonitoringOutput(targetOut)) {
            notifyKill("Unsafe monitoring output");
            return false;
        }
        if (stopped.get()) return false;

        final int nativeOutRate = resolveNativeOutputSampleRate(audioManager);
        this.burstFrames = resolveLowLatencyBurstFrames(audioManager);
        // Always open at nativeOutputRate to avoid AudioFlinger mixer resampling and FastTrack rejection.
        final int chosenRate = nativeOutRate;
        int desiredBytes = Math.max(burstFrames * channels * 4 * 2, 4096);

        AudioTrack track;
        try {
            track = trackFactory.create(chosenRate, channels, desiredBytes);
        } catch (Throwable ignored) {
            track = null;
        }
        if (track == null || track.getState() != AudioTrack.STATE_INITIALIZED) {
            if (track != null) {
                try { track.release(); } catch (Throwable ignored) {}
            }
            return false;
        }

        this.monitorRate = chosenRate;
        if (HardwareApiManager.sdkInt() >= Build.VERSION_CODES.O) {
            try {
                this.lowLatencyActive =
                        track.getPerformanceMode() == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY;
            } catch (Throwable ignored) {
                this.lowLatencyActive = false;
            }
        }

        HandlerThread ht = new HandlerThread("takeone-monitor-cb",
                Process.THREAD_PRIORITY_URGENT_AUDIO);
        ht.start();
        Handler cbHandler = new Handler(ht.getLooper());

        AudioRouting.OnRoutingChangedListener rListener = routing -> {
            if (stopped.get()) return;
            AudioDeviceInfo dev = null;
            try {
                dev = routing != null ? routing.getRoutedDevice() : null;
            } catch (Throwable ignored) {}
            if (dev == null) return;
            if (HardwareApiManager.get().isSafeMonitoringOutput(dev)) {
                unmuteIfStillSafeLocked(dev);
            } else {
                triggerKillSwitch("Unsafe output route detected");
            }
        };

        BroadcastReceiver noisyRx = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (stopped.get()) return;
                if (intent != null
                        && AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(intent.getAction())) {
                    triggerKillSwitch("Headphones disconnected");
                }
            }
        };

        String startFailureReason = null;
        synchronized (trackLock) {
            if (stopped.get()) {
                try { track.release(); } catch (Throwable ignored) {}
                ht.quitSafely();
                return false;
            }
            this.monitorHandlerThread = ht;
            this.monitorCallbackHandler = cbHandler;
            this.monitorTrack = track;
            this.routingListener = rListener;
            this.noisyReceiver = noisyRx;

            // Bind preferred device and start muted BEFORE play().
            try {
                track.setPreferredDevice(targetOut);
            } catch (Throwable ignored) {}
            try {
                track.setVolume(0f);
            } catch (Throwable ignored) {}

            // Attach routing listener & noisy receiver on dedicated HandlerThread BEFORE play().
            try {
                track.addOnRoutingChangedListener(rListener, cbHandler);
            } catch (Throwable ignored) {}
            try {
                IntentFilter noisyFilter = new IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
                HardwareApiManager.get().registerNoisyReceiver(
                        appContext, noisyRx, noisyFilter, cbHandler);
                noisyRegistered = true;
            } catch (Throwable ignored) {}

            try {
                track.play();
            } catch (Throwable t) {
                stopped.set(true);
                String msg = t.getMessage();
                startFailureReason = (msg != null && !msg.isEmpty())
                        ? ("AudioTrack play failed: " + msg)
                        : ("AudioTrack play failed: " + t.getClass().getSimpleName());
                teardownTrack = track;
                teardownRoutingListener = rListener;
                monitorTrack = null;
                routingListener = null;
            }
            if (stopped.get()) {
                // Clean up synchronously outside lock below.
            } else {
                // Prime a brief silent buffer using WRITE_NON_BLOCKING so start() never blocks.
                try {
                    float[] silence = new float[burstFrames * channels];
                    track.write(silence, 0, silence.length, AudioTrack.WRITE_NON_BLOCKING);
                } catch (Throwable ignored) {}

                AudioDeviceInfo initialRoute = null;
                try {
                    initialRoute = track.getRoutedDevice();
                } catch (Throwable ignored) {}

                if (initialRoute != null) {
                    if (HardwareApiManager.get().isSafeMonitoringOutput(initialRoute)) {
                        try {
                            track.setVolume(1f);
                            unmuted.set(true);
                        } catch (Throwable ignored) {}
                    } else {
                        // Immediate unsafe route detected.
                        stopped.set(true);
                        startFailureReason = "Unsafe output route detected";
                        try { track.setVolume(0f); } catch (Throwable ignored) {}
                        try { track.pause(); } catch (Throwable ignored) {}
                        try { track.flush(); } catch (Throwable ignored) {}
                        try { track.stop(); } catch (Throwable ignored) {}
                        teardownTrack = track;
                        teardownRoutingListener = rListener;
                        monitorTrack = null;
                        routingListener = null;
                    }
                } else {
                    // MODE_STREAM routinely returns null immediately after play();
                    // stay muted and schedule bounded 250 ms activation check asynchronously.
                    cbHandler.postDelayed(activationTimeoutRunnable, ACTIVATION_TIMEOUT_MS);
                }
            }
        }

        if (stopped.get()) {
            stopPhase2();
            if (startFailureReason != null) {
                notifyKill(startFailureReason);
            }
            return false;
        }

        final AudioTrack runTrack = track;
        final AudioRouting.OnRoutingChangedListener runListener = rListener;
        Thread ct = new Thread(() -> consumerLoop(runTrack, runListener), "takeone-monitor");
        boolean abortedBeforeStart = false;
        synchronized (trackLock) {
            if (stopped.get()) {
                abortedBeforeStart = true;
            } else {
                this.consumerThread = ct;
                ct.start();
            }
        }
        if (abortedBeforeStart) {
            stopPhase2();
            return false;
        }
        return true;
    }

    private void unmuteIfStillSafeLocked(@NonNull AudioDeviceInfo dev) {
        if (!HardwareApiManager.get().isSafeMonitoringOutput(dev)) {
            triggerKillSwitch("Unsafe output route detected");
            return;
        }
        synchronized (trackLock) {
            if (stopped.get() || monitorTrack == null) return;
            if (monitorCallbackHandler != null) {
                monitorCallbackHandler.removeCallbacks(activationTimeoutRunnable);
            }
            if (unmuted.compareAndSet(false, true)) {
                try {
                    monitorTrack.setVolume(1f);
                } catch (Throwable ignored) {}
            }
        }
    }

    private void consumerLoop(@NonNull AudioTrack myTrack,
                              @Nullable AudioRouting.OnRoutingChangedListener myListener) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        } catch (Throwable ignored) {}

        final int ch = this.channels;
        final int readFrames = this.burstFrames;
        final float[] readBuf = new float[readFrames * ch];
        final boolean needResample = (this.monitorRate != this.sessionSampleRate);
        final StreamingResampler resampler;
        final float[] resampledBuf;
        if (needResample) {
            resampler = new StreamingResampler(this.sessionSampleRate, this.monitorRate, ch);
            int maxOut = resampler.maxOutputFrames(readFrames) + 16;
            resampledBuf = new float[maxOut * ch];
        } else {
            resampler = null;
            resampledBuf = null;
        }

        int consecutiveWriteErrors = 0;
        try {
            while (!stopped.get() && !Thread.currentThread().isInterrupted()) {
                int got = ringBuffer.poll(readBuf, 0, readFrames);
                if (got <= 0) {
                    try {
                        Thread.sleep(2);
                    } catch (InterruptedException ie) {
                        break;
                    }
                    continue;
                }
                if (stopped.get()) break;

                float[] writeBuf = readBuf;
                int writeFrames = got;
                if (needResample && resampler != null && resampledBuf != null) {
                    writeFrames = resampler.process(readBuf, got, resampledBuf);
                    if (writeFrames <= 0) continue;
                    writeBuf = resampledBuf;
                }

                try {
                    int res = myTrack.write(writeBuf, 0, writeFrames * ch,
                            AudioTrack.WRITE_BLOCKING);
                    if (res < 0) {
                        if (stopped.get()) break;
                        consecutiveWriteErrors++;
                        if (res == AudioTrack.ERROR_DEAD_OBJECT || consecutiveWriteErrors >= 4) {
                            triggerKillSwitch("Monitor output interrupted");
                            break;
                        }
                        try {
                            Thread.sleep(5L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    } else {
                        consecutiveWriteErrors = 0;
                    }
                } catch (Throwable ignored) {
                    if (stopped.get()) break;
                    consecutiveWriteErrors++;
                    if (consecutiveWriteErrors >= 4) {
                        triggerKillSwitch("Monitor output interrupted");
                        break;
                    }
                }
            }
        } finally {
            boolean shouldReleaseHere;
            synchronized (trackLock) {
                consumerExited = true;
                shouldReleaseHere = deferReleaseToConsumer;
            }
            if (shouldReleaseHere) {
                removeListenerAndRelease(myTrack, myListener);
            }
        }
    }

    private void triggerKillSwitch(@NonNull String reason) {
        if (!stopPhase1()) return;
        // Dispatch Phase 2 asynchronously off monitorCallbackHandler so we never
        // join or quit from inside the callback thread.
        Thread t = new Thread(this::stopPhase2, "takeone-monitor-kill");
        t.setDaemon(true);
        t.start();
        notifyKill(reason);
    }

    private void notifyKill(@Nullable String reason) {
        if (killNotified.compareAndSet(false, true) && killListener != null) {
            mainHandler.post(() -> {
                try {
                    killListener.onMonitoringKilled(reason);
                } catch (Throwable ignored) {}
            });
        }
    }

    /**
     * Phase 1 (non-blocking, safe on UI or callback thread): under {@code trackLock},
     * atomically sets {@code stopped = true}, mutes/pauses/flushes/stops the track,
     * and snapshots references for Phase 2 without ever calling {@code join()}.
     */
    public boolean stopPhase1() {
        synchronized (trackLock) {
            if (!stopped.compareAndSet(false, true)) {
                return false;
            }
            if (monitorCallbackHandler != null) {
                monitorCallbackHandler.removeCallbacks(activationTimeoutRunnable);
            }
            AudioTrack track = monitorTrack;
            teardownTrack = track;
            teardownRoutingListener = routingListener;
            teardownConsumerThread = consumerThread;
            monitorTrack = null;
            routingListener = null;
            consumerThread = null;
            if (track != null) {
                try { track.setVolume(0f); } catch (Throwable ignored) {}
                try { track.pause(); } catch (Throwable ignored) {}
                try { track.flush(); } catch (Throwable ignored) {}
                try { track.stop(); } catch (Throwable ignored) {}
            }
            return true;
        }
    }

    /**
     * Phase 2 (blocking join up to 500 ms, always runs outside {@code trackLock}):
     * interrupts and joins {@code consumerThread}, removes {@code OnRoutingChangedListener}
     * before {@code release()}, unregisters {@code ACTION_AUDIO_BECOMING_NOISY}, and
     * quits {@code monitorHandlerThread}.
     */
    public void stopPhase2() {
        if (!phase2Started.compareAndSet(false, true)) {
            try {
                phase2DoneLatch.await(500L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        try {
        AudioTrack track;
        AudioRouting.OnRoutingChangedListener rListener;
        Thread ct;
        BroadcastReceiver rx;
        boolean wasRegistered;
        HandlerThread ht;
        synchronized (trackLock) {
            track = teardownTrack;
            rListener = teardownRoutingListener;
            ct = teardownConsumerThread;
            teardownTrack = null;
            teardownRoutingListener = null;
            teardownConsumerThread = null;
            rx = noisyReceiver;
            wasRegistered = noisyRegistered;
            noisyReceiver = null;
            noisyRegistered = false;
            ht = monitorHandlerThread;
            monitorHandlerThread = null;
            monitorCallbackHandler = null;
        }

        if (ct != null && ct != Thread.currentThread()) {
            ct.interrupt();
            try {
                ct.join(JOIN_TIMEOUT_MS);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
        }

        if (track != null) {
            // Remove routing listener while track is guaranteed unreleased (deferReleaseToConsumer is false).
            if (rListener != null) {
                try {
                    track.removeOnRoutingChangedListener(rListener);
                } catch (Throwable ignored) {}
            }
            boolean releaseHere;
            if (ct == null) {
                releaseHere = true;
            } else {
                synchronized (trackLock) {
                    if (!consumerExited) {
                        deferReleaseToConsumer = true;
                        releaseHere = false;
                    } else {
                        releaseHere = true;
                    }
                }
            }
            if (releaseHere) {
                removeListenerAndRelease(track, null);
            }
        }

        if (wasRegistered && rx != null) {
            try {
                appContext.unregisterReceiver(rx);
            } catch (Throwable ignored) {}
        }

        if (ht != null) {
            try {
                ht.quitSafely();
            } catch (Throwable ignored) {}
        }
        } finally {
            phase2DoneLatch.countDown();
        }
    }

    /** Full two-phase synchronous stop (call off UI thread). */
    public void stop() {
        stopPhase1();
        stopPhase2();
    }

    public boolean isStopped() {
        return stopped.get();
    }

    public boolean isUnmuted() {
        return unmuted.get();
    }

    public int getMonitorRate() {
        return monitorRate;
    }

    public int getBurstFrames() {
        return burstFrames;
    }

    private static void removeListenerAndRelease(@NonNull AudioTrack track,
                                                 @Nullable AudioRouting.OnRoutingChangedListener listener) {
        if (listener != null) {
            try {
                track.removeOnRoutingChangedListener(listener);
            } catch (Throwable ignored) {}
        }
        try {
            track.release();
        } catch (Throwable ignored) {}
    }
}
