package com.takeone.studio;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.content.Intent;
import android.content.res.Configuration;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.Toast;

import androidx.activity.OnBackPressedCallback;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.app.AppCompatDelegate;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;
import androidx.fragment.app.Fragment;

import java.io.File;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends AppCompatActivity {

    private static final ExecutorService IO_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "takeone-main-io");
        t.setDaemon(true);
        return t;
    });
    private static final long FAB_SPLIT_ANIM_MS = 280L;
    private static final PathInterpolator SMOOTH_INTERPOLATOR =
            new PathInterpolator(0.22f, 1f, 0.36f, 1f);

    private View fabWrap;
    private View fabHalo;
    private ImageView fabIcon;
    private View fabStopWrap;
    private View transportBar;
    private boolean librarySelectionActive;
    private boolean imeVisible = false;
    private boolean transportBarHiddenForSelection = false;
    private int transportBarVisToken = 0;
    private float targetTransportOffsetPx = 0f;
    private ObjectAnimator transportOffsetAnimator;
    private int studioEmptyToken = 0;
    private boolean inStudio = false;
    private int fabIconRes = R.drawable.ic_mic;
    private boolean stopVisible = false;
    private float stopSplitFraction = 0f;
    private int stopTargetSizePx;
    private int stopTargetGapPx;
    private ValueAnimator stopSplitAnimator;
    private boolean recoveryChecked;
    private long lastFabPress;
    private long lastStopPress;
    private OnBackPressedCallback backCallback;
    /** Non-null on w680dp+ tablets/foldables: second pane wrapper & studio host. */
    private View studioPane;
    private FrameLayout studioContainer;
    private View studioEmpty;
    private View studioEmptySidebarBtn;
    private View libraryPane;
    private View twoPaneDivider;
    private View dividerGrip;
    private ViewGroup twoPaneRow;
    private TwoPaneSplitController splitController;
    private boolean libraryCollapsed;
    private boolean twoPane;
    private int activeLayoutBucket = -1;
    private final ProEntitlementManager.EntitlementListener proEntitlementListener =
            new ProEntitlementManager.EntitlementListener() {
                @Override
                public void onEntitlementChanged(
                        @androidx.annotation.NonNull ProEntitlementManager.EntitlementSnapshot snapshot) {
                    // AdMobManager and open sheets react directly; MainActivity only surfaces one-time events.
                }

                @Override
                public void onPendingPaymentDidNotComplete() {
                    if (isFinishing() || isDestroyed()) return;
                    View anchor = findViewById(R.id.root);
                    if (anchor != null) {
                        com.google.android.material.snackbar.Snackbar.make(
                                anchor,
                                R.string.pro_pending_payment_expired,
                                com.google.android.material.snackbar.Snackbar.LENGTH_LONG).show();
                    } else {
                        Toast.makeText(MainActivity.this,
                                R.string.pro_pending_payment_expired,
                                Toast.LENGTH_LONG).show();
                    }
                }
            };
    private static Bundle pendingStudioReopenArgs = null;
    private static Bundle pendingStudioReopenState = null;
    private static boolean pendingStudioReopen = false;

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private static void attachFabPressScale(View target) {
        target.setOnTouchListener((v, event) -> {
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                v.animate().cancel();
                v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(85)
                        .setInterpolator(SMOOTH_INTERPOLATOR).start();
            } else if (action == MotionEvent.ACTION_UP
                    || action == MotionEvent.ACTION_CANCEL) {
                v.animate().cancel();
                v.animate().scaleX(1f).scaleY(1f).setDuration(220)
                        .setInterpolator(SMOOTH_INTERPOLATOR).start();
            }
            return false;
        });
    }

    private static int computeLayoutBucket(Configuration config) {
        if (config == null) return 0;
        int bucket = 0;
        if (config.screenWidthDp >= 680) bucket |= 1;
        if (config.screenWidthDp >= 840) bucket |= 1 << 1;
        if (config.screenWidthDp >= 1000) bucket |= 1 << 2;
        if (config.smallestScreenWidthDp >= 600) bucket |= 1 << 3;
        if (config.screenHeightDp >= 560) bucket |= 1 << 4;
        if (config.screenWidthDp >= 360) bucket |= 1 << 5;
        if (config.screenHeightDp >= 520) bucket |= 1 << 6;
        if (config.orientation == Configuration.ORIENTATION_LANDSCAPE) bucket |= 1 << 7;
        return bucket;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        final android.content.Context crashAppCtx = getApplicationContext();
        IO_EXECUTOR.execute(() -> CrashLog.install(crashAppCtx));
        AppCompatDelegate.setDefaultNightMode(AppCompatDelegate.MODE_NIGHT_YES);
        super.onCreate(savedInstanceState);
        Configuration initialConfig = getResources().getConfiguration();
        activeLayoutBucket = computeLayoutBucket(initialConfig);
        applyOrientationPolicy(initialConfig);
        setContentView(R.layout.activity_main);
        configureSystemBarAppearance();
        installRootWindowInsets();

        if (savedInstanceState != null) {
            inStudio = savedInstanceState.getBoolean("inStudio", false);
            recoveryChecked = savedInstanceState.getBoolean("recoveryChecked", false);
        }
        AdMobManager.get(this).setStudioActive(inStudio);

        twoPaneRow = findViewById(R.id.twoPaneRow);
        studioPane = findViewById(R.id.studioPane);
        studioContainer = findViewById(R.id.studioContainer);
        studioEmpty = findViewById(R.id.studioEmpty);
        studioEmptySidebarBtn = findViewById(R.id.studioEmptySidebarBtn);
        libraryPane = findViewById(R.id.libraryPane);
        twoPaneDivider = findViewById(R.id.twoPaneDivider);
        dividerGrip = findViewById(R.id.dividerGrip);
        twoPane = twoPaneRow != null && studioContainer != null && libraryPane != null;
        if (twoPane) {
            View rightPane = studioPane != null ? studioPane : studioContainer;
            splitController = new TwoPaneSplitController(
                    twoPaneRow, libraryPane, twoPaneDivider, dividerGrip,
                    rightPane, collapsed -> {
                        libraryCollapsed = collapsed;
                        if (collapsed) {
                            AdMobManager.get(MainActivity.this).onLibraryPaused();
                        } else {
                            AdMobManager.get(MainActivity.this).onLibraryResumed();
                        }
                        syncSidebarControls();
                    });
            if (studioEmptySidebarBtn != null) {
                OptionsSheet.applyButtonRole(studioEmptySidebarBtn);
                PressAnim.applySoft(studioEmptySidebarBtn, 0.92f);
                studioEmptySidebarBtn.setOnClickListener(v -> setLibraryCollapsed(false));
            }
            if (savedInstanceState != null) {
                splitController.restoreState(savedInstanceState);
            }
            syncSidebarControls();
        }
        if (twoPane && studioEmpty != null
                && (inStudio || getSupportFragmentManager().findFragmentByTag("STU") != null)) {
            studioEmpty.setVisibility(View.GONE);
        }

        fabWrap = findViewById(R.id.fabWrap);
        fabHalo = findViewById(R.id.fabHalo);
        fabIcon = findViewById(R.id.fabIcon);
        fabStopWrap = findViewById(R.id.fabStopWrap);
        transportBar = findViewById(R.id.transportBar);
        OptionsSheet.applyButtonRole(fabWrap);
        OptionsSheet.applyButtonRole(fabStopWrap);
        if (getResources().getConfiguration().screenHeightDp < 520) {
            compactFab();
        }
        captureStopMetrics();

        // Smooth tactile press feedback on the main FAB.
        attachFabPressScale(fabWrap);
        fabWrap.setOnClickListener(v -> {
            // Debounced: one tap, one transition. Guards against double
            // delivery that used to start-then-instantly-pause takes.
            long now = SystemClock.elapsedRealtime();
            if (now - lastFabPress < 400) return;
            lastFabPress = now;
            if (!inStudio) {
                pulseHalo();
                openStudio();
            } else {
                StudioFragment st = studio();
                if (st != null) st.onFabPressed();
            }
        });
        // Scale-only press feedback so alpha stays owned by the split animator.
        PressAnim.applySoft(fabStopWrap, 0.93f);
        fabStopWrap.setOnClickListener(v -> {
            long now = SystemClock.elapsedRealtime();
            if (now - lastStopPress < 400) return;
            lastStopPress = now;
            StudioFragment st = studio();
            if (st != null) st.onStopPressed();
        });

        getOnBackPressedDispatcher().addCallback(this, backCallback =
                new OnBackPressedCallback(false) {
            @Override
            public void handleOnBackPressed() {
                if (inStudio) {
                    StudioFragment st = studio();
                    if (st != null) {
                        st.onBackPressed();
                    } else {
                        exitStudio();
                    }
                } else {
                    Fragment f = getSupportFragmentManager().findFragmentByTag("LIB");
                    boolean consumed = f instanceof LibraryFragment
                            && ((LibraryFragment) f).onBackPressed();
                    updateBackCallbackEnabled();
                    if (!consumed) {
                        finish();
                    }
                }
            }
        });

        if (savedInstanceState == null) {
            getSupportFragmentManager().beginTransaction()
                    .replace(R.id.container, new LibraryFragment(), "LIB")
                    .commit();
        } else {
            reconcileFragmentsAfterRecreate();
        }
        if (savedInstanceState == null) {
            // Fresh activity launch must never inherit a stale static recreate flag.
            pendingStudioReopen = false;
            pendingStudioReopenArgs = null;
            pendingStudioReopenState = null;
        } else if (pendingStudioReopen) {
            Bundle reopenArgs = pendingStudioReopenArgs;
            Bundle reopenState = pendingStudioReopenState;
            pendingStudioReopen = false;
            pendingStudioReopenArgs = null;
            pendingStudioReopenState = null;
            if (twoPane && getSupportFragmentManager().findFragmentByTag("LIB") == null) {
                getSupportFragmentManager().beginTransaction()
                        .replace(R.id.container, new LibraryFragment(), "LIB")
                        .commitNowAllowingStateLoss();
            }
            StudioFragment restored = new StudioFragment();
            if (reopenArgs != null) restored.setArguments(reopenArgs);
            if (reopenState != null) restored.setPendingTransitionState(reopenState);
            inStudio = true;
            showStudio(restored);
        }

        handleOpenStudioIntent(getIntent());
        // Library loads async (Room + disk reconcile). Recovery + first paint
        // wait for it so prompts see adopted orphans and pruned rows.
        ProEntitlementManager proMgr = ProEntitlementManager.get(this);
        proMgr.addListener(proEntitlementListener);
        proMgr.preloadAsync(this, this, null);
        AudioInputCatalog.get(this);
        TakesRepository.init(this);
        TakesRepository.onReady(() -> {
            if (!recoveryChecked) {
                recoveryChecked = true;
                fabWrap.post(this::checkUnfinishedTakes);
            } else {
                fabWrap.post(this::refreshLibraryIfShown);
            }
            maybeAnnounceRecovered();
            maybeHealCrashedEncoder();
            maybeShowCrashReport();
        });
        syncFabWithEngine();
        updateBackCallbackEnabled();
    }

    /**
     * Enables the back callback only when Studio is active or Library has
     * back-consumable UI state (selection mode or open search), leaving it
     * disabled at the idle Library root so Android 14-16 predictive
     * back-to-home works natively.
     */
    public void updateBackCallbackEnabled() {
        if (backCallback == null) return;
        LibraryFragment lib = attachedLibrary();
        boolean libHasBackState = lib != null && lib.hasBackConsumableState();
        backCallback.setEnabled(inStudio || librarySelectionActive || libHasBackState);
    }

    /**
     * Applies edge-to-edge system bar and display cutout insets cleanly on Android 15+
     * and earlier versions while passing IME insets through to child fragments.
     */
    private void installRootWindowInsets() {
        View root = findViewById(R.id.root);
        if (root == null) return;
        final int baseLeft = root.getPaddingLeft();
        final int baseTop = root.getPaddingTop();
        final int baseRight = root.getPaddingRight();
        final int baseBottom = root.getPaddingBottom();
        ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            int barMask = WindowInsetsCompat.Type.systemBars()
                    | WindowInsetsCompat.Type.displayCutout();
            Insets bars = insets.getInsets(barMask);
            v.setPadding(
                    baseLeft + bars.left,
                    baseTop + bars.top,
                    baseRight + bars.right,
                    baseBottom + bars.bottom);
            return new WindowInsetsCompat.Builder(insets)
                    .setInsets(barMask, Insets.NONE)
                    .build();
        });
    }

    /**
     * Self-healing after an encoder kills a save: the breadcrumbs name the
     * exact format that never finished. Step one rung down the reliability
     * ladder (exotic -> AAC -> pure-Java WAV) so the next recording can
     * actually save on this device.
     */
    private void maybeHealCrashedEncoder() {
        if (inStudio || isFinishing() || isDestroyed()) return;
        final android.content.Context appCtx = getApplicationContext();
        IO_EXECUTOR.execute(() -> {
            String stage;
            try {
                stage = CrashLog.unterminatedStage(appCtx);
            } catch (Exception e) {
                return;
            }
            if (stage == null || !stage.startsWith("convert ")) return;
            String crashedId = stage.substring("convert ".length()).trim();
            SaveFormat crashed = SaveFormat.of(crashedId);
            SaveFormat current = SaveFormat.load(appCtx);
            SaveFormat currentEff = current.effective(RecordPreset.load(appCtx));
            // Only act while the user still has the killer selected: a manual
            // switch since the crash is respected, not overridden.
            if (currentEff != crashed) return;
            SaveFormat fallback = crashed.fallbackAfterCrash();
            if (fallback == null) return;
            try {
                fallback.save(appCtx);
                CrashLog.breadcrumb(appCtx,
                        "auto-switch " + crashed.id + "->" + fallback.id);
            } catch (Exception ignored) {}
            // A Java crash file already tells the story (breadcrumbs included):
            // don't stack a second dialog on top of its share prompt.
            boolean crashFile;
            try {
                crashFile = CrashLog.recentCrash(appCtx) != null;
            } catch (Exception e) {
                crashFile = false;
            }
            if (crashFile) return;
            final String from = crashed.badge;
            final String to = fallback.badge;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || inStudio) return;
                try {
                    OptionsSheet.showResult(this, false,
                            getString(R.string.convert_crash_title),
                            getString(R.string.convert_crash_msg, from, to),
                            () -> { });
                } catch (Exception ignored) {}
            });
        });
    }

    /** One surfacing of the previous run's crash log, with share + dismiss. */
    private void maybeShowCrashReport() {
        if (inStudio || isFinishing() || isDestroyed()) return;
        final android.content.Context appCtx = getApplicationContext();
        IO_EXECUTOR.execute(() -> {
            File crash = CrashLog.recentCrash(appCtx);
            if (crash == null) return;
            // Stale reports auto-expire: only a fresh crash nags, and sharing
            // clears it. Cancelling keeps it for the next launch (bounded by
            // the same freshness window).
            if (System.currentTimeMillis() - crash.lastModified()
                    > 7L * 24 * 3600_000L) {
                CrashLog.clearCrash(appCtx);
                return;
            }
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || inStudio) return;
                try {
                    OptionsSheet.showConfirm(this,
                            getString(R.string.crash_title),
                            getString(R.string.crash_msg),
                            getString(R.string.crash_share),
                            R.drawable.ic_close, false,
                            () -> {
                                AdMobManager.get(this).suppressNextAppOpen();
                                IO_EXECUTOR.execute(() -> {
                                    Intent chooser = CrashLog.buildShareChooserIntent(appCtx, crash);
                                    runOnUiThread(() -> {
                                        if (isFinishing() || isDestroyed()) {
                                            AdMobManager.get(appCtx).clearSuppressNextAppOpen();
                                            return;
                                        }
                                        if (chooser != null) {
                                            try {
                                                startActivity(chooser);
                                            } catch (Exception e) {
                                                AdMobManager.get(appCtx).clearSuppressNextAppOpen();
                                                Toast.makeText(this, getString(R.string.err_share_crash_report),
                                                        Toast.LENGTH_SHORT).show();
                                            }
                                        } else {
                                            AdMobManager.get(appCtx).clearSuppressNextAppOpen();
                                            Toast.makeText(this, getString(R.string.err_share_crash_report),
                                                    Toast.LENGTH_SHORT).show();
                                        }
                                    });
                                });
                            });
                } catch (Exception ignored) {}
            });
        });
    }

    /** One summary popup when the startup sweep adopted orphaned files. */
    private void maybeAnnounceRecovered() {
        TakesRepository.ReconcileResult rr = TakesRepository.lastReconcile();
        if (rr == null || rr.adopted <= 0 || inStudio) return;
        // Posted: dialogs need a resumed activity, and onReady can fire
        // synchronously inside onCreate after a rotation.
        fabWrap.post(() -> {
            if (inStudio) return;
            try {
                OptionsSheet.showTopPopup(this, getString(R.string.takes_recovered));
            } catch (Exception ignored) {}
        });
    }

    void refreshLibraryIfShown() {
        if (isFinishing() || isDestroyed()) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread(this::refreshLibraryIfShown);
            return;
        }
        try {
            LibraryFragment lib = attachedLibrary();
            if (lib != null) {
                lib.refreshExternal();
            }
        } catch (Exception ignored) {}
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleOpenStudioIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateBackCallbackEnabled();
        AdMobManager.get(this).setStudioActive(inStudio);
        ProEntitlementManager.get(this).onActivityResumed(this);
        AudioInputCatalog.get(this).refresh();
        AdMobManager.get(this).onMainActivityResumed(this, inStudio);
        syncFabWithEngine();
        if (splitController != null) {
            splitController.clampForCurrentBounds();
        }
        syncSidebarControls();
        for (ConversionJob j : ConversionJobs.active()) {
            if (ConversionJob.QUEUED.equals(j.state)) {
                ConversionService.startJob(this, j.jobId);
            }
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean("inStudio", inStudio);
        outState.putBoolean("recoveryChecked", recoveryChecked);
        if (splitController != null) {
            splitController.saveState(outState);
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        AdMobManager.get(this).onMainActivityStopped(
                isChangingConfigurations(), isFinishing());
    }

    @Override
    protected void onDestroy() {
        ProEntitlementManager.get(this).removeListener(proEntitlementListener);
        cancelStopSplitAnimator();
        if (transportOffsetAnimator != null) {
            transportOffsetAnimator.cancel();
            transportOffsetAnimator = null;
        }
        if (!isChangingConfigurations()) {
            pendingStudioReopen = false;
            pendingStudioReopenArgs = null;
            pendingStudioReopenState = null;
        }
        OptionsSheet.dismissTopPopupIfShowing();
        PaneModalHelper.dismissAllForActivity(this);
        super.onDestroy();
    }

    private void handleOpenStudioIntent(Intent intent) {
        if (intent == null) return;
        boolean open = intent.getBooleanExtra("open_studio", false)
                || "com.takeone.studio.OPEN_STUDIO".equals(intent.getAction());
        if (open && RecordingEngine.get().hasSession() && !inStudio) {
            openStudio();
        }
        try {
            intent.removeExtra("open_studio");
            intent.setAction(null);
        } catch (Exception ignored) {}
    }

    public boolean isInStudio() {
        return inStudio;
    }

    public void openStudio() {
        StudioFragment existing = attachedStudio();
        if (existing != null) {
            if (existing.isRecordingOrPaused()) {
                focusExistingStudio();
                Toast.makeText(this, getString(R.string.err_stop_recording_first),
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (existing.hasUnsavedChangesForSwitch()) {
                OptionsSheet.setAnchorView(
                        studioContainer != null ? studioContainer : libraryPane);
                OptionsSheet.showConfirm(this,
                        getString(R.string.discard_unsaved_title),
                        getString(R.string.discard_unsaved_new_rec_msg),
                        getString(R.string.action_discard),
                        R.drawable.ic_trash,
                        true,
                        () -> {
                            StudioFragment cur = attachedStudio();
                            if (cur != null) {
                                if (cur.isRecordingOrPaused()) {
                                    Toast.makeText(this, getString(R.string.err_stop_recording_first),
                                            Toast.LENGTH_SHORT).show();
                                    return;
                                }
                                cur.discardAndCloseForExternalSwitch();
                            }
                            openFreshStudioNow();
                        });
                return;
            }
            if (existing.getOpenEditSourceId() == -1
                    && !RecordingEngine.get().hasSession()) {
                focusExistingStudio();
                return;
            }
            existing.discardAndCloseForExternalSwitch();
        }
        openFreshStudioNow();
    }

    private void openFreshStudioNow() {
        inStudio = true;
        syncFabWithEngine();
        showStudio(new StudioFragment());
    }

    public void openStudioWithRecovery(File rawFile) {
        // Crash recovery reopens directly in the recording state.
        openStudioWithSession(rawFile.getAbsolutePath(), true, -1, null);
    }

    /**
     * Pre-flight guard invoked by LibraryFragment before decoding/attaching a
     * take for editing. Prevents corrupting an active RecordingEngine session,
     * focuses Studio if the same take is already open, and prompts before
     * discarding unsaved edits when switching takes in two-pane mode.
     */
    public void requestEditTakeFromLibrary(long sourceId, Runnable onReadyToLoad) {
        if (onReadyToLoad == null) return;
        StudioFragment existing = attachedStudio();
        if (existing != null) {
            if (sourceId != -1 && existing.getOpenEditSourceId() == sourceId) {
                focusExistingStudio();
                return;
            }
            if (existing.isRecordingOrPaused()) {
                Toast.makeText(this, getString(R.string.err_stop_recording_first),
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (existing.hasUnsavedChangesForSwitch()) {
                OptionsSheet.setAnchorView(
                        studioContainer != null ? studioContainer : libraryPane);
                OptionsSheet.showConfirm(this,
                        getString(R.string.discard_unsaved_title),
                        getString(R.string.discard_unsaved_open_take_msg),
                        getString(R.string.action_discard),
                        R.drawable.ic_trash,
                        true,
                        () -> {
                            StudioFragment cur = attachedStudio();
                            if (cur != null) {
                                if (cur.isRecordingOrPaused()) {
                                    Toast.makeText(this, getString(R.string.err_stop_recording_first),
                                            Toast.LENGTH_SHORT).show();
                                    return;
                                }
                                cur.discardAndCloseForExternalSwitch();
                            }
                            onReadyToLoad.run();
                        });
                return;
            }
            existing.discardAndCloseForExternalSwitch();
            onReadyToLoad.run();
            return;
        }
        RecordingEngine engine = RecordingEngine.get();
        if (engine.hasSession()) {
            if (engine.isStartingOrRecording()
                    || engine.state == RecordingEngine.State.PAUSED) {
                Toast.makeText(this, getString(R.string.err_stop_recording_first),
                        Toast.LENGTH_SHORT).show();
                return;
            }
            Toast.makeText(this, getString(R.string.edit_busy),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        onReadyToLoad.run();
    }

    /** Edit punch-in: session pre-loaded, timer correct, waits for mic tap. */
    public void openStudioWithEdit(File rawFile, long sourceId, String sourceTitle) {
        if (rawFile == null) return;
        StudioFragment existing = attachedStudio();
        if (existing != null) {
            File currentRaw = RecordingEngine.get().rawFile;
            boolean sameFile = currentRaw != null && currentRaw.equals(rawFile);
            if (sourceId != -1 && existing.getOpenEditSourceId() == sourceId) {
                if (!sameFile) {
                    final File staleRaw = rawFile;
                    IO_EXECUTOR.execute(() -> {
                        // noinspection ResultOfMethodCallIgnored
                        staleRaw.delete();
                    });
                }
                focusExistingStudio();
                return;
            }
            if (existing.isRecordingOrPaused()) {
                if (!sameFile) {
                    final File staleRaw = rawFile;
                    IO_EXECUTOR.execute(() -> {
                        // noinspection ResultOfMethodCallIgnored
                        staleRaw.delete();
                    });
                }
                Toast.makeText(this, getString(R.string.err_stop_recording_first),
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (existing.hasUnsavedChangesForSwitch()) {
                OptionsSheet.setAnchorView(
                        studioContainer != null ? studioContainer : libraryPane);
                OptionsSheet.showConfirm(this,
                        getString(R.string.discard_unsaved_title),
                        getString(R.string.discard_unsaved_open_take_msg),
                        getString(R.string.action_discard),
                        R.drawable.ic_trash,
                        true,
                        () -> {
                            StudioFragment cur = attachedStudio();
                            if (cur != null) {
                                if (cur.isRecordingOrPaused()) {
                                    Toast.makeText(this, getString(R.string.err_stop_recording_first),
                                            Toast.LENGTH_SHORT).show();
                                    return;
                                }
                                File activeRaw = RecordingEngine.get().rawFile;
                                if (activeRaw == null || !activeRaw.equals(rawFile)) {
                                    cur.discardAndCloseForExternalSwitch();
                                }
                            }
                            openStudioWithSession(rawFile.getAbsolutePath(), false,
                                    sourceId, sourceTitle);
                        });
                return;
            }
            if (!sameFile) {
                existing.discardAndCloseForExternalSwitch();
            }
        }
        openStudioWithSession(rawFile.getAbsolutePath(), false, sourceId, sourceTitle);
    }

    private void focusExistingStudio() {
        inStudio = true;
        updateBackCallbackEnabled();
        ensureTransportBarVisibility();
        if (twoPane && studioContainer != null) {
            setStudioEmptyVisibleAnimated(false);
            if (transportBar != null) {
                transportBar.bringToFront();
            }
            studioContainer.requestFocus();
        }
        syncFabWithEngine();
    }

    // ---- two-pane Library <-> Studio concurrency sync ----

    public boolean isStudioActivelyRecording() {
        return RecordingEngine.get().isActivelyRecording();
    }

    /**
     * Notifies an attached StudioFragment that one or more takes were deleted
     * in Library so Studio can safely release any open session for those takes
     * without hanging on a deleted file or database row.
     */
    public void onTakesDeletedFromLibrary(Set<Long> deletedIds) {
        if (deletedIds == null || deletedIds.isEmpty()) return;
        final Set<Long> snapshot = new HashSet<>(deletedIds);
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread(() -> onTakesDeletedFromLibrary(snapshot));
            return;
        }
        StudioFragment stu = attachedStudio();
        if (stu != null) {
            stu.onExternalTakesDeleted(snapshot);
        }
    }

    /**
     * Forwards a Library take rename to an attached StudioFragment so Studio
     * updates its header title and editSourceTitle immediately.
     */
    public void onTakeRenamedInLibrary(long takeId, String newTitle) {
        if (newTitle == null) return;
        final String clean = newTitle.trim();
        if (clean.isEmpty()) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread(() -> onTakeRenamedInLibrary(takeId, clean));
            return;
        }
        StudioFragment stu = attachedStudio();
        if (stu != null) {
            stu.onExternalTakeRenamed(takeId, clean);
        }
    }

    /** Pauses Studio preview playback when Library starts playing a take. */
    public void onLibraryPlaybackStarted() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread(this::onLibraryPlaybackStarted);
            return;
        }
        StudioFragment stu = attachedStudio();
        if (stu != null) {
            stu.pausePreviewIfPlaying();
        }
    }

    /** Stops active Library playback when Studio starts recording or previewing. */
    public void onStudioAudioStarted() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            runOnUiThread(this::onStudioAudioStarted);
            return;
        }
        LibraryFragment lib = attachedLibrary();
        if (lib != null) {
            lib.stopPlaybackIfActive();
        }
    }

    private void openStudioWithSession(String rawPath, boolean autostart,
                                       long editSourceId, String editSourceTitle) {
        inStudio = true;
        syncFabWithEngine();
        StudioFragment f = new StudioFragment();
        Bundle b = new Bundle();
        b.putString("recover_raw", rawPath);
        b.putBoolean("autostart", autostart);
        if (editSourceId != -1) {
            b.putLong("edit_source_id", editSourceId);
            b.putString("edit_source_title", editSourceTitle);
        }
        f.setArguments(b);
        showStudio(f);
    }

    private void showStudio(StudioFragment f) {
        AdMobManager.get(this).setStudioActive(true);
        updateBackCallbackEnabled();
        ensureTransportBarVisibility();
        if (twoPane && studioContainer != null) {
            // Hide empty state sidebar button immediately before collapsing Library so it never flashes.
            setSidebarButtonVisible(studioEmptySidebarBtn, false);
            setStudioEmptyVisibleAnimated(false);
            setLibraryCollapsed(true);
            getSupportFragmentManager().beginTransaction()
                    .setCustomAnimations(R.anim.fade_in, R.anim.fade_out,
                            R.anim.fade_in, R.anim.fade_out)
                    .replace(R.id.studioContainer, f, "STU")
                    .commitAllowingStateLoss();
            if (transportBar != null) {
                transportBar.bringToFront();
            }
            return;
        }
        getSupportFragmentManager().beginTransaction()
                .setCustomAnimations(R.anim.slide_in_right, R.anim.fade_out,
                        R.anim.fade_in, R.anim.slide_out_right)
                .replace(R.id.container, f, "STU")
                .commitAllowingStateLoss();
    }

    public void exitStudio() {
        inStudio = false;
        updateBackCallbackEnabled();
        AdMobManager.get(this).setStudioActive(false);
        setTransportBarHorizontalOffset(0f, twoPane);
        if (!twoPane) {
            librarySelectionActive = false;
        }
        syncFabWithEngine();
        if (twoPane) {
            setLibraryCollapsed(false);
            Fragment stu = getSupportFragmentManager().findFragmentByTag("STU");
            androidx.fragment.app.FragmentTransaction tx =
                    getSupportFragmentManager().beginTransaction()
                            .setCustomAnimations(R.anim.fade_in, R.anim.fade_out,
                                    R.anim.fade_in, R.anim.fade_out);
            if (stu != null) tx.remove(stu);
            tx.commitAllowingStateLoss();
            setStudioEmptyVisibleAnimated(true);
            syncSidebarControls();
            refreshLibraryIfShown();
            return;
        }
        getSupportFragmentManager().beginTransaction()
                .setCustomAnimations(R.anim.fade_in, R.anim.slide_out_right,
                        R.anim.slide_in_right, R.anim.fade_out)
                .replace(R.id.container, new LibraryFragment(), "LIB")
                .commitAllowingStateLoss();
    }

    // ---- split record controls ----

    /**
     * Main FAB artwork morph (mic / pause / play) with a smooth fade-scale crossfade.
     * Scale + alpha only: rotation stays locked at 0° so repeated morphs never drift.
     */
    public void morphFabIcon(int resId) {
        if (fabIcon == null) return;
        if (fabIconRes == resId) {
            if (fabIcon.getAlpha() < 1f || fabIcon.getScaleX() < 0.99f) {
                fabIcon.animate().cancel();
                fabIcon.animate()
                        .scaleX(1f).scaleY(1f).alpha(1f)
                        .setDuration(180)
                        .setInterpolator(SMOOTH_INTERPOLATOR)
                        .start();
            }
            return;
        }
        fabIconRes = resId;
        fabIcon.animate().withEndAction(null).cancel();
        fabIcon.setRotation(0f);
        if (!fabIcon.isLaidOut()) {
            try {
                fabIcon.setImageResource(resId);
            } catch (Exception ignored) {}
            fabIcon.setScaleX(1f);
            fabIcon.setScaleY(1f);
            fabIcon.setAlpha(1f);
            return;
        }
        fabIcon.animate()
                .scaleX(0.62f).scaleY(0.62f).alpha(0f)
                .setDuration(105)
                .setInterpolator(SMOOTH_INTERPOLATOR)
                .withEndAction(() -> {
                    if (fabIconRes != resId) return;
                    try {
                        fabIcon.setImageResource(resId);
                    } catch (Exception ignored) {}
                    fabIcon.setRotation(0f);
                    fabIcon.animate()
                            .scaleX(1f).scaleY(1f).alpha(1f)
                            .setDuration(195)
                            .setInterpolator(SMOOTH_INTERPOLATOR)
                            .start();
                })
                .start();
    }

    /**
     * Smoothly splits/merges the Stop button beside the main FAB by interpolating
     * marginStart, scale, translationX, and alpha so the centered transport bar
     * glides cleanly without snapping or squishing the circular button.
     */
    public void setStopVisible(boolean visible) {
        if (fabStopWrap == null) return;
        stopVisible = visible;
        float target = visible ? 1f : 0f;
        boolean alreadyAtTarget = visible
                ? (stopSplitFraction >= 1f && fabStopWrap.getVisibility() == View.VISIBLE
                && fabStopWrap.getAlpha() >= 0.99f)
                : (stopSplitFraction <= 0f && fabStopWrap.getVisibility() == View.GONE);
        if (alreadyAtTarget) {
            return;
        }

        cancelStopSplitAnimator();
        fabStopWrap.animate().withEndAction(null).cancel();

        if (!fabStopWrap.isLaidOut() && (transportBar == null || !transportBar.isLaidOut())) {
            stopSplitFraction = target;
            if (visible) {
                fabStopWrap.setVisibility(View.VISIBLE);
                applyStopSplitFraction(1f);
            } else {
                applyStopSplitFraction(0f);
                fabStopWrap.setVisibility(View.GONE);
                resetStopMarginsToExpanded();
            }
            return;
        }

        if (visible) {
            if (fabStopWrap.getVisibility() != View.VISIBLE) {
                stopSplitFraction = 0f;
                applyStopSplitFraction(0f);
                fabStopWrap.setVisibility(View.VISIBLE);
            }
            fabStopWrap.setClickable(true);
        }

        final float startFraction = stopSplitFraction;
        long durationMs = Math.max(120L,
                Math.round(FAB_SPLIT_ANIM_MS * Math.abs(target - startFraction)));
        stopSplitAnimator = ValueAnimator.ofFloat(startFraction, target);
        stopSplitAnimator.setDuration(durationMs);
        stopSplitAnimator.setInterpolator(SMOOTH_INTERPOLATOR);
        stopSplitAnimator.addUpdateListener(anim -> {
            float f = (float) anim.getAnimatedValue();
            applyStopSplitFraction(f);
        });
        stopSplitAnimator.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (stopSplitAnimator == animation) {
                    stopSplitAnimator = null;
                }
                if (cancelled) return;
                if (!stopVisible) {
                    fabStopWrap.setVisibility(View.GONE);
                    resetStopMarginsToExpanded();
                    fabStopWrap.setScaleX(1f);
                    fabStopWrap.setScaleY(1f);
                    fabStopWrap.setAlpha(1f);
                    fabStopWrap.setTranslationX(0f);
                } else {
                    applyStopSplitFraction(1f);
                }
            }
        });
        stopSplitAnimator.start();
    }

    private void captureStopMetrics() {
        float d = getResources().getDisplayMetrics().density;
        int defaultSize = Math.round(64f * d);
        int defaultGap = Math.round(14f * d);
        if (fabStopWrap != null && fabStopWrap.getLayoutParams() != null) {
            int w = fabStopWrap.getLayoutParams().width;
            stopTargetSizePx = w > 0 ? w : defaultSize;
            if (fabStopWrap.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                int ms = ((ViewGroup.MarginLayoutParams) fabStopWrap.getLayoutParams())
                        .getMarginStart();
                stopTargetGapPx = ms > 0 ? ms : defaultGap;
            } else {
                stopTargetGapPx = defaultGap;
            }
        } else {
            stopTargetSizePx = defaultSize;
            stopTargetGapPx = defaultGap;
        }
    }

    private void applyStopSplitFraction(float rawFraction) {
        float t = Math.max(0f, Math.min(1f, rawFraction));
        stopSplitFraction = t;
        if (fabStopWrap == null) return;
        ViewGroup.LayoutParams lp = fabStopWrap.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
            int marginStart = Math.round(-stopTargetSizePx
                    + (stopTargetSizePx + stopTargetGapPx) * t);
            if (mlp.getMarginStart() != marginStart) {
                mlp.setMarginStart(marginStart);
                fabStopWrap.setLayoutParams(mlp);
            }
        }
        float scale = 0.55f + 0.45f * t;
        float alpha = Math.min(1f, t * 1.35f);
        float glidePx = -Math.round(10f * getResources().getDisplayMetrics().density) * (1f - t);
        if (fabStopWrap.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL) {
            glidePx = -glidePx;
        }
        fabStopWrap.setScaleX(scale);
        fabStopWrap.setScaleY(scale);
        fabStopWrap.setAlpha(alpha);
        fabStopWrap.setTranslationX(glidePx);
    }

    private void resetStopMarginsToExpanded() {
        if (fabStopWrap == null) return;
        ViewGroup.LayoutParams lp = fabStopWrap.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
            if (mlp.getMarginStart() != stopTargetGapPx) {
                mlp.setMarginStart(stopTargetGapPx);
                fabStopWrap.setLayoutParams(mlp);
            }
        }
    }

    private void cancelStopSplitAnimator() {
        if (stopSplitAnimator != null) {
            stopSplitAnimator.cancel();
            stopSplitAnimator = null;
        }
    }

    /**
     * Horizontally shifts the floating transportBar so it stays centered directly
     * beneath studioMainStage when the desktop/tablet right side inspector is open.
     */
    public void setTransportBarHorizontalOffset(float offsetPx) {
        setTransportBarHorizontalOffset(offsetPx, false);
    }

    public void setTransportBarHorizontalOffset(float offsetPx, boolean animate) {
        if (transportBar == null) return;
        if (Math.abs(targetTransportOffsetPx - offsetPx) <= 0.5f
                && Math.abs(transportBar.getTranslationX() - offsetPx) <= 0.5f) {
            return;
        }
        targetTransportOffsetPx = offsetPx;
        if (transportOffsetAnimator != null) {
            transportOffsetAnimator.cancel();
            transportOffsetAnimator = null;
        }
        if (!animate || !transportBar.isLaidOut() || !PressAnim.areAnimatorsEnabled(this)) {
            transportBar.setTranslationX(offsetPx);
            return;
        }
        // Dedicated ObjectAnimator for translationX so it never cancels show/hide ViewPropertyAnimator.
        ObjectAnimator anim = ObjectAnimator.ofFloat(
                transportBar, View.TRANSLATION_X, transportBar.getTranslationX(), offsetPx);
        anim.setDuration(220L);
        anim.setInterpolator(SMOOTH_INTERPOLATOR);
        anim.addListener(new AnimatorListenerAdapter() {
            @Override
            public void onAnimationEnd(Animator animation) {
                if (transportOffsetAnimator == animation) {
                    transportOffsetAnimator = null;
                }
            }
        });
        transportOffsetAnimator = anim;
        anim.start();
    }

    private void setStudioEmptyVisibleAnimated(boolean show) {
        if (studioEmpty == null) return;
        final int token = ++studioEmptyToken;
        studioEmpty.animate().withEndAction(null).cancel();
        if (!studioEmpty.isLaidOut() || !PressAnim.areAnimatorsEnabled(this)) {
            studioEmpty.setAlpha(1f);
            studioEmpty.setVisibility(show ? View.VISIBLE : View.GONE);
            return;
        }
        if (show) {
            if (studioEmpty.getVisibility() == View.VISIBLE && studioEmpty.getAlpha() >= 0.99f) {
                return;
            }
            studioEmpty.setAlpha(0f);
            studioEmpty.setVisibility(View.VISIBLE);
            studioEmpty.animate()
                    .alpha(1f)
                    .setStartDelay(60L)
                    .setDuration(180L)
                    .setInterpolator(SMOOTH_INTERPOLATOR)
                    .withEndAction(() -> {
                        if (token != studioEmptyToken) return;
                        studioEmpty.setAlpha(1f);
                    })
                    .start();
        } else {
            if (studioEmpty.getVisibility() != View.VISIBLE) {
                studioEmpty.setAlpha(1f);
                return;
            }
            studioEmpty.animate()
                    .alpha(0f)
                    .setStartDelay(0L)
                    .setDuration(140L)
                    .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                    .withEndAction(() -> {
                        if (token != studioEmptyToken) return;
                        if (inStudio) {
                            studioEmpty.setVisibility(View.GONE);
                            studioEmpty.setAlpha(1f);
                        }
                    })
                    .start();
        }
    }

    private void ensureTransportBarVisibility() {
        ensureTransportBarVisibility(true);
    }

    private void ensureTransportBarVisibility(boolean animate) {
        if (transportBar == null) return;
        boolean hideForSelection = (librarySelectionActive || imeVisible) && !inStudio;
        if (!hideForSelection && fabWrap != null) {
            fabWrap.setVisibility(View.VISIBLE);
            fabWrap.setAlpha(1f);
        }
        int targetVis = hideForSelection ? View.GONE : View.VISIBLE;
        if (hideForSelection == transportBarHiddenForSelection
                && transportBar.getVisibility() == targetVis
                && (!hideForSelection ? transportBar.getAlpha() >= 0.99f : true)) {
            return;
        }
        transportBarHiddenForSelection = hideForSelection;
        final int token = ++transportBarVisToken;
        transportBar.animate().withEndAction(null).cancel();
        if (!animate || !transportBar.isLaidOut() || !PressAnim.areAnimatorsEnabled(this)) {
            transportBar.setAlpha(1f);
            transportBar.setScaleX(1f);
            transportBar.setScaleY(1f);
            transportBar.setTranslationY(0f);
            transportBar.setVisibility(targetVis);
            return;
        }
        float slidePx = 24f * getResources().getDisplayMetrics().density;
        if (hideForSelection) {
            if (transportBar.getVisibility() != View.VISIBLE) {
                transportBar.setAlpha(1f);
                transportBar.setScaleX(1f);
                transportBar.setScaleY(1f);
                transportBar.setTranslationY(0f);
                return;
            }
            transportBar.animate()
                    .alpha(0f)
                    .scaleX(0.86f)
                    .scaleY(0.86f)
                    .translationY(slidePx)
                    .setDuration(160L)
                    .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                    .withEndAction(() -> {
                        if (token != transportBarVisToken || !transportBarHiddenForSelection) return;
                        transportBar.setVisibility(View.GONE);
                        transportBar.setAlpha(1f);
                        transportBar.setScaleX(1f);
                        transportBar.setScaleY(1f);
                        transportBar.setTranslationY(0f);
                    })
                    .start();
        } else {
            if (transportBar.getVisibility() != View.VISIBLE) {
                transportBar.setAlpha(0f);
                transportBar.setScaleX(0.86f);
                transportBar.setScaleY(0.86f);
                transportBar.setTranslationY(slidePx);
                transportBar.setVisibility(View.VISIBLE);
            }
            transportBar.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .translationY(0f)
                    .setDuration(200L)
                    .setInterpolator(SMOOTH_INTERPOLATOR)
                    .start();
        }
    }

    /**
     * Drive both FABs from the engine state. Called on studio transitions and
     * on resume so a background recording re-attaches its controls.
     */
    public void syncFabWithEngine() {
        ensureTransportBarVisibility();
        RecordingEngine e = RecordingEngine.get();
        boolean rec = e.isStartingOrRecording();
        boolean active = inStudio && e.hasSession()
                && (rec || e.state == RecordingEngine.State.PAUSED);
        boolean paused = !rec && e.state == RecordingEngine.State.PAUSED;
        if (active) {
            morphFabIcon(paused ? R.drawable.ic_play : R.drawable.ic_pause);
            setStopVisible(true);
            fabWrap.setContentDescription(
                    getString(paused ? R.string.action_resume : R.string.action_pause));
        } else {
            morphFabIcon(R.drawable.ic_mic);
            setStopVisible(false);
            fabWrap.setContentDescription(getString(R.string.cd_mic));
        }
    }

    /** Legacy hook: true once meant square-stop artwork; now drives split UI. */
    public void setFabStop(boolean stop) {
        syncFabWithEngine();
    }

    private void compactFab() {
        float d = getResources().getDisplayMetrics().density;
        int size = Math.round(64 * d);
        int core = Math.round(52 * d);
        resize(fabWrap, size);
        resize(fabHalo, size);
        resize(findViewById(R.id.fabCore), core);
        resize(fabStopWrap, core);
    }

    private static void resize(View v, int size) {
        if (v == null || v.getLayoutParams() == null) return;
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        lp.width = size;
        lp.height = size;
        v.setLayoutParams(lp);
    }

    public boolean isTwoPane() {
        return twoPane;
    }

    public boolean isLibraryCollapsed() {
        return twoPane && libraryCollapsed;
    }

    public void toggleLibraryPane() {
        setLibraryCollapsed(!libraryCollapsed);
    }

    /** Smoothly collapses or expands the Library pane in two-pane mode. */
    public void setLibraryCollapsed(boolean collapsed) {
        if (!twoPane) return;
        libraryCollapsed = collapsed;
        if (collapsed) {
            AdMobManager.get(this).onLibraryPaused();
        } else {
            AdMobManager.get(this).onLibraryResumed();
        }
        if (splitController != null) {
            splitController.setCollapsed(collapsed, true);
        } else {
            libraryPane.setVisibility(collapsed ? View.GONE : View.VISIBLE);
            if (twoPaneDivider != null) {
                twoPaneDivider.setVisibility(collapsed ? View.GONE : View.VISIBLE);
            }
            syncSidebarControls();
        }
    }

    private void syncSidebarControls() {
        if (studioEmptySidebarBtn != null) {
            boolean showEmptyBtn = twoPane && libraryCollapsed && !inStudio;
            setSidebarButtonVisible(studioEmptySidebarBtn, showEmptyBtn);
        }
        try {
            Fragment stu = getSupportFragmentManager().findFragmentByTag("STU");
            if (stu instanceof StudioFragment && stu.isAdded()) {
                ((StudioFragment) stu).syncSidebarToggle(twoPane, libraryCollapsed);
            }
        } catch (Exception ignored) {}
    }

    private void setSidebarButtonVisible(View btn, boolean show) {
        if (btn == null) return;
        if (!btn.isLaidOut() || (studioEmpty != null && studioEmpty.getVisibility() != View.VISIBLE)) {
            btn.animate().withEndAction(null).cancel();
            btn.setAlpha(1f);
            btn.setScaleX(1f);
            btn.setScaleY(1f);
            btn.setVisibility(show ? View.VISIBLE : View.GONE);
            return;
        }
        if (show) {
            if (btn.getVisibility() == View.VISIBLE && btn.getAlpha() >= 0.99f) return;
            btn.animate().withEndAction(null).cancel();
            if (btn.getVisibility() != View.VISIBLE) {
                btn.setAlpha(0f);
                btn.setScaleX(0.88f);
                btn.setScaleY(0.88f);
                btn.setVisibility(View.VISIBLE);
            }
            btn.animate()
                    .alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(200L)
                    .setInterpolator(SMOOTH_INTERPOLATOR)
                    .start();
        } else {
            if (btn.getVisibility() == View.GONE) return;
            btn.animate().withEndAction(null).cancel();
            btn.animate()
                    .alpha(0f).scaleX(0.88f).scaleY(0.88f)
                    .setDuration(150L)
                    .setInterpolator(SMOOTH_INTERPOLATOR)
                    .withEndAction(() -> {
                        btn.setVisibility(View.GONE);
                        btn.setAlpha(1f);
                        btn.setScaleX(1f);
                        btn.setScaleY(1f);
                    })
                    .start();
        }
    }

    /** Library selection mode owns its own action bar; hide the record FAB. */
    public void setLibrarySelectionActive(boolean active) {
        librarySelectionActive = active;
        updateBackCallbackEnabled();
        ensureTransportBarVisibility();
    }

    /** Hides the floating record FAB while the soft keyboard (IME) is visible in Library. */
    public void setImeVisible(boolean visible) {
        if (imeVisible == visible) return;
        imeVisible = visible;
        ensureTransportBarVisibility();
    }

    // ---- unfinished-take recovery (every app start) ----

    private void checkUnfinishedTakes() {
        // Never interrupt an attached studio session with its own UI.
        if (inStudio) return;
        // If the engine already holds a session (background recording), the
        // notification owns it — just offer to reopen the studio.
        if (RecordingEngine.get().hasSession()) {
            return;
        }
        final android.content.Context appCtx = getApplicationContext();
        new Thread(() -> {
            List<RecordingEngine.Unfinished> found;
            try {
                found = RecordingEngine.scanUnfinished(appCtx);
            } catch (Exception e) {
                return;
            }
            if (found == null || found.isEmpty()) return;
            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed() || inStudio
                        || RecordingEngine.get().hasSession()) return;
                promptRecovery(0, found);
            });
        }, "takeone-scan-unfinished").start();
    }

    private void promptRecovery(int index, List<RecordingEngine.Unfinished> all) {
        if (isFinishing() || isDestroyed() || index >= all.size()) return;
        RecordingEngine.Unfinished u = all.get(index);
        String dur = String.format(Locale.getDefault(), "%02d:%02d",
                (u.durationMs / 60000), (u.durationMs / 1000) % 60);
        final android.content.Context appCtx = getApplicationContext();
        try {
            OptionsSheet.showTwoChoiceModal(this,
                    getString(R.string.unfinished_title),
                    getString(R.string.unfinished_msg, u.name, dur),
                    OptionsSheet.Item.danger(R.drawable.ic_trash,
                            getString(R.string.action_discard), () -> IO_EXECUTOR.execute(() -> {
                                boolean ok = RecordingEngine.deleteUnfinished(u.rawFile);
                                runOnUiThread(() -> {
                                    if (isFinishing() || isDestroyed()) return;
                                    OptionsSheet.showResult(this, ok,
                                            getString(ok ? R.string.msg_discarded : R.string.err_delete_failed),
                                            null,
                                            () -> promptRecovery(index + 1, all));
                                });
                            })),
                    OptionsSheet.Item.of(R.drawable.ic_play,
                            getString(R.string.action_continue), () -> IO_EXECUTOR.execute(() -> {
                                boolean attached;
                                try {
                                    RecordingEngine.get().attachExisting(
                                            appCtx,
                                            u.rawFile, u.name, u.channels,
                                            RecordingEngine.payloadBytesOf(u.rawFile));
                                    attached = true;
                                } catch (Exception e) {
                                    attached = false;
                                }
                                final boolean ok = attached;
                                runOnUiThread(() -> {
                                    if (isFinishing() || isDestroyed()) return;
                                    if (!ok) {
                                        OptionsSheet.showResult(this, false,
                                                getString(R.string.err_open_failed), null,
                                                () -> promptRecovery(index + 1, all));
                                        return;
                                    }
                                    openStudioWithRecovery(u.rawFile);
                                });
                            })));
        } catch (Exception ignored) {}
    }

    private StudioFragment studio() {
        Fragment f = getSupportFragmentManager().findFragmentByTag("STU");
        return (f instanceof StudioFragment && f.isVisible()) ? (StudioFragment) f : null;
    }

    private StudioFragment attachedStudio() {
        Fragment f = getSupportFragmentManager().findFragmentByTag("STU");
        return (f instanceof StudioFragment && f.isAdded()) ? (StudioFragment) f : null;
    }

    private LibraryFragment attachedLibrary() {
        Fragment f = getSupportFragmentManager().findFragmentByTag("LIB");
        return (f instanceof LibraryFragment && f.isAdded()) ? (LibraryFragment) f : null;
    }

    private void pulseHalo() {
        fabHalo.animate().cancel();
        fabHalo.animate().scaleX(1.24f).scaleY(1.24f).setDuration(150)
                .setInterpolator(SMOOTH_INTERPOLATOR)
                .withEndAction(() -> fabHalo.animate().scaleX(1f).scaleY(1f)
                        .setDuration(240)
                        .setInterpolator(SMOOTH_INTERPOLATOR).start())
                .start();
    }

    private void reconcileFragmentsAfterRecreate() {
        androidx.fragment.app.FragmentManager fm = getSupportFragmentManager();
        Fragment stu = fm.findFragmentByTag("STU");
        Fragment lib = fm.findFragmentByTag("LIB");
        int expectedStuContainer = twoPane ? R.id.studioContainer : R.id.container;
        if (twoPane && lib == null) {
            fm.beginTransaction()
                    .replace(R.id.container, new LibraryFragment(), "LIB")
                    .commitNowAllowingStateLoss();
        }
        if (stu != null && stu.getId() != expectedStuContainer) {
            Bundle args = stu.getArguments() != null ? new Bundle(stu.getArguments()) : new Bundle();
            Bundle transitionState = stu instanceof StudioFragment
                    ? ((StudioFragment) stu).captureTransitionState() : null;
            fm.beginTransaction().remove(stu).commitNowAllowingStateLoss();
            StudioFragment moved = new StudioFragment();
            moved.setArguments(args);
            if (transitionState != null) moved.setPendingTransitionState(transitionState);
            inStudio = true;
            showStudio(moved);
        } else if (stu != null) {
            inStudio = true;
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        int nextBucket = computeLayoutBucket(newConfig);
        if (activeLayoutBucket != -1 && nextBucket != activeLayoutBucket) {
            boolean nextTwoPane = (nextBucket & 1) != 0;
            if (nextTwoPane != twoPane) {
                Fragment stu = getSupportFragmentManager().findFragmentByTag("STU");
                if (stu != null) {
                    pendingStudioReopen = true;
                    pendingStudioReopenArgs = stu.getArguments() != null
                            ? new Bundle(stu.getArguments()) : new Bundle();
                    pendingStudioReopenState = stu instanceof StudioFragment
                            ? ((StudioFragment) stu).captureTransitionState() : null;
                    getSupportFragmentManager().beginTransaction()
                            .remove(stu)
                            .commitNowAllowingStateLoss();
                }
            }
            activeLayoutBucket = nextBucket;
            recreate();
            return;
        }
        activeLayoutBucket = nextBucket;
        applyOrientationPolicy(newConfig);
        configureSystemBarAppearance();
        if (splitController != null) {
            splitController.clampForCurrentBounds();
        }
        syncSidebarControls();
        Window w = getWindow();
        if (w != null && w.getDecorView() != null) {
            w.getDecorView().post(() -> PaneModalHelper.recenterAll(MainActivity.this));
        }
    }

    private void configureSystemBarAppearance() {
        Window w = getWindow();
        if (w == null) return;
        View decor = w.getDecorView();
        WindowInsetsControllerCompat controller =
                WindowCompat.getInsetsController(w, decor);
        if (controller != null) {
            controller.setAppearanceLightStatusBars(false);
            controller.setAppearanceLightNavigationBars(false);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            w.setNavigationBarContrastEnforced(false);
        }
    }

    private void applyOrientationPolicy(Configuration configuration) {
        // Allow free rotation across phones, tablets, foldables, and multi-window
        // panes (WCAG 2.1 AA 1.3.4 Orientation).
        int requested = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
        if (getRequestedOrientation() != requested) {
            setRequestedOrientation(requested);
        }
    }

}
