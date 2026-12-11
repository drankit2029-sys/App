package com.takeone.studio;

import android.content.Context;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;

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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Crash-safe 32-bit float capture engine.
 *
 * Audio is streamed straight to a permanent 32-bit float WAV file (IEEE
 * float, 48 kHz) under the user-chosen take name. A sibling
 * {@code .pending} marker means "unfinalised": it is created when the
 * session starts and deleted only on a clean finalize/discard, so a crash
 * (or process kill) always leaves a recoverable trace that is picked up on
 * the next app start.
 */
public final class RecordingEngine {

    public enum State { IDLE, RECORDING, PAUSED }

    public static final int SAMPLE_RATE = 48000;

    private static final RecordingEngine INSTANCE = new RecordingEngine();

    public static RecordingEngine get() {
        return INSTANCE;
    }

    /** One unfinished (unfinalised) raw take found on disk. */
    public static final class Unfinished {
        public final File rawFile;
        public final String name;
        public final int channels;
        public final long durationMs;

        Unfinished(File rawFile, String name, int channels, long durationMs) {
            this.rawFile = rawFile;
            this.name = name;
            this.channels = channels;
            this.durationMs = durationMs;
        }
    }

    private final Object lock = new Object();

    public volatile State state = State.IDLE;
    private final AtomicBoolean saveInProgress = new AtomicBoolean(false);
    public volatile String takeName;
    public volatile File rawFile;
    /** Output channels of the streamed float WAV (1 mono / 2 stereo). */
    public volatile int channels = 2;
    public volatile long dataBytes = 0;
    public volatile float level = 0f;
    /** Live waveform interpolation pacing (prevents post-resume speed spikes). */
    private volatile long lastLiveInterpNs;
    private volatile long lastLiveInterpFrames;
    /** Set by capLoop when the take ends unexpectedly (disk full, mic lost). */
    public volatile String captureError;
    public volatile int captureErrorRes;
    public volatile String captureErrorArg;
    private volatile long lastChunkElapsedNanos = 0L;
    private volatile float lastSmoothedPeak = 0.02f;
    private volatile float lastRawPeak = 0f;

    /**
     * Live waveform peaks accumulated continuously inside {@code capLoop()},
     * including while the app is backgrounded under {@link RecordingService}.
     * Lets {@link WaveformView} restore the exact live waveform in <1 ms on
     * notification tap / resume with zero WAV rescanning and identical shape.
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
    private static final float REC_DETAIL_FPB = 1200f;
    private final Object peaksLock = new Object();
    private float[] recOverview = new float[256];
    private int recOverviewCount = 0;
    private float recFramesPerBar = 2400f;
    private float[] recDetail = new float[REC_DETAIL_CAP];
    private int recDetailCount = 0;
    private long recDetailBaseFrame = 0L;
    private long recCurFrame = 0L;
    private int recOverviewPassIdx = -1;
    private int recDetailPassIdx = -1;
    /** Audio source used for the current capture (MIC or UNPROCESSED). */
    public volatile int audioSource = MediaRecorder.AudioSource.MIC;
    /** True when stereo was requested but the hardware only gave mono. */
    public volatile boolean fellBackToMono;

    private AudioRecord recorder;
    private Context captureAppContext;
    private android.media.AudioManager captureAudioManager;
    private Thread capThread;
    private Thread stoppingCapThread;
    private boolean pausing;
    private AtomicBoolean capOwnerClaimed;
    private AtomicBoolean capLoopInFinally;
    private volatile boolean capRun;
    private volatile long captureGen = 0;
    private RandomAccessFile raf;
    private boolean floatNative;
    private int actualChannels;
    private int cachedSrc = -1;
    private int cachedChCfg = -1;
    private int cachedEnc = -1;
    private int cachedWantedCh = -1;
    private long lastHeaderPatch;
    private long cursorFrame = 0;
    private long punchOutFrame = -1;
    private boolean cursorExplicit = false;
    private boolean truncateTailOnWrite = false;
    private boolean inPlaceEdited = false;
    /**
     * True while a real-time FX chain is enabled but not yet baked into the
     * raw. The save path must never adopt the incremental .part in that state:
     * it was encoded from unprocessed microphone frames.
     */
    private volatile boolean fxBakeRequired = false;
    private float[] punchInFadeBuf;
    private int punchInFadeOffset = 0;
    private float[] punchOutFadeBuf;

    /**
     * Incremental encoder following the raw file while capture runs. Null
     * when streaming is unavailable or was never started; the raw always
     * remains the source of truth and a full post-stop conversion covers
     * every case this misses.
     */
    private StreamingEncoder streaming;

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
            // 0 typically means the platform stalwart returned nothing
            // (Robolectric stub): treat as unknown, never block the user.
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

    public boolean isCapturing() {
        return state == State.RECORDING;
    }

    public long durationMs() {
        synchronized (lock) {
            int ch = Math.max(1, channels);
            return dataBytes * 1000L / ((long) SAMPLE_RATE * ch * 4L);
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
            return cursorFrame * 1000L / SAMPLE_RATE;
        }
    }

    /** Total frames currently stored in the session WAV. */
    public long totalFrames() {
        synchronized (lock) {
            int ch = Math.max(1, channels);
            return dataBytes / (ch * 4L);
        }
    }

    public boolean isActivelyRecording() {
        return state == State.RECORDING;
    }

