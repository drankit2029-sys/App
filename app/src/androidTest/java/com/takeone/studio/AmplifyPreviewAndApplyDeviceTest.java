package com.takeone.studio;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.TextView;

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
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * Reproduces the reported "Amplify does nothing / waveform does not move" with
 * the real UI: a dial change must repaint the FX preview bars, and Stop (apply)
 * must change the attached take's audio.
 */
@RunWith(AndroidJUnit4.class)
public class AmplifyPreviewAndApplyDeviceTest {

    private static final String ASSET = "take2_48k_f32.wav";

    @Test
    public void dialRepaintsPreviewAndApplyChangesAudio() throws Exception {
        Instrumentation instr = InstrumentationRegistry.getInstrumentation();
        Context ctx = instr.getTargetContext();
        TrialAndBillingManager.setTestOverridePro(Boolean.TRUE);
        AdMobManager.setTestOverrideAdsEnabled(Boolean.FALSE);

        File work = new File(RecordingEngine.takesDir(ctx),
                "amp-preview-" + System.nanoTime());
        assertTrue(work.mkdirs() || work.isDirectory());
        File input = new File(work, "input.wav");
        copyAsset(instr, ASSET, input);
        double before = rmsDb(input);

        RecordingEngine engine = RecordingEngine.get();
        engine.abortAndDelete();
        engine.attachExisting(ctx, input, "Amp preview",
                channels(input), RecordingEngine.payloadBytesOf(input));

        Activity activity = launch(instr);
        final File inputFile = input;
        ui(activity, () -> ((MainActivity) activity).openStudioWithEdit(
                inputFile, 991L, "Amp preview"));
        StudioFragment frag = awaitStudio(activity);
        assertNotNull("Studio never appeared", frag);

        final View[] rootHolder = new View[1];
        ui(activity, () -> rootHolder[0] = frag.getView());
        View root = rootHolder[0];
        WaveformView waveform = root.findViewById(R.id.waveform);
        for (int i = 0; i < 80 && waveform.historyCount() <= 1; i++) {
            Thread.sleep(100);
        }
        ui(activity, () -> waveform.selectRange(0f, 1f));
        ui(activity, () -> {
            View chip = root.findViewById(R.id.btnDspFx);
            chip.performClick();
        });
        for (int i = 0; i < 50 && !frag.isFxPanelOpen(); i++) Thread.sleep(100);
        assertTrue("FX panel did not open", frag.isFxPanelOpen());

        ui(activity, () -> {
            try {
                DspChain.Config cfg = configOf(frag);
                cfg.clearRack();
                cfg.addOrFocusSlot(DspChain.EffectType.AMPLIFY);
                cfg.save(activity);
                rebuildRack(frag);
            } catch (Throwable t) {
                throw new RuntimeException(t);
            }
        });
        Thread.sleep(1200);
        float[] dryHistory = historyOf(waveform);

        View dial = findAmplificationDial(root);
        assertNotNull("Amplification dial not found", dial);
        assertTrue("Dial is not a TeleValue", dial instanceof TeleValue);
        final View plus = plusOf((TeleValue) dial);
        assertNotNull("Amplification + button not found", plus);
        for (int i = 0; i < 6; i++) {
            ui(activity, plus::performClick);
            Thread.sleep(120);
        }
        Thread.sleep(1800);

        float[] wetHistory = historyOf(waveform);
        int previewChanged = 0;
        for (int i = 0; i < Math.min(dryHistory.length, wetHistory.length); i++) {
            if (Math.abs(dryHistory[i] - wetHistory[i]) > 1e-4f) previewChanged++;
        }

        String saved = ctx.getSharedPreferences("takeone", Context.MODE_PRIVATE)
                .getString("dsp_slots_json", "");
        assertTrue("gain was not saved: " + saved, saved.contains("\"val\":600"));

        StringBuilder diag = new StringBuilder();
        diag.append("dialValue=").append(((TeleValue) dial).getValue()).append('\n')
                .append("saved=").append(saved).append('\n')
                .append("previewChanged=").append(previewChanged).append('\n')
                .append("dry=").append(java.util.Arrays.toString(
                        java.util.Arrays.copyOf(dryHistory,
                                Math.min(12, dryHistory.length)))).append('\n')
                .append("wet=").append(java.util.Arrays.toString(
                        java.util.Arrays.copyOf(wetHistory,
                                Math.min(12, wetHistory.length)))).append('\n');
        try (java.io.PrintWriter pw = new java.io.PrintWriter(
                new File(work, "diag.txt"))) {
            pw.print(diag);
        } catch (Throwable ignored) {}
        System.out.println("AMP-DIAG " + diag.toString().replace('\n', ' '));
        assertTrue("FX preview waveform did not change after the dial moved "
                + "(changed buckets=" + previewChanged + ")",
                previewChanged > 3);

        ui(activity, () -> {
            View apply = root.findViewById(R.id.fxApplyBtn);
            assertNotNull("Apply button missing", apply);
            apply.performClick();
        });
        for (int i = 0; i < 100; i++) {
            if (baked(frag)) break;
            Thread.sleep(100);
        }
        Thread.sleep(500);
        double after = rmsDb(input);
        assertTrue("Apply did not change the take: before=" + before
                + " after=" + after, after - before > 2.0);
        TrialAndBillingManager.setTestOverridePro(null);
        AdMobManager.setTestOverrideAdsEnabled(null);
    }

    // ---- helpers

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
            final StudioFragment[] h = new StudioFragment[1];
            ui(activity, () -> h[0] = (StudioFragment)
                    ((MainActivity) activity).getSupportFragmentManager()
                            .findFragmentByTag("STU"));
            if (h[0] != null && h[0].getView() != null) return h[0];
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

    private static View plusOf(TeleValue tv) throws Exception {
        Field f = TeleValue.class.getDeclaredField("plus");
        f.setAccessible(true);
        return (View) f.get(tv);
    }

    private static float[] historyOf(WaveformView w) throws Exception {
        Field f = WaveformView.class.getDeclaredField("history");
        f.setAccessible(true);
        float[] h = (float[]) f.get(w);
        Field c = WaveformView.class.getDeclaredField("count");
        c.setAccessible(true);
        int n = c.getInt(w);
        float[] out = new float[n];
        System.arraycopy(h, 0, out, 0, Math.min(n, h.length));
        return out;
    }

    private static View findAmplificationDial(View root) {
        List<View> all = new ArrayList<>();
        collect(root, all);
        for (View v : all) {
            if (!(v instanceof TeleValue)) continue;
            if (containsText(v, "Amplification")) return v;
        }
        return null;
    }

    private static void collect(View v, List<View> out) {
        out.add(v);
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                collect(g.getChildAt(i), out);
            }
        }
    }

    private static boolean containsText(View v, String text) {
        if (v instanceof TextView) {
            CharSequence t = ((TextView) v).getText();
            return t != null && t.toString().contains(text);
        }
        if (v instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) v;
            for (int i = 0; i < g.getChildCount(); i++) {
                if (containsText(g.getChildAt(i), text)) return true;
            }
        }
        return false;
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
        return FormatConverter.readFloatWav(wav).channels;
    }

    private static float[] samples(File wav) throws Exception {
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(wav);
        float[] out = new float[(int) (info.dataBytes / 4)];
        try (RandomAccessFile raf = new RandomAccessFile(wav, "r")) {
            raf.seek(info.dataStart);
            byte[] bytes = new byte[out.length * 4];
            raf.readFully(bytes);
            ByteBuffer bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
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
}
