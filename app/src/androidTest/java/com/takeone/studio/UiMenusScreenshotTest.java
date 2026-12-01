package com.takeone.studio;

import static org.junit.Assert.assertNotNull;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.view.View;

import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

@RunWith(AndroidJUnit4.class)
public class UiMenusScreenshotTest {

    private static final String ASSET = "take2_48k_f32.wav";
    private static final String TAKE_TITLE = "Menu Take";

    private Instrumentation instr;
    private Context ctx;
    private UiDevice device;
    private File outRoot;
    private JSONArray shots;
    private JSONArray issues;
    private Activity activity;

    @Test(timeout = 900000L)
    public void captureMenusAndDialogs() throws Exception {
        instr = InstrumentationRegistry.getInstrumentation();
        ctx = instr.getTargetContext();
        device = UiDevice.getInstance(instr);
        TrialAndBillingManager.setTestOverridePro(Boolean.TRUE);
        AdMobManager.setTestOverrideAdsEnabled(Boolean.FALSE);

        String deviceId = arg("menuScreensDevice");
        if (deviceId == null || deviceId.isEmpty()) {
            deviceId = android.os.Build.MODEL.replaceAll("[^A-Za-z0-9_.-]", "_");
        }
        outRoot = new File(ctx.getExternalFilesDir(null),
                "menu-screens/" + deviceId);
        deleteRecursively(outRoot);
        //noinspection ResultOfMethodCallIgnored
        outRoot.mkdirs();
        shots = new JSONArray();
        issues = new JSONArray();

        RecordingEngine engine = RecordingEngine.get();
        engine.abortAndDelete();
        File takesDir = RecordingEngine.takesDir(ctx);
        //noinspection ResultOfMethodCallIgnored
        takesDir.mkdirs();
        File[] leftovers = takesDir.listFiles((dir, name) -> name.endsWith(".raw"));
        if (leftovers != null) {
            for (File leftover : leftovers) {
                //noinspection ResultOfMethodCallIgnored
                leftover.delete();
            }
        }
        File takeFile = new File(takesDir, TAKE_TITLE + ".f32.wav");
        copyAsset(takeFile);
        Take seeded = TakesRepository.addRecording(takeFile, 30000L,
                TAKE_TITLE, "WAV32");
        assertNotNull("seed take missing", seeded);

        final ConversionJob[] jobHolder = new ConversionJob[1];
        try {
            activity = launch();
            waitForText(TAKE_TITLE, 15000);

            attempt("library", "01_info_sheet", () -> {
                clickView(R.id.infoBtn);
                sleep(900);
                expectText("Privacy & Data", 4000);
            });
            attempt("library", "02_import_picker", () -> {
                clickView(R.id.importBtn);
                sleep(2200);
            });
            activity = launch();
            waitForText(TAKE_TITLE, 15000);

            attempt("library", "03_expanded_card", false, () -> {
                Object lib = ((MainActivity) activity)
                        .getSupportFragmentManager().findFragmentByTag("LIB");
                assertNotNull("library fragment missing", lib);
                java.lang.reflect.Method m = LibraryFragment.class
                        .getDeclaredMethod("onCardClick", Take.class);
                m.setAccessible(true);
                final Throwable[] error = new Throwable[1];
                ui(() -> {
                    try {
                        m.invoke(lib, seeded);
                    } catch (Throwable t) {
                        error[0] = t;
                    }
                });
                if (error[0] != null) throw new RuntimeException(error[0]);
                sleep(700);
            });
            attempt("library", "04_rename_dialog", () -> {
                clickView(R.id.btnRename);
                sleep(800);
                expectText("Rename take", 4000);
            });
            attempt("library", "05_export_menu", () -> {
                expandCard(seeded);
                clickView(R.id.btnExport);
                sleep(800);
                expectText("Export", 4000);
            });
            attempt("library", "06_selection_mode", false, () -> {
                Object lib = ((MainActivity) activity)
                        .getSupportFragmentManager().findFragmentByTag("LIB");
                assertNotNull("library fragment missing", lib);
                java.lang.reflect.Method m = LibraryFragment.class
                        .getDeclaredMethod("onCardLongPress", Take.class);
                m.setAccessible(true);
                final Throwable[] error = new Throwable[1];
                ui(() -> {
                    try {
                        m.invoke(lib, seeded);
                    } catch (Throwable t) {
                        error[0] = t;
                    }
                });
                if (error[0] != null) throw new RuntimeException(error[0]);
                sleep(700);
                expectText("Select all", 4000);
            });
            clickView(R.id.selClose);
            sleep(400);

            attempt("library", "07_conversion_card", false, () -> {
                File convRaw = new File(takesDir,
                        "menu_convert_" + System.nanoTime() + ".f32.wav");
                copyAsset(convRaw);
                jobHolder[0] = ConversionJobs.enqueue(ctx, convRaw, "Converting Take",
                        RecordPreset.MEMO, SaveFormat.M4A, 30000L);
                sleep(1800);
                expectText("Converting Take", 6000);
            });

            final File editFile = takeFile;
            final long editId = seeded.id;
            ui(() -> ((MainActivity) activity).openStudioWithEdit(
                    editFile, editId, TAKE_TITLE));
            StudioFragment frag = awaitStudio();
            assertNotNull("Studio never appeared", frag);
            final View[] rootHolder = new View[1];
            ui(() -> rootHolder[0] = frag.getView());
            WaveformView waveform = rootHolder[0].findViewById(R.id.waveform);
            for (int i = 0; i < 80 && waveform.historyCount() <= 1; i++) {
                sleep(100);
            }
            ui(() -> waveform.selectRange(0f, 1f));
            sleep(400);

            attempt("studio", "08_trim_popup", () -> {
                clickView(R.id.btnTrimCrop);
                sleep(800);
                expectText("Trim audio", 4000);
            });
            attempt("studio", "09_replace_armed", false, () -> {
                clickView(R.id.btnPreviewPlay);
                sleep(900);
            });
            clickView(R.id.btnPreviewPlay);
            sleep(300);
            attempt("studio", "10_select_and_replace", false, () -> {
                clickView(R.id.btnReplaceSeg);
                sleep(900);
            });
            attempt("studio", "11_save_edits_modal", () -> {
                java.lang.reflect.Method m = StudioFragment.class
                        .getDeclaredMethod("askEditChoiceUpFront",
                                long.class, String.class);
                m.setAccessible(true);
                final Throwable[] error = new Throwable[1];
                ui(() -> {
                    try {
                        m.invoke(frag, seeded.id, TAKE_TITLE);
                    } catch (Throwable t) {
                        error[0] = t;
                    }
                });
                if (error[0] != null) throw new RuntimeException(error[0]);
                sleep(900);
                expectText("Save edits", 4000);
            });
            attempt("fx", "12_spectrum_result", false, () -> {
                ui(() -> waveform.selectRange(0f, 1f));
                clickView(R.id.btnDspFx);
                for (int i = 0; i < 50 && !frag.isFxPanelOpen(); i++) sleep(100);
                clickView(R.id.fxToolsBtn);
                sleep(700);
                UiObject2 item = findText("Plot Spectrum");
                assertNotNull("Plot Spectrum missing", item);
                item.click();
                sleep(2200);
                expectText("Peak:", 6000);
            });
            attempt("fx", "13_diagnostics_result", () -> {
                UiObject2 close = findText("Close");
                if (close != null) close.click();
                sleep(400);
                clickView(R.id.fxToolsBtn);
                sleep(600);
                UiObject2 item = findText("Audio Diagnostics");
                assertNotNull("Audio Diagnostics missing", item);
                item.click();
                sleep(2200);
                expectText("True peak", 6000);
            });
        } catch (Throwable t) {
            issues.put("fatal: " + t.getClass().getSimpleName() + ": "
                    + t.getMessage());
        } finally {
            try {
                if (jobHolder[0] != null) {
                    ConversionJobs.cancel(jobHolder[0].jobId, true);
                }
            } catch (Throwable ignored) {
            }
            try {
                engine.abortAndDelete();
            } catch (Throwable ignored) {
            }
            try {
                TakesRepository.deleteMany(
                        java.util.Collections.singleton(seeded.id));
            } catch (Throwable ignored) {
            }
            JSONObject report = new JSONObject();
            try {
                report.put("deviceId", outRoot.getName());
                report.put("api", android.os.Build.VERSION.SDK_INT);
                report.put("screenshots", shots);
                report.put("issues", issues);
                write(new File(outRoot, "report.json"), report.toString(2));
            } catch (Throwable ignored) {
            }
            System.out.println("MENU-SHOTS " + outRoot + " shots="
                    + shots.length() + " issues=" + issues.length());
        }
    }

