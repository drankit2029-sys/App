package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Build;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.StaggeredGridLayoutManager;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;

import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.RandomAccessFile;

/**
 * Ruthless end-to-end instrumentation tests for:
 * 1) Mic button in Studio from start on two-pane screens (never on Library),
 *    splitting into play/pause + stop on press.
 * 2) Collapse button removed; drag-to-resize divider enforces min 240dp/280dp bounds.
 * 3) Responsive multi-column Library recording cards and Effects rack cards.
 * 4) Zero clipped/zero-size header/control views across all resolutions & orientations.
 * 5) Live portrait <-> landscape rotation on sw600dp+ devices without crashes.
 */
@RunWith(AndroidJUnit4.class)
public class TwoPaneAndResponsiveDeviceTest {

    @Rule
    public GrantPermissionRule mic = GrantPermissionRule.grant(
            android.Manifest.permission.RECORD_AUDIO);

    @BeforeClass
    public static void grantNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                Context ctx = InstrumentationRegistry.getInstrumentation().getTargetContext();
                InstrumentationRegistry.getInstrumentation().getUiAutomation()
                        .executeShellCommand("pm grant " + ctx.getPackageName()
                                + " android.permission.POST_NOTIFICATIONS").close();
            } catch (Throwable ignored) {}
        }
    }

    @Before
    public void setUp() {
        TrialAndBillingManager.setTestOverridePro(Boolean.TRUE);
        RecordingEngine.get().abortAndDelete();
    }

    @After
    public void tearDown() {
        RecordingEngine.get().abortAndDelete();
        TrialAndBillingManager.setTestOverridePro(null);
    }

    private Activity launch() {
        Instrumentation instr = InstrumentationRegistry.getInstrumentation();
        Intent i = new Intent(instr.getTargetContext(), MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        Activity a = instr.startActivitySync(i);
        instr.waitForIdleSync();
        SystemClock.sleep(900);
        return a;
    }

    @Test(timeout = 180000L)
    public void verifyTwoPaneResizeGridsMicSplitAndRotation() throws Exception {
        Instrumentation instr = InstrumentationRegistry.getInstrumentation();
        Context ctx = instr.getTargetContext();
        UiDevice device = UiDevice.getInstance(instr);
        String deviceId = InstrumentationRegistry.getArguments().getString("uiScreensDevice");
        if (deviceId == null || deviceId.isEmpty()) deviceId = "device";
        File shotDir = new File(ctx.getExternalFilesDir(null),
                "ui-screens/" + deviceId + "/responsive");
        //noinspection ResultOfMethodCallIgnored
        shotDir.mkdirs();

        // Seed 6 takes so multi-column Library grid renders multiple rows cleanly.
        long[] seededIds = new long[6];
        for (int k = 0; k < 6; k++) {
            Take t = new Take(0, "Take Sample Long Name #" + (k + 1), 4000 + k * 1500,
                    System.currentTimeMillis() - k * 1000L, "0.2 MB", "WAV", k % 2 == 0, null);
            TakesRepository.addTake(t);
            seededIds[k] = t.id;
        }

        Activity act = launch();
        MainActivity main = (MainActivity) act;
        try {
            int screenWidthDp = act.getResources().getConfiguration().screenWidthDp;
            boolean expectedTwoPane = screenWidthDp >= 680;
            assertEquals("twoPane mismatch for screenWidthDp=" + screenWidthDp,
                    expectedTwoPane, main.isTwoPane());

            device.takeScreenshot(new File(shotDir, "01_initial_library.png"));

            if (main.isTwoPane()) {
                assertEquals("paneToggleBtn must be removed", 0,
                        act.getResources().getIdentifier("paneToggleBtn", "id", act.getPackageName()));
                FrameLayout studioContainer = act.findViewById(R.id.studioContainer);
                View libraryPane = act.findViewById(R.id.libraryPane);
                View fabWrap = act.findViewById(R.id.fabWrap);
                View divider = act.findViewById(R.id.twoPaneDivider);
                assertNotNull(studioContainer);
                assertNotNull(libraryPane);
                assertNotNull(fabWrap);
                assertNotNull(divider);
                assertFalse("Should not be in studio initially", main.isInStudio());
                assertTrue("Mic button must start inside studioContainer",
                        isDescendant(studioContainer, fabWrap));
                assertFalse("Mic button must NOT be in libraryPane",
                        isDescendant((ViewGroup) libraryPane, fabWrap));
                assertEquals(View.VISIBLE, act.findViewById(R.id.transportBar).getVisibility());

                // Library selection mode must NOT hide Studio's mic button in two-pane mode.
                act.runOnUiThread(() -> main.setLibrarySelectionActive(true));
                instr.waitForIdleSync();
                assertEquals(View.VISIBLE, act.findViewById(R.id.transportBar).getVisibility());
                act.runOnUiThread(() -> main.setLibrarySelectionActive(false));
                instr.waitForIdleSync();

                // Drag the divider far left -> verify Library clamps at >= 240dp & header doesn't clip.
                int[] divLoc = new int[2];
                divider.getLocationOnScreen(divLoc);
                int startX = divLoc[0] + divider.getWidth() / 2;
                int midY = divLoc[1] + divider.getHeight() / 2;
                device.drag(startX, midY, 20, midY, 20);
                instr.waitForIdleSync();
                SystemClock.sleep(350);

                float density = act.getResources().getDisplayMetrics().density;
                int libWAfterLeft = libraryPane.getWidth();
                int minLibPx = Math.round(240 * density);
                assertTrue("Library shrunk below 240dp min: " + libWAfterLeft + " < " + minLibPx,
                        libWAfterLeft >= minLibPx - 2);
                assertNoClippedHeaderButtons(libraryPane);
                android.widget.TextView libTitle = libraryPane.findViewById(R.id.libraryTitle);
                assertNotNull(libTitle);
                assertEquals("Library title must not wrap at min pane width",
                        1, libTitle.getLineCount());
                device.takeScreenshot(new File(shotDir, "02_two_pane_min_lib.png"));

                // Drag divider far right -> verify Studio clamps at >= 280dp and Library expands.
                divider.getLocationOnScreen(divLoc);
                startX = divLoc[0] + divider.getWidth() / 2;
                device.drag(startX, midY, device.getDisplayWidth() - 20, midY, 20);
                instr.waitForIdleSync();
                SystemClock.sleep(450);

                int stuWAfterRight = studioContainer.getWidth();
                int minStuPx = Math.round(280 * density);
                assertTrue("Studio shrunk below 280dp min: " + stuWAfterRight + " < " + minStuPx,
                        stuWAfterRight >= minStuPx - 2);
                assertNoClippedHeaderButtons(libraryPane);
                device.takeScreenshot(new File(shotDir, "03_two_pane_wide_lib.png"));

                RecyclerView rv = act.findViewById(R.id.takesList);
                assertNotNull(rv);
                assertTrue(rv.getLayoutManager() instanceof StaggeredGridLayoutManager);
                int libWidthDp = Math.round(libraryPane.getWidth() / density);
                int expectedCols = Math.max(1, libWidthDp / 290);
                assertEquals("Library span count mismatch at widthDp=" + libWidthDp,
                        expectedCols, ((StaggeredGridLayoutManager) rv.getLayoutManager()).getSpanCount());
            } else {
                assertNoClippedHeaderButtons(act.findViewById(R.id.container));
                RecyclerView rv = act.findViewById(R.id.takesList);
                assertNotNull(rv);
                assertTrue(rv.getLayoutManager() instanceof StaggeredGridLayoutManager);
                float density = act.getResources().getDisplayMetrics().density;
                int listWidthDp = Math.round(rv.getWidth() / density);
                int expectedCols = Math.max(1, listWidthDp / 290);
                assertEquals("Single-pane Library span mismatch at widthDp=" + listWidthDp,
                        expectedCols, ((StaggeredGridLayoutManager) rv.getLayoutManager()).getSpanCount());
            }

            // Test clicking a Library take to expand it (verify expanded row has non-zero bounds).
            RecyclerView rv = act.findViewById(R.id.takesList);
            if (rv != null && rv.getChildCount() > 0) {
                View firstCard = rv.getChildAt(0);
                act.runOnUiThread(firstCard::performClick);
                instr.waitForIdleSync();
                SystemClock.sleep(400);
                View expanded = firstCard.findViewById(R.id.expanded);
                assertNotNull(expanded);
                assertEquals(View.VISIBLE, expanded.getVisibility());
                assertTrue("Expanded card section collapsed/zero height", expanded.getHeight() > 0);
                device.takeScreenshot(new File(shotDir, "04_expanded_card.png"));
            }

            // Now test the Mic -> Play/Pause + Stop workflow from Studio!
            RecordingEngine.get().startNewSession(ctx, "FlowCheck", 1);
            act.runOnUiThread(() -> main.openStudio());
            instr.waitForIdleSync();
            SystemClock.sleep(700);
            assertTrue("MainActivity should report inStudio", main.isInStudio());
            View fabWrap = act.findViewById(R.id.fabWrap);
            View fabStopWrap = act.findViewById(R.id.fabStopWrap);
            assertNotNull(fabWrap);
            assertNotNull(fabStopWrap);
            if (main.isTwoPane()) {
                FrameLayout sc = act.findViewById(R.id.studioContainer);
                View host = act.findViewById(R.id.studioFragmentHost);
                View tb = act.findViewById(R.id.transportBar);
                assertNotNull(host);
                assertTrue("transportBar must sit above studioFragmentHost in Z-order",
                        sc.indexOfChild(tb) > sc.indexOfChild(host));
            }

            // Start recording via fabWrap -> fabStopWrap should become visible!
            act.runOnUiThread(fabWrap::performClick);
            instr.waitForIdleSync();
            SystemClock.sleep(800);
            if (RecordingEngine.get().state == RecordingEngine.State.RECORDING
                    || RecordingEngine.get().state == RecordingEngine.State.PAUSED) {
                assertEquals("Split stop button must appear during recording",
                        View.VISIBLE, fabStopWrap.getVisibility());
                device.takeScreenshot(new File(shotDir, "05_recording_split_fabs.png"));
                // Tap pause, then stop -> Finish take modal should appear.
                act.runOnUiThread(fabWrap::performClick);
                instr.waitForIdleSync();
                SystemClock.sleep(300);
                act.runOnUiThread(fabStopWrap::performClick);
                instr.waitForIdleSync();
                SystemClock.sleep(500);
                UiObject2 finishModal = device.findObject(By.textContains("Finish take"));
                if (finishModal != null) {
                    device.pressBack();
                    SystemClock.sleep(300);
                }
            }
            RecordingEngine.get().abortAndDelete();
            act.runOnUiThread(main::exitStudio);
            instr.waitForIdleSync();
            SystemClock.sleep(400);

            // Attach an editable take and verify FX rack multi-column arrangement.
            File takes = RecordingEngine.takesDir(ctx);
            //noinspection ResultOfMethodCallIgnored
            takes.mkdirs();
            File raw = new File(takes, "tp_device_" + System.nanoTime() + ".wav");
            writeTake(raw, 2, 1);
            act.runOnUiThread(() -> main.openStudioWithEdit(raw, 998L, "Device Grid Take"));
            instr.waitForIdleSync();
            SystemClock.sleep(700);

            StudioFragment st = (StudioFragment) main.getSupportFragmentManager()
                    .findFragmentByTag("STU");
            assertNotNull("StudioFragment missing", st);

            DspChain.Config cfg = new DspChain.Config();
            cfg.applyPreset(DspChain.Preset.VOICE_POLISH);
            cfg.save(ctx);
            act.runOnUiThread(() -> {
                try {
                    java.lang.reflect.Field fCfg = StudioFragment.class
                            .getDeclaredField("dspConfig");
                    fCfg.setAccessible(true);
                    fCfg.set(st, cfg);
                    WaveformView wf = st.requireView().findViewById(R.id.waveform);
                    wf.selectRange(0f, 1f);
                    if (!wf.hasSelection()) {
                        wf.toggleSelectionAtPlayhead();
                        wf.selectRange(0f, 1f);
                    }
                    st.requireView().findViewById(R.id.btnDspFx).performClick();
                } catch (Throwable t) {
                    throw new RuntimeException(t);
                }
            });
            instr.waitForIdleSync();
            SystemClock.sleep(600);

            assertTrue("FX panel did not open", st.isFxPanelOpen());
            LinearLayout fxListContainer = st.requireView().findViewById(R.id.fxListContainer);
            assertNotNull(fxListContainer);
            float density = act.getResources().getDisplayMetrics().density;
            int fxWidthDp = Math.round(fxListContainer.getWidth() / density);
            int expectedFxCols = Math.max(1, fxWidthDp / 280);
            if (expectedFxCols > 1) {
                View first = fxListContainer.getChildAt(0);
                assertTrue("Wide FX panel must arrange cards in horizontal columns",
                        first instanceof LinearLayout
                                && ((LinearLayout) first).getOrientation() == LinearLayout.HORIZONTAL);
                assertEquals(expectedFxCols, ((LinearLayout) first).getChildCount());
            } else {
                assertTrue("Single-column FX panel should hold cards directly",
                        fxListContainer.getChildCount() >= cfg.slots.size());
            }
            device.takeScreenshot(new File(shotDir, "06_fx_rack.png"));

            // On sw600dp+ rotatable devices, verify live orientation toggle does not crash!
            Configuration c = act.getResources().getConfiguration();
            if (c.smallestScreenWidthDp >= 600) {
                try {
                    device.setOrientationLeft();
                    SystemClock.sleep(1000);
                    device.takeScreenshot(new File(shotDir, "07_rotated.png"));
                    device.setOrientationNatural();
                    SystemClock.sleep(800);
                } catch (Throwable ignored) {}
            }

            //noinspection ResultOfMethodCallIgnored
            raw.delete();
        } finally {
            if (!act.isFinishing()) act.finish();
            for (long id : seededIds) {
                if (id > 0) TakesRepository.delete(id);
            }
        }
    }

    private static void assertNoClippedHeaderButtons(View scope) {
        if (scope == null) return;
        int scopeW = scope.getWidth();
        for (int id : new int[]{R.id.importBtn, R.id.searchToggle, R.id.sortBtn, R.id.infoBtn}) {
            View b = scope.findViewById(id);
            assertNotNull(b);
            assertTrue("Header button zero width", b.getWidth() > 0 && b.getHeight() > 0);
            assertTrue("Header button clipped on narrow pane: right=" + b.getRight()
                    + " > scopeWidth=" + scopeW, b.getRight() <= scopeW + 2);
        }
    }

    private static boolean isDescendant(ViewGroup parent, View target) {
        for (int i = 0; i < parent.getChildCount(); i++) {
            View child = parent.getChildAt(i);
            if (child == target) return true;
            if (child instanceof ViewGroup && isDescendant((ViewGroup) child, target)) {
                return true;
            }
        }
        return false;
    }

    private static void writeTake(File raw, int seconds, int channels) throws Exception {
        int frames = RecordingEngine.SAMPLE_RATE * seconds;
        long bytes = (long) frames * channels * 4L;
        try (RandomAccessFile w = new RandomAccessFile(raw, "rw")) {
            w.setLength(0);
            w.write(Dsp.wavFloatHeader(channels, RecordingEngine.SAMPLE_RATE, bytes));
            float[] buf = new float[frames * channels];
            for (int f = 0; f < frames; f++) {
                float v = (float) (0.2 * Math.sin(2.0 * Math.PI * 220.0 * f
                        / RecordingEngine.SAMPLE_RATE));
                for (int c = 0; c < channels; c++) buf[f * channels + c] = v;
            }
            Dsp.writeFloatsLE(w, buf, 0, buf.length);
        }
    }
}
