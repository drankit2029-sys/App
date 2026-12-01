package com.takeone.studio;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * End-to-end regression for the reported "Amplify does nothing" bug: an
 * Amplify slot with a non-zero dial must change the attached take through the
 * real Studio bake path (config -> DspChain -> EditEngine).
 */
@RunWith(AndroidJUnit4.class)
public class AmplifyUiPathTest {

    private static final String ASSET = "take2_48k_f32.wav";

    @Test
    public void amplifySlotChangesTheAttachedTake() throws Exception {
        Instrumentation instr = InstrumentationRegistry.getInstrumentation();
        Context ctx = instr.getTargetContext();
        TrialAndBillingManager.setTestOverridePro(Boolean.TRUE);
        AdMobManager.setTestOverrideAdsEnabled(Boolean.FALSE);

        File work = new File(RecordingEngine.takesDir(ctx),
                "amplify-uipath-" + System.nanoTime());
        assertTrue(work.mkdirs() || work.isDirectory());
        File input = new File(work, "input.wav");
        copyAsset(instr, ASSET, input);
        double before = rmsDb(input);

        RecordingEngine engine = RecordingEngine.get();
        engine.abortAndDelete();
        engine.attachExisting(ctx, input, "Amplify UI",
                channels(input), RecordingEngine.payloadBytesOf(input));

        Activity activity = launch(instr);
        assertNotNull(activity);
        final File inputFile = input;
        ui(activity, () -> ((MainActivity) activity).openStudioWithEdit(
                inputFile, 991L, "Amplify UI"));
        StudioFragment frag = awaitStudio(activity);
        assertNotNull("Studio never appeared", frag);

        ui(activity, () -> {
            try {
                DspChain.Config cfg = configOf(frag);
                cfg.clearRack();
                DspChain.EffectSlot slot = new DspChain.EffectSlot(
                        DspChain.EffectType.AMPLIFY, true, 1200, false);
                cfg.slots.add(slot);
                cfg.save(activity);
                rebuildRack(frag);
                assertTrue("rack must be active", cfg.isActive());
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        });

        ui(activity, frag::applyEffectsToSelection);
        for (int i = 0; i < 100; i++) {
            if (baked(frag)) break;
            Thread.sleep(100);
        }
        Thread.sleep(500);

        double after = rmsDb(input);
        assertTrue("Amplify slot must change the take: before=" + before
                + " dB after=" + after + " dB", after - before > 2.5);
        assertTrue("Amplify must not overflow", peak(input) <= 1.0f);
        TrialAndBillingManager.setTestOverridePro(null);
        AdMobManager.setTestOverrideAdsEnabled(null);
    }

    @Test
    public void coupledAmplifySlotChangesTheAttachedTake() throws Exception {
        Instrumentation instr = InstrumentationRegistry.getInstrumentation();
        Context ctx = instr.getTargetContext();
        TrialAndBillingManager.setTestOverridePro(Boolean.TRUE);
        AdMobManager.setTestOverrideAdsEnabled(Boolean.FALSE);

        File work = new File(RecordingEngine.takesDir(ctx),
                "amplify-coupled-" + System.nanoTime());
        assertTrue(work.mkdirs() || work.isDirectory());
        File input = new File(work, "input.wav");
        copyAsset(instr, ASSET, input);
        double before = rmsDb(input);

        RecordingEngine engine = RecordingEngine.get();
        engine.abortAndDelete();
        engine.attachExisting(ctx, input, "Amplify coupled",
                channels(input), RecordingEngine.payloadBytesOf(input));

        Activity activity = launch(instr);
        assertNotNull(activity);
        final File inputFile = input;
        ui(activity, () -> ((MainActivity) activity).openStudioWithEdit(
                inputFile, 991L, "Amplify coupled"));
        StudioFragment frag = awaitStudio(activity);
        assertNotNull("Studio never appeared", frag);

        ui(activity, () -> {
            try {
                DspChain.Config cfg = configOf(frag);
                cfg.clearRack();
                DspChain.EffectSlot slot = new DspChain.EffectSlot(
                        DspChain.EffectType.AMPLIFY, true, 100, false);
                slot.extraParams.put("amp_peak", -529);
                cfg.slots.add(slot);
                cfg.save(activity);
                rebuildRack(frag);
                assertTrue("rack must be active", cfg.isActive());
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        });

        ui(activity, frag::applyEffectsToSelection);
        for (int i = 0; i < 100; i++) {
            if (baked(frag)) break;
            Thread.sleep(100);
        }
        Thread.sleep(500);

        double after = rmsDb(input);
        assertTrue("Coupled Amplify slot must change the take: before="
                + before + " dB after=" + after + " dB", after - before > 0.4);
        assertTrue("Amplify must not overflow", peak(input) <= 1.0f);
        TrialAndBillingManager.setTestOverridePro(null);
        AdMobManager.setTestOverrideAdsEnabled(null);
    }

    // ---------------------------------------------------------------- helpers

    private static Activity launch(Instrumentation instr) {
        Intent i = new Intent(instr.getTargetContext(), MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        return instr.startActivitySync(i);
    }

    private static void ui(Activity activity, Runnable action) {
        activity.runOnUiThread(action);
        InstrumentationRegistry.getInstrumentation().waitForIdleSync();
    }

    private static StudioFragment awaitStudio(Activity activity) throws Exception {
        for (int i = 0; i < 100; i++) {
            final StudioFragment[] holder = new StudioFragment[1];
            ui(activity, () -> holder[0] = (StudioFragment)
                    ((MainActivity) activity).getSupportFragmentManager()
                            .findFragmentByTag("STU"));
            if (holder[0] != null && holder[0].getView() != null) return holder[0];
            Thread.sleep(100);
        }
        return null;
    }

    private static DspChain.Config configOf(StudioFragment frag) throws Exception {
        Field f = StudioFragment.class.getDeclaredField("dspConfig");
        f.setAccessible(true);
        return (DspChain.Config) f.get(frag);
    }

    private static void rebuildRack(StudioFragment frag) throws Exception {
        Method m = StudioFragment.class.getDeclaredMethod("rebuildFxRackList");
        m.setAccessible(true);
        m.invoke(frag);
    }

    private static boolean baked(StudioFragment frag) throws Exception {
        Field f = StudioFragment.class.getDeclaredField("dspBakedToRaw");
        f.setAccessible(true);
        return f.getBoolean(frag);
    }

    private static void copyAsset(Instrumentation instr, String name, File dst)
            throws Exception {
        try (InputStream in = instr.getContext().getAssets().open(name);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[262144];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static int channels(File wav) throws Exception {
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(wav);
        return info.channels;
    }

    private static float[] samples(File wav) throws Exception {
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(wav);
        float[] out = new float[(int) (info.dataBytes / 4)];
        try (RandomAccessFile raf = new RandomAccessFile(wav, "r")) {
            raf.seek(info.dataStart);
            byte[] bytes = new byte[out.length * 4];
            raf.readFully(bytes);
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(bytes)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            bb.asFloatBuffer().get(out);
        }
        return out;
    }

    private static double rmsDb(File wav) throws Exception {
        float[] s = samples(wav);
        double sum = 0;
        for (float v : s) sum += (double) v * v;
        return 10 * Math.log10(Math.max(1e-12, sum / s.length));
    }

    private static float peak(File wav) throws Exception {
        float p = 0f;
        for (float v : samples(wav)) p = Math.max(p, Math.abs(v));
        return p;
    }
}
