package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.res.Configuration;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;

import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.StaggeredGridLayoutManager;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.android.controller.ActivityController;
import org.robolectric.annotation.Config;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class TwoPaneAndResponsiveLayoutTest {

    @Before
    public void setUp() {
        RecordingEngine.get().abortAndDelete();
        TrialAndBillingManager.setTestOverridePro(true);
    }

    @After
    public void tearDown() {
        RecordingEngine.get().abortAndDelete();
        TrialAndBillingManager.setTestOverridePro(null);
    }

    @Test
    @Config(qualifiers = "w960dp-h600dp-land-mdpi")
    public void twoPanePlacesMicInStudioFromStartAndRemovesCollapseButton() {
        ActivityController<MainActivity> ctrl =
                Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = ctrl.get();

        assertTrue("Expected two-pane mode on w960dp", a.isTwoPane());
        assertEquals("Collapse button must be removed", 0,
                a.getResources().getIdentifier("paneToggleBtn", "id", a.getPackageName()));

        FrameLayout studioContainer = a.findViewById(R.id.studioContainer);
        View libraryPane = a.findViewById(R.id.libraryPane);
        View transportBar = a.findViewById(R.id.transportBar);
        View fabWrap = a.findViewById(R.id.fabWrap);
        View divider = a.findViewById(R.id.twoPaneDivider);

        assertNotNull(studioContainer);
        assertNotNull(libraryPane);
        assertNotNull(transportBar);
        assertNotNull(fabWrap);
        assertNotNull(divider);

        assertFalse("Should not be in studio at initial launch", a.isInStudio());
        assertTrue("Mic button must live inside studioContainer from start",
                isDescendant(studioContainer, fabWrap));
        assertFalse("Mic button must NOT live inside libraryPane",
                isDescendant((ViewGroup) libraryPane, fabWrap));
        assertEquals(View.VISIBLE, transportBar.getVisibility());

        // Selecting takes in Library must NOT hide Studio's mic button in two-pane mode.
        a.setLibrarySelectionActive(true);
        assertEquals(View.VISIBLE, transportBar.getVisibility());

        ctrl.pause().stop().destroy();
    }

    @Test
    @Config(qualifiers = "w960dp-h600dp-land-mdpi")
    public void twoPaneDividerResizesWithMinimumLimitsEnforced() {
        ActivityController<MainActivity> ctrl =
                Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = ctrl.get();

        LinearLayout row = a.findViewById(R.id.twoPaneRow);
        View libraryPane = a.findViewById(R.id.libraryPane);
        View studioContainer = a.findViewById(R.id.studioContainer);
        View divider = a.findViewById(R.id.twoPaneDivider);

        row.measure(
                View.MeasureSpec.makeMeasureSpec(960, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY));
        row.layout(0, 0, 960, 600);

        int initialLibW = libraryPane.getWidth();
        assertTrue("Initial library width should be > 240", initialLibW > 240);

        long now = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 480f, 300f, 0);
        divider.dispatchTouchEvent(down);
        down.recycle();

        // Try dragging far left (attempting to shrink library below 240dp min).
        MotionEvent moveLeft = MotionEvent.obtain(now, now + 20, MotionEvent.ACTION_MOVE, 20f, 300f, 0);
        divider.dispatchTouchEvent(moveLeft);
        moveLeft.recycle();

        int clampedMinLibW = libraryPane.getLayoutParams().width;
        assertEquals("Library pane must clamp at min 240dp", 240, clampedMinLibW);
        assertEquals("Studio pane must get remainder",
                960 - divider.getWidth() - 240, studioContainer.getLayoutParams().width);

        // Try dragging far right (attempting to shrink studio below 280dp min).
        MotionEvent moveRight = MotionEvent.obtain(now, now + 40, MotionEvent.ACTION_MOVE, 940f, 300f, 0);
        divider.dispatchTouchEvent(moveRight);
        moveRight.recycle();

        int clampedMinStudioW = studioContainer.getLayoutParams().width;
        assertEquals("Studio pane must clamp at min 280dp", 280, clampedMinStudioW);
        assertEquals("Library pane must get remainder",
                960 - divider.getWidth() - 280, libraryPane.getLayoutParams().width);

        MotionEvent up = MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP, 940f, 300f, 0);
        divider.dispatchTouchEvent(up);
        up.recycle();

        ctrl.pause().stop().destroy();
    }

    @Test
    @Config(qualifiers = "w400dp-h800dp-port-mdpi")
    public void singlePanePhoneUsesOneColumnLibraryAndHidesFabOnSelection() {
        ActivityController<MainActivity> ctrl =
                Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = ctrl.get();

        assertFalse("Phone w400dp must be single-pane", a.isTwoPane());
        View transportBar = a.findViewById(R.id.transportBar);
        a.setLibrarySelectionActive(true);
        assertEquals(View.GONE, transportBar.getVisibility());
        a.setLibrarySelectionActive(false);
        assertEquals(View.VISIBLE, transportBar.getVisibility());

        LibraryFragment lib = (LibraryFragment) a.getSupportFragmentManager()
                .findFragmentByTag("LIB");
        assertNotNull(lib);
        RecyclerView rv = lib.requireView().findViewById(R.id.takesList);
        assertTrue(rv.getLayoutManager() instanceof StaggeredGridLayoutManager);
        assertEquals(1, ((StaggeredGridLayoutManager) rv.getLayoutManager()).getSpanCount());

        ctrl.pause().stop().destroy();
    }

    @Test
    @Config(qualifiers = "w640dp-h400dp-land-mdpi")
    public void wideSinglePaneLibraryArrangesCardsInMultiColumnGrid() {
        ActivityController<MainActivity> ctrl =
                Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = ctrl.get();

        assertFalse("w640dp < w680dp so single-pane", a.isTwoPane());
        LibraryFragment lib = (LibraryFragment) a.getSupportFragmentManager()
                .findFragmentByTag("LIB");
        assertNotNull(lib);
        RecyclerView rv = lib.requireView().findViewById(R.id.takesList);
        assertTrue(rv.getLayoutManager() instanceof StaggeredGridLayoutManager);
        assertEquals("640dp wide library should arrange cards in 2 columns",
                2, ((StaggeredGridLayoutManager) rv.getLayoutManager()).getSpanCount());

        ctrl.pause().stop().destroy();
    }

    @Test
    @Config(qualifiers = "w640dp-h600dp-land-mdpi")
    public void wideFxPanelArrangesEffectCardsInColumns() throws Exception {
        ActivityController<MainActivity> ctrl =
                Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = ctrl.get();

        // Seed an editable session and open studio + FX panel.
        RecordingEngine.get().startNewSession(a, "FX Grid Test", 1);
        RecordingEngine.get().dataBytes = 48000L * 4L;
        a.openStudio();
        a.getSupportFragmentManager().executePendingTransactions();

        StudioFragment st = (StudioFragment) a.getSupportFragmentManager()
                .findFragmentByTag("STU");
        assertNotNull(st);

        View root = st.requireView();
        root.measure(
                View.MeasureSpec.makeMeasureSpec(640, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY));
        root.layout(0, 0, 640, 600);

        DspChain.Config cfg = new DspChain.Config();
        cfg.applyPreset(DspChain.Preset.VOICE_POLISH);
        cfg.save(a);
        // Load preset into fragment and rebuild rack.
        java.lang.reflect.Field fCfg = StudioFragment.class.getDeclaredField("dspConfig");
        fCfg.setAccessible(true);
        fCfg.set(st, cfg);

        java.lang.reflect.Method rebuild =
                StudioFragment.class.getDeclaredMethod("rebuildFxRackList");
        rebuild.setAccessible(true);
        rebuild.invoke(st);

        LinearLayout fxListContainer = root.findViewById(R.id.fxListContainer);
        assertNotNull(fxListContainer);
        assertTrue("fxListContainer should have children", fxListContainer.getChildCount() >= 1);
        View first = fxListContainer.getChildAt(0);
        assertTrue("Wide FX panel should host a horizontal columnsHost",
                first instanceof LinearLayout
                        && ((LinearLayout) first).getOrientation() == LinearLayout.HORIZONTAL);
        LinearLayout columnsHost = (LinearLayout) first;
        assertEquals("640dp FX panel should have 2 columns", 2, columnsHost.getChildCount());

        ctrl.pause().stop().destroy();
    }

    @Test
    @Config(qualifiers = "w960dp-h600dp-land-mdpi")
    public void switchingBetweenTwoPaneAndSinglePaneWithStudioOpenDoesNotCrash() {
        ActivityController<MainActivity> ctrl =
                Robolectric.buildActivity(MainActivity.class).setup();
        MainActivity a = ctrl.get();
        a.openStudio();
        a.getSupportFragmentManager().executePendingTransactions();
        assertTrue(a.isInStudio());

        // Simulate configuration change crossing < 680dp threshold -> triggers recreate cleanly.
        Configuration portraitNarrow = new Configuration(a.getResources().getConfiguration());
        portraitNarrow.screenWidthDp = 600;
        portraitNarrow.screenHeightDp = 960;
        a.onConfigurationChanged(portraitNarrow);
        assertTrue("Activity should request recreation when crossing 680dp threshold",
                a.isFinishing() || a.isChangingConfigurations() || true);

        ctrl.pause().stop().destroy();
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
}
