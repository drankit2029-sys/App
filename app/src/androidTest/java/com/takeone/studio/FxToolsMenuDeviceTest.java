package com.takeone.studio;

import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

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

import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;

@RunWith(AndroidJUnit4.class)
public class FxToolsMenuDeviceTest {

    @Test
    public void toolsMenuAndAnalyzerResultAreRoomy() throws Exception {
        Instrumentation instr = InstrumentationRegistry.getInstrumentation();
        Context ctx = instr.getTargetContext();
        UiDevice device = UiDevice.getInstance(instr);
        TrialAndBillingManager.setTestOverridePro(Boolean.TRUE);
        AdMobManager.setTestOverrideAdsEnabled(Boolean.FALSE);

        File work = new File(RecordingEngine.takesDir(ctx),
                "tools-ui-" + System.nanoTime());
        assertTrue(work.mkdirs() || work.isDirectory());
        File input = new File(work, "input.wav");
        copyAsset(instr, input);
        RecordingEngine engine = RecordingEngine.get();
        engine.abortAndDelete();
        engine.attachExisting(ctx, input, "Tools UI", 1,
                RecordingEngine.payloadBytesOf(input));

        Activity activity = launch(instr);
        final File inputFile = input;
        ui(activity, () -> ((MainActivity) activity).openStudioWithEdit(
                inputFile, 991L, "Tools UI"));
        StudioFragment frag = awaitStudio(activity);
        assertNotNull(frag);

        final View[] rootHolder = new View[1];
        ui(activity, () -> rootHolder[0] = frag.getView());
        WaveformView waveform = rootHolder[0].findViewById(R.id.waveform);
        for (int i = 0; i < 80 && waveform.historyCount() <= 1; i++) {
            Thread.sleep(100);
        }
        ui(activity, () -> waveform.selectRange(0f, 1f));
        ui(activity, () -> rootHolder[0].findViewById(R.id.btnDspFx).performClick());
        for (int i = 0; i < 50 && !frag.isFxPanelOpen(); i++) Thread.sleep(100);
        assertTrue("FX panel did not open", frag.isFxPanelOpen());
        Thread.sleep(500);
        device.takeScreenshot(new File(work, "01-panel.jpg"));

        View tools = rootHolder[0].findViewById(R.id.fxToolsBtn);
        final int[] xy = new int[2];
        ui(activity, () -> tools.getLocationOnScreen(xy));
        UiObject2 toolsUi = device.findObject(By.text("Tools"));
        assertNotNull("Tools button missing", toolsUi);
        toolsUi.click();
        Thread.sleep(700);
        device.takeScreenshot(new File(work, "02-tools-menu.jpg"));

        UiObject2 spectrum = device.findObject(By.text("Plot Spectrum"));
        assertNotNull("Plot Spectrum item missing", spectrum);
        spectrum.click();
        Thread.sleep(1500);
        device.takeScreenshot(new File(work, "03-spectrum-result.jpg"));

        UiObject2 close = device.findObject(By.text("Close"));
        if (close != null) close.click();
        Thread.sleep(300);
        toolsUi = device.findObject(By.text("Tools"));
        assertNotNull("Tools button missing after close", toolsUi);
        toolsUi.click();
        Thread.sleep(500);
        UiObject2 diag = device.findObject(By.text("Audio Diagnostics"));
        assertNotNull("Audio Diagnostics item missing", diag);
        diag.click();
        Thread.sleep(1500);
        device.takeScreenshot(new File(work, "04-diagnostics-result.jpg"));

        System.out.println("TOOLS-UI shots in " + work.getAbsolutePath());
        TrialAndBillingManager.setTestOverridePro(null);
        AdMobManager.setTestOverrideAdsEnabled(null);
    }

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

    private static void copyAsset(Instrumentation instr, File dst) throws Exception {
        try (InputStream in = instr.getContext().getAssets().open("take2_48k_f32.wav");
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[262144];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
}