    private interface Step {
        void run() throws Exception;
    }

    private void attempt(String category, String name, Step step) {
        attempt(category, name, true, step);
    }

    private void attempt(String category, String name, boolean dismiss,
                         Step step) {
        try {
            step.run();
            File dir = new File(outRoot, category);
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File file = new File(dir, name + ".png");
            if (device.takeScreenshot(file) && file.length() > 0) {
                shots.put(category + "/" + name + ".png");
            } else {
                issues.put("screenshot failed: " + category + "/" + name);
            }
        } catch (Throwable t) {
            issues.put(name + ": " + t.getClass().getSimpleName() + ": "
                    + t.getMessage());
        } finally {
            if (dismiss) dismissTop();
        }
    }

    private void dismissTop() {
        String[] markers = {"Rename take", "Save edits?", "Trim audio",
                "Audio Analyzers", "Privacy & Data", "Peak:", "True peak",
                "FX Presets"};
        try {
            device.pressBack();
            sleep(250);
            for (int i = 0; i < 3; i++) {
                boolean visible = false;
                for (String marker : markers) {
                    if (device.findObject(By.textContains(marker)) != null) {
                        visible = true;
                        break;
                    }
                }
                if (!visible) break;
                device.pressBack();
                sleep(250);
            }
        } catch (Throwable ignored) {
        }
    }

