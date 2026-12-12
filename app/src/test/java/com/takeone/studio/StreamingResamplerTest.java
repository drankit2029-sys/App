package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * Pure-JVM unit tests for {@link StreamingResampler}, sample-rate-aware
 * {@link Dsp} crossfade/tolerance helpers, and {@link SaveFormat} rate scaling.
 */
public class StreamingResamplerTest {

    /** Estimates dominant frequency via zero-crossing rate on channel 0. */
    private static double estimateFrequencyHz(float[] samples, int frames,
                                              int channels, int sampleRate) {
        int start = frames / 4;
        int end = (frames * 3) / 4;
        int crossings = 0;
        float prev = samples[start * channels];
        for (int i = start + 1; i < end; i++) {
            float cur = samples[i * channels];
            if ((prev <= 0f && cur > 0f) || (prev >= 0f && cur < 0f)) {
                crossings++;
            }
            prev = cur;
        }
        double durationSec = (end - start) / (double) sampleRate;
        return (crossings / 2.0) / durationSec;
    }

    private void assertSineResampling(int srcRate, int dstRate, int channels,
                                      double freqHz, double toleranceHz) {
        StreamingResampler r = new StreamingResampler();
        r.prepare(srcRate, dstRate, channels);
        int inFrames = srcRate / 2; // 0.5 seconds
        int chunk = 256;
        int maxChunkOut = (int) Math.ceil(chunk * (double) dstRate / srcRate) + 16;
        float[] in = new float[chunk * channels];
        float[] outChunk = new float[maxChunkOut * channels];
        float[] allOut = new float[(int) (dstRate * 0.75) * channels];
        int totalOut = 0;

        int srcIdx = 0;
        while (srcIdx < inFrames) {
            int n = Math.min(chunk, inFrames - srcIdx);
            for (int f = 0; f < n; f++) {
                float val = (float) Math.sin(2.0 * Math.PI * freqHz * (srcIdx + f) / srcRate);
                for (int c = 0; c < channels; c++) {
                    in[f * channels + c] = val;
                }
            }
            int produced = r.process(in, n, outChunk);
            assertTrue("produced must be >= 0", produced >= 0);
            assertTrue("produced must not exceed upsampling bound", produced <= maxChunkOut);
            for (int i = 0; i < produced * channels; i++) {
                float s = outChunk[i];
                assertFalse("NaN output at " + srcRate + "->" + dstRate, Float.isNaN(s));
                assertFalse("Inf output at " + srcRate + "->" + dstRate, Float.isInfinite(s));
            }
            if (produced > 0 && totalOut + produced <= allOut.length / channels) {
                System.arraycopy(outChunk, 0, allOut, totalOut * channels, produced * channels);
                totalOut += produced;
            }
            srcIdx += n;
        }

        // Bounded-loop EOS flush must never exceed maxOutFrames and must terminate at 0.
        int flushMax = 64;
        float[] flushBuf = new float[flushMax * channels];
        int flushLoops = 0;
        while (true) {
            int flushed = r.flush(flushBuf, flushMax);
            assertTrue("flush must not exceed maxOutFrames", flushed >= 0 && flushed <= flushMax);
            if (flushed == 0) break;
            if (totalOut + flushed <= allOut.length / channels) {
                System.arraycopy(flushBuf, 0, allOut, totalOut * channels, flushed * channels);
                totalOut += flushed;
            }
            flushLoops++;
            assertTrue("flush must terminate in bounded loops", flushLoops < 200);
        }

        double expectedFrames = inFrames * (double) dstRate / srcRate;
        assertTrue("output frame count close to expected: got=" + totalOut
                        + " expected=" + expectedFrames,
                Math.abs(totalOut - expectedFrames) < dstRate * 0.05);

        double measuredHz = estimateFrequencyHz(allOut, totalOut, channels, dstRate);
        assertEquals("frequency mismatch for " + srcRate + "->" + dstRate,
                freqHz, measuredHz, toleranceHz);
    }