    /**
     * Sub-chunk interpolated frame count at the current display VSYNC instant.
     * Capture advances in 20 ms chunks; this lets the waveform move every
     * display frame instead of jumping once per read.
     */
    public long liveInterpolatedFrames() {
        synchronized (lock) {
            long base = cursorFrame;
            if (state != State.RECORDING || lastChunkElapsedNanos <= 0L) {
                return base;
            }
            long now = android.os.SystemClock.elapsedRealtimeNanos();
            long elapsedNs = Math.max(0L, now - lastChunkElapsedNanos);
            long extraFrames = (elapsedNs * SAMPLE_RATE) / 1_000_000_000L;
            long maxExtra = Math.max(1L, SAMPLE_RATE / 50L);
            long interp = base + Math.min(extraFrames, maxExtra);
            // Cap the *visible* advance to the real time elapsed between
            // display frames. A short stall (backgrounded app, recents swipe,
            // notification re-entry) makes capture write a burst of buffered
            // chunks; without this cap the waveform races ahead for a second
            // or two, then appears to “slow down” as the buffer drains.
            // Long gaps legitimately snap forward (allowed is then huge).
            if (lastLiveInterpNs > 0L) {
                long allowed = ((now - lastLiveInterpNs) * SAMPLE_RATE
                        * 3L) / (1_000_000_000L * 2L) + SAMPLE_RATE / 100L;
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
        synchronized (peaksLock) {
            recOverviewCount = 0;
            recFramesPerBar = 2400f;
            recDetailCount = 0;
            recDetailBaseFrame = 0L;
            recCurFrame = 0L;
            recOverviewPassIdx = -1;
            recDetailPassIdx = -1;
        }
    }

    public void seedLivePeaks(float[] overview, int count, float fpb, long totalFrames) {
        if (overview == null || count <= 0) return;
        synchronized (peaksLock) {
            int n = Math.min(count, Math.min(overview.length, REC_MAX_OVERVIEW));
            if (recOverview.length < n) {
                int cap = recOverview.length;
                while (cap < n && cap < REC_MAX_OVERVIEW) cap = Math.min(REC_MAX_OVERVIEW, cap * 2);
                recOverview = new float[Math.max(cap, n)];
            }
            System.arraycopy(overview, 0, recOverview, 0, n);
            recOverviewCount = n;
            recFramesPerBar = fpb > 0f ? fpb : 2400f;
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
        synchronized (peaksLock) {
            if (recFramesPerBar <= 0f) recFramesPerBar = 2400f;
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

            // Update constant 25 ms (1200-frame) detail ring buffer
            if (recDetailCount == 0 || chunkStartFrame < recDetailBaseFrame) {
                long slot = Math.max(0L, (long) Math.floor(chunkStartFrame / REC_DETAIL_FPB));
                recDetailBaseFrame = Math.round(slot * REC_DETAIL_FPB);
                recDetail[0] = clampedPeak;
                recDetailCount = 1;
                recDetailPassIdx = 0;
            } else {
                int dStart = Math.max(0, (int) ((chunkStartFrame - recDetailBaseFrame) / REC_DETAIL_FPB));
                int dEnd = Math.max(dStart, (int) (((chunkEndFrame - 1L) - recDetailBaseFrame) / REC_DETAIL_FPB));
                if (dStart - recDetailCount > 320) {
                    long slot = Math.max(0L, (long) Math.floor(chunkStartFrame / REC_DETAIL_FPB));
                    recDetailBaseFrame = Math.round(slot * REC_DETAIL_FPB);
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
                        recDetailBaseFrame += Math.round(drop * REC_DETAIL_FPB);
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

    /**
     * Positions the recording/playhead cursor at `frame` while IDLE or PAUSED.
     *
     * <p>IMPORTANT: Does NOT set {@code truncateTailOnWrite = true}! When the
     * user presses Replace and records from {@code cursorFrame}, the entire take
     * forward of {@code cursorFrame} is kept intact and only the frames up to
     * where Pause is pressed are modified in-place.
     */
    public void seekCursorFrame(long frame) {
        synchronized (lock) {
            if (state == State.RECORDING) return;
            long total = totalFrames();
            cursorFrame = Math.max(0L, Math.min(total, frame));
            punchOutFrame = -1L;
            cursorExplicit = true;
            truncateTailOnWrite = false;
            resetLivePeakPass();
        }
    }

    /**
     * Arms a bounded punch-in overwrite across `[startFrame, endFrame)`.
     * Capture automatically pauses with a 5 ms crossfade when `endFrame` is reached.
     */
    public void armPunchRange(long startFrame, long endFrame) {
        synchronized (lock) {
            if (state == State.RECORDING) return;
            long total = totalFrames();
            cursorFrame = Math.max(0L, Math.min(total, startFrame));
            punchOutFrame = (endFrame > cursorFrame)
                    ? Math.min(total, endFrame) : -1L;
            cursorExplicit = true;
            truncateTailOnWrite = false;
            resetLivePeakPass();
        }
    }

    // Parent session stash when inside "Select & Replace" sub-editor mode
    private File parentRawFile;
    private String parentTakeName;
    private int parentChannels = 2;
    private long parentDataBytes = 0;
    private long parentSelStartFrame = 0;
    private long parentSelEndFrame = 0;

    /**
     * No-op hook retained for callers: never probe or hold AudioRecord open on
     * a background thread while the user is scrubbing, as concurrent HAL queries
     * can race openRecorderLocked() when the user taps Resume.
     */
    public void warmUpMic(final Context ctx, final int requestedSource,
                          final int wantedOutCh) {
        // Intentionally empty: openRecorderLocked() opens AudioRecord cleanly on demand.
    }

    public void releaseWarmMic() {
        // No idle AudioRecord held open; nothing to release.
    }

    /**
     * Enters a dedicated sub-session for "Select & Replace" so the replacement
     * take is recorded and edited in its own float WAV session before splicing
     * into the parent take.
     */
    public void enterSelectAndReplaceSubSession(Context ctx, long selStartFrame,
                                                long selEndFrame) throws Exception {
        if (state == State.RECORDING) pauseCapture();
        synchronized (lock) {
            endStreamingAbortLocked();
            File subFile = new File(takesDir(ctx),
                    sanitize(takeName != null ? takeName : "Take")
                            + "_subrep_" + System.nanoTime() + ".wav");
            try {
                writeHeaderNew(subFile, channels, 0);
                writePendingMarker(subFile, takeName, channels);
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
            parentDataBytes = dataBytes;
            parentSelStartFrame = selStartFrame;
            parentSelEndFrame = selEndFrame;

            rawFile = subFile;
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
     * into `[parentSelStartFrame, parentSelEndFrame)` of the parent take when
     * `commit == true` (or discarding the sub-session when `commit == false`).
     */
    public void exitSelectAndReplaceSubSession(boolean commit,
                                               EditEngine.UndoJournal undo) throws Exception {
        if (!isInSubSession()) return;
        if (state == State.RECORDING) pauseCapture();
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
                    dataBytes = newBytes;
                    parentRawFile = null;
                    parentTakeName = null;
                    parentChannels = 2;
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
                    dataBytes = payloadBytesOf(parent);
                    parentRawFile = null;
                    parentTakeName = null;
                    parentChannels = 2;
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
                    dataBytes = payloadBytesOf(parent);
                    parentRawFile = null;
                    parentTakeName = null;
                    parentChannels = 2;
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
     * When pausing an in-place mid-take Replace (`cursorFrame < totalFrames`),
     * fades in the first 240 frames (5 ms) of the surviving future audio so the
     * punch-out transition has zero click.
     */
    private void crossfadeOutOnPauseLocked() {
        if (rawFile == null || !rawFile.exists()) return;
        try {
            int ch = Math.max(1, channels);
            long frameBytes = ch * 4L;
            long totalFrames = dataBytes / frameBytes;
            if (cursorFrame > 0 && cursorFrame < totalFrames) {
                int fade = (int) Math.min(Dsp.CROSSFADE_FRAMES,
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

    /** True once an edit/DSP bake or undo changed the raw in place. */
    public boolean isInPlaceEdited() {
        synchronized (lock) {
            return inPlaceEdited;
        }
    }

    /**
     * Marks that a real-time FX chain is enabled but not yet baked into the raw.
     * Set by the studio whenever the user turns an effect on and cleared again
     * after {@link EditEngine#applyDspToRange} has committed it, so the save
     * path can refuse to adopt an incremental part encoded without the FX.
     */
    public void setFxBakeRequired(boolean required) {
        fxBakeRequired = required;
    }

    public boolean isFxBakeRequired() {
        return fxBakeRequired;
    }

    // ---- session lifecycle ----

    /** Begin a new named session (creates the raw file + pending marker). */
    public void startNewSession(Context ctx, String name, int outChannels) throws Exception {
        synchronized (lock) {
            if (rawFile != null) throw new IllegalStateException("session active");
            endStreamingAbortLocked();
            takeName = sanitize(name);
            channels = outChannels == 1 ? 1 : 2;
            File dir = takesDir(ctx);
            File candidate = uniqueRaw(dir, takeName);
            try {
                writeHeaderNew(candidate, channels, 0);
                writePending(candidate, takeName, channels);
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
            clearLivePeaks();
        }
    }

    /** Back-compat: stereo session. */
    public void startNewSession(Context ctx, String name) throws Exception {
        startNewSession(ctx, name, 2);
    }

    /** Marker that a raw file is streamed but not yet finalised. */
    public static void writePendingMarker(File raw, String name, int ch)
            throws java.io.IOException {
        writePending(raw, name, ch);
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
        synchronized (lock) {
            if (rawFile != null) throw new IllegalStateException("session active");
            rawFile = raw;
            takeName = sanitize(name);
            channels = Math.max(1, ch);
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
            if (!pendingFor(raw).exists()) writePending(raw, takeName, channels);
            state = State.IDLE;
            level = 0f;
            lastRawPeak = 0f;
            clearLivePeaks();
            // A kill mid-write can leave the RIFF size fields stale even when
            // the payload is intact; normalise them before the editor opens.
            patchHeaderLocked();
        }
    }

    /** Rename the session (file on disk moves too when idle/paused). */
    public void renameSession(Context ctx, String newName) throws Exception {
        synchronized (lock) {
            if (state == State.RECORDING) throw new IllegalStateException("recording");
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
                writePending(rawFile, clean, channels);
                endStreamingAbortLocked();
            }
            takeName = clean;
        }
        ConversionService.onRecordingStateChanged();
        RecordingService.onRecordingStateChanged();
    }

    public void clearSession() {
        synchronized (lock) {
            endStreamingAbortLocked();
            state = State.IDLE;
            takeName = null;
            rawFile = null;
            channels = 2;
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
            parentRawFile = null;
            parentTakeName = null;
            parentChannels = 2;
            parentDataBytes = 0L;
        }
        ConversionService.onRecordingStateChanged();
        RecordingService.onRecordingStateChanged();
    }

    // ---- incremental background encoding ----

    public void beginStreaming(Context ctx, RecordPreset preset,
                               SaveFormat format) {
        synchronized (lock) {
            if (streaming != null || rawFile == null) return;
            // Never start the append-only incremental encoder when replacing
            // mid-file or after an in-place edit: it would race ahead and encode
// the entire un-replaced file on disk in milliseconds!
            // cursorFrame == 0 means a freshly attached/imported session parked
            // at the start of the take: nothing has been replaced yet, so the
            // append-only encoder is still safe (and required, see
            // ConversionConcurrencyTest.abandonedAdoptLeavesNoEncoderOnThePartFile).
            if (inPlaceEdited || fxBakeRequired || (dataBytes > 0 && cursorFrame > 0
                    && cursorFrame < totalFrames())) {
                return;
            }
            try {
                streaming = StreamingEncoder.start(preset, format,
                        Math.max(1, channels), rawFile);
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
                        Math.max(1, channels), rawFile);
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

    public void startCapture(Context ctx, int requestedSource) throws Exception {
        if (saveInProgress.get()) throw new IllegalStateException("save in progress");
        // Release any pre-warmed low-latency speaker AudioTrack before opening
        // AudioRecord so the output HAL never conflicts with mic capture.
        RawFloatPlayer.releaseWarmSpeaker();
        synchronized (lock) {
            if (ctx != null) {
                captureAppContext = ctx.getApplicationContext();
                try {
                    captureAudioManager = (android.media.AudioManager)
                            captureAppContext.getSystemService(Context.AUDIO_SERVICE);
                } catch (Throwable ignored) {}
            }
            if (rawFile == null) throw new IllegalStateException("no session");
            if (state == State.RECORDING) return;
            File diskDir = rawFile.getParentFile();
            if (diskDir != null && !hasDiskRoom(diskDir, MIN_FREE_RECORD_BYTES)) {
                throw new java.io.IOException(
                        "Not enough free storage to record (need at least 256 MB)");
            }
            captureError = null;
            raf = new RandomAccessFile(rawFile, "rw");
            try {
                dataBytes = payloadBytesOf(rawFile);
                long dataStart = wavDataStart(raf);
                int ch = Math.max(1, channels);
                long totalFrames = dataBytes / (ch * 4L);
                if (!cursorExplicit || cursorFrame < 0 || cursorFrame > totalFrames) {
                    cursorFrame = totalFrames;
                    truncateTailOnWrite = false;
                }
                punchInFadeBuf = null;
                punchInFadeOffset = 0;
                punchOutFadeBuf = null;
                if (cursorFrame < totalFrames) {
                    inPlaceEdited = true;
                    endStreamingAbortLocked();
                    int fadeInN = (int) Math.min(Dsp.CROSSFADE_FRAMES,
                            totalFrames - cursorFrame);
                    if (fadeInN > 0) {
                        punchInFadeBuf = new float[fadeInN * ch];
                        byte[] tmp = new byte[fadeInN * ch * 4];
                        raf.seek(dataStart + cursorFrame * ch * 4L);
                        raf.readFully(tmp);
                        ByteBuffer.wrap(tmp).order(ByteOrder.LITTLE_ENDIAN)
                                .asFloatBuffer().get(punchInFadeBuf);
                    }
                    if (punchOutFrame > cursorFrame && punchOutFrame <= totalFrames) {
                        int fadeOutN = (int) Math.min(Dsp.CROSSFADE_FRAMES,
                                punchOutFrame - cursorFrame);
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
            } catch (Exception | Error e) {
                try {
                    raf.close();
                } catch (Exception ignored) {}
                raf = null;
                throw e;
            }
            try {
                openRecorderLocked(requestedSource, channels);
            } catch (Exception | Error e) {
                try {
                    raf.close();
                } catch (Exception ignored) {}
                raf = null;
                throw e;
            }
            cursorExplicit = false;
            resetLivePeakPass();
            dataBytes = payloadBytesOf(rawFile);
            final AudioRecord runRec = recorder;
            final RandomAccessFile runRaf = raf;
            final AtomicBoolean callerTookOwnership = new AtomicBoolean(false);
            final AtomicBoolean loopInFinally = new AtomicBoolean(false);
            capOwnerClaimed = callerTookOwnership;
            capLoopInFinally = loopInFinally;
            final long myGen = captureGen;
            capRun = true;
            capThread = new Thread(
                    () -> capLoop(runRec, runRaf, callerTookOwnership, loopInFinally, myGen),
                    "takeone-cap");
            capThread.setPriority(Thread.MAX_PRIORITY);
            capThread.start();
            state = State.RECORDING;
            // Stay parked at cursorFrame until capLoop writes its first chunk.
            lastChunkElapsedNanos = 0L;
            lastSmoothedPeak = 0f;
            level = 0f;
            lastHeaderPatch = System.currentTimeMillis();
        }
        ConversionService.onRecordingStateChanged();
        RecordingService.onRecordingStateChanged();
    }

    /** Back-compat: capture with the session's stored source. */
    public void startCapture(Context ctx) throws Exception {
        startCapture(ctx, audioSource);
    }

    public void pauseCapture() {
        AudioRecord rec;
        Thread myCapThread;
        Thread pendingStop = null;
        boolean alreadyPausing = false;
        RandomAccessFile myRaf;
        File myRaw;
        long myGen;
        AtomicBoolean ownerClaimed;
        AtomicBoolean loopInFinally;
        synchronized (lock) {
            if (pausing || (state == State.RECORDING && capThread == null && recorder == null)) {
                pendingStop = stoppingCapThread;
                alreadyPausing = true;
                rec = null;
                myCapThread = null;
                myRaf = null;
                myRaw = null;
                myGen = 0L;
                ownerClaimed = null;
                loopInFinally = null;
            } else {
                if (state != State.RECORDING) return;
                pausing = true;
                capRun = false;
                myGen = captureGen;
                rec = recorder;
                myCapThread = capThread;
                myRaf = raf;
                myRaw = rawFile;
                ownerClaimed = capOwnerClaimed;
                loopInFinally = capLoopInFinally;
                if (ownerClaimed != null && (loopInFinally == null || !loopInFinally.get())) {
                    ownerClaimed.set(true);
                }
                stoppingCapThread = myCapThread;
                recorder = null;
                capThread = null;
                capOwnerClaimed = null;
                capLoopInFinally = null;
            }
        }
        if (alreadyPausing) {
            joinPendingStopThread(pendingStop);
            return;
        }
        boolean threadStillAlive = false;
        try {
            threadStillAlive = stopThenJoinThenRelease(
                    rec, myCapThread, myRaf, ownerClaimed, loopInFinally);
        } finally {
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
                        // Detach without closing so a future resumeCapture() cannot
                        // clobber the still-open myRaf; capLoop's finally will close it.
                        raf = null;
                    }
                    state = State.PAUSED;
                    level = 0f;
                    lastRawPeak = 0f;
                    lastChunkElapsedNanos = 0L;
                    persistLivePeaksSidecar(rawFile);
                }
            }
        }
        ConversionService.onRecordingStateChanged();
        RecordingService.onRecordingStateChanged();
    }

    public void resumeCapture(Context ctx, int requestedSource) throws Exception {
        if (saveInProgress.get()) throw new IllegalStateException("save in progress");
        // Release any pre-warmed low-latency speaker AudioTrack before opening
        // AudioRecord so the output HAL never conflicts with mic capture.
        RawFloatPlayer.releaseWarmSpeaker();
        synchronized (lock) {
            if (rawFile == null) throw new IllegalStateException("no session");
            File diskDir = rawFile.getParentFile();
            if (diskDir != null && !hasDiskRoom(diskDir, MIN_FREE_RECORD_BYTES)) {
                throw new java.io.IOException(
                        "Not enough free storage to record (need at least 256 MB)");
            }
            if (ctx != null) {
                captureAppContext = ctx.getApplicationContext();
                try {
                    captureAudioManager = (android.media.AudioManager)
                            captureAppContext.getSystemService(Context.AUDIO_SERVICE);
                } catch (Throwable ignored) {}
            }
            if (state != State.PAUSED) return;
            raf = new RandomAccessFile(rawFile, "rw");
            try {
                dataBytes = payloadBytesOf(rawFile);
                long dataStart = wavDataStart(raf);
                int ch = Math.max(1, channels);
                long totalFrames = dataBytes / (ch * 4L);
                // When resuming from PAUSED, cursorFrame is ALWAYS valid in
                // [0, totalFrames]; never reset it to totalFrames if the user
                // scrubbed back to a mid-take playhead!
                if (cursorFrame < 0 || cursorFrame > totalFrames) {
                    cursorFrame = totalFrames;
                    truncateTailOnWrite = false;
                }
                if (punchOutFrame > 0 && cursorFrame >= punchOutFrame) {
                    punchOutFrame = -1L;
                }
                punchInFadeBuf = null;
                punchInFadeOffset = 0;
                punchOutFadeBuf = null;
                if (cursorFrame < totalFrames) {
                    inPlaceEdited = true;
                    endStreamingAbortLocked();
                    int fadeInN = (int) Math.min(Dsp.CROSSFADE_FRAMES,
                            totalFrames - cursorFrame);
                    if (fadeInN > 0) {
                        punchInFadeBuf = new float[fadeInN * ch];
                        byte[] tmp = new byte[fadeInN * ch * 4];
                        raf.seek(dataStart + cursorFrame * ch * 4L);
                        raf.readFully(tmp);
                        ByteBuffer.wrap(tmp).order(ByteOrder.LITTLE_ENDIAN)
                                .asFloatBuffer().get(punchInFadeBuf);
                    }
                    if (punchOutFrame > cursorFrame && punchOutFrame <= totalFrames) {
                        int fadeOutN = (int) Math.min(Dsp.CROSSFADE_FRAMES,
                                punchOutFrame - cursorFrame);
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
            } catch (Exception | Error e) {
                try {
                    raf.close();
                } catch (Exception ignored) {}
                raf = null;
                throw e;
            }
            try {
                openRecorderLocked(requestedSource, channels);
            } catch (Exception | Error e) {
                try {
                    raf.close();
                } catch (Exception ignored) {}
                raf = null;
                throw e;
            }
            cursorExplicit = false;
            resetLivePeakPass();
            dataBytes = payloadBytesOf(rawFile);
            final AudioRecord runRec = recorder;
            final RandomAccessFile runRaf = raf;
            final AtomicBoolean callerTookOwnership = new AtomicBoolean(false);
            final AtomicBoolean loopInFinally = new AtomicBoolean(false);
            capOwnerClaimed = callerTookOwnership;
            capLoopInFinally = loopInFinally;
            final long myGen = captureGen;
            capRun = true;
            capThread = new Thread(
                    () -> capLoop(runRec, runRaf, callerTookOwnership, loopInFinally, myGen),
                    "takeone-cap");
            capThread.setPriority(Thread.MAX_PRIORITY);
            capThread.start();
            state = State.RECORDING;
            // Stay parked at cursorFrame until capLoop writes its first chunk.
            lastChunkElapsedNanos = 0L;
            lastSmoothedPeak = 0f;
            level = 0f;
            lastHeaderPatch = System.currentTimeMillis();
        }
        ConversionService.onRecordingStateChanged();
        RecordingService.onRecordingStateChanged();
    }

    /** Back-compat: resume with the session's stored source. */
    public void resumeCapture(Context ctx) throws Exception {
        resumeCapture(ctx, audioSource);
    }

    /** Clean finalize: stop capture, write final header, remove pending mark. */
    public File finalizeRaw() {
        return finalizeRawInternal(false);
    }

    /**
     * Stops capture and returns the raw WAV while keeping its {@code .pending}
     * marker. The marker is deleted by the save dispatcher only after the
     * conversion sidecar has been written, closing the crash window between
     * finalize and enqueue.
     */
    public File finalizeRawForSave() {
        return finalizeRawInternal(true);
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
        Thread th;
        Thread pendingStop;
        RandomAccessFile runRaf;
        AtomicBoolean ownerClaimed;
        AtomicBoolean loopInFinally;
        synchronized (lock) {
            captureGen++;
            capRun = false;
            rec = recorder;
            th = capThread;
            pendingStop = stoppingCapThread;
            runRaf = raf;
            ownerClaimed = capOwnerClaimed;
            loopInFinally = capLoopInFinally;
            if (ownerClaimed != null && (loopInFinally == null || !loopInFinally.get())) {
                ownerClaimed.set(true);
            }
            recorder = null;
            capThread = null;
            capOwnerClaimed = null;
            capLoopInFinally = null;
        }
        boolean threadStillAlive = stopThenJoinThenRelease(
                rec, th, runRaf, ownerClaimed, loopInFinally);
        if (pendingStop != null && pendingStop != th && joinPendingStopThread(pendingStop)) {
            threadStillAlive = true;
        }
        File out;
        synchronized (lock) {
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

    private boolean stopThenJoinThenRelease(AudioRecord rec, Thread th,
                                            RandomAccessFile runRaf,
                                            AtomicBoolean callerTookOwnership,
                                            AtomicBoolean loopInFinally) {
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
                // capLoop already passed its finally synchronized(lock) while
                // callerTookOwnership was true; give it a brief moment to return.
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
                try {
                    rec.release();
                } catch (Exception ignored) {}
            }
            MicSupport.clearBluetoothMicRouting(captureAudioManager);
        }
        return threadStillAlive;
    }

    /**
     * Immutable snapshot of a detached recording session so asynchronous
     * cleanup deletes ONLY the snapshotted files and can never touch a newly
     * started session on the singleton {@link RecordingEngine}.
     */
    public static final class DetachedSession {
        private final AudioRecord recorder;
        private final Thread capThread;
        private final Thread pendingStopThread;
        private final AtomicBoolean capOwnerClaimed;
        private final AtomicBoolean capLoopInFinally;
        private final RandomAccessFile raf;
        private final File rawFile;
        private final File parentRawFile;
        private final StreamingEncoder streaming;

        DetachedSession(AudioRecord recorder, Thread capThread, Thread pendingStopThread,
                        AtomicBoolean capOwnerClaimed, AtomicBoolean capLoopInFinally,
                        RandomAccessFile raf, File rawFile, File parentRawFile,
                        StreamingEncoder streaming) {
            this.recorder = recorder;
            this.capThread = capThread;
            this.pendingStopThread = pendingStopThread;
            this.capOwnerClaimed = capOwnerClaimed;
            this.capLoopInFinally = capLoopInFinally;
            this.raf = raf;
            this.rawFile = rawFile;
            this.parentRawFile = parentRawFile;
            this.streaming = streaming;
        }

        /** Stops detached capture resources and deletes ONLY the snapshotted files. */
        public boolean deleteFiles(RecordingEngine engine) {
            boolean threadStillAlive = engine != null
                    && engine.stopThenJoinThenRelease(
                            recorder, capThread, raf, capOwnerClaimed, capLoopInFinally);
            if (pendingStopThread != null && pendingStopThread != capThread
                    && joinPendingStopThread(pendingStopThread)) {
                threadStillAlive = true;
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
                // Cancel during Select & Replace must discard the parent too;
                // otherwise its .pending marker keeps isInSubSession() stuck and
                // leaves an orphan that recovery can never finish.
                WaveformView.deletePeaksSidecar(parentRawFile);
                // noinspection ResultOfMethodCallIgnored
                pendingFor(parentRawFile).delete();
                if (parentRawFile.exists() && !parentRawFile.delete()) ok = false;
            }
            return ok;
        }
    }

    /**
     * Synchronously snapshots and detaches the active session under
     * {@link #lock} so leaving Studio can never race with a new session.
     */
    public DetachedSession detachSessionForDiscard() {
        DetachedSession detached;
        synchronized (lock) {
            captureGen++;
            capRun = false;
            Thread pendingStop = stoppingCapThread;
            if (capOwnerClaimed != null
                    && (capLoopInFinally == null || !capLoopInFinally.get())) {
                capOwnerClaimed.set(true);
            }
            detached = new DetachedSession(
                    recorder, capThread, pendingStop, capOwnerClaimed, capLoopInFinally,
                    raf, rawFile, parentRawFile, streaming);
            pausing = false;
            stoppingCapThread = null;
            recorder = null;
            capThread = null;
            capOwnerClaimed = null;
            capLoopInFinally = null;
            raf = null;
            rawFile = null;
            parentRawFile = null;
            parentTakeName = null;
            parentChannels = 2;
            parentDataBytes = 0L;
            streaming = null;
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
            lastChunkElapsedNanos = 0L;
        }
        ConversionService.onRecordingStateChanged();
        RecordingService.onRecordingStateChanged();
        return detached;
    }

    /** Stop capture and delete everything (returns true if gone). */
    public boolean abortAndDelete() {
        return detachSessionForDiscard().deleteFiles(this);
    }

    // ---- internals ----

    @android.annotation.SuppressLint("MissingPermission")
    private void openRecorderLocked(int requestedSource, int wantedOutCh) throws Exception {
        captureGen++;
        Exception last = null;
        fellBackToMono = false;
        // Fast path: if we already verified a working hardware config for this
        // source & channel count, try it immediately on the first shot to avoid
        // probing unsupported combinations.
        if (cachedSrc == requestedSource && cachedWantedCh == wantedOutCh
                && cachedChCfg != -1 && cachedEnc != -1) {
            if (tryOpenSingleConfigLocked(cachedSrc, cachedChCfg, cachedEnc, wantedOutCh)) {
                return;
            }
        }
        int[] channelPref = wantedOutCh == 1
                ? new int[]{AudioFormat.CHANNEL_IN_MONO, AudioFormat.CHANNEL_IN_STEREO}
                : new int[]{AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO};
        int[] encPref = {AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_16BIT};
        int[] sources = requestedSource == MediaRecorder.AudioSource.UNPROCESSED
                ? new int[]{MediaRecorder.AudioSource.UNPROCESSED,
                        MediaRecorder.AudioSource.MIC}
                : new int[]{requestedSource};
        for (int src : sources) {
            for (int chCfg : channelPref) {
                for (int enc : encPref) {
                    AudioRecord ar = null;
                    try {
                        int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, chCfg, enc);
                        if (min <= 0) continue;
                        int bufSize = Math.max(min * 4, 32768);
                        ar = new AudioRecord(src, SAMPLE_RATE, chCfg, enc, bufSize);
                        if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                            try {
                                ar.release();
                            } catch (Exception ignored) {}
                            continue;
                        }
                        MicSupport.routeBluetoothMicIfAvailable(
                                captureAppContext, captureAudioManager, ar);
                        ar.startRecording();
                        if (ar.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                            try {
                                ar.stop();
                            } catch (Exception ignored) {}
                            try {
                                ar.release();
                            } catch (Exception ignored) {}
                            continue;
                        }
                        recorder = ar;
                        audioSource = src;
                        actualChannels = (chCfg == AudioFormat.CHANNEL_IN_STEREO) ? 2 : 1;
                        floatNative = enc == AudioFormat.ENCODING_PCM_FLOAT;
                        boolean hasAudio = dataBytes > 0 || streaming != null;
                        if (wantedOutCh == 1 && !hasAudio) {
                            channels = 1;
                        } else if (!hasAudio && actualChannels > 1) {
                            channels = actualChannels;
                        }
                        fellBackToMono = wantedOutCh == 2 && actualChannels == 1;
                        cachedSrc = src;
                        cachedWantedCh = wantedOutCh;
                        cachedChCfg = chCfg;
                        cachedEnc = enc;
                        patchHeaderLocked();
                        return;
                    } catch (Exception e) {
                        last = e;
                        if (ar != null) {
                            try {
                                ar.release();
                            } catch (Exception ignored) {}
                        }
                    }
                }
            }
        }
        try {
            MicSupport.clearBluetoothMicRouting(captureAudioManager);
        } catch (Throwable ignored) {}
        throw last != null ? last : new IllegalStateException("no mic config");
    }

    @android.annotation.SuppressLint("MissingPermission")
    private boolean tryOpenSingleConfigLocked(int src, int chCfg, int enc, int wantedOutCh) {
        AudioRecord ar = null;
        try {
            int min = AudioRecord.getMinBufferSize(SAMPLE_RATE, chCfg, enc);
            if (min <= 0) return false;
            int bufSize = Math.max(min * 2, 16384);
            ar = new AudioRecord(src, SAMPLE_RATE, chCfg, enc, bufSize);
            if (ar.getState() != AudioRecord.STATE_INITIALIZED) {
                try { ar.release(); } catch (Exception ignored) {}
                return false;
            }
            MicSupport.routeBluetoothMicIfAvailable(
                    captureAppContext, captureAudioManager, ar);
            ar.startRecording();
            if (ar.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                try { ar.stop(); } catch (Exception ignored) {}
                try { ar.release(); } catch (Exception ignored) {}
                try {
                    MicSupport.clearBluetoothMicRouting(captureAudioManager);
                } catch (Throwable ignored) {}
                return false;
            }
            recorder = ar;
            audioSource = src;
            actualChannels = (chCfg == AudioFormat.CHANNEL_IN_STEREO) ? 2 : 1;
            floatNative = enc == AudioFormat.ENCODING_PCM_FLOAT;
            boolean hasAudio = dataBytes > 0 || streaming != null;
            if (wantedOutCh == 1 && !hasAudio) {
                channels = 1;
            } else if (!hasAudio && actualChannels > 1) {
                channels = actualChannels;
            }
            fellBackToMono = wantedOutCh == 2 && actualChannels == 1;
            patchHeaderLocked();
            return true;
        } catch (Exception e) {
            if (ar != null) {
                try { ar.release(); } catch (Exception ignored) {}
            }
            try {
                MicSupport.clearBluetoothMicRouting(captureAudioManager);
            } catch (Throwable ignored) {}
            return false;
        }
    }

    private void capLoop(AudioRecord myRec, RandomAccessFile myRaf,
                         AtomicBoolean callerTookOwnership,
                         AtomicBoolean loopInFinally, long myGen) {
        // 960 frames @ 48 kHz = 20 ms per read. The UI interpolates between
        // reads at display VSYNC, so capture stays cheap while the waveform
        // still scrolls at 60 FPS.
        final int framesPerRead = 960;
        final int maxWarmupSkipFrames = SAMPLE_RATE / 3; // bound warmup skip to ~333 ms
        final float warmupSilenceFloor = 0.004f;         // ~ -48 dBFS hardware preamp ramp floor
        int warmupSettleChunks = 2;                      // skip ~40 ms AGC settle after first signal
        final int outCh;
        final int myChannels;
        final boolean myFloatNative;
        synchronized (lock) {
            outCh = Math.max(1, channels);
            myChannels = Math.max(1, actualChannels);
            myFloatNative = floatNative;
        }
        byte[] out = new byte[framesPerRead * outCh * 4];
        ByteBuffer bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN);
        float[] fReadBuf = myFloatNative ? new float[framesPerRead * myChannels] : null;
        short[] sReadBuf = !myFloatNative ? new short[framesPerRead * myChannels] : null;
        int sincePatch = 0;
        int transientErrors = 0;
        boolean micWarmupActive = true;
        int warmupSkippedFrames = 0;
        try {
            while (capRun && captureGen == myGen) {
                AudioRecord ar = myRec;
                if (ar == null) break;
                int frames;
                float peak = 0f;
                bb.clear();
                if (myFloatNative) {
                    int n = ar.read(fReadBuf, 0, fReadBuf.length, AudioRecord.READ_BLOCKING);
                    if (n <= 0) {
                        // Tolerate brief HAL route-switch hiccups on initial reads
                        // instead of immediately aborting capLoop back to PAUSED!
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
                    int rawFrames = n / myChannels;
                    int firstValid = 0;
                    if (micWarmupActive) {
                        boolean sawSignal = false;
                        for (int idx = 0; idx < rawFrames; idx++) {
                            float s0 = fReadBuf[idx * myChannels];
                            float s1 = myChannels > 1
                                    ? fReadBuf[idx * myChannels + 1] : s0;
                            if (Math.max(Math.abs(s0), Math.abs(s1)) > warmupSilenceFloor) {
                                sawSignal = true;
                                break;
                            }
                        }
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
                    frames = rawFrames - firstValid;
                    for (int f = firstValid; f < rawFrames; f++) {
                        float s0 = fReadBuf[f * myChannels];
                        float s1 = myChannels > 1
                                ? fReadBuf[f * myChannels + 1] : s0;
                        if (outCh == 2) {
                            bb.putFloat(s0);
                            bb.putFloat(s1);
                        } else {
                            bb.putFloat((s0 + s1) * 0.5f);
                        }
                        float a = Math.max(Math.abs(s0), Math.abs(s1));
                        if (a > peak) peak = a;
                    }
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
                    int rawFrames = n / myChannels;
                    int firstValid = 0;
                    if (micWarmupActive) {
                        boolean sawSignal = false;
                        for (int idx = 0; idx < rawFrames; idx++) {
                            float s0 = sReadBuf[idx * myChannels] / 32768f;
                            float s1 = myChannels > 1
                                    ? sReadBuf[idx * myChannels + 1] / 32768f : s0;
                            if (Math.max(Math.abs(s0), Math.abs(s1)) > warmupSilenceFloor) {
                                sawSignal = true;
                                break;
                            }
                        }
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
                    frames = rawFrames - firstValid;
                    for (int f = firstValid; f < rawFrames; f++) {
                        float s0 = sReadBuf[f * myChannels] / 32768f;
                        float s1 = myChannels > 1
                                ? sReadBuf[f * myChannels + 1] / 32768f : s0;
                        if (outCh == 2) {
                            bb.putFloat(s0);
                            bb.putFloat(s1);
                        } else {
                            bb.putFloat((s0 + s1) * 0.5f);
                        }
                        float a = Math.max(Math.abs(s0), Math.abs(s1));
                        if (a > peak) peak = a;
                    }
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
                // Blend the 240-frame punch-in across consecutive reads; the
                // first post-warmup read can be shorter than the fade.
                if (localPunchInBuf != null) {
                    int totalFadeFrames = localPunchInBuf.length / outCh;
                    int remFade = totalFadeFrames - localPunchInOffset;
                    int fadeN = Math.min(remFade, frames);
                    if (fadeN > 0) {
                        bb.position(0);
                        java.nio.FloatBuffer fb = bb.asFloatBuffer();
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
                // Blend last 240 frames on range punch-out across chunk boundaries
                if (localPunchOutFrame > 0 && localPunchOutBuf != null) {
                    int totalFadeFrames = localPunchOutBuf.length / outCh;
                    if (totalFadeFrames > 0) {
                        long fadeStart = localPunchOutFrame - totalFadeFrames;
                        long chunkEnd = chunkStart + frames;
                        if (chunkEnd > fadeStart) {
                            long fStart = Math.max(chunkStart, fadeStart);
                            long fEnd = Math.min(chunkEnd, localPunchOutFrame);
                            if (fEnd > fStart) {
                                bb.position(0);
                                java.nio.FloatBuffer fb = bb.asFloatBuffer();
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
                            lastChunkElapsedNanos =
                                    android.os.SystemClock.elapsedRealtimeNanos();
                        } catch (Exception e) {
                            captureError = "Could not write to storage (disk full or card removed); recording paused";
                            captureErrorRes = R.string.err_capture_write_failed;
                            break;
                        }
                    } else {
                        break;
                    }
                }
                float clampedPeak = Math.max(0f, Math.min(1f, peak));
                lastRawPeak = clampedPeak;
                recordLivePeakChunk(clampedPeak, writtenStartFrame, writtenEndFrame);
                if (reachedPunchOut) {
                    break;
                }
                lastSmoothedPeak = lastSmoothedPeak * 0.65f + clampedPeak * 0.35f;
                level = lastSmoothedPeak;
                if (++sincePatch >= 60) {
                    sincePatch = 0;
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
                    capThread = null;
                    capOwnerClaimed = null;
                    capLoopInFinally = null;
                    if (raf == myRaf) {
                        raf = null;
                    }
                    persistLivePeaksSidecar(rawFile);
                    state = State.PAUSED;
                    level = 0f;
                }
                shouldCleanup = callerTookOwnership == null || !callerTookOwnership.get();
            }
            if (shouldCleanup) {
                if (myRec != null) {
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
                try {
                    MicSupport.clearBluetoothMicRouting(captureAudioManager);
                } catch (Throwable ignored) {}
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
            byte[] hdr = wavHeader(channels, dataBytes);
            target.seek(0);
            target.write(hdr);
        }
    }

    private static void writeHeaderNew(File f, int ch, long bytes) throws Exception {
        RandomAccessFile w = new RandomAccessFile(f, "rw");
        try {
            w.setLength(0);
            w.write(wavHeader(ch, bytes));
        } finally {
            try {
                w.close();
            } catch (Exception ignored) {}
        }
    }

    static byte[] wavHeader(int ch, long bytes) {
        return Dsp.wavFloatHeader(ch, SAMPLE_RATE, bytes);
    }

    private static void writePending(File raw, String name, int ch) throws java.io.IOException {
        JSONObject o = new JSONObject();
        try {
            o.put("name", name);
            o.put("sampleRate", SAMPLE_RATE);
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
                // A raw with a live conversion sidecar belongs to the
                // conversion sweep, not to interactive recovery: offering it
                // in both places double-claims the file.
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
                try {
                    java.io.FileInputStream in = new java.io.FileInputStream(f);
                    try {
                        byte[] buf = new byte[(int) Math.min(f.length(), 4096)];
                        int n = in.read(buf);
                        String txt = n > 0 ? new String(buf, 0, n, "UTF-8") : "{}";
                        JSONObject o = new JSONObject(txt);
                        name = o.optString("name", name);
                        ch = o.optInt("channels", 2);
                    } finally {
                        try {
                            in.close();
                        } catch (Exception ignored) {}
                    }
                    if (ch < 1) ch = 2;
                } catch (Exception ignored) {}
                long ms = payload * 1000L / ((long) SAMPLE_RATE * ch * 4L);
                out.add(new Unfinished(raw, name, ch, ms));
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
}
