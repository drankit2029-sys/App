package com.takeone.studio;

import java.util.Arrays;

/**
 * Zero-allocation real-time streaming audio resampler for TakeOne Phase 2.
 *
 * <p>Uses a pre-allocated 64-tap windowed-sinc FIR anti-aliasing lowpass filter
 * (reusing {@link Dsp#firLowpass(double, int)}) whenever downsampling
 * ({@code srcRate > dstRate}), combined with 4-point cubic Hermite interpolation
 * driven by a per-frame wrapped {@code double} phase accumulator to prevent
 * floating-point drift across multi-hour recordings.
 *
 * <p>After {@link #prepare(int, int, int)}, {@link #process(float[], int, float[])}
 * and {@link #flush(float[], int)} perform strictly zero heap allocations.
 */
public final class StreamingResampler {

    public static final int FIR_TAPS = 64;
    private static final int HERMITE_TAPS = 4;

    private int srcRate = 48000;
    private int dstRate = 48000;
    private int channels = 1;
    private double ratio = 1.0;
    private boolean passThrough = true;
    private boolean useFir = false;

    // Anti-aliasing FIR state (per channel circular delay line)
    private float[] firCoeffs;
    private float[][] firDelay;
    private int firWriteIdx;

    // 4-point cubic Hermite history per channel: h[0]=y[-1], h[1]=y[0], h[2]=y[1], h[3]=y[2]
    private float[][] hermiteHist;
    private int histPrimed;

    // Wrapped fractional phase in [0.0, 1.0) + integer step skip counter
    private double phase;
    private int pendingSkip;

    // Remaining zero-pad tail frames for bounded EOS flush()
    private int remainingFlushInputFrames;
    private boolean pendingOutputStep;

    public StreamingResampler() {}

    public StreamingResampler(int srcRate, int dstRate, int channels) {
        prepare(srcRate, dstRate, channels);
    }

    /**
     * Configures the resampler and pre-allocates all per-channel delay lines,
     * FIR coefficients, and scratch buffers once. Calls {@link #reset()}.
     */
    public void prepare(int srcRate, int dstRate, int channels) {
        if (srcRate <= 0 || dstRate <= 0) {
            throw new IllegalArgumentException(
                    "Invalid sample rates: src=" + srcRate + ", dst=" + dstRate);
        }
        int ch = Math.max(1, channels);
        this.srcRate = srcRate;
        this.dstRate = dstRate;
        this.channels = ch;
        this.ratio = (double) srcRate / (double) dstRate;
        this.passThrough = (srcRate == dstRate);
        this.useFir = (srcRate > dstRate);

        if (this.useFir) {
            double cutoffNorm = 0.8 * (dstRate / 2.0) / srcRate;
            if (cutoffNorm <= 0.001) cutoffNorm = 0.001;
            if (cutoffNorm >= 0.499) cutoffNorm = 0.499;
            this.firCoeffs = Dsp.firLowpass(cutoffNorm, FIR_TAPS);
            this.firDelay = new float[ch][FIR_TAPS];
        } else {
            this.firCoeffs = null;
            this.firDelay = null;
        }

        this.hermiteHist = new float[ch][HERMITE_TAPS];
        reset();
    }

    /**
     * Zeroes FIR delay lines, 4-sample Hermite history per channel, and fractional
     * phase accumulator. Safe to call on capture start, resume, or unplug respawn.
     */
    public void reset() {
        if (firDelay != null) {
            for (int c = 0; c < firDelay.length; c++) {
                Arrays.fill(firDelay[c], 0f);
            }
        }
        firWriteIdx = 0;
        if (hermiteHist != null) {
            for (int c = 0; c < hermiteHist.length; c++) {
                Arrays.fill(hermiteHist[c], 0f);
            }
        }
        histPrimed = 0;
        phase = 0.0;
        pendingSkip = 0;
        pendingOutputStep = false;
        // Group delay of 64-tap linear-phase FIR is ~32 frames + 2 Hermite lookahead frames.
        remainingFlushInputFrames = passThrough ? 0 : ((useFir ? (FIR_TAPS / 2) : 0) + 2);
    }

