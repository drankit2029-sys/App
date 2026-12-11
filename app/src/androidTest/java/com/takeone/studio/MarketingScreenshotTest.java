package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;

import androidx.fragment.app.Fragment;
import androidx.test.core.app.ActivityScenario;
import androidx.test.core.app.ApplicationProvider;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import androidx.test.rule.GrantPermissionRule;
import androidx.test.uiautomator.By;
import androidx.test.uiautomator.UiDevice;
import androidx.test.uiautomator.UiObject2;
import androidx.test.uiautomator.Until;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.runner.RunWith;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Captures 18 clean, ad-free, SystemUI Demo Mode (09:41) on-device TakeOne
 * marketing screenshots across all Google Play Console 2026 form factors:
 * <ul>
 *   <li>Phone (1080x2400 @ 420dpi, 411x914dp, single-pane): 6 PNGs</li>
 *   <li>Foldable 1:1 (1920x1920 @ 420dpi, 731x731dp, two-pane): 2 PNGs</li>
 *   <li>Foldable 4:3 (1920x1440 @ 360dpi, 853x640dp, two-pane): 1 PNG</li>
 *   <li>Foldable 10:16 (1200x1920 @ 360dpi, 533x853dp, single-pane): 1 PNG</li>
 *   <li>Tablet 16:10 (2560x1600 @ 320dpi, 1280x800dp, two-pane): 4 PNGs</li>
 *   <li>Desktop 16:9 (1920x1080 @ 240dpi, 1280x720dp, two-pane): 4 PNGs</li>
 * </ul>
 */
@RunWith(AndroidJUnit4.class)
public class MarketingScreenshotTest {

    private static final long HERO_ID = 1001L;
    private static final String HERO_TITLE = "Episode 14 \u2014 Cold Open";
    private static final String HERO_FILE_NAME = "episode_14_cold_open.wav";

    private static final String CREATOR_SCRIPT =
            "Welcome back to Studio Sessions.\n"
            + "Today we are recording completely on-device in 32-bit float.\n"
            + "Punch in any line without losing your take.\n"
            + "Sculpt vocals with real-time EQ, compression, and loudness mastering.\n"
            + "Export lossless WAV or FLAC whenever you are ready to publish.\n"
            + "Zero cloud uploads. Zero accounts. Just press record.";

    @Rule
    public GrantPermissionRule perms = GrantPermissionRule.grant(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.POST_NOTIFICATIONS);

    private Context ctx;
    private UiDevice device;
    private File outDir;

