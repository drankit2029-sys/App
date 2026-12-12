package com.takeone.studio;

import android.annotation.SuppressLint;
import android.content.Context;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRouting;
import android.media.MediaRecorder;
import android.media.MicrophoneDirection;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import org.json.JSONObject;

import java.io.File;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Crash-safe 32-bit float capture engine supporting Phase 2 hardware mic
 * switching, immutable per-session sample rates (44.1 / 48 / 96 kHz),
 * zero-allocation streaming resampling, channel routing, slewed digital gain
 * trim with soft-clip guard, feedback-safe live monitoring, and mid-recording
 * hot-plug resilience.
 */
public final class RecordingEngine {

    public enum State { IDLE, RECORDING, PAUSED }

    public static final int DEFAULT_SAMPLE_RATE = 48000;

    /**
     * @deprecated Use {@link #DEFAULT_SAMPLE_RATE} or instance {@link #sessionSampleRate}.
     * Retained strictly for backward compatibility with existing Phase 1 tests.
     */
    @Deprecated
    public static final int SAMPLE_RATE = DEFAULT_SAMPLE_RATE;

    public static boolean isSupportedSessionRate(int sr) {
        return sr == 44100 || sr == 48000 || sr == 96000;
    }

    private static final RecordingEngine INSTANCE = new RecordingEngine();

    public static RecordingEngine get() {
        return INSTANCE;
    }

    /** Single serialized non-daemon executor for async pause and hot-plug control. */
    private static final ExecutorService CONTROL_EXEC = createControlExecutor();

