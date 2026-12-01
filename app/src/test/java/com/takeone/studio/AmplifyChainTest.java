package com.takeone.studio;

import static org.junit.Assert.assertTrue;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * Regression: an Amplify slot driven through the real rack config must change
 * a near-full-scale take. The isolated processor test used a quiet probe, which
 * hid the old non-clipping clamp that reduced every positive gain to ~0 dB.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class AmplifyChainTest {

    private static final int SR = 48000;

    private static float[] sine(int frames, float amp) {
        float[] out = new float[frames];
        for (int f = 0; f < frames; f++) {
            out[f] = (float) (Math.sin(2.0 * Math.PI * 440 * f / SR) * amp);
        }
        return out;
    }

    private static double rmsDb(float[] buf) {
        double sum = 0;
        for (float v : buf) sum += (double) v * v;
        return 10 * Math.log10(Math.max(1e-12, sum / buf.length));
    }

    private static File writeWav(File dir, String name, float[] data)
            throws Exception {
        File f = new File(dir, name);
        try (RandomAccessFile raf = new RandomAccessFile(f, "rw")) {
            raf.setLength(0);
            raf.write(Dsp.wavFloatHeader(1, SR, data.length * 4L));
            Dsp.writeFloatsLE(raf, data, 0, data.length);
        }
        return f;
    }

    private static float[] readWav(File f) throws Exception {
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(f);
        float[] out = new float[(int) (info.dataBytes / 4)];
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(info.dataStart);
            byte[] bytes = new byte[out.length * 4];
            raf.readFully(bytes);
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(bytes)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            bb.asFloatBuffer().get(out);
        }
        return out;
    }

    @Test
    public void amplifySlotChangesNearFullScaleTakeThroughTheChain()
            throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "amplify-chain-" + System.nanoTime());
        assertTrue(dir.mkdirs() || dir.isDirectory());
        int frames = SR;
        float[] dry = sine(frames, 0.9f);
        File wav = writeWav(dir, "take.wav", dry);

        DspChain.Config cfg = new DspChain.Config();
        cfg.slots.clear();
        cfg.slots.add(new DspChain.EffectSlot(
                DspChain.EffectType.AMPLIFY, true, 1200, false));
        DspChain chain = new DspChain(1, cfg);
        assertTrue("rack must be active", chain.isActive());
        assertTrue("amplify must run in place", chain.hasInPlaceProcessors());

        EditEngine.applyDspToRange(wav, 0, frames, chain, null);
        float[] wet = readWav(wav);
        double delta = rmsDb(wet) - rmsDb(dry);
        assertTrue("Amplify slot must lift a near-full-scale take, got "
                + delta + " dB", delta > 2.5);
        float peak = 0f;
        for (float v : wet) peak = Math.max(peak, Math.abs(v));
        assertTrue("Amplify must not overflow: " + peak, peak <= 1.0f);
        //noinspection ResultOfMethodCallIgnored
        wav.delete();
        //noinspection ResultOfMethodCallIgnored
        dir.delete();
    }
}
