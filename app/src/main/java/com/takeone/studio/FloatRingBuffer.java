package com.takeone.studio;

import java.util.concurrent.atomic.AtomicLong;

/**
 * Lock-free Single-Producer Single-Consumer (SPSC) float ring buffer for
 * low-latency live input monitoring.
 *
 * <p>Uses {@link AtomicLong#lazySet(long)} and {@link AtomicLong#get()} for
 * {@code minSdk 24} compatibility (never API 33+ {@code VarHandle}). Capacity
 * is dynamically sized via {@code nextPowerOfTwo(Math.max(2048, sessionSampleRate / 25))}
 * (~40–42 ms headroom: 2048 frames at 44.1/48 kHz, 4096 frames at 96 kHz).
 *
 * <p>Overrun policy is strictly non-blocking drop-newest: {@link #offer} never
 * blocks the capture thread and never mutates the consumer-owned {@code readIdx}.
 */
public final class FloatRingBuffer {

    private final float[] buffer;
    private final int capacityFrames;
    private final int frameMask;
    private final int channels;

    private final AtomicLong writeIdx = new AtomicLong(0L);
    private final AtomicLong readIdx = new AtomicLong(0L);
    private final AtomicLong overrunDrops = new AtomicLong(0L);

    /**
     * Creates a ring buffer sized for {@code sessionSampleRate} and {@code channels}.
     */
    public FloatRingBuffer(int sessionSampleRate, int channels) {
        int sr = sessionSampleRate > 0 ? sessionSampleRate : RecordingEngine.DEFAULT_SAMPLE_RATE;
        this.channels = Math.max(1, channels);
        this.capacityFrames = computeCapacityFrames(sr);
        this.frameMask = this.capacityFrames - 1;
        this.buffer = new float[this.capacityFrames * this.channels];
    }

    /**
     * Computes the power-of-two frame capacity for a given session sample rate:
     * {@code nextPowerOfTwo(Math.max(2048, sessionSampleRate / 25))}.
     */
    public static int computeCapacityFrames(int sessionSampleRate) {
        int target = Math.max(2048, Math.max(1, sessionSampleRate) / 25);
        return nextPowerOfTwo(target);
    }

    public static int nextPowerOfTwo(int value) {
        if (value <= 1) return 1;
        int v = value - 1;
        v |= v >>> 1;
        v |= v >>> 2;
        v |= v >>> 4;
        v |= v >>> 8;
        v |= v >>> 16;
        return (v < 0) ? 1 : (v + 1);
    }

    public int capacityFrames() {
        return capacityFrames;
    }

    public int channels() {
        return channels;
    }

    public int availableReadFrames() {
        long w = writeIdx.get();
        long r = readIdx.get();
        return (int) Math.max(0L, Math.min(capacityFrames, w - r));
    }

    public int availableWriteFrames() {
        return capacityFrames - availableReadFrames();
    }

    public long overrunDrops() {
        return overrunDrops.get();
    }

    /**
     * Producer-side non-blocking write. Writes up to {@code frames} interleaved
     * frames from {@code src} starting at float index {@code srcOffset}.
     * If fewer free frames are available than {@code frames}, writes what fits
     * (drop-newest policy) and increments {@link #overrunDrops()} by the number
     * of dropped frames without ever blocking or mutating {@code readIdx}.
     *
     * @return number of frames written.
     */
    public int offer(float[] src, int srcOffset, int frames) {
        if (src == null || frames <= 0 || srcOffset < 0 || srcOffset >= src.length) return 0;
        final int ch = this.channels;
        final int maxFromSrc = Math.max(0, (src.length - srcOffset) / ch);
        final int req = Math.min(frames, maxFromSrc);
        if (req <= 0) return 0;

        final long w = writeIdx.get();
        final long r = readIdx.get();
        final int free = capacityFrames - (int) (w - r);
        if (free <= 0) {
            overrunDrops.addAndGet(req);
            return 0;
        }
        final int toWrite = Math.min(req, free);
        if (toWrite < req) {
            overrunDrops.addAndGet(req - toWrite);
        }

        final int startFrame = (int) (w & frameMask);
        final int firstPart = Math.min(toWrite, capacityFrames - startFrame);
        System.arraycopy(src, srcOffset, buffer, startFrame * ch, firstPart * ch);
        final int secondPart = toWrite - firstPart;
        if (secondPart > 0) {
            System.arraycopy(src, srcOffset + firstPart * ch, buffer, 0, secondPart * ch);
        }

        writeIdx.lazySet(w + toWrite);
        return toWrite;
    }

    /**
     * Consumer-side non-blocking read. Reads up to {@code maxFrames} interleaved
     * frames into {@code dst} starting at float index {@code dstOffset}.
     *
     * @return number of frames read.
     */
    public int poll(float[] dst, int dstOffset, int maxFrames) {
        if (dst == null || maxFrames <= 0 || dstOffset < 0 || dstOffset >= dst.length) return 0;
        final int ch = this.channels;
        final int maxToDst = Math.max(0, (dst.length - dstOffset) / ch);
        final int req = Math.min(maxFrames, maxToDst);
        if (req <= 0) return 0;

        final long r = readIdx.get();
        final long w = writeIdx.get();
        final int avail = (int) (w - r);
        if (avail <= 0) return 0;

        final int toRead = Math.min(req, avail);
        final int startFrame = (int) (r & frameMask);
        final int firstPart = Math.min(toRead, capacityFrames - startFrame);
        System.arraycopy(buffer, startFrame * ch, dst, dstOffset, firstPart * ch);
        final int secondPart = toRead - firstPart;
        if (secondPart > 0) {
            System.arraycopy(buffer, 0, dst, dstOffset + firstPart * ch, secondPart * ch);
        }

        readIdx.lazySet(r + toRead);
        return toRead;
    }

    /** Resets indices when neither producer nor consumer is running. */
    public void clear() {
        readIdx.set(0L);
        writeIdx.set(0L);
        overrunDrops.set(0L);
    }
}