    @Test
    public void upsampling16kBtScoTo48kPreservesFrequency() {
        assertSineResampling(16000, 48000, 1, 1000.0, 25.0);
    }

    @Test
    public void upsampling32kBleTo48kPreservesFrequency() {
        assertSineResampling(32000, 48000, 1, 1000.0, 25.0);
    }

    @Test
    public void upsampling48kTo96kPreservesFrequencyStereo() {
        assertSineResampling(48000, 96000, 2, 1000.0, 25.0);
    }

    @Test
    public void downsampling96kTo48kAntiAliasedPreservesFrequency() {
        assertSineResampling(96000, 48000, 2, 1000.0, 25.0);
    }

    @Test
    public void downsampling96kTo44100PreservesFrequency() {
        assertSineResampling(96000, 44100, 1, 1000.0, 25.0);
    }

    @Test
    public void bidirectional44100And48000PreserveFrequency() {
        assertSineResampling(44100, 48000, 2, 1000.0, 25.0);
        assertSineResampling(48000, 44100, 2, 1000.0, 25.0);
    }

    @Test
    public void passthroughCopiesIdenticallyAndResetClearsState() {
        StreamingResampler r = new StreamingResampler();
        r.prepare(48000, 48000, 2);
        assertTrue(r.isPassThrough());
        float[] in = new float[]{0.25f, -0.5f, 0.75f, -0.125f};
        float[] out = new float[4];
        int produced = r.process(in, 2, out);
        assertEquals(2, produced);
        for (int i = 0; i < 4; i++) {
            assertEquals(in[i], out[i], 1e-6f);
        }
        assertEquals(0, r.flush(out, 2));

        // Reset clears downsampling/upsampling filter state cleanly.
        r.prepare(96000, 48000, 1);
        float[] impulse = new float[128];
        impulse[0] = 1.0f;
        float[] out1 = new float[128];
        r.process(impulse, 128, out1);
        r.reset();
        float[] silence = new float[64];
        float[] out2 = new float[64];
        int n2 = r.process(silence, 64, out2);
        for (int i = 0; i < n2; i++) {
            assertEquals("reset must clear history", 0f, out2[i], 1e-6f);
        }
    }

    @Test
    public void dspCrossfadeAndToleranceScaleWithSampleRate() {
        assertEquals(220, Dsp.crossfadeFrameCount(44100));
        assertEquals(240, Dsp.crossfadeFrameCount(48000));
        assertEquals(480, Dsp.crossfadeFrameCount(96000));

        assertEquals(441, Dsp.endToleranceFrames(44100));
        assertEquals(480, Dsp.endToleranceFrames(48000));
        assertEquals(960, Dsp.endToleranceFrames(96000));

        assertEquals(1102, Dsp.endPlayheadToleranceFrames(44100));
        assertEquals(1200, Dsp.endPlayheadToleranceFrames(48000));
        assertEquals(2400, Dsp.endPlayheadToleranceFrames(96000));
    }

    @Test
    public void saveFormatBytesPerMinuteScalesWithSampleRateAndChannels() {
        long wav32_48k = SaveFormat.WAV32.bytesPerMinute(RecordPreset.MUSIC, 48000, 2);
        long wav32_96k = SaveFormat.WAV32.bytesPerMinute(RecordPreset.MUSIC, 96000, 2);
        assertEquals(wav32_48k * 2L, wav32_96k);

        long wav32_mono = SaveFormat.WAV32.bytesPerMinute(RecordPreset.MUSIC, 48000, 1);
        assertEquals(wav32_48k / 2L, wav32_mono);

        long flac_48k = SaveFormat.FLAC.bytesPerMinute(RecordPreset.MUSIC, 48000, 2);
        long flac_96k = SaveFormat.FLAC.bytesPerMinute(RecordPreset.MUSIC, 96000, 2);
        assertEquals(flac_48k * 2L, flac_96k);
    }
}
