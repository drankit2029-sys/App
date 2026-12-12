package com.takeone.studio;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Looper;
import android.os.SystemClock;

import java.io.File;
import java.io.RandomAccessFile;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Plays a 32-bit float WAV straight through {@link AudioTrack} with:
 * <ul>
 *   <li><b>Live dBFS Meter Level ({@link #level})</b>: Computes the real-time
 *       post-FX peak amplitude of every played chunk so {@link DbMeterView}
 *       shows live dBFS readings while previewing!</li>
 *   <li><b>Zero Playhead Jerk</b>: {@link #positionFrames()} tracks the
 *       monotonic hardware speaker head ({@code startFramePos + head}).</li>
 *   <li><b>Speaker Pre-Warming</b>: {@link #warmUpSpeaker(int)} primes a
 *       low-latency {@link AudioTrack} for instant start.</li>
 * </ul>
 */
public final class RawFloatPlayer {

    public interface Listener {
        /** Called once when playback stops: true = reached the end. */
        void onDone(boolean completed);
    }

    private static final ExecutorService CLEANUP_EXEC =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "takeone-raw-cleanup");
                t.setDaemon(true);
                return t;
            });

    private static final Object WARM_LOCK = new Object();
    private static AudioTrack warmTrack;
    private static int warmSampleRate;
    private static int warmChannels;
    private static volatile boolean warmingSpeaker;
    private static int warmGeneration = 0;

    /**
     * Pre-warms the hardware speaker sink at the default session sample rate.
     */
    public static void warmUpSpeaker(final int channels) {
        warmUpSpeaker(RecordingEngine.DEFAULT_SAMPLE_RATE, channels);
    }

    /**
     * Pre-warms the hardware speaker sink on a background thread when the user
     * starts scrolling the waveform so pressing Resume/Preview plays immediately.
     */
    public static void warmUpSpeaker(final int sampleRate, final int channels) {
        final int sr = sampleRate > 0 ? sampleRate : RecordingEngine.DEFAULT_SAMPLE_RATE;
        final int ch = channels == 1 ? 1 : 2;
        final int myGen;
        synchronized (WARM_LOCK) {
            if (warmTrack != null && warmSampleRate == sr && warmChannels == ch
                    && warmTrack.getState() == AudioTrack.STATE_INITIALIZED) {
                return;
            }
            if (warmingSpeaker) return;
            warmingSpeaker = true;
            myGen = warmGeneration;
        }
        new Thread(() -> {
            AudioTrack built = null;
            try {
                int desiredBytes = Math.max(32768, (int) ((long) sr * ch * 4L / 10L));
                built = createLowLatencyTrack(sr, ch, desiredBytes);
                if (built.getState() == AudioTrack.STATE_INITIALIZED) {
                    built.play();
                    float[] silence = new float[128 * ch];
                    built.write(silence, 0, silence.length, AudioTrack.WRITE_NON_BLOCKING);
                    built.stop();
                    built.flush();
                } else {
                    built.release();
                    built = null;
                }
            } catch (Throwable ignored) {
                if (built != null) {
                    try { built.release(); } catch (Throwable ignored2) {}
                    built = null;
                }
            }
            synchronized (WARM_LOCK) {
                warmingSpeaker = false;
                if (built != null) {
                    if (myGen != warmGeneration) {
                        try { built.release(); } catch (Throwable ignored) {}
                        return;
                    }
                    if (warmTrack != null) {
                        try { warmTrack.release(); } catch (Throwable ignored) {}
                    }
                    warmTrack = built;
                    warmSampleRate = sr;
                    warmChannels = ch;
                }
            }
        }, "takeone-speaker-warm").start();
    }

    public static void releaseWarmSpeaker() {
        synchronized (WARM_LOCK) {
            warmGeneration++;
            if (warmTrack != null) {
                try { warmTrack.stop(); } catch (Throwable ignored) {}
                try { warmTrack.release(); } catch (Throwable ignored) {}
                warmTrack = null;
                warmSampleRate = 0;
            }
        }
    }

    private static AudioTrack obtainTrack(int sampleRate, int channels, int desiredBytes) {
        synchronized (WARM_LOCK) {
            if (warmTrack != null && warmSampleRate == sampleRate && warmChannels == channels
                    && warmTrack.getState() == AudioTrack.STATE_INITIALIZED) {
                AudioTrack t = warmTrack;
                warmTrack = null;
                warmSampleRate = 0;
                return t;
            }
        }
        return createLowLatencyTrack(sampleRate, channels, desiredBytes);
    }

    private static AudioTrack createLowLatencyTrack(int sampleRate, int channels, int desiredBytes) {
        return HardwareApiManager.get().createLowLatencyAudioTrack(
                sampleRate, channels, desiredBytes);
    }

    private final File file;
    private final int sampleRate;
    private final int channels;
    private final long dataStart;
    private final long totalFrames;
    private final Listener listener;

    private Thread thread;
    private Thread lastStoppingThread;
    private volatile boolean stop;
    private volatile boolean paused;
    private volatile long startFramePos;
    private volatile long framePos;
    private volatile long maxReportedFrame;
    private volatile long playStartedRealtimeMs;
    private final Object trackLock = new Object();
    private volatile AudioTrack activeTrack;
    private boolean trackReleased;
    private volatile long generation;
    private volatile DspChain dspChain;
    private volatile long stopAtFrame = -1;
    /** Output length of the offline-rendered buffer, 0 when none is active. */
    private volatile int offlineOutFrames = 0;

    /**
     * Real-time peak amplitude (0..1) of the audio currently playing through
     * the speaker (including live DspChain FX), driving DbMeterView during preview!
     */
    public volatile float level = 0f;

    public void setDspChain(DspChain chain) {
        this.dspChain = chain;
    }

    public RawFloatPlayer(File file, Listener listener) throws Exception {
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(file);
        if (info.channels < 1 || info.channels > 2) {
            throw new IllegalStateException("bad channels");
        }
        this.file = file;
        this.sampleRate = info.sampleRate > 0 ? info.sampleRate : RecordingEngine.DEFAULT_SAMPLE_RATE;
        this.channels = info.channels;
        this.dataStart = info.dataStart;
        this.totalFrames = info.dataBytes / 4 / info.channels;
        if (totalFrames <= 0) throw new IllegalStateException("empty");
        this.listener = listener;
    }

    public long durationMs() {
        return totalFrames * 1000L / this.sampleRate;
    }

    public void play() {
        playFrom(framePos);
    }

    public void playFrom(long frame) {
        Thread toJoin;
        synchronized (this) {
            toJoin = stopLocked();
            stop = false;
            paused = false;
            stopAtFrame = -1;
            offlineOutFrames = 0;
            framePos = Math.max(0, Math.min(totalFrames, frame));
            startFramePos = framePos;
            maxReportedFrame = framePos;
            playStartedRealtimeMs = SystemClock.elapsedRealtime();
            final long gen = ++generation;
            startPlaybackThreadLocked(gen);
        }
        joinStoppingThreadOutsideLock(toJoin);
    }

    /** Play a specific frame range `[startFrame, endFrame)` (e.g. selection preview). */
    public void playRange(long startFrame, long endFrame) {
        Thread toJoin;
        synchronized (this) {
            toJoin = stopLocked();
            stop = false;
            paused = false;
            framePos = Math.max(0, Math.min(totalFrames, startFrame));
            startFramePos = framePos;
            maxReportedFrame = framePos;
            offlineOutFrames = 0;
            playStartedRealtimeMs = SystemClock.elapsedRealtime();
            stopAtFrame = (endFrame > framePos && endFrame <= totalFrames)
                    ? endFrame : -1;
            final long gen = ++generation;
            startPlaybackThreadLocked(gen);
        }
        joinStoppingThreadOutsideLock(toJoin);
    }

    private void startPlaybackThreadLocked(final long gen) {
        final Thread prev = lastStoppingThread;
        thread = new Thread(() -> run(gen, prev), "takeone-raw-preview");
        thread.start();
    }

    public void pause() {
        Thread toJoin;
        synchronized (this) {
            long cur = positionFrames();
            paused = true;
            toJoin = stopLocked();
            framePos = cur;
            startFramePos = cur;
            maxReportedFrame = cur;
            level = 0f;
        }
        joinStoppingThreadOutsideLock(toJoin);
    }

    public void stop() {
        Thread toJoin;
        synchronized (this) {
            toJoin = stopLocked();
            framePos = 0;
            startFramePos = 0;
            maxReportedFrame = 0;
            level = 0f;
        }
        joinStoppingThreadOutsideLock(toJoin);
    }

    /** Maps output-buffer playback frames onto source frames for time-stretched previews. */
    private long mapPlaybackHead(long head, long limit) {
        long span = Math.max(0L, limit - startFramePos);
        int out = offlineOutFrames;
        if (out > 0 && span > 0) {
            long mapped = startFramePos + head * span / out;
            return Math.min(limit, Math.max(startFramePos, mapped));
        }
        return Math.min(limit, startFramePos + head);
    }

    public long positionFrames() {
        long limit = (stopAtFrame > 0 && stopAtFrame <= totalFrames)
                ? stopAtFrame : totalFrames;
        if (!stop && !paused) {
            AudioTrack t = activeTrack;
            if (t != null) {
                try {
                    long head = t.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                    if (head > 0) {
                        long pos = mapPlaybackHead(head, limit);
                        if (pos > maxReportedFrame) maxReportedFrame = pos;
                        return maxReportedFrame;
                    }
                    long elapsed = SystemClock.elapsedRealtime() - playStartedRealtimeMs;
                    if (elapsed > 160L && framePos > startFramePos) {
                        long headFrames = elapsed * this.sampleRate / 1000L;
                        long sim = mapPlaybackHead(headFrames, limit);
                        if (sim > maxReportedFrame) maxReportedFrame = sim;
                        return maxReportedFrame;
                    }
                } catch (Exception ignored) {}
            }
            return maxReportedFrame;
        }
        return maxReportedFrame > 0 ? maxReportedFrame : framePos;
    }

    public long positionMs() {
        return positionFrames() * 1000L / this.sampleRate;
    }

    public void seekToMs(long ms) {
        long f = ms * this.sampleRate / 1000L;
        Thread toJoin;
        synchronized (this) {
            boolean wasPlaying = thread != null && !paused;
            toJoin = stopLocked();
            framePos = Math.max(0, Math.min(totalFrames, f));
            startFramePos = framePos;
            maxReportedFrame = framePos;
            if (wasPlaying) {
                stop = false;
                paused = false;
                playStartedRealtimeMs = SystemClock.elapsedRealtime();
                final long gen = ++generation;
                startPlaybackThreadLocked(gen);
            }
        }
        joinStoppingThreadOutsideLock(toJoin);
    }

    private boolean isCancelled(long gen) {
        return stop || gen != generation;
    }

    private static void joinQuietly(Thread th) {
        try {
            th.join(800);
        } catch (InterruptedException ignored) {}
    }

    private void joinStoppingThreadOutsideLock(Thread toJoin) {
        if (Looper.myLooper() != Looper.getMainLooper()
                && toJoin != null && toJoin != Thread.currentThread()) {
            joinQuietly(toJoin);
            synchronized (this) {
                if (lastStoppingThread == toJoin) {
                    lastStoppingThread = null;
                }
            }
        }
    }

    private Thread stopLocked() {
        generation++;
        stop = true;
        paused = true;
        level = 0f;
        synchronized (trackLock) {
            AudioTrack t = activeTrack;
            activeTrack = null;
            if (t != null && !trackReleased) {
                try {
                    t.pause();
                    t.flush();
                    t.stop();
                } catch (Exception ignored) {}
            }
        }
        Thread th = thread;
        thread = null;
        if (th != null) {
            lastStoppingThread = th;
            th.interrupt();
            if (Looper.myLooper() == Looper.getMainLooper()) {
                CLEANUP_EXEC.execute(() -> {
                    joinQuietly(th);
                    synchronized (RawFloatPlayer.this) {
                        if (lastStoppingThread == th) {
                            lastStoppingThread = null;
                        }
                    }
                });
                return null;
            }
        }
        return th;
    }

    private void run(final long gen, final Thread prevThread) {
        if (prevThread != null && prevThread != Thread.currentThread()) {
            joinQuietly(prevThread);
        }
        if (isCancelled(gen)) {
            return;
        }
        boolean completed = false;
        AudioTrack track = null;
        RandomAccessFile r = null;
        ConversionJobs.beginRawRead(file.getAbsolutePath());
        try {
            long limitFrame = (stopAtFrame > 0 && stopAtFrame <= totalFrames)
                    ? stopAtFrame : totalFrames;
            long framesToPlay = Math.max(1L, limitFrame - startFramePos);
            int spanBytes = (int) Math.min((long) sampleRate * channels * 4L / 10L,
                    framesToPlay * channels * 4L);
            track = obtainTrack(sampleRate, channels, spanBytes);
            if (track.getState() != AudioTrack.STATE_INITIALIZED) return;
            r = new RandomAccessFile(file, "r");
            float[] buf = new float[1024 * channels];
            byte[] raw = new byte[buf.length * 4];
            java.nio.FloatBuffer fb = java.nio.ByteBuffer.wrap(raw)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
            if (isCancelled(gen)) return;
            boolean trackStarted = false;
            long writtenFrames = 0;
            DspChain preChain = this.dspChain;
            int primedLatency = 0;
            if (preChain != null && preChain.isActive()) {
                try {
                    preChain.setSampleRate(this.sampleRate);
                    preChain.reset();
                    preChain.prepareOffline(file, startFramePos, limitFrame,
                            this.sampleRate, channels);
                    // Prime algorithmic latency (e.g. STFT hop or FIR group delay)
                    // so live playback does not emit initial zero-padded silence.
                    if (preChain.offlineProcessors().isEmpty()) {
                        int lat = Math.max(0, preChain.getLatencyFrames());
                        long primePos = startFramePos;
                        while (lat > 0 && primePos < limitFrame) {
                            int step = (int) Math.min(1024, Math.min(lat, limitFrame - primePos));
                            r.seek(dataStart + primePos * channels * 4L);
                            r.readFully(raw, 0, step * channels * 4);
                            fb.clear();
                            fb.limit(step * channels);
                            fb.get(buf, 0, step * channels);
                            preChain.processInPlace(buf, step);
                            primePos += step;
                            lat -= step;
                            primedLatency += step;
                        }
                    }
                } catch (Exception ignored) {}
            }
            if (preChain != null && preChain.isActive()
                    && !preChain.offlineProcessors().isEmpty()) {
                File parentDir = file.getParentFile();
                if (parentDir != null) {
                    String prefix = file.getName() + ".live_offline_";
                    File[] siblings = parentDir.listFiles();
                    if (siblings != null) {
                        long staleCutoff = System.currentTimeMillis() - 5L * 60_000L;
                        for (File s : siblings) {
                            if (s.isFile() && s.getName().startsWith(prefix)
                                    && s.lastModified() < staleCutoff) {
                                // noinspection ResultOfMethodCallIgnored
                                s.delete();
                            }
                        }
                    }
                }
                File offlineTmp = new File(parentDir,
                        file.getName() + ".live_offline_" + gen + ".wav");
                try {
                    long renderedFrames = preChain.renderRegionToFile(
                            file, startFramePos, limitFrame,
                            this.sampleRate, offlineTmp);
                    if (renderedFrames > 0 && offlineTmp.exists()) {
                        synchronized (this) {
                            if (isCancelled(gen)) return;
                            playStartedRealtimeMs = SystemClock.elapsedRealtime();
                            synchronized (trackLock) {
                                activeTrack = track;
                                trackReleased = false;
                            }
                        }
                        track.play();
                        trackStarted = true;
                        offlineOutFrames = (int) Math.min(Integer.MAX_VALUE, renderedFrames);
                        try (RandomAccessFile offRaf = new RandomAccessFile(offlineTmp, "r")) {
                            Dsp.WavHeader oh = Dsp.parseWavHeader(offRaf);
                            long curOut = 0;
                            while (!isCancelled(gen) && curOut < renderedFrames) {
                                int want = (int) Math.min(1024L, renderedFrames - curOut);
                                int totalSamples = want * channels;
                                offRaf.seek(oh.dataStart + curOut * channels * 4L);
                                offRaf.readFully(raw, 0, totalSamples * 4);
                                fb.clear();
                                fb.limit(totalSamples);
                                fb.get(buf, 0, totalSamples);
                                FxTelemetry.push(buf, want, channels, this.sampleRate);
                                float chunkPeak = HardwareApiManager.get()
                                        .computeChunkPeak(buf, totalSamples);
                                this.level = Math.min(1f, chunkPeak);
                                int written = 0;
                                while (written < totalSamples && !isCancelled(gen)) {
                                    int n = track.write(buf, written,
                                            totalSamples - written,
                                            AudioTrack.WRITE_BLOCKING);
                                    if (n <= 0) break;
                                    written += n;
                                }
                                curOut += want;
                                writtenFrames += want;
                                framePos = startFramePos + Math.round(
                                        (double) curOut / Math.max(1L, renderedFrames)
                                                * (limitFrame - startFramePos));
                            }
                            offlineOutFrames = 0;
                            if (!isCancelled(gen)) {
                                framePos = limitFrame;
                            }
                        }
                    }
                } finally {
                    if (offlineTmp.exists()) {
                        // noinspection ResultOfMethodCallIgnored
                        offlineTmp.delete();
                    }
                }
            }
            if (!trackStarted && framePos < limitFrame) {
                synchronized (this) {
                    if (isCancelled(gen)) return;
                    playStartedRealtimeMs = SystemClock.elapsedRealtime();
                    synchronized (trackLock) {
                        activeTrack = track;
                        trackReleased = false;
                    }
                }
                track.play();
                trackStarted = true;
            }
            while (!isCancelled(gen) && framePos < limitFrame) {
                int want = (int) Math.min(1024, limitFrame - framePos);
                long inStart = framePos + primedLatency;
                int fromFile = (int) Math.max(0L,
                        Math.min((long) want, limitFrame - inStart));
                if (fromFile > 0) {
                    r.seek(dataStart + inStart * channels * 4L);
                    r.readFully(raw, 0, fromFile * channels * 4);
                    fb.clear();
                    fb.limit(fromFile * channels);
                    fb.get(buf, 0, fromFile * channels);
                }
                for (int f = fromFile; f < want; f++) {
                    for (int c = 0; c < channels; c++) {
                        buf[f * channels + c] = 0f;
                    }
                }
                DspChain chain = this.dspChain;
                if (chain != null && chain.isActive()) {
                    chain.processInPlace(buf, want);
                }
                FxTelemetry.push(buf, want, channels, this.sampleRate);
                // Compute post-FX peak level for the dBFS meter during preview!
                float chunkPeak = 0f;
                int totalSamples = want * channels;
                for (int i = 0; i < totalSamples; i++) {
                    float a = Math.abs(buf[i]);
                    if (a > chunkPeak) chunkPeak = a;
                }
                this.level = Math.min(1f, chunkPeak);

                int written = 0;
                while (written < totalSamples && !isCancelled(gen)) {
                    int n = track.write(buf, written,
                            totalSamples - written,
                            AudioTrack.WRITE_BLOCKING);
                    if (n <= 0) break;
                    written += n;
                }
                framePos += want;
                writtenFrames += want;
            }
            if (!isCancelled(gen) && framePos >= limitFrame && writtenFrames > 0) {
                long drainStart = SystemClock.elapsedRealtime();
                long maxDrainMs = Math.min(1500L,
                        (writtenFrames * 1000L / this.sampleRate) + 350L);
                long lastHead = -1;
                long lastAdvanceAt = drainStart;
                while (!isCancelled(gen)) {
                    long now = SystemClock.elapsedRealtime();
                    if (now - drainStart >= maxDrainMs) break;
                    long head = 0;
                    try {
                        head = track.getPlaybackHeadPosition() & 0xFFFFFFFFL;
                    } catch (Exception ignored) {}
                    if (head >= writtenFrames) break;
                    if (head != lastHead) {
                        lastHead = head;
                        lastAdvanceAt = now;
                    } else if (now - lastAdvanceAt > 180L) {
                        break;
                    }
                    try {
                        Thread.sleep(12);
                    } catch (InterruptedException ie) {
                        break;
                    }
                }
                if (!isCancelled(gen)) {
                    maxReportedFrame = limitFrame;
                    completed = true;
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (gen == generation) {
                this.level = 0f;
            }
            synchronized (trackLock) {
                if (activeTrack == track) {
                    activeTrack = null;
                    trackReleased = true;
                }
                if (track != null) {
                    try {
                        track.stop();
                    } catch (Exception ignored) {}
                    try {
                        track.release();
                    } catch (Exception ignored) {}
                }
            }
            if (r != null) {
                try {
                    r.close();
                } catch (Exception ignored) {}
            }
            ConversionJobs.endRawRead(file.getAbsolutePath());
            synchronized (this) {
                if (lastStoppingThread == Thread.currentThread()) {
                    lastStoppingThread = null;
                }
            }
            if (gen == generation && listener != null) {
                try {
                    listener.onDone(completed);
                } catch (Exception ignored) {}
            }
        }
    }
}