    private static ExecutorService createControlExecutor() {
        ThreadPoolExecutor exec = new ThreadPoolExecutor(
                1, 1, 5L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(),
                r -> {
                    Thread t = new Thread(r, "takeone-eng-ctrl");
                    t.setDaemon(false);
                    return t;
                });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    /** One unfinished (unfinalised) raw take found on disk. */
    public static final class Unfinished {
        public final File rawFile;
        public final String name;
        public final int channels;
        public final int sampleRate;
        public final long durationMs;

        Unfinished(File rawFile, String name, int channels, long durationMs) {
            this(rawFile, name, channels, DEFAULT_SAMPLE_RATE, durationMs);
        }

        Unfinished(File rawFile, String name, int channels, int sampleRate, long durationMs) {
            this.rawFile = rawFile;
            this.name = name;
            this.channels = channels;
            this.sampleRate = sampleRate > 0 ? sampleRate : DEFAULT_SAMPLE_RATE;
            this.durationMs = durationMs;
        }
    }

    /** Optional listener notified when hardware routing falls back to a different device. */
    public interface RoutingFallbackListener {
        void onRoutingFallback(@NonNull String requestedName, @NonNull String actualName);
    }

    /** Immutable result of opening an AudioRecord before committing to engine state. */
    private static final class OpenedConfig {
        final AudioRecord recorder;
        final int audioSource;
        final int channelConfig;
        final int encoding;
        final int captureRate;
        final int actualChannels;
        final boolean floatNative;
        @Nullable
        final AudioRouting.OnRoutingChangedListener routingListener;
        @Nullable
        final AudioDeviceInfo initialRoutedDevice;
        @NonNull
        final AtomicBoolean asyncFallbackNotified;

        OpenedConfig(AudioRecord recorder, int audioSource, int channelConfig, int encoding,
                     int captureRate, int actualChannels, boolean floatNative,
                     @Nullable AudioRouting.OnRoutingChangedListener routingListener,
                     @Nullable AudioDeviceInfo initialRoutedDevice,
                     @NonNull AtomicBoolean asyncFallbackNotified) {
            this.recorder = recorder;
            this.audioSource = audioSource;
            this.channelConfig = channelConfig;
            this.encoding = encoding;
            this.captureRate = captureRate;
            this.actualChannels = actualChannels;
            this.floatNative = floatNative;
            this.routingListener = routingListener;
            this.initialRoutedDevice = initialRoutedDevice;
            this.asyncFallbackNotified = asyncFallbackNotified;
        }
    }

    private final Object lock = new Object();
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    public volatile State state = State.IDLE;
    private final AtomicBoolean saveInProgress = new AtomicBoolean(false);
    public volatile String takeName;
    public volatile File rawFile;
    /** Output channels of the streamed float WAV (1 mono / 2 stereo). */
    public volatile int channels = 2;
    /** Immutable session sample rate once dataBytes > 0 (44100 | 48000 | 96000). */
    public volatile int sessionSampleRate = DEFAULT_SAMPLE_RATE;
    /** Active hardware AudioRecord capture rate (may differ from sessionSampleRate). */
    public volatile int captureHardwareSampleRate = DEFAULT_SAMPLE_RATE;
    public volatile long dataBytes = 0;
    public volatile float level = 0f;
    /** Live waveform interpolation pacing (prevents post-resume speed spikes). */
    private volatile long lastLiveInterpNs;
    private volatile long lastLiveInterpFrames;
    /** Set by capLoop or Step 5 escalation when capture ends/aborts unexpectedly. */
    public volatile String captureError;
    public volatile int captureErrorRes;
    public volatile String captureErrorArg;
    private volatile long lastChunkElapsedNanos = 0L;
    private volatile float lastSmoothedPeak = 0.02f;
    private volatile float lastRawPeak = 0f;
    private volatile float lastPreFaderPeak = 0f;
    private volatile float lastPostFaderPeak = 0f;
    private volatile boolean clipping = false;

    /** Live gain/soft-clip parameters (updated live from AudioInputCatalog for Pro users). */
    private volatile float liveGainDb = 0.0f;
    private volatile boolean liveSoftClipGuard = false;
    private volatile AudioInputDevice.InputChannelMode activeChannelMode =
            AudioInputDevice.InputChannelMode.AUTO_STEREO;

    /** Active routed hardware device & routing listener tracking. */
    private volatile AudioDeviceInfo activeRoutedDevice;
    private volatile int activeSelectedDeviceId = AudioInputDevice.AUTO_DEVICE_ID;
    private volatile String activeSelectedDeviceName = AudioInputDevice.DEFAULT_AUTO_DISPLAY_NAME;
    private AudioRouting.OnRoutingChangedListener activeRoutingListener;
    private volatile RoutingFallbackListener routingFallbackListener;

    /** Live input monitoring engine & SPSC ring buffer (bound before capThread.start()). */
    private InputMonitorEngine activeMonitorEngine;
    private volatile FloatRingBuffer activeMonitorRing;

    /**
     * Live waveform peaks accumulated continuously inside {@code capLoop()},
     * including while the app is backgrounded under {@link RecordingService}.
     */
    public static final class LivePeaksSnapshot {
        public final float[] overview;
        public final int overviewCount;
        public final float framesPerBar;
        public final float[] detail;
        public final int detailCount;
        public final long detailBaseFrame;
        public final long curFrame;

        LivePeaksSnapshot(float[] overview, int overviewCount, float framesPerBar,
                          float[] detail, int detailCount, long detailBaseFrame,
                          long curFrame) {
            this.overview = overview;
            this.overviewCount = overviewCount;
            this.framesPerBar = framesPerBar;
            this.detail = detail;
            this.detailCount = detailCount;
            this.detailBaseFrame = detailBaseFrame;
            this.curFrame = curFrame;
        }
    }

    private static final int REC_MAX_OVERVIEW = 8192;
    private static final int REC_DETAIL_CAP = 2048;
    private final Object peaksLock = new Object();
    private float[] recOverview = new float[256];
    private int recOverviewCount = 0;
    private float recFramesPerBar = DEFAULT_SAMPLE_RATE / 20f;
    private float recDetailFpb = DEFAULT_SAMPLE_RATE / 40f;
    private float[] recDetail = new float[REC_DETAIL_CAP];
    private int recDetailCount = 0;
    private long recDetailBaseFrame = 0L;
    private long recCurFrame = 0L;
    private int recOverviewPassIdx = -1;
    private int recDetailPassIdx = -1;
    /** Audio source used for the current capture (MIC or UNPROCESSED). */
    public volatile int audioSource = MediaRecorder.AudioSource.MIC;
    private int requestedAudioSource = MediaRecorder.AudioSource.MIC;
    /** True when stereo was requested but the hardware only gave mono. */
    public volatile boolean fellBackToMono;

    private AudioRecord recorder;
    private Context captureAppContext;
    private AudioManager captureAudioManager;
    private Thread capThread;
    private Thread stoppingCapThread;
    private CountDownLatch inFlightStartDoneLatch;
    private boolean pausing;
    private volatile boolean startingCapture;
    private long startingCaptureGen = -1L;
    private volatile int pendingHandshakeDeviceId = AudioInputDevice.AUTO_DEVICE_ID;
    private volatile boolean switchingDevice;
    private long switchingDeviceGen = -1L;
    private final AtomicReference<CountDownLatch> activeSettleLatch = new AtomicReference<>(null);
    private AtomicBoolean capOwnerClaimed;
    private AtomicBoolean capLoopInFinally;
    private volatile boolean capRun;
    private volatile long captureGen = 0;
    private RandomAccessFile raf;
    private boolean floatNative;
    private int actualChannels;

    // 5-tuple fast-path open cache (+ cachedSessionRate), invalidated on hot-plug
    private int cachedDeviceId = Integer.MIN_VALUE;
    private int cachedCaptureRate = -1;
    private int cachedSrc = -1;
    private int cachedChCfg = -1;
    private int cachedEnc = -1;
    private int cachedWantedCh = -1;
    private boolean cachedRequireStereoCapture = false;
    private int cachedSessionRate = -1;

    private long lastHeaderPatch;
    private long cursorFrame = 0;
    private long punchOutFrame = -1;
    private boolean cursorExplicit = false;
    private boolean truncateTailOnWrite = false;
    private boolean inPlaceEdited = false;
    private volatile boolean fxBakeRequired = false;
    private float[] punchInFadeBuf;
    private int punchInFadeOffset = 0;
    private float[] punchOutFadeBuf;

    private StreamingEncoder streaming;

    // Parent session stash when inside "Select & Replace" sub-editor mode
    private File parentRawFile;
    private String parentTakeName;
    private int parentChannels = 2;
    private int parentSampleRate = DEFAULT_SAMPLE_RATE;
    private long parentDataBytes = 0;
    private long parentSelStartFrame = 0;
    private long parentSelEndFrame = 0;

    private RecordingEngine() {}

    // ---- storage helpers ----

    public static File takesDir(Context ctx) {
        File base = ctx.getExternalFilesDir(null);
        if (base == null) base = ctx.getFilesDir();
        File dir = new File(base, "takes");
        // noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    /** Low water mark: enough for ~10 min of stereo 48 kHz 32-bit audio. */
    private static final long MIN_FREE_RECORD_BYTES = 256L * 1024 * 1024;

    static boolean hasDiskRoom(File dir, long neededBytes) {
        try {
            android.os.StatFs s = new android.os.StatFs(dir.getAbsolutePath());
            long avail = s.getAvailableBytes();
            if (avail <= 0) return true;
            return avail >= neededBytes;
        } catch (Throwable t) {
            return true;
        }
    }

    /** Returns and clears the unexpected-capture-stop reason, or null. */
    public String consumeCaptureError(Context ctx) {
        synchronized (lock) {
            int resId = captureErrorRes;
            String arg = captureErrorArg;
            String e = captureError;
            captureError = null;
            captureErrorRes = 0;
            captureErrorArg = null;
            if (resId != 0 && ctx != null) {
                return arg != null ? ctx.getString(resId, arg) : ctx.getString(resId);
            }
            return e;
        }
    }

    public String consumeCaptureError() {
        synchronized (lock) {
            String e = captureError;
            captureError = null;
            captureErrorRes = 0;
            captureErrorArg = null;
            return e;
        }
    }

    /** Filename-safe take name. Pure logic lives in {@link Dsp} (unit-tested). */
    public static String sanitize(String name) {
        return Dsp.sanitize(name);
    }

    private static File pendingFor(File raw) {
        return new File(raw.getAbsolutePath() + ".pending");
    }

    public boolean hasSession() {
        return rawFile != null;
    }

    /** True while a save/discard is finalizing this session. */
    public boolean isSaving() {
        return saveInProgress.get();
    }

    public void setSaving(boolean saving) {
        saveInProgress.set(saving);
    }

    public boolean tryBeginSaving() {
        return saveInProgress.compareAndSet(false, true);
    }

    /**
     * True whenever capture is actively recording, performing an in-flight
     * Bluetooth handshake / route-settle check, or executing a seamless device switch.
     */
    public boolean isStartingOrRecording() {
        return state == State.RECORDING || startingCapture || switchingDevice;
    }

    public boolean isCapturing() {
        return isStartingOrRecording();
    }

    public boolean isActivelyRecording() {
        return isStartingOrRecording();
    }

    public long currentCaptureGen() {
        return captureGen;
    }

    /** Lock-free volatile check safe to invoke from inside HardwareApiManager.routingLock. */
    boolean isCaptureGenValid(long expectedGen) {
        return captureGen == expectedGen;
    }

    /** Invalidates the 5-tuple fast-path open cache (called on hot-plug or device change). */
    public void invalidateOpenCache() {
        synchronized (lock) {
            cachedDeviceId = Integer.MIN_VALUE;
            cachedCaptureRate = -1;
            cachedSrc = -1;
            cachedChCfg = -1;
            cachedEnc = -1;
            cachedWantedCh = -1;
            cachedRequireStereoCapture = false;
            cachedSessionRate = -1;
        }
    }

    @Nullable
    public AudioDeviceInfo getActiveRoutedDevice() {
        return activeRoutedDevice;
    }

    public int getActiveOrSelectedDeviceId() {
        AudioDeviceInfo routed = activeRoutedDevice;
        if (routed != null) {
            try {
                return routed.getId();
            } catch (Throwable ignored) {}
        }
        return activeSelectedDeviceId;
    }

    public void setRoutingFallbackListener(@Nullable RoutingFallbackListener listener) {
        this.routingFallbackListener = listener;
    }

    void setLiveInputGainDb(float gainDb) {
        float safe = Float.isFinite(gainDb) ? gainDb : AudioInputCatalog.DEFAULT_GAIN_DB;
        this.liveGainDb = Math.max(AudioInputCatalog.MIN_GAIN_DB,
                Math.min(AudioInputCatalog.MAX_GAIN_DB, safe));
    }

    void setLiveSoftClipGuard(boolean enabled) {
        this.liveSoftClipGuard = enabled;
    }

    public float lastPreFaderPeak() {
        return lastPreFaderPeak;
    }

    public float lastPostFaderPeak() {
        return lastPostFaderPeak;
    }

    public boolean isClipping() {
        return clipping;
    }

    private void wakeActiveHandshakeLatches() {
        CountDownLatch settle = activeSettleLatch.get();
        if (settle != null) {
            settle.countDown();
        }
        MicSupport.cancelActiveHandshakeLatch();
    }

    /**
     * Lock-only preemption helper: synchronously increments {@code captureGen}
     * and wakes any blocked Bluetooth handshake or route-settle latch on the
     * caller thread before enqueuing pause teardown.
     */
    public void cancelInFlightStartIfAny() {
        boolean shouldWake = false;
        synchronized (lock) {
            if (startingCapture || switchingDevice) {
                captureGen++;
                shouldWake = true;
            }
        }
        if (shouldWake) {
            wakeActiveHandshakeLatches();
        }
    }

    /** Generation-checked preemption helper. No-ops whenever {@code captureGen != expectedGen}. */
    public void cancelInFlightStartIfGen(long expectedGen) {
        boolean shouldWake = false;
        synchronized (lock) {
            if (captureGen == expectedGen && (startingCapture || switchingDevice)) {
                captureGen++;
                shouldWake = true;
            }
        }
        if (shouldWake) {
            wakeActiveHandshakeLatches();
        }
    }

    /** Generation-checked synchronous pause helper. No-ops if {@code captureGen != expectedGen}. */
    public void pauseCaptureIfGen(long expectedGen) {
        synchronized (lock) {
            if (captureGen != expectedGen) return;
        }
        pauseCapture();
    }

    /** Dispatches {@link #pauseCapture()} on the engine's serialized non-daemon control executor. */
    public void pauseCaptureAsync() {
        CONTROL_EXEC.execute(() -> {
            try {
                pauseCapture();
            } catch (Throwable ignored) {}
        });
    }

    /** Generation-checked async pause on the engine's serialized control executor. */
    public void pauseCaptureAsyncIfGen(long expectedGen) {
        CONTROL_EXEC.execute(() -> {
            try {
                pauseCaptureIfGen(expectedGen);
            } catch (Throwable ignored) {}
        });
    }

    public long durationMs() {
        synchronized (lock) {
            int ch = Math.max(1, channels);
            int sr = Math.max(1, sessionSampleRate);
            return dataBytes * 1000L / ((long) sr * ch * 4L);
        }
    }

    /** Current recording/playhead cursor in frames. */
    public long cursorFrames() {
        synchronized (lock) {
            return cursorFrame;
        }
    }

    /** Current cursor position in milliseconds. */
    public long cursorMs() {
        synchronized (lock) {
            int sr = Math.max(1, sessionSampleRate);
            return cursorFrame * 1000L / sr;
        }
    }

    /** Total frames currently stored in the session WAV. */
    public long totalFrames() {
        synchronized (lock) {
            int ch = Math.max(1, channels);
            return dataBytes / (ch * 4L);
        }
    }

    /**
     * Sub-chunk interpolated frame count at the current display VSYNC instant.
     */
    public long liveInterpolatedFrames() {
        synchronized (lock) {
            long base = cursorFrame;
            if (state != State.RECORDING || lastChunkElapsedNanos <= 0L) {
                return base;
            }
            int sr = Math.max(1, sessionSampleRate);
            long now = SystemClock.elapsedRealtimeNanos();
            long elapsedNs = Math.max(0L, now - lastChunkElapsedNanos);
            long extraFrames = (elapsedNs * sr) / 1_000_000_000L;
            long maxExtra = Math.max(1L, sr / 50L);
            long interp = base + Math.min(extraFrames, maxExtra);
            if (lastLiveInterpNs > 0L) {
                long allowed = ((now - lastLiveInterpNs) * sr
                        * 3L) / (1_000_000_000L * 2L) + sr / 100L;
                if (allowed >= 0L && interp - lastLiveInterpFrames > allowed) {
                    interp = lastLiveInterpFrames + allowed;
                }
            }
            lastLiveInterpNs = now;
            lastLiveInterpFrames = interp;
            if (punchOutFrame > 0 && interp > punchOutFrame) {
                interp = punchOutFrame;
            }
            return interp;
        }
    }

    /** Called when the studio returns to foreground: restart visual pacing. */
    public void resetLiveInterpolation() {
        synchronized (lock) {
            lastChunkElapsedNanos = 0L;
            lastLiveInterpNs = 0L;
            lastLiveInterpFrames = 0L;
        }
    }

    public float lastSmoothedPeak() {
        return lastSmoothedPeak;
    }

    public float lastRawPeak() {
        return lastRawPeak;
    }

    private void resetLivePeakPass() {
        synchronized (peaksLock) {
            recOverviewPassIdx = -1;
            recDetailPassIdx = -1;
        }
    }

    public void clearLivePeaks() {
        int sr = Math.max(1, sessionSampleRate);
        synchronized (peaksLock) {
            recOverviewCount = 0;
            recFramesPerBar = sr / 20f;
            recDetailFpb = sr / 40f;
            recDetailCount = 0;
            recDetailBaseFrame = 0L;
            recCurFrame = 0L;
            recOverviewPassIdx = -1;
            recDetailPassIdx = -1;
        }
    }

    public void seedLivePeaks(float[] overview, int count, float fpb, long totalFrames) {
        if (overview == null || count <= 0) return;
        int sr = Math.max(1, sessionSampleRate);
        synchronized (peaksLock) {
            int n = Math.min(count, Math.min(overview.length, REC_MAX_OVERVIEW));
            if (recOverview.length < n) {
                int cap = recOverview.length;
                while (cap < n && cap < REC_MAX_OVERVIEW) cap = Math.min(REC_MAX_OVERVIEW, cap * 2);
                recOverview = new float[Math.max(cap, n)];
            }
            System.arraycopy(overview, 0, recOverview, 0, n);
            recOverviewCount = n;
            recFramesPerBar = fpb > 0f ? fpb : (sr / 20f);
            recDetailFpb = sr / 40f;
            recCurFrame = Math.max(0L, totalFrames);
            recOverviewPassIdx = -1;
            recDetailPassIdx = -1;
        }
    }

    public LivePeaksSnapshot snapshotLivePeaks() {
        synchronized (peaksLock) {
            if (recOverviewCount <= 0) return null;
            float[] ov = new float[recOverviewCount];
            System.arraycopy(recOverview, 0, ov, 0, recOverviewCount);
            float[] dt = new float[recDetailCount];
            if (recDetailCount > 0) {
                System.arraycopy(recDetail, 0, dt, 0, recDetailCount);
            }
            return new LivePeaksSnapshot(ov, recOverviewCount, recFramesPerBar,
                    dt, recDetailCount, recDetailBaseFrame, recCurFrame);
        }
    }

    private void recordLivePeakChunk(float clampedPeak, long chunkStartFrame, long chunkEndFrame) {
        if (chunkEndFrame <= 0L) return;
        int sr = Math.max(1, sessionSampleRate);
        synchronized (peaksLock) {
            if (recFramesPerBar <= 0f) recFramesPerBar = sr / 20f;
            if (recDetailFpb <= 0f) recDetailFpb = sr / 40f;
            final float detailFpb = recDetailFpb;
            int idxStart = Math.max(0, (int) Math.floor(chunkStartFrame / recFramesPerBar));
            int idxEnd = Math.max(idxStart, (int) Math.floor((chunkEndFrame - 1L) / recFramesPerBar));
            while (idxEnd >= REC_MAX_OVERVIEW) {
                int half = recOverviewCount / 2;
                for (int i = 0; i < half; i++) {
                    recOverview[i] = Math.max(recOverview[i * 2], recOverview[i * 2 + 1]);
                }
                recOverviewCount = half;
                recFramesPerBar *= 2f;
                if (recOverviewPassIdx >= 0) {
                    recOverviewPassIdx /= 2;
                }
                idxStart = Math.max(0, (int) Math.floor(chunkStartFrame / recFramesPerBar));
                idxEnd = Math.max(idxStart, (int) Math.floor((chunkEndFrame - 1L) / recFramesPerBar));
            }
            int needed = idxEnd + 1;
            if (needed > recOverview.length) {
                int cap = recOverview.length;
                while (cap < needed && cap < REC_MAX_OVERVIEW) cap = Math.min(REC_MAX_OVERVIEW, cap * 2);
                float[] bigger = new float[Math.max(cap, needed)];
                System.arraycopy(recOverview, 0, bigger, 0, recOverviewCount);
                recOverview = bigger;
            }
            if (idxStart > recOverviewCount) {
                java.util.Arrays.fill(recOverview, recOverviewCount, idxStart, 0f);
            }
            for (int i = idxStart; i <= idxEnd && i < recOverview.length; i++) {
                if (i != recOverviewPassIdx) {
                    recOverview[i] = clampedPeak;
                    recOverviewPassIdx = i;
                } else if (clampedPeak > recOverview[i]) {
                    recOverview[i] = clampedPeak;
                }
            }
            if (needed > recOverviewCount) {
                recOverviewCount = Math.min(needed, recOverview.length);
            }

            // Update constant 25 ms detail ring buffer
            if (recDetailCount == 0 || chunkStartFrame < recDetailBaseFrame) {
                long slot = Math.max(0L, (long) Math.floor(chunkStartFrame / detailFpb));
                recDetailBaseFrame = Math.round(slot * detailFpb);
                recDetail[0] = clampedPeak;
                recDetailCount = 1;
                recDetailPassIdx = 0;
            } else {
                int dStart = Math.max(0, (int) ((chunkStartFrame - recDetailBaseFrame) / detailFpb));
                int dEnd = Math.max(dStart, (int) (((chunkEndFrame - 1L) - recDetailBaseFrame) / detailFpb));
                if (dStart - recDetailCount > 320) {
                    long slot = Math.max(0L, (long) Math.floor(chunkStartFrame / detailFpb));
                    recDetailBaseFrame = Math.round(slot * detailFpb);
                    recDetail[0] = clampedPeak;
                    recDetailCount = 1;
                    recDetailPassIdx = 0;
                } else {
                    while (dEnd >= REC_DETAIL_CAP) {
                        int drop = 512;
                        int remain = Math.max(0, recDetailCount - drop);
                        if (remain > 0) {
                            System.arraycopy(recDetail, drop, recDetail, 0, remain);
                        }
                        recDetailCount = remain;
                        recDetailBaseFrame += Math.round(drop * detailFpb);
                        if (recDetailPassIdx >= 0) {
                            recDetailPassIdx = (recDetailPassIdx >= drop) ? (recDetailPassIdx - drop) : -1;
                        }
                        dStart = Math.max(0, dStart - drop);
                        dEnd = Math.max(dStart, dEnd - drop);
                    }
                    for (int i = recDetailCount; i < dStart && i < REC_DETAIL_CAP; i++) {
                        recDetail[i] = 0f;
                    }
                    for (int i = dStart; i <= dEnd && i < REC_DETAIL_CAP; i++) {
                        if (i != recDetailPassIdx) {
                            recDetail[i] = clampedPeak;
                            recDetailPassIdx = i;
                        } else if (clampedPeak > recDetail[i]) {
                            recDetail[i] = clampedPeak;
                        }
                    }
                    if (dEnd + 1 > recDetailCount) {
                        recDetailCount = Math.min(dEnd + 1, REC_DETAIL_CAP);
                    }
                }
            }
            if (chunkEndFrame > recCurFrame) {
                recCurFrame = chunkEndFrame;
            }
        }
    }

    private void persistLivePeaksSidecar(File wav) {
        if (wav == null || !wav.exists()) return;
        LivePeaksSnapshot snap = snapshotLivePeaks();
        if (snap == null || snap.overviewCount <= 0) return;
        WaveformView.writePeaksSidecar(wav, snap.overview, snap.overviewCount,
                snap.framesPerBar, snap.curFrame);
    }

    /** Positions the recording/playhead cursor at `frame` while IDLE or PAUSED. */
    public void seekCursorFrame(long frame) {
        synchronized (lock) {
            if (isStartingOrRecording()) return;
            long total = totalFrames();
            cursorFrame = Math.max(0L, Math.min(total, frame));
            punchOutFrame = -1L;
            cursorExplicit = true;
            truncateTailOnWrite = false;
            resetLivePeakPass();
        }
    }

    /** Arms a bounded punch-in overwrite across `[startFrame, endFrame)`. */
    public void armPunchRange(long startFrame, long endFrame) {
        synchronized (lock) {
            if (isStartingOrRecording()) return;
            long total = totalFrames();
            cursorFrame = Math.max(0L, Math.min(total, startFrame));
            punchOutFrame = (endFrame > cursorFrame)
                    ? Math.min(total, endFrame) : -1L;
            cursorExplicit = true;
            truncateTailOnWrite = false;
            resetLivePeakPass();
        }
    }

    public void warmUpMic(final Context ctx, final int requestedSource,
                          final int wantedOutCh) {
        // Intentionally empty: AudioRecord opens cleanly on demand.
    }

    public void releaseWarmMic() {
        // No idle AudioRecord held open.
    }

    /**
     * Enters a dedicated sub-session for "Select & Replace" at the parent's
     * immutable {@code sessionSampleRate}.
     */
    public void enterSelectAndReplaceSubSession(Context ctx, long selStartFrame,
                                                long selEndFrame) throws Exception {
        if (isStartingOrRecording()) {
            cancelInFlightStartIfAny();
            pauseCapture();
            CountDownLatch startLatch;
            synchronized (lock) {
                startLatch = inFlightStartDoneLatch;
            }
            if (startLatch != null) {
                awaitStartLatchQuietly(startLatch);
            }
        }
        synchronized (lock) {
            endStreamingAbortLocked();
            int sr = sessionSampleRate > 0 ? sessionSampleRate : DEFAULT_SAMPLE_RATE;
            File subFile = new File(takesDir(ctx),
                    sanitize(takeName != null ? takeName : "Take")
                            + "_subrep_" + System.nanoTime() + ".wav");
            try {
                writeHeaderNew(subFile, channels, sr, 0);
                writePendingMarker(subFile, takeName, channels, sr);
            } catch (Exception | Error e) {
                try {
                    // noinspection ResultOfMethodCallIgnored
                    pendingFor(subFile).delete();
                } catch (Exception ignored) {}
                try {
                    // noinspection ResultOfMethodCallIgnored
                    subFile.delete();
                } catch (Exception ignored) {}
                throw e;
            }

            parentRawFile = rawFile;
            parentTakeName = takeName;
            parentChannels = channels;
            parentSampleRate = sr;
            parentDataBytes = dataBytes;
            parentSelStartFrame = selStartFrame;
            parentSelEndFrame = selEndFrame;

            rawFile = subFile;
            sessionSampleRate = sr;
            dataBytes = 0;
            cursorFrame = 0;
            punchOutFrame = -1;
            cursorExplicit = false;
            truncateTailOnWrite = false;
            inPlaceEdited = false;
            fxBakeRequired = false;
            state = State.IDLE;
            level = 0f;
        }
    }

    public boolean isInSubSession() {
        synchronized (lock) {
            return parentRawFile != null;
        }
    }

    /**
     * Exits the "Select & Replace" sub-session, splicing the recorded replacement
     * into {@code [parentSelStartFrame, parentSelEndFrame)} of the parent take
     * when {@code commit == true}.
     */
    public void exitSelectAndReplaceSubSession(boolean commit,
                                               EditEngine.UndoJournal undo) throws Exception {
        if (!isInSubSession()) return;
        if (isStartingOrRecording()) {
            cancelInFlightStartIfAny();
            pauseCapture();
            CountDownLatch startLatch;
            synchronized (lock) {
                startLatch = inFlightStartDoneLatch;
            }
            if (startLatch != null) {
                awaitStartLatchQuietly(startLatch);
            }
        }
        File sub;
        File parent;
        long sFrame;
        long eFrame;
        synchronized (lock) {
            if (parentRawFile == null) return;
            endStreamingAbortLocked();
            sub = rawFile;
            parent = parentRawFile;
            sFrame = parentSelStartFrame;
            eFrame = parentSelEndFrame;
        }
        boolean hasReplacementAudio = commit && sub != null && sub.exists()
                && payloadBytesOf(sub) > 0;
        boolean deleteSub = false;
        boolean restoredParent = false;
        try {
            if (hasReplacementAudio) {
                long newBytes = EditEngine.spliceReplacementFile(
                        parent, sFrame, eFrame, sub, undo);
                if (newBytes <= 0L) {
                    throw new java.io.IOException("Could not record undo snapshot for replace");
                }
                long repBytes = payloadBytesOf(sub);
                synchronized (lock) {
                    rawFile = parent;
                    takeName = parentTakeName;
                    channels = parentChannels;
                    sessionSampleRate = parentSampleRate;
                    dataBytes = newBytes;
                    parentRawFile = null;
                    parentTakeName = null;
                    parentChannels = 2;
                    parentSampleRate = DEFAULT_SAMPLE_RATE;
                    parentDataBytes = 0L;
                    parentSelStartFrame = 0L;
                    parentSelEndFrame = 0L;
                    long repFrames = repBytes / (Math.max(1, channels) * 4L);
                    cursorFrame = Math.min(totalFrames(), sFrame + repFrames);
                    cursorExplicit = true;
                    inPlaceEdited = true;
                    state = State.PAUSED;
                }
                restoredParent = true;
                deleteSub = true;
            } else {
                synchronized (lock) {
                    rawFile = parent;
                    takeName = parentTakeName;
                    channels = parentChannels;
                    sessionSampleRate = parentSampleRate;
                    dataBytes = payloadBytesOf(parent);
                    parentRawFile = null;
                    parentTakeName = null;
                    parentChannels = 2;
                    parentSampleRate = DEFAULT_SAMPLE_RATE;
                    parentDataBytes = 0L;
                    parentSelStartFrame = 0L;
                    parentSelEndFrame = 0L;
                    cursorFrame = Math.min(totalFrames(), sFrame);
                    cursorExplicit = true;
                    state = State.PAUSED;
                }
                restoredParent = true;
                deleteSub = true;
            }
        } finally {
            if (!restoredParent) {
                synchronized (lock) {
                    rawFile = parent;
                    takeName = parentTakeName;
                    channels = parentChannels;
                    sessionSampleRate = parentSampleRate;
                    dataBytes = payloadBytesOf(parent);
                    parentRawFile = null;
                    parentTakeName = null;
                    parentChannels = 2;
                    parentSampleRate = DEFAULT_SAMPLE_RATE;
                    parentDataBytes = 0L;
                    parentSelStartFrame = 0L;
                    parentSelEndFrame = 0L;
                    cursorFrame = Math.min(totalFrames(), sFrame);
                    cursorExplicit = true;
                    state = State.PAUSED;
                }
            }
            if (deleteSub && sub != null) {
                WaveformView.deletePeaksSidecar(sub);
                if (sub.exists()) {
                    deletePendingMarker(sub);
                    // noinspection ResultOfMethodCallIgnored
                    sub.delete();
                }
            }
        }
    }

    /**
     * When pausing an in-place mid-take Replace ({@code cursorFrame < totalFrames}),
     * applies a sample-rate-scaled 5 ms crossfade at the punch-out boundary.
     */
    private void crossfadeOutOnPauseLocked() {
        if (rawFile == null || !rawFile.exists()) return;
        try {
            int ch = Math.max(1, channels);
            long frameBytes = ch * 4L;
            long totalFrames = dataBytes / frameBytes;
            if (cursorFrame > 0 && cursorFrame < totalFrames) {
                int fade = (int) Math.min(Dsp.crossfadeFrameCount(sessionSampleRate),
                        Math.min(cursorFrame, totalFrames - cursorFrame));
                if (fade > 0 && raf != null) {
                    long dataStart = wavDataStart(raf);
                    byte[] headBytes = new byte[fade * ch * 4];
                    long headPos = dataStart + (cursorFrame - fade) * frameBytes;
                    raf.seek(headPos);
                    raf.readFully(headBytes);
                    float[] head = new float[fade * ch];
                    ByteBuffer.wrap(headBytes).order(ByteOrder.LITTLE_ENDIAN)
                            .asFloatBuffer().get(head);
                    for (int k = 0; k < fade; k++) {
                        float gain = 1f - (float) (k + 1) / (float) (fade + 1);
                        int base = k * ch;
                        for (int c = 0; c < ch; c++) {
                            head[base + c] *= gain;
                        }
                    }
                    raf.seek(headPos);
                    Dsp.writeFloatsLE(raf, head, 0, head.length);

                    byte[] tailBytes = new byte[fade * ch * 4];
                    long pos = dataStart + cursorFrame * frameBytes;
                    raf.seek(pos);
                    raf.readFully(tailBytes);
                    float[] tail = new float[fade * ch];
                    ByteBuffer.wrap(tailBytes).order(ByteOrder.LITTLE_ENDIAN)
                            .asFloatBuffer().get(tail);
                    Dsp.applyFadeInPlace(tail, 0, fade, ch, true);
                    raf.seek(pos);
                    Dsp.writeFloatsLE(raf, tail, 0, tail.length);
                }
            }
        } catch (Exception ignored) {}
    }

    /** Resolves WAV PCM data start offset without disturbing the file pointer. */
    private static long wavDataStart(RandomAccessFile raf) {
        if (raf == null) return 44L;
        long savedPos = -1L;
        try {
            savedPos = raf.getFilePointer();
            if (raf.length() >= 44L) {
                Dsp.WavHeader hdr = Dsp.parseWavHeader(raf);
                if (hdr != null && hdr.dataStart >= 44L) {
                    return hdr.dataStart;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (savedPos >= 0L) {
                try {
                    raf.seek(savedPos);
                } catch (Exception ignored) {}
            }
        }
        return 44L;
    }

    /** Aborts any running incremental encoder after an in-place edit/undo/DSP commit. */
    public void abortStreaming() {
        synchronized (lock) {
            inPlaceEdited = true;
            endStreamingAbortLocked();
        }
    }

    public boolean isInPlaceEdited() {
        synchronized (lock) {
            return inPlaceEdited;
        }
    }

    public void setFxBakeRequired(boolean required) {
        fxBakeRequired = required;
    }

    public boolean isFxBakeRequired() {
        return fxBakeRequired;
    }

    // ---- session lifecycle ----

    /** Begin a new named session with explicit output channels and immutable sample rate. */
    public void startNewSession(Context ctx, String name, int outChannels,
                                int targetSampleRate) throws Exception {
        int sr = isSupportedSessionRate(targetSampleRate) ? targetSampleRate : DEFAULT_SAMPLE_RATE;
        synchronized (lock) {
            if (rawFile != null) throw new IllegalStateException("session active");
            endStreamingAbortLocked();
            takeName = sanitize(name);
            channels = outChannels == 1 ? 1 : 2;
            sessionSampleRate = sr;
            captureHardwareSampleRate = sr;
            File dir = takesDir(ctx);
            File candidate = uniqueRaw(dir, takeName);
            try {
                writeHeaderNew(candidate, channels, sessionSampleRate, 0);
                writePending(candidate, takeName, channels, sessionSampleRate);
            } catch (Exception | Error e) {
                try {
                    // noinspection ResultOfMethodCallIgnored
                    candidate.delete();
                } catch (Exception ignored) {}
                throw e;
            }
            rawFile = candidate;
            dataBytes = 0;
            cursorFrame = 0;
            punchOutFrame = -1;
            cursorExplicit = false;
            truncateTailOnWrite = false;
            inPlaceEdited = false;
            fxBakeRequired = false;
            punchInFadeBuf = null;
            punchInFadeOffset = 0;
            punchOutFadeBuf = null;
            fellBackToMono = false;
            state = State.IDLE;
            level = 0f;
            lastRawPeak = 0f;
            lastPreFaderPeak = 0f;
            lastPostFaderPeak = 0f;
            clipping = false;
            clearLivePeaks();
        }
    }

    /** Back-compat 3-arg overload delegating to {@link #DEFAULT_SAMPLE_RATE}. */
    public void startNewSession(Context ctx, String name, int outChannels) throws Exception {
        startNewSession(ctx, name, outChannels, DEFAULT_SAMPLE_RATE);
    }

    /** Back-compat 2-arg overload: stereo at {@link #DEFAULT_SAMPLE_RATE}. */
    public void startNewSession(Context ctx, String name) throws Exception {
        startNewSession(ctx, name, 2, DEFAULT_SAMPLE_RATE);
    }

    /**
     * Updates the sample rate of an empty, non-sub-session take in place,
     * rewriting the 0-byte WAV header and 4-arg {@code .pending} marker and
     * recomputing live peak bar scales.
     */
    public boolean updateEmptySessionSampleRate(int sr) throws Exception {
        if (!isSupportedSessionRate(sr)) return false;
        synchronized (lock) {
            if (rawFile == null || dataBytes != 0L || isStartingOrRecording()
                    || parentRawFile != null) {
                return false;
            }
            if (sessionSampleRate == sr) return true;
            endStreamingAbortLocked();
            writeHeaderNew(rawFile, channels, sr, 0);
            writePending(rawFile, takeName != null ? takeName : "Take", channels, sr);
            sessionSampleRate = sr;
            captureHardwareSampleRate = sr;
            clearLivePeaks();
            return true;
        }
    }

    /**
     * Symmetric channel-count update for an empty, non-sub-session take,
     * rewriting the 0-byte WAV header and 4-arg {@code .pending} marker.
     */
    public boolean updateEmptySessionChannels(int outCh) throws Exception {
        int ch = outCh == 1 ? 1 : 2;
        synchronized (lock) {
            if (rawFile == null || dataBytes != 0L || isStartingOrRecording()
                    || parentRawFile != null) {
                return false;
            }
            if (channels == ch) return true;
            endStreamingAbortLocked();
            writeHeaderNew(rawFile, ch, sessionSampleRate, 0);
            writePending(rawFile, takeName != null ? takeName : "Take", ch, sessionSampleRate);
            channels = ch;
            return true;
        }
    }

    /** Marker that a raw file is streamed but not yet finalised (4-arg required). */
    public static void writePendingMarker(File raw, String name, int ch, int sampleRate)
            throws java.io.IOException {
        writePending(raw, name, ch, sampleRate);
    }

    /** Removes the unfinished-session marker for a raw file. */
    public static void deletePendingMarker(File raw) {
        if (raw == null) return;
        // noinspection ResultOfMethodCallIgnored
        pendingFor(raw).delete();
    }

    /** Attach to an existing unfinalised file (recovery continue). */
    public void attachExisting(Context ctx, File raw, String name,
                               int ch, long bytes) throws Exception {
        int parsedSr = DEFAULT_SAMPLE_RATE;
        if (raw != null && raw.exists()) {
            try {
                Dsp.WavHeader h = Dsp.parseWavHeader(raw);
                if (h != null && h.sampleRate > 0) {
                    parsedSr = h.sampleRate;
                }
            } catch (Exception ignored) {}
        }
        synchronized (lock) {
            if (rawFile != null) throw new IllegalStateException("session active");
            rawFile = raw;
            takeName = sanitize(name);
            channels = Math.max(1, ch);
            sessionSampleRate = parsedSr;
            captureHardwareSampleRate = parsedSr;
            dataBytes = Math.max(0, bytes);
            cursorFrame = 0;
            punchOutFrame = -1;
            cursorExplicit = false;
            truncateTailOnWrite = false;
            inPlaceEdited = false;
            fxBakeRequired = false;
            punchInFadeBuf = null;
            punchInFadeOffset = 0;
            punchOutFadeBuf = null;
            if (!pendingFor(raw).exists()) {
                writePending(raw, takeName, channels, sessionSampleRate);
            }
            state = State.IDLE;
            level = 0f;
            lastRawPeak = 0f;
            lastPreFaderPeak = 0f;
            lastPostFaderPeak = 0f;
            clipping = false;
            clearLivePeaks();
            // Preserve parsed sessionSampleRate before normalising RIFF size fields.
            patchHeaderLocked();
        }
    }

    /** Rename the session (file on disk moves too when idle/paused). */
    public void renameSession(Context ctx, String newName) throws Exception {
        synchronized (lock) {
            if (isStartingOrRecording()) throw new IllegalStateException("recording");
            String clean = sanitize(newName);
            if (rawFile != null && rawFile.exists()) {
                File oldRaw = rawFile;
                File dir = oldRaw.getParentFile();
                File dest = uniqueRaw(dir, clean);
                if (!oldRaw.renameTo(dest)) throw new IllegalStateException("rename");
                File oldPending = pendingFor(oldRaw);
                File oldPeaks = new File(oldRaw.getAbsolutePath() + ".peaks");
                rawFile = dest;
                if (oldPending.exists()) {
                    // noinspection ResultOfMethodCallIgnored
                    oldPending.renameTo(pendingFor(dest));
                }
                if (oldPeaks.exists()) {
                    File newPeaks = new File(dest.getAbsolutePath() + ".peaks");
                    if (!oldPeaks.renameTo(newPeaks)) {
                        // noinspection ResultOfMethodCallIgnored
                        oldPeaks.delete();
                    }
                }
                EditEngine.clearSessionUndo(oldRaw);
                writePending(rawFile, clean, channels, sessionSampleRate);
                endStreamingAbortLocked();
            }
            takeName = clean;
        }
        ConversionService.onRecordingStateChanged();
        RecordingService.onRecordingStateChanged();
    }

    public void clearSession() {
        final InputMonitorEngine monToStop;
        synchronized (lock) {
            captureGen++;
            endStreamingAbortLocked();
            monToStop = activeMonitorEngine;
            activeMonitorEngine = null;
            activeMonitorRing = null;
            state = State.IDLE;
            startingCapture = false;
            startingCaptureGen = -1L;
            switchingDevice = false;
            switchingDeviceGen = -1L;
            pendingHandshakeDeviceId = AudioInputDevice.AUTO_DEVICE_ID;
            takeName = null;
            rawFile = null;
            channels = 2;
            sessionSampleRate = DEFAULT_SAMPLE_RATE;
            captureHardwareSampleRate = DEFAULT_SAMPLE_RATE;
            dataBytes = 0;
            cursorFrame = 0;
            punchOutFrame = -1;
            cursorExplicit = false;
            truncateTailOnWrite = false;
            inPlaceEdited = false;
            fxBakeRequired = false;
            punchInFadeBuf = null;
            punchInFadeOffset = 0;
            punchOutFadeBuf = null;
            clearLivePeaks();
            level = 0f;
            lastRawPeak = 0f;
            lastPreFaderPeak = 0f;
            lastPostFaderPeak = 0f;
            clipping = false;
            activeRoutedDevice = null;
            parentRawFile = null;
            parentTakeName = null;
            parentChannels = 2;
            parentSampleRate = DEFAULT_SAMPLE_RATE;
            parentDataBytes = 0L;
        }
        wakeActiveHandshakeLatches();
        if (monToStop != null) {
            try { monToStop.stop(); } catch (Throwable ignored) {}
        }
        ConversionService.onRecordingStateChanged();
        RecordingService.onRecordingStateChanged();
    }

    // ---- incremental background encoding ----

    public void beginStreaming(Context ctx, RecordPreset preset,
                               SaveFormat format) {
        synchronized (lock) {
            if (streaming != null || rawFile == null) return;
            if (inPlaceEdited || fxBakeRequired || (dataBytes > 0 && cursorFrame > 0
                    && cursorFrame < totalFrames())) {
                return;
            }
            try {
                streaming = StreamingEncoder.start(preset, format,
                        Math.max(1, channels), sessionSampleRate, rawFile);
            } catch (Exception e) {
                streaming = null;
                try {
                    CrashLog.breadcrumb(ctx, "streaming unavailable: " + e);
                } catch (Exception ignored) {}
            }
        }
    }

    public boolean restartStreaming(Context ctx, RecordPreset preset,
                                    SaveFormat format) {
        synchronized (lock) {
            if (rawFile == null) return false;
            endStreamingAbortLocked();
            if (inPlaceEdited || fxBakeRequired || cursorFrame < totalFrames()) {
                return false;
            }
            try {
                streaming = StreamingEncoder.start(preset, format,
                        Math.max(1, channels), sessionSampleRate, rawFile);
                return streaming != null;
            } catch (Exception e) {
                streaming = null;
                try {
                    CrashLog.breadcrumb(ctx, "streaming restart failed: " + e);
                } catch (Exception ignored) {}
                return false;
            }
        }
    }

    public StreamingEncoder streaming() {
        synchronized (lock) {
            return streaming;
        }
    }

    public StreamingEncoder endStreamingDetach() {
        synchronized (lock) {
            StreamingEncoder sess = streaming;
            streaming = null;
            return sess;
        }
    }

    private void endStreamingAbortLocked() {
        if (streaming != null) {
            try {
                streaming.abort();
            } catch (Exception ignored) {}
            streaming = null;
        }
    }

    // ---- capture ----

    /**
     * Starts capture from IDLE/PAUSED. Returns the started {@code captureGen >= 0L}
     * only when {@link State#RECORDING} is entered, or {@code -1L} on preemption/bail.
     */
    public long startCapture(Context ctx, int requestedSource) throws Exception {
        return startOrResumeInternal(ctx, requestedSource, false);
    }

    /** Back-compat: capture with the session's stored source. */
    public long startCapture(Context ctx) throws Exception {
        return startCapture(ctx, audioSource);
    }

    /**
     * Resumes capture from PAUSED. Returns the started {@code captureGen >= 0L}
     * only when {@link State#RECORDING} is entered, or {@code -1L} on preemption/bail.
     */
    public long resumeCapture(Context ctx, int requestedSource) throws Exception {
        return startOrResumeInternal(ctx, requestedSource, true);
    }

    /** Back-compat: resume with the session's stored source. */
    public long resumeCapture(Context ctx) throws Exception {
        return resumeCapture(ctx, audioSource);
    }

    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission"})
    private long startOrResumeInternal(Context ctx, int requestedSource,
                                       boolean isResume) throws Exception {
        if (saveInProgress.get()) throw new IllegalStateException("save in progress");
        RawFloatPlayer.releaseWarmSpeaker();

        // Fail-fast on active/concurrent start; await only a leftover preempted start latch.
        CountDownLatch priorStartLatch;
        synchronized (lock) {
            if (startingCapture || pausing || switchingDevice || state == State.RECORDING) {
                return -1L;
            }
            priorStartLatch = inFlightStartDoneLatch;
        }
        if (priorStartLatch != null) {
            awaitStartLatchQuietly(priorStartLatch);
        }

        final Context appCtx;
        final AudioManager am;
        final long expectedGen;
        final int wantedOutCh;
        final int targetSessionSr;
        final AudioInputDevice selectedDevice;
        final AudioInputDevice.InputChannelMode channelMode;
        final boolean isPro;
        final int prefMicDir;
        final float prefMicFieldDim;
        final boolean wantLiveMonitor;
        final CountDownLatch myStartLatch = new CountDownLatch(1);

        synchronized (lock) {
            if (ctx != null) {
                captureAppContext = ctx.getApplicationContext() != null
                        ? ctx.getApplicationContext() : ctx;
                try {
                    captureAudioManager = (AudioManager)
                            captureAppContext.getSystemService(Context.AUDIO_SERVICE);
                } catch (Throwable ignored) {}
            }
            if (rawFile == null) throw new IllegalStateException("no session");
            if (startingCapture || pausing || switchingDevice || state == State.RECORDING) {
                return -1L;
            }
            if (isResume && state != State.PAUSED) {
                return -1L;
            }
            File diskDir = rawFile.getParentFile();
            if (diskDir != null && !hasDiskRoom(diskDir, MIN_FREE_RECORD_BYTES)) {
                throw new java.io.IOException(
                        "Not enough free storage to record (need at least 256 MB)");
            }
            captureError = null;
            captureErrorRes = 0;
            captureErrorArg = null;

            appCtx = captureAppContext != null ? captureAppContext : ctx;
            am = captureAudioManager;

            // Centralized engine-level Pro gating
            boolean proFlag = false;
            if (appCtx != null) {
                try {
                    proFlag = ProEntitlementManager.get(appCtx).isPro();
                } catch (Throwable ignored) {}
            }
            isPro = proFlag;

            AudioInputCatalog catalog = appCtx != null ? AudioInputCatalog.get(appCtx) : null;
            if (!isPro) {
                // Force Free defaults on background lapsed-Pro downgrade
                selectedDevice = AudioInputDevice.autoDefault();
                channelMode = catalog != null
                        ? catalog.getEffectiveInputChannelMode(false)
                        : AudioInputDevice.InputChannelMode.AUTO_STEREO;
                liveGainDb = 0.0f;
                liveSoftClipGuard = false;
                prefMicDir = MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED;
                prefMicFieldDim = 0.0f;
                wantLiveMonitor = false;
                if (dataBytes == 0L && parentRawFile == null
                        && sessionSampleRate != DEFAULT_SAMPLE_RATE) {
                    try {
                        endStreamingAbortLocked();
                        writeHeaderNew(rawFile, channels, DEFAULT_SAMPLE_RATE, 0);
                        writePending(rawFile, takeName != null ? takeName : "Take",
                                channels, DEFAULT_SAMPLE_RATE);
                        sessionSampleRate = DEFAULT_SAMPLE_RATE;
                        captureHardwareSampleRate = DEFAULT_SAMPLE_RATE;
                        clearLivePeaks();
                    } catch (Exception ignored) {}
                }
            } else {
                selectedDevice = catalog != null
                        ? catalog.getSelectedDeviceForCapture(true)
                        : AudioInputDevice.autoDefault();
                channelMode = catalog != null
                        ? catalog.getEffectiveInputChannelMode(true)
                        : AudioInputDevice.InputChannelMode.AUTO_STEREO;
                liveGainDb = catalog != null ? catalog.getInputGainDb() : 0.0f;
                liveSoftClipGuard = catalog != null && catalog.isSoftClipGuardEnabled();
                prefMicDir = catalog != null
                        ? catalog.getMicDirection()
                        : MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED;
                prefMicFieldDim = catalog != null ? catalog.getMicFieldDimension() : 0.0f;
                wantLiveMonitor = catalog != null && catalog.isLiveMonitorEnabled();
            }

            activeChannelMode = channelMode;
            activeSelectedDeviceId = selectedDevice.deviceId;
            activeSelectedDeviceName = selectedDevice.displayName;
            wantedOutCh = Math.max(1, channels);
            targetSessionSr = Math.max(1, sessionSampleRate);

            requestedAudioSource = requestedSource;

            // Increment captureGen ONCE at entry; snapshot expectedGen before exiting lock.
            captureGen++;
            expectedGen = captureGen;
            startingCapture = true;
            startingCaptureGen = expectedGen;
            inFlightStartDoneLatch = myStartLatch;
        }

        final BooleanSupplier isStillValid = () -> isCaptureGenValid(expectedGen);
        OpenedConfig localOpened = null;
        InputMonitorEngine localMonitor = null;
        boolean committed = false;
        boolean btRoutingInitiated = false;

        try {
            // Step 1: Outside-lock Bluetooth routing or stale BT route clear.
            HardwareApiManager.BtRouteSession btSession = null;
            if (!selectedDevice.isAutoDefault() && !selectedDevice.isBluetooth()) {
                // Explicit non-BT selection: clear any stale BT route so HFP doesn't hijack mic.
                if (am != null && isStillValid.getAsBoolean()) {
                    MicSupport.clearBluetoothMicRouting(am);
                }
            } else if (am != null && appCtx != null) {
                if (!selectedDevice.isAutoDefault() && selectedDevice.isBluetooth()) {
                    pendingHandshakeDeviceId = selectedDevice.deviceId;
                } else {
                    AudioDeviceInfo btCand = HardwareApiManager.get().findBluetoothInputDevice(am);
                    pendingHandshakeDeviceId = btCand != null
                            ? btCand.getId()
                            : AudioInputDevice.AUTO_DEVICE_ID;
                }
                btSession = MicSupport.routeBluetoothForCapture(
                        appCtx, am, selectedDevice, 800L, isStillValid);
                if (btSession != null && !btSession.callActiveAborted) {
                    btRoutingInitiated = true;
                }
            }

            if (btSession != null && btSession.callActiveAborted) {
                synchronized (lock) {
                    if (captureGen == expectedGen) {
                        captureError = appCtx != null
                                ? appCtx.getString(R.string.msg_call_active)
                                : "Call in progress";
                        captureErrorRes = R.string.msg_call_active;
                    }
                }
                return -1L;
            }
            AudioDeviceInfo activeBtInput = btSession != null ? btSession.inputDevice : null;
            if (activeBtInput != null) {
                pendingHandshakeDeviceId = activeBtInput.getId();
            }
            AudioDeviceInfo preferredTarget = activeBtInput != null
                    ? activeBtInput
                    : (selectedDevice.isBluetooth()
                            ? null
                            : HardwareApiManager.get().findLiveInputDevice(am, selectedDevice));

            // Re-validate after outside-lock BT handshake before opening AudioRecord.
            synchronized (lock) {
                if (captureGen != expectedGen || rawFile == null) {
                    return -1L;
                }
            }

            // Step 2: Open AudioRecord into an immutable local OpenedConfig (without mutating engine state).
            int effectiveSource = resolveEffectiveSource(requestedSource, selectedDevice, activeBtInput);
            int[] candidateRates = buildCandidateSampleRates(
                    targetSessionSr, selectedDevice, activeBtInput);
            boolean requireStereoCapture = (wantedOutCh == 2)
                    || (channelMode == AudioInputDevice.InputChannelMode.MONO_CH1
                    || channelMode == AudioInputDevice.InputChannelMode.MONO_CH2);

            synchronized (lock) {
                if (captureGen != expectedGen || rawFile == null) {
                    return -1L;
                }
                localOpened = openRecorderToLocalConfigLocked(
                        appCtx, effectiveSource, wantedOutCh, requireStereoCapture,
                        candidateRates, preferredTarget, selectedDevice.deviceId,
                        targetSessionSr, prefMicDir, prefMicFieldDim, expectedGen);
            }

            // Step 3: 250 ms post-start route-settle check outside lock when BT was handshaked.
            AudioDeviceInfo resolvedRouted = localOpened.initialRoutedDevice;
            if (activeBtInput != null) {
                AudioDeviceInfo settled = awaitRouteSettleOutsideLock(
                        localOpened.recorder, localOpened.initialRoutedDevice,
                        expectedGen, 250L);

                // Re-validate immediately on re-acquiring lock.
                synchronized (lock) {
                    if (captureGen != expectedGen || rawFile == null) {
                        // Keep startingCapture == true while finally releases localOpened.recorder outside lock.
                        return -1L;
                    }
                }

                if (isBluetoothDevice(settled)) {
                    resolvedRouted = settled;
                } else {
                    // Step 5: OEM MODE_IN_COMMUNICATION fallback if settled route is still non-BT.
                    releaseOpenedConfigQuietly(localOpened);
                    localOpened = null;

                    HardwareApiManager.EscalationResult esc =
                            MicSupport.escalateBluetoothToCommunicationMode(
                                    appCtx, am, btSession, 400L, isStillValid);

                    if (esc == HardwareApiManager.EscalationResult.ABORT_CALL_ACTIVE) {
                        synchronized (lock) {
                            if (captureGen == expectedGen) {
                                captureError = appCtx != null
                                        ? appCtx.getString(R.string.msg_call_active)
                                        : "Can't record — call in progress";
                                captureErrorRes = R.string.msg_call_active;
                            }
                        }
                        return -1L;
                    }

                    synchronized (lock) {
                        if (captureGen != expectedGen || rawFile == null) {
                            return -1L;
                        }
                    }

                    if (esc == HardwareApiManager.EscalationResult.SUCCESS) {
                        int[] btRates = buildCandidateSampleRates(
                                targetSessionSr, selectedDevice, activeBtInput);
                        try {
                            synchronized (lock) {
                                if (captureGen != expectedGen || rawFile == null) {
                                    return -1L;
                                }
                                localOpened = openRecorderToLocalConfigLocked(
                                        appCtx, MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                                        wantedOutCh, requireStereoCapture, btRates,
                                        activeBtInput, selectedDevice.deviceId,
                                        targetSessionSr, prefMicDir, prefMicFieldDim, expectedGen);
                            }
                            resolvedRouted = awaitRouteSettleOutsideLock(
                                    localOpened.recorder, localOpened.initialRoutedDevice,
                                    expectedGen, 250L);
                        } catch (Throwable ignored) {
                            if (localOpened != null) {
                                releaseOpenedConfigQuietly(localOpened);
                                localOpened = null;
                            }
                            resolvedRouted = null;
                        }
                        synchronized (lock) {
                            if (captureGen != expectedGen || rawFile == null) {
                                return -1L;
                            }
                        }
                        if (localOpened == null || resolvedRouted == null || !isBluetoothDevice(resolvedRouted)) {
                            if (localOpened != null) {
                                releaseOpenedConfigQuietly(localOpened);
                                localOpened = null;
                            }
                            if (am != null) {
                                final boolean ownRoute;
                                synchronized (lock) {
                                    ownRoute = (startingCaptureGen == expectedGen)
                                            || (state != State.RECORDING
                                                    && !startingCapture
                                                    && !switchingDevice);
                                }
                                if (ownRoute) {
                                    try {
                                        MicSupport.clearBluetoothMicRouting(am);
                                        btRoutingInitiated = false;
                                    } catch (Throwable ignored) {}
                                }
                            }
                            activeBtInput = null;
                            int[] nonBtRates = buildCandidateSampleRates(
                                    targetSessionSr, AudioInputDevice.autoDefault(), null);
                            synchronized (lock) {
                                if (captureGen != expectedGen || rawFile == null) {
                                    return -1L;
                                }
                                localOpened = openRecorderToLocalConfigLocked(
                                        appCtx, requestedSource, wantedOutCh,
                                        requireStereoCapture, nonBtRates,
                                        null, AudioInputDevice.AUTO_DEVICE_ID,
                                        targetSessionSr, prefMicDir, prefMicFieldDim, expectedGen);
                            }
                            resolvedRouted = localOpened.initialRoutedDevice;
                        }
                    } else {
                        // Non-call fallback to built-in/wired audio
                        activeBtInput = null;
                        int[] nonBtRates = buildCandidateSampleRates(
                                targetSessionSr, AudioInputDevice.autoDefault(), null);
                        synchronized (lock) {
                            if (captureGen != expectedGen || rawFile == null) {
                                return -1L;
                            }
                            localOpened = openRecorderToLocalConfigLocked(
                                    appCtx, requestedSource, wantedOutCh,
                                    requireStereoCapture, nonBtRates,
                                    null, AudioInputDevice.AUTO_DEVICE_ID,
                                    targetSessionSr, prefMicDir, prefMicFieldDim, expectedGen);
                        }
                        resolvedRouted = localOpened.initialRoutedDevice;
                    }
                }
            }

            if (!isCaptureGenValid(expectedGen)) {
                return -1L;
            }

            // Explicit-selection fallback check: covers both BT Step-5 fallback / non-BT settle
            // and explicit non-BT target disconnects or type mismatches.
            if (!selectedDevice.isAutoDefault() && localOpened != null) {
                AudioDeviceInfo actual = resolvedRouted;
                if (selectedDevice.isBluetooth()) {
                    if (activeBtInput == null || (actual != null && !isBluetoothDevice(actual))) {
                        if (localOpened.asyncFallbackNotified.compareAndSet(false, true)) {
                            notifyRoutingFallback(selectedDevice.displayName,
                                    deviceLabelOf(actual));
                        }
                    }
                } else if (preferredTarget == null
                        || (actual != null && actual.getType() != preferredTarget.getType())) {
                    if (localOpened.asyncFallbackNotified.compareAndSet(false, true)) {
                        notifyRoutingFallback(selectedDevice.displayName,
                                deviceLabelOf(actual));
                    }
                }
            }

            // Step 4: Determine safe monitoring output & allocate FloatRingBuffer BEFORE capThread.start().
            FloatRingBuffer ringBuf = null;
            if (isPro && wantLiveMonitor && am != null && appCtx != null) {
                AudioDeviceInfo targetOut = HardwareApiManager.get()
                        .findBestSafeMonitoringOutput(am);
                if (targetOut != null) {
                    int monCh = Math.max(1, wantedOutCh);
                    ringBuf = new FloatRingBuffer(targetSessionSr, monCh);
                    final AudioInputCatalog catRef = AudioInputCatalog.get(appCtx);
                    final AtomicBoolean monitorKillReported = new AtomicBoolean(false);
                    InputMonitorEngine.MonitorKillListener killCb = reason -> {
                        if (monitorKillReported.compareAndSet(false, true)) {
                            catRef.setLiveMonitorEnabled(false);
                            catRef.notifyMonitorKilled(reason);
                        }
                    };
                    InputMonitorEngine candidateMon = new InputMonitorEngine(
                            appCtx, am, ringBuf, targetSessionSr, monCh, targetOut, killCb);
                    if (candidateMon.start()) {
                        localMonitor = candidateMon;
                    } else {
                        ringBuf = null;
                        if (monitorKillReported.compareAndSet(false, true)) {
                            catRef.setLiveMonitorEnabled(false);
                            catRef.notifyMonitorKilled("Safe headphone route unavailable");
                        }
                    }
                } else {
                    AudioInputCatalog catRef = AudioInputCatalog.get(appCtx);
                    catRef.setLiveMonitorEnabled(false);
                    catRef.notifyMonitorKilled("No wired or USB headphones connected");
                }
            }

            // Step 5: Commit OpenedConfig, open deferred raf, run punch-in/out/seek, patchHeaderLocked, start capThread.
            synchronized (lock) {
                if (captureGen != expectedGen || rawFile == null) {
                    if (localMonitor != null) {
                        localMonitor.stopPhase1();
                    }
                    // Release localOpened.recorder outside lock below before clearing startingCapture.
                    return -1L;
                }

                // Commit OpenedConfig fields & 5-tuple fast-path cache under lock.
                recorder = localOpened.recorder;
                activeRoutingListener = localOpened.routingListener;
                activeRoutedDevice = resolvedRouted;
                audioSource = localOpened.audioSource;
                captureHardwareSampleRate = localOpened.captureRate;
                actualChannels = localOpened.actualChannels;
                floatNative = localOpened.floatNative;
                boolean hasAudio = dataBytes > 0 || streaming != null;
                if (wantedOutCh == 1 && !hasAudio) {
                    channels = 1;
                } else if (!hasAudio && actualChannels > 1) {
                    channels = actualChannels;
                }
                fellBackToMono = wantedOutCh == 2 && actualChannels == 1;

                cachedDeviceId = selectedDevice.deviceId;
                cachedCaptureRate = localOpened.captureRate;
                cachedSrc = localOpened.audioSource;
                cachedChCfg = localOpened.channelConfig;
                cachedEnc = localOpened.encoding;
                cachedWantedCh = wantedOutCh;
                cachedRequireStereoCapture = requireStereoCapture;
                cachedSessionRate = targetSessionSr;

                // Open deferred raf and execute punch-in/punch-out/truncate/seek block
                // BEFORE calling patchHeaderLocked().
                try {
                    raf = new RandomAccessFile(rawFile, "rw");
                    dataBytes = payloadBytesOf(rawFile);
                    long dataStart = wavDataStart(raf);
                    int ch = Math.max(1, channels);
                    long totalFrames = dataBytes / (ch * 4L);
                    if (isResume) {
                        if (cursorFrame < 0 || cursorFrame > totalFrames) {
                            cursorFrame = totalFrames;
                            truncateTailOnWrite = false;
                        }
                        if (punchOutFrame > 0 && cursorFrame >= punchOutFrame) {
                            punchOutFrame = -1L;
                        }
                    } else {
                        if (!cursorExplicit || cursorFrame < 0 || cursorFrame > totalFrames) {
                            cursorFrame = totalFrames;
                            truncateTailOnWrite = false;
                        }
                    }
                    punchInFadeBuf = null;
                    punchInFadeOffset = 0;
                    punchOutFadeBuf = null;
                    if (cursorFrame < totalFrames) {
                        inPlaceEdited = true;
                        endStreamingAbortLocked();
                        int fadeFrames = Dsp.crossfadeFrameCount(sessionSampleRate);
                        int fadeInN = (int) Math.min(fadeFrames, totalFrames - cursorFrame);
                        if (fadeInN > 0) {
                            punchInFadeBuf = new float[fadeInN * ch];
                            byte[] tmp = new byte[fadeInN * ch * 4];
                            raf.seek(dataStart + cursorFrame * ch * 4L);
                            raf.readFully(tmp);
                            ByteBuffer.wrap(tmp).order(ByteOrder.LITTLE_ENDIAN)
                                    .asFloatBuffer().get(punchInFadeBuf);
                        }
                        if (punchOutFrame > cursorFrame && punchOutFrame <= totalFrames) {
                            int fadeOutN = (int) Math.min(fadeFrames, punchOutFrame - cursorFrame);
                            if (fadeOutN > 0) {
                                punchOutFadeBuf = new float[fadeOutN * ch];
                                byte[] tmp = new byte[fadeOutN * ch * 4];
                                raf.seek(dataStart + (punchOutFrame - fadeOutN) * ch * 4L);
                                raf.readFully(tmp);
                                ByteBuffer.wrap(tmp).order(ByteOrder.LITTLE_ENDIAN)
                                        .asFloatBuffer().get(punchOutFadeBuf);
                            }
                        } else if (truncateTailOnWrite) {
                            dataBytes = cursorFrame * ch * 4L;
                            raf.setLength(dataStart + dataBytes);
                        }
                        if (streaming != null && cursorFrame < streaming.framesEncoded()) {
                            endStreamingAbortLocked();
                        }
                    }
                    raf.seek(dataStart + cursorFrame * ch * 4L);
                    patchHeaderLocked();
                } catch (Exception | Error e) {
                    try {
                        if (raf != null) raf.close();
                    } catch (Exception ignored) {}
                    raf = null;
                    recorder = null;
                    activeRoutingListener = null;
                    throw e;
                }

                // Bind monitor engine & ring buffer under lock BEFORE capThread.start().
                activeMonitorEngine = localMonitor;
                activeMonitorRing = ringBuf;

                cursorExplicit = false;
                resetLivePeakPass();
                dataBytes = payloadBytesOf(rawFile);

                final AudioRecord runRec = recorder;
                final AudioRouting.OnRoutingChangedListener runRoutingListener = activeRoutingListener;
                final RandomAccessFile runRaf = raf;
                final AtomicBoolean callerTookOwnership = new AtomicBoolean(false);
                final AtomicBoolean loopInFinally = new AtomicBoolean(false);
                capOwnerClaimed = callerTookOwnership;
                capLoopInFinally = loopInFinally;
                final long myGen = expectedGen;
                final int runHwRate = captureHardwareSampleRate;
                final int runSessionRate = sessionSampleRate;
                final AudioInputDevice.InputChannelMode runMode = channelMode;
                final FloatRingBuffer runRing = ringBuf;

                capRun = true;
                capThread = new Thread(
                        () -> capLoop(runRec, runRoutingListener, runRaf,
                                callerTookOwnership, loopInFinally, myGen,
                                runHwRate, runSessionRate, runMode, runRing),
                        "takeone-cap");
                capThread.setPriority(Thread.MAX_PRIORITY);
                state = State.RECORDING;
                lastChunkElapsedNanos = 0L;
                lastSmoothedPeak = 0f;
                level = 0f;
                lastHeaderPatch = System.currentTimeMillis();
                committed = true;
                localOpened = null;
                localMonitor = null;
                capThread.start();
            }

            ConversionService.onRecordingStateChanged();
            RecordingService.onRecordingStateChanged();
            return expectedGen;
        } finally {
            // Release any uncommitted AudioRecord / InputMonitorEngine OUTSIDE lock
            // while startingCapture is STILL true, preventing any race with a new session.
            if (!committed) {
                if (localMonitor != null) {
                    localMonitor.stop();
                }
                if (localOpened != null) {
                    releaseOpenedConfigQuietly(localOpened);
                }
            }

            boolean ownSharedAudio = false;
            synchronized (lock) {
                boolean wasMyStart = (startingCaptureGen == expectedGen);
                if (wasMyStart) {
                    startingCapture = false;
                    startingCaptureGen = -1L;
                    pendingHandshakeDeviceId = AudioInputDevice.AUTO_DEVICE_ID;
                }
                if (!committed && btRoutingInitiated && (wasMyStart
                        || (state != State.RECORDING && !startingCapture && !switchingDevice))) {
                    ownSharedAudio = true;
                }
                if (inFlightStartDoneLatch == myStartLatch) {
                    inFlightStartDoneLatch = null;
                }
            }
            if (ownSharedAudio && am != null) {
                try {
                    MicSupport.clearBluetoothMicRouting(am);
                } catch (Throwable ignored) {}
            }
            myStartLatch.countDown();

            if (!committed) {
                ConversionService.onRecordingStateChanged();
                RecordingService.onRecordingStateChanged();
            }
        }
    }

    private static int resolveEffectiveSource(int requestedSource,
                                              @NonNull AudioInputDevice selectedDevice,
                                              @Nullable AudioDeviceInfo activeBtInput) {
        if (activeBtInput != null) {
            return requestedSource == MediaRecorder.AudioSource.UNPROCESSED
                    ? MediaRecorder.AudioSource.MIC
                    : requestedSource;
        }
        if (selectedDevice.category == AudioInputDevice.Category.BUILTIN_SECONDARY) {
            return MediaRecorder.AudioSource.CAMCORDER;
        }
        return requestedSource;
    }

    @SuppressLint({"NewApi", "InlinedApi"})
    @NonNull
    private static int[] buildCandidateSampleRates(int targetSessionSr,
                                                   @NonNull AudioInputDevice selectedDevice,
                                                   @Nullable AudioDeviceInfo activeBtInput) {
        if (activeBtInput != null) {
            int type = activeBtInput.getType();
            if (HardwareApiManager.sdkInt() >= Build.VERSION_CODES.S
                    && type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                return new int[]{32000, 48000, 16000};
            }
            return new int[]{16000, 8000};
        }
        List<Integer> list = new ArrayList<>(4);
        if (targetSessionSr > 0) list.add(targetSessionSr);
        if (!list.contains(48000)) list.add(48000);
        if (!list.contains(44100)) list.add(44100);
        int[] out = new int[list.size()];
        for (int i = 0; i < list.size(); i++) out[i] = list.get(i);
        return out;
    }

    @SuppressLint({"NewApi", "InlinedApi"})
    private static boolean isBluetoothDevice(@Nullable AudioDeviceInfo dev) {
        if (dev == null) return false;
        int t = dev.getType();
        if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) return true;
        return HardwareApiManager.sdkInt() >= Build.VERSION_CODES.S
                && t == AudioDeviceInfo.TYPE_BLE_HEADSET;
    }

    @NonNull
    private static String deviceLabelOf(@Nullable AudioDeviceInfo dev) {
        if (dev == null) {
            return "Built-in Mic";
        }
        CharSequence prod = null;
        try {
            prod = dev.getProductName();
        } catch (Throwable ignored) {}
        if (prod != null && !prod.toString().trim().isEmpty()) {
            return prod.toString().trim();
        }
        if (dev.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
            return "Built-in Mic";
        }
        return "System Mic";
    }

    private void notifyRoutingFallback(@NonNull String requestedName, @NonNull String actualName) {
        RoutingFallbackListener l = routingFallbackListener;
        if (l != null) {
            mainHandler.post(() -> {
                try {
                    l.onRoutingFallback(requestedName, actualName);
                } catch (Throwable ignored) {}
            });
        }
    }

    @SuppressLint("NewApi")
    @Nullable
    private AudioDeviceInfo awaitRouteSettleOutsideLock(@NonNull AudioRecord ar,
                                                        @Nullable AudioDeviceInfo initialRouted,
                                                        long expectedGen,
                                                        long timeoutMs) {
        if (isBluetoothDevice(initialRouted)) {
            return initialRouted;
        }
        final CountDownLatch settleLatch = new CountDownLatch(1);
        final AtomicReference<AudioDeviceInfo> settledRef = new AtomicReference<>(initialRouted);
        AudioRouting.OnRoutingChangedListener tempListener = routing -> {
            AudioDeviceInfo d = null;
            try {
                d = routing != null ? routing.getRoutedDevice() : null;
            } catch (Throwable ignored) {}
            if (d != null) {
                settledRef.set(d);
                if (isBluetoothDevice(d)) {
                    settleLatch.countDown();
                }
            }
        };

        try {
            ar.addOnRoutingChangedListener(tempListener, mainHandler);
            // Publish-before-recheck to eliminate lost-wakeup race on preemption.
            activeSettleLatch.set(settleLatch);
            if (!isCaptureGenValid(expectedGen)) {
                return settledRef.get();
            }
            AudioDeviceInfo pollNow = null;
            try {
                pollNow = ar.getRoutedDevice();
            } catch (Throwable ignored) {}
            if (isBluetoothDevice(pollNow)) {
                settledRef.set(pollNow);
                return pollNow;
            }
            settleLatch.await(timeoutMs, TimeUnit.MILLISECONDS);
            try {
                AudioDeviceInfo after = ar.getRoutedDevice();
                if (after != null) {
                    settledRef.set(after);
                }
            } catch (Throwable ignored) {}
            return settledRef.get();
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return settledRef.get();
        } catch (Throwable ignored) {
            return settledRef.get();
        } finally {
            activeSettleLatch.compareAndSet(settleLatch, null);
            try {
                ar.removeOnRoutingChangedListener(tempListener);
            } catch (Throwable ignored) {}
        }
    }

    @SuppressLint("NewApi")
    private static void releaseOpenedConfigQuietly(@Nullable OpenedConfig cfg) {
        if (cfg == null || cfg.recorder == null) return;
        if (cfg.routingListener != null) {
            try {
                cfg.recorder.removeOnRoutingChangedListener(cfg.routingListener);
            } catch (Throwable ignored) {}
        }
        try {
            cfg.recorder.stop();
        } catch (Throwable ignored) {}
        try {
            cfg.recorder.release();
        } catch (Throwable ignored) {}
    }

    // ---- pause / finalize / discard ----

    public void pauseCapture() {
        AudioRecord rec;
        AudioRouting.OnRoutingChangedListener myRoutingListener;
        Thread myCapThread;
        Thread pendingStop = null;
        boolean alreadyPausing = false;
        boolean preemptedStart = false;
        boolean preemptedSwitch = false;
        long myPauseGen = 0L;
        RandomAccessFile myRaf = null;
        File myRaw = null;
        long myGen = 0L;
        AtomicBoolean ownerClaimed = null;
        AtomicBoolean loopInFinally = null;
        InputMonitorEngine monToStop = null;

        synchronized (lock) {
            if (startingCapture || switchingDevice) {
                captureGen++;
                myPauseGen = captureGen;
                if (switchingDevice) {
                    preemptedSwitch = true;
                    pendingStop = stoppingCapThread;
                    myRaf = raf;
                    myRaw = rawFile;
                } else {
                    preemptedStart = true;
                }
                rec = null;
                myRoutingListener = null;
                myCapThread = null;
            } else if (pausing || (state == State.RECORDING && capThread == null && recorder == null)) {
                pendingStop = stoppingCapThread;
                alreadyPausing = true;
                rec = null;
                myRoutingListener = null;
                myCapThread = null;
            } else {
                if (state != State.RECORDING) return;
                pausing = true;
                capRun = false;
                myGen = captureGen;
                rec = recorder;
                myRoutingListener = activeRoutingListener;
                myCapThread = capThread;
                myRaf = raf;
                myRaw = rawFile;
                ownerClaimed = capOwnerClaimed;
                loopInFinally = capLoopInFinally;
                monToStop = activeMonitorEngine;
                activeMonitorEngine = null;
                activeMonitorRing = null;
                if (ownerClaimed != null && (loopInFinally == null || !loopInFinally.get())) {
                    ownerClaimed.set(true);
                }
                stoppingCapThread = myCapThread;
                recorder = null;
                activeRoutingListener = null;
                capThread = null;
                capOwnerClaimed = null;
                capLoopInFinally = null;
            }
        }

        if (preemptedStart) {
            wakeActiveHandshakeLatches();
            return;
        }

        if (preemptedSwitch) {
            wakeActiveHandshakeLatches();
            boolean stillAlive = joinPendingStopThread(pendingStop);
            boolean ownSharedAudio;
            synchronized (lock) {
                boolean stillRecording = (state == State.RECORDING && raf == myRaf && rawFile == myRaw);
                ownSharedAudio = (captureGen == myPauseGen && !startingCapture && stillRecording);
                if (ownSharedAudio) {
                    switchingDevice = true;
                    switchingDeviceGen = myPauseGen;
                    monToStop = activeMonitorEngine;
                    activeMonitorEngine = null;
                    activeMonitorRing = null;
                }
            }
            if (monToStop != null) {
                monToStop.stop();
            }
            if (ownSharedAudio) {
                try {
                    MicSupport.clearBluetoothMicRouting(captureAudioManager);
                } catch (Throwable ignored) {}
            }
            synchronized (lock) {
                if (stoppingCapThread == pendingStop) {
                    stoppingCapThread = null;
                }
                if (captureGen == myPauseGen && raf == myRaf && rawFile == myRaw
                        && state == State.RECORDING) {
                    if (!stillAlive) {
                        crossfadeOutOnPauseLocked();
                        closeRafLocked();
                        patchHeaderLocked();
                    } else if (raf == myRaf) {
                        raf = null;
                    }
                    state = State.PAUSED;
                    level = 0f;
                    lastRawPeak = 0f;
                    lastPreFaderPeak = 0f;
                    lastPostFaderPeak = 0f;
                    clipping = false;
                    lastChunkElapsedNanos = 0L;
                    persistLivePeaksSidecar(rawFile);
                }
                if (switchingDeviceGen == myPauseGen) {
                    switchingDevice = false;
                    switchingDeviceGen = -1L;
                }
            }
            ConversionService.onRecordingStateChanged();
            RecordingService.onRecordingStateChanged();
            return;
        }

        if (alreadyPausing) {
            joinPendingStopThread(pendingStop);
            return;
        }

        boolean threadStillAlive = false;
        try {
            threadStillAlive = stopThenJoinThenRelease(
                    rec, myRoutingListener, myCapThread, myRaf,
                    ownerClaimed, loopInFinally, false);
        } finally {
            if (monToStop != null) {
                monToStop.stop();
            }
            boolean ownSharedAudio;
            synchronized (lock) {
                ownSharedAudio = (captureGen == myGen)
                        || (state != State.RECORDING && !startingCapture && !switchingDevice);
            }
            if (ownSharedAudio) {
                try {
                    MicSupport.clearBluetoothMicRouting(captureAudioManager);
                } catch (Throwable ignored) {}
            }
            synchronized (lock) {
                if (stoppingCapThread == myCapThread) {
                    pausing = false;
                    stoppingCapThread = null;
                }
                if (captureGen == myGen && raf == myRaf && rawFile == myRaw
                        && state == State.RECORDING) {
                    if (!threadStillAlive) {
                        crossfadeOutOnPauseLocked();
                        closeRafLocked();
                        patchHeaderLocked();
                    } else if (raf == myRaf) {
                        raf = null;
                    }
                    state = State.PAUSED;
                    level = 0f;
                    lastRawPeak = 0f;
                    lastPreFaderPeak = 0f;
                    lastPostFaderPeak = 0f;
                    clipping = false;
                    lastChunkElapsedNanos = 0L;
                    persistLivePeaksSidecar(rawFile);
                }
            }
        }
        ConversionService.onRecordingStateChanged();
        RecordingService.onRecordingStateChanged();
    }

    /** Clean finalize: stop capture, write final header, remove pending mark. */
    public File finalizeRaw() {
        return finalizeRawInternal(false);
    }

    /** Stops capture and returns raw WAV while keeping its {@code .pending} marker. */
    public File finalizeRawForSave() {
        return finalizeRawInternal(true);
    }

    /** Awaits an in-flight start completion latch without joining or interrupting pooled workers. */
    private static void awaitStartLatchQuietly(@Nullable CountDownLatch latch) {
        if (latch == null) return;
        try {
            latch.await(2000L, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
        }
    }

    private static boolean joinPendingStopThread(Thread pendingStop) {
        if (pendingStop == null) return false;
        try {
            pendingStop.join(1500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        if (pendingStop.isAlive()) {
            pendingStop.interrupt();
            try {
                pendingStop.join(500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        return pendingStop.isAlive();
    }

    private File finalizeRawInternal(boolean keepPending) {
        AudioRecord rec;
        AudioRouting.OnRoutingChangedListener myRoutingListener;
        Thread th;
        Thread pendingStop;
        CountDownLatch startLatch;
        RandomAccessFile runRaf;
        AtomicBoolean ownerClaimed;
        AtomicBoolean loopInFinally;
        InputMonitorEngine monToStop;
        final long myFinalizeGen;
        synchronized (lock) {
            captureGen++;
            myFinalizeGen = captureGen;
            capRun = false;
            rec = recorder;
            myRoutingListener = activeRoutingListener;
            th = capThread;
            pendingStop = stoppingCapThread;
            startLatch = inFlightStartDoneLatch;
            runRaf = raf;
            ownerClaimed = capOwnerClaimed;
            loopInFinally = capLoopInFinally;
            monToStop = activeMonitorEngine;
            activeMonitorEngine = null;
            activeMonitorRing = null;
            if (ownerClaimed != null && (loopInFinally == null || !loopInFinally.get())) {
                ownerClaimed.set(true);
            }
            recorder = null;
            activeRoutingListener = null;
            capThread = null;
            capOwnerClaimed = null;
            capLoopInFinally = null;
        }
        wakeActiveHandshakeLatches();

        boolean threadStillAlive = false;
        try {
            threadStillAlive = stopThenJoinThenRelease(
                    rec, myRoutingListener, th, runRaf,
                    ownerClaimed, loopInFinally, false);
            if (pendingStop != null && pendingStop != th && joinPendingStopThread(pendingStop)) {
                threadStillAlive = true;
            }
            if (startLatch != null) {
                awaitStartLatchQuietly(startLatch);
            }
        } finally {
            if (monToStop != null) {
                monToStop.stop();
            }
            final boolean ownSharedAudio;
            synchronized (lock) {
                ownSharedAudio = (captureGen == myFinalizeGen)
                        || (state != State.RECORDING && !startingCapture && !switchingDevice);
            }
            if (ownSharedAudio) {
                try {
                    MicSupport.clearBluetoothMicRouting(captureAudioManager);
                } catch (Throwable ignored) {}
            }
        }

        File out;
        synchronized (lock) {
            startingCapture = false;
            startingCaptureGen = -1L;
            switchingDevice = false;
            switchingDeviceGen = -1L;
            if (threadStillAlive) {
                if (raf == runRaf) {
                    raf = null;
                }
                if (captureErrorRes == 0) {
                    captureErrorRes = R.string.err_capture_write_failed;
                }
                pausing = false;
                state = (rawFile != null ? State.PAUSED : State.IDLE);
                level = 0f;
                lastRawPeak = 0f;
                lastPreFaderPeak = 0f;
                lastPostFaderPeak = 0f;
                clipping = false;
                lastChunkElapsedNanos = 0L;
                out = null;
            } else {
                long totalFrames = totalFrames();
                if (raf != null && cursorFrame > 0 && cursorFrame < totalFrames) {
                    crossfadeOutOnPauseLocked();
                }
                closeRafLocked();
                patchHeaderLocked();
                persistLivePeaksSidecar(rawFile);
                clearLivePeaks();
                state = State.IDLE;
                level = 0f;
                lastRawPeak = 0f;
                lastPreFaderPeak = 0f;
                lastPostFaderPeak = 0f;
                clipping = false;
                lastChunkElapsedNanos = 0L;
                out = rawFile;
                if (out != null && !keepPending) {
                    // noinspection ResultOfMethodCallIgnored
                    pendingFor(out).delete();
                }
            }
        }
        ConversionService.onRecordingStateChanged();
        RecordingService.onRecordingStateChanged();
        return out;
    }

    @SuppressLint("NewApi")
    private boolean stopThenJoinThenRelease(AudioRecord rec,
                                            @Nullable AudioRouting.OnRoutingChangedListener routingListener,
                                            Thread th,
                                            RandomAccessFile runRaf,
                                            AtomicBoolean callerTookOwnership,
                                            AtomicBoolean loopInFinally,
                                            boolean clearSharedAudio) {
        if (rec != null) {
            try {
                rec.stop();
            } catch (Exception ignored) {}
        }
        boolean threadStillAlive = false;
        if (th != null) {
            try {
                th.join(1500);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            if (th.isAlive()) {
                th.interrupt();
                try {
                    th.join(500);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            threadStillAlive = th.isAlive();
        }
        if (threadStillAlive) {
            boolean handedBackToCapLoop = false;
            synchronized (lock) {
                if (loopInFinally == null || !loopInFinally.get()) {
                    if (callerTookOwnership != null) {
                        callerTookOwnership.set(false);
                    }
                    if (runRaf != null && raf == runRaf) {
                        raf = null;
                    }
                    handedBackToCapLoop = true;
                }
            }
            if (!handedBackToCapLoop && th != null) {
                try {
                    th.join(200);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                threadStillAlive = th.isAlive();
            }
        } else if (callerTookOwnership != null) {
            callerTookOwnership.set(true);
        }
        if (rec != null) {
            if (threadStillAlive) {
                android.util.Log.w("RecordingEngine",
                        "capture thread still alive after join timeout; deferring AudioRecord.release() to capLoop");
                if (captureAppContext != null) {
                    CrashLog.breadcrumbAsync(captureAppContext,
                            "capture thread join timeout; deferred AudioRecord.release() to capLoop");
                }
            } else {
                if (routingListener != null) {
                    try {
                        rec.removeOnRoutingChangedListener(routingListener);
                    } catch (Throwable ignored) {}
                }
                try {
                    rec.release();
                } catch (Exception ignored) {}
            }
            if (clearSharedAudio) {
                MicSupport.clearBluetoothMicRouting(captureAudioManager);
            }
        }
        return threadStillAlive;
    }

    /**
     * Immutable snapshot of a detached recording session so asynchronous
     * cleanup deletes ONLY the snapshotted files and runs Phase 2 monitor &amp;
     * BT routing teardown safely off the UI thread.
     */
    public static final class DetachedSession {
        private final AudioRecord recorder;
        @Nullable
        private final AudioRouting.OnRoutingChangedListener routingListener;
        private final Thread capThread;
        private final Thread pendingStopThread;
        private final CountDownLatch inFlightStartDoneLatch;
        private final AtomicBoolean capOwnerClaimed;
        private final AtomicBoolean capLoopInFinally;
        private final RandomAccessFile raf;
        private final File rawFile;
        private final File parentRawFile;
        private final StreamingEncoder streaming;
        @Nullable
        private final InputMonitorEngine detachedMonitor;

        DetachedSession(AudioRecord recorder,
                        @Nullable AudioRouting.OnRoutingChangedListener routingListener,
                        Thread capThread, Thread pendingStopThread,
                        @Nullable CountDownLatch inFlightStartDoneLatch,
                        AtomicBoolean capOwnerClaimed, AtomicBoolean capLoopInFinally,
                        RandomAccessFile raf, File rawFile, File parentRawFile,
                        StreamingEncoder streaming,
                        @Nullable InputMonitorEngine detachedMonitor) {
            this.recorder = recorder;
            this.routingListener = routingListener;
            this.capThread = capThread;
            this.pendingStopThread = pendingStopThread;
            this.inFlightStartDoneLatch = inFlightStartDoneLatch;
            this.capOwnerClaimed = capOwnerClaimed;
            this.capLoopInFinally = capLoopInFinally;
            this.raf = raf;
            this.rawFile = rawFile;
            this.parentRawFile = parentRawFile;
            this.streaming = streaming;
            this.detachedMonitor = detachedMonitor;
        }

        /** Stops detached capture resources and deletes ONLY the snapshotted files. */
        public boolean deleteFiles(RecordingEngine engine) {
            boolean threadStillAlive = engine != null
                    && engine.stopThenJoinThenRelease(
                            recorder, routingListener, capThread, raf,
                            capOwnerClaimed, capLoopInFinally, false);
            if (pendingStopThread != null && pendingStopThread != capThread
                    && joinPendingStopThread(pendingStopThread)) {
                threadStillAlive = true;
            }
            if (inFlightStartDoneLatch != null) {
                awaitStartLatchQuietly(inFlightStartDoneLatch);
            }
            if (detachedMonitor != null) {
                detachedMonitor.stopPhase2();
            }
            if (engine != null) {
                boolean ownSharedAudio;
                AudioManager am;
                synchronized (engine.lock) {
                    ownSharedAudio = (engine.state != State.RECORDING
                            && !engine.startingCapture
                            && !engine.switchingDevice);
                    am = engine.captureAudioManager;
                }
                if (ownSharedAudio && am != null) {
                    try {
                        MicSupport.clearBluetoothMicRouting(am);
                    } catch (Throwable ignored) {}
                }
            }
            if (!threadStillAlive && raf != null) {
                try {
                    raf.close();
                } catch (Exception ignored) {}
            }
            WaveformView.deletePeaksSidecar(rawFile);
            if (streaming != null) {
                try {
                    streaming.abort();
                } catch (Exception ignored) {}
            }
            boolean ok = true;
            if (rawFile != null) {
                // noinspection ResultOfMethodCallIgnored
                pendingFor(rawFile).delete();
                if (rawFile.exists() && !rawFile.delete()) ok = false;
            }
            if (parentRawFile != null && !parentRawFile.equals(rawFile)) {
                WaveformView.deletePeaksSidecar(parentRawFile);
                // noinspection ResultOfMethodCallIgnored
                pendingFor(parentRawFile).delete();
                if (parentRawFile.exists() && !parentRawFile.delete()) ok = false;
            }
            return ok;
        }
    }

    /**
     * Synchronously snapshots and detaches the active session under {@link #lock}
     * (running ONLY non-blocking Phase 1 of {@link InputMonitorEngine} teardown
     * on the caller/UI thread; Phase 2 runs inside {@link DetachedSession#deleteFiles}).
     */
    public DetachedSession detachSessionForDiscard() {
        DetachedSession detached;
        InputMonitorEngine monPhase1;
        synchronized (lock) {
            captureGen++;
            capRun = false;
            Thread pendingStop = stoppingCapThread;
            CountDownLatch startLatch = inFlightStartDoneLatch;
            monPhase1 = activeMonitorEngine;
            activeMonitorEngine = null;
            activeMonitorRing = null;
            if (capOwnerClaimed != null
                    && (capLoopInFinally == null || !capLoopInFinally.get())) {
                capOwnerClaimed.set(true);
            }
            detached = new DetachedSession(
                    recorder, activeRoutingListener, capThread, pendingStop, startLatch,
                    capOwnerClaimed, capLoopInFinally, raf, rawFile, parentRawFile,
                    streaming, monPhase1);
            pausing = false;
            startingCapture = false;
            startingCaptureGen = -1L;
            switchingDevice = false;
            switchingDeviceGen = -1L;
            stoppingCapThread = null;
            recorder = null;
            activeRoutingListener = null;
            activeRoutedDevice = null;
            capThread = null;
            capOwnerClaimed = null;
            capLoopInFinally = null;
            raf = null;
            rawFile = null;
            parentRawFile = null;
            parentTakeName = null;
            parentChannels = 2;
            parentSampleRate = DEFAULT_SAMPLE_RATE;
            parentDataBytes = 0L;
            streaming = null;
            sessionSampleRate = DEFAULT_SAMPLE_RATE;
            captureHardwareSampleRate = DEFAULT_SAMPLE_RATE;
            clearLivePeaks();
            state = State.IDLE;
            takeName = null;
            dataBytes = 0;
            cursorFrame = 0;
            punchOutFrame = -1;
            cursorExplicit = false;
            truncateTailOnWrite = false;
            inPlaceEdited = false;
            fxBakeRequired = false;
            punchInFadeBuf = null;
            punchInFadeOffset = 0;
            punchOutFadeBuf = null;
            level = 0f;
            lastRawPeak = 0f;
            lastPreFaderPeak = 0f;
            lastPostFaderPeak = 0f;
            clipping = false;
            lastChunkElapsedNanos = 0L;
        }
        if (monPhase1 != null) {
            monPhase1.stopPhase1();
        }
        wakeActiveHandshakeLatches();
        ConversionService.onRecordingStateChanged();
        RecordingService.onRecordingStateChanged();
        return detached;
    }

    /** Stop capture and delete everything (returns true if gone). */
    public boolean abortAndDelete() {
        return detachSessionForDiscard().deleteFiles(this);
    }

    // ---- Mid-recording hot-plug disconnect resilience (Section 2.4) ----

    /**
     * Invoked by {@link AudioInputCatalog} when an audio input device is removed
     * while {@link #isStartingOrRecording()} is true.
     *
     * @return {@code true} if the removed device matched the active/selected capture input.
     */
    @SuppressLint({"NewApi", "InlinedApi"})
    boolean onActiveInputDeviceRemoved(@NonNull Context ctx,
                                       int removedDeviceId,
                                       int removedDeviceType,
                                       @NonNull String deviceName) {
        AudioInputDevice removedModel = new AudioInputDevice.Builder()
                .setDeviceId(removedDeviceId)
                .setAndroidDeviceType(removedDeviceType)
                .setCategory(AudioInputCatalog.categoryForAndroidType(removedDeviceType))
                .setDisplayName(deviceName)
                .build();
        return onActiveInputDeviceRemoved(ctx, removedModel);
    }

    @SuppressLint({"NewApi", "InlinedApi"})
    boolean onActiveInputDeviceRemoved(@NonNull Context ctx,
                                       @NonNull AudioInputDevice removedDevice) {
        final int removedDeviceId = removedDevice.deviceId;
        final int removedDeviceType = removedDevice.androidDeviceType;
        boolean isStarting;
        boolean matches;
        int curSessionSr;
        final long expectedGen;
        synchronized (lock) {
            int activeId = getActiveOrSelectedDeviceId();
            int pendingBtId = pendingHandshakeDeviceId;
            matches = (removedDeviceId == activeId)
                    || (removedDeviceId == activeSelectedDeviceId && activeSelectedDeviceId != AudioInputDevice.AUTO_DEVICE_ID)
                    || (startingCapture && pendingBtId != AudioInputDevice.AUTO_DEVICE_ID && removedDeviceId == pendingBtId);
            if (!matches) return false;
            isStarting = startingCapture;
            curSessionSr = sessionSampleRate;
            expectedGen = captureGen;
        }

        final Context appCtx = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        if (isStarting) {
            cancelInFlightStartIfAny();
            synchronized (lock) {
                captureErrorRes = R.string.err_capture_mic_unavailable;
            }
            AudioInputCatalog.get(appCtx).notifyActiveDeviceDisconnected(
                    removedDevice, false, durationMs());
            return true;
        }
        final boolean wasBluetooth = (removedDeviceType == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
                || (HardwareApiManager.sdkInt() >= Build.VERSION_CODES.S
                && removedDeviceType == AudioDeviceInfo.TYPE_BLE_HEADSET);

        // Centralized Pro entitlement check for seamless fallback
        boolean isPro = false;
        try {
            isPro = ProEntitlementManager.get(appCtx).isPro();
        } catch (Throwable ignored) {}
        AudioInputCatalog catalog = AudioInputCatalog.get(appCtx);
        boolean wantSeamless = isPro && catalog.isEffectiveSeamlessUnplugFallbackEnabled(true);

        // Sample-rate compatibility guard: never seamless-switch on 96 kHz when built-in maxes at 48 kHz
        boolean rateCompatible = (curSessionSr == 48000 || curSessionSr == 44100);
        if (wantSeamless && rateCompatible) {
            CONTROL_EXEC.execute(() -> performSeamlessFallbackToBuiltIn(
                    appCtx, removedDevice, wasBluetooth, expectedGen));
        } else {
            CONTROL_EXEC.execute(() -> {
                final boolean shouldPause;
                synchronized (lock) {
                    shouldPause = (captureGen == expectedGen && state == State.RECORDING);
                }
                if (!shouldPause) return;
                long durBefore = durationMs();
                pauseCapture();
                catalog.notifyActiveDeviceDisconnected(removedDevice, false, durBefore);
            });
        }
        return true;
    }

    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission"})
    private void performSeamlessFallbackToBuiltIn(@NonNull Context appCtx,
                                                  @NonNull AudioInputDevice disconnectedDevice,
                                                  boolean wasBluetooth,
                                                  long triggerGen) {
        AudioRecord rec;
        AudioRouting.OnRoutingChangedListener myRoutingListener;
        Thread myCapThread;
        RandomAccessFile myRaf;
        File myRaw;
        AtomicBoolean ownerClaimed;
        AtomicBoolean loopInFinally;
        final long expectedGen;
        final int outCh;
        final int targetSr;
        final int reqSource;
        final AudioInputDevice.InputChannelMode mode;
        final FloatRingBuffer runRing;

        // Step 1: Snapshot & exit lock before Stop/Join.
        synchronized (lock) {
            if (pausing || startingCapture || switchingDevice || state != State.RECORDING
                    || captureGen != triggerGen) {
                return;
            }
            expectedGen = triggerGen;
            switchingDevice = true;
            switchingDeviceGen = expectedGen;
            capRun = false;
            rec = recorder;
            myRoutingListener = activeRoutingListener;
            myCapThread = capThread;
            myRaw = rawFile;
            myRaf = raf;
            ownerClaimed = capOwnerClaimed;
            loopInFinally = capLoopInFinally;
            if (ownerClaimed != null && (loopInFinally == null || !loopInFinally.get())) {
                ownerClaimed.set(true);
            }
            stoppingCapThread = myCapThread;
            recorder = null;
            activeRoutingListener = null;
            capThread = null;
            capOwnerClaimed = null;
            capLoopInFinally = null;
            outCh = Math.max(1, channels);
            targetSr = Math.max(1, sessionSampleRate);
            reqSource = wasBluetooth ? requestedAudioSource : audioSource;
            mode = activeChannelMode;
            runRing = activeMonitorRing;
        }

        boolean threadStillAlive = stopThenJoinThenRelease(
                rec, myRoutingListener, myCapThread, myRaf,
                ownerClaimed, loopInFinally, wasBluetooth);

        if (threadStillAlive) {
            // Abort seamless switch without calling pauseCapture() and without requiring raf == myRaf.
            InputMonitorEngine abortMon = null;
            synchronized (lock) {
                if (rawFile == myRaw && state == State.RECORDING) {
                    state = State.PAUSED;
                    level = 0f;
                    lastRawPeak = 0f;
                    lastPreFaderPeak = 0f;
                    lastPostFaderPeak = 0f;
                    clipping = false;
                    lastChunkElapsedNanos = 0L;
                }
                if (stoppingCapThread == myCapThread) {
                    stoppingCapThread = null;
                }
                if (switchingDeviceGen == expectedGen) {
                    switchingDevice = false;
                    switchingDeviceGen = -1L;
                }
                if (captureGen == expectedGen || (state != State.RECORDING && !startingCapture)) {
                    abortMon = activeMonitorEngine;
                    activeMonitorEngine = null;
                    activeMonitorRing = null;
                }
            }
            if (abortMon != null) {
                abortMon.stopPhase1();
                abortMon.stopPhase2();
            }
            RecordingService.onRecordingStateChanged();
            ConversionService.onRecordingStateChanged();
            AudioInputCatalog.get(appCtx).notifyActiveDeviceDisconnected(
                    disconnectedDevice, false, durationMs());
            return;
        }

        // Step 2–4: Re-acquire lock, re-validate, reopen on TYPE_BUILTIN_MIC, boundary fade, respawn.
        boolean switchedOk = false;
        boolean sessionAbandoned = false;
        boolean needClearSharedAudio = false;
        InputMonitorEngine monToStop = null;
        AudioManager amForCleanup = null;
        try {
            synchronized (lock) {
                try {
                    if (captureGen != expectedGen) {
                        // Preempted while switchingDevice == true.
                        if (rawFile != myRaw) {
                            sessionAbandoned = true;
                        } else if (raf == myRaf && state == State.RECORDING) {
                            crossfadeOutOnPauseLocked();
                            closeRafLocked();
                            patchHeaderLocked();
                            state = State.PAUSED;
                            level = 0f;
                            lastRawPeak = 0f;
                            lastPreFaderPeak = 0f;
                            lastPostFaderPeak = 0f;
                            clipping = false;
                            lastChunkElapsedNanos = 0L;
                            persistLivePeaksSidecar(myRaw);
                            monToStop = activeMonitorEngine;
                            activeMonitorEngine = null;
                            activeMonitorRing = null;
                        }
                        return;
                    }
                    if (rawFile != myRaw || raf != myRaf || state != State.RECORDING) {
                        if (rawFile != myRaw) {
                            sessionAbandoned = true;
                        }
                        return;
                    }

                    // Reopen directly on TYPE_BUILTIN_MIC (never BT or AUTO_DEFAULT inside lock).
                    AudioDeviceInfo builtIn = findBuiltInMicDevice(captureAudioManager);
                    int[] builtInRates = targetSr == 44100
                            ? new int[]{44100, 48000} : new int[]{48000, 44100};
                    boolean requireStereo = (outCh == 2)
                            || (mode == AudioInputDevice.InputChannelMode.MONO_CH1
                            || mode == AudioInputDevice.InputChannelMode.MONO_CH2);
                    OpenedConfig reopened;
                    try {
                        reopened = openRecorderToLocalConfigLocked(
                                appCtx, reqSource, outCh, requireStereo, builtInRates,
                                builtIn, builtIn != null ? builtIn.getId() : AudioInputDevice.AUTO_DEVICE_ID,
                                targetSr, MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED, 0f, expectedGen);
                    } catch (Exception e) {
                        // Fall back cleanly to Safe Auto-Pause
                        if (rawFile == myRaw && raf == myRaf && state == State.RECORDING) {
                            crossfadeOutOnPauseLocked();
                            closeRafLocked();
                            patchHeaderLocked();
                            state = State.PAUSED;
                            level = 0f;
                            lastRawPeak = 0f;
                            lastPreFaderPeak = 0f;
                            lastPostFaderPeak = 0f;
                            clipping = false;
                            lastChunkElapsedNanos = 0L;
                            persistLivePeaksSidecar(myRaw);
                            monToStop = activeMonitorEngine;
                            activeMonitorEngine = null;
                            activeMonitorRing = null;
                        }
                        return;
                    }

                    // Step 3: Boundary Fade-Out / Fade-In with unconditional streaming abort.
                    int fadeN = (int) Math.min(Dsp.crossfadeFrameCount(targetSr), cursorFrame);
                    if (fadeN > 0) {
                        if (streaming != null) {
                            endStreamingAbortLocked();
                        }
                        try {
                            long dataStart = wavDataStart(raf);
                            long frameBytes = outCh * 4L;
                            long fadePos = dataStart + (cursorFrame - fadeN) * frameBytes;
                            byte[] tailBytes = new byte[fadeN * outCh * 4];
                            raf.seek(fadePos);
                            raf.readFully(tailBytes);
                            float[] tail = new float[fadeN * outCh];
                            ByteBuffer.wrap(tailBytes).order(ByteOrder.LITTLE_ENDIAN)
                                    .asFloatBuffer().get(tail);
                            Dsp.applyFadeInPlace(tail, 0, fadeN, outCh, false);
                            raf.seek(fadePos);
                            Dsp.writeFloatsLE(raf, tail, 0, tail.length);
                            raf.seek(dataStart + cursorFrame * frameBytes);
                            // Zero-filled punchInFadeBuf applies a clean fade-in from silence.
                            punchInFadeBuf = new float[fadeN * outCh];
                            punchInFadeOffset = 0;
                        } catch (Exception ignored) {}
                    }

                    // Step 4: Respawn capThread on the same open raf with fresh ownership flags.
                    recorder = reopened.recorder;
                    audioSource = reopened.audioSource;
                    activeRoutingListener = reopened.routingListener;
                    activeRoutedDevice = reopened.initialRoutedDevice;
                    activeSelectedDeviceId = builtIn != null ? builtIn.getId() : AudioInputDevice.AUTO_DEVICE_ID;
                    activeSelectedDeviceName = "Built-in Mic";
                    captureHardwareSampleRate = reopened.captureRate;
                    actualChannels = reopened.actualChannels;
                    fellBackToMono = (outCh == 2 && reopened.actualChannels == 1);
                    floatNative = reopened.floatNative;

                    final AudioRecord runRec = recorder;
                    final AudioRouting.OnRoutingChangedListener runRoutingListener = activeRoutingListener;
                    final RandomAccessFile runRaf = raf;
                    final AtomicBoolean callerTookOwnership = new AtomicBoolean(false);
                    final AtomicBoolean newLoopInFinally = new AtomicBoolean(false);
                    capOwnerClaimed = callerTookOwnership;
                    capLoopInFinally = newLoopInFinally;
                    capRun = true;
                    final int newHwRate = captureHardwareSampleRate;
                    capThread = new Thread(
                            () -> capLoop(runRec, runRoutingListener, runRaf,
                                    callerTookOwnership, newLoopInFinally, expectedGen,
                                    newHwRate, targetSr, mode, runRing),
                            "takeone-cap");
                    capThread.setPriority(Thread.MAX_PRIORITY);
                    capThread.start();
                    switchedOk = true;
                } finally {
                    if (stoppingCapThread == myCapThread) {
                        stoppingCapThread = null;
                    }
                    if (switchingDeviceGen == expectedGen) {
                        switchingDevice = false;
                        switchingDeviceGen = -1L;
                    }
                    if (!switchedOk) {
                        boolean ownSharedAudio = (state != State.RECORDING && !startingCapture);
                        if (ownSharedAudio) {
                            needClearSharedAudio = true;
                            amForCleanup = captureAudioManager;
                            if (monToStop == null) {
                                monToStop = activeMonitorEngine;
                                activeMonitorEngine = null;
                                activeMonitorRing = null;
                            }
                        }
                    }
                }
            }
        } finally {
            if (monToStop != null) {
                monToStop.stop();
            }
            if (needClearSharedAudio && amForCleanup != null) {
                try {
                    MicSupport.clearBluetoothMicRouting(amForCleanup);
                } catch (Throwable ignored) {}
            }
        }

        if (switchedOk) {
            AudioInputCatalog.get(appCtx).notifyActiveDeviceDisconnected(
                    disconnectedDevice, true, durationMs());
        } else if (!sessionAbandoned) {
            ConversionService.onRecordingStateChanged();
            RecordingService.onRecordingStateChanged();
            AudioInputCatalog.get(appCtx).notifyActiveDeviceDisconnected(
                    disconnectedDevice, false, durationMs());
        }
    }

    @SuppressLint("NewApi")
    @Nullable
    private static AudioDeviceInfo findBuiltInMicDevice(@Nullable AudioManager am) {
        if (am == null || HardwareApiManager.sdkInt() < Build.VERSION_CODES.M) return null;
        try {
            AudioDeviceInfo[] inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
            if (inputs == null) return null;
            for (AudioDeviceInfo d : inputs) {
                if (d != null && d.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC) {
                    return d;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @SuppressLint({"NewApi", "InlinedApi"})
    private static boolean hasExternalInputConnected(@Nullable AudioManager am) {
        if (am == null || HardwareApiManager.sdkInt() < Build.VERSION_CODES.M) return false;
        try {
            AudioDeviceInfo[] inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
            if (inputs == null) return false;
            for (AudioDeviceInfo d : inputs) {
                if (d == null) continue;
                int t = d.getType();
                if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET
                        || t == AudioDeviceInfo.TYPE_USB_DEVICE
                        || t == AudioDeviceInfo.TYPE_USB_HEADSET
                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        || (HardwareApiManager.sdkInt() >= Build.VERSION_CODES.S
                        && t == AudioDeviceInfo.TYPE_BLE_HEADSET)) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    // ---- AudioRecord.Builder open helpers (returns immutable OpenedConfig) ----

    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission"})
    private OpenedConfig openRecorderToLocalConfigLocked(
            @Nullable Context appCtx,
            int requestedSource,
            int wantedOutCh,
            boolean requireStereoCapture,
            @NonNull int[] candidateRates,
            @Nullable AudioDeviceInfo preferredDevice,
            int cacheDeviceKey,
            int targetSessionSr,
            int prefMicDir,
            float prefMicFieldDim,
            long myGen) throws Exception {
        Exception last = null;

        // 5-tuple fast-path open cache check
        if (cachedDeviceId == cacheDeviceKey
                && cachedSrc == requestedSource
                && cachedWantedCh == wantedOutCh
                && cachedRequireStereoCapture == requireStereoCapture
                && cachedSessionRate == targetSessionSr
                && cachedCaptureRate > 0
                && containsRate(candidateRates, cachedCaptureRate)
                && cachedChCfg != -1
                && cachedEnc != -1) {
            OpenedConfig fast = tryOpenSingleConfigToLocal(
                    appCtx, cachedSrc, cachedCaptureRate, cachedChCfg, cachedEnc,
                    preferredDevice, prefMicDir, prefMicFieldDim, myGen);
            if (fast != null) {
                return fast;
            }
        }

        int[] channelPref = requireStereoCapture
                ? new int[]{AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO}
                : new int[]{AudioFormat.CHANNEL_IN_MONO, AudioFormat.CHANNEL_IN_STEREO};
        int[] encPref = {AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT};
        int[] sources;
        if (preferredDevice != null && isBluetoothDevice(preferredDevice)
                && requestedSource != MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
            sources = new int[]{requestedSource, MediaRecorder.AudioSource.VOICE_COMMUNICATION};
        } else if (requestedSource == MediaRecorder.AudioSource.UNPROCESSED) {
            sources = new int[]{MediaRecorder.AudioSource.UNPROCESSED, MediaRecorder.AudioSource.MIC};
        } else {
            sources = new int[]{requestedSource};
        }

        // Outer fallback loop: candidate sample rates -> sources -> channels -> encodings
        for (int candidateRate : candidateRates) {
            if (candidateRate <= 0) continue;
            for (int src : sources) {
                for (int chCfg : channelPref) {
                    for (int enc : encPref) {
                        try {
                            OpenedConfig opened = tryOpenSingleConfigToLocal(
                                    appCtx, src, candidateRate, chCfg, enc,
                                    preferredDevice, prefMicDir, prefMicFieldDim, myGen);
                            if (opened != null) {
                                return opened;
                            }
                        } catch (SecurityException se) {
                            throw se;
                        } catch (Exception e) {
                            last = e;
                        }
                    }
                }
            }
        }
        throw last != null ? last : new IllegalStateException("no mic config");
    }

    private static boolean containsRate(@Nullable int[] candidateRates, int rate) {
        if (candidateRates == null) return false;
        for (int r : candidateRates) {
            if (r == rate) return true;
        }
        return false;
    }

    /** Package-private test hook for injecting a deterministic AudioRecord in unit tests. */
    interface RecorderFactory {
        @Nullable
        AudioRecord create(int src, int sampleRate, int channelConfig, int encoding, int bufSize);
    }

    static volatile @Nullable RecorderFactory testRecorderFactory;

    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission"})
    @Nullable
    private OpenedConfig tryOpenSingleConfigToLocal(
            @Nullable Context appCtx,
            int src,
            int candidateRate,
            int chCfg,
            int enc,
            @Nullable AudioDeviceInfo preferredDevice,
            int prefMicDir,
            float prefMicFieldDim,
            long myGen) {
        AudioRecord ar = null;
        AudioRouting.OnRoutingChangedListener rListener = null;
        try {
            RecorderFactory factory = testRecorderFactory;
            int min = AudioRecord.getMinBufferSize(candidateRate, chCfg, enc);
            if (min <= 0 && factory == null) return null;
            int effectiveMin = min > 0 ? min : 4096;
            int captureCh = (chCfg == AudioFormat.CHANNEL_IN_STEREO) ? 2 : 1;
            int bytesPerSample = (enc == AudioFormat.ENCODING_PCM_FLOAT) ? 4 : 2;
            // 400 ms buffer floor so 250 ms post-start route-settle wait never overflows AudioFlinger.
            int bufSize = Math.max(effectiveMin * 4, candidateRate * captureCh * bytesPerSample * 2 / 5);

            if (factory != null) {
                ar = factory.create(src, candidateRate, chCfg, enc, bufSize);
                if (ar == null) return null;
            } else {
                AudioFormat format = new AudioFormat.Builder()
                        .setSampleRate(candidateRate)
                        .setChannelMask(chCfg)
                        .setEncoding(enc)
                        .build();
                ar = new AudioRecord.Builder()
                        .setAudioSource(src)
                        .setAudioFormat(format)
                        .setBufferSizeInBytes(bufSize)
                        .build();
            }

            if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                try { ar.release(); } catch (Exception ignored) {}
                return null;
            }

            if (preferredDevice != null) {
                try {
                    ar.setPreferredDevice(preferredDevice);
                } catch (Throwable ignored) {}
            }

            // Capture-time API 29+ mic direction & field zoom probe (strictly for TYPE_BUILTIN_MIC
            // and only when a non-unspecified direction is requested, avoiding spurious false probes
            // on external auto-routed mics or Free-tier default sessions).
            boolean isBuiltInTarget = (preferredDevice != null
                    && preferredDevice.getType() == AudioDeviceInfo.TYPE_BUILTIN_MIC)
                    || (preferredDevice == null && !hasExternalInputConnected(captureAudioManager));
            if (isBuiltInTarget
                    && prefMicDir != MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED
                    && HardwareApiManager.sdkInt() >= Build.VERSION_CODES.Q) {
                boolean ok = HardwareApiManager.get().applyPreferredMicDirection(
                        ar, prefMicDir, prefMicFieldDim);
                if (!ok && appCtx != null) {
                    AudioInputCatalog.get(appCtx).setMicDirectionSupported(false);
                }
            }

            final AudioRecord boundRec = ar;
            final AudioDeviceInfo requestedPreferred = preferredDevice;
            final AtomicBoolean asyncFallbackNotified = new AtomicBoolean(false);
            rListener = routing -> {
                AudioDeviceInfo dev = null;
                try {
                    dev = routing != null ? routing.getRoutedDevice() : boundRec.getRoutedDevice();
                } catch (Throwable ignored) {}
                if (dev == null) return;
                String reqName = null;
                boolean shouldNotify = false;
                synchronized (lock) {
                    if (captureGen != myGen || state != State.RECORDING || recorder != boundRec) {
                        return;
                    }
                    activeRoutedDevice = dev;
                    boolean btTarget = requestedPreferred != null && isBluetoothDevice(requestedPreferred);
                    boolean mismatch = requestedPreferred != null
                            && (btTarget
                                ? !isBluetoothDevice(dev)
                                : (dev.getType() != requestedPreferred.getType()));
                    if (mismatch
                            && activeSelectedDeviceId != AudioInputDevice.AUTO_DEVICE_ID
                            && asyncFallbackNotified.compareAndSet(false, true)) {
                        reqName = activeSelectedDeviceName;
                        if (reqName == null || reqName.isEmpty()) {
                            reqName = deviceLabelOf(requestedPreferred);
                        }
                        shouldNotify = true;
                    }
                }
                if (shouldNotify) {
                    notifyRoutingFallback(reqName, deviceLabelOf(dev));
                }
            };
            try {
                ar.addOnRoutingChangedListener(rListener, mainHandler);
            } catch (Throwable ignored) {
                rListener = null;
            }

            ar.startRecording();
            if (ar.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                if (rListener != null) {
                    try { ar.removeOnRoutingChangedListener(rListener); } catch (Throwable ignored) {}
                }
                try { ar.stop(); } catch (Exception ignored) {}
                try { ar.release(); } catch (Exception ignored) {}
                return null;
            }

            AudioDeviceInfo initialRouted = null;
            try {
                initialRouted = ar.getRoutedDevice();
            } catch (Throwable ignored) {}

            return new OpenedConfig(
                    ar, src, chCfg, enc, candidateRate, captureCh,
                    enc == AudioFormat.ENCODING_PCM_FLOAT, rListener, initialRouted,
                    asyncFallbackNotified);
        } catch (SecurityException se) {
            if (ar != null) {
                if (rListener != null) {
                    try { ar.removeOnRoutingChangedListener(rListener); } catch (Throwable ignored) {}
                }
                try { ar.release(); } catch (Exception ignored) {}
            }
            throw se;
        } catch (Exception e) {
            if (ar != null) {
                if (rListener != null) {
                    try { ar.removeOnRoutingChangedListener(rListener); } catch (Throwable ignored) {}
                }
                try { ar.release(); } catch (Exception ignored) {}
            }
            return null;
        }
    }

    // ---- Real-time capture loop ----

    @SuppressLint("NewApi")
    private void capLoop(AudioRecord myRec,
                         @Nullable AudioRouting.OnRoutingChangedListener myRoutingListener,
                         RandomAccessFile myRaf,
                         AtomicBoolean callerTookOwnership,
                         AtomicBoolean loopInFinally,
                         long myGen,
                         int hwSampleRate,
                         int targetSessionRate,
                         AudioInputDevice.InputChannelMode channelMode,
                         @Nullable FloatRingBuffer monitorRing) {
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
        } catch (Throwable ignored) {}

        final int hwSr = hwSampleRate > 0 ? hwSampleRate : DEFAULT_SAMPLE_RATE;
        final int sessSr = targetSessionRate > 0 ? targetSessionRate : DEFAULT_SAMPLE_RATE;
        final boolean monitoringActive = (monitorRing != null);
        final int framesPerRead = monitoringActive
                ? InputMonitorEngine.resolveLowLatencyBurstFrames(captureAudioManager)
                : Math.max(160, hwSr / 50);
        final int maxWarmupSkipFrames = hwSr / 3; // ~333 ms at hardware capture rate
        final float warmupSilenceFloor = 0.004f;  // ~ -48 dBFS hardware preamp ramp floor
        int warmupSettleChunks = Math.max(1, (int) Math.ceil((hwSr * 0.040) / framesPerRead));

        final int outCh;
        final int myChannels;
        final boolean myFloatNative;
        synchronized (lock) {
            outCh = Math.max(1, channels);
            myChannels = Math.max(1, actualChannels);
            myFloatNative = floatNative;
        }

        final boolean needResample = (hwSr != sessSr);
        final StreamingResampler resampler = needResample
                ? new StreamingResampler(hwSr, sessSr, outCh) : null;
        final int maxOutFrames = (int) Math.ceil(framesPerRead * (double) sessSr / hwSr) + 16;

        byte[] out = new byte[maxOutFrames * outCh * 4];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        final java.nio.FloatBuffer fb = bb.asFloatBuffer();
        float[] fReadBuf = myFloatNative ? new float[framesPerRead * myChannels] : null;
        short[] sReadBuf = !myFloatNative ? new short[framesPerRead * myChannels] : null;
        float[] channelSelectedBuf = new float[framesPerRead * outCh];
        float[] resampledBuf = needResample ? new float[maxOutFrames * outCh] : null;

        // Zipper-free per-frame gain slewing state (~5 ms time constant at sessionSampleRate)
        final float slewAlpha = 1f - (float) Math.exp(-1.0 / (0.005 * sessSr));
        float curGain = (float) Math.pow(10.0, liveGainDb / 20.0);

        long lastHeaderPatchElapsedMs = SystemClock.elapsedRealtime();
        int transientErrors = 0;
        boolean micWarmupActive = true;
        int warmupSkippedFrames = 0;

        try {
            while (capRun && captureGen == myGen) {
                AudioRecord ar = myRec;
                if (ar == null) break;

                int rawFrames;
                if (myFloatNative) {
                    int n = ar.read(fReadBuf, 0, fReadBuf.length, AudioRecord.READ_BLOCKING);
                    if (n <= 0) {
                        if (n < 0 && ++transientErrors > 8) {
                            synchronized (lock) {
                                if (captureGen == myGen && capRun) {
                                    captureError = "Microphone disconnected or unavailable; recording paused";
                                    captureErrorRes = R.string.err_capture_mic_unavailable;
                                }
                            }
                            break;
                        }
                        try { Thread.sleep(10); } catch (InterruptedException ie) { break; }
                        continue;
                    }
                    transientErrors = 0;
                    rawFrames = n / myChannels;
                } else {
                    int n = ar.read(sReadBuf, 0, sReadBuf.length, AudioRecord.READ_BLOCKING);
                    if (n <= 0) {
                        if (n < 0 && ++transientErrors > 8) {
                            synchronized (lock) {
                                if (captureGen == myGen && capRun) {
                                    captureError = "Microphone disconnected or unavailable; recording paused";
                                    captureErrorRes = R.string.err_capture_mic_unavailable;
                                }
                            }
                            break;
                        }
                        try { Thread.sleep(10); } catch (InterruptedException ie) { break; }
                        continue;
                    }
                    transientErrors = 0;
                    rawFrames = n / myChannels;
                }

                // 1. InputChannelMode channel selection + channel-isolated pre-fader peak.
                float prePeak = 0f;
                for (int f = 0; f < rawFrames; f++) {
                    float s0;
                    float s1;
                    if (myFloatNative) {
                        s0 = fReadBuf[f * myChannels];
                        if (!Float.isFinite(s0)) s0 = 0f;
                        s1 = myChannels > 1 ? fReadBuf[f * myChannels + 1] : s0;
                        if (!Float.isFinite(s1)) s1 = 0f;
                    } else {
                        s0 = sReadBuf[f * myChannels] / 32768f;
                        s1 = myChannels > 1 ? sReadBuf[f * myChannels + 1] / 32768f : s0;
                    }

                    float outL;
                    float outR;
                    float selPeak;
                    if (myChannels >= 2) {
                        switch (channelMode) {
                            case MONO_CH1:
                                outL = s0;
                                outR = s0;
                                selPeak = Math.abs(s0);
                                break;
                            case MONO_CH2:
                                outL = s1;
                                outR = s1;
                                selPeak = Math.abs(s1);
                                break;
                            case MONO_MIX: {
                                float mix = s0 * 0.5f + s1 * 0.5f;
                                outL = mix;
                                outR = mix;
                                selPeak = Math.abs(mix);
                                break;
                            }
                            case AUTO_STEREO:
                            default:
                                if (outCh == 2) {
                                    outL = s0;
                                    outR = s1;
                                    selPeak = Math.max(Math.abs(s0), Math.abs(s1));
                                } else {
                                    float mix = s0 * 0.5f + s1 * 0.5f;
                                    outL = mix;
                                    outR = mix;
                                    selPeak = Math.abs(mix);
                                }
                                break;
                        }
                    } else {
                        outL = s0;
                        outR = s0;
                        selPeak = Math.abs(s0);
                    }

                    if (selPeak > prePeak) prePeak = selPeak;
                    if (outCh == 2) {
                        channelSelectedBuf[f * 2] = outL;
                        channelSelectedBuf[f * 2 + 1] = outR;
                    } else {
                        channelSelectedBuf[f] = outL;
                    }
                }

                // 2. Channel-isolated warmup detection AFTER InputChannelMode selection.
                if (micWarmupActive) {
                    boolean sawSignal = prePeak > warmupSilenceFloor;
                    warmupSkippedFrames += rawFrames;
                    if (sawSignal) {
                        if (warmupSettleChunks > 0 && warmupSkippedFrames < maxWarmupSkipFrames) {
                            warmupSettleChunks--;
                            continue;
                        }
                        micWarmupActive = false;
                    } else if (warmupSkippedFrames < maxWarmupSkipFrames) {
                        continue;
                    } else {
                        micWarmupActive = false;
                    }
                }

                // 3. Unconditional StreamingResampler when hwSr != sessSr.
                float[] procBuf;
                int frames;
                if (needResample && resampler != null && resampledBuf != null) {
                    frames = resampler.process(channelSelectedBuf, rawFrames, resampledBuf);
                    if (frames <= 0) {
                        continue;
                    }
                    procBuf = resampledBuf;
                } else {
                    procBuf = channelSelectedBuf;
                    frames = rawFrames;
                }

                // 4. Slewed input gain trim (-18..+24 dB) + C1-continuous soft-clip guard.
                final float targetGain = (float) Math.pow(10.0, liveGainDb / 20.0);
                final boolean softClip = liveSoftClipGuard;
                float postPeak = 0f;
                if (!needResample && Math.abs(targetGain - 1.0f) <= 1e-5f
                        && Math.abs(curGain - 1.0f) <= 1e-5f && !softClip) {
                    postPeak = prePeak;
                } else {
                    for (int f = 0; f < frames; f++) {
                        // Advance curGain ONCE per frame so L/R share identical gain step.
                        curGain += (targetGain - curGain) * slewAlpha;
                        int base = f * outCh;
                        for (int c = 0; c < outCh; c++) {
                            float x = procBuf[base + c] * curGain;
                            if (softClip) {
                                float ax = Math.abs(x);
                                if (ax > 0.944f) {
                                    x = Math.copySign(
                                            0.944f + 0.056f * (float) Math.tanh((ax - 0.944f) / 0.056f),
                                            x);
                                }
                            }
                            if (!Float.isFinite(x)) x = 0f;
                            procBuf[base + c] = x;
                            float ax = Math.abs(x);
                            if (ax > postPeak) postPeak = ax;
                        }
                    }
                }

                // 5. Push to FloatRingBuffer BEFORE raf.write() so disk spikes never starve monitoring.
                if (monitorRing != null) {
                    monitorRing.offer(procBuf, 0, frames);
                }

                // Pack into little-endian ByteBuffer for punch-in/out & raf.write().
                bb.clear();
                int totalFloats = frames * outCh;
                for (int i = 0; i < totalFloats; i++) {
                    bb.putFloat(procBuf[i]);
                }

                boolean reachedPunchOut = false;
                long chunkStart;
                long localPunchOutFrame;
                float[] localPunchInBuf;
                int localPunchInOffset;
                float[] localPunchOutBuf;
                synchronized (lock) {
                    chunkStart = cursorFrame;
                    localPunchOutFrame = punchOutFrame;
                    localPunchOutBuf = punchOutFrame > 0 ? punchOutFadeBuf : null;
                    if (punchOutFrame > 0 && chunkStart + frames >= punchOutFrame) {
                        frames = (int) Math.max(0, punchOutFrame - chunkStart);
                        reachedPunchOut = true;
                    }
                    localPunchInBuf = punchInFadeBuf;
                    localPunchInOffset = punchInFadeOffset;
                    if (reachedPunchOut) {
                        punchOutFrame = -1L;
                        punchOutFadeBuf = null;
                    }
                }
                if (frames <= 0) break;

                if (localPunchInBuf != null) {
                    int totalFadeFrames = localPunchInBuf.length / outCh;
                    int remFade = totalFadeFrames - localPunchInOffset;
                    int fadeN = Math.min(remFade, frames);
                    if (fadeN > 0) {
                        fb.clear();
                        for (int f = 0; f < fadeN; f++) {
                            int fadeIdx = localPunchInOffset + f;
                            float wIn = (fadeIdx + 0.5f) / totalFadeFrames;
                            float wOut = 1.0f - wIn;
                            for (int c = 0; c < outCh; c++) {
                                int bufIdx = f * outCh + c;
                                int srcIdx = fadeIdx * outCh + c;
                                fb.put(bufIdx, localPunchInBuf[srcIdx] * wOut
                                        + fb.get(bufIdx) * wIn);
                            }
                        }
                        localPunchInOffset += fadeN;
                    }
                    synchronized (lock) {
                        if (punchInFadeBuf == localPunchInBuf) {
                            if (localPunchInOffset >= totalFadeFrames) {
                                punchInFadeBuf = null;
                                punchInFadeOffset = 0;
                            } else {
                                punchInFadeOffset = localPunchInOffset;
                            }
                        }
                    }
                }

                if (localPunchOutFrame > 0 && localPunchOutBuf != null) {
                    int totalFadeFrames = localPunchOutBuf.length / outCh;
                    if (totalFadeFrames > 0) {
                        long fadeStart = localPunchOutFrame - totalFadeFrames;
                        long chunkEnd = chunkStart + frames;
                        if (chunkEnd > fadeStart) {
                            long fStart = Math.max(chunkStart, fadeStart);
                            long fEnd = Math.min(chunkEnd, localPunchOutFrame);
                            if (fEnd > fStart) {
                                fb.clear();
                                for (long f = fStart; f < fEnd; f++) {
                                    int bufIdx = (int) (f - fadeStart);
                                    int chunkFrameIdx = (int) (f - chunkStart);
                                    float alpha = (float) (bufIdx + 1) / (float) (totalFadeFrames + 1);
                                    float wIn = 1.0f - alpha;
                                    for (int c = 0; c < outCh; c++) {
                                        int bIdx = chunkFrameIdx * outCh + c;
                                        int fIdx = bufIdx * outCh + c;
                                        fb.put(bIdx, fb.get(bIdx) * wIn
                                                + localPunchOutBuf[fIdx] * alpha);
                                    }
                                }
                            }
                        }
                    }
                }

                int bytes = frames * outCh * 4;
                long writtenStartFrame;
                long writtenEndFrame;
                synchronized (lock) {
                    if (raf != null && raf == myRaf && capRun && captureGen == myGen) {
                        try {
                            writtenStartFrame = cursorFrame;
                            raf.write(out, 0, bytes);
                            cursorFrame += frames;
                            writtenEndFrame = cursorFrame;
                            long endBytes = cursorFrame * outCh * 4L;
                            if (endBytes > dataBytes) dataBytes = endBytes;
                            lastChunkElapsedNanos = SystemClock.elapsedRealtimeNanos();
                        } catch (Exception e) {
                            captureError = "Could not write to storage (disk full or card removed); recording paused";
                            captureErrorRes = R.string.err_capture_write_failed;
                            break;
                        }
                    } else {
                        break;
                    }
                }

                float clampedPre = Math.max(0f, Math.min(1f, prePeak));
                float clampedPost = Math.max(0f, Math.min(1f, postPeak));
                lastPreFaderPeak = clampedPre;
                lastPostFaderPeak = clampedPost;
                clipping = (postPeak >= 0.944f);
                lastRawPeak = clampedPost;
                recordLivePeakChunk(clampedPost, writtenStartFrame, writtenEndFrame);
                if (reachedPunchOut) {
                    break;
                }

                // Chunk-duration-normalized peak smoothing (identical ballistics at 2.6 ms & 20 ms)
                float dt = frames / (float) sessSr;
                float smoothAlpha = 1f - (float) Math.exp(-dt / 0.045f);
                lastSmoothedPeak += (clampedPost - lastSmoothedPeak) * smoothAlpha;
                level = lastSmoothedPeak;

                // Time-based header patching (>= 1200 ms) instead of chunk-count
                long nowElapsed = SystemClock.elapsedRealtime();
                if (nowElapsed - lastHeaderPatchElapsedMs >= 1200L) {
                    lastHeaderPatchElapsedMs = nowElapsed;
                    synchronized (lock) {
                        if (raf == myRaf && captureGen == myGen) {
                            patchHeaderLocked();
                        }
                        if (rawFile != null
                                && !hasDiskRoom(rawFile.getParentFile(), MIN_FREE_RECORD_BYTES)) {
                            if (captureGen == myGen && capRun) {
                                captureError = "Storage full; recording paused. Save or free space, then resume.";
                                captureErrorRes = R.string.err_capture_storage_full;
                                try {
                                    CrashLog.breadcrumb(captureAppContext,
                                            "capture stopped: low disk space");
                                } catch (Exception ignored) {}
                            }
                            break;
                        }
                    }
                    lastHeaderPatch = System.currentTimeMillis();
                }
            }
        } catch (Throwable fatal) {
            boolean logged = false;
            synchronized (lock) {
                if (captureGen == myGen && capRun && captureError == null) {
                    captureError = "Recording stopped unexpectedly ("
                            + fatal.getClass().getSimpleName() + "); partial take kept";
                    logged = true;
                }
            }
            if (logged) {
                try {
                    CrashLog.breadcrumb(captureAppContext,
                            "capture stopped: " + fatal);
                } catch (Exception ignored) {}
            }
        } finally {
            boolean unexpectedExit = false;
            boolean shouldCleanup;
            boolean headerPatched = false;
            boolean sameGen;
            boolean ownSharedAudio = false;
            InputMonitorEngine monToStop = null;
            synchronized (lock) {
                sameGen = (captureGen == myGen);
                if (loopInFinally != null) {
                    loopInFinally.set(true);
                }
                if (raf == myRaf && sameGen) {
                    patchHeaderLocked();
                    headerPatched = true;
                }
                if (capRun && capThread == Thread.currentThread()) {
                    capRun = false;
                    unexpectedExit = true;
                    recorder = null;
                    activeRoutingListener = null;
                    capThread = null;
                    capOwnerClaimed = null;
                    capLoopInFinally = null;
                    if (raf == myRaf) {
                        raf = null;
                    }
                    persistLivePeaksSidecar(rawFile);
                    state = State.PAUSED;
                    level = 0f;
                    lastPreFaderPeak = 0f;
                    lastPostFaderPeak = 0f;
                    clipping = false;
                }
                if (unexpectedExit) {
                    ownSharedAudio = (state != State.RECORDING
                            && !startingCapture
                            && !switchingDevice);
                    if (ownSharedAudio) {
                        monToStop = activeMonitorEngine;
                        activeMonitorEngine = null;
                        activeMonitorRing = null;
                    }
                }
                shouldCleanup = callerTookOwnership == null || !callerTookOwnership.get();
            }
            if (shouldCleanup) {
                if (myRec != null) {
                    if (myRoutingListener != null) {
                        try {
                            myRec.removeOnRoutingChangedListener(myRoutingListener);
                        } catch (Throwable ignored) {}
                    }
                    try {
                        myRec.stop();
                    } catch (Exception ignored) {}
                    try {
                        myRec.release();
                    } catch (Exception ignored) {}
                }
                if (myRaf != null) {
                    if (!headerPatched && sameGen) {
                        try {
                            long fileLen = myRaf.length();
                            if (fileLen >= 44L) {
                                Dsp.WavHeader parsed = null;
                                try {
                                    parsed = Dsp.parseWavHeader(myRaf);
                                } catch (Exception ignored) {}
                                long dataStart = (parsed != null && parsed.dataStart >= 44L)
                                        ? parsed.dataStart : 44L;
                                long actualData = Math.max(0L, fileLen - dataStart);
                                long riffSize = (dataStart - 8L) + actualData;
                                int riffSizeLe = (riffSize >= 0xFFFFFFFFL || actualData >= 0xFFFFFFFFL)
                                        ? (int) 0xFFFFFFFFL : (int) riffSize;
                                int dataSizeLe = (actualData >= 0xFFFFFFFFL)
                                        ? (int) 0xFFFFFFFFL : (int) actualData;
                                ByteBuffer sz = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
                                sz.putInt(riffSizeLe);
                                myRaf.seek(4);
                                myRaf.write(sz.array());
                                sz.clear();
                                sz.putInt(dataSizeLe);
                                myRaf.seek(dataStart - 4L);
                                myRaf.write(sz.array());
                            }
                        } catch (Exception ignored) {}
                    }
                    try {
                        myRaf.close();
                    } catch (Exception ignored) {}
                }
            }
            if (unexpectedExit) {
                if (ownSharedAudio) {
                    if (monToStop != null) {
                        monToStop.stop();
                    }
                    try {
                        MicSupport.clearBluetoothMicRouting(captureAudioManager);
                    } catch (Throwable ignored) {}
                }
                ConversionService.onRecordingStateChanged();
                RecordingService.onRecordingStateChanged();
            }
        }
    }

    private void closeRafLocked() {
        if (raf != null) {
            try {
                raf.close();
            } catch (Exception ignored) {}
            raf = null;
        }
    }

    private void patchHeaderLocked() {
        if (rawFile == null) return;
        try {
            if (raf != null) {
                long pos = raf.getFilePointer();
                try {
                    patchHeaderFileLocked(raf);
                } finally {
                    raf.seek(pos);
                }
            } else {
                RandomAccessFile w = new RandomAccessFile(rawFile, "rw");
                try {
                    patchHeaderFileLocked(w);
                } finally {
                    try {
                        w.close();
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
    }

    private void patchHeaderFileLocked(RandomAccessFile target) throws Exception {
        Dsp.WavHeader parsed = null;
        if (target.length() >= 44L) {
            try {
                parsed = Dsp.parseWavHeader(target);
            } catch (Exception ignored) {}
        }
        if (parsed != null && parsed.dataStart > 44L) {
            long riffSize = (parsed.dataStart - 8L) + dataBytes;
            int riffSizeLe = (riffSize >= 0xFFFFFFFFL || dataBytes >= 0xFFFFFFFFL)
                    ? (int) 0xFFFFFFFFL : (int) riffSize;
            int dataSizeLe = (dataBytes >= 0xFFFFFFFFL)
                    ? (int) 0xFFFFFFFFL : (int) dataBytes;
            ByteBuffer sz = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
            sz.putInt(riffSizeLe);
            target.seek(4);
            target.write(sz.array());
            sz.clear();
            sz.putInt(dataSizeLe);
            target.seek(parsed.dataStart - 4L);
            target.write(sz.array());
        } else {
            byte[] hdr = wavHeader(channels, sessionSampleRate, dataBytes);
            target.seek(0);
            target.write(hdr);
        }
    }

    private static void writeHeaderNew(File f, int ch, int sampleRate, long bytes) throws Exception {
        RandomAccessFile w = new RandomAccessFile(f, "rw");
        try {
            w.setLength(0);
            w.write(wavHeader(ch, sampleRate, bytes));
        } finally {
            try {
                w.close();
            } catch (Exception ignored) {}
        }
    }

    static byte[] wavHeader(int ch, int sampleRate, long bytes) {
        int sr = sampleRate > 0 ? sampleRate : DEFAULT_SAMPLE_RATE;
        return Dsp.wavFloatHeader(ch, sr, bytes);
    }

    private static void writePending(File raw, String name, int ch, int sampleRate)
            throws java.io.IOException {
        int sr = sampleRate > 0 ? sampleRate : DEFAULT_SAMPLE_RATE;
        JSONObject o = new JSONObject();
        try {
            o.put("name", name);
            o.put("sampleRate", sr);
            o.put("channels", ch);
            o.put("startedAt", System.currentTimeMillis());
        } catch (Exception e) {
            throw new java.io.IOException("pending marker unserializable", e);
        }
        java.io.FileWriter w = new java.io.FileWriter(pendingFor(raw) + ".tmp");
        try {
            w.write(o.toString());
            w.flush();
        } finally {
            w.close();
        }
        File tmp = new File(pendingFor(raw) + ".tmp");
        if (!tmp.renameTo(pendingFor(raw))) {
            // noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new java.io.IOException("pending marker rename failed: "
                    + pendingFor(raw));
        }
    }

    private static File uniqueRaw(File dir, String base) throws java.io.IOException {
        if (dir == null) {
            throw new java.io.IOException("Target directory is null");
        }
        String safeBase = sanitize(base);
        String dirCanonical = dir.getCanonicalPath();
        String dirPrefix = dirCanonical.endsWith(File.separator)
                ? dirCanonical : dirCanonical + File.separator;
        String stamp = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
                .format(new Date());
        File c = new File(dir, safeBase + "_" + stamp + ".raw.wav");
        if (!c.getCanonicalPath().startsWith(dirPrefix)) {
            throw new java.io.IOException("Raw session path escapes target directory");
        }
        if (!c.exists()) return c;
        int i = 2;
        while (true) {
            File n = new File(dir, safeBase + "_" + stamp + " (" + i
                    + ").raw.wav");
            if (!n.getCanonicalPath().startsWith(dirPrefix)) {
                throw new java.io.IOException("Raw session path escapes target directory");
            }
            if (!n.exists()) return n;
            i++;
        }
    }

    // ---- recovery scan ----

    public static List<Unfinished> scanUnfinished(Context ctx) {
        List<Unfinished> out = new ArrayList<>();
        try {
            File dir = takesDir(ctx);
            File[] files = dir.listFiles();
            if (files == null) return out;
            File activeRaw;
            File activeParentRaw;
            RecordingEngine eng = get();
            synchronized (eng.lock) {
                activeRaw = eng.rawFile;
                activeParentRaw = eng.parentRawFile;
            }
            for (File f : files) {
                if (!f.isFile() || !f.getName().endsWith(".pending")) continue;
                String rawName = f.getName().substring(
                        0, f.getName().length() - ".pending".length());
                if (rawName.contains("_subrep_")) continue;
                File raw = new File(dir, rawName);
                if (activeRaw != null && (raw.equals(activeRaw)
                        || raw.getAbsolutePath().equals(activeRaw.getAbsolutePath()))) {
                    continue;
                }
                if (activeParentRaw != null && (raw.equals(activeParentRaw)
                        || raw.getAbsolutePath().equals(activeParentRaw.getAbsolutePath()))) {
                    continue;
                }
                if (new File(raw.getAbsolutePath() + ".conv.json").exists()) {
                    continue;
                }
                long payload = payloadBytesOf(raw);
                if (!raw.exists() || payload <= 0) {
                    // noinspection ResultOfMethodCallIgnored
                    f.delete();
                    if (raw.exists()) {
                        // noinspection ResultOfMethodCallIgnored
                        raw.delete();
                    }
                    WaveformView.deletePeaksSidecar(raw);
                    continue;
                }
                String name = rawName.replaceFirst("\\.[^.]+$", "").replace('_', ' ');
                int ch = 2;
                int sr = -1;
                try {
                    java.io.FileInputStream in = new java.io.FileInputStream(f);
                    try {
                        byte[] buf = new byte[(int) Math.min(f.length(), 4096)];
                        int n = in.read(buf);
                        String txt = n > 0 ? new String(buf, 0, n, "UTF-8") : "{}";
                        JSONObject o = new JSONObject(txt);
                        name = o.optString("name", name);
                        ch = o.optInt("channels", 2);
                        sr = o.optInt("sampleRate", -1);
                    } finally {
                        try {
                            in.close();
                        } catch (Exception ignored) {}
                    }
                    if (ch < 1) ch = 2;
                } catch (Exception ignored) {}
                if (sr <= 0) {
                    try {
                        Dsp.WavHeader h = Dsp.parseWavHeader(raw);
                        if (h != null && h.sampleRate > 0) sr = h.sampleRate;
                    } catch (Exception ignored) {}
                }
                if (sr <= 0) sr = DEFAULT_SAMPLE_RATE;
                long ms = payload * 1000L / ((long) sr * ch * 4L);
                out.add(new Unfinished(raw, name, ch, sr, ms));
            }
        } catch (Exception ignored) {}
        return out;
    }

    public static boolean deleteUnfinished(File raw) {
        boolean ok = true;
        try {
            WaveformView.deletePeaksSidecar(raw);
            // noinspection ResultOfMethodCallIgnored
            pendingFor(raw).delete();
            if (raw.exists() && !raw.delete()) ok = false;
        } catch (Exception e) {
            ok = false;
        }
        return ok;
    }

    public static long payloadBytesOf(File raw) {
        if (raw == null || !raw.exists()) return 0;
        try (RandomAccessFile r = new RandomAccessFile(raw, "r")) {
            Dsp.WavHeader h = Dsp.parseWavHeader(r);
            return Math.max(0, raw.length() - h.dataStart);
        } catch (Exception e) {
            try {
                return Math.max(0, raw.length() - 44);
            } catch (Exception ex) {
                return 0;
            }
        }
    }

    // ---- Package-private test helpers ----

    void setStartingCaptureForTesting(boolean value, long gen, @Nullable CountDownLatch settleLatch) {
        synchronized (lock) {
            startingCapture = value;
            startingCaptureGen = value ? gen : -1L;
            if (value) {
                captureGen = gen;
            }
        }
        activeSettleLatch.set(settleLatch);
    }

    void setSwitchingDeviceForTesting(boolean value, long gen) {
        synchronized (lock) {
            switchingDevice = value;
            switchingDeviceGen = value ? gen : -1L;
            if (value) {
                captureGen = gen;
            }
        }
    }

    boolean isStartingCaptureForTesting() {
        return startingCapture;
    }

    boolean isSwitchingDeviceForTesting() {
        return switchingDevice;
    }
}