    private void clickView(int id) {
        final View[] holder = new View[1];
        for (int i = 0; i < 60 && holder[0] == null; i++) {
            ui(() -> holder[0] = activity.findViewById(id));
            if (holder[0] == null) sleep(100);
        }
        assertNotNull("view missing: " + id, holder[0]);
        final View v = holder[0];
        ui(v::performClick);
        sleep(300);
    }

    private void expandCard(Take take) throws Exception {
        if (activity.findViewById(R.id.btnRename) != null) return;
        Object lib = ((MainActivity) activity)
                .getSupportFragmentManager().findFragmentByTag("LIB");
        assertNotNull("library fragment missing", lib);
        java.lang.reflect.Method m = LibraryFragment.class
                .getDeclaredMethod("onCardClick", Take.class);
        m.setAccessible(true);
        final Throwable[] error = new Throwable[1];
        ui(() -> {
            try {
                m.invoke(lib, take);
            } catch (Throwable t) {
                error[0] = t;
            }
        });
        if (error[0] != null) throw new RuntimeException(error[0]);
        sleep(500);
    }

    private UiObject2 findText(String text) {
        return device.findObject(By.textContains(text));
    }

    private void waitForText(String text, long timeoutMs) {
        long end = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < end) {
            if (findText(text) != null) return;
            sleep(200);
        }
        issues.put("text not found: " + text);
    }

    private void expectText(String text, long timeoutMs) {
        waitForText(text, timeoutMs);
    }

    private Activity launch() {
        Intent i = new Intent(ctx, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        Activity a = instr.startActivitySync(i);
        instr.waitForIdleSync();
        return a;
    }

    private StudioFragment awaitStudio() throws Exception {
        for (int i = 0; i < 100; i++) {
            final StudioFragment[] h = new StudioFragment[1];
            ui(() -> h[0] = (StudioFragment) ((MainActivity) activity)
                    .getSupportFragmentManager().findFragmentByTag("STU"));
            if (h[0] != null && h[0].getView() != null) return h[0];
            sleep(100);
        }
        return null;
    }

    private void ui(Runnable action) {
        if (activity == null) return;
        activity.runOnUiThread(action);
        instr.waitForIdleSync();
    }

    private void copyAsset(File dst) throws Exception {
        try (InputStream in = instr.getContext().getAssets().open(ASSET);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[262144];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }

    private static String arg(String key) {
        return InstrumentationRegistry.getArguments().getString(key);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static void write(File file, String text) throws Exception {
        try (java.io.FileWriter w = new java.io.FileWriter(file)) {
            w.write(text);
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) return;
        File[] children = f.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }
}