    @Before
    public void setUp() {
        ctx = ApplicationProvider.getApplicationContext();
        device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation());
        AdMobManager.setTestOverrideAdsEnabled(Boolean.FALSE);
        RecordingEngine.get().abortAndDelete();
        outDir = new File(ctx.getExternalFilesDir(null), "marketing-screens");
        // noinspection ResultOfMethodCallIgnored
        outDir.mkdirs();
    }

    @After
    public void tearDown() {
        RecordingEngine.get().abortAndDelete();
        AdMobManager.setTestOverrideAdsEnabled(null);
    }

    // -------------------------------------------------------------------------
    // PASS 1: Phone Portrait (1080x2400 @ 420dpi -> 411x914dp, single-pane)
    // -------------------------------------------------------------------------
    @Test
    public void seedMotionTestData() throws Exception {
        File takesDir = RecordingEngine.takesDir(ctx);
        if (takesDir != null && takesDir.exists()) {
            File[] existing = takesDir.listFiles();
            if (existing != null) {
                for (File f : existing) {
                    if (f.isFile() && f.getName().endsWith(".raw")) {
                        // noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            }
        }
        seedRealisticLibraryAndPrefs();
    }

    @Test
    public void capturePhoneScreenshots() throws Exception {
        assertEquals("Expected 1080px width for phone capture", 1080, device.getDisplayWidth());
        assertEquals("Expected 2400px height for phone capture", 2400, device.getDisplayHeight());

        File heroFile = seedRealisticLibraryAndPrefs();
        try (ActivityScenario<MainActivity> sc = launchMain()) {
            awaitLibraryReady(sc);
            sleep(900);
            assertZeroAds(sc);
            shoot("phone_01_library.png");

            // Open hero take in Studio for phone_02_waveform_selection.png
            openHeroInStudio(sc, heroFile);
            StudioFragment sf = awaitStudio(sc);
            awaitWaveformLoaded(sc, sf);

            sc.onActivity(a -> {
                applyHeroWaveformSelection(sf);
                // On phone (layout/fragment_studio.xml), teleHideBtn/teleToggle are retired GONE
                // and telePanel is permanent when FX is closed; collapse teleControls so the
                // waveform + active selection + editorStrip stay prominent and uncluttered.
                View teleControls = sf.requireView().findViewById(R.id.teleControls);
                if (teleControls != null) {
                    teleControls.setVisibility(View.GONE);
                }
            });
            sleep(700);
            shoot("phone_02_waveform_selection.png");

            // phone_03_teleprompter.png: clear selection, show teleControls, scroll script
            sc.onActivity(a -> {
                WaveformView wf = sf.requireView().findViewById(R.id.waveform);
                if (wf != null && wf.hasSelection()) {
                    wf.clearSelection();
                }
                View teleControls = sf.requireView().findViewById(R.id.teleControls);
                if (teleControls != null) {
                    teleControls.setVisibility(View.VISIBLE);
                }
                TeleprompterView tv = sf.requireView().findViewById(R.id.teleView);
                assertNotNull("teleView missing", tv);
                tv.setScrollOffset(tv.lineHeight() * 1.4f);
            });
            sleep(700);
            shoot("phone_03_teleprompter.png");

            // phone_04_fx_rack_voice_polish.png: restore selection and open FX Rack
            sc.onActivity(a -> {
                applyHeroWaveformSelection(sf);
                View fxBtn = sf.requireView().findViewById(R.id.btnDspFx);
                assertNotNull("btnDspFx missing", fxBtn);
                fxBtn.performClick();
            });
            awaitFxOpen(sc, sf);
            sleep(700);
            shoot("phone_04_fx_rack_voice_polish.png");

            // phone_05_fx_module_expanded.png: expand Compressor Pro (index 3 in VOICE_POLISH)
            // inline to reveal real DynamicsGraphView transfer curve + TeleValue controls
            sc.onActivity(a -> expandFxCardInline(sf, 3));
            sleep(700);
            sc.onActivity(a -> scrollFxCardIntoView(sf, 3));
            sleep(500);
            shoot("phone_05_fx_module_expanded.png");

            // phone_06_recording_settings.png: close FX Rack and open Recording Settings sheet
            closeFxAndOpenRecordingSettings(sc, sf);
            shoot("phone_06_recording_settings.png");
        }
    }

    // -------------------------------------------------------------------------
    // PASS 2: Foldable 1:1 Square (1920x1920 @ 420dpi -> 731x731dp, two-pane)
    // -------------------------------------------------------------------------
    @Test
    public void captureFoldableSquare() throws Exception {
        assertEquals("Expected 1920px width for foldable 1:1", 1920, device.getDisplayWidth());
        assertEquals("Expected 1920px height for foldable 1:1", 1920, device.getDisplayHeight());

        File heroFile = seedRealisticLibraryAndPrefs();
        try (ActivityScenario<MainActivity> sc = launchMain()) {
            awaitLibraryReady(sc);
            sleep(700);

            openHeroInStudio(sc, heroFile);
            StudioFragment sf = awaitStudio(sc);
            awaitWaveformLoaded(sc, sf);

            sc.onActivity(a -> {
                if (a.isTwoPane()) {
                    a.setLibraryCollapsed(false);
                }
                applyHeroWaveformSelection(sf);
                TeleprompterView tv = sf.requireView().findViewById(R.id.teleView);
                if (tv != null) {
                    tv.setScrollOffset(tv.lineHeight() * 1.1f);
                }
            });
            sleep(900);
            assertZeroAds(sc);
            shoot("fold_1x1_01_studio.png");

            sc.onActivity(a -> {
                View fxBtn = sf.requireView().findViewById(R.id.btnDspFx);
                assertNotNull("btnDspFx missing", fxBtn);
                fxBtn.performClick();
            });
            awaitFxOpen(sc, sf);
            sleep(700);
            shoot("fold_1x1_02_fx_rack.png");
        }
    }

    // -------------------------------------------------------------------------
    // PASS 3: Foldable 4:3 Landscape (1920x1440 @ 360dpi -> 853x640dp, two-pane)
    // -------------------------------------------------------------------------
    @Test
    public void captureFoldableLandscape() throws Exception {
        assertEquals("Expected 1920px width for foldable 4:3", 1920, device.getDisplayWidth());
        assertEquals("Expected 1440px height for foldable 4:3", 1440, device.getDisplayHeight());

        File heroFile = seedRealisticLibraryAndPrefs();
        try (ActivityScenario<MainActivity> sc = launchMain()) {
            awaitLibraryReady(sc);
            sleep(700);

            openHeroInStudio(sc, heroFile);
            StudioFragment sf = awaitStudio(sc);
            awaitWaveformLoaded(sc, sf);

            sc.onActivity(a -> {
                if (a.isTwoPane()) {
                    a.setLibraryCollapsed(false);
                }
                applyHeroWaveformSelection(sf);
                TeleprompterView tv = sf.requireView().findViewById(R.id.teleView);
                if (tv != null) {
                    tv.setScrollOffset(tv.lineHeight() * 1.1f);
                }
            });
            sleep(900);
            assertZeroAds(sc);
            shoot("fold_4x3_01_studio.png");
        }
    }

    // -------------------------------------------------------------------------
    // PASS 4: Foldable 10:16 Portrait (1200x1920 @ 360dpi -> 533x853dp, single-pane)
    // -------------------------------------------------------------------------
    @Test
    public void captureFoldablePortrait() throws Exception {
        assertEquals("Expected 1200px width for foldable 10:16", 1200, device.getDisplayWidth());
        assertEquals("Expected 1920px height for foldable 10:16", 1920, device.getDisplayHeight());

        seedRealisticLibraryAndPrefs();
        try (ActivityScenario<MainActivity> sc = launchMain()) {
            awaitLibraryReady(sc);
            sleep(900);
            assertZeroAds(sc);
            shoot("fold_10x16_01_library.png");
        }
    }

    // -------------------------------------------------------------------------
    // PASS 5: Tablet 16:10 Landscape (2560x1600 @ 320dpi -> 1280x800dp, two-pane)
    // -------------------------------------------------------------------------
    @Test
    public void captureTabletSuite() throws Exception {
        runTwoPaneSuite(2560, 1600, "tablet");
    }

    // -------------------------------------------------------------------------
    // PASS 6: Desktop 16:9 Landscape (1920x1080 @ 240dpi -> 1280x720dp, two-pane)
    // -------------------------------------------------------------------------
    @Test
    public void captureDesktopSuite() throws Exception {
        runTwoPaneSuite(1920, 1080, "desktop");
    }

    private void runTwoPaneSuite(int expectedW, int expectedH, String prefix) throws Exception {
        assertEquals("Expected " + expectedW + "px width for " + prefix,
                expectedW, device.getDisplayWidth());
        assertEquals("Expected " + expectedH + "px height for " + prefix,
                expectedH, device.getDisplayHeight());

        File heroFile = seedRealisticLibraryAndPrefs();
        try (ActivityScenario<MainActivity> sc = launchMain()) {
            awaitLibraryReady(sc);
            sleep(700);

            openHeroInStudio(sc, heroFile);
            StudioFragment sf = awaitStudio(sc);
            awaitWaveformLoaded(sc, sf);

            // Shot 01: Two-pane Library + Studio + Teleprompter
            sc.onActivity(a -> {
                assertTrue("MainActivity must be in two-pane mode for " + prefix, a.isTwoPane());
                a.setLibraryCollapsed(false);
                applyHeroWaveformSelection(sf);
                TeleprompterView tv = sf.requireView().findViewById(R.id.teleView);
                if (tv != null) {
                    tv.setScrollOffset(tv.lineHeight() * 1.2f);
                }
            });
            sleep(900);
            assertTwoPaneVisibleAndAdFree(sc);
            shoot(prefix + "_01_two_pane_studio.png");

            // Shot 02: Hide side inspector (Teleprompter) via desktopInspectorToggle so
            // waveform + selection expands prominently across the entire Studio stage
            sc.onActivity(a -> {
                View inspectorToggle = sf.requireView().findViewById(R.id.desktopInspectorToggle);
                if (inspectorToggle != null) {
                    inspectorToggle.performClick();
                }
                View sideInspector = sf.requireView().findViewById(R.id.studioSideInspector);
                if (sideInspector != null) {
                    assertEquals("studioSideInspector must be GONE after toggle",
                            View.GONE, sideInspector.getVisibility());
                }
            });
            sleep(700);
            shoot(prefix + "_02_waveform_selection.png");

            // Shot 03: Open FX Rack (auto-restores studioSideInspector with Voice Polish cards)
            sc.onActivity(a -> {
                if (a.isTwoPane() && a.isLibraryCollapsed()) {
                    a.setLibraryCollapsed(false);
                }
                View fxBtn = sf.requireView().findViewById(R.id.btnDspFx);
                assertNotNull("btnDspFx missing", fxBtn);
                fxBtn.performClick();
            });
            awaitFxOpen(sc, sf);
            sleep(700);
            shoot(prefix + "_03_fx_rack_voice_polish.png");

            // Shot 04: Close FX Rack and open Recording Settings 3x3 format sheet
            closeFxAndOpenRecordingSettings(sc, sf);
            shoot(prefix + "_04_recording_settings.png");
        }
    }

    // -------------------------------------------------------------------------
    // Shared UI Helpers
    // -------------------------------------------------------------------------

    private void applyHeroWaveformSelection(StudioFragment sf) {
        WaveformView wf = sf.requireView().findViewById(R.id.waveform);
        assertNotNull("waveform missing", wf);
        RecordingEngine eng = RecordingEngine.get();
        long total = Math.max(1L, eng.totalFrames());
        eng.seekCursorFrame((long) (total * 0.44f));
        wf.setPlayheadFraction(0.44f);
        wf.selectRange(0.22f, 0.72f);
        if (!wf.hasSelection()) {
            wf.toggleSelectionAtPlayhead();
            wf.selectRange(0.22f, 0.72f);
        }
        assertTrue("waveform selection must be active", wf.hasSelection());
    }

    private void expandFxCardInline(StudioFragment sf, int slotIndex) {
        LinearLayout list = sf.requireView().findViewById(R.id.fxListContainer);
        assertNotNull("fxListContainer missing", list);
        assertTrue("Expected at least " + (slotIndex + 1) + " FX cards, got " + list.getChildCount(),
                list.getChildCount() > slotIndex);
        View cardView = list.getChildAt(slotIndex);
        assertTrue("FX card must be a ViewGroup", cardView instanceof ViewGroup);
        ViewGroup pill = (ViewGroup) cardView;
        assertTrue("FX pill must have header and body", pill.getChildCount() >= 2);
        ViewGroup header = (ViewGroup) pill.getChildAt(0);
        View body = pill.getChildAt(1);
        // Header children: [0]=accentBar, [1]=checkBtn, [2]=titleCol, [3]=expandBtn, [4]=delBtn
        assertTrue("FX card header must have titleCol at index 2", header.getChildCount() >= 3);
        View titleCol = header.getChildAt(2);
        if (body.getVisibility() != View.VISIBLE) {
            titleCol.performClick();
        }
        assertEquals("Expanded FX card body must be VISIBLE", View.VISIBLE, body.getVisibility());
    }

    private void scrollFxCardIntoView(StudioFragment sf, int slotIndex) {
        ScrollView fxScroll = sf.requireView().findViewById(R.id.fxScroll);
        LinearLayout list = sf.requireView().findViewById(R.id.fxListContainer);
        if (fxScroll != null && list != null && list.getChildCount() > slotIndex) {
            View pill = list.getChildAt(slotIndex);
            fxScroll.scrollTo(0, Math.max(0, pill.getTop()));
        }
    }

    private void closeFxAndOpenRecordingSettings(
            ActivityScenario<MainActivity> sc, StudioFragment sf) throws InterruptedException {
        sc.onActivity(a -> {
            View closeBtn = sf.requireView().findViewById(R.id.fxCloseBtn);
            if (closeBtn != null) {
                closeBtn.performClick();
            }
        });
        sleep(600);
        sc.onActivity(a -> {
            View settingsRow = sf.requireView().findViewById(R.id.settingsRow);
            assertNotNull("settingsRow missing", settingsRow);
            settingsRow.performClick();
        });
        UiObject2 sheet = device.wait(Until.findObject(By.textContains("Save as")), 3000);
        assertNotNull("Recording settings sheet did not open", sheet);
        sleep(500);
    }

    private void assertZeroAds(ActivityScenario<MainActivity> sc) {
        sc.onActivity(a -> {
            View ad = a.findViewById(R.id.libraryAdContainer);
            if (ad != null) {
                assertEquals("libraryAdContainer must stay GONE", View.GONE, ad.getVisibility());
            }
        });
    }

    private void assertTwoPaneVisibleAndAdFree(ActivityScenario<MainActivity> sc) {
        sc.onActivity(a -> {
            View lib = a.findViewById(R.id.libraryPane);
            View div = a.findViewById(R.id.twoPaneDivider);
            View stu = a.findViewById(R.id.studioPane);
            assertNotNull("libraryPane missing", lib);
            assertNotNull("twoPaneDivider missing", div);
            assertNotNull("studioPane missing", stu);
            assertEquals("libraryPane must be visible", View.VISIBLE, lib.getVisibility());
            assertTrue("libraryPane must have positive width", lib.getWidth() > 0);
            assertEquals("twoPaneDivider must be visible", View.VISIBLE, div.getVisibility());
            assertEquals("studioPane must be visible", View.VISIBLE, stu.getVisibility());
            View ad = a.findViewById(R.id.libraryAdContainer);
            if (ad != null) {
                assertEquals("libraryAdContainer must stay GONE", View.GONE, ad.getVisibility());
            }
        });
    }

    // -------------------------------------------------------------------------
    // Seeding & Wait Helpers
    // -------------------------------------------------------------------------

    private File seedRealisticLibraryAndPrefs() throws IOException {
        File takesDir = RecordingEngine.takesDir(ctx);
        // noinspection ResultOfMethodCallIgnored
        takesDir.mkdirs();

        // Write realistic speech-cadence 32-bit float WAV (18s) for hero take
        File heroFile = new File(takesDir, HERO_FILE_NAME);
        writeSpeechCadenceWav(heroFile, 18.0f);

        // Write non-empty backing files for the other 4 takes so reconcile() keeps all 5
        File flacFile = writeStubFile(takesDir, "acoustic_chorus_idea.flac");
        File wav24File = writeStubFile(takesDir, "product_launch_vo.wav");
        File m4aFile = writeStubFile(takesDir, "late_night_synth.m4a");
        File opusFile = writeStubFile(takesDir, "client_interview.opus");

        long now = System.currentTimeMillis();
        List<TakeEntity> rows = Arrays.asList(
                TakeEntity.fromTake(new Take(
                        HERO_ID, HERO_TITLE, 102_000L, now - 18L * 60_000L,
                        "38.4 MB", "WAV32", true, heroFile.getAbsolutePath())),
                TakeEntity.fromTake(new Take(
                        1002L, "Acoustic Chorus Idea", 135_000L, now - 3L * 3600_000L,
                        "14.2 MB", "FLAC", true, flacFile.getAbsolutePath())),
                TakeEntity.fromTake(new Take(
                        1003L, "Product Launch VO", 58_000L, now - 6L * 3600_000L,
                        "16.1 MB", "WAV24", false, wav24File.getAbsolutePath())),
                TakeEntity.fromTake(new Take(
                        1004L, "Late Night Synth", 188_000L, now - 24L * 3600_000L,
                        "4.6 MB", "M4A", false, m4aFile.getAbsolutePath())),
                TakeEntity.fromTake(new Take(
                        1005L, "Client Interview", 760_000L, now - 48L * 3600_000L,
                        "6.1 MB", "OPUS", false, opusFile.getAbsolutePath()))
        );
        TakeDatabase.get(ctx).takes().upsertAll(rows);

        // Seed creator teleprompter script directly into takeone_script prefs
        ctx.getSharedPreferences("takeone_script", Context.MODE_PRIVATE)
                .edit()
                .putString("tele_script", CREATOR_SCRIPT)
                .commit();

        // Configure crisp TeleSettings
        TeleSettings.setTextSize(ctx, 26);
        TeleSettings.setWordsPerMinute(ctx, 120);
        TeleSettings.setWordsPerLine(ctx, 5);
        TeleSettings.toggleMirror(ctx, false);
        TeleSettings ts = TeleSettings.load(ctx);
        ts.autoScroll = true;
        ts.save(ctx);

        // Pre-seed Voice Polish DSP preset so opening FX Rack shows all 4 cards cleanly
        DspChain.Config cfg = new DspChain.Config();
        cfg.applyPreset(DspChain.Preset.VOICE_POLISH);
        cfg.save(ctx);

        return heroFile;
    }

    private static File writeStubFile(File dir, String name) throws IOException {
        File f = new File(dir, name);
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(new byte[256]);
        }
        return f;
    }

    private static void writeSpeechCadenceWav(File f, float seconds) throws IOException {
        int sr = RecordingEngine.SAMPLE_RATE;
        int totalFrames = Math.round(sr * seconds);
        float[] samples = new float[totalFrames];
        for (int i = 0; i < totalFrames; i++) {
            float t = i / (float) sr;
            float phrase = (float) (0.5 + 0.5 * Math.sin(2.0 * Math.PI * 0.42 * t));
            float pauseMask = (t % 3.4f > 2.85f) ? 0.04f : 1.0f;
            float syllable = (float) Math.pow(
                    Math.abs(Math.sin(2.0 * Math.PI * 3.1 * t + 0.7 * Math.sin(2.0 * Math.PI * 0.7 * t))), 0.65);
            float env = 0.03f + 0.82f * pauseMask * (0.25f + 0.75f * phrase) * syllable;
            float carrier = (float) (0.55 * Math.sin(2.0 * Math.PI * 185.0 * t)
                    + 0.30 * Math.sin(2.0 * Math.PI * 370.0 * t)
                    + 0.15 * Math.sin(2.0 * Math.PI * 620.0 * t));
            samples[i] = Math.max(-0.92f, Math.min(0.92f, env * carrier));
        }
        try (FileOutputStream fos = new FileOutputStream(f)) {
            fos.write(Dsp.wavFloatHeader(1, sr, (long) totalFrames * 4L));
            byte[] buf = new byte[4096 * 4];
            java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(buf)
                    .order(java.nio.ByteOrder.LITTLE_ENDIAN);
            int idx = 0;
            while (idx < totalFrames) {
                int chunk = Math.min(4096, totalFrames - idx);
                bb.clear();
                for (int k = 0; k < chunk; k++) {
                    bb.putFloat(samples[idx + k]);
                }
                fos.write(buf, 0, chunk * 4);
                idx += chunk;
            }
        }
    }

    private ActivityScenario<MainActivity> launchMain() {
        Intent i = new Intent(ctx, MainActivity.class);
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TASK);
        return ActivityScenario.launch(i);
    }

    private void openHeroInStudio(ActivityScenario<MainActivity> sc, File heroFile) throws Exception {
        RecordingEngine.get().attachExisting(ctx, heroFile, HERO_TITLE, 1, RecordingEngine.payloadBytesOf(heroFile));
        sc.onActivity(a -> a.openStudioWithEdit(heroFile, HERO_ID, HERO_TITLE));
    }

    private void awaitLibraryReady(ActivityScenario<MainActivity> sc) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            AtomicBoolean ready = new AtomicBoolean(false);
            sc.onActivity(a -> {
                if (TakesRepository.isReady() && a.findViewById(R.id.takesList) != null) {
                    ready.set(true);
                }
            });
            if (ready.get()) return;
            sleep(150);
        }
        throw new AssertionError("Library did not become ready in time");
    }

    private StudioFragment awaitStudio(ActivityScenario<MainActivity> sc) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            AtomicReference<StudioFragment> ref = new AtomicReference<>();
            sc.onActivity(a -> {
                Fragment f = a.getSupportFragmentManager().findFragmentByTag("STU");
                if (f instanceof StudioFragment && f.getView() != null) {
                    ref.set((StudioFragment) f);
                }
            });
            if (ref.get() != null) return ref.get();
            sleep(150);
        }
        throw new AssertionError("StudioFragment did not attach in time");
    }

    private void awaitWaveformLoaded(ActivityScenario<MainActivity> sc, StudioFragment sf)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 8000L;
        while (System.currentTimeMillis() < deadline) {
            AtomicBoolean loaded = new AtomicBoolean(false);
            sc.onActivity(a -> {
                WaveformView wf = sf.requireView().findViewById(R.id.waveform);
                if (wf != null && wf.historyCount() > 1) {
                    loaded.set(true);
                }
            });
            if (loaded.get()) return;
            sleep(150);
        }
        throw new AssertionError("WaveformView did not finish loading peaks");
    }

    private void awaitFxOpen(ActivityScenario<MainActivity> sc, StudioFragment sf)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000L;
        while (System.currentTimeMillis() < deadline) {
            AtomicBoolean open = new AtomicBoolean(false);
            sc.onActivity(a -> open.set(sf.isFxPanelOpen()));
            if (open.get()) return;
            sleep(150);
        }
        throw new AssertionError("FX panel did not open in time");
    }

    private void shoot(String filename) {
        File dest = new File(outDir, filename);
        assertTrue("takeScreenshot failed for " + filename, device.takeScreenshot(dest));
        assertTrue("Screenshot file empty: " + filename, dest.length() > 10_000L);
    }

    private static void sleep(long ms) throws InterruptedException {
        Thread.sleep(ms);
    }
}