    public int getSrcRate() {
        return srcRate;
    }

    public int getDstRate() {
        return dstRate;
    }

    public int getChannels() {
        return channels;
    }

    public boolean isPassThrough() {
        return passThrough;
    }

    /**
     * Computes a safe upper bound on output frames produced for {@code inFrames}.
     */
    public int maxOutputFrames(int inFrames) {
        if (inFrames <= 0) return 0;
        if (passThrough) return inFrames;
        return (int) Math.ceil(inFrames * (double) dstRate / (double) srcRate) + 4;
    }

    /**
     * Processes {@code inFrames} interleaved input frames from {@code in} into {@code out}.
     * Performs strictly zero heap allocations.
     *
     * @return exact number of output frames written to {@code out}.
     */
    public int process(float[] in, int inFrames, float[] out) {
        if (in == null || out == null || inFrames <= 0) return 0;
        final int ch = this.channels;
        final int maxOutFrames = out.length / ch;
        if (maxOutFrames <= 0) return 0;

        if (passThrough) {
            int n = Math.min(inFrames, maxOutFrames);
            int samples = n * ch;
            if (samples > in.length) {
                n = in.length / ch;
                samples = n * ch;
            }
            for (int i = 0; i < samples; i++) {
                float v = in[i];
                out[i] = Float.isFinite(v) ? v : 0f;
            }
            return n;
        }

        final int availIn = Math.min(inFrames, in.length / ch);
        int outFrames = 0;

        // Drain any pending fractional output step carried over from a previous
        // call whose output buffer filled mid-step before consuming new input.
        while (histPrimed >= HERMITE_TAPS && pendingOutputStep && outFrames < maxOutFrames) {
            float t = (float) phase;
            int outBase = outFrames * ch;
            for (int c = 0; c < ch; c++) {
                float[] h = hermiteHist[c];
                float y = cubicHermite(h[0], h[1], h[2], h[3], t);
                out[outBase + c] = Float.isFinite(y) ? y : 0f;
            }
            outFrames++;
            phase += ratio;
            int advance = (int) phase;
            if (advance > 0) {
                phase -= advance;
                pendingSkip = advance - 1;
                pendingOutputStep = false;
                break;
            }
        }
        if (pendingOutputStep) {
            return outFrames;
        }

        for (int f = 0; f < availIn; f++) {
            if (outFrames >= maxOutFrames) break;
            int inBase = f * ch;
            // Push one filtered input frame into the 4-point Hermite window.
            for (int c = 0; c < ch; c++) {
                float s = in[inBase + c];
                if (!Float.isFinite(s)) s = 0f;
                if (useFir) {
                    s = filterSample(c, s);
                }
                float[] h = hermiteHist[c];
                h[0] = h[1];
                h[1] = h[2];
                h[2] = h[3];
                h[3] = s;
            }
            if (useFir) {
                firWriteIdx = (firWriteIdx + 1) & (FIR_TAPS - 1);
            }

            if (histPrimed < HERMITE_TAPS) {
                histPrimed++;
                if (histPrimed < HERMITE_TAPS) {
                    continue;
                }
            }

            if (pendingSkip > 0) {
                pendingSkip--;
                continue;
            }

            // Produce all output frames falling inside [0.0, 1.0) for this input step.
            pendingOutputStep = true;
            while (pendingOutputStep && outFrames < maxOutFrames) {
                float t = (float) phase;
                int outBase = outFrames * ch;
                for (int c = 0; c < ch; c++) {
                    float[] h = hermiteHist[c];
                    float y = cubicHermite(h[0], h[1], h[2], h[3], t);
                    out[outBase + c] = Float.isFinite(y) ? y : 0f;
                }
                outFrames++;
                phase += ratio;
                int advance = (int) phase;
                if (advance > 0) {
                    phase -= advance;
                    pendingSkip = advance - 1;
                    pendingOutputStep = false;
                    break;
                }
            }
        }
        return outFrames;
    }

    /**
     * Drains residual FIR/interpolator group delay at EOS by feeding internal
     * zero-pad tail frames, writing at most {@code maxOutFrames} output frames
     * per call. Callers invoke this in a loop until it returns {@code 0}.
     * Performs strictly zero heap allocations.
     */
    public int flush(float[] out, int maxOutFrames) {
        if (out == null || maxOutFrames <= 0 || passThrough
                || (remainingFlushInputFrames <= 0 && !pendingOutputStep)) {
            return 0;
        }
        final int ch = this.channels;
        final int cap = Math.min(maxOutFrames, out.length / ch);
        if (cap <= 0) return 0;

        int produced = 0;
        while ((remainingFlushInputFrames > 0 || pendingOutputStep) && produced < cap) {
            // If we have a pending fractional output without needing a new input frame,
            // emit it before consuming another zero-pad input frame (including across multi-call flushes).
            if (histPrimed >= HERMITE_TAPS && pendingOutputStep) {
                float t = (float) phase;
                int outBase = produced * ch;
                for (int c = 0; c < ch; c++) {
                    float[] h = hermiteHist[c];
                    float y = cubicHermite(h[0], h[1], h[2], h[3], t);
                    out[outBase + c] = Float.isFinite(y) ? y : 0f;
                }
                produced++;
                phase += ratio;
                int advance = (int) phase;
                if (advance > 0) {
                    phase -= advance;
                    pendingSkip = advance - 1;
                    pendingOutputStep = false;
                }
                continue;
            }

            if (remainingFlushInputFrames <= 0) {
                break;
            }

            // Feed one zero-pad frame.
            remainingFlushInputFrames--;
            for (int c = 0; c < ch; c++) {
                float s = 0f;
                if (useFir) {
                    s = filterSample(c, 0f);
                }
                float[] h = hermiteHist[c];
                h[0] = h[1];
                h[1] = h[2];
                h[2] = h[3];
                h[3] = s;
            }
            if (useFir) {
                firWriteIdx = (firWriteIdx + 1) & (FIR_TAPS - 1);
            }
            if (histPrimed < HERMITE_TAPS) {
                histPrimed++;
                if (histPrimed < HERMITE_TAPS) {
                    continue;
                }
            }
            if (pendingSkip > 0) {
                pendingSkip--;
                continue;
            }
            pendingOutputStep = true;
            while (pendingOutputStep && produced < cap) {
                float t = (float) phase;
                int outBase = produced * ch;
                for (int c = 0; c < ch; c++) {
                    float[] h = hermiteHist[c];
                    float y = cubicHermite(h[0], h[1], h[2], h[3], t);
                    out[outBase + c] = Float.isFinite(y) ? y : 0f;
                }
                produced++;
                phase += ratio;
                int advance = (int) phase;
                if (advance > 0) {
                    phase -= advance;
                    pendingSkip = advance - 1;
                    pendingOutputStep = false;
                    break;
                }
            }
        }
        return produced;
    }

    private float filterSample(int ch, float sample) {
        final float[] delay = firDelay[ch];
        final float[] coeffs = firCoeffs;
        final int mask = FIR_TAPS - 1;
        delay[firWriteIdx] = sample;
        double acc = 0.0;
        int idx = firWriteIdx;
        for (int k = 0; k < FIR_TAPS; k++) {
            acc += delay[idx] * coeffs[k];
            idx = (idx - 1) & mask;
        }
        return (float) acc;
    }

    /** 4-point Catmull-Rom / cubic Hermite interpolation at fractional offset {@code t in [0, 1)}. */
    private static float cubicHermite(float ym1, float y0, float y1, float y2, float t) {
        float c0 = y0;
        float c1 = 0.5f * (y1 - ym1);
        float c2 = ym1 - 2.5f * y0 + 2.0f * y1 - 0.5f * y2;
        float c3 = 0.5f * (y2 - ym1) + 1.5f * (y0 - y1);
        return ((c3 * t + c2) * t + c1) * t + c0;
    }
}
