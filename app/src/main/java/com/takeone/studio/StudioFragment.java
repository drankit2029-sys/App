package com.takeone.studio;

import android.Manifest;
import android.animation.ObjectAnimator;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.content.res.ColorStateList;
import android.view.Choreographer;
import android.view.GestureDetector;
import androidx.core.widget.TextViewCompat;
import android.view.LayoutInflater;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;
import androidx.core.view.ViewCompat;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.fragment.app.Fragment;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.text.Collator;
import java.util.Locale;

/**
 * Name-first studio on top of the crash-safe 32-bit float engine.
 *
 * Flow: open -> name modal (no recording yet) -> tap mic to start (FAB morphs
 * into pause/play + split stop) -> stop asks save/discard -> convert to the
 * chosen preset with a live progress bar -> back to the library.
 *
 * Recovery and edit punch-ins arrive with an attached session: the timer
 * shows the loaded duration immediately and (for crash recovery) capture
 * resumes straight away.
 */
public class StudioFragment extends Fragment {

    private static final androidx.core.view.AccessibilityDelegateCompat CHECKABLE_BUTTON_DELEGATE =
            new androidx.core.view.AccessibilityDelegateCompat() {
                @Override
                public void onInitializeAccessibilityNodeInfo(
                        @NonNull View host,
                        @NonNull androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(android.widget.Button.class.getName());
                    info.setCheckable(true);
                    info.setChecked(host.isSelected());
                }
            };

    private static CharSequence expandedStateDescription(Context ctx, boolean expanded) {
        if (ctx != null) {
            int resId = ctx.getResources().getIdentifier(
                    expanded ? "a11y_expanded" : "a11y_collapsed",
                    "string", ctx.getPackageName());
            if (resId != 0) {
                return ctx.getString(resId);
            }
        }
        return expanded ? "Expanded" : "Collapsed";
    }

    private void applyExpandableToggleA11y(
            View toggle, java.util.function.BooleanSupplier isExpanded) {
        if (toggle == null) return;
        boolean expanded = isExpanded.getAsBoolean();
        androidx.core.view.ViewCompat.setStateDescription(toggle,
                expanded ? getString(R.string.a11y_expanded)
                        : getString(R.string.a11y_collapsed));
        androidx.core.view.ViewCompat.setAccessibilityDelegate(toggle,
                new androidx.core.view.AccessibilityDelegateCompat() {
                    @Override
                    public void onInitializeAccessibilityNodeInfo(
                            @NonNull View host,
                            @NonNull androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                        super.onInitializeAccessibilityNodeInfo(host, info);
                        info.setClassName(android.widget.Button.class.getName());
                        boolean exp = isExpanded.getAsBoolean();
                        CharSequence stateDesc = isAdded()
                                ? (exp ? getString(R.string.a11y_expanded)
                                        : getString(R.string.a11y_collapsed))
                                : host.getContext().getString(
                                        exp ? R.string.a11y_expanded
                                                : R.string.a11y_collapsed);
                        info.setStateDescription(stateDesc);
                        if (exp) {
                            info.addAction(androidx.core.view.accessibility.AccessibilityNodeInfoCompat
                                    .AccessibilityActionCompat.ACTION_COLLAPSE);
                        } else {
                            info.addAction(androidx.core.view.accessibility.AccessibilityNodeInfoCompat
                                    .AccessibilityActionCompat.ACTION_EXPAND);
                        }
                    }

                    @Override
                    public boolean performAccessibilityAction(
                            @NonNull View host, int action, @Nullable Bundle args) {
                        if (action == androidx.core.view.accessibility.AccessibilityNodeInfoCompat.ACTION_EXPAND
                                || action == androidx.core.view.accessibility.AccessibilityNodeInfoCompat.ACTION_COLLAPSE) {
                            return host.performClick();
                        }
                        return super.performAccessibilityAction(host, action, args);
                    }
                });
    }

    private final RecordingEngine engine = RecordingEngine.get();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Handler completionHandler =
            new Handler(Looper.getMainLooper());
    private ObjectAnimator dotPulse;
    private android.animation.ValueAnimator zoomAnimator;

    private TextView timerText;
    private TextView statusText;
    private TextView stateLabel;
    private TextView takeNameView;
    private TextView hintText;
    private TextView draftBadge;
    private TextView formatBadge;
    private View statusDot;
    private WaveformView waveform;
    private View editorStrip;
    private View studioBody;
    private View studioMainStage;
    private View studioSideInspector;
    private View studioInspectorDivider;
    private View editorConsoleDock;
    private TextView desktopInspectorToggle;
    private boolean desktopInspectorUserHidden = false;
    private boolean desktopInspectorShowing = false;
    private int savedCompactWaveformHeight = -1;
    private int savedCompactDbMeterHeight = -1;
    private int savedCompactTimerVisibility = View.VISIBLE;
    private float savedCompactTimerTextSizePx = -1f;
    private int savedCompactZoomVisibility = View.VISIBLE;
    private int savedCompactRecPadTop = -1;
    private int savedCompactRecPadBottom = -1;
    private int savedCompactFxPadTop = -1;
    private int savedCompactFxPadBottom = -1;
    private int savedCompactZoomWidth = -1;
    private boolean savedCompactZoomCompact = false;
    private int savedCompactTopBarPadTop = -1;
    private int savedCompactTopBarPadBottom = -1;
    private int savedCompactFxScrollPadTop = -1;
    private int savedCompactFxScrollPadBottom = -1;
    private int savedCompactRecMarginTop = -1;
    private int savedCompactEditorMarginTop = -1;
    private int savedCompactTimerMarginTop = -1;
    private boolean compactFxLayoutApplied = false;
    private TextView btnPreviewPlay; // Now acts as the "Replace" mode toggle button
    private TextView btnSelectRange;
    private TextView btnReplaceSeg;  // "Select & Replace" dedicated sub-editor button
    private TextView btnTrimCrop;
    private TextView btnCutDelete;
    private TextView btnDspFx;
    private TextView btnEditUndo;
    private TextView btnEditRedo;

    // Inline FX Window views (replaces telePanel when open)
    private View fxPanel;
    private TextView fxTitle;
    private TextView fxPresetDropdown;
    private View fxToolsBtn;
    private View fxCloseBtn;
    private View fxApplyBtn;
    private boolean compactScreen;
    private boolean compactFxHeight;
    private boolean tightStackedFxHeight;
    private boolean compactFxCard;
    private boolean phoneFxCompactMode;
    private int savedCompactFxHintVisibility = View.VISIBLE;
    private int savedCompactFxMarginTop = -1;
    private int savedTimerAutoSizeMaxSp = 38;
    private Boolean lastCompactFxHeader = null;
    private Boolean lastCompactEditorChips = null;
    private android.widget.ScrollView fxScroll;
    private View teleControls;
    private View fxFadeTop;
    private View fxFadeBottom;
    private android.widget.LinearLayout fxListContainer;
    private android.widget.LinearLayout fxFooter;
    private TextView fxHint;
    private boolean fxPanelOpen = false;
    private boolean lastBuiltWideFxCard = false;
    private boolean fxEverOpened = false;
    private boolean teleWasVisibleBeforeFx = true;
    /**
     * The region the FX rack commits to, frozen when the rack opens.
     *
     * <p>The user selects the audio they want to treat before opening the
     * rack, and that selection stays the apply target even if they then
     * re-select a different range (for example to learn a noise profile).
     */
    private float fxApplyTargetStart = 0f;
    private float fxApplyTargetEnd = 1f;
    private boolean fxApplyTargetHasSelection = false;
    /**
     * Monotonic token for the live waveform render. Every rack change bumps
     * it so a slow render built from an older rack is discarded instead of
     * painting stale bars.
     */
    private static final long ASYNC_FX_THRESHOLD_FRAMES = 240_000L;
    /** Smooth studio deceleration curve for panel swaps and rack animations. */
    private static final android.view.animation.PathInterpolator STUDIO_EASE_OUT =
            new android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f);

    private int fxPreviewGeneration = 0;
    private volatile java.util.concurrent.atomic.AtomicBoolean activeFxPreviewCancel;
    private final java.util.concurrent.ExecutorService fxPreviewExecutor =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "takeone-fx-region");
                t.setDaemon(true);
                return t;
            });
    private final java.util.concurrent.ExecutorService studioIoExec =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "takeone-studio-io");
                t.setDaemon(true);
                return t;
            });
    private static final java.util.concurrent.ExecutorService DISCARD_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "takeone-discard-io");
                t.setDaemon(true);
                return t;
            });
    private static final java.util.concurrent.ExecutorService SAVE_IO_EXECUTOR =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "takeone-save-io");
                t.setDaemon(true);
                return t;
            });

    private boolean executeStudioIo(Runnable task) {
        if (task == null || studioIoExec.isShutdown()) return false;
        try {
            studioIoExec.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            return false;
        }
    }

    private static void executeSaveIo(Runnable task, String fallbackThreadName) {
        if (task == null) return;
        try {
            SAVE_IO_EXECUTOR.execute(task);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            Thread fallback = new Thread(task, fallbackThreadName);
            fallback.setDaemon(true);
            fallback.start();
        }
    }

    private boolean executeFxPreview(Runnable task) {
        if (task == null || fxPreviewExecutor.isShutdown()) return false;
        try {
            fxPreviewExecutor.execute(task);
            return true;
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            return false;
        }
    }
    private volatile boolean studioIoBusy = false;
    private int pendingEmptySessionSampleRate = 0;
    private boolean pendingEmptySessionChannelSync = false;
    private volatile boolean inFlightStart = false;
    private volatile boolean pendingStartCancelled = false;
    private long startToken = 0L;
    private Runnable pendingPostCancelAction = null;
    private boolean btRationaleBeforeAsk = false;
    private long btAskStartedAtMs = 0L;
    private boolean applyingFx = false;
    private boolean editOpRunning = false;
    private android.app.Dialog activeProgressDialog;
    private android.app.Dialog activeModalDialog;
    private View inputSourceBtn;
    private ImageView inputSourceIcon;
    private TextView inputSourceLabel;
    private TextView inputSourceRate;
    private TextView clipBadge;
    private boolean clipBadgeHiding = false;
    private View inputStatusBanner;
    private boolean bannerHiding;
    private TextView inputBannerText;
    private TextView inputBannerAction;
    private View inputBannerDismiss;
    private static final long CLIP_ANNOUNCE_COOLDOWN_MS = 3000L;
    private long lastClipAnnounceElapsedMs = -CLIP_ANNOUNCE_COOLDOWN_MS;
    private boolean lastKnownProEntitlement = false;
    private AudioInputCatalog.Listener catalogListener;
    private ProEntitlementManager.EntitlementListener studioProListener;
    /**
     * Peak (dBFS) of the frozen FX apply target, measured off the UI thread
     * when the rack opens. Amplify uses it to keep Gain and New Peak in step.
     */
    private volatile float fxSelectionPeakDb = Float.NaN;
    private int fxSelectionPeakScanGeneration = 0;
    private final java.util.Set<DspChain.EffectSlot> fxAdvancedOpen =
            java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<DspChain.EffectSlot, Boolean>());
    private final java.util.Set<DspChain.EffectSlot> fxCompactOptionsOpen =
            java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<DspChain.EffectSlot, Boolean>());
    /** Marks the inline Learn chips so selection changes can re-enable them. */
    private static final Object FX_LEARN_TAG = new Object();

    /**
     * False by default when scrolling in PAUSED state -> Resume FAB plays audio
     * from playhead. True when user taps "Replace" -> Resume FAB overwrites audio
     * in-place from playhead.
     */
    private boolean replaceModeArmed = false;

    /**
     * True once the user has scrolled or tapped the waveform while paused, so
     * pressing Resume plays from the playhead unless Replace is armed.
     */
    private boolean userScrolledWhilePaused = false;

    /**
     * True when inside the dedicated "Select & Replace" sub-editor mode.
     */
    private boolean inSelectAndReplaceEditor = false;
    private EditEngine.UndoJournal subEditorUndoJournal;

    /** Saved editing mode waiting for the waveform bars to finish loading. */
    private Bundle pendingModeRestore;
    /** One-shot waveform zoom & playhead restore across recreate(). */
    private boolean hasPendingWaveformRestore = false;
    private float pendingRestoredWfZoom = -1f;
    private long pendingRestoredCursorFrame = -1L;
    private float pendingRestoredPlayheadFrac = -1f;
    private boolean pendingRestoreStudioPreview = false;
    private boolean pendingRestoreStudioPreviewLiveFx = false;
    private boolean previewWasPlayingBeforePause = false;
    private boolean previewWasLiveFxBeforePause = false;
    /** "Name this take" dialog open state & live draft across recreate(). */
    private boolean nameDialogOpen = false;
    private String nameDialogDraft;
    private android.app.Dialog activeNameDialog;
    private android.widget.EditText activeNameDialogInput;
    private boolean dismissingNameDialogForDestroy = false;
    /** "Rename take" dialog open state & live draft across recreate(). */
    private boolean renameDialogOpen = false;
    private String renameDialogDraft;
    private android.app.Dialog activeRenameDialog;
    private android.widget.EditText activeRenameDialogInput;
    private boolean dismissingRenameDialogForDestroy = false;
    /** Active Studio modal persistence across recreate(). */
    private boolean dismissingModalForDestroy = false;
    private int fxInspectorSlotIdx = -1;
    private boolean fxCatalogOpen = false;
    private String fxCatalogQuery;
    private int fxCatalogCategoryIdx = 0;
    private android.widget.EditText activeFxCatalogSearchInput;
    private final java.util.Map<String, java.lang.ref.WeakReference<TeleValue>> trackedTeleValues =
            new java.util.LinkedHashMap<>();
    private String savedTeleValueDialogKey;
    private String savedTeleValueDialogDraft;
    private boolean recordingSettingsOpen = false;
    private boolean analysisModalOpen = false;
    private String analysisModalTitle;
    private String analysisModalMessage;
    private boolean analyzerMenuOpen = false;
    private boolean fxPresetMenuOpen = false;
    private boolean stopModalOpen = false;
    private boolean trimChoiceOpen = false;
    private boolean saveChoiceOpen = false;
    private boolean fxDeleteAllOpen = false;
    private String permSheetKind;
    private boolean permSheetDenied = false;
    /** Teleprompter script editor open state across recreate(). */
    private boolean teleEditorOpen = false;
    private String teleEditorDraft;
    private android.app.Dialog activeTeleEditorDialog;
    private boolean dismissingTeleEditorForDestroy = false;
    private boolean replacingSelectionActive = false;
    private long replacePassStartFrame = -1L;
    private long replaceTargetEndFrame = -1L;
    private long lastPushedCursorFrame = -1L;
    private File replaceSavedTailFile = null;
    private EditEngine.UndoJournal pendingReplaceUndoJournal = null;
    private boolean pendingReplaceUndoPushed = false;
    private boolean pendingReplacePeaksPushed = false;

    private boolean isStudioRawBusy() {
        return saving || studioIoBusy || editOpRunning || applyingFx;
    }
    private RawFloatPlayer studioPreviewPlayer;
    private int studioPreviewGen = 0;
    private boolean previewPlaysLiveFx = false;
    private boolean previewPlaysRenderedFx = false;
    private File fxRenderedPreviewFile;
    private long fxRenderedPreviewTotalFrames;
    private long fxRenderedPreviewStartFrame;
    private long fxRenderedPreviewEndFrame;
    private long fxPreviewPlayheadFrame;
    private boolean fxRenderedPreviewWaveLoaded;
    private boolean fxPreviewPreparing;
    private final java.util.concurrent.atomic.AtomicBoolean viewAlive =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private int fxPreviewRenderGen;
    private DspChain.Config dspConfig = new DspChain.Config();
    private DspChain livePreviewDsp;
    /**
     * True once the current dspConfig has been baked into `raw` via "Apply FX",
     * so live preview does not double-process the audio while keeping the UI
     * mode badge ("FX • Polish" / "FX • Custom") visible. Reset to false
     * whenever the user changes any FX setting or records/undos audio.
     */
    private boolean dspBakedToRaw = false;
    private boolean dspSubRangeBaked = false;
    /**
     * True while `raw` still carries a sub-range FX bake whose untouched
     * pre-bake snapshot is the top of {@link #activeUndoJournal()}, even
     * after an FX knob tweak cleared {@link #dspSubRangeBaked}. A save that
     * would bake the whole take must roll that snapshot back first so the
     * sub-selection is never double-baked.
     */
    private boolean lastEditWasSubRangeBake = false;
    private EditEngine.UndoJournal undoJournal;
    private static String retainedUndoKey;
    private static EditEngine.UndoJournal retainedUndoJournal;
    private static EditEngine.UndoJournal retainedSubUndoJournal;

    private static synchronized void retainUndoJournals(
            @Nullable String key,
            @Nullable EditEngine.UndoJournal mainJournal,
            @Nullable EditEngine.UndoJournal subJournal) {
        if (key == null || mainJournal == null) return;
        retainedUndoKey = key;
        retainedUndoJournal = mainJournal;
        retainedSubUndoJournal = subJournal;
    }

    private static synchronized void clearRetainedUndoJournals() {
        retainedUndoKey = null;
        retainedUndoJournal = null;
        retainedSubUndoJournal = null;
    }
    private DbMeterView dbMeter;
    private View settingsRow;
    private TextView settingsName;
    private TextView settingsSub;
    private View telePanel;
    private View sidebarExpandBtn;
    private TeleprompterView teleView;
    private View teleToggle;
    private android.widget.ImageView teleToggleIcon;
    private TextView teleState;
    private TextView teleTitle;
    private View teleEditBtn;
    private View teleHideBtn;
    private TextView telePauseBtn;
    private TextView teleMirrorBtn;
    private TeleValue teleSizeValue;
    private TeleValue teleSpeedValue;
    private TeleValue teleWplValue;
    private TeleValue zoomValue;
    private boolean telePaused = true;
    private long initialSessionBytes = 0L;
    private TeleSettings tele;
    /** Manual scroll override: auto-scroll stays off briefly after a drag. */
    private long teleManualUntil;
    private long teleCountdownUntil;
    /** True while the "Name this take" modal is up on initial Studio entry. */
    private boolean namingModalOpen;
    private long lastTeleAdvanceMs;
    private long lastTeleFrameNanos;
    private boolean teleChoreographerActive;

    private final Choreographer.FrameCallback teleFrameCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            teleChoreographerActive = false;
            if (!isAdded() || getView() == null || telePaused || namingModalOpen || fxPanelOpen) {
                lastTeleFrameNanos = 0L;
                return;
            }
            advanceTeleprompterFrame(frameTimeNanos);
            if (!telePaused && tele != null && tele.autoScroll
                    && telePanel != null && telePanel.getVisibility() == View.VISIBLE
                    && teleView != null && teleView.maxScroll() > 0f) {
                scheduleTeleFrame();
            }
        }
    };

    private void scheduleTeleFrame() {
        if (teleChoreographerActive || telePaused || namingModalOpen || fxPanelOpen) return;
        try {
            Choreographer.getInstance().postFrameCallback(teleFrameCallback);
            teleChoreographerActive = true;
            if (lastTeleFrameNanos <= 0L) {
                lastTeleFrameNanos = System.nanoTime();
            }
        } catch (Throwable ignored) {
            teleChoreographerActive = false;
        }
    }

    private void cancelTeleFrame() {
        teleChoreographerActive = false;
        lastTeleFrameNanos = 0L;
        try {
            Choreographer.getInstance().removeFrameCallback(teleFrameCallback);
        } catch (Throwable ignored) {}
    }

    // ---- 60 FPS waveform / preview VSYNC driver ----
    private boolean waveChoreographerActive;

    private final Choreographer.FrameCallback waveFrameCallback =
            new Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    waveChoreographerActive = false;
                    if (!isAdded() || getView() == null) return;
                    try {
                        boolean live = engine.state
                                == RecordingEngine.State.RECORDING;
                        boolean preview = studioPreviewPlayer != null;
                        if (live) {
                            long cur = engine.liveInterpolatedFrames();
                            float rawPk = engine.lastRawPeak();
                            if (cur > 0 && cur != lastPushedCursorFrame
                                    && (rawPk > 0f || cur - lastPushedCursorFrame >= Math.max(1L, engine.sessionSampleRate / 20L))) {
                                lastPushedCursorFrame = cur;
                                waveform.updateLiveFromFrames(
                                        rawPk, cur,
                                        replaceTargetEndFrame);
                            }
                        } else if (preview) {
                            long total = previewPlaysRenderedFx
                                    && fxRenderedPreviewTotalFrames > 0
                                    ? fxRenderedPreviewTotalFrames
                                    : Math.max(1L, engine.totalFrames());
                            waveform.setPlayheadFraction(Math.min(1f,
                                    studioPreviewPlayer.positionFrames()
                                            / (float) total));
                        }
                        if ((live || preview) && getView() != null) {
                            scheduleWaveFrame();
                        }
                    } catch (Throwable ignored) {}
                }
            };

    private void scheduleWaveFrame() {
        if (waveChoreographerActive || !isAdded() || getView() == null) return;
        try {
            Choreographer.getInstance().postFrameCallback(waveFrameCallback);
            waveChoreographerActive = true;
        } catch (Throwable ignored) {
            waveChoreographerActive = false;
        }
    }

    private void cancelWaveFrame() {
        waveChoreographerActive = false;
        try {
            Choreographer.getInstance().removeFrameCallback(waveFrameCallback);
        } catch (Throwable ignored) {}
    }

    private ActivityResultLauncher<String[]> scriptPicker;

    private String pendingName;
    private RecordPreset preset = RecordPreset.MEMO;
    private SaveFormat saveFormat = SaveFormat.AUTO;
    private boolean nameAsked;
    private boolean saving; // save/discard sequence running
    private RecordingEngine.State lastPaintedState;
    private boolean lastPaintedInFlightStart = false;
    private String lastPaintedName = "\0";
    private boolean lastWaveLive;

    /** Library take being punched into (-1 when this is a fresh take). */
    private long editSourceId = -1;
    private String editSourceTitle;


    private AudioManager audioManager;
    private Object previewFocusToken;
    private AudioManager.OnAudioFocusChangeListener previewFocusListener;

    private boolean requestPreviewAudioFocus() {
        if (audioManager == null && getContext() != null) {
            audioManager = (AudioManager) getContext().getApplicationContext()
                    .getSystemService(Context.AUDIO_SERVICE);
        }
        if (audioManager == null) return true;
        abandonPreviewAudioFocus();
        previewFocusListener = focus -> {
            if (focus == AudioManager.AUDIOFOCUS_LOSS
                    || focus == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                handler.post(this::stopStudioPreview);
            }
        };
        try {
            previewFocusToken = HardwareApiManager.get().requestAudioFocus(
                    audioManager, previewFocusListener, handler,
                    AudioManager.AUDIOFOCUS_GAIN_TRANSIENT,
                    android.media.AudioAttributes.CONTENT_TYPE_SPEECH);
            return previewFocusToken != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void abandonPreviewAudioFocus() {
        if (audioManager != null && (previewFocusToken != null || previewFocusListener != null)) {
            try {
                HardwareApiManager.get().abandonAudioFocus(
                        audioManager, previewFocusToken, previewFocusListener);
            } catch (Throwable ignored) {}
        }
        previewFocusToken = null;
        previewFocusListener = null;
    }

    private ActivityResultLauncher<String> micPermission;
    private ActivityResultLauncher<String> notifPermission;
    private ActivityResultLauncher<String> btPermission;
    private OptionsSheet.PermissionSheetHandle activePermissionSheet;
    private Runnable pendingPermissionAction;
    private Runnable pendingOptionalAction;
    private Runnable pendingBtGrantedAction;
    private @Nullable String pendingBtSelectDeviceKey;
    private boolean inputPickerOpen;
    private boolean micWasRationaleBeforeAsk;
    private long micLaunchAtMs;

    private BroadcastReceiver doneReceiver;
    private Bundle pendingSavedState;

    @Override
    @android.annotation.SuppressLint("InlinedApi")
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        pendingSavedState = savedInstanceState != null ? new Bundle(savedInstanceState) : null;
        micPermission = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(), granted -> {
                    if (!isAdded()) return;
                    Context ctx = requireContext();
                    if (Boolean.TRUE.equals(granted)) {
                        PermissionsHelper.onPermissionGranted(
                                ctx, Manifest.permission.RECORD_AUDIO);
                        dismissActivePermissionSheet();
                        Runnable action = pendingPermissionAction;
                        pendingPermissionAction = null;
                        if (action != null) {
                            ensureOptionalPermissionsThenRun(action);
                        }
                    } else {
                        boolean permDenied = PermissionsHelper.evaluatePermanentDenialAfterResult(
                                ctx,
                                Manifest.permission.RECORD_AUDIO,
                                false,
                                micWasRationaleBeforeAsk,
                                shouldShowRequestPermissionRationale(
                                        Manifest.permission.RECORD_AUDIO),
                                SystemClock.elapsedRealtime() - micLaunchAtMs);
                        if (permDenied) {
                            if (activePermissionSheet != null) {
                                permSheetKind = "mic";
                                permSheetDenied = true;
                                activePermissionSheet.transitionToPermanentlyDenied();
                            } else {
                                showMicPermissionModal(true, pendingPermissionAction);
                            }
                        } else {
                            dismissActivePermissionSheet();
                            pendingPermissionAction = null;
                        }
                    }
                });
        notifPermission = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(), granted -> {
                    if (!isAdded()) return;
                    Context ctx = requireContext();
                    if (Boolean.TRUE.equals(granted)) {
                        PermissionsHelper.onPermissionGranted(
                                ctx, Manifest.permission.POST_NOTIFICATIONS);
                    } else {
                        PermissionsHelper.markOptionalDeclined(
                                ctx, Manifest.permission.POST_NOTIFICATIONS);
                    }
                    Runnable action = pendingOptionalAction;
                    pendingOptionalAction = null;
                    dismissActivePermissionSheet();
                    if (action != null) {
                        ensureBluetoothThenRun(action);
                    }
                });
        btPermission = registerForActivityResult(
                new ActivityResultContracts.RequestPermission(), granted -> {
                    if (!isAdded()) return;
                    Context ctx = requireContext();
                    Runnable btGrantedAction = pendingBtGrantedAction;
                    pendingBtGrantedAction = null;
                    Runnable action = pendingOptionalAction;
                    pendingOptionalAction = null;
                    if (Boolean.TRUE.equals(granted)) {
                        PermissionsHelper.onPermissionGranted(
                                ctx, Manifest.permission.BLUETOOTH_CONNECT);
                        AudioInputCatalog.get(ctx).refresh();
                        updateInputSourceChip();
                        final String savedBtKey = pendingBtSelectDeviceKey;
                        dismissActivePermissionSheet();
                        if (btGrantedAction != null) {
                            btGrantedAction.run();
                        } else if (savedBtKey != null) {
                            selectBluetoothDeviceByKey(savedBtKey);
                        }
                    } else {
                        boolean permDenied = PermissionsHelper.evaluatePermanentDenialAfterResult(
                                ctx,
                                Manifest.permission.BLUETOOTH_CONNECT,
                                false,
                                btRationaleBeforeAsk,
                                shouldShowRequestPermissionRationale(
                                        Manifest.permission.BLUETOOTH_CONNECT),
                                android.os.SystemClock.elapsedRealtime() - btAskStartedAtMs);
                        PermissionsHelper.markOptionalDeclined(
                                ctx, Manifest.permission.BLUETOOTH_CONNECT);
                        if (permDenied
                                && ("bt_select".equals(permSheetKind) || btGrantedAction != null)) {
                            if (activePermissionSheet != null
                                    && activePermissionSheet.getDialog() != null
                                    && activePermissionSheet.getDialog().isShowing()) {
                                pendingBtGrantedAction = btGrantedAction;
                                permSheetDenied = true;
                                activePermissionSheet.transitionToPermanentlyDenied();
                            } else {
                                final String savedKey = pendingBtSelectDeviceKey;
                                requestBluetoothPermissionForExplicitSelection(
                                        savedKey,
                                        btGrantedAction != null
                                                ? btGrantedAction
                                                : () -> selectBluetoothDeviceByKey(savedKey));
                            }
                        } else {
                            dismissActivePermissionSheet();
                        }
                    }
                    if (action != null) {
                        action.run();
                    }
                });
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        View view = inflater.inflate(R.layout.fragment_studio, container, false);
        compactForSmallScreens(view);
        orderEditorChips(view);
        return view;
    }

    private static void orderEditorChips(View root) {
        View strip = root.findViewById(R.id.editorStrip);
        if (!(strip instanceof ViewGroup)) return;
        ViewGroup row = ((ViewGroup) strip).getChildAt(0) instanceof ViewGroup
                ? (ViewGroup) ((ViewGroup) strip).getChildAt(0) : null;
        if (row == null) return;
        View fx = root.findViewById(R.id.btnDspFx);
        if (fx != null) {
            int gapPx = Math.round(6 * root.getResources().getDisplayMetrics().density);
            row.removeView(fx);
            if (fx.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                ((ViewGroup.MarginLayoutParams) fx.getLayoutParams()).setMarginStart(0);
            }
            row.addView(fx, 0);
            if (row.getChildCount() > 1) {
                View second = row.getChildAt(1);
                if (second.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                    ((ViewGroup.MarginLayoutParams) second.getLayoutParams()).setMarginStart(gapPx);
                }
            }
        }
        for (int id : new int[]{R.id.btnEditUndo, R.id.btnEditRedo}) {
            TextView chip = root.findViewById(id);
            if (chip == null) continue;
            CharSequence prevDesc = chip.getContentDescription();
            if (prevDesc == null || prevDesc.length() == 0) {
                CharSequence prevText = chip.getText();
                chip.setContentDescription(prevText != null && prevText.length() > 0
                        ? prevText
                        : root.getContext().getString(
                                id == R.id.btnEditUndo ? R.string.undo : R.string.redo));
            }
            chip.setText("");
            chip.setPadding(Math.round(8 * root.getResources()
                    .getDisplayMetrics().density), 0,
                    Math.round(8 * root.getResources()
                            .getDisplayMetrics().density), 0);
        }
    }

    private void compactForSmallScreens(View root) {
        int heightDp = getResources().getConfiguration().screenHeightDp;
        int widthDp = getResources().getConfiguration().screenWidthDp;
        compactScreen = heightDp < 520;
        compactFxHeight = heightDp < 600;
        boolean hasSideInspector = root.findViewById(R.id.studioSideInspector) != null;
        tightStackedFxHeight = !compactFxHeight && heightDp < 820
                && !hasSideInspector;
        compactFxCard = (heightDp < 600 || widthDp < 360)
                && !hasSideInspector;
        phoneFxCompactMode = (widthDp < 600 || heightDp < 600)
                && !hasSideInspector;
        View chrome = root.findViewById(R.id.teleChrome);
        View chromeInnerDock = root.findViewById(R.id.teleChromeInner);
        if (chrome != null && chromeInnerDock == null) {
            chrome.setBackgroundColor(0xFF14161B);
        }
        float d = getResources().getDisplayMetrics().density;
        // XML resource qualifiers (values-h560dp / values-w360dp) size the
        // compact studio; do not force fixed heights here — that clipped the
        // editorStrip off the bottom of 480x720 screens.
        teleControls = root.findViewById(R.id.teleControls);
        if (heightDp < 560) {
            if (teleControls != null) {
                teleControls.setVisibility(View.GONE);
                View localTeleTitle = root.findViewById(R.id.teleTitle);
                View.OnClickListener toggleTeleControls = v -> {
                    ViewGroup container = (telePanel instanceof ViewGroup)
                            ? (ViewGroup) telePanel
                            : (teleControls.getParent() instanceof ViewGroup
                                    ? (ViewGroup) teleControls.getParent() : null);
                    if (container != null) {
                        beginPanelTransition(container, 200L);
                    }
                    boolean nextVisible = teleControls.getVisibility() != View.VISIBLE;
                    teleControls.setVisibility(nextVisible ? View.VISIBLE : View.GONE);
                    if (localTeleTitle != null) {
                        localTeleTitle.setSelected(nextVisible);
                    }
                };
                if (localTeleTitle != null) {
                    int minTouchPx = Math.round(48 * d);
                    localTeleTitle.setMinimumHeight(minTouchPx);
                    if (localTeleTitle instanceof TextView) {
                        TextView tvTeleTitle = (TextView) localTeleTitle;
                        tvTeleTitle.setMinHeight(minTouchPx);
                        tvTeleTitle.setGravity(android.view.Gravity.CENTER_VERTICAL);
                    }
                    localTeleTitle.setSelected(teleControls.getVisibility() == View.VISIBLE);
                    androidx.core.view.ViewCompat.setAccessibilityDelegate(
                            localTeleTitle, CHECKABLE_BUTTON_DELEGATE);
                    localTeleTitle.setFocusable(true);
                    localTeleTitle.setBackgroundResource(R.drawable.ripple_rounded_10);
                    localTeleTitle.setOnClickListener(toggleTeleControls);
                    PressAnim.applySoft(localTeleTitle, 0.98f);
                } else if (chrome != null) {
                    chrome.setOnClickListener(toggleTeleControls);
                    PressAnim.applySoftWithRipple(chrome, 0.98f, R.drawable.ripple_rounded_10);
                }
            }
        }
        if (widthDp < 360) {
            View cluster = root.findViewById(R.id.studioCenterCluster);
            if (cluster != null) cluster.setVisibility(View.GONE);
            TextView localStatus = root.findViewById(R.id.statusText);
            if (localStatus != null) {
                localStatus.setMaxWidth(Math.round(104 * d));
            }
            int compactBtnPadH = Math.round(6 * d);
            int compactBtnMinW = Math.round(48 * d);
            for (int btnId : new int[]{R.id.fxToolsBtn, R.id.fxApplyBtn, R.id.fxCloseBtn}) {
                View btn = root.findViewById(btnId);
                if (btn instanceof TextView) {
                    TextView tv = (TextView) btn;
                    tv.setMinWidth(compactBtnMinW);
                    tv.setPadding(compactBtnPadH, tv.getPaddingTop(),
                            compactBtnPadH, tv.getPaddingBottom());
                    tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f);
                }
            }
            View localFxPreset = root.findViewById(R.id.fxPresetDropdown);
            if (localFxPreset instanceof TextView) {
                TextView tv = (TextView) localFxPreset;
                tv.setPadding(Math.round(8 * d), tv.getPaddingTop(),
                        Math.round(8 * d), tv.getPaddingBottom());
                tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10.5f);
            }
        }
        if (!compactScreen) return;
        View fxTitle = root.findViewById(R.id.fxTitle);
        if (fxTitle != null) fxTitle.setVisibility(View.GONE);
        View timer = root.findViewById(R.id.timerText);
        if (timer != null) {
            ViewGroup parent = (ViewGroup) timer.getParent();
            if (parent != null) {
                int idx = parent.indexOfChild(timer);
                if (idx > 0) {
                    parent.removeView(timer);
                    parent.addView(timer, idx - 1);
                }
            }
            if (timer.getLayoutParams()
                    instanceof ViewGroup.MarginLayoutParams) {
                ((ViewGroup.MarginLayoutParams) timer.getLayoutParams())
                        .topMargin = Math.round(2 * d);
            }
        }
    }

    private static void setHeight(View view, int height) {
        if (view == null || view.getLayoutParams() == null) return;
        ViewGroup.LayoutParams lp = view.getLayoutParams();
        lp.height = height;
        view.setLayoutParams(lp);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        viewAlive.set(true);
        final File sweepCacheDir = requireContext().getCacheDir();
        executeStudioIo(() -> {
            File[] cached = sweepCacheDir.listFiles();
            if (cached == null) return;
            for (File f : cached) {
                String n = f.getName();
                if (n.startsWith("takeone_fxpreview_") && n.endsWith(".wav")) {
                    // noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
        });
        timerText = v.findViewById(R.id.timerText);
        if (timerText != null) {
            float sd = Math.max(0.5f, getResources().getDisplayMetrics().scaledDensity);
            savedTimerAutoSizeMaxSp = Math.max(20, Math.round(timerText.getTextSize() / sd));
        }
        statusText = v.findViewById(R.id.statusText);
        stateLabel = v.findViewById(R.id.stateLabel);
        takeNameView = v.findViewById(R.id.takeName);
        hintText = v.findViewById(R.id.hintText);
        draftBadge = v.findViewById(R.id.draftBadge);
        formatBadge = v.findViewById(R.id.formatBadge);
        statusDot = v.findViewById(R.id.statusDot);
        waveform = v.findViewById(R.id.waveform);
        dbMeter = v.findViewById(R.id.dbMeter);
        clipBadge = v.findViewById(R.id.clipBadge);
        if (clipBadge != null) {
            ViewCompat.setAccessibilityLiveRegion(
                    clipBadge, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE);
        }
        inputSourceBtn = v.findViewById(R.id.inputSourceBtn);
        inputSourceIcon = v.findViewById(R.id.inputSourceIcon);
        inputSourceLabel = v.findViewById(R.id.inputSourceLabel);
        inputSourceRate = v.findViewById(R.id.inputSourceRate);
        inputStatusBanner = v.findViewById(R.id.inputStatusBanner);
        inputBannerText = v.findViewById(R.id.inputBannerText);
        inputBannerAction = v.findViewById(R.id.inputBannerAction);
        inputBannerDismiss = v.findViewById(R.id.inputBannerDismiss);
        setupPhase2InputUi();
        settingsRow = v.findViewById(R.id.settingsRow);
        settingsName = v.findViewById(R.id.settingsName);
        settingsSub = v.findViewById(R.id.settingsSub);
        studioBody = v.findViewById(R.id.studioBody);
        studioMainStage = v.findViewById(R.id.studioMainStage);
        studioSideInspector = v.findViewById(R.id.studioSideInspector);
        studioInspectorDivider = v.findViewById(R.id.studioInspectorDivider);
        editorConsoleDock = v.findViewById(R.id.editorConsoleDock);
        desktopInspectorToggle = v.findViewById(R.id.desktopInspectorToggle);
        if (desktopInspectorToggle != null) {
            applyExpandableToggleA11y(desktopInspectorToggle,
                    () -> studioSideInspector != null
                            && studioSideInspector.getVisibility() == View.VISIBLE);
            PressAnim.apply(desktopInspectorToggle);
            desktopInspectorToggle.setOnClickListener(view -> {
                desktopInspectorUserHidden = !desktopInspectorUserHidden;
                updateDesktopInspectorVisibility(true);
            });
        }
        if (studioBody != null && studioSideInspector != null) {
            studioBody.addOnLayoutChangeListener(
                    (view, left, top, right, bottom,
                     oldLeft, oldTop, oldRight, oldBottom) -> {
                        int newW = right - left;
                        int oldW = oldRight - oldLeft;
                        if (newW > 0 && newW != oldW) {
                            adaptDesktopInspectorWidth(newW);
                        }
                        syncDesktopTransportBarAlignment();
                    });
            if (studioMainStage != null) {
                studioMainStage.addOnLayoutChangeListener(
                        (view, left, top, right, bottom,
                         oldLeft, oldTop, oldRight, oldBottom) -> {
                            int newW = right - left;
                            int oldW = oldRight - oldLeft;
                            if (newW > 0 && newW != oldW) {
                                refreshTimerTextLayout();
                            }
                            syncDesktopTransportBarAlignment();
                        });
            }
        }
        telePanel = v.findViewById(R.id.telePanel);
        teleView = v.findViewById(R.id.teleView);
        teleToggle = v.findViewById(R.id.teleToggle);
        teleToggleIcon = v.findViewById(R.id.teleToggleIcon);
        teleState = v.findViewById(R.id.teleState);
        teleTitle = v.findViewById(R.id.teleTitle);
        teleEditBtn = v.findViewById(R.id.teleEditBtn);
        teleHideBtn = v.findViewById(R.id.teleHideBtn);
        telePauseBtn = v.findViewById(R.id.telePauseBtn);
        teleMirrorBtn = v.findViewById(R.id.teleMirrorBtn);
        teleSizeValue = v.findViewById(R.id.teleSizeValue);
        teleSpeedValue = v.findViewById(R.id.teleSpeedValue);
        teleWplValue = v.findViewById(R.id.teleWplValue);
        zoomValue = v.findViewById(R.id.zoomValue);

        preset = RecordPreset.load(requireContext());
        saveFormat = SaveFormat.load(requireContext());
        audioManager = (AudioManager) requireContext()
                .getSystemService(Context.AUDIO_SERVICE);

        View backBtn = v.findViewById(R.id.backBtn);
        if (backBtn != null) {
            backBtn.setOnClickListener(view -> onBackPressed());
            OptionsSheet.applyButtonRole(backBtn);
            PressAnim.applySoft(backBtn, 0.92f);
        }
        sidebarExpandBtn = v.findViewById(R.id.sidebarExpandBtn);
        if (sidebarExpandBtn != null) {
            OptionsSheet.applyButtonRole(sidebarExpandBtn);
            PressAnim.applySoft(sidebarExpandBtn, 0.92f);
            sidebarExpandBtn.setOnClickListener(view -> {
                if (getActivity() instanceof MainActivity) {
                    ((MainActivity) getActivity()).setLibraryCollapsed(false);
                }
            });
            if (getActivity() instanceof MainActivity) {
                MainActivity ma = (MainActivity) getActivity();
                syncSidebarToggle(ma.isTwoPane(), ma.isLibraryCollapsed());
            }
        }

        attachRenameGestures(takeNameView);
        attachRenameGestures(statusText);
        if (statusText != null) {
            statusText.setOnClickListener(view -> {
                if (pendingName != null || engine.hasSession()) {
                    showRenameModal();
                } else {
                    askForName();
                }
            });
            OptionsSheet.applyButtonRole(statusText);
        }

        settingsRow.setOnClickListener(view -> showRecordingSettings());
        OptionsSheet.applyButtonRole(settingsRow);
        // Soft variant: plain apply() resets alpha to 1 on release, which
        // would wipe the converting dim. applySoft only touches scale.
        PressAnim.applySoft(settingsRow, 0.97f);
        if (formatBadge != null) {
            formatBadge.setOnClickListener(view -> showRecordingSettings());
            PressAnim.applySoftWithRipple(formatBadge, 0.94f, R.drawable.ripple_pill_20);
        }
        teleEditBtn.setOnClickListener(view -> openTeleEditor());
        OptionsSheet.applyButtonRole(teleEditBtn);
        PressAnim.applySoft(teleEditBtn, 0.95f);
        telePauseBtn.setOnClickListener(view -> toggleTelePaused());
        OptionsSheet.applyButtonRole(telePauseBtn);
        PressAnim.applySoft(telePauseBtn, 0.95f);
        teleMirrorBtn.setOnClickListener(view -> {
            tele = TeleSettings.load(requireContext());
            TeleSettings.toggleMirror(requireContext(), !tele.mirror);
            applyTeleSettings();
            paintTeleMirror();
            PressAnim.nudge(teleMirrorBtn, 1.12f);
        });
        if (teleMirrorBtn != null) {
            androidx.core.view.ViewCompat.setAccessibilityDelegate(
                    teleMirrorBtn, CHECKABLE_BUTTON_DELEGATE);
        }
        PressAnim.applySoft(teleMirrorBtn, 0.95f);
        // Vertical drag on the waveform zooms, like a timeline in a DAW.
        waveform.setOnZoomGesture((dir, dy) -> stepZoom(dir > 0 ? 1 : -1));
        // Touching the script lets the performer scrub it by hand. The view
        // itself tracks the active drag (TeleprompterView.isDragging), so a
        // tap never pauses scrolling and auto-scroll resumes on finger lift.
        initTeleprompter();
        initTeleValueControls();

        editorStrip = v.findViewById(R.id.editorStrip);
        View chipHost = (editorConsoleDock != null && editorConsoleDock.getParent() instanceof View)
                ? (View) editorConsoleDock.getParent()
                : (editorStrip != null && editorStrip.getParent() instanceof View
                        ? (View) editorStrip.getParent() : null);
        if (chipHost != null) {
            chipHost.addOnLayoutChangeListener(
                    (view, left, top, right, bottom,
                     oldLeft, oldTop, oldRight, oldBottom) -> {
                        int newW = right - left;
                        int oldW = oldRight - oldLeft;
                        if (newW > 0 && newW != oldW) {
                            adaptEditorStripChips(newW);
                        }
                    });
        }
        btnPreviewPlay = v.findViewById(R.id.btnPreviewPlay);
        btnSelectRange = v.findViewById(R.id.btnSelectRange);
        btnReplaceSeg = v.findViewById(R.id.btnReplaceSeg);
        btnTrimCrop = v.findViewById(R.id.btnTrimCrop);
        btnCutDelete = v.findViewById(R.id.btnCutDelete);
        btnDspFx = v.findViewById(R.id.btnDspFx);
        btnEditUndo = v.findViewById(R.id.btnEditUndo);
        btnEditRedo = v.findViewById(R.id.btnEditRedo);

        fxPanel = v.findViewById(R.id.fxPanel);
        fxTitle = v.findViewById(R.id.fxTitle);
        fxPresetDropdown = v.findViewById(R.id.fxPresetDropdown);
        fxToolsBtn = v.findViewById(R.id.fxToolsBtn);
        fxCloseBtn = v.findViewById(R.id.fxCloseBtn);
        fxApplyBtn = v.findViewById(R.id.fxApplyBtn);
        fxScroll = v.findViewById(R.id.fxScroll);
        fxFadeTop = v.findViewById(R.id.fxFadeTop);
        fxFadeBottom = v.findViewById(R.id.fxFadeBottom);
        fxListContainer = v.findViewById(R.id.fxListContainer);
        fxFooter = v.findViewById(R.id.fxFooter);
        fxHint = v.findViewById(R.id.fxHint);
        if (btnPreviewPlay != null) {
            androidx.core.view.ViewCompat.setAccessibilityDelegate(
                    btnPreviewPlay, CHECKABLE_BUTTON_DELEGATE);
        }
        if (btnSelectRange != null) {
            androidx.core.view.ViewCompat.setAccessibilityDelegate(
                    btnSelectRange, CHECKABLE_BUTTON_DELEGATE);
        }
        OptionsSheet.applyButtonRole(btnReplaceSeg);
        OptionsSheet.applyButtonRole(btnTrimCrop);
        if (btnDspFx != null) {
            androidx.core.view.ViewCompat.setAccessibilityDelegate(
                    btnDspFx, CHECKABLE_BUTTON_DELEGATE);
        }
        OptionsSheet.applyButtonRole(btnEditUndo);
        OptionsSheet.applyButtonRole(btnEditRedo);
        OptionsSheet.applyButtonRole(fxPresetDropdown);
        OptionsSheet.applyButtonRole(fxToolsBtn);
        OptionsSheet.applyButtonRole(fxApplyBtn);
        OptionsSheet.applyButtonRole(fxCloseBtn);
        attachScrollFades(fxScroll, fxFadeTop, fxFadeBottom);

        dspConfig = DspChain.Config.load(requireContext());
        dspBakedToRaw = false;
        dspSubRangeBaked = false;
        lastEditWasSubRangeBake = false;
        // Undo journals are initialized after session attachment and effectiveState
        // resolution so config/layout-bucket recreates reuse the active session journal.

        if (btnCutDelete != null) {
            btnCutDelete.setVisibility(View.GONE);
        }

        // 1) "Replace" Mode Toggle Button (btnPreviewPlay):
        //    Pure toggle: pressing once selects Replace (red pill, main FAB
        //    morphs to Mic icon) and locks all other editing options; pressing
        //    again deselects Replace and re-enables the other editing options.
        if (btnPreviewPlay != null) {
            PressAnim.applySoft(btnPreviewPlay, 0.95f);
            btnPreviewPlay.setOnClickListener(view -> {
                if (fxPanelOpen) return;
                if (!ensurePausedForEditing()) return;
                stopStudioPreview();
                replaceModeArmed = !replaceModeArmed;
                if (replaceModeArmed) {
                    if (waveform != null) {
                        waveform.clearSelection();
                        waveform.setSelectionLocked(true);
                    }
                    if (fxPanelOpen) {
                        setFxPanelVisible(false);
                    }
                    RawFloatPlayer.releaseWarmSpeaker();
                    engine.warmUpMic(requireContext(), preset.audioSource,
                            engine.channels);
                } else {
                    if (waveform != null) {
                        waveform.setSelectionLocked(false);
                    }
                    RawFloatPlayer.warmUpSpeaker(engine.sessionSampleRate, engine.channels);
                    long cur = engine.cursorFrames();
                    userScrolledWhilePaused =
                            cur < engine.totalFrames() - Dsp.endToleranceFrames(engine.sessionSampleRate);
                }
                paintEditorStrip();
                paintFxPanelControls();
                syncStudioFabIcon();
            });
        }

        // 2) "Select" Button: stays labeled "Select", simply turns red when active
        //    (does NOT activate Select & Replace, and is blocked while Replace is on)
        if (btnSelectRange != null) {
            PressAnim.applySoft(btnSelectRange, 0.95f);
            btnSelectRange.setOnClickListener(view -> {
                if (replaceModeArmed) return;
                if (!ensurePausedForEditing()) return;
                stopStudioPreview();
                if (fxPanelOpen) {
                    // Select stays live in effects mode so a noise profile
                    // can be learned from a sub-range, but the handles are
                    // clamped to the frozen apply target. Tapping again puts
                    // the full target back once the sub-selection is gone.
                    if (waveform.hasSelection()) {
                        waveform.clearSelection();
                    } else {
                        waveform.selectRange(fxApplyTargetStart,
                                fxApplyTargetEnd);
                    }
                    paintEditorStrip();
                    paintFxPanelControls();
                } else {
                    waveform.toggleSelectionAtPlayhead();
                    paintEditorStrip();
                }
            });
        }

        // 3) "Select & Replace" Button: opens dedicated sub-editor configuration
        if (btnReplaceSeg != null) {
            PressAnim.applySoft(btnReplaceSeg, 0.95f);
            btnReplaceSeg.setOnClickListener(view -> {
                if (replaceModeArmed || fxPanelOpen) return;
                if (!ensurePausedForEditing()) return;
                openSelectAndReplaceSubEditor();
            });
        }

        // 4) "Trim" Button: opens stylized Keep Selected / Delete Selected popup
        if (btnTrimCrop != null) {
            PressAnim.applySoft(btnTrimCrop, 0.95f);
            btnTrimCrop.setOnClickListener(view -> {
                if (replaceModeArmed || fxPanelOpen) return;
                if (!ensurePausedForEditing()) return;
                showTrimOptionsPopup();
            });
        }

        // 5) "FX" Button: opens inline Pro FX window in place of Teleprompter
        if (btnDspFx != null) {
            PressAnim.applySoft(btnDspFx, 0.95f);
            btnDspFx.setOnClickListener(view -> {
                if (replaceModeArmed) return;
                toggleFxPanel();
            });
        }

        // 6) "Undo" & "Redo" Buttons
        if (btnEditUndo != null) {
            PressAnim.applySoft(btnEditUndo, 0.95f);
            btnEditUndo.setOnClickListener(view -> {
                if (replaceModeArmed || fxPanelOpen) return;
                if (!ensurePausedForEditing()) return;
                performStudioUndo();
            });
        }
        if (btnEditRedo != null) {
            PressAnim.applySoft(btnEditRedo, 0.95f);
            btnEditRedo.setOnClickListener(view -> {
                if (replaceModeArmed || fxPanelOpen) return;
                if (!ensurePausedForEditing()) return;
                performStudioRedo();
            });
        }

        if (fxCloseBtn != null) {
            PressAnim.applySoft(fxCloseBtn, 0.95f);
            fxCloseBtn.setOnClickListener(view -> setFxPanelVisible(false));
        }
        if (fxApplyBtn != null) {
            PressAnim.applySoft(fxApplyBtn, 0.95f);
            fxApplyBtn.setOnClickListener(view -> applyEffectsToSelection());
        }
        if (fxPresetDropdown != null) {
            PressAnim.applySoft(fxPresetDropdown, 0.95f);
            fxPresetDropdown.setOnClickListener(view -> showFxPresetsMenu());
        }
        if (fxToolsBtn != null) {
            PressAnim.applySoft(fxToolsBtn, 0.95f);
            fxToolsBtn.setOnClickListener(view -> showAnalysisToolsMenu());
        }
        waveform.setTimelineListener(new WaveformView.TimelineListener() {
            @Override
            public void onScrollStarted() {
                if (!isSessionEditable()) return;
                RawFloatPlayer.warmUpSpeaker(engine.sessionSampleRate, engine.channels);
                engine.warmUpMic(requireContext(), preset.audioSource, engine.channels);
            }

            @Override
            public void onPlayheadScrubbed(int bucketIndex, float fraction) {
                if (!isSessionEditable()) return;
                if (studioPreviewPlayer != null || fxPreviewPreparing) {
                    stopStudioPreview();
                }
                if (fxPanelOpen && fxRenderedPreviewWaveLoaded
                        && fxRenderedPreviewTotalFrames > 0) {
                    fxPreviewPlayheadFrame = Math.max(
                            fxRenderedPreviewStartFrame,
                            Math.min(fxRenderedPreviewEndFrame,
                                    Math.round(fraction * fxRenderedPreviewTotalFrames)));
                    float rStart = waveform.fxRegionStartFraction();
                    float rEnd = Math.max(rStart + 1e-5f,
                            waveform.fxRegionEndFraction());
                    float rel = Math.max(0f,
                            Math.min(1f, (fraction - rStart) / (rEnd - rStart)));
                    long rawTotal = engine.totalFrames();
                    long rawStart = Math.round(fxApplyTargetStart * rawTotal);
                    long rawEnd = Math.round(fxApplyTargetEnd * rawTotal);
                    long mappedRaw = rawStart + Math.round(rel * (rawEnd - rawStart));
                    engine.seekCursorFrame(
                            Math.max(0L, Math.min(rawTotal, mappedRaw)));
                    userScrolledWhilePaused = true;
                    timerText.setText(formatTimer(
                            fxPreviewPlayheadFrame * 1000L
                                    / Math.max(1, engine.sessionSampleRate)));
                    paintEditorStrip();
                    paintFxPanelControls();
                    return;
                }
                long totalFrames = engine.totalFrames();
                long targetFrame = Math.round(fraction * totalFrames);
                // Never disarm replaceModeArmed while scrubbing! If the user
                // enabled Replace at the end of the take and starts dragging
                // back, the initial move events are near 1.0f and must keep
                // Replace armed.
                //
                // The playhead is NEVER snapped forward here: the timer must
                // show the real scrubbed position. At low zoom a short drag
                // covers many buckets, so forcing targetFrame = totalFrames as
                // soon as the drag came within 480 frames of the end made the
                // timer jump to the whole take duration mid-scroll. Parking at
                // the end is still recognised by the 480-frame tolerance in
                // resumeTake()/syncStudioFabIcon(), which is all this flag is for.
                if (!replaceModeArmed
                        && (fraction >= 0.995f || targetFrame >= totalFrames - Dsp.endToleranceFrames(engine.sessionSampleRate))) {
                    userScrolledWhilePaused = false;
                } else {
                    userScrolledWhilePaused = true;
                }
                engine.seekCursorFrame(targetFrame);
                timerText.setText(formatTimer(engine.cursorMs()));
                paintEditorStrip();
                paintFxPanelControls();
            }

            @Override
            public void onSelectionChanged(boolean active, float startFrac, float endFrac) {
                paintEditorStrip();
                paintFxPanelControls();
            }
        });

        // Recovery (crash prompt / notification tap) or an edit punch-in:
        // a session is already attached — never show the name modal.
        Bundle args = getArguments();
        boolean attached = false;
        boolean autostart = false;
        if (args != null && args.containsKey("recover_raw")) {
            try {
                File raw = new File(args.getString("recover_raw"));
                if (raw.exists() && !engine.hasSession()) {
                    // Attach with the file's real geometry: a mono session
                    // must stay mono, or punch-in + re-save silently upmixes.
                    int attachCh = 2;
                    try {
                        FormatConverter.WavInfo ai =
                                FormatConverter.readFloatWav(raw);
                        if (ai.channels == 1 || ai.channels == 2) {
                            attachCh = ai.channels;
                        }
                    } catch (Exception ignored) {}
                    engine.attachExisting(requireContext(), raw,
                            engine.takeName != null ? engine.takeName
                                    : prettyBase(raw),
                            attachCh, RecordingEngine.payloadBytesOf(raw));
                }
                if (waveform != null && engine.hasSession()) {
                    waveform.setSampleRate(engine.sessionSampleRate);
                }
                pendingName = engine.takeName;
                autostart = args.getBoolean("autostart", false);
                editSourceId = args.getLong("edit_source_id", -1);
                editSourceTitle = args.getString("edit_source_title");
                if (editSourceId == -1 && engine.rawFile != null
                        && EditLink.matches(requireContext(),
                        engine.rawFile.getAbsolutePath())) {
                    // Killed mid-edit: re-adopt the stashed linkage so save
                    // still offers replace-vs-new for the right take.
                    editSourceId = EditLink.id(requireContext());
                    editSourceTitle = EditLink.title(requireContext());
                }
                nameAsked = true;
                attached = true;
            } catch (Exception e) {
                pendingName = null;
            }
            args.remove("recover_raw");
        }
        if (!attached && engine.hasSession()) {
            if (waveform != null) {
                waveform.setSampleRate(engine.sessionSampleRate);
            }
            pendingName = engine.takeName;
            if (engine.rawFile != null && EditLink.matches(requireContext(),
                    engine.rawFile.getAbsolutePath())) {
                editSourceId = EditLink.id(requireContext());
                editSourceTitle = EditLink.title(requireContext());
            }
            nameAsked = true;
            attached = true;
        }
        Bundle effectiveState = savedInstanceState;
        if (args != null && args.containsKey(ARG_TRANSITION_STATE)) {
            Bundle transitionState = args.getBundle(ARG_TRANSITION_STATE);
            args.remove(ARG_TRANSITION_STATE);
            if (transitionState != null) {
                if (effectiveState == null) {
                    effectiveState = transitionState;
                } else {
                    Bundle merged = new Bundle(transitionState);
                    merged.putAll(effectiveState);
                    effectiveState = merged;
                }
            }
        }
        pendingSavedState = null;
        final File takesDir = RecordingEngine.takesDir(requireContext());
        final File subUndoParent = new File(takesDir, "sub_undo");
        final String sessionUndoKey = (engine.hasSession() && engine.rawFile != null)
                ? engine.rawFile.getAbsolutePath() : null;
        boolean reusedRetainedUndo = false;
        synchronized (StudioFragment.class) {
            if (sessionUndoKey != null
                    && sessionUndoKey.equals(retainedUndoKey)
                    && retainedUndoJournal != null) {
                undoJournal = retainedUndoJournal;
                subEditorUndoJournal = retainedSubUndoJournal != null
                        ? retainedSubUndoJournal
                        : new EditEngine.UndoJournal(subUndoParent);
                retainedSubUndoJournal = subEditorUndoJournal;
                reusedRetainedUndo = true;
            }
        }
        if (!reusedRetainedUndo) {
            undoJournal = new EditEngine.UndoJournal(takesDir);
            subEditorUndoJournal = new EditEngine.UndoJournal(subUndoParent);
            boolean shouldClearStaleUndo = (!engine.hasSession() && effectiveState == null)
                    || sessionUndoKey != null;
            if (sessionUndoKey != null) {
                retainUndoJournals(sessionUndoKey, undoJournal, subEditorUndoJournal);
            } else if (effectiveState == null) {
                clearRetainedUndoJournals();
            }
            if (shouldClearStaleUndo) {
                executeStudioIo(() -> {
                    clearStaleUndoDir(new File(takesDir, ".undo"));
                    clearStaleUndoDir(new File(subUndoParent, ".undo"));
                });
            }
        }
        if (effectiveState != null && editSourceId == -1 && engine.hasSession()) {
            editSourceId = effectiveState.getLong("editSourceId", -1);
            editSourceTitle = effectiveState.getString("editSourceTitle");
        }
        boolean restoredNameDialogOpen = false;
        String restoredNameDialogDraft = null;
        boolean restoredRenameDialogOpen = false;
        String restoredRenameDialogDraft = null;
        int restoredFxInspectorIdx = -1;
        boolean restoredFxCatalogOpen = false;
        String restoredFxCatalogQuery = null;
        int restoredFxCatalogCat = 0;
        boolean restoredRecordingSettingsOpen = false;
        boolean restoredAnalysisModalOpen = false;
        String restoredAnalysisModalTitle = null;
        String restoredAnalysisModalMessage = null;
        boolean restoredAnalyzerMenuOpen = false;
        boolean restoredFxPresetOpen = false;
        boolean restoredStopModalOpen = false;
        boolean restoredTrimChoiceOpen = false;
        boolean restoredSaveChoiceOpen = false;
        boolean restoredFxDeleteAllOpen = false;
        String restoredPermSheetKind = null;
        boolean restoredPermSheetDenied = false;
        String restoredPermBtDeviceKey = null;
        boolean restoredInputPickerOpen = false;
        boolean restoredTeleControlsExpanded = false;
        int restoredFxScrollY = 0;
        boolean restoredTeleEditorOpen = false;
        String restoredTeleEditorDraft = null;
        String restoredTeleValueDialogKey = null;
        String restoredTeleValueDialogDraft = null;
        if (effectiveState != null) {
            if (effectiveState.containsKey("stu_wf_zoom")
                    || effectiveState.containsKey("stu_cursor_frame")
                    || effectiveState.containsKey("stu_playhead_frac")) {
                hasPendingWaveformRestore = true;
                pendingRestoredWfZoom = effectiveState.getFloat("stu_wf_zoom", -1f);
                pendingRestoredCursorFrame = effectiveState.getLong("stu_cursor_frame", -1L);
                pendingRestoredPlayheadFrac = effectiveState.getFloat("stu_playhead_frac", -1f);
            }
            pendingRestoreStudioPreview = effectiveState.getBoolean("stu_preview_playing", false);
            pendingRestoreStudioPreviewLiveFx = effectiveState.getBoolean("stu_preview_live_fx", false);
            restoredNameDialogOpen = effectiveState.getBoolean("stu_name_dialog_open", false);
            restoredNameDialogDraft = effectiveState.getString("stu_name_dialog_draft", null);
            restoredRenameDialogOpen = effectiveState.getBoolean("stu_rename_dialog_open", false);
            restoredRenameDialogDraft = effectiveState.getString("stu_rename_dialog_draft", null);
            restoredFxInspectorIdx = effectiveState.getInt("stu_fx_inspector_idx", -1);
            restoredFxCatalogOpen = effectiveState.getBoolean("stu_fx_catalog_open", false);
            restoredFxCatalogQuery = effectiveState.getString("stu_fx_catalog_query", null);
            restoredFxCatalogCat = effectiveState.getInt("stu_fx_catalog_cat", 0);
            restoredRecordingSettingsOpen = effectiveState.getBoolean("stu_rec_settings_open", false);
            restoredAnalysisModalOpen = effectiveState.getBoolean("stu_analysis_modal_open", false);
            restoredAnalysisModalTitle = effectiveState.getString("stu_analysis_modal_title", null);
            restoredAnalysisModalMessage = effectiveState.getString("stu_analysis_modal_message", null);
            restoredAnalyzerMenuOpen = effectiveState.getBoolean("stu_analyzer_menu_open", false);
            restoredFxPresetOpen = effectiveState.getBoolean("stu_fx_preset_open", false);
            restoredStopModalOpen = effectiveState.getBoolean("stu_stop_modal_open", false);
            restoredTrimChoiceOpen = effectiveState.getBoolean("stu_trim_choice_open", false);
            restoredSaveChoiceOpen = effectiveState.getBoolean("stu_save_choice_open", false);
            restoredFxDeleteAllOpen = effectiveState.getBoolean("stu_fx_delete_all_open", false);
            restoredPermSheetKind = effectiveState.getString("stu_perm_sheet_kind", null);
            restoredPermSheetDenied = effectiveState.getBoolean("stu_perm_sheet_denied", false);
            restoredPermBtDeviceKey = effectiveState.getString("stu_perm_bt_device_key", null);
            btRationaleBeforeAsk = effectiveState.getBoolean("stu_bt_rationale_before_ask", false);
            btAskStartedAtMs = effectiveState.getLong("stu_bt_ask_started_ms", 0L);
            micWasRationaleBeforeAsk = effectiveState.getBoolean("stu_mic_rationale_before_ask", false);
            micLaunchAtMs = effectiveState.getLong("stu_mic_launch_at_ms", 0L);
            restoredInputPickerOpen = effectiveState.getBoolean("stu_input_picker_open", false);
            restoredTeleControlsExpanded = effectiveState.getBoolean("stu_tele_controls_expanded", false);
            restoredFxScrollY = effectiveState.getInt("stu_fx_scroll_y", 0);
            restoredTeleEditorOpen = effectiveState.getBoolean("stu_tele_editor_open", false);
            restoredTeleEditorDraft = effectiveState.getString("stu_tele_editor_draft", null);
            if (effectiveState.getBoolean("stu_replacing_sel_active", false)) {
                String tailPath = effectiveState.getString("stu_replace_tail_path", null);
                if (tailPath != null && !tailPath.isEmpty()) {
                    File tailFile = new File(tailPath);
                    if (tailFile.exists()) {
                        replacingSelectionActive = true;
                        replaceSavedTailFile = tailFile;
                    }
                }
            }
            restoredTeleValueDialogKey = effectiveState.getString("stu_tv_dialog_key", null);
            restoredTeleValueDialogDraft = effectiveState.getString("stu_tv_dialog_draft", null);
            restoreFxAccordionSets(
                    effectiveState.getLongArray("stu_fx_adv_open_ids"),
                    effectiveState.getLongArray("stu_fx_compact_open_ids"));
            if (!attached) {
                String savedPendingName = effectiveState.getString("pendingName");
                if (savedPendingName != null && !savedPendingName.isEmpty()) {
                    pendingName = savedPendingName;
                    if (takeNameView != null) {
                        takeNameView.setText(pendingName);
                    }
                    if (statusText != null) {
                        statusText.setText(pendingName);
                    }
                }
                nameAsked = effectiveState.getBoolean("nameAsked", nameAsked);
            }
            desktopInspectorUserHidden = effectiveState.getBoolean(
                    "desktopInspectorUserHidden", desktopInspectorUserHidden);
        }
        restoreWaveformForAttachedSession();
        restoreEditingMode(effectiveState);

        // Snapshot the attached session size so backing out of an untouched
        // edit can skip the save nag, and park the prompter unless capture
        // is actively running.
        if (effectiveState != null && effectiveState.containsKey("stu_initial_session_bytes")) {
            initialSessionBytes = effectiveState.getLong("stu_initial_session_bytes",
                    engine.hasSession() ? engine.dataBytes : 0L);
        } else {
            initialSessionBytes = engine.hasSession() ? engine.dataBytes : 0L;
        }
        if (effectiveState != null
                && effectiveState.containsKey("telePausedState")) {
            setTelePaused(effectiveState.getBoolean(
                    "telePausedState",
                    engine.state != RecordingEngine.State.RECORDING));
        } else {
            setTelePaused(engine.state != RecordingEngine.State.RECORDING);
        }
        if (effectiveState != null && teleView != null) {
            final float savedLine = effectiveState.getFloat("teleLinePosition", 0f);
            final float savedOffset = effectiveState.getFloat("teleScrollOffset", 0f);
            if (savedLine > 0f || savedOffset > 0f) {
                teleView.post(() -> {
                    if (teleView == null) return;
                    if (savedLine > 0f) {
                        teleView.restoreLinePosition(savedLine);
                    } else {
                        teleView.setScrollOffset(savedOffset);
                    }
                });
            }
        }

        if (restoredTeleControlsExpanded && teleControls != null) {
            teleControls.setVisibility(View.VISIBLE);
            View localTeleTitle = v.findViewById(R.id.teleTitle);
            if (localTeleTitle != null) {
                localTeleTitle.setSelected(true);
            }
        }
        setEditorStripVisible(View.VISIBLE, false);
        updateDesktopInspectorVisibility(false);
        paint();
        if (restoredFxScrollY > 0 && fxScroll != null) {
            final int savedFxScrollY = restoredFxScrollY;
            fxScroll.post(() -> {
                if (fxScroll != null) {
                    fxScroll.scrollTo(0, savedFxScrollY);
                    syncScrollFades(fxScroll, fxFadeTop, fxFadeBottom);
                }
            });
        }
        handler.removeCallbacks(tick);
        handler.post(tick);
        scheduleWaveFrame();
        activity().syncFabWithEngine();

        doneReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (!RecordingService.BROADCAST_DONE.equals(intent.getAction())) return;
                boolean ok = intent.getBooleanExtra(RecordingService.EXTRA_OK, false);
                String msg = intent.getStringExtra(RecordingService.EXTRA_MESSAGE);
                String kind = intent.getStringExtra(RecordingService.EXTRA_KIND);
                onBackgroundActionDone(ok, "cancel".equals(kind), msg);
            }
        };
        try {
            IntentFilter f = new IntentFilter(RecordingService.BROADCAST_DONE);
            // Compat registration handles the API 33+ exported-flag
            // requirement on every version, killing the lint error and the
            // hand-rolled version branch.
            androidx.core.content.ContextCompat.registerReceiver(
                    requireContext(), doneReceiver, f,
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
        } catch (Exception ignored) {
            doneReceiver = null;
        }

        if (!attached && !nameAsked) {
            nameAsked = true;
            v.post(this::askForName);
        } else if (!attached && restoredNameDialogOpen && pendingName == null) {
            nameAsked = true;
            final String draft = restoredNameDialogDraft;
            v.post(() -> askForName(draft));
        } else if (attached && autostart
                && !engine.isStartingOrRecording()) {
            // Crash recovery: reopen directly in the recording state.
            v.post(() -> {
                if (!isAdded()) return;
                ensurePermissionThenStart();
            });
        }
        if (restoredTeleEditorOpen) {
            final String teleDraft = restoredTeleEditorDraft;
            v.post(() -> {
                if (!isAdded() || getView() == null) return;
                openTeleEditor(teleDraft);
            });
        }
        if (restoredRenameDialogOpen) {
            final String renameDraft = restoredRenameDialogDraft;
            v.post(() -> {
                if (!isAdded() || getView() == null) return;
                showRenameModal(renameDraft);
            });
        }
        final String tvDialogKey = restoredTeleValueDialogKey;
        final String tvDialogDraft = restoredTeleValueDialogDraft;
        if (restoredFxInspectorIdx >= 0) {
            final int slotIdx = restoredFxInspectorIdx;
            v.post(() -> {
                if (!isAdded() || getView() == null || dspConfig == null) return;
                if (slotIdx >= 0 && slotIdx < dspConfig.slots.size()) {
                    showEffectDetailModal(dspConfig.slots.get(slotIdx));
                    if (tvDialogKey != null && tvDialogKey.startsWith("fx_modal:")) {
                        restoreTeleValueDialog(tvDialogKey, tvDialogDraft);
                    }
                }
            });
        } else if (restoredFxCatalogOpen) {
            final String catalogQuery = restoredFxCatalogQuery;
            final int catalogCat = restoredFxCatalogCat;
            v.post(() -> {
                if (!isAdded() || getView() == null) return;
                showAddEffectSearchDialog(catalogQuery, catalogCat);
            });
        } else if (restoredAnalysisModalOpen
                && restoredAnalysisModalTitle != null
                && restoredAnalysisModalMessage != null) {
            final String analysisTitle = restoredAnalysisModalTitle;
            final String analysisMsg = restoredAnalysisModalMessage;
            v.post(() -> {
                if (!isAdded() || getView() == null) return;
                showAnalysisSummary(analysisTitle, analysisMsg);
            });
        } else if (restoredRecordingSettingsOpen) {
            v.post(() -> {
                if (!isAdded() || getView() == null) return;
                showRecordingSettings();
            });
        } else if (restoredAnalyzerMenuOpen) {
            v.post(() -> {
                if (!isAdded() || getView() == null) return;
                showAnalysisToolsMenu();
            });
        } else if (restoredFxPresetOpen) {
            v.post(() -> {
                if (!isAdded() || getView() == null || dspConfig == null) return;
                showFxPresetsMenu();
            });
        } else if (restoredStopModalOpen) {
            v.post(() -> {
                if (!isAdded() || getView() == null || !engine.hasSession()) return;
                continueStopAfterPause();
            });
        } else if (restoredTrimChoiceOpen) {
            v.post(() -> {
                if (!isAdded() || getView() == null || !engine.hasSession()) return;
                showTrimOptionsPopup();
            });
        } else if (restoredSaveChoiceOpen) {
            v.post(() -> {
                if (!isAdded() || getView() == null || !engine.hasSession()) return;
                if (editSourceId != -1) {
                    askEditChoiceUpFront(editSourceId, editSourceTitle);
                }
            });
        } else if (restoredFxDeleteAllOpen) {
            v.post(() -> {
                if (!isAdded() || getView() == null || dspConfig == null
                        || dspConfig.slots.isEmpty()) return;
                showFxDeleteAllConfirm();
            });
        }
        if (restoredInputPickerOpen) {
            v.post(() -> {
                if (!isAdded() || getView() == null) return;
                openInputPickerSheet();
            });
        }
        if (restoredPermSheetKind != null) {
            permSheetKind = restoredPermSheetKind;
            permSheetDenied = restoredPermSheetDenied;
            if (restoredPermBtDeviceKey != null) {
                pendingBtSelectDeviceKey = restoredPermBtDeviceKey;
            }
            final String pKind = restoredPermSheetKind;
            final String pBtKey = restoredPermBtDeviceKey;
            v.post(() -> {
                if (!isAdded() || getView() == null) return;
                if (!pKind.equals(permSheetKind) || activePermissionSheet != null) return;
                boolean curDenied = permSheetDenied;
                if ("mic".equals(pKind)) {
                    showMicPermissionModal(curDenied, this::beginCapture);
                } else if ("notif".equals(pKind)) {
                    ensureOptionalPermissionsThenRun(this::beginCapture);
                } else if ("bt".equals(pKind)) {
                    ensureBluetoothThenRun(this::beginCapture);
                } else if ("bt_select".equals(pKind)) {
                    requestBluetoothPermissionForExplicitSelection(
                            pBtKey, () -> selectBluetoothDeviceByKey(pBtKey));
                } else if ("restricted".equals(pKind)) {
                    OptionsSheet.PermissionConfig rCfg = curDenied
                            ? PermissionsHelper.buildMicInUseRestrictionConfig(
                                    requireContext(), () -> activePermissionSheet = null)
                            : PermissionsHelper.buildActiveCallRestrictionConfig(
                                    requireContext(), () -> activePermissionSheet = null);
                    showRestrictionModal(rCfg, curDenied);
                }
            });
        } else if (restoredPermBtDeviceKey != null) {
            pendingBtSelectDeviceKey = restoredPermBtDeviceKey;
        }
        if (tvDialogKey != null && !tvDialogKey.startsWith("fx_modal:")) {
            v.post(() -> {
                if (!isAdded() || getView() == null) return;
                restoreTeleValueDialog(tvDialogKey, tvDialogDraft);
            });
        }
    }

    static final String ARG_TRANSITION_STATE = "__transition_state";

    void setPendingTransitionState(@Nullable Bundle state) {
        if (state == null) return;
        Bundle args = getArguments();
        if (args == null) {
            args = new Bundle();
            setArguments(args);
        }
        args.putBundle(ARG_TRANSITION_STATE, new Bundle(state));
    }

    Bundle captureTransitionState() {
        if (getView() == null && pendingSavedState != null) {
            return new Bundle(pendingSavedState);
        }
        if (engine != null && engine.hasSession() && engine.rawFile != null && undoJournal != null) {
            retainUndoJournals(engine.rawFile.getAbsolutePath(), undoJournal, subEditorUndoJournal);
        }
        Bundle out = new Bundle();
        try {
            onSaveInstanceState(out);
        } catch (Exception ignored) {
            out.putLong("editSourceId", editSourceId);
            out.putString("editSourceTitle", editSourceTitle);
            out.putLong("stu_initial_session_bytes", initialSessionBytes);
            out.putBoolean("fxPanelOpen", fxPanelOpen);
            out.putBoolean("fxEverOpened", fxEverOpened);
            out.putBoolean("replaceModeArmed", replaceModeArmed);
            out.putBoolean("inSelectAndReplaceEditor", inSelectAndReplaceEditor);
            out.putBoolean("userScrolledWhilePaused", userScrolledWhilePaused);
            out.putBoolean("dspBakedToRaw", dspBakedToRaw);
            out.putBoolean("dspSubRangeBaked", dspSubRangeBaked);
            out.putBoolean("lastEditWasSubRangeBake", lastEditWasSubRangeBake);
            out.putBoolean("fxTargetHasSelection", fxApplyTargetHasSelection);
            out.putFloat("fxTargetStart", fxApplyTargetStart);
            out.putFloat("fxTargetEnd", fxApplyTargetEnd);
            out.putString("pendingName", pendingName);
            out.putBoolean("nameAsked", nameAsked);
            out.putBoolean("desktopInspectorUserHidden", desktopInspectorUserHidden);
            out.putBoolean("stu_name_dialog_open", nameDialogOpen);
            String liveDraft = activeNameDialogInput != null
                    ? activeNameDialogInput.getText().toString() : nameDialogDraft;
            if (liveDraft != null) {
                out.putString("stu_name_dialog_draft", liveDraft);
            }
            out.putBoolean("stu_rename_dialog_open", renameDialogOpen);
            String liveRenameDraft = activeRenameDialogInput != null
                    ? activeRenameDialogInput.getText().toString() : renameDialogDraft;
            if (liveRenameDraft != null) {
                out.putString("stu_rename_dialog_draft", liveRenameDraft);
            }
            out.putInt("stu_fx_inspector_idx", fxInspectorSlotIdx);
            out.putBoolean("stu_fx_catalog_open", fxCatalogOpen);
            out.putInt("stu_fx_catalog_cat", fxCatalogCategoryIdx);
            String liveCatalogQuery = activeFxCatalogSearchInput != null
                    ? activeFxCatalogSearchInput.getText().toString() : fxCatalogQuery;
            if (liveCatalogQuery != null) {
                out.putString("stu_fx_catalog_query", liveCatalogQuery);
            }
            saveTeleValueDialogState(out);
            out.putBoolean("stu_analysis_modal_open", analysisModalOpen);
            if (analysisModalOpen) {
                if (analysisModalTitle != null) {
                    out.putString("stu_analysis_modal_title", analysisModalTitle);
                }
                if (analysisModalMessage != null) {
                    out.putString("stu_analysis_modal_message", analysisModalMessage);
                }
            }
            out.putBoolean("stu_rec_settings_open", recordingSettingsOpen);
            out.putBoolean("stu_analyzer_menu_open", analyzerMenuOpen);
            out.putBoolean("stu_fx_preset_open", fxPresetMenuOpen);
            out.putBoolean("stu_stop_modal_open", stopModalOpen);
            out.putBoolean("stu_trim_choice_open", trimChoiceOpen);
            out.putBoolean("stu_save_choice_open", saveChoiceOpen);
            out.putBoolean("stu_fx_delete_all_open", fxDeleteAllOpen);
            if (permSheetKind != null) {
                out.putString("stu_perm_sheet_kind", permSheetKind);
                out.putBoolean("stu_perm_sheet_denied", permSheetDenied);
            }
            if (pendingBtSelectDeviceKey != null) {
                out.putString("stu_perm_bt_device_key", pendingBtSelectDeviceKey);
            }
            out.putBoolean("stu_bt_rationale_before_ask", btRationaleBeforeAsk);
            out.putLong("stu_bt_ask_started_ms", btAskStartedAtMs);
            out.putBoolean("stu_mic_rationale_before_ask", micWasRationaleBeforeAsk);
            out.putLong("stu_mic_launch_at_ms", micLaunchAtMs);
            out.putBoolean("stu_input_picker_open", inputPickerOpen);
            out.putBoolean("stu_tele_controls_expanded",
                    teleControls != null && teleControls.getVisibility() == View.VISIBLE);
            out.putInt("stu_fx_scroll_y", fxScroll != null ? fxScroll.getScrollY() : 0);
            boolean teleEditorOrConfirmOpen = teleEditorOpen || TeleDialogs.isDiscardConfirmOpen();
            out.putBoolean("stu_tele_editor_open", teleEditorOrConfirmOpen);
            String liveTeleDraft = captureTeleEditorDraft();
            if (liveTeleDraft == null && TeleDialogs.isDiscardConfirmOpen()) {
                liveTeleDraft = TeleDialogs.getPendingScript();
            }
            if (teleEditorOrConfirmOpen && liveTeleDraft != null) {
                out.putString("stu_tele_editor_draft", liveTeleDraft);
            }
            out.putBoolean("stu_replacing_sel_active", replacingSelectionActive);
            if (replaceSavedTailFile != null) {
                out.putString("stu_replace_tail_path", replaceSavedTailFile.getAbsolutePath());
            }
            saveFxAccordionSets(out);
            if (waveform != null) {
                out.putFloat("stu_wf_zoom", waveform.getZoom());
                out.putFloat("stu_playhead_frac", waveform.playheadFraction());
                if (waveform.hasSelection()) {
                    out.putBoolean("selActive", true);
                    out.putFloat("selStart", waveform.selectionStartFraction());
                    out.putFloat("selEnd", waveform.selectionEndFraction());
                }
                waveform.saveSubEditorState(out);
            }
            if (engine != null && engine.hasSession()) {
                out.putLong("stu_cursor_frame", engine.cursorFrames());
            }
            boolean previewPlaying = studioPreviewPlayer != null || previewWasPlayingBeforePause;
            out.putBoolean("stu_preview_playing", previewPlaying);
            out.putBoolean("stu_preview_live_fx",
                    studioPreviewPlayer != null ? previewPlaysLiveFx : previewWasLiveFxBeforePause);
            if (teleView != null) {
                out.putFloat("teleScrollOffset", teleView.scrollOffset());
                out.putFloat("teleLinePosition", teleView.linePosition());
                out.putBoolean("telePausedState", telePaused);
            }
        }
        return out;
    }

    private void saveFxAccordionSets(@NonNull Bundle outState) {
        if (!fxAdvancedOpen.isEmpty()) {
            long[] advIds = new long[fxAdvancedOpen.size()];
            int idx = 0;
            for (DspChain.EffectSlot slot : fxAdvancedOpen) {
                if (slot != null) advIds[idx++] = slot.instanceId;
            }
            if (idx > 0) {
                outState.putLongArray("stu_fx_adv_open_ids",
                        idx == advIds.length ? advIds : java.util.Arrays.copyOf(advIds, idx));
            }
        }
        if (!fxCompactOptionsOpen.isEmpty()) {
            long[] cmpIds = new long[fxCompactOptionsOpen.size()];
            int idx = 0;
            for (DspChain.EffectSlot slot : fxCompactOptionsOpen) {
                if (slot != null) cmpIds[idx++] = slot.instanceId;
            }
            if (idx > 0) {
                outState.putLongArray("stu_fx_compact_open_ids",
                        idx == cmpIds.length ? cmpIds : java.util.Arrays.copyOf(cmpIds, idx));
            }
        }
    }

    private void restoreFxAccordionSets(@Nullable long[] advIds, @Nullable long[] cmpIds) {
        fxAdvancedOpen.clear();
        fxCompactOptionsOpen.clear();
        if (dspConfig == null || dspConfig.slots == null || dspConfig.slots.isEmpty()) return;
        if (advIds != null && advIds.length > 0) {
            for (DspChain.EffectSlot slot : dspConfig.slots) {
                for (long id : advIds) {
                    if (slot.instanceId == id) {
                        fxAdvancedOpen.add(slot);
                        break;
                    }
                }
            }
        }
        if (cmpIds != null && cmpIds.length > 0) {
            for (DspChain.EffectSlot slot : dspConfig.slots) {
                for (long id : cmpIds) {
                    if (slot.instanceId == id) {
                        fxCompactOptionsOpen.add(slot);
                        break;
                    }
                }
            }
        }
    }

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        if (engine != null && engine.hasSession() && engine.rawFile != null && undoJournal != null) {
            retainUndoJournals(engine.rawFile.getAbsolutePath(), undoJournal, subEditorUndoJournal);
        }
        outState.putLong("editSourceId", editSourceId);
        outState.putString("editSourceTitle", editSourceTitle);
        outState.putLong("stu_initial_session_bytes", initialSessionBytes);
        outState.putBoolean("fxPanelOpen", fxPanelOpen);
        outState.putBoolean("fxEverOpened", fxEverOpened);
        outState.putBoolean("replaceModeArmed", replaceModeArmed);
        outState.putBoolean("inSelectAndReplaceEditor", inSelectAndReplaceEditor);
        outState.putBoolean("userScrolledWhilePaused", userScrolledWhilePaused);
        outState.putBoolean("dspBakedToRaw", dspBakedToRaw);
        outState.putBoolean("dspSubRangeBaked", dspSubRangeBaked);
        outState.putBoolean("lastEditWasSubRangeBake", lastEditWasSubRangeBake);
        outState.putBoolean("fxTargetHasSelection", fxApplyTargetHasSelection);
        outState.putFloat("fxTargetStart", fxApplyTargetStart);
        outState.putFloat("fxTargetEnd", fxApplyTargetEnd);
        outState.putString("pendingName", pendingName);
        outState.putBoolean("nameAsked", nameAsked);
        outState.putBoolean("desktopInspectorUserHidden", desktopInspectorUserHidden);
        outState.putBoolean("stu_name_dialog_open", nameDialogOpen);
        String liveDraft = activeNameDialogInput != null
                ? activeNameDialogInput.getText().toString() : nameDialogDraft;
        if (liveDraft != null) {
            outState.putString("stu_name_dialog_draft", liveDraft);
        }
        outState.putBoolean("stu_rename_dialog_open", renameDialogOpen);
        String liveRenameDraft = activeRenameDialogInput != null
                ? activeRenameDialogInput.getText().toString() : renameDialogDraft;
        if (liveRenameDraft != null) {
            outState.putString("stu_rename_dialog_draft", liveRenameDraft);
        }
        outState.putInt("stu_fx_inspector_idx", fxInspectorSlotIdx);
        outState.putBoolean("stu_fx_catalog_open", fxCatalogOpen);
        outState.putInt("stu_fx_catalog_cat", fxCatalogCategoryIdx);
        String liveCatalogQuery = activeFxCatalogSearchInput != null
                ? activeFxCatalogSearchInput.getText().toString() : fxCatalogQuery;
        if (liveCatalogQuery != null) {
            outState.putString("stu_fx_catalog_query", liveCatalogQuery);
        }
        saveTeleValueDialogState(outState);
        outState.putBoolean("stu_analysis_modal_open", analysisModalOpen);
        if (analysisModalOpen) {
            if (analysisModalTitle != null) {
                outState.putString("stu_analysis_modal_title", analysisModalTitle);
            }
            if (analysisModalMessage != null) {
                outState.putString("stu_analysis_modal_message", analysisModalMessage);
            }
        }
        outState.putBoolean("stu_rec_settings_open", recordingSettingsOpen);
        outState.putBoolean("stu_analyzer_menu_open", analyzerMenuOpen);
        outState.putBoolean("stu_fx_preset_open", fxPresetMenuOpen);
        outState.putBoolean("stu_stop_modal_open", stopModalOpen);
        outState.putBoolean("stu_trim_choice_open", trimChoiceOpen);
        outState.putBoolean("stu_save_choice_open", saveChoiceOpen);
        outState.putBoolean("stu_fx_delete_all_open", fxDeleteAllOpen);
        if (permSheetKind != null) {
            outState.putString("stu_perm_sheet_kind", permSheetKind);
            outState.putBoolean("stu_perm_sheet_denied", permSheetDenied);
        }
        if (pendingBtSelectDeviceKey != null) {
            outState.putString("stu_perm_bt_device_key", pendingBtSelectDeviceKey);
        }
        outState.putBoolean("stu_bt_rationale_before_ask", btRationaleBeforeAsk);
        outState.putLong("stu_bt_ask_started_ms", btAskStartedAtMs);
        outState.putBoolean("stu_mic_rationale_before_ask", micWasRationaleBeforeAsk);
        outState.putLong("stu_mic_launch_at_ms", micLaunchAtMs);
        outState.putBoolean("stu_input_picker_open", inputPickerOpen);
        outState.putBoolean("stu_tele_controls_expanded",
                teleControls != null && teleControls.getVisibility() == View.VISIBLE);
        outState.putInt("stu_fx_scroll_y", fxScroll != null ? fxScroll.getScrollY() : 0);
        boolean teleEditorOrConfirmOpen = teleEditorOpen || TeleDialogs.isDiscardConfirmOpen();
        outState.putBoolean("stu_tele_editor_open", teleEditorOrConfirmOpen);
        String liveTeleDraft = captureTeleEditorDraft();
        if (liveTeleDraft == null && TeleDialogs.isDiscardConfirmOpen()) {
            liveTeleDraft = TeleDialogs.getPendingScript();
        }
        if (teleEditorOrConfirmOpen && liveTeleDraft != null) {
            outState.putString("stu_tele_editor_draft", liveTeleDraft);
        }
        outState.putBoolean("stu_replacing_sel_active", replacingSelectionActive);
        if (replaceSavedTailFile != null) {
            outState.putString("stu_replace_tail_path", replaceSavedTailFile.getAbsolutePath());
        }
        saveFxAccordionSets(outState);
        if (waveform != null) {
            outState.putFloat("stu_wf_zoom", waveform.getZoom());
            outState.putFloat("stu_playhead_frac", waveform.playheadFraction());
            if (waveform.hasSelection()) {
                outState.putBoolean("selActive", true);
                outState.putFloat("selStart", waveform.selectionStartFraction());
                outState.putFloat("selEnd", waveform.selectionEndFraction());
            }
            waveform.saveSubEditorState(outState);
        }
        if (engine != null && engine.hasSession()) {
            outState.putLong("stu_cursor_frame", engine.cursorFrames());
        }
        boolean previewPlaying = studioPreviewPlayer != null || previewWasPlayingBeforePause;
        outState.putBoolean("stu_preview_playing", previewPlaying);
        outState.putBoolean("stu_preview_live_fx",
                studioPreviewPlayer != null ? previewPlaysLiveFx : previewWasLiveFxBeforePause);
        if (teleView != null) {
            outState.putFloat("teleScrollOffset", teleView.scrollOffset());
            outState.putFloat("teleLinePosition", teleView.linePosition());
            outState.putBoolean("telePausedState", telePaused);
        }
    }

    /**
     * Puts the editor back into the mode the user was in before a rotation.
     * The engine session survives the configuration change, but the fragment
     * is recreated, so every mode flag has to travel in the saved state.
     */
    private void restoreEditingMode(@Nullable Bundle state) {
        if (state == null || waveform == null) return;
        boolean savedInspectorHidden = state.getBoolean(
                "desktopInspectorUserHidden", desktopInspectorUserHidden);
        desktopInspectorUserHidden = savedInspectorHidden;
        boolean fxWasOpen = state.getBoolean("fxPanelOpen", false);
        fxEverOpened = state.getBoolean("fxEverOpened", false) || fxWasOpen;
        boolean selActive = state.getBoolean("selActive", false);
        float selStart = state.getFloat("selStart", 0f);
        float selEnd = state.getFloat("selEnd", 1f);

        dspBakedToRaw = state.getBoolean("dspBakedToRaw", false);
        dspSubRangeBaked = state.getBoolean("dspSubRangeBaked", false);
        lastEditWasSubRangeBake =
                state.getBoolean("lastEditWasSubRangeBake", false);

        if (state.getBoolean("inSelectAndReplaceEditor", false)
                && engine.isInSubSession()) {
            inSelectAndReplaceEditor = true;
            waveform.restoreSubEditorState(state);
        }

        replaceModeArmed = state.getBoolean("replaceModeArmed", false);
        if (replaceModeArmed) {
            waveform.clearSelection();
            waveform.setSelectionLocked(true);
        }
        userScrolledWhilePaused =
                state.getBoolean("userScrolledWhilePaused", false);

        // Ranges need buckets. The attached take loads in the background, so
        // finish the restore from that callback instead of losing the mode.
        if ((fxWasOpen || selActive) && waveform.historyCount() <= 1) {
            pendingModeRestore = state;
            paintEditorStrip();
            updateDesktopInspectorVisibility(false);
            return;
        }

        if (fxWasOpen) {
            float ts = state.getFloat("fxTargetStart", 0f);
            float te = state.getFloat("fxTargetEnd", 1f);
            if (te <= ts) {
                ts = 0f;
                te = 1f;
            }
            fxApplyTargetStart = ts;
            fxApplyTargetEnd = te;
            fxApplyTargetHasSelection = true;
            // Bounds first: selectRange and the handle drags are clamped to
            // this region for the whole lifetime of the mode.
            waveform.setFxRegionBounds(ts, te);
            waveform.selectRange(ts, te);
            fxPanelOpen = false;
            setFxPanelVisible(true);
            if (selActive) {
                waveform.selectRange(selStart, selEnd);
            }
        } else if (selActive) {
            waveform.selectRange(selStart, selEnd);
        }

        desktopInspectorUserHidden = savedInspectorHidden;
        pendingModeRestore = null;
        paintEditorStrip();
        paintFxPanelControls();
        updateDesktopInspectorVisibility(false);
    }

    @Override
    @android.annotation.SuppressLint("InlinedApi")
    public void onResume() {
        super.onResume();
        previewWasPlayingBeforePause = false;
        previewWasLiveFxBeforePause = false;
        handler.removeCallbacks(tick);
        handler.post(tick);
        // Clear stale frame/timing baselines after a background/notification
        // re-entry: without this the first VSYNC/tick step uses a multi-minute
        // delta and both teleprompter and waveform appear to speed up briefly.
        lastTeleAdvanceMs = 0L;
        lastTeleFrameNanos = 0L;
        RecordingEngine.get().resetLiveInterpolation();
        lastPushedCursorFrame = -1L;
        if (engine.state == RecordingEngine.State.RECORDING && waveform != null) {
            waveform.setSampleRate(engine.sessionSampleRate);
            RecordingEngine.LivePeaksSnapshot snap = engine.snapshotLivePeaks();
            if (snap != null && snap.overviewCount > 0) {
                waveform.adoptLivePeaksSnapshot(snap);
            } else if (engine.rawFile != null && engine.rawFile.exists()) {
                waveform.backfillLiveGapFromWav(engine.rawFile, engine.cursorFrames());
            }
        }
        scheduleWaveFrame();
        if (!telePaused) scheduleTeleFrame();
        paint();
        activity().syncFabWithEngine();
        if (isAdded()) {
            Context resumeCtx = requireContext();
            if (HardwareApiManager.sdkInt() >= 31) {
                if (PermissionsHelper.hasBluetoothConnectPermission(resumeCtx)) {
                    PermissionsHelper.onPermissionGranted(
                            resumeCtx, Manifest.permission.BLUETOOTH_CONNECT);
                    Runnable btAct = pendingBtGrantedAction;
                    pendingBtGrantedAction = null;
                    String savedBtKey = pendingBtSelectDeviceKey;
                    pendingBtSelectDeviceKey = null;
                    if ("bt".equals(permSheetKind) || "bt_select".equals(permSheetKind)) {
                        dismissActivePermissionSheet();
                    }
                    AudioInputCatalog.get(resumeCtx).refresh();
                    updateInputSourceChip();
                    if (btAct != null) {
                        btAct.run();
                    } else if (savedBtKey != null) {
                        selectBluetoothDeviceByKey(savedBtKey);
                    }
                } else if ((pendingBtGrantedAction != null || pendingBtSelectDeviceKey != null)
                        && activePermissionSheet == null) {
                    pendingBtGrantedAction = null;
                    pendingBtSelectDeviceKey = null;
                }
            }
        }
        if (pendingPermissionAction != null && isAdded()) {
            Context ctx = requireContext();
            if (PermissionsHelper.hasMicPermission(ctx)) {
                PermissionsHelper.onPermissionGranted(
                        ctx, Manifest.permission.RECORD_AUDIO);
                dismissActivePermissionSheet();
                Runnable act = pendingPermissionAction;
                pendingPermissionAction = null;
                OptionsSheet.showTopPopup(ctx, ctx.getString(R.string.mic_ready));
                ensureOptionalPermissionsThenRun(act);
            } else if (activePermissionSheet == null) {
                pendingPermissionAction = null;
            }
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        previewWasPlayingBeforePause = (studioPreviewPlayer != null);
        previewWasLiveFxBeforePause = previewPlaysLiveFx;
        stopStudioPreview();
        RawFloatPlayer.releaseWarmSpeaker();
        handler.removeCallbacks(tick);
        cancelWaveFrame();
        cancelTeleFrame();
        persistTeleScript();
    }

    @Override
    public void onDestroyView() {
        viewAlive.set(false);
        handler.removeCallbacksAndMessages(null);
        cancelWaveFrame();
        cancelTeleFrame();
        stopDotPulse();
        if (zoomAnimator != null) {
            zoomAnimator.cancel();
            zoomAnimator = null;
        }
        cancelActiveFxPreview();
        discardRenderedFxPreview();
        stopStudioPreview();
        RawFloatPlayer.releaseWarmSpeaker();
        if (engine != null && engine.hasSession() && engine.rawFile != null && undoJournal != null) {
            retainUndoJournals(engine.rawFile.getAbsolutePath(), undoJournal, subEditorUndoJournal);
        }
        if (activeNameDialog != null) {
            if (activeNameDialogInput != null) {
                nameDialogDraft = activeNameDialogInput.getText().toString();
            }
            dismissingNameDialogForDestroy = true;
            try { activeNameDialog.dismiss(); } catch (Exception ignored) {}
            activeNameDialog = null;
            activeNameDialogInput = null;
            dismissingNameDialogForDestroy = false;
        }
        if (activeRenameDialog != null) {
            if (activeRenameDialogInput != null) {
                renameDialogDraft = activeRenameDialogInput.getText().toString();
            }
            dismissingRenameDialogForDestroy = true;
            try { activeRenameDialog.dismiss(); } catch (Exception ignored) {}
            activeRenameDialog = null;
            activeRenameDialogInput = null;
            dismissingRenameDialogForDestroy = false;
        }
        if (activeTeleEditorDialog != null || TeleDialogs.isDiscardConfirmOpen()) {
            String liveTeleDraft = captureTeleEditorDraft();
            if (liveTeleDraft == null && TeleDialogs.isDiscardConfirmOpen()) {
                liveTeleDraft = TeleDialogs.getPendingScript();
                teleEditorOpen = true;
            }
            if (liveTeleDraft != null) {
                teleEditorDraft = liveTeleDraft;
            }
            dismissingTeleEditorForDestroy = true;
            if (activeTeleEditorDialog != null) {
                try { activeTeleEditorDialog.dismiss(); } catch (Exception ignored) {}
                activeTeleEditorDialog = null;
            }
            TeleDialogs.dismissOpenDialogs();
            dismissingTeleEditorForDestroy = false;
        }
        pendingModeRestore = null;
        persistTeleScript();
        // Never abort here: the take keeps recording in the background via
        // the foreground service when the user leaves the studio.
        try {
            if (doneReceiver != null) requireContext().unregisterReceiver(doneReceiver);
        } catch (Exception ignored) {}
        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).setTransportBarHorizontalOffset(0f);
        }
        studioBody = null;
        studioMainStage = null;
        studioSideInspector = null;
        studioInspectorDivider = null;
        editorConsoleDock = null;
        desktopInspectorToggle = null;
        fxScroll = null;
        teleControls = null;
        fxFadeTop = null;
        fxFadeBottom = null;
        compactFxLayoutApplied = false;
        lastCompactFxHeader = null;
        lastCompactEditorChips = null;
        if (activeProgressDialog != null) {
            try { activeProgressDialog.dismiss(); } catch (Exception ignored) {}
            activeProgressDialog = null;
        }
        TeleValue openTv = findOpenTeleValue();
        if (openTv != null && openTv.getStateKey() != null) {
            savedTeleValueDialogKey = openTv.getStateKey();
            savedTeleValueDialogDraft = openTv.getKeyboardDialogDraft();
        } else {
            savedTeleValueDialogKey = null;
            savedTeleValueDialogDraft = null;
        }
        trackedTeleValues.clear();
        if (activeFxCatalogSearchInput != null) {
            fxCatalogQuery = activeFxCatalogSearchInput.getText().toString();
        }
        if (activeModalDialog != null) {
            dismissingModalForDestroy = true;
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
            activeFxCatalogSearchInput = null;
            dismissingModalForDestroy = false;
        }
        if (activePermissionSheet != null) {
            dismissingModalForDestroy = true;
            try { activePermissionSheet.dismiss(); } catch (Exception ignored) {}
            activePermissionSheet = null;
            dismissingModalForDestroy = false;
        }
        Context appCtxDestroy = getContext() != null
                ? getContext().getApplicationContext() : null;
        if (appCtxDestroy != null && catalogListener != null) {
            try {
                AudioInputCatalog.get(appCtxDestroy).removeListener(catalogListener);
            } catch (Exception ignored) {}
        }
        catalogListener = null;
        if (appCtxDestroy != null && studioProListener != null) {
            try {
                ProEntitlementManager.get(appCtxDestroy).removeListener(studioProListener);
            } catch (Exception ignored) {}
        }
        studioProListener = null;
        if (engine != null) {
            engine.setRoutingFallbackListener(null);
        }
        inputSourceBtn = null;
        inputSourceIcon = null;
        inputSourceLabel = null;
        inputSourceRate = null;
        if (clipBadge != null) {
            clipBadge.animate().withEndAction(null).cancel();
        }
        if (inputStatusBanner != null) {
            inputStatusBanner.animate().withEndAction(null).cancel();
        }
        clipBadge = null;
        clipBadgeHiding = false;
        inputStatusBanner = null;
        bannerHiding = false;
        inputBannerText = null;
        inputBannerAction = null;
        inputBannerDismiss = null;
        pendingPostCancelAction = null;
        pendingPermissionAction = null;
        pendingOptionalAction = null;
        pendingBtGrantedAction = null;
        doneReceiver = null;
        super.onDestroyView();
    }

    @Override
    public void onDestroy() {
        fxPreviewExecutor.shutdownNow();
        studioIoExec.shutdown();
        super.onDestroy();
    }

    private static void clearStaleUndoDir(File undoDir) {
        if (undoDir == null || !undoDir.isDirectory()) return;
        File[] children = undoDir.listFiles();
        if (children == null) return;
        for (File child : children) {
            if (child != null && child.isFile()) {
                // noinspection ResultOfMethodCallIgnored
                child.delete();
            }
        }
    }

    // ---- entry: name first, never auto-record ----

    private void askForName() {
        askForName(null);
    }

    private void askForName(@Nullable String initialDraft) {
        if (!isAdded() || getView() == null) return;
        if (engine.hasSession()) return;
        if (activeNameDialog != null && activeNameDialog.isShowing()) return;
        final Context ctx = requireContext();
        final String initial = initialDraft != null ? initialDraft : nextTakeName();
        namingModalOpen = true;
        nameDialogOpen = true;
        nameDialogDraft = initial;

        android.app.Dialog dialog = new android.app.Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_input, null);
        dialog.setContentView(root);

        ((TextView) root.findViewById(R.id.dialogTitle))
                .setText(getString(R.string.name_take_title));
        android.widget.EditText input = root.findViewById(R.id.dialogInput);
        TextView error = root.findViewById(R.id.dialogError);
        input.setText(initial);
        input.setHint(ctx.getString(R.string.rename_hint));
        try {
            input.setSelection(input.getText().length());
        } catch (Exception ignored) {}
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                nameDialogDraft = s != null ? s.toString() : "";
            }
        });

        TextView cancel = root.findViewById(R.id.dialogCancel);
        TextView save = root.findViewById(R.id.dialogSave);
        cancel.setText(ctx.getString(R.string.cancel));
        save.setText(getString(R.string.name_take_save));
        OptionsSheet.applyButtonRole(cancel);
        OptionsSheet.applyButtonRole(save);
        PressAnim.apply(cancel);
        PressAnim.apply(save);

        final boolean[] settled = {false};
        Runnable hideKb = () -> {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
            }
        };
        cancel.setOnClickListener(v -> {
            hideKb.run();
            settled[0] = true;
            namingModalOpen = false;
            nameDialogOpen = false;
            nameDialogDraft = null;
            dialog.dismiss();
            if (!isAdded()) return;
            if (!engine.hasSession() && pendingName == null) {
                activity().exitStudio();
            }
        });
        dialog.setOnCancelListener(d -> {
            if (settled[0] || dismissingNameDialogForDestroy) return;
            namingModalOpen = false;
            nameDialogOpen = false;
            nameDialogDraft = null;
            if (!isAdded()) return;
            if (!engine.hasSession() && pendingName == null) {
                activity().exitStudio();
            }
        });
        dialog.setOnDismissListener(d -> {
            if (activeNameDialog == dialog) {
                activeNameDialog = null;
                activeNameDialogInput = null;
            }
            if (!dismissingNameDialogForDestroy) {
                namingModalOpen = false;
                nameDialogOpen = false;
            }
        });
        save.setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            if (text.isEmpty()) {
                String errMsg = ctx.getString(R.string.rename_empty_error);
                boolean wasVisible = error.getVisibility() == View.VISIBLE;
                error.setText(errMsg);
                error.setVisibility(View.VISIBLE);
                if (wasVisible) error.announceForAccessibility(errMsg);
                ObjectAnimator.ofFloat(input, View.TRANSLATION_X,
                        0f, -12f, 12f, -8f, 8f, -4f, 4f, 0f).setDuration(300L).start();
                return;
            }
            hideKb.run();
            settled[0] = true;
            namingModalOpen = false;
            nameDialogOpen = false;
            nameDialogDraft = null;
            dialog.dismiss();
            pendingName = RecordingEngine.sanitize(text);
            paint();
            activity().syncFabWithEngine();
        });

        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
            w.setWindowAnimations(R.style.ModalAnim);
            w.setDimAmount(PaneModalHelper.MODAL_DIM_AMOUNT);
            w.setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                            | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        PaneModalHelper.centerOverPane(dialog, getActivity(), R.id.studioContainer, false);
        activeNameDialog = dialog;
        activeNameDialogInput = input;
        dialog.show();
        input.post(() -> {
            input.requestFocus();
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    private void showRenameModal() {
        showRenameModal(null);
    }

    private void showRenameModal(@Nullable String initialDraft) {
        if (!isAdded() || getView() == null) return;
        if (engine.isStartingOrRecording()) {
            Toast.makeText(requireContext(), R.string.studio_recording_hint,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (activeRenameDialog != null && activeRenameDialog.isShowing()) return;
        final Context ctx = requireContext();
        String cur = engine.hasSession() && engine.takeName != null
                ? engine.takeName : pendingName;
        if (cur == null) cur = nextTakeName();
        final String current = cur;
        final String initial = initialDraft != null ? initialDraft : current;
        renameDialogOpen = true;
        renameDialogDraft = initial;

        android.app.Dialog dialog = new android.app.Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_input, null);
        dialog.setContentView(root);

        ((TextView) root.findViewById(R.id.dialogTitle))
                .setText(getString(R.string.rename_title));
        android.widget.EditText input = root.findViewById(R.id.dialogInput);
        TextView error = root.findViewById(R.id.dialogError);
        input.setText(initial);
        input.setHint(ctx.getString(R.string.rename_hint));
        try {
            input.setSelection(input.getText().length());
        } catch (Exception ignored) {}
        input.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {}
            @Override public void afterTextChanged(android.text.Editable s) {
                renameDialogDraft = s != null ? s.toString() : "";
            }
        });

        TextView cancel = root.findViewById(R.id.dialogCancel);
        TextView save = root.findViewById(R.id.dialogSave);
        cancel.setText(ctx.getString(R.string.cancel));
        save.setText(getString(R.string.rename_save));
        OptionsSheet.applyButtonRole(cancel);
        OptionsSheet.applyButtonRole(save);
        PressAnim.apply(cancel);
        PressAnim.apply(save);

        final boolean[] settled = {false};
        Runnable hideKb = () -> {
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
            }
        };
        cancel.setOnClickListener(v -> {
            hideKb.run();
            settled[0] = true;
            renameDialogOpen = false;
            renameDialogDraft = null;
            dialog.dismiss();
        });
        dialog.setOnCancelListener(d -> {
            if (settled[0] || dismissingRenameDialogForDestroy) return;
            renameDialogOpen = false;
            renameDialogDraft = null;
        });
        dialog.setOnDismissListener(d -> {
            if (activeRenameDialog == dialog) {
                activeRenameDialog = null;
                activeRenameDialogInput = null;
            }
            if (!dismissingRenameDialogForDestroy) {
                renameDialogOpen = false;
                renameDialogDraft = null;
            }
        });
        save.setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            if (text.isEmpty()) {
                String errMsg = ctx.getString(R.string.rename_empty_error);
                boolean wasVisible = error.getVisibility() == View.VISIBLE;
                error.setText(errMsg);
                error.setVisibility(View.VISIBLE);
                if (wasVisible) error.announceForAccessibility(errMsg);
                ObjectAnimator.ofFloat(input, View.TRANSLATION_X,
                        0f, -12f, 12f, -8f, 8f, -4f, 4f, 0f).setDuration(300L).start();
                return;
            }
            if (text.equals(current.trim())) {
                String errMsg = ctx.getString(R.string.rename_same_error);
                boolean wasVisible = error.getVisibility() == View.VISIBLE;
                error.setText(errMsg);
                error.setVisibility(View.VISIBLE);
                if (wasVisible) error.announceForAccessibility(errMsg);
                ObjectAnimator.ofFloat(input, View.TRANSLATION_X,
                        0f, -12f, 12f, -8f, 8f, -4f, 4f, 0f).setDuration(300L).start();
                return;
            }
            hideKb.run();
            settled[0] = true;
            renameDialogOpen = false;
            renameDialogDraft = null;
            dialog.dismiss();

            final String clean = RecordingEngine.sanitize(text);
            if (!engine.hasSession()) {
                pendingName = clean;
                paint();
                return;
            }
            if (studioIoBusy) return;
            final Context appCtx = requireContext().getApplicationContext();
            final long srcId = editSourceId;
            studioIoBusy = true;
            if (!executeStudioIo(() -> {
                Exception err = null;
                String newName = clean;
                try {
                    engine.renameSession(appCtx, clean);
                    newName = engine.takeName;
                    if (srcId != -1 && engine.rawFile != null) {
                        EditLink.save(appCtx, srcId,
                                clean, engine.rawFile.getAbsolutePath());
                    }
                } catch (Exception e) {
                    err = e;
                }
                final Exception finalErr = err;
                final String finalName = newName;
                completionHandler.post(() -> {
                    releaseStudioIoAndDrain();
                    if (!isAdded() || getView() == null) return;
                    if (finalErr != null) {
                        Toast.makeText(requireContext(),
                                R.string.rename_failed_msg, Toast.LENGTH_SHORT).show();
                    } else {
                        pendingName = finalName;
                        if (srcId != -1) {
                            editSourceTitle = clean;
                        }
                        paint();
                    }
                });
            })) {
                releaseStudioIoAndDrain();
            }
        });

        android.view.Window w = dialog.getWindow();
        if (w != null) {
            w.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(
                    android.graphics.Color.TRANSPARENT));
            w.setWindowAnimations(R.style.ModalAnim);
            w.setDimAmount(PaneModalHelper.MODAL_DIM_AMOUNT);
            w.setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                            | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        PaneModalHelper.centerOverPane(dialog, getActivity(), R.id.studioContainer, false);
        activeRenameDialog = dialog;
        activeRenameDialogInput = input;
        dialog.show();
        input.post(() -> {
            input.requestFocus();
            android.view.inputmethod.InputMethodManager imm =
                    (android.view.inputmethod.InputMethodManager)
                            ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) {
                imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT);
            }
        });
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private void attachRenameGestures(View target) {
        if (target == null) return;
        final GestureDetector gd = new GestureDetector(requireContext(),
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDoubleTap(MotionEvent e) {
                        if (pendingName != null || engine.hasSession()) showRenameModal();
                        else askForName();
                        return true;
                    }

                    @Override
                    public void onLongPress(MotionEvent e) {
                        try {
                            if (pendingName != null || engine.hasSession()) {
                                showRenameModal();
                            } else {
                                askForName();
                            }
                        } catch (Exception ignored) {}
                    }
                });
        target.setOnTouchListener((view, event) -> {
            gd.onTouchEvent(event);
            return true;
        });
    }

    // ---- unified recording settings: presets + format toggles ----

    private int presetIcon(RecordPreset p) {
        switch (p) {
            case PODCAST: return R.drawable.ic_sliders;
            case MUSIC: return R.drawable.ic_wave;
            default: return R.drawable.ic_mic;
        }
    }

    private void showRecordingSettings() {
        if (!isAdded()) return;
        OptionsSheet.SettingsState state = new OptionsSheet.SettingsState() {
            @Override
            public List<OptionsSheet.Item> presets() {
                List<OptionsSheet.Item> items = new ArrayList<>();
                for (RecordPreset p : RecordPreset.all()) {
                    final RecordPreset pick = p;
                    items.add(OptionsSheet.Item.detail(
                            presetIcon(p),
                            getString(p.titleRes), getString(p.subRes),
                            p == preset,
                            () -> {
                                // NEW-06 fix: lock preset changes whenever
                                // recording OR when an attached session
                                // already holds recorded audio on disk
                                // (whose channel geometry is fixed).
                                if (inFlightStart
                                        || engine.isStartingOrRecording()
                                        || engine.isInSubSession()
                                        || (engine.hasSession()
                                        && engine.dataBytes > 0)) {
                                    try {
                                        if (PressAnim.areAnimatorsEnabled(requireContext())) {
                                            PressAnim.nudge(settingsRow, 1.02f);
                                        }
                                        OptionsSheet.showResult(requireContext(), false,
                                                getString(R.string.preset_locked_title), null, null);
                                    } catch (Exception ignored) {}
                                    return;
                                }
                                preset = pick;
                                preset.save(requireContext());
                                syncEmptySessionChannelsIfNeeded();
                                paint();
                                if (settingsRow != null
                                        && PressAnim.areAnimatorsEnabled(requireContext())) {
                                    PressAnim.nudge(settingsRow, 1.04f);
                                }
                            }));
                }
                return items;
            }

            @Override
            public List<OptionsSheet.Chip> formats() {
                Context ctx = requireContext();
                boolean isPro = ProEntitlementManager.get(ctx).isPro();
                AudioInputCatalog cat = AudioInputCatalog.get(ctx);
                int activeRate = (engine != null && engine.hasSession() && (engine.dataBytes > 0 || engine.isInSubSession()))
                        ? engine.sessionSampleRate
                        : cat.getEffectiveSessionSampleRate(isPro);
                int activeCh = (engine != null && engine.hasSession() && (engine.dataBytes > 0 || engine.isInSubSession()))
                        ? Math.max(1, engine.channels)
                        : (cat.getEffectiveInputChannelMode(isPro) == AudioInputDevice.InputChannelMode.AUTO_STEREO
                                ? preset.channels : 1);
                List<OptionsSheet.Chip> chips = new ArrayList<>();
                for (SaveFormat f : SaveFormat.values()) {
                    if (!f.available(ctx)) continue;
                    final SaveFormat pick = f;
                    String label = f == SaveFormat.AUTO
                            ? getString(R.string.save_auto)
                            : chipLabel(f);
                    // Size is resolved against AUTO so the Auto chip shows
                    // what it will actually produce, and re-read on every
                    // preset change so mono/stereo estimates stay honest.
                    SaveFormat shown = f == SaveFormat.AUTO ? f.effective(preset)
                            : f;
                    chips.add(OptionsSheet.Chip.of(label,
                            shown.sizePerMinuteLabel(ctx, preset, activeRate, activeCh),
                            f == saveFormat,
                            () -> {
                                if (saving) {
                                    try {
                                        Toast.makeText(requireContext(),
                                                R.string.save_locked,
                                                Toast.LENGTH_SHORT).show();
                                    } catch (Exception ignored) {}
                                    return;
                                }
                                saveFormat = pick;
                                saveFormat.save(requireContext());
                                if (engine.hasSession()) {
                                    executeStudioIo(() -> {
                                        try { engine.abortStreaming(); } catch (Exception ignored) {}
                                    });
                                }
                                paint();
                            }));
                }
                return chips;
            }

            @Override
            public String formatHint() {
                return getString(R.string.save_auto_sub) + " • "
                        + TakeSaver.labelFor(preset, SaveFormat.AUTO);
            }
        };
        if (activeModalDialog != null) {
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
        }
        fxInspectorSlotIdx = -1;
        fxCatalogOpen = false;
        analysisModalOpen = false;
        analyzerMenuOpen = false;
        fxPresetMenuOpen = false;
        stopModalOpen = false;
        trimChoiceOpen = false;
        saveChoiceOpen = false;
        fxDeleteAllOpen = false;
        recordingSettingsOpen = true;
        OptionsSheet.setAnchorView(getView());
        android.app.Dialog dialog = OptionsSheet.showRecordingSettings(requireContext(),
                getString(R.string.settings_title),
                getString(R.string.preset_title), micCapabilityLine(),
                getString(R.string.settings_format), state,
                getString(R.string.settings_done));
        activeModalDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeModalDialog == d) {
                activeModalDialog = null;
            }
            if (!dismissingModalForDestroy && viewAlive.get()) {
                recordingSettingsOpen = false;
            }
        });
    }

    /** Short chip text: "M4A", "WAV 16", "WAV 24", "AMR", "FLAC", … */
    private String chipLabel(SaveFormat f) {
        switch (f) {
            case WAV16: return "WAV 16";
            case WAV24: return "WAV 24";
            case WAV32: return "WAV 32";
            default: return TakeSaver.labelFor(preset, f);
        }
    }

    private String micCapabilityLine() {
        Context ctx = getContext();
        if (ctx != null) {
            boolean isPro = ProEntitlementManager.get(ctx).isPro();
            AudioInputCatalog cat = AudioInputCatalog.get(ctx);
            AudioInputDevice sel = cat.getSelectedDeviceForCapture(isPro);
            android.media.AudioDeviceInfo routed = engine != null
                    ? engine.getActiveRoutedDevice() : null;
            String routedName = extractRoutedDeviceName(routed);
            String devName;
            if (routedName != null) {
                devName = routedName;
            } else if (isPro && sel != null && !sel.isAutoDefault()
                    && sel.displayName != null && !sel.displayName.isEmpty()) {
                devName = sel.displayName;
            } else {
                devName = getString(R.string.input_default_name);
            }
            int sr = (engine != null && engine.hasSession() && (engine.dataBytes > 0 || engine.isInSubSession()))
                    ? engine.sessionSampleRate
                    : cat.getEffectiveSessionSampleRate(isPro);
            String rateShort = InputPickerSheet.formatSampleRateShort(sr);
            android.text.BidiFormatter bidi = android.text.BidiFormatter.getInstance();
            if (isPro && routed != null && routedName != null) {
                String catTag = categoryTagForRoutedDevice(ctx, routed,
                        sel != null ? sel.category : AudioInputDevice.Category.AUTO_DEFAULT);
                if (!catTag.equalsIgnoreCase(devName)) {
                    return getString(R.string.input_active_badge_pro_fmt,
                            bidi.unicodeWrap(catTag), bidi.unicodeWrap(devName), rateShort);
                }
            }
            return getString(R.string.input_active_badge_fmt, bidi.unicodeWrap(devName), rateShort);
        }
        int n = MicSupport.physicalMicCount(audioManager);
        if (n >= 2) return getString(R.string.mic_stereo_ok, n);
        if (n == 1) return getString(R.string.mic_mono_only);
        return getString(R.string.mic_unknown);
    }

    // ---- teleprompter ----

    private void initTeleprompter() {
        tele = TeleSettings.load(requireContext());
        String savedScript = loadTeleScript();
        teleView.setScript(savedScript);
        // A4-10: the header title only ever updated on an explicit edit, so
        // reopening the studio showed a stale/empty title.
        if (teleTitle != null) {
            teleTitle.setText(scriptNameOf(requireContext(), savedScript));
        }
        applyTeleSettings();
        // The control chrome overlays the top of the panel: keep the reading
        // centre in the middle of the visible area, not the middle of the
        // view, as the chrome height settles.
        if (telePanel != null) {
            telePanel.addOnLayoutChangeListener(
                    (v, left, top, right, bottom,
                     oldLeft, oldTop, oldRight, oldBottom) -> {
                        int panelW = right - left;
                        if (panelW > 0) {
                            applyWideTeleprompterConstraints(panelW);
                        }
                    });
            View teleChrome = telePanel.findViewById(R.id.teleChrome);
            if (teleChrome != null) {
                teleChrome.addOnLayoutChangeListener(
                        (v, left, top, right, bottom,
                         oldLeft, oldTop, oldRight, oldBottom) -> {
                            if (teleView != null && bottom > 0) {
                                int chromeBottom = Math.max(bottom, bottom - top);
                                teleView.setCenterShiftPx(chromeBottom / 2f);
                                teleView.setTopInsetPx(chromeBottom);
                            }
                        });
            }
        }
        if (fxPanel != null) {
            fxPanel.addOnLayoutChangeListener(
                    (v, left, top, right, bottom,
                     oldLeft, oldTop, oldRight, oldBottom) -> {
                        int newW = right - left;
                        int oldW = oldRight - oldLeft;
                        if (newW <= 0 || newW == oldW) return;
                        applyWideFxRackConstraints(newW);
                        if (fxPanelOpen && lastBuiltWideFxCard != isWideFxCardWidth(newW)) {
                            fxPanel.post(this::rebuildFxRackList);
                        }
                    });
        }
        // On by default: a performer opening the studio wants the script,
        // not an empty recorder.
        setTeleprompterVisible(true);
        scriptPicker = registerForActivityResult(
                new ActivityResultContracts.OpenDocument(), uri -> {
                    if (uri == null || !isAdded()) return;
                    final Context appCtx = requireContext().getApplicationContext();
                    executeStudioIo(() -> {
                        final ScriptImporter.Result r = ScriptImporter.read(
                                appCtx, uri);
                        handler.post(() -> {
                            if (!isAdded() || getView() == null) return;
                            Context ctx = requireContext();
                            if (!r.ok()) {
                                Toast.makeText(ctx,
                                        getString(R.string.tele_import_failed),
                                        Toast.LENGTH_LONG).show();
                                return;
                            }
                            String importedScriptName = scriptNameOf(ctx, r.text);
                            boolean editorOpen = TeleDialogs.applyImported(
                                    ctx, r.text,
                                    importedScriptName,
                                    tele != null ? tele.wordsPerMinute : 120);
                            teleView.setScript(r.text);
                            teleTitle.setText(importedScriptName);
                            String stored = loadTeleScript();
                            if (editorOpen) {
                                // The editor's Save is the commit path; nothing is
                                // persisted until the user saves.
                                Toast.makeText(ctx,
                                        R.string.tele_import_in_editor,
                                        Toast.LENGTH_SHORT).show();
                            } else if (stored == null || stored.trim().isEmpty()) {
                                persistTeleScript(r.text);
                                Toast.makeText(ctx,
                                        getString(R.string.tele_imported,
                                                importedScriptName,
                                                TeleMath.wordCount(r.text)),
                                        Toast.LENGTH_SHORT).show();
                            } else {
                                final String imported = r.text;
                                if (activeModalDialog != null) {
                                    try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
                                    activeModalDialog = null;
                                }
                                OptionsSheet.setAnchorView(getView());
                                android.app.Dialog dialog = OptionsSheet.showConfirm(
                                        ctx,
                                        getString(R.string.tele_import_replace_title),
                                        getString(R.string.tele_import_replace_msg),
                                        getString(R.string.tele_import_replace_ok),
                                        R.drawable.ic_tele_edit,
                                        false,
                                        () -> persistTeleScript(imported));
                                activeModalDialog = dialog;
                                if (dialog != null) {
                                    dialog.setOnDismissListener(d -> {
                                        if (activeModalDialog == d) activeModalDialog = null;
                                    });
                                }
                            }
                        });
                    });
                });
    }

    private static String scriptNameOf(Context ctx, String text) {
        String first = "";
        if (text != null) {
            for (String line : text.split("\n")) {
                String t = line.trim();
                if (!t.isEmpty()) {
                    first = t;
                    break;
                }
            }
        }
        if (first.isEmpty()) return ctx.getString(R.string.tele_script_default_title);
        return first.length() > 28 ? first.substring(0, 28) + "…" : first;
    }

    /** Pushes settings into the view, applying the words-per-line clamp. */
    private void applyTeleSettings() {
        if (tele == null || teleView == null || getView() == null) return;
        float density = getResources().getDisplayMetrics().density;
        teleView.setTextSizePx(tele.textSizeSp * density);
        teleView.setWordsPerLine(tele.wordsPerLine);
        teleView.setMirror(tele.mirror);
    }

    private void setTeleprompterVisible(boolean visible) {
        if (telePanel == null) return;
        // Teleprompter is always present unless the inline FX screen is open.
        boolean showTele = visible || !fxPanelOpen;
        int targetVis = showTele ? View.VISIBLE : View.GONE;
        boolean changed = telePanel.getVisibility() != targetVis;
        if (changed && telePanel.isLaidOut() && telePanel.getParent() instanceof ViewGroup) {
            beginPanelTransition((ViewGroup) telePanel.getParent(), 200L);
        }
        telePanel.setVisibility(targetVis);
        setTeleActive(showTele);
        updateDesktopInspectorVisibility(changed && telePanel.isLaidOut());
    }

    private void applyWideTeleprompterConstraints(int panelWidthPx) {
        if (telePanel == null || !isAdded() || panelWidthPx <= 0) return;
        View chrome = telePanel.findViewById(R.id.teleChrome);
        View chromeInner = telePanel.findViewById(R.id.teleChromeInner);
        float dens = getResources().getDisplayMetrics().density;
        if (chromeInner != null) {
            ViewGroup.LayoutParams dlp = chromeInner.getLayoutParams();
            if (dlp != null) {
                int targetDockW;
                if (studioSideInspector != null) {
                    targetDockW = ViewGroup.LayoutParams.MATCH_PARENT;
                } else {
                    int maxDockPx = Math.round(520 * dens);
                    targetDockW = Math.min(panelWidthPx - Math.round(28 * dens), maxDockPx);
                }
                if ((targetDockW == ViewGroup.LayoutParams.MATCH_PARENT || targetDockW > 0)
                        && dlp.width != targetDockW) {
                    dlp.width = targetDockW;
                    chromeInner.setLayoutParams(dlp);
                }
            }
        }
        if (teleView != null) {
            if (chrome != null) {
                int chromeBottom = Math.max(chrome.getBottom(), chrome.getHeight());
                teleView.setCenterShiftPx(chromeBottom / 2f);
                teleView.setTopInsetPx(chromeBottom);
            }
            int sidePad;
            if (studioSideInspector != null) {
                sidePad = 0;
            } else {
                int maxReadPx = Math.round(640 * dens);
                sidePad = panelWidthPx > maxReadPx ? (panelWidthPx - maxReadPx) / 2 : 0;
            }
            if (teleView.getPaddingLeft() != sidePad || teleView.getPaddingRight() != sidePad) {
                teleView.setPadding(sidePad, teleView.getPaddingTop(), sidePad, teleView.getPaddingBottom());
            }
        }
    }

    private void adaptDesktopInspectorWidth(int studioBodyWidthPx) {
        if (studioSideInspector == null || !isAdded() || studioBodyWidthPx <= 0) return;
        float dens = getResources().getDisplayMetrics().density;
        float bodyWidthDp = studioBodyWidthPx / Math.max(0.5f, dens);
        int targetDp;
        if (bodyWidthDp >= 1150f) {
            targetDp = 540;
        } else if (bodyWidthDp >= 860f) {
            targetDp = 480;
        } else {
            targetDp = 420;
        }
        int minStagePx = Math.round(340 * dens);
        int maxSafeInspectorPx = Math.max(Math.round(280 * dens), studioBodyWidthPx - minStagePx);
        int targetPx = Math.min(Math.round(targetDp * dens), maxSafeInspectorPx);
        ViewGroup.LayoutParams lp = studioSideInspector.getLayoutParams();
        if (lp != null && lp.width != targetPx) {
            lp.width = targetPx;
            studioSideInspector.setLayoutParams(lp);
        }
    }

    private void adaptEditorStripChips(int availableWidthPx) {
        if (editorStrip == null || !isAdded() || availableWidthPx <= 0) return;
        float dens = Math.max(0.5f, getResources().getDisplayMetrics().density);
        float availDp = availableWidthPx / dens;
        boolean compact = availDp < 440f;
        if (lastCompactEditorChips != null && lastCompactEditorChips == compact) return;
        lastCompactEditorChips = compact;

        int padL = Math.round((compact ? 7f : (studioSideInspector != null ? 11f : 10f)) * dens);
        int padR = Math.round((compact ? 8f : (studioSideInspector != null ? 12f : 11f)) * dens);
        int iconPad = Math.round((compact ? 3f : 5f) * dens);
        int gapPx = Math.round((compact ? 4f : (studioSideInspector != null ? 8f : 6f)) * dens);
        float textSp = compact ? 10f : (studioSideInspector != null ? 11.5f : 11f);

        TextView[] textChips = {btnDspFx, btnPreviewPlay, btnSelectRange, btnReplaceSeg, btnTrimCrop};
        for (int i = 0; i < textChips.length; i++) {
            TextView chip = textChips[i];
            if (chip == null) continue;
            chip.setPaddingRelative(padL, chip.getPaddingTop(), padR, chip.getPaddingBottom());
            chip.setCompoundDrawablePadding(iconPad);
            chip.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, textSp);
            if (chip.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) chip.getLayoutParams();
                int targetStart = (i == 0) ? 0 : gapPx;
                if (mlp.getMarginStart() != targetStart) {
                    mlp.setMarginStart(targetStart);
                    chip.setLayoutParams(mlp);
                }
            }
        }
        for (TextView iconChip : new TextView[]{btnEditUndo, btnEditRedo}) {
            if (iconChip == null) continue;
            if (iconChip.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) iconChip.getLayoutParams();
                if (mlp.getMarginStart() != gapPx) {
                    mlp.setMarginStart(gapPx);
                    iconChip.setLayoutParams(mlp);
                }
            }
        }
    }

    private void applyTimerFixedSizeSp(float sp) {
        if (timerText == null) return;
        TextViewCompat.setAutoSizeTextTypeWithDefaults(
                timerText, TextViewCompat.AUTO_SIZE_TEXT_TYPE_NONE);
        timerText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, sp);
    }

    private void restoreTimerAutoSize() {
        if (timerText == null) return;
        int maxSp = Math.max(20, savedTimerAutoSizeMaxSp);
        int minSp = Math.min(18, Math.max(12, maxSp - 2));
        TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                timerText, minSp, maxSp, 2, android.util.TypedValue.COMPLEX_UNIT_SP);
    }

    private void refreshTimerTextLayout() {
        if (timerText == null || !isAdded()) return;
        timerText.post(() -> {
            if (timerText == null || !isAdded()) return;
            CharSequence cur = timerText.getText();
            if (cur != null) {
                timerText.setText(cur);
            }
            timerText.requestLayout();
            timerText.invalidate();
        });
    }

    private void updateDesktopInspectorVisibility(boolean animate) {
        if (studioSideInspector == null) return;
        boolean hasContent = fxPanelOpen
                || (telePanel != null && telePanel.getVisibility() == View.VISIBLE);
        boolean shouldShow = !desktopInspectorUserHidden && hasContent;
        desktopInspectorShowing = shouldShow;
        int targetVis = shouldShow ? View.VISIBLE : View.GONE;
        boolean changed = studioSideInspector.getVisibility() != targetVis
                || (studioInspectorDivider != null
                        && studioInspectorDivider.getVisibility() != targetVis);
        Runnable settleCallback = () -> {
            refreshTimerTextLayout();
            syncDesktopTransportBarAlignment(false);
        };
        if (changed && animate && studioBody instanceof ViewGroup) {
            beginPanelTransition((ViewGroup) studioBody, 220L, settleCallback);
        }
        studioSideInspector.setVisibility(targetVis);
        if (studioInspectorDivider != null) {
            studioInspectorDivider.setVisibility(targetVis);
        }
        updateDesktopInspectorToggleUi(shouldShow);
        syncDesktopTransportBarAlignment(animate && changed);
        if (studioBody != null) {
            studioBody.post(settleCallback);
        } else {
            settleCallback.run();
        }
    }

    private void syncDesktopTransportBarAlignment() {
        syncDesktopTransportBarAlignment(false);
    }

    private void syncDesktopTransportBarAlignment(boolean animate) {
        if (!(getActivity() instanceof MainActivity)) return;
        MainActivity act = (MainActivity) getActivity();
        if (studioBody == null || studioMainStage == null || studioSideInspector == null) {
            act.setTransportBarHorizontalOffset(0f, animate);
            return;
        }
        if (!desktopInspectorShowing) {
            act.setTransportBarHorizontalOffset(0f, animate);
            return;
        }
        int bodyW = studioBody.getWidth();
        if (bodyW <= 0) return;
        int stageW = studioMainStage.getWidth();
        if (stageW > 0 && stageW < bodyW - 4) {
            float stageCenterX = studioMainStage.getLeft() + stageW / 2f;
            float bodyCenterX = bodyW / 2f;
            act.setTransportBarHorizontalOffset(stageCenterX - bodyCenterX, animate);
            return;
        }
        // Fallback before layout settles: estimate stage center from inspector width
        int inspectorW = studioSideInspector.getWidth();
        if (inspectorW <= 0 && studioSideInspector.getLayoutParams() != null) {
            inspectorW = studioSideInspector.getLayoutParams().width;
        }
        if (inspectorW > 0 && inspectorW < bodyW) {
            boolean isRtl = studioBody.getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
            float sign = isRtl ? 1f : -1f;
            act.setTransportBarHorizontalOffset(sign * (inspectorW / 2f), animate);
        }
    }

    private void updateDesktopInspectorToggleUi(boolean inspectorVisible) {
        if (desktopInspectorToggle == null) return;
        desktopInspectorToggle.setText(inspectorVisible ? R.string.studio_hide_panel : R.string.studio_inspector);
        desktopInspectorToggle.setBackgroundResource(inspectorVisible
                ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
        desktopInspectorToggle.setTextColor(inspectorVisible ? 0xFFFFFFFF : 0xFF98A2B3);
        androidx.core.view.ViewCompat.setStateDescription(desktopInspectorToggle,
                inspectorVisible ? getString(R.string.a11y_expanded)
                        : getString(R.string.a11y_collapsed));
    }

    private void setEditorStripVisible(int visibility, boolean animate) {
        if (editorStrip == null) return;
        boolean stripChanged = editorStrip.getVisibility() != visibility;
        boolean dockChanged = editorConsoleDock != null
                && editorConsoleDock.getVisibility() != visibility;
        if ((stripChanged || dockChanged) && animate) {
            View parent = editorConsoleDock != null
                    ? (editorConsoleDock.getParent() instanceof View ? (View) editorConsoleDock.getParent() : null)
                    : (editorStrip.getParent() instanceof View ? (View) editorStrip.getParent() : null);
            if (parent instanceof ViewGroup) {
                beginPanelTransition((ViewGroup) parent, 180L);
            }
        }
        editorStrip.setVisibility(visibility);
        if (editorConsoleDock != null) {
            editorConsoleDock.setVisibility(visibility);
        }
        if (visibility == View.VISIBLE) {
            View chipHost = (editorConsoleDock != null && editorConsoleDock.getParent() instanceof View)
                    ? (View) editorConsoleDock.getParent()
                    : (editorStrip.getParent() instanceof View ? (View) editorStrip.getParent() : null);
            int hostW = chipHost != null ? chipHost.getWidth() : 0;
            if (hostW > 0) adaptEditorStripChips(hostW);
        }
    }

    private void toggleTeleprompter() {
        // Teleprompter is permanently visible when not in the FX screen; if FX is
        // open, switching back restores the teleprompter.
        if (fxPanelOpen) {
            setFxPanelVisible(false);
        } else {
            setTeleprompterVisible(true);
        }
    }

    private void setTeleActive(boolean active) {
        if (teleToggle != null) {
            teleToggle.setBackgroundResource(active
                    ? R.drawable.bg_chip_selected : R.drawable.bg_search);
        }
        if (teleToggleIcon != null) {
            float targetIconAlpha = active ? 1f : 0.55f;
            if (Math.abs(teleToggleIcon.getAlpha() - targetIconAlpha) > 0.01f) {
                teleToggleIcon.animate().cancel();
                teleToggleIcon.animate()
                        .alpha(targetIconAlpha)
                        .setDuration(180L)
                        .setInterpolator(STUDIO_EASE_OUT)
                        .start();
            }
        }
        if (teleState != null) {
            teleState.setText(active ? R.string.tele_hide_short : R.string.tele_show);
        }
    }

    @Nullable
    private String captureTeleEditorDraft() {
        if (activeTeleEditorDialog != null) {
            View v = activeTeleEditorDialog.findViewById(R.id.teleEditorInput);
            if (v instanceof android.widget.EditText) {
                CharSequence text = ((android.widget.EditText) v).getText();
                return text != null ? text.toString() : "";
            }
        }
        return teleEditorDraft;
    }

    private void openTeleEditor() {
        openTeleEditor(null);
    }

    private void openTeleEditor(@Nullable String initialDraft) {
        if (!isAdded()) return;
        teleEditorOpen = true;
        teleEditorDraft = null;
        activeTeleEditorDialog = TeleDialogs.showEditor(requireContext(), loadTeleScript(),
                tele != null ? tele.wordsPerMinute : 120,
                script -> {
                    teleEditorOpen = false;
                    teleEditorDraft = null;
                    persistTeleScript(script);
                    if (teleView != null) teleView.setScript(script);
                    if (teleTitle != null && isAdded()) teleTitle.setText(scriptNameOf(requireContext(), script));
                },
                () -> {
                    try {
                        AdMobManager.get(requireContext()).suppressNextAppOpen();
                        scriptPicker.launch(new String[]{
                                "text/plain",
                                "application/vnd.openxmlformats-officedocument"
                                        + ".wordprocessingml.document",
                                "*/*"
                        });
                    } catch (Exception e) {
                        AdMobManager.get(requireContext()).clearSuppressNextAppOpen();
                        Toast.makeText(requireContext(),
                                getString(R.string.tele_import_failed),
                                Toast.LENGTH_SHORT).show();
                    }
                },
                () -> {
                    activeTeleEditorDialog = null;
                    if (!dismissingTeleEditorForDestroy) {
                        teleEditorOpen = false;
                        teleEditorDraft = null;
                    }
                },
                initialDraft,
                () -> {
                    if (isAdded() && getView() != null) {
                        openTeleEditor(TeleDialogs.getPendingScript());
                    }
                });
        if (activeTeleEditorDialog == null) {
            teleEditorOpen = false;
            teleEditorDraft = null;
        }
    }

    private android.content.SharedPreferences scriptPrefs() {
        return requireContext().getSharedPreferences("takeone_script",
                Context.MODE_PRIVATE);
    }

    private String loadTeleScript() {
        try {
            String s = scriptPrefs().getString("tele_script", null);
            if (s != null) return s;
            String legacy = null;
            try {
                legacy = requireContext()
                        .getSharedPreferences("takeone", Context.MODE_PRIVATE)
                        .getString("tele_script", null);
            } catch (Exception ignored) {}
            if (legacy != null) {
                scriptPrefs().edit().putString("tele_script", legacy).apply();
                requireContext().getSharedPreferences("takeone",
                                Context.MODE_PRIVATE)
                        .edit().remove("tele_script").apply();
                return legacy;
            }
            return TeleSettings.defaultScript(getContext());
        } catch (Exception e) {
            return TeleSettings.defaultScript(getContext());
        }
    }

    private void persistTeleScript() {
        if (teleView != null) persistTeleScript(teleView.getScript());
    }

    private void persistTeleScript(String text) {
        try {
            scriptPrefs().edit()
                    .putString("tele_script", text == null ? "" : text)
                    .apply();
        } catch (Exception ignored) {}
    }

    /**
     * Drives the prompter: advances whenever not paused (both while recording
     * AND before recording starts so the user can check the speed), yields
     * while the user's finger is actively dragging the script, and resumes
     * immediately on finger lift.
     */
    /**
     * Native display refresh-rate (60Hz/90Hz/120Hz) VSYNC callback so the
     * teleprompter scrolls smoothly every single display frame.
     */
    private void advanceTeleprompterFrame(long frameTimeNanos) {
        if (teleView == null || tele == null) return;
        long nowMs = SystemClock.elapsedRealtime();
        if (!tele.autoScroll || telePaused || namingModalOpen) {
            lastTeleAdvanceMs = 0L;
            lastTeleFrameNanos = 0L;
            return;
        }
        if (telePanel == null || telePanel.getVisibility() != View.VISIBLE) {
            lastTeleAdvanceMs = 0L;
            lastTeleFrameNanos = 0L;
            return;
        }
        if (teleView.isDragging()) {
            lastTeleAdvanceMs = nowMs;
            lastTeleFrameNanos = frameTimeNanos;
            return;
        }
        if (teleView.maxScroll() > 0f
                && teleView.scrollOffset() >= teleView.maxScroll() - 0.5f) {
            setTelePaused(true);
            return;
        }
        float dt = lastTeleFrameNanos > 0L
                ? Math.max(0f, (frameTimeNanos - lastTeleFrameNanos) / 1_000_000_000f)
                : (1f / 60f);
        dt = Math.min(dt, 0.08f);
        lastTeleFrameNanos = frameTimeNanos;
        lastTeleAdvanceMs = nowMs;
        float px = TeleMath.scrollPxPerSecond(tele.wordsPerMinute,
                teleView.effectiveWordsPerLine(),
                teleView.renderedTextSizePx());
        if (px <= 0f) return;
        teleView.scrollBy(px * dt);
    }

    /**
     * Fallback called from the 50ms tick only when Choreographer has not
     * already advanced the current frame (e.g. in headless Robolectric tests).
     */
    private void advanceTeleprompter() {
        if (teleView == null || tele == null) return;
        long now = SystemClock.elapsedRealtime();
        if (!tele.autoScroll || telePaused || namingModalOpen) {
            lastTeleAdvanceMs = 0L;
            return;
        }
        if (telePanel == null || telePanel.getVisibility() != View.VISIBLE) {
            lastTeleAdvanceMs = 0L;
            return;
        }
        // If Choreographer is actively driving VSYNC frames, let it own the
        // scroll update so we never step at 20Hz on top of 60/120Hz.
        if (teleChoreographerActive && lastTeleFrameNanos > 0L
                && (now - lastTeleAdvanceMs) < 40L) {
            return;
        }
        if (teleView.maxScroll() <= 0f) {
            // Blank script: do not spin the VSYNC loop or the 50 ms tick.
            lastTeleAdvanceMs = now;
            return;
        }
        if (!teleChoreographerActive) {
            scheduleTeleFrame();
        }
        if (teleView.isDragging()) {
            lastTeleAdvanceMs = now;
            return;
        }
        if (teleView.maxScroll() > 0f
                && teleView.scrollOffset() >= teleView.maxScroll() - 0.5f) {
            setTelePaused(true);
            return;
        }
        float dt = lastTeleAdvanceMs > 0
                ? Math.max(0f, (now - lastTeleAdvanceMs) / 1000f)
                : (1f / 60f);
        dt = Math.min(dt, 0.25f);
        lastTeleAdvanceMs = now;
        float px = TeleMath.scrollPxPerSecond(tele.wordsPerMinute,
                teleView.effectiveWordsPerLine(),
                teleView.renderedTextSizePx());
        if (px <= 0f) return;
        teleView.scrollBy(px * dt);
    }

    private void setTelePaused(boolean paused) {
        telePaused = paused;
        lastTeleAdvanceMs = 0L;
        lastTeleFrameNanos = 0L;
        if (!telePaused) {
            teleManualUntil = 0L;
            scheduleTeleFrame();
        } else {
            cancelTeleFrame();
        }
        if (telePauseBtn != null) {
            telePauseBtn.setText(telePaused
                    ? R.string.tele_resume_short : R.string.tele_pause_short);
            telePauseBtn.setContentDescription(getString(
                    telePaused ? R.string.tele_resume_btn : R.string.tele_pause));
            telePauseBtn.setCompoundDrawablesRelativeWithIntrinsicBounds(
                    telePaused ? R.drawable.ic_tele_play : R.drawable.ic_tele_pause,
                    0, 0, 0);
            telePauseBtn.setSelected(telePaused);
        }
    }

    private void toggleTelePaused() {
        boolean nextPaused = !telePaused;
        if (!nextPaused && teleView != null && teleView.maxScroll() > 0f
                && teleView.scrollOffset() >= teleView.maxScroll() - 1f) {
            teleView.rewind();
        }
        setTelePaused(nextPaused);
        if (telePauseBtn != null) {
            PressAnim.nudge(telePauseBtn, 1.12f);
        }
    }

    private void paintTeleMirror() {
        if (teleMirrorBtn == null) return;
        boolean on = tele != null && tele.mirror;
        teleMirrorBtn.setSelected(on);
        float targetMirrorAlpha = on ? 1f : 0.55f;
        if (Math.abs(teleMirrorBtn.getAlpha() - targetMirrorAlpha) > 0.01f) {
            teleMirrorBtn.animate().cancel();
            teleMirrorBtn.animate()
                    .alpha(targetMirrorAlpha)
                    .setDuration(180L)
                    .setInterpolator(STUDIO_EASE_OUT)
                    .start();
        }
        TextViewCompat.setCompoundDrawableTintList(teleMirrorBtn,
                ColorStateList.valueOf(on ? 0xFFFF3B30 : 0xFFF2F4F7));
    }

    /**
     * Keeps redundant unit controls in lock-step while editing the rack. The
     * processors also handle unsynced programmatic values defensively, but the
     * UI should never present two contradictory tempo/speed readings.
     */
    private void syncCoupledFxParams(DspChain.EffectSlot slot,
                                     String changedId) {
        FxParamCoupling.sync(slot, changedId, fxSelectionPeakDb);
    }

    private void registerTeleValue(@Nullable TeleValue tv, @NonNull String key) {
        if (tv == null) return;
        tv.setStateKey(key);
        trackedTeleValues.put(key, new java.lang.ref.WeakReference<>(tv));
    }

    @Nullable
    private TeleValue findOpenTeleValue() {
        for (java.lang.ref.WeakReference<TeleValue> ref : trackedTeleValues.values()) {
            TeleValue tv = ref != null ? ref.get() : null;
            if (tv != null && tv.isKeyboardDialogOpen()) {
                return tv;
            }
        }
        return null;
    }

    private void saveTeleValueDialogState(@NonNull Bundle out) {
        TeleValue openTv = findOpenTeleValue();
        String key = openTv != null ? openTv.getStateKey() : savedTeleValueDialogKey;
        String draft = openTv != null ? openTv.getKeyboardDialogDraft() : savedTeleValueDialogDraft;
        if (key != null && !key.isEmpty()) {
            out.putString("stu_tv_dialog_key", key);
            if (draft != null) {
                out.putString("stu_tv_dialog_draft", draft);
            }
        }
    }

    private void restoreTeleValueDialog(@Nullable String key, @Nullable String draft) {
        if (key == null || key.isEmpty()) return;
        java.lang.ref.WeakReference<TeleValue> ref = trackedTeleValues.get(key);
        TeleValue tv = ref != null ? ref.get() : null;
        if (tv != null) {
            tv.showKeyboardInputWithDraft(draft);
        }
    }

    /** Inline size / speed / words-per-line controls, plus zoom. */
    private void initTeleValueControls() {
        registerTeleValue(teleSizeValue, "tele_size");
        registerTeleValue(teleSpeedValue, "tele_speed");
        registerTeleValue(teleWplValue, "tele_wpl");
        registerTeleValue(zoomValue, "wave_zoom");
        teleSizeValue.setCaption(getString(R.string.tele_size_short));
        teleSpeedValue.setCaption(getString(R.string.tele_speed_short));
        teleWplValue.setCaption(getString(R.string.tele_wpl_short));
        teleSizeValue.setStacked(true);
        teleSpeedValue.setStacked(true);
        teleWplValue.setStacked(true);
        zoomValue.setCaption(getString(R.string.zoom));
        zoomValue.setStacked(true);
        // A vertical pass over the zoom rail zooms, like the waveform itself.
        zoomValue.setVerticalScrub(true);
        zoomValue.setValueScale(100); // 1 unit = 0.01% (10000 = 100%, 92 = 0.92%)
        zoomValue.setStepRule((cur, dir) -> {
            int ref = dir < 0 ? cur - 1 : cur;
            if (ref < 200) return 10;     // < 2%: 0.10% steps
            if (ref < 1000) return 50;    // 2%..10%: 0.50% steps
            if (ref < 5000) return 200;   // 10%..50%: 2% steps
            if (ref < 10000) return 500;  // 50%..100%: 5% steps
            return 2000;                  // 100%..400%: 20% steps
        });
        teleSizeValue.configure(12, 56, 1, tele.textSizeSp, "");
        teleSpeedValue.configure(TeleSettings.MIN_WPM, TeleSettings.MAX_WPM,
                5, tele.wordsPerMinute, "");
        teleWplValue.configure(TeleMath.MIN_WORDS_PER_LINE,
                TeleMath.MAX_WORDS_PER_LINE, 1, tele.wordsPerLine, "");

        teleSizeValue.setOnScrubListener(new TeleValue.OnScrubListener() {
            @Override
            public void onScrubValueChanged(int val) {
                commitTeleSize(val);
            }

            @Override
            public void onScrubFinished(int val) {
                commitTeleSize(val);
            }
        });
        teleSpeedValue.setOnScrubListener(new TeleValue.OnScrubListener() {
            @Override
            public void onScrubValueChanged(int val) {
                commitTeleSpeed(val);
            }

            @Override
            public void onScrubFinished(int val) {
                commitTeleSpeed(val);
            }
        });
        teleWplValue.setOnScrubListener(new TeleValue.OnScrubListener() {
            @Override
            public void onScrubValueChanged(int val) {
                // Re-wrap live like size/speed: the label alone moving while
                // the script keeps its old segmentation reads as broken.
                commitTeleWordsPerLine(val);
            }

            @Override
            public void onScrubFinished(int val) {
                commitTeleWordsPerLine(val);
            }
        });
        teleSizeValue.setOnValueChanged(this::commitTeleSize);
        teleSpeedValue.setOnValueChanged(this::commitTeleSpeed);
        teleWplValue.setOnValueChanged(this::commitTeleWordsPerLine);

        // Zoom shares the same control; its floor moves with the timeline.
        refreshZoomValue();
        zoomValue.setOnScrubListener(new TeleValue.OnScrubListener() {
            @Override
            public void onScrubValueChanged(int percent) {
                applyZoomValue(percent);
            }

            @Override
            public void onScrubFinished(int percent) {
                applyZoomValue(percent);
            }
        });
        zoomValue.setOnValueChanged(this::animateZoomToBp);
        paintTeleMirror();
    }

    private void commitTeleSize(int textSizeSp) {
        TeleSettings.setTextSize(requireContext(), textSizeSp);
        tele = TeleSettings.load(requireContext());
        applyTeleSettingsDebounced();
    }

    private void commitTeleSpeed(int wordsPerMinute) {
        TeleSettings.setWordsPerMinute(requireContext(), wordsPerMinute);
        tele = TeleSettings.load(requireContext());
        // Words-per-minute does not rewrap: apply immediately.
        applyTeleSettings();
    }

    private void commitTeleWordsPerLine(int wordsPerLine) {
        TeleSettings.setWordsPerLine(requireContext(), wordsPerLine);
        tele = TeleSettings.load(requireContext());
        applyTeleSettingsDebounced();
    }

    /** Coalesces rapid scrubber commits into one rewrap at gesture end. */
    private final Runnable applyTeleRunnable = () -> applyTeleSettings();

    private void applyTeleSettingsDebounced() {
        handler.removeCallbacks(applyTeleRunnable);
        handler.postDelayed(applyTeleRunnable, 150);
    }

    private void applyZoomValue(int bp) {
        if (waveform == null) return;
        if (zoomAnimator != null) {
            zoomAnimator.cancel();
            zoomAnimator = null;
        }
        if (bp <= zoomValue.getMin()) {
            waveform.setZoom(waveform.minimumZoom());
        } else {
            waveform.setZoom(bp / 10000f);
        }
        paintZoomLabel();
    }

    private void animateZoomToBp(int bp) {
        if (waveform == null) return;
        float target = (zoomValue != null && bp <= zoomValue.getMin())
                ? waveform.minimumZoom()
                : (bp / 10000f);
        float start = waveform.getZoom();
        if (zoomAnimator != null) {
            zoomAnimator.cancel();
            zoomAnimator = null;
        }
        if (Math.abs(target - start) < 0.0001f) {
            waveform.setZoom(target);
            paintZoomLabel();
            return;
        }
        zoomAnimator = android.animation.ValueAnimator.ofFloat(start, target);
        zoomAnimator.setDuration(160L);
        zoomAnimator.setInterpolator(STUDIO_EASE_OUT);
        zoomAnimator.addUpdateListener(anim -> {
            if (waveform != null) {
                waveform.setZoom((float) anim.getAnimatedValue());
            }
        });
        zoomAnimator.start();
        paintZoomLabel();
    }

    private int currentMinZoomBp() {
        if (waveform == null) return 5000;
        // Floor to basis points (0.01%) so minBp never exceeds minimumZoom()
        // and always accommodates 100% of the recording left of the playhead.
        return Math.max(50, (int) Math.floor(waveform.minimumZoom() * 10000f));
    }

    private void refreshZoomValue() {
        if (waveform == null || zoomValue == null) return;
        int minBp = currentMinZoomBp();
        boolean followMin = waveform.isFollowingMinZoom();
        int curBp = followMin ? minBp
                : Math.max(minBp, Math.round(waveform.getZoom() * 10000f));
        zoomValue.configure(minBp, 40000, 10, curBp, "%");
        if (followMin) {
            if (zoomAnimator != null) {
                zoomAnimator.cancel();
                zoomAnimator = null;
            }
            waveform.setZoom(waveform.minimumZoom());
        }
        paintZoomLabel();
    }

    private void paintZoomLabel() {
        // The zoom control renders its own percentage; nothing to mirror
        // elsewhere. Kept as a hook so the gesture path stays symmetric.
    }

    /** Called when capture starts so the script begins from the top. */
    private void teleprompterArmForTake() {
        if (teleView != null) teleView.rewind();
        teleCountdownUntil = 0L;
        setTelePaused(false);
        // The prompter starts with the recording. A countdown is a head start
        // for the performer, not a delay before the script moves — holding
        // the text still for N seconds desynchronised the take.
    }

    // ---- waveform zoom (time shown per unit length) ----

    private void stepZoom(int dir) {
        if (waveform == null || zoomValue == null) return;
        int minBp = currentMinZoomBp();
        int curBp = Math.max(minBp, Math.round(waveform.getZoom() * 10000f));
        int stepBp;
        int ref = dir < 0 ? curBp - 1 : curBp;
        if (ref < 200) stepBp = 10;
        else if (ref < 1000) stepBp = 50;
        else if (ref < 5000) stepBp = 200;
        else if (ref < 10000) stepBp = 500;
        else stepBp = 2000;
        int next = Math.max(minBp, Math.min(40000, curBp + dir * stepBp));
        zoomValue.setValue(next, true);
    }

    // ---- called by MainActivity's shared buttons ----

    /** Main FAB: name -> start -> pause/resume. Debounced in MainActivity. */
    /**
     * True when the attached session holds recorded/imported audio and is not
     * actively capturing (either PAUSED after recording, or IDLE right after
     * opening a take via Library -> Edit or crash recovery).
     */
    private boolean isSessionEditable() {
        return engine.hasSession()
                && !engine.isSaving()
                && !engine.isStartingOrRecording()
                && engine.dataBytes > 0
                && (engine.state == RecordingEngine.State.PAUSED
                        || engine.state == RecordingEngine.State.IDLE);
    }

    /**
     * Enforces that editing options can only be used when the Studio has
     * recorded/imported audio and is not actively capturing.
     */
    private boolean ensurePausedForEditing() {
        if (!isAdded()) return false;
        if (engine.isStartingOrRecording()) {
            Toast.makeText(requireContext(),
                    R.string.err_pause_to_edit,
                    Toast.LENGTH_SHORT).show();
            return false;
        }
        if (!isSessionEditable()) {
            Toast.makeText(requireContext(),
                    R.string.err_record_and_pause_to_edit,
                    Toast.LENGTH_SHORT).show();
            return false;
        }
        return true;
    }

    /**
     * Auto-enables the Select button (making it red and placing selection handles
     * on the waveform) if the user taps Trim, Select & Replace, or Apply FX
     * without selecting a region first.
     */
    private boolean ensureSelectionOrAutoEnable(String actionName) {
        if (waveform == null || !engine.hasSession() || engine.dataBytes <= 0) {
            return false;
        }
        if (waveform.hasSelection()) return true;
        waveform.toggleSelectionAtPlayhead();
        paintEditorStrip();
        paintFxPanelControls();
        if (hintText != null) {
            hintText.setVisibility(View.VISIBLE);
            hintText.setText(getString(R.string.edit_select_enabled_hint, actionName));
        }
        return false;
    }

    /** Main FAB: name -> start -> pause / play-preview / replace-record. */
    public void onFabPressed() {
        if (saving || engine.isSaving()) return;
        // If preview playback is currently running while paused, tapping the
        // main FAB pauses the preview playback!
        if (studioPreviewPlayer != null) {
            stopStudioPreview();
            paintEditorStrip();
            paintFxPanelControls();
            activity().syncFabWithEngine();
            return;
        }
        if (!engine.hasSession() && pendingName == null) {
            askForName();
            return;
        }
        if (engine.isStartingOrRecording() || inFlightStart) {
            pauseTake();
        } else if (isSessionEditable()) {
            resumeTake();
        } else {
            ensurePermissionThenStart();
        }
    }

    private void resumeTake() {
        if (!isSessionEditable() || saving) return;
        long totalFrames = engine.totalFrames();
        long curFrames = engine.cursorFrames();
        if (waveform != null && totalFrames > 0) {
            if (!userScrolledWhilePaused && curFrames >= totalFrames - Dsp.endToleranceFrames(engine.sessionSampleRate)) {
                curFrames = totalFrames;
                waveform.setPlayheadFraction(1f);
            } else {
                long wfFrame = Math.round(waveform.playheadFraction() * totalFrames);
                if (Math.abs(wfFrame - curFrames) > 240) {
                    curFrames = wfFrame;
                    engine.seekCursorFrame(curFrames);
                }
            }
        }
        boolean atEnd = (curFrames >= totalFrames - Dsp.endToleranceFrames(engine.sessionSampleRate));
        boolean hasSel = !replaceModeArmed && waveform != null && waveform.hasSelection();

        // 0) Effects mode: the FX rack is open, so the transport plays the
        //    effect-applied audio instead of starting a new recording, and it
        //    always plays from the top when parked at the end of the take.
        if (fxPanelOpen) {
            if (fxRenderedPreviewWaveLoaded
                    && fxRenderedPreviewTotalFrames > 0) {
                if (fxPreviewPlayheadFrame >= fxRenderedPreviewEndFrame - Dsp.endToleranceFrames(engine.sessionSampleRate)
                        || fxPreviewPlayheadFrame < fxRenderedPreviewStartFrame) {
                    fxPreviewPlayheadFrame = fxRenderedPreviewStartFrame;
                    if (waveform != null) {
                        waveform.setPlayheadFraction(
                                fxPreviewPlayheadFrame
                                        / (float) fxRenderedPreviewTotalFrames);
                    }
                }
            } else if (totalFrames > 0) {
                long targetStart = Math.round(fxApplyTargetStart * totalFrames);
                long targetEnd = Math.round(fxApplyTargetEnd * totalFrames);
                if (curFrames >= targetEnd - Dsp.endToleranceFrames(engine.sessionSampleRate) || curFrames < targetStart) {
                    curFrames = targetStart;
                    engine.seekCursorFrame(curFrames);
                    if (waveform != null) {
                        waveform.setPlayheadFraction(
                                curFrames / (float) totalFrames);
                    }
                }
            }
            toggleStudioPreview(true);
            syncStudioFabIcon();
            return;
        }

        // 1) If Replace mode is selected (armed): record replacement audio in-place!
        //    Nuance: if the playhead is already at the end of the take, deactivate
        //    Replace and append to the recording like normal.
        if (replaceModeArmed) {
            final long targetCurFrames = curFrames;
            final long targetTotalFrames = totalFrames;
            final boolean targetAtEnd = atEnd;
            ensurePermissionThenRun(() -> {
                if (!isAdded() || !isSessionEditable() || saving) return;
                if (targetAtEnd) {
                    replaceModeArmed = false;
                    replacePassStartFrame = -1L;
                    replaceTargetEndFrame = -1L;
                    if (waveform != null) {
                        waveform.setSelectionLocked(false);
                    }
                    userScrolledWhilePaused = false;
                    engine.seekCursorFrame(targetTotalFrames);
                    paintEditorStrip();
                    paintFxPanelControls();
                    startOrResumeCapture();
                    return;
                }
                // Lock cursorExplicit = true at the exact current playhead!
                replacePassStartFrame = targetCurFrames;
                replaceTargetEndFrame = targetTotalFrames;
                engine.seekCursorFrame(targetCurFrames);
                startOrResumeCapture();
            });
            return;
        }

        // 2) Replace is NOT selected: if parked at the end with no selection,
        //    append more audio to the recording!
        if (atEnd && !hasSel) {
            final long targetTotalFrames = totalFrames;
            ensurePermissionThenRun(() -> {
                if (!isAdded() || !isSessionEditable() || saving) return;
                userScrolledWhilePaused = false;
                engine.seekCursorFrame(targetTotalFrames);
                startOrResumeCapture();
            });
            return;
        }

        // 3) Replace is NOT selected and user is scrolled back (or has a selection):
        //    play preview from the playhead!
        toggleStudioPreview(false);
        syncStudioFabIcon();
    }

    /** Split stop button: pause, then ask save vs discard in a styled modal. */
    public void onStopPressed() {
        if (saving) return;
        if (!engine.hasSession()) return;
        if ((engine.isStartingOrRecording() || inFlightStart) && studioIoBusy) {
            pendingStartCancelled = true;
            engine.cancelInFlightStartIfAny();
            pendingPostCancelAction = this::onStopPressed;
            return;
        }
        if (studioIoBusy) return;
        if (engine.isStartingOrRecording()) {
            engine.cancelInFlightStartIfAny();
            studioIoBusy = true;
            if (!executeStudioIo(() -> {
                try {
                    engine.pauseCapture();
                } catch (Exception ignored) {}
                completionHandler.post(() -> {
                    releaseStudioIoAndDrain();
                    if (!isAdded() || getView() == null) return;
                    setTelePaused(true);
                    if (waveform != null) waveform.setReplacingInPlace(false);
                    if (replacingSelectionActive) {
                        replaceModeArmed = false;
                        if (waveform != null) waveform.setSelectionLocked(false);
                        finishSelectAndReplaceIfNeeded(() -> {
                            if (!isAdded() || getView() == null) return;
                            paint();
                            activity().syncFabWithEngine();
                            continueStopAfterPause();
                        });
                        return;
                    }
                    paint();
                    activity().syncFabWithEngine();
                    continueStopAfterPause();
                });
            })) {
                releaseStudioIoAndDrain();
            }
            return;
        }
        if (replacingSelectionActive) {
            replaceModeArmed = false;
            if (waveform != null) waveform.setSelectionLocked(false);
            finishSelectAndReplaceIfNeeded(() -> {
                if (!isAdded() || getView() == null) return;
                paint();
                activity().syncFabWithEngine();
                continueStopAfterPause();
            });
            return;
        }
        continueStopAfterPause();
    }

    private void continueStopAfterPause() {
        if (!isAdded() || saving) return;
        // Effects mode: the transport Stop only stops audition playback.
        // Applying is an explicit action in the FX header.
        if (fxPanelOpen) {
            if (studioPreviewPlayer != null || fxPreviewPreparing) {
                toggleStudioPreview(false);
            }
            return;
        }
        if (activeModalDialog != null) {
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
        }
        fxInspectorSlotIdx = -1;
        fxCatalogOpen = false;
        fxCatalogCategoryIdx = 0;
        recordingSettingsOpen = false;
        analysisModalOpen = false;
        analyzerMenuOpen = false;
        fxPresetMenuOpen = false;
        trimChoiceOpen = false;
        saveChoiceOpen = false;
        fxDeleteAllOpen = false;
        stopModalOpen = true;
        // Select & Replace sub-editor: Discard on the left, Apply on the right.
        if (inSelectAndReplaceEditor) {
            OptionsSheet.setAnchorView(getView());
            android.app.Dialog dialog = OptionsSheet.showTwoChoiceModal(requireContext(),
                    getString(R.string.replace_selection_title),
                    getString(R.string.replace_selection_msg),
                    OptionsSheet.Item.danger(R.drawable.ic_trash,
                            getString(R.string.action_discard),
                            () -> closeSelectAndReplaceSubEditor(false)),
                    OptionsSheet.Item.of(R.drawable.ic_check,
                            getString(R.string.fx_apply),
                            () -> closeSelectAndReplaceSubEditor(true)));
            activeModalDialog = dialog;
            dialog.setOnDismissListener(d -> {
                if (activeModalDialog == d) activeModalDialog = null;
                if (!dismissingModalForDestroy && viewAlive.get()) stopModalOpen = false;
            });
            return;
        }
        // Normal recording stop: Discard on the left, Save on the right.
        OptionsSheet.setAnchorView(getView());
        android.app.Dialog dialog = OptionsSheet.showTwoChoiceModal(requireContext(),
                getString(R.string.finish_take_title),
                getString(R.string.finish_take_msg),
                OptionsSheet.Item.danger(R.drawable.ic_trash,
                        getString(R.string.action_discard), this::doDiscardSequence),
                OptionsSheet.Item.of(R.drawable.ic_check,
                        getString(R.string.action_save), this::doSaveSequence));
        activeModalDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeModalDialog == d) activeModalDialog = null;
            if (!dismissingModalForDestroy && viewAlive.get()) stopModalOpen = false;
        });
    }

    /**
     * Commits the rack to the apply target, replacing that region with the
     * effect-applied audio.
     */
    void applyEffectsToSelection() {
        if (!isAdded() || applyingFx) return;
        commitDspFx(true);
    }

    /** True while the FX rack is open (effects mode). */
    public boolean isFxPanelOpen() {
        return fxPanelOpen;
    }

    /** Back: always leave Studio immediately; active takes keep running. */
    public boolean onBackPressed() {
        if (saving || engine.isSaving()) return true;
        if (fxPanelOpen) {
            setFxPanelVisible(false);
            return true;
        }
        if (inSelectAndReplaceEditor) {
            if (engine.isStartingOrRecording() || inFlightStart) {
                if (studioIoBusy) {
                    pendingStartCancelled = true;
                    engine.cancelInFlightStartIfAny();
                    pendingPostCancelAction = () -> {
                        if (isAdded() && getView() != null) {
                            closeSelectAndReplaceSubEditor(false);
                        }
                    };
                    return true;
                }
                engine.cancelInFlightStartIfAny();
                studioIoBusy = true;
                if (!executeStudioIo(() -> {
                    try {
                        engine.pauseCapture();
                    } catch (Exception ignored) {}
                    completionHandler.post(() -> {
                        releaseStudioIoAndDrain();
                        if (!isAdded() || getView() == null) return;
                        setTelePaused(true);
                        paint();
                        activity().syncFabWithEngine();
                        closeSelectAndReplaceSubEditor(false);
                    });
                })) {
                    releaseStudioIoAndDrain();
                }
                return true;
            }
            closeSelectAndReplaceSubEditor(false);
            return true;
        }
        if (!engine.hasSession()) {
            activity().exitStudio();
            return true;
        }
        // If this is an edit session and the user hasn't recorded any new
        // audio or applied any edits/FX yet, backing out cancels the edit
        // immediately without nagging.
        if (editSourceId != -1
                && engine.state == RecordingEngine.State.IDLE
                && !engine.isStartingOrRecording()
                && !inFlightStart
                && engine.dataBytes == initialSessionBytes
                && !dspBakedToRaw
                && !engine.isInPlaceEdited()
                && (activeUndoJournal() == null || !activeUndoJournal().canUndo())) {
            final Context appCtx = requireContext().getApplicationContext();
            final java.lang.ref.WeakReference<MainActivity> actRef =
                    new java.lang.ref.WeakReference<>(activity());
            final RecordingEngine eng = engine;
            editSourceId = -1;
            editSourceTitle = null;
            clearRetainedUndoJournals();
            final RecordingEngine.DetachedSession detached = eng.detachSessionForDiscard();
            activity().exitStudio();
            DISCARD_EXECUTOR.execute(() -> {
                try {
                    detached.deleteFiles(eng);
                } catch (Exception ignored) {}
                EditLink.clear(appCtx);
                new Handler(Looper.getMainLooper()).post(() -> {
                    if (!eng.hasSession()) {
                        RecordingService.stopService(appCtx);
                    }
                    MainActivity live = actRef.get();
                    if (live != null) live.syncFabWithEngine();
                });
            });
            return true;
        }
        // Switch straight to background recording / Library with no modal.
        MainActivity act = activity();
        boolean wasRecording = engine.isStartingOrRecording() || inFlightStart;
        act.exitStudio();
        if (wasRecording) {
            OptionsSheet.showTopPopup(act, act.getString(R.string.studio_bg_recording));
        } else if (engine.dataBytes > 0) {
            OptionsSheet.showTopPopup(act, act.getString(R.string.studio_bg_kept_unsaved));
        }
        return true;
    }

    // ---- capture ----

    private void dismissActivePermissionSheet() {
        OptionsSheet.PermissionSheetHandle handle = activePermissionSheet;
        activePermissionSheet = null;
        if (!dismissingModalForDestroy && viewAlive.get()) {
            permSheetKind = null;
            permSheetDenied = false;
            pendingBtGrantedAction = null;
            pendingOptionalAction = null;
            pendingBtSelectDeviceKey = null;
        }
        if (handle != null) {
            handle.dismiss();
        }
    }

    private void trackPermissionSheet(@Nullable OptionsSheet.PermissionSheetHandle handle,
                                      @NonNull String kind,
                                      boolean denied) {
        activePermissionSheet = handle;
        permSheetKind = kind;
        permSheetDenied = denied;
        if (handle != null && handle.getDialog() != null) {
            handle.getDialog().setOnDismissListener(d -> {
                if (activePermissionSheet == handle) {
                    activePermissionSheet = null;
                }
                if (!dismissingModalForDestroy && viewAlive.get()) {
                    permSheetKind = null;
                    permSheetDenied = false;
                }
            });
        }
    }

    private void showRestrictionModal(@NonNull OptionsSheet.PermissionConfig config) {
        showRestrictionModal(config, false);
    }

    private void showRestrictionModal(@NonNull OptionsSheet.PermissionConfig config,
                                      boolean micInUse) {
        if (!isAdded()) return;
        dismissActivePermissionSheet();
        OptionsSheet.setAnchorView(getView());
        OptionsSheet.PermissionSheetHandle handle =
                OptionsSheet.showPermissionSheet(requireContext(), config);
        trackPermissionSheet(handle, "restricted", micInUse);
    }

    private void ensurePermissionThenStart() {
        ensurePermissionThenRun(this::beginCapture);
    }

    private void ensurePermissionThenRun(@NonNull Runnable onReady) {
        if (!isAdded()) return;
        Context ctx = requireContext();
        if (PermissionsHelper.hasMicPermission(ctx)) {
            PermissionsHelper.onPermissionGranted(ctx, Manifest.permission.RECORD_AUDIO);
            ensureOptionalPermissionsThenRun(onReady);
            return;
        }
        showMicPermissionModal(PermissionsHelper.isMicPermanentlyDenied(ctx), onReady);
    }

    private void showMicPermissionModal(boolean permanentlyDenied,
                                        @Nullable Runnable onReady) {
        if (!isAdded()) return;
        Context ctx = requireContext();
        dismissActivePermissionSheet();
        pendingPermissionAction = onReady;
        OptionsSheet.setAnchorView(getView());
        OptionsSheet.PermissionConfig cfg = PermissionsHelper.buildMicConfig(
                ctx,
                permanentlyDenied,
                () -> {
                    if (!isAdded()) return;
                    micWasRationaleBeforeAsk =
                            shouldShowRequestPermissionRationale(
                                    Manifest.permission.RECORD_AUDIO);
                    micLaunchAtMs = SystemClock.elapsedRealtime();
                    try {
                        micPermission.launch(Manifest.permission.RECORD_AUDIO);
                    } catch (Exception ignored) {
                        dismissActivePermissionSheet();
                        pendingPermissionAction = null;
                    }
                },
                () -> {
                    if (!isAdded()) return;
                    activePermissionSheet = null;
                    PermissionsHelper.openAppSettings(requireContext());
                },
                () -> {
                    activePermissionSheet = null;
                    if (!dismissingModalForDestroy && viewAlive.get()) {
                        permSheetKind = null;
                        permSheetDenied = false;
                    }
                    pendingPermissionAction = null;
                });
        OptionsSheet.PermissionSheetHandle handle = OptionsSheet.showPermissionSheet(ctx, cfg);
        trackPermissionSheet(handle, "mic", permanentlyDenied);
    }

    @android.annotation.SuppressLint("InlinedApi")
    private void ensureOptionalPermissionsThenRun(@NonNull Runnable onReady) {
        if (!isAdded()) return;
        Context ctx = requireContext();
        if (HardwareApiManager.sdkInt() >= 33
                && !PermissionsHelper.hasNotificationPermission(ctx)
                && !PermissionsHelper.isOptionalDeclined(
                        ctx, Manifest.permission.POST_NOTIFICATIONS)) {
            dismissActivePermissionSheet();
            pendingOptionalAction = onReady;
            OptionsSheet.setAnchorView(getView());
            OptionsSheet.PermissionConfig cfg = PermissionsHelper.buildNotificationsConfig(
                    ctx,
                    () -> {
                        if (!isAdded()) return;
                        activePermissionSheet = null;
                        try {
                            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS);
                        } catch (Exception ignored) {
                            Runnable act = pendingOptionalAction;
                            pendingOptionalAction = null;
                            if (act != null) ensureBluetoothThenRun(act);
                        }
                    },
                    () -> {
                        activePermissionSheet = null;
                        Runnable act = pendingOptionalAction;
                        pendingOptionalAction = null;
                        if (act != null) {
                            ensureBluetoothThenRun(act);
                        }
                    });
            OptionsSheet.PermissionSheetHandle handle = OptionsSheet.showPermissionSheet(ctx, cfg);
            trackPermissionSheet(handle, "notif", false);
            return;
        }
        ensureBluetoothThenRun(onReady);
    }

    @android.annotation.SuppressLint("InlinedApi")
    private void ensureBluetoothThenRun(@NonNull Runnable onReady) {
        if (!isAdded()) return;
        Context ctx = requireContext();
        boolean isPro = ProEntitlementManager.get(ctx).isPro();
        AudioInputDevice selected = AudioInputCatalog.get(ctx).getSelectedDeviceForCapture(isPro);
        boolean explicitNonBt = selected != null
                && selected.category != AudioInputDevice.Category.AUTO_DEFAULT
                && selected.category != AudioInputDevice.Category.BLUETOOTH_BLE
                && selected.category != AudioInputDevice.Category.BLUETOOTH_SCO;
        if (!explicitNonBt
                && HardwareApiManager.sdkInt() >= 31
                && HardwareApiManager.get().findBluetoothInputDevice(audioManager) != null
                && !PermissionsHelper.hasBluetoothConnectPermission(ctx)
                && !PermissionsHelper.isOptionalDeclined(
                        ctx, Manifest.permission.BLUETOOTH_CONNECT)
                && !PermissionsHelper.isBluetoothPermanentlyDenied(ctx)) {
            dismissActivePermissionSheet();
            pendingOptionalAction = onReady;
            OptionsSheet.setAnchorView(getView());
            OptionsSheet.PermissionConfig cfg = PermissionsHelper.buildBluetoothConfig(
                    ctx,
                    false,
                    () -> {
                        if (!isAdded()) return;
                        activePermissionSheet = null;
                        try {
                            btRationaleBeforeAsk = shouldShowRequestPermissionRationale(
                                    Manifest.permission.BLUETOOTH_CONNECT);
                            btAskStartedAtMs = android.os.SystemClock.elapsedRealtime();
                            btPermission.launch(Manifest.permission.BLUETOOTH_CONNECT);
                        } catch (Exception ignored) {
                            Runnable act = pendingOptionalAction;
                            pendingOptionalAction = null;
                            if (act != null) act.run();
                        }
                    },
                    null,
                    () -> {
                        activePermissionSheet = null;
                        Runnable act = pendingOptionalAction;
                        pendingOptionalAction = null;
                        if (act != null) {
                            act.run();
                        }
                    });
            OptionsSheet.PermissionSheetHandle handle = OptionsSheet.showPermissionSheet(ctx, cfg);
            trackPermissionSheet(handle, "bt", false);
            return;
        }
        onReady.run();
    }

    @Nullable
    static AudioInputDevice matchDeviceByKeyOrBluetoothFallback(
            @NonNull List<AudioInputDevice> devices,
            @Nullable String deviceKey) {
        if (deviceKey == null || deviceKey.isEmpty()) return null;
        // 1. Exact inputDeviceKey match
        for (AudioInputDevice d : devices) {
            if (deviceKey.equals(d.inputDeviceKey)) {
                return d;
            }
        }
        // 2. Category + androidDeviceType prefix fallback (handles redacted -> unredacted BT key)
        String[] parts = deviceKey.split("\\|", -1);
        if (parts.length >= 2) {
            String catName = parts[0];
            int parsedType = -1;
            try {
                parsedType = Integer.parseInt(parts[1]);
            } catch (NumberFormatException ignored) {}
            for (AudioInputDevice d : devices) {
                if (d.category.name().equals(catName)
                        && (parsedType < 0 || d.androidDeviceType == parsedType)) {
                    return d;
                }
            }
        }
        // 3. Last resort for Bluetooth keys: first enumerated Bluetooth input
        if (deviceKey.startsWith("BLUETOOTH_")) {
            for (AudioInputDevice d : devices) {
                if (d.isBluetooth()) {
                    return d;
                }
            }
        }
        return null;
    }

    private void selectBluetoothDeviceByKey(@Nullable String deviceKey) {
        if (!isAdded()) return;
        AudioInputCatalog refreshedCatalog = AudioInputCatalog.get(requireContext());
        refreshedCatalog.refresh();
        AudioInputDevice matched = matchDeviceByKeyOrBluetoothFallback(
                refreshedCatalog.getDevices(), deviceKey);
        if (matched != null) {
            refreshedCatalog.selectDevice(matched);
        }
        updateInputSourceChip();
        if (inputSourceBtn != null
                && PressAnim.areAnimatorsEnabled(requireContext())) {
            PressAnim.nudge(inputSourceBtn, 1.04f);
        }
    }

    @android.annotation.SuppressLint("InlinedApi")
    private void requestBluetoothPermissionForExplicitSelection(@Nullable String deviceKey,
                                                                @NonNull Runnable onGranted) {
        if (!isAdded()) return;
        Context ctx = requireContext();
        if (HardwareApiManager.sdkInt() < 31
                || ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT)
                        == PackageManager.PERMISSION_GRANTED) {
            onGranted.run();
            return;
        }
        dismissActivePermissionSheet();
        boolean permanentlyDenied = PermissionsHelper.isBluetoothPermanentlyDenied(ctx);
        pendingBtSelectDeviceKey = deviceKey;
        pendingBtGrantedAction = () -> {
            pendingBtSelectDeviceKey = null;
            onGranted.run();
        };
        OptionsSheet.setAnchorView(getView());
        OptionsSheet.PermissionConfig cfg = PermissionsHelper.buildBluetoothConfig(
                ctx,
                permanentlyDenied,
                false,
                () -> {
                    if (!isAdded()) return;
                    try {
                        btRationaleBeforeAsk = shouldShowRequestPermissionRationale(
                                Manifest.permission.BLUETOOTH_CONNECT);
                        btAskStartedAtMs = android.os.SystemClock.elapsedRealtime();
                        btPermission.launch(Manifest.permission.BLUETOOTH_CONNECT);
                    } catch (Exception ignored) {
                        pendingBtGrantedAction = null;
                        pendingBtSelectDeviceKey = null;
                        dismissActivePermissionSheet();
                    }
                },
                () -> {
                    if (!PermissionsHelper.openAppSettings(ctx)) {
                        pendingBtGrantedAction = null;
                        pendingBtSelectDeviceKey = null;
                    }
                },
                () -> {
                    activePermissionSheet = null;
                    permSheetKind = null;
                    permSheetDenied = false;
                    pendingBtGrantedAction = null;
                    pendingBtSelectDeviceKey = null;
                });
        OptionsSheet.PermissionSheetHandle handle = OptionsSheet.showPermissionSheet(ctx, cfg);
        trackPermissionSheet(handle, "bt_select", permanentlyDenied);
    }

    private void beginCapture() {
        if (!isAdded() || saving || engine.isSaving()) return;
        if (engine.hasSession()) {
            startOrResumeCapture();
            return;
        }
        Context ctx = requireContext();
        boolean isPro = ProEntitlementManager.get(ctx).isPro();
        AudioInputCatalog catalog = AudioInputCatalog.get(ctx);
        AudioInputDevice.InputChannelMode chMode = catalog.getEffectiveInputChannelMode(isPro);
        int effectiveOutCh = (chMode == AudioInputDevice.InputChannelMode.AUTO_STEREO)
                ? preset.channels : 1;
        AudioInputDevice sel = catalog.getSelectedDeviceForCapture(isPro);
        boolean isExternalMic = sel != null
                && (sel.category == AudioInputDevice.Category.USB_INTERFACE
                || sel.category == AudioInputDevice.Category.WIRED_HEADSET
                || sel.category == AudioInputDevice.Category.BLUETOOTH_BLE
                || sel.category == AudioInputDevice.Category.BLUETOOTH_SCO);
        // New session: dual-mic check only when recording stereo on built-in mics.
        if (effectiveOutCh == 2 && !isExternalMic && MicSupport.dualAbsent(audioManager)) {
            if (activeModalDialog != null) {
                try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
                activeModalDialog = null;
            }
            OptionsSheet.setAnchorView(getView());
            android.app.Dialog dialog = OptionsSheet.showConfirm(requireContext(),
                    getString(R.string.mono_warn_title),
                    getString(R.string.mono_warn_msg, getString(preset.titleRes)),
                    getString(R.string.ok_got_it), R.drawable.ic_mic, false,
                    () -> createSessionAndStart(1));
            activeModalDialog = dialog;
            if (dialog != null) {
                dialog.setOnDismissListener(d -> {
                    if (activeModalDialog == d) activeModalDialog = null;
                });
            }
            return;
        }
        createSessionAndStart(effectiveOutCh);
    }

    private void createSessionAndStart(int outChannels) {
        if (!isAdded() || saving || studioIoBusy) return;
        final Context appCtx = requireContext().getApplicationContext();
        final String name = pendingName != null ? pendingName : nextTakeName();
        final int effectiveSessionRate = ProEntitlementManager.get(appCtx).isPro()
                ? AudioInputCatalog.get(appCtx).getSelectedSampleRate()
                : RecordingEngine.DEFAULT_SAMPLE_RATE;
        studioIoBusy = true;
        if (!executeStudioIo(() -> {
            Exception failure = null;
            try {
                engine.startNewSession(appCtx, name, outChannels, effectiveSessionRate);
            } catch (Exception e) {
                failure = e;
            }
            final Exception err = failure;
            completionHandler.post(() -> {
                releaseStudioIoAndDrain();
                if (!isAdded() || getView() == null) return;
                if (err != null) {
                    Toast.makeText(requireContext(), getString(R.string.err_start_recording),
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                if (saving) return;
                pendingName = engine.takeName;
                // A fresh recording is never an edit: drop any stale linkage so
                // a later save cannot inherit a previous take's replace choice.
                editSourceId = -1;
                editSourceTitle = null;
                dspBakedToRaw = false;
                dspSubRangeBaked = false;
                lastEditWasSubRangeBake = false;
                EditLink.clear(requireContext());
                if (waveform != null) {
                    waveform.setSampleRate(engine.sessionSampleRate);
                    waveform.clear();
                }
                if (dbMeter != null) dbMeter.reset();
                startOrResumeCapture();
            });
        })) {
            releaseStudioIoAndDrain();
        }
    }

    /**
     * Dedicated Select & Replace: allows the user to select `[selStart, selEnd]`
     * on the red waveform and record a new replacement of ANY length (shorter
     * or longer than the selected part). Both the audio file AND the in-memory
     * red waveform peaks preserve the post-selection tail and splice it back on Pause!
     */
    private void startSelectAndReplaceRecording() {
        if (!isAdded() || saving) return;
        stopStudioPreview();
        if (engine.isStartingOrRecording()) return;
        if (!engine.hasSession() || engine.dataBytes <= 0 || waveform == null) return;
        if (!waveform.hasSelection()) {
            waveform.toggleSelectionAtPlayhead();
            paintEditorStrip();
            Toast.makeText(requireContext(),
                    R.string.hint_drag_handles_replace,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (RecordingService.isCallActive(requireContext())) {
            showRestrictionModal(PermissionsHelper.buildActiveCallRestrictionConfig(
                    requireContext(), () -> activePermissionSheet = null));
            return;
        }
        ensurePermissionThenRun(() -> {
            if (!isAdded() || isStudioRawBusy()) return;
            if (engine.isStartingOrRecording()) return;
            if (!engine.hasSession() || engine.dataBytes <= 0 || waveform == null
                    || !waveform.hasSelection()) return;
            final File raw = engine.rawFile;
            if (raw == null) return;
            final long totalFrames = engine.totalFrames();
            final float sFrac = waveform.selectionStartFraction();
            final float eFrac = waveform.selectionEndFraction();
            final long startF = Math.round(sFrac * totalFrames);
            final long endF = Math.round(eFrac * totalFrames);
            if (endF <= startF) return;
            final EditEngine.UndoJournal journal = undoJournal;
            studioIoBusy = true;
            boolean submitted = executeStudioIo(() -> {
                boolean undoPushed = false;
                File tailFile = null;
                Exception err = null;
                try {
                    FormatConverter.WavInfo rInfo = FormatConverter.readFloatWav(raw);
                    long frameBytes = Math.max(1, rInfo.channels) * 4L;
                    int xfade = Dsp.crossfadeFrameCount(rInfo.sampleRate > 0 ? rInfo.sampleRate : engine.sessionSampleRate);
                    long touchStart = Math.max(0L, startF - xfade);
                    long touchEnd = Math.min(totalFrames, endF + 2L * xfade);
                    long touchByteOff = rInfo.dataStart + touchStart * frameBytes;
                    long touchByteLen = Math.max(0L, (touchEnd - touchStart) * frameBytes);
                    if (journal != null
                            && journal.recordRangeSnapshot(raw, touchByteOff, touchByteLen)) {
                        undoPushed = true;
                    }
                    tailFile = new File(raw.getParentFile(),
                            raw.getName() + ".reptail");
                    EditEngine.saveTailFrom(raw, endF, tailFile);
                } catch (Exception e) {
                    err = e;
                    if (tailFile != null) {
                        // noinspection ResultOfMethodCallIgnored
                        tailFile.delete();
                        tailFile = null;
                    }
                }
                final boolean finalUndoPushed = undoPushed;
                final File finalTail = tailFile;
                final Exception finalErr = err;
                completionHandler.post(() -> {
                    releaseStudioIoAndDrain();
                    if (!isAdded() || getView() == null) {
                        if (finalTail != null) {
                            // noinspection ResultOfMethodCallIgnored
                            finalTail.delete();
                        }
                        if (finalUndoPushed && journal != null) {
                            executeStudioIo(() -> {
                                try { journal.discardTopUndo(); } catch (Exception ignored) {}
                            });
                        }
                        return;
                    }
                    if (finalErr != null || finalTail == null) {
                        if (finalUndoPushed && journal != null) {
                            executeStudioIo(() -> {
                                try { journal.discardTopUndo(); } catch (Exception ignored) {}
                            });
                        }
                        rollbackSelectAndReplaceOnCaptureFailure();
                        Toast.makeText(requireContext(), getString(R.string.err_start_replace),
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    boolean peaksPushed = false;
                    if (finalUndoPushed && waveform != null) {
                        // Snapshot & stash post-selection waveform peaks so the red
                        // waveform stays at 20 bars/sec without reloading 400 bars/sec
                        // from disk!
                        waveform.recordUndoPeaks();
                        peaksPushed = true;
                    }
                    pendingReplaceUndoJournal = finalUndoPushed ? journal : null;
                    pendingReplaceUndoPushed = finalUndoPushed;
                    pendingReplacePeaksPushed = peaksPushed;
                    if (waveform != null) {
                        waveform.beginReplaceSelection();
                    }
                    replaceSavedTailFile = finalTail;
                    replacingSelectionActive = true;
                    dspBakedToRaw = false;
                    dspSubRangeBaked = false;
                    lastEditWasSubRangeBake = false;

                    engine.seekCursorFrame(startF);
                    startOrResumeCapture();
                });
            });
            if (!submitted) {
                releaseStudioIoAndDrain();
            }
        });
    }

    /** Rolls back Select &amp; Replace state, undo snapshots, and orphaned tail file when capture fails. */
    private void rollbackSelectAndReplaceOnCaptureFailure() {
        if (pendingReplaceUndoPushed && pendingReplaceUndoJournal != null) {
            final EditEngine.UndoJournal rollbackJournal = pendingReplaceUndoJournal;
            pendingReplaceUndoJournal = null;
            pendingReplaceUndoPushed = false;
            executeStudioIo(() -> {
                try { rollbackJournal.discardTopUndo(); } catch (Exception ignored) {}
            });
        } else {
            pendingReplaceUndoJournal = null;
            pendingReplaceUndoPushed = false;
        }
        if (pendingReplacePeaksPushed) {
            pendingReplacePeaksPushed = false;
            if (waveform != null) {
                waveform.discardTopUndoPeaks();
            }
        }
        if (replacingSelectionActive) {
            replacingSelectionActive = false;
            if (waveform != null) {
                waveform.endReplaceSelection();
            }
        }
        if (replaceSavedTailFile != null) {
            // noinspection ResultOfMethodCallIgnored
            replaceSavedTailFile.delete();
            replaceSavedTailFile = null;
        }
    }

    /** Splices both the audio tail and the red waveform peak tail back on Pause/Stop. */
    private void finishSelectAndReplaceIfNeeded() {
        finishSelectAndReplaceIfNeeded(null);
    }

    private void finishSelectAndReplaceIfNeeded(Runnable onComplete) {
        if (!replacingSelectionActive) {
            if (onComplete != null) onComplete.run();
            return;
        }
        replacingSelectionActive = false;
        final File tail = replaceSavedTailFile;
        replaceSavedTailFile = null;
        final File raw = engine.rawFile;
        if (raw == null || !raw.exists() || tail == null || !tail.exists()) {
            if (onComplete != null) onComplete.run();
            return;
        }
        final long replaceEndFrame = engine.cursorFrames();
        studioIoBusy = true;
        boolean submitted = executeStudioIo(() -> {
            long newBytes = -1L;
            try {
                newBytes = EditEngine.spliceTailAfterReplace(
                        raw, replaceEndFrame, tail);
                if (newBytes >= 0L) {
                    engine.abortStreaming();
                    if (tail.exists()) {
                        // noinspection ResultOfMethodCallIgnored
                        tail.delete();
                    }
                }
            } catch (Exception ignored) {
                // Preserve .reptail on disk for recovery when splice fails.
            }
            final long finalNewBytes = newBytes;
            completionHandler.post(() -> {
                releaseStudioIoAndDrain();
                if (finalNewBytes >= 0L) {
                    engine.dataBytes = finalNewBytes;
                    long newTotal = engine.totalFrames();
                    engine.seekCursorFrame(Math.min(replaceEndFrame, newTotal));
                }
                if (!isAdded() || getView() == null) return;
                if (finalNewBytes >= 0L) {
                    if (waveform != null) {
                        waveform.finishReplaceSelection();
                        refreshZoomValue();
                    }
                    paintEditorStrip();
                }
                if (onComplete != null) onComplete.run();
            });
        });
        if (!submitted) {
            releaseStudioIoAndDrain();
            if (onComplete != null) onComplete.run();
        }
    }

    private void showTrimOptionsPopup() {
        if (!ensurePausedForEditing()) return;
        stopStudioPreview();
        if (!ensureSelectionOrAutoEnable(getString(R.string.edit_trim))) return;

        if (activeModalDialog != null) {
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
        }
        fxInspectorSlotIdx = -1;
        fxCatalogOpen = false;
        recordingSettingsOpen = false;
        analysisModalOpen = false;
        analyzerMenuOpen = false;
        fxPresetMenuOpen = false;
        stopModalOpen = false;
        saveChoiceOpen = false;
        fxDeleteAllOpen = false;
        trimChoiceOpen = true;
        OptionsSheet.setAnchorView(getView());
        android.app.Dialog dialog = OptionsSheet.showTwoChoiceModal(requireContext(),
                getString(R.string.trim_audio_title),
                getString(R.string.trim_audio_msg),
                OptionsSheet.Item.danger(R.drawable.ic_trash,
                        getString(R.string.action_delete), () -> runEditOperation(false)),
                OptionsSheet.Item.of(R.drawable.ic_check,
                        getString(R.string.action_keep_short), () -> runEditOperation(true)));
        activeModalDialog = dialog;
        if (dialog != null) {
            dialog.setOnDismissListener(d -> {
                if (activeModalDialog == d) activeModalDialog = null;
                if (!dismissingModalForDestroy && viewAlive.get()) trimChoiceOpen = false;
            });
        }
    }

    /**
     * Opens a new editor configuration similar to a new recording for
     * replacing the selected region `[selStart, selEnd]`, prompting the user
     * to start recording the replaced take. All editing options (`Replace`,
     * `Select`, `Trim`, `FX`, `Undo`) are available on this replacement
     * recording except `Select & Replace`.
     */
    private void openSelectAndReplaceSubEditor() {
        if (!ensurePausedForEditing()) return;
        if (inSelectAndReplaceEditor) return;
        stopStudioPreview();
        if (!ensureSelectionOrAutoEnable(getString(R.string.edit_select_replace))) return;

        long totalFrames = engine.totalFrames();
        long startF = Math.round(waveform.selectionStartFraction() * totalFrames);
        long endF = Math.round(waveform.selectionEndFraction() * totalFrames);
        if (endF <= startF) return;

        if (studioIoBusy) return;
        final Context appCtx = requireContext().getApplicationContext();
        if (subEditorUndoJournal != null) subEditorUndoJournal.clear();
        waveform.enterSubEditorMode();
        studioIoBusy = true;
        if (!executeStudioIo(() -> {
            Exception err = null;
            try {
                engine.enterSelectAndReplaceSubSession(appCtx, startF, endF);
            } catch (Exception e) {
                err = e;
            }
            final Exception finalErr = err;
            completionHandler.post(() -> {
                releaseStudioIoAndDrain();
                if (!isAdded() || getView() == null) return;
                if (finalErr != null) {
                    inSelectAndReplaceEditor = false;
                    if (waveform != null) waveform.exitSubEditorMode(false);
                    Toast.makeText(requireContext(), getString(R.string.err_open_select_replace),
                            Toast.LENGTH_SHORT).show();
                    paint();
                    return;
                }
                inSelectAndReplaceEditor = true;
                dspBakedToRaw = false;
                dspSubRangeBaked = false;
                lastEditWasSubRangeBake = false;
                replaceModeArmed = false;
                if (waveform != null) waveform.setSelectionLocked(false);
                userScrolledWhilePaused = false;
                if (timerText != null) timerText.setText(formatTimer(0));
                refreshZoomValue();
                paint();
                activity().syncFabWithEngine();

                // Non-blocking guidance: replace mode is already armed.
                OptionsSheet.showTopPopup(requireContext(), getString(R.string.studio_press_record));
            });
        })) {
            releaseStudioIoAndDrain();
        }
    }

    private void closeSelectAndReplaceSubEditor(boolean commit) {
        closeSelectAndReplaceSubEditor(commit, null);
    }

    private void closeSelectAndReplaceSubEditor(boolean commit, Runnable onComplete) {
        if (!inSelectAndReplaceEditor) {
            if (onComplete != null) onComplete.run();
            return;
        }
        if (studioIoBusy) {
            if (onComplete != null) {
                handler.postDelayed(() -> {
                    if (isAdded()) closeSelectAndReplaceSubEditor(commit, onComplete);
                }, 80L);
            }
            return;
        }
        stopStudioPreview();
        final EditEngine.UndoJournal journal = undoJournal;
        studioIoBusy = true;
        if (!executeStudioIo(() -> {
            boolean hasReplacementAudio = false;
            Exception err = null;
            try {
                hasReplacementAudio = commit
                        && engine.rawFile != null
                        && RecordingEngine.payloadBytesOf(engine.rawFile) > 0;
                engine.exitSelectAndReplaceSubSession(hasReplacementAudio, journal);
            } catch (Exception e) {
                err = e;
            }
            final boolean finalHasAudio = hasReplacementAudio;
            final Exception finalErr = err;
            completionHandler.post(() -> {
                releaseStudioIoAndDrain();
                if (!isAdded() || getView() == null) return;
                inSelectAndReplaceEditor = false;
                if (finalErr != null) {
                    replaceModeArmed = false;
                    if (waveform != null) {
                        waveform.setSelectionLocked(false);
                        waveform.exitSubEditorMode(false);
                    }
                    paint();
                    if (getActivity() instanceof MainActivity) {
                        ((MainActivity) getActivity()).syncFabWithEngine();
                    }
                    android.app.Activity act = getActivity();
                    if (act != null && !act.isFinishing()) {
                        OptionsSheet.setAnchorView(getView());
                        String detail = finalErr.getMessage();
                        String msg = (detail != null && !detail.trim().isEmpty())
                                ? act.getString(R.string.err_replace_splice_detail, detail.trim())
                                : act.getString(R.string.err_replace_splice);
                        if (activeModalDialog != null) {
                            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
                            activeModalDialog = null;
                        }
                        android.app.Dialog errDlg = OptionsSheet.showErrorPopup(act,
                                act.getString(R.string.err_replace_failed_title), msg);
                        activeModalDialog = errDlg;
                        if (errDlg != null) {
                            errDlg.setOnDismissListener(d -> {
                                if (activeModalDialog == d) activeModalDialog = null;
                            });
                        }
                    }
                    return;
                }
                if (finalHasAudio) {
                    dspBakedToRaw = false;
                    dspSubRangeBaked = false;
                    lastEditWasSubRangeBake = false;
                }
                replaceModeArmed = false;
                if (waveform != null) waveform.setSelectionLocked(false);
                userScrolledWhilePaused = false;
                if (waveform != null) {
                    waveform.exitSubEditorMode(finalHasAudio);
                    long total = Math.max(1L, engine.totalFrames());
                    waveform.syncFramesPerBar(total);
                    waveform.setPlayheadFraction(engine.cursorFrames() / (float) total);
                    refreshZoomValue();
                }
                if (timerText != null) {
                    timerText.setText(formatTimer(engine.cursorMs()));
                }
                paint();
                activity().syncFabWithEngine();
                OptionsSheet.showTopPopup(requireContext(),
                        getString(finalHasAudio
                                ? R.string.studio_selection_replaced
                                : R.string.studio_replace_discarded));
                if (onComplete != null) onComplete.run();
            });
        })) {
            releaseStudioIoAndDrain();
        }
    }

    private void startOrResumeCapture() {
        if (!isAdded() || isStudioRawBusy()) {
            rollbackSelectAndReplaceOnCaptureFailure();
            return;
        }
        hideInputStatusBanner();
        stopStudioPreview();
        RawFloatPlayer.releaseWarmSpeaker();
        // Block capture if a phone/VoIP call is active so the mic never records
        // silent 0.0f samples during a call!
        if (RecordingService.isCallActive(requireContext())) {
            rollbackSelectAndReplaceOnCaptureFailure();
            showRestrictionModal(PermissionsHelper.buildActiveCallRestrictionConfig(
                    requireContext(), () -> activePermissionSheet = null));
            return;
        }
        if (fxPanelOpen) {
            setFxPanelVisible(false);
        }
        if (engine.isStartingOrRecording()) {
            rollbackSelectAndReplaceOnCaptureFailure();
            return;
        }
        final boolean wasPaused = (engine.state == RecordingEngine.State.PAUSED);
        final boolean isEditOrRecovery = (editSourceId != -1 || engine.dataBytes > 0);
        final Context appCtx = requireContext().getApplicationContext();
        final int audioSource = preset.audioSource;
        final String presetId = preset.id;

        boolean doInPlaceReplace = false;
        long totalFramesForReplace = 0L;
        long curFramesForReplace = 0L;
        if (engine.hasSession() && engine.dataBytes > 0 && waveform != null) {
            long totalFrames = engine.totalFrames();
            long curFrames = engine.cursorFrames();
            waveform.syncFramesPerBar(totalFrames);
            if (replaceModeArmed && curFrames < totalFrames - Dsp.endToleranceFrames(engine.sessionSampleRate)) {
                // In-place Replace from playhead: snapshot for Undo, keep
                // the entire take forward of curFrames intact (do NOT
                // call waveform.truncateToPlayhead()), and smoothly morph
                // the waveform bars as new audio is recorded!
                doInPlaceReplace = true;
                totalFramesForReplace = totalFrames;
                curFramesForReplace = curFrames;
                replacePassStartFrame = curFrames;
                replaceTargetEndFrame = totalFrames;
                waveform.setReplacingInPlace(true);
                dspBakedToRaw = false;
                dspSubRangeBaked = false;
                lastEditWasSubRangeBake = false;
            } else {
                if (replaceModeArmed) {
                    // Already at end of take: deactivate Replace and append
                    replaceModeArmed = false;
                    waveform.setSelectionLocked(false);
                }
                // Appending new dry audio invalidates the "whole take is
                // baked" flag and any pending sub-range rollback.
                dspBakedToRaw = false;
                dspSubRangeBaked = false;
                lastEditWasSubRangeBake = false;
                replacePassStartFrame = -1L;
                replaceTargetEndFrame = -1L;
                waveform.setReplacingInPlace(false);
            }
        } else {
            replacePassStartFrame = -1L;
            replaceTargetEndFrame = -1L;
            if (waveform != null) {
                waveform.setReplacingInPlace(false);
                waveform.syncFramesPerBar(0L);
            }
        }

        if (getActivity() instanceof MainActivity) {
            ((MainActivity) getActivity()).onStudioAudioStarted();
        }

        final boolean finalInPlaceReplace = doInPlaceReplace;
        final long finalTotalFrames = totalFramesForReplace;
        final long finalCurFrames = curFramesForReplace;
        final File rawFile = engine.rawFile;
        final EditEngine.UndoJournal journal = finalInPlaceReplace ? activeUndoJournal() : null;

        final long myStartToken = ++startToken;
        inFlightStart = true;
        pendingStartCancelled = false;
        studioIoBusy = true;
        updateInputSourceChip();
        paint();
        boolean submitted = executeStudioIo(() -> {
            boolean undoPushed = false;
            Exception captureErr = null;
            long startedGen = -1L;
            try {
                if (finalInPlaceReplace && rawFile != null) {
                    FormatConverter.WavInfo repInfo =
                            FormatConverter.readFloatWav(rawFile);
                    long repFrameBytes = Math.max(1, repInfo.channels) * 4L;
                    long repTouchStart = Math.max(0L, finalCurFrames - Dsp.crossfadeFrameCount(
                            repInfo.sampleRate > 0 ? repInfo.sampleRate : engine.sessionSampleRate));
                    long repByteOff = repInfo.dataStart + repTouchStart * repFrameBytes;
                    long repByteLen = Math.max(0L,
                            (finalTotalFrames - repTouchStart) * repFrameBytes);
                    if (journal != null && journal.recordRangeSnapshot(
                            rawFile, repByteOff, repByteLen)) {
                        undoPushed = true;
                    }
                }
                if (!pendingStartCancelled && myStartToken == startToken) {
                    if (!wasPaused && engine.hasSession()
                            && engine.dataBytes == 0 && !engine.isInSubSession()) {
                        boolean proNow = ProEntitlementManager.get(appCtx).isPro();
                        AudioInputCatalog syncCat = AudioInputCatalog.get(appCtx);
                        int desiredSr = syncCat.getEffectiveSessionSampleRate(proNow);
                        if (engine.sessionSampleRate != desiredSr) {
                            engine.updateEmptySessionSampleRate(desiredSr);
                        }
                        AudioInputDevice.InputChannelMode chMode =
                                syncCat.getEffectiveInputChannelMode(proNow);
                        int desiredCh = (chMode == AudioInputDevice.InputChannelMode.AUTO_STEREO)
                                ? preset.channels : 1;
                        if (engine.channels != desiredCh) {
                            engine.updateEmptySessionChannels(desiredCh);
                        }
                    }
                    if (wasPaused) {
                        startedGen = engine.resumeCapture(appCtx, audioSource);
                    } else {
                        startedGen = engine.startCapture(appCtx, audioSource);
                    }
                    if (startedGen >= 0L) {
                        engine.abortStreaming();
                    }
                }
            } catch (Exception e) {
                captureErr = e;
            }
            final boolean finalUndoPushed = undoPushed;
            final Exception finalErr = captureErr;
            final long finalStartedGen = startedGen;
            completionHandler.post(() -> {
                releaseStudioIoAndDrain();
                boolean isCurrentStart = (myStartToken == startToken);
                boolean wasCancelled = !isCurrentStart || pendingStartCancelled;
                if (isCurrentStart) {
                    inFlightStart = false;
                    pendingStartCancelled = false;
                }
                Runnable chainedAction = isCurrentStart ? pendingPostCancelAction : null;
                if (isCurrentStart) {
                    pendingPostCancelAction = null;
                }
                if (wasCancelled) {
                    boolean deferChainedAction = false;
                    if (finalStartedGen >= 0L && engine.currentCaptureGen() == finalStartedGen) {
                        engine.cancelInFlightStartIfGen(finalStartedGen);
                        final Runnable postPauseAction = chainedAction;
                        boolean submittedPause = executeStudioIo(() -> {
                            try {
                                engine.pauseCaptureIfGen(finalStartedGen);
                            } catch (Exception ignored) {}
                            if (postPauseAction != null) {
                                completionHandler.post(() -> {
                                    if (isAdded() && getView() != null) {
                                        postPauseAction.run();
                                    }
                                });
                            }
                        });
                        if (submittedPause) {
                            deferChainedAction = true;
                        } else {
                            engine.pauseCaptureAsyncIfGen(finalStartedGen);
                        }
                    }
                    if (finalUndoPushed && journal != null) {
                        executeStudioIo(() -> {
                            try { journal.discardTopUndo(); } catch (Exception ignored) {}
                        });
                    }
                    if (waveform != null) waveform.setReplacingInPlace(false);
                    rollbackSelectAndReplaceOnCaptureFailure();
                    if (isAdded() && getView() != null) {
                        paint();
                        syncStudioFabIcon();
                        if (!deferChainedAction && chainedAction != null) {
                            chainedAction.run();
                        }
                    }
                    return;
                }
                if (finalErr == null && finalStartedGen >= 0L) {
                    RecordingService.start(appCtx, presetId);
                }
                if (!isAdded() || getView() == null) {
                    if (finalErr != null || finalStartedGen < 0L) {
                        if (finalUndoPushed && journal != null) {
                            executeStudioIo(() -> {
                                try { journal.discardTopUndo(); } catch (Exception ignored) {}
                            });
                        }
                        rollbackSelectAndReplaceOnCaptureFailure();
                    }
                    return;
                }
                if (finalErr == null && finalStartedGen < 0L) {
                    if (finalUndoPushed && journal != null) {
                        executeStudioIo(() -> {
                            try { journal.discardTopUndo(); } catch (Exception ignored) {}
                        });
                    }
                    if (waveform != null) waveform.setReplacingInPlace(false);
                    rollbackSelectAndReplaceOnCaptureFailure();
                    String capErr = engine.consumeCaptureError(requireContext());
                    if (capErr != null) {
                        Toast.makeText(requireContext(), capErr, Toast.LENGTH_LONG).show();
                    }
                    paint();
                    syncStudioFabIcon();
                    return;
                }
                if (finalErr != null) {
                    if (finalUndoPushed && journal != null) {
                        executeStudioIo(() -> {
                            try { journal.discardTopUndo(); } catch (Exception ignored) {}
                        });
                    }
                    if (waveform != null) waveform.setReplacingInPlace(false);
                    rollbackSelectAndReplaceOnCaptureFailure();
                    Context ctx = getContext();
                    if (ctx != null) {
                        if (finalErr instanceof SecurityException
                                || !PermissionsHelper.hasMicPermission(ctx)) {
                            showMicPermissionModal(
                                    PermissionsHelper.isMicPermanentlyDenied(ctx),
                                    this::startOrResumeCapture);
                        } else if (finalErr instanceof java.io.IOException
                                || (finalErr.getMessage() != null
                                && finalErr.getMessage()
                                        .toLowerCase(java.util.Locale.US)
                                        .contains("space"))) {
                            if (activeModalDialog != null) {
                                try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
                                activeModalDialog = null;
                            }
                            OptionsSheet.setAnchorView(getView());
                            android.app.Dialog errDlg = OptionsSheet.showErrorPopup(ctx,
                                    getString(R.string.a11y_storage_error_title),
                                    getString(R.string.a11y_storage_error_msg));
                            activeModalDialog = errDlg;
                            if (errDlg != null) {
                                errDlg.setOnDismissListener(d -> {
                                    if (activeModalDialog == d) activeModalDialog = null;
                                });
                            }
                        } else {
                            showRestrictionModal(
                                    PermissionsHelper.buildMicInUseRestrictionConfig(
                                            ctx, () -> activePermissionSheet = null), true);
                        }
                    }
                    paint();
                    syncStudioFabIcon();
                    return;
                }
                pendingReplaceUndoJournal = null;
                pendingReplaceUndoPushed = false;
                pendingReplacePeaksPushed = false;
                if (finalUndoPushed && waveform != null) {
                    waveform.recordUndoPeaks();
                }
                if (engine.fellBackToMono) {
                    Toast.makeText(requireContext(), R.string.mono_fallback_toast,
                            Toast.LENGTH_LONG).show();
                }
                if (engine.state == RecordingEngine.State.RECORDING) {
                    if (!wasPaused && !isEditOrRecovery && !fxPanelOpen) {
                        teleprompterArmForTake();
                    } else if (!fxPanelOpen) {
                        setTelePaused(false);
                    }
                }
                if (waveform != null) {
                    waveform.setSampleRate(engine.sessionSampleRate);
                }
                lastPushedCursorFrame = engine.cursorFrames();
                handler.removeCallbacks(tick);
                handler.post(tick);
                scheduleWaveFrame();
                paint();
                syncStudioFabIcon();
            });
        });
        if (!submitted) {
            releaseStudioIoAndDrain();
            if (myStartToken == startToken) {
                inFlightStart = false;
                pendingStartCancelled = false;
            }
            if (waveform != null) waveform.setReplacingInPlace(false);
            rollbackSelectAndReplaceOnCaptureFailure();
        }
    }

    private void pauseTake() {
        if (studioIoBusy && (inFlightStart || engine.isStartingOrRecording())) {
            pendingStartCancelled = true;
            engine.cancelInFlightStartIfAny();
            return;
        }
        if (!engine.isStartingOrRecording() || studioIoBusy) return;
        engine.cancelInFlightStartIfAny();
        studioIoBusy = true;
        if (!executeStudioIo(() -> {
            try {
                engine.pauseCapture();
            } catch (Exception ignored) {}
            final long pausedAtFrame = engine.cursorFrames();
            completionHandler.post(() -> {
                releaseStudioIoAndDrain();
                if (!isAdded() || getView() == null) return;
                setTelePaused(true);
                if (waveform != null) waveform.setReplacingInPlace(false);
                if (replacingSelectionActive) {
                    replaceModeArmed = false;
                    if (waveform != null) waveform.setSelectionLocked(false);
                    finishSelectAndReplaceIfNeeded(() -> {
                        try {
                            if (isAdded() && getView() != null) {
                                paint();
                                syncStudioFabIcon();
                            }
                        } catch (Exception ignored) {}
                    });
                    return;
                }
                long total = Math.max(1L, engine.totalFrames());
                long target = (pausedAtFrame >= 0 && pausedAtFrame <= total)
                        ? pausedAtFrame : total;
                userScrolledWhilePaused = (target < total - Dsp.endToleranceFrames(engine.sessionSampleRate));
                // If the user was in Replace mode and reached the end of the take,
                // Replace auto-deactivates; if they paused mid-take before the end,
                // keep Replace active so the user can disable it manually after pausing!
                if (replaceModeArmed && target >= total - Dsp.endToleranceFrames(engine.sessionSampleRate)) {
                    replaceModeArmed = false;
                }
                if (waveform != null) {
                    waveform.setSelectionLocked(replaceModeArmed);
                }
                engine.seekCursorFrame(target);
                if (waveform != null) {
                    // Do NOT call reloadSelectionPeaksFromWav here! The in-memory
                    // bars were already updated frame-accurately during capture;
                    // reloading from disk re-buckets the whole WAV and changes the
                    // shape of the previous waveform on Pause.
                    waveform.setPlayheadFraction(target / (float) total);
                }
                replacePassStartFrame = -1L;
                replaceTargetEndFrame = -1L;
                if (!replaceModeArmed) {
                    RawFloatPlayer.warmUpSpeaker(engine.sessionSampleRate, engine.channels);
                }
                try {
                    if (isAdded() && getView() != null) {
                        paint();
                        syncStudioFabIcon();
                    }
                } catch (Exception ignored) {}
            });
        })) {
            releaseStudioIoAndDrain();
        }
    }

    private EditEngine.UndoJournal activeUndoJournal() {
        return inSelectAndReplaceEditor && subEditorUndoJournal != null
                ? subEditorUndoJournal : undoJournal;
    }

    // ---- stop: save (convert) or discard ----

    private void doSaveSequence() {
        if (isStudioRawBusy() || !engine.hasSession()) return;
        if (inSelectAndReplaceEditor) {
            closeSelectAndReplaceSubEditor(true, this::doSaveSequenceAfterSplice);
            return;
        }
        // A Stop tap while a Select & Replace take is paused must splice the
        // saved tail back before dispatching, or the save ships a truncated take.
        if (replacingSelectionActive
                && engine.state != RecordingEngine.State.RECORDING) {
            finishSelectAndReplaceIfNeeded(this::doSaveSequenceAfterSplice);
            return;
        }
        doSaveSequenceAfterSplice();
    }

    private void doSaveSequenceAfterSplice() {
        if (!isAdded() || isStudioRawBusy() || !engine.hasSession()) return;
        // Ensure any enabled-but-unbaked FX chain is saved to SharedPreferences
        // and flagged on the engine so ConversionJobs.dispatchSave() bakes it on
        // the background worker thread (after the user answers any Edit
        // Replace-vs-New prompt) without freezing the UI thread!
        if ((fxPanelOpen || fxEverOpened) && dspConfig != null) {
            dspConfig.syncLegacyFieldsFromSlots();
            dspConfig.save(requireContext());
        }
        syncFxBakeRequired();
        final long editId = editSourceId;
        final String editTitle = editSourceTitle;
        if (editId != -1) {
            // Edit punch-in: ask replace-vs-new BEFORE dispatching, so the
            // choice travels with a background job instead of being wiped
            // with the lineage when the fast path misses.
            askEditChoiceUpFront(editId, editTitle);
            return;
        }
        runSaveDispatch(-1, null, false);
    }

    /** Edit punch-in choice, made up front so background saves honour it. */
    private void askEditChoiceUpFront(long editId, String editTitle) {
        if (!isAdded()) return;
        String sessionTitle = engine.takeName != null ? engine.takeName : "";
        String target = editTitle != null && !editTitle.isEmpty()
                ? editTitle : sessionTitle;
        if (activeModalDialog != null) {
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
        }
        fxInspectorSlotIdx = -1;
        fxCatalogOpen = false;
        recordingSettingsOpen = false;
        analysisModalOpen = false;
        analyzerMenuOpen = false;
        fxPresetMenuOpen = false;
        stopModalOpen = false;
        trimChoiceOpen = false;
        fxDeleteAllOpen = false;
        saveChoiceOpen = true;
        OptionsSheet.setAnchorView(getView());
        android.app.Dialog dialog = OptionsSheet.showTwoChoiceModal(requireContext(),
                getString(R.string.save_edits_title),
                getString(R.string.save_edits_msg),
                OptionsSheet.Item.of(R.drawable.ic_check,
                        getString(R.string.edit_replace_short),
                        () -> runSaveDispatch(editId, target, true)),
                OptionsSheet.Item.of(R.drawable.ic_upload,
                        getString(R.string.action_new), () -> {
                            // Save-as-new drops the lineage now; the save
                            // below is an ordinary one.
                            editSourceId = -1;
                            editSourceTitle = null;
                            try {
                                EditLink.clear(requireContext());
                            } catch (Exception ignored) {}
                            runSaveDispatch(-1, null, false);
                        }));
        activeModalDialog = dialog;
        if (dialog != null) {
            dialog.setOnDismissListener(d -> {
                if (activeModalDialog == d) activeModalDialog = null;
                if (!dismissingModalForDestroy && viewAlive.get()) saveChoiceOpen = false;
            });
        }
    }

    /**
     * Runs the save dispatch on a worker thread. When {@code replacing}, the
     * edit target travels into the background job; an adopted fast path
     * applies it directly with no second prompt.
     */
    private void runSaveDispatch(long editId, String replaceTitle,
                                 boolean replacing) {
        if (!isAdded() || saving || !engine.hasSession()) return;
        if (!engine.tryBeginSaving()) return;
        saving = true;
        // Only now that the user actually chose Replace/Save-as-new is it safe
        // to roll back the pre-sub-bake snapshot; doing it before the modal
        // destroyed the edit when the sheet was dismissed.
        final boolean rollbackSubBake = lastEditWasSubRangeBake
                && dspConfig != null && dspConfig.isActive();
        final EditEngine.UndoJournal rollbackJournal =
                rollbackSubBake ? activeUndoJournal() : null;
        if (rollbackSubBake) {
            if (waveform != null) waveform.popUndoPeaks();
            dspBakedToRaw = false;
            dspSubRangeBaked = false;
            lastEditWasSubRangeBake = false;
            engine.setFxBakeRequired(true);
        }
        if (isAdded() && getView() != null) {
            paint();
        }
        final RecordPreset p = preset;
        final SaveFormat s = saveFormat;
        // A4-02: resolve the application context while still attached; the
        // worker thread must not call requireContext() (and get detached
        // mid-save) to finish the save. Snapshot the title and raw too: the
        // failure path below must not read them off a cleared engine.
        final Context appCtx = requireContext().getApplicationContext();
        final java.lang.ref.WeakReference<MainActivity> hostActRef =
                new java.lang.ref.WeakReference<>(isAdded() ? activity() : null);
        final String takeTitle =
                engine.takeName != null ? engine.takeName : "";
        final File saveRaw = engine.rawFile;
        final int saveChannels = engine.channels;
        final int saveSampleRate = engine.sessionSampleRate;
        final long prevEditSourceId = editSourceId;
        final String prevEditSourceTitle = editSourceTitle;
        new Thread(() -> {
            ConversionJobs.SaveResult r = null;
            String fail = null;
            try {
                if (rollbackSubBake) {
                    boolean rolledBack = saveRaw != null
                            && rollbackJournal != null
                            && rollbackJournal.canUndo()
                            && rollbackJournal.undo(saveRaw);
                    if (!rolledBack) {
                        engine.setFxBakeRequired(false);
                        throw new java.io.IOException("Failed to restore pre-FX audio before save");
                    }
                    engine.abortStreaming();
                    engine.dataBytes = RecordingEngine.payloadBytesOf(saveRaw);
                }
                r = ConversionJobs.dispatchSave(
                        appCtx, p, s, null,
                        replacing ? editId : -1,
                        replacing ? replaceTitle : null);
                if (r != null && !r.adopted && r.job != null) {
                    ConversionService.startJob(appCtx, r.job.jobId);
                }
                if (r != null) {
                    EditLink.clear(appCtx);
                    clearRetainedUndoJournals();
                    try {
                        if (engine.rawFile == null || engine.rawFile.equals(saveRaw)) {
                            engine.clearSession();
                        }
                    } catch (Exception ignored) {}
                }
            } catch (Throwable e) {
                fail = e.getMessage() != null ? e.getMessage() : e.toString();
            }
            final ConversionJobs.SaveResult res = r;
            final String failure = fail;
            completionHandler.post(() -> {
                try {
                    saving = false;
                    engine.setSaving(false);
                    if (res == null) {
                        editSourceId = prevEditSourceId;
                        editSourceTitle = prevEditSourceTitle;
                        if (prevEditSourceId != -1 && saveRaw != null) {
                            EditLink.save(appCtx, prevEditSourceId, prevEditSourceTitle,
                                    saveRaw.getAbsolutePath());
                        }
                        if (saveRaw != null) {
                            executeSaveIo(() -> {
                                try {
                                    if (saveRaw.exists()) {
                                        RecordingEngine.writePendingMarker(saveRaw,
                                                takeTitle, saveChannels, saveSampleRate);
                                    }
                                } catch (Exception ignored) {}
                            }, "takeone-save-recovery");
                        }
                        MainActivity hostAct = hostActRef.get();
                        if (hostAct != null) {
                            hostAct.refreshLibraryIfShown();
                            hostAct.syncFabWithEngine();
                        }
                        if (failure != null) {
                            final String failMsg = "save dispatch failed: " + failure;
                            executeSaveIo(() -> {
                                try {
                                    CrashLog.breadcrumb(appCtx, failMsg);
                                } catch (Exception ignored) {}
                            }, "takeone-save-recovery");
                        }
                        if (!isAdded()) return;
                        paint();
                        activity().syncFabWithEngine();
                        OptionsSheet.setAnchorView(getView());
                        OptionsSheet.showResult(requireContext(), false,
                                getString(R.string.convert_failed_title),
                                getString(R.string.convert_failed_msg,
                                        takeTitle));
                        return;
                    }
                    editSourceId = -1;
                    editSourceTitle = null;
                    try {
                        RecordingService.stopService(appCtx);
                    } catch (Exception ignored) {}
                    final Runnable finishSaveUi = () -> {
                        MainActivity act = isAdded() ? activity() : hostActRef.get();
                        if (act != null && !act.isFinishing() && !act.isDestroyed()) {
                            act.refreshLibraryIfShown();
                            act.syncFabWithEngine();
                            act.exitStudio();
                            OptionsSheet.showTopPopup(act,
                                    replacing ? act.getString(R.string.take_replaced)
                                            : act.getString(R.string.take_saved));
                            AdMobManager.get(act).onTakeSaved(act);
                        }
                    };
                    if (res.adopted) {
                        onSaveAdopted(res,
                                saveRaw,
                                replacing ? res.recordingId : -1,
                                replacing ? replaceTitle : null,
                                finishSaveUi);
                    } else {
                        finishSaveUi.run();
                    }
                } catch (Exception ex) {
                    final String exMsg = "completion-block FAILED: " + ex;
                    executeSaveIo(() -> {
                        try {
                            CrashLog.breadcrumb(appCtx, exMsg);
                        } catch (Exception ignored) {}
                    }, "takeone-save-recovery");
                }
            });
        }).start();
    }

    /** Incremental output adopted: persist repository entry off the main thread. */
    private void onSaveAdopted(ConversionJobs.SaveResult res, File raw, long editId,
                               String editTitle, Runnable onCompleteUi) {
        // The file is already converted: record it even if a rotation
        // detached the fragment mid-save. UI feedback below still needs an
        // attached fragment.
        final String resolvedTitle = editTitle != null && !editTitle.isEmpty()
                ? editTitle : res.title;
        final Runnable ioTask = () -> {
            boolean replaceFailed = false;
            if (editId == -1) {
                TakesRepository.addRecordingWithId(res.recordingId, res.file,
                        res.durationMs, resolvedTitle, res.label);
            } else {
                // Replace was chosen up front: apply it directly while preserving
                // the original recording's immutable ID.
                try {
                    TakesRepository.replaceRecording(editId, res.file,
                            res.durationMs, resolvedTitle, res.label);
                } catch (Exception e) {
                    replaceFailed = true;
                }
            }
            if (!replaceFailed) {
                if (raw != null) {
                    RecordingEngine.deletePendingMarker(raw);
                }
                if (res.file != null && !res.file.equals(raw)) {
                    RecordingEngine.deletePendingMarker(res.file);
                }
            }
            final boolean finalReplaceFailed = replaceFailed;
            completionHandler.post(() -> {
                if (editId != -1 && isAdded()) {
                    if (finalReplaceFailed) {
                        OptionsSheet.setAnchorView(getView());
                        OptionsSheet.showResult(requireContext(), false,
                                getString(R.string.err_save_failed), null);
                        return;
                    }
                    editSourceId = -1;
                    try {
                        EditLink.clear(requireContext());
                    } catch (Exception ignored) {}
                }
                if (!finalReplaceFailed && onCompleteUi != null) {
                    onCompleteUi.run();
                }
            });
        };
        try {
            SAVE_IO_EXECUTOR.execute(ioTask);
        } catch (java.util.concurrent.RejectedExecutionException ignored) {
            Thread fallback = new Thread(ioTask, "takeone-save-adopt");
            fallback.setDaemon(true);
            fallback.start();
        }
    }

    private void doDiscardSequence() {
        pendingStartCancelled = true;
        if (engine != null) engine.cancelInFlightStartIfAny();
        if (!isAdded() || saving || !engine.tryBeginSaving()) return;
        saving = true;
        // Discarding abandons any in-flight Select & Replace: drop the flag
        // and snapshot its orphan tail file so nothing leaks or resurrects later.
        replacingSelectionActive = false;
        final File staleTail = replaceSavedTailFile;
        replaceSavedTailFile = null;
        final Context appCtx = requireContext().getApplicationContext();
        final java.lang.ref.WeakReference<MainActivity> actRef =
                new java.lang.ref.WeakReference<>(activity());
        final boolean wasEdit = (editSourceId != -1);
        editSourceId = -1;
        editSourceTitle = null;
        clearRetainedUndoJournals();
        final RecordingEngine eng = engine;
        final RecordingEngine.DetachedSession detached = eng.detachSessionForDiscard();
        EditLink.clear(appCtx);
        saving = false;
        eng.setSaving(false);

        // Leave Studio immediately; never wait for file cleanup or a popup.
        MainActivity act = actRef.get();
        if (act != null) {
            act.exitStudio();
            OptionsSheet.showTopPopup(act,
                    wasEdit ? act.getString(R.string.edit_discarded)
                            : act.getString(R.string.msg_discarded));
        }

        DISCARD_EXECUTOR.execute(() -> {
            if (staleTail != null) {
                // noinspection ResultOfMethodCallIgnored
                staleTail.delete();
            }
            detached.deleteFiles(eng);
            completionHandler.post(() -> {
                if (!eng.hasSession()) {
                    RecordingService.stopService(appCtx);
                }
                MainActivity live = actRef.get();
                if (live != null) live.syncFabWithEngine();
            });
        });
    }

    /**
     * Back-while-recording destructive path: drop the take immediately and
     * leave Studio without opening a second Save/Discard modal.
     */
    public void discardActiveTakeAndLeave() {
        pendingStartCancelled = true;
        if (engine != null) engine.cancelInFlightStartIfAny();
        if (!isAdded() || saving || !engine.tryBeginSaving()) return;
        saving = true;
        replacingSelectionActive = false;
        final File staleTail = replaceSavedTailFile;
        replaceSavedTailFile = null;
        final Context appCtx = requireContext().getApplicationContext();
        editSourceId = -1;
        editSourceTitle = null;
        clearRetainedUndoJournals();
        final RecordingEngine eng = engine;
        final RecordingEngine.DetachedSession detached = eng.detachSessionForDiscard();
        EditLink.clear(appCtx);
        saving = false;
        eng.setSaving(false);
        if (isAdded()) activity().exitStudio();
        DISCARD_EXECUTOR.execute(() -> {
            if (staleTail != null) {
                // noinspection ResultOfMethodCallIgnored
                staleTail.delete();
            }
            detached.deleteFiles(eng);
            completionHandler.post(() -> {
                if (!eng.hasSession()) {
                    RecordingService.stopService(appCtx);
                }
            });
        });
    }

    // ---- two-pane concurrency & edge-case callbacks (called by MainActivity) ----

    public void onExternalTakesDeleted(java.util.Set<Long> deletedIds) {
        pendingStartCancelled = true;
        if (engine != null) engine.cancelInFlightStartIfAny();
        if (editSourceId == -1L || deletedIds == null || !deletedIds.contains(editSourceId)) {
            return;
        }
        stopStudioPreview();
        discardRenderedFxPreview();
        cancelActiveFxPreview();
        replacingSelectionActive = false;
        final File tailToDelete = replaceSavedTailFile;
        replaceSavedTailFile = null;
        inSelectAndReplaceEditor = false;
        replaceModeArmed = false;
        if (waveform != null) {
            waveform.setSelectionLocked(false);
            waveform.exitSubEditorMode(false);
        }
        final Context ctx = getContext() != null ? getContext().getApplicationContext() : null;
        if (ctx != null) {
            RecordingService.stopService(ctx);
        }
        editSourceId = -1L;
        editSourceTitle = null;
        pendingName = null;
        initialSessionBytes = 0L;
        clearRetainedUndoJournals();
        final RecordingEngine eng = engine;
        final RecordingEngine.DetachedSession detached =
                eng != null ? eng.detachSessionForDiscard() : null;
        if (ctx != null) {
            EditLink.clear(ctx);
            Toast.makeText(ctx, ctx.getString(R.string.studio_take_deleted_library), Toast.LENGTH_SHORT).show();
        }
        final java.lang.ref.WeakReference<MainActivity> actRef =
                (getActivity() instanceof MainActivity)
                        ? new java.lang.ref.WeakReference<>((MainActivity) getActivity())
                        : null;
        if (actRef != null && actRef.get() != null) {
            actRef.get().exitStudio();
        }
        DISCARD_EXECUTOR.execute(() -> {
            if (tailToDelete != null) {
                // noinspection ResultOfMethodCallIgnored
                tailToDelete.delete();
            }
            if (detached != null) {
                try { detached.deleteFiles(eng); } catch (Exception ignored) {}
            }
            completionHandler.post(() -> {
                MainActivity live = actRef != null ? actRef.get() : null;
                if (live != null) live.syncFabWithEngine();
            });
        });
    }

    public void onExternalTakeRenamed(long takeId, String newTitle) {
        if (editSourceId == -1L || editSourceId != takeId
                || newTitle == null || newTitle.trim().isEmpty()) {
            return;
        }
        String clean = newTitle.trim();
        editSourceTitle = clean;
        pendingName = clean;
        if (engine != null && engine.hasSession()) {
            engine.takeName = clean;
            Context ctx = getContext() != null ? getContext().getApplicationContext() : null;
            if (ctx != null && engine.rawFile != null) {
                EditLink.save(ctx, editSourceId, clean, engine.rawFile.getAbsolutePath());
            }
        }
        if (statusText != null) {
            statusText.setText(clean);
        }
        if (takeNameView != null) {
            takeNameView.setText(clean);
        }
        lastPaintedName = clean;
        if (isAdded() && getView() != null) {
            paint();
        }
    }

    public boolean isRecordingOrPaused() {
        return engine != null && engine.hasSession()
                && (engine.isStartingOrRecording()
                        || inFlightStart
                        || engine.state == RecordingEngine.State.PAUSED);
    }

    public boolean hasUnsavedChangesForSwitch() {
        if (engine == null || !engine.hasSession()) return false;
        if (inFlightStart || engine.isStartingOrRecording()) return true;
        if (inSelectAndReplaceEditor) return true;
        if (editSourceId == -1L) {
            return engine.dataBytes > 0
                    || engine.state == RecordingEngine.State.PAUSED;
        }
        EditEngine.UndoJournal uj = activeUndoJournal();
        return dspBakedToRaw
                || engine.isInPlaceEdited()
                || (initialSessionBytes > 0 && engine.dataBytes != initialSessionBytes)
                || (uj != null && uj.canUndo());
    }

    public long getOpenEditSourceId() {
        return editSourceId;
    }

    public void pausePreviewIfPlaying() {
        if (studioPreviewPlayer == null && !fxPreviewPreparing) return;
        stopStudioPreview();
        cancelActiveFxPreview();
        if (isAdded() && getView() != null) {
            paintEditorStrip();
            paintFxPanelControls();
            syncStudioFabIcon();
        }
    }

    public void discardAndCloseForExternalSwitch() {
        pendingStartCancelled = true;
        if (engine != null) engine.cancelInFlightStartIfAny();
        stopStudioPreview();
        discardRenderedFxPreview();
        cancelActiveFxPreview();
        replacingSelectionActive = false;
        final File tailToDelete = replaceSavedTailFile;
        replaceSavedTailFile = null;
        inSelectAndReplaceEditor = false;
        replaceModeArmed = false;
        userScrolledWhilePaused = false;
        dspBakedToRaw = false;
        dspSubRangeBaked = false;
        lastEditWasSubRangeBake = false;
        if (fxPanelOpen) {
            fxPanelOpen = false;
            if (fxPanel != null) fxPanel.setVisibility(View.GONE);
            if (telePanel != null) telePanel.setVisibility(View.VISIBLE);
        }
        if (waveform != null) {
            waveform.setSelectionLocked(false);
            waveform.clearSelection();
            waveform.clearFxRegionPeaks();
            waveform.clear();
        }
        final Context ctx = getContext() != null ? getContext().getApplicationContext() : null;
        if (ctx != null) {
            RecordingService.stopService(ctx);
        }
        editSourceId = -1L;
        editSourceTitle = null;
        pendingName = null;
        initialSessionBytes = 0L;
        clearRetainedUndoJournals();
        final RecordingEngine eng = engine;
        final RecordingEngine.DetachedSession detached =
                eng != null ? eng.detachSessionForDiscard() : null;
        if (ctx != null) {
            EditLink.clear(ctx);
        }
        DISCARD_EXECUTOR.execute(() -> {
            if (tailToDelete != null) {
                // noinspection ResultOfMethodCallIgnored
                tailToDelete.delete();
            }
            if (detached != null) {
                try { detached.deleteFiles(eng); } catch (Exception ignored) {}
            }
            handler.post(() -> {
                if (isAdded() && getView() != null) {
                    paint();
                    syncStudioFabIcon();
                }
            });
        });
        if (isAdded() && getView() != null) {
            paint();
            syncStudioFabIcon();
        }
    }

    /** Notification save/cancel finished while the studio is open. */
    private void onBackgroundActionDone(boolean ok, boolean wasCancel, String msg) {
        if (!isAdded() || getView() == null) return;
        if (inSelectAndReplaceEditor) {
            // The notification path already exited/spliced or deleted the
            // engine session; only the in-memory editor mode is left to clear.
            inSelectAndReplaceEditor = false;
            replaceModeArmed = false;
            if (waveform != null) {
                waveform.setSelectionLocked(false);
                waveform.exitSubEditorMode(false);
            }
        }
        if (!engine.hasSession()) {
            editSourceId = -1;
            editSourceTitle = null;
            clearRetainedUndoJournals();
            try {
                EditLink.clear(requireContext());
            } catch (Exception ignored) {}
            paint();
            try {
                activity().syncFabWithEngine();
            } catch (Exception ignored) {}
        }
        String doneTitle;
        if (wasCancel) {
            doneTitle = ok ? getString(R.string.delete_success_title)
                    : getString(R.string.delete_failed_title);
        } else {
            doneTitle = ok ? getString(R.string.convert_done_title)
                    : getString(R.string.convert_failed_title);
        }
        final String resultTitle = doneTitle;
        try {
            OptionsSheet.setAnchorView(getView());
        OptionsSheet.showResult(requireContext(), ok, resultTitle,
                    msg != null ? msg : "",
                    () -> {
                        if (isAdded() && !engine.hasSession()) {
                            activity().exitStudio();
                        } else {
                            paint();
                        }
                    });
        } catch (Exception ignored) {
            if (!engine.hasSession()) {
                try {
                    activity().exitStudio();
                } catch (Exception ignored2) {}
            }
        }
    }

    // ---- ui ----

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (getView() == null || !isAdded()) return;
            try {
                String captureError = engine.consumeCaptureError(requireContext());
                if (captureError != null) {
                    Toast.makeText(requireContext(), captureError,
                            Toast.LENGTH_LONG).show();
                    paint();
                    syncStudioFabIcon();
                }
                boolean live = engine.state == RecordingEngine.State.RECORDING;
                if (live != lastWaveLive) {
                    lastWaveLive = live;
                    waveform.setLive(live);
                    if (!live && engine.hasSession()) {
                        // Do NOT call reloadWaveformCleanly() here! Leaving the
                        // red waveform untouched on Pause prevents the 20x
                        // bar-explosion that filled the whole screen.
                        paintEditorStrip();
                    }
                }
                // Live dBFS meter during both recording AND preview playback!
                float lvl = live ? engine.level
                        : (studioPreviewPlayer != null ? studioPreviewPlayer.level : 0f);
                if (live) {
                    long total = Math.max(1L, engine.totalFrames());
                    long cur = engine.cursorFrames();
                    // If replacing and we reached the end of the original take,
                    // keep recording seamlessly (appending) and auto-deactivate
                    // the Replace button to indicate we are now appending!
                    if (replaceModeArmed
                            && ((replaceTargetEndFrame > 0 && cur >= replaceTargetEndFrame)
                            || cur >= total)) {
                        replaceModeArmed = false;
                        replaceTargetEndFrame = -1L;
                        if (waveform != null) {
                            waveform.setSelectionLocked(false);
                            waveform.setReplacingInPlace(false);
                        }
                        paintEditorStrip();
                        paintFxPanelControls();
                    }
                    timerText.setText(formatTimer(engine.cursorMs()));
                } else if (studioPreviewPlayer != null) {
                    long posMs = studioPreviewPlayer.positionMs();
                    timerText.setText(formatTimer(posMs));
                } else if (fxPanelOpen && fxRenderedPreviewWaveLoaded
                        && fxRenderedPreviewTotalFrames > 0) {
                    long shownFrame = userScrolledWhilePaused
                            ? fxPreviewPlayheadFrame
                            : fxRenderedPreviewTotalFrames;
                    timerText.setText(formatTimer(
                            shownFrame * 1000L
                                    / Math.max(1, engine.sessionSampleRate)));
                } else if (engine.hasSession()) {
                    long shownMs = (engine.cursorFrames() > 0 || userScrolledWhilePaused)
                            ? engine.cursorMs() : engine.durationMs();
                    timerText.setText(formatTimer(shownMs));
                } else {
                    timerText.setText(formatTimer(0));
                }
                float preLvl = (live && engine != null) ? engine.lastPreFaderPeak() : 0f;
                Context ctx = getContext();
                float gainDb = ctx != null
                        ? AudioInputCatalog.get(ctx).getInputGainDb() : 0f;
                boolean gainNonZero = ctx != null
                        && ProEntitlementManager.get(ctx).isPro()
                        && Math.abs(gainDb) > 0.05f;
                dbMeter.setLevels(lvl, preLvl, live && gainNonZero);
                updateClipBadge(dbMeter.isClipping());
                if (zoomValue != null && waveform != null && waveform.historyCount() > 0) {
                    int floor = currentMinZoomBp();
                    if (floor != zoomValue.getMin()) refreshZoomValue();
                }
                advanceTeleprompter();
            } catch (Exception ignored) {}
            if (engine.state != lastPaintedState
                    || inFlightStart != lastPaintedInFlightStart
                    || !String.valueOf(displayName()).equals(lastPaintedName)) {
                paint();
            }
            handler.postDelayed(this, 50);
        }
    };

    private String displayName() {
        if (engine.hasSession() && engine.takeName != null) return engine.takeName;
        return pendingName;
    }

    /** Fills the waveform at 20 bars/sec for an attached edit/recovery file. */
    private void restoreWaveformForAttachedSession() {
        try {
            if (waveform == null || !engine.hasSession()) return;
            waveform.setSampleRate(engine.sessionSampleRate);
            File raw = engine.rawFile;
            if (raw == null || !raw.exists()) return;
            if (engine.dataBytes <= 0) return;
            if (waveform.historyCount() > 0) {
                maybeResumeRestoredStudioPreview();
                return;
            }
            RecordingEngine.LivePeaksSnapshot snap = engine.snapshotLivePeaks();
            if (snap != null && snap.overviewCount > 0) {
                waveform.adoptLivePeaksSnapshot(snap);
                if (!engine.isStartingOrRecording()) {
                    long total = engine.totalFrames();
                    waveform.syncFramesPerBar(total);
                    applyRestoredOrEndWaveformPosition(total);
                } else {
                    if (hasPendingWaveformRestore && pendingRestoredWfZoom > 0f) {
                        waveform.setZoom(pendingRestoredWfZoom);
                    }
                    clearPendingWaveformRestore();
                }
                refreshZoomValue();
                if (pendingModeRestore != null) {
                    Bundle pending = pendingModeRestore;
                    pendingModeRestore = null;
                    restoreEditingMode(pending);
                }
                paintEditorStrip();
                maybeResumeRestoredStudioPreview();
                return;
            }
            waveform.loadFromFloatWavTwentyHz(raw, () -> {
                if (isAdded() && getView() != null) {
                    long total = engine.totalFrames();
                    waveform.syncFramesPerBar(total);
                    engine.seedLivePeaks(waveform.copyHistorySnapshot(),
                            waveform.historyCount(), waveform.getFramesPerBar(), total);
                    if (!engine.isStartingOrRecording()) {
                        applyRestoredOrEndWaveformPosition(total);
                    } else {
                        if (hasPendingWaveformRestore && pendingRestoredWfZoom > 0f) {
                            waveform.setZoom(pendingRestoredWfZoom);
                        }
                        clearPendingWaveformRestore();
                    }
                    refreshZoomValue();
                    // A rotation restores the editing mode only once the bars
                    // exist: selection ranges need a bucket count.
                    if (pendingModeRestore != null) {
                        Bundle pending = pendingModeRestore;
                        pendingModeRestore = null;
                        restoreEditingMode(pending);
                    }
                    paintEditorStrip();
                    maybeResumeRestoredStudioPreview();
                }
            });
        } catch (Exception ignored) {}
    }

    private void maybeResumeRestoredStudioPreview() {
        if (!pendingRestoreStudioPreview) return;
        final boolean withLiveFx = pendingRestoreStudioPreviewLiveFx;
        pendingRestoreStudioPreview = false;
        pendingRestoreStudioPreviewLiveFx = false;
        handler.post(() -> {
            if (!isAdded() || getView() == null) return;
            if (!engine.hasSession() || engine.isStartingOrRecording()) return;
            if (studioPreviewPlayer == null) {
                toggleStudioPreview(withLiveFx);
            }
        });
    }

    private void clearPendingWaveformRestore() {
        hasPendingWaveformRestore = false;
        pendingRestoredWfZoom = -1f;
        pendingRestoredCursorFrame = -1L;
        pendingRestoredPlayheadFrac = -1f;
    }

    private void applyRestoredOrEndWaveformPosition(long total) {
        if (hasPendingWaveformRestore) {
            long targetCursor = pendingRestoredCursorFrame >= 0L
                    ? Math.max(0L, Math.min(total, pendingRestoredCursorFrame))
                    : total;
            float targetFrac = pendingRestoredPlayheadFrac >= 0f
                    ? Math.max(0f, Math.min(1f, pendingRestoredPlayheadFrac))
                    : (total > 0L ? (float) targetCursor / (float) total : 1f);
            float targetZoom = pendingRestoredWfZoom;
            clearPendingWaveformRestore();
            if (targetZoom > 0f) {
                waveform.setZoom(targetZoom);
            }
            engine.seekCursorFrame(targetCursor);
            waveform.setPlayheadFraction(targetFrac);
        } else {
            engine.seekCursorFrame(total);
            waveform.setPlayheadFraction(1f);
        }
    }

    /**
     * Chooses the preview chain. FX Preview asks for the live rack; the main
     * Play/Pause FAB asks for a dry pass so it always auditions the audio in
     * its current (already-applied) state. Once a whole take is baked the raw
     * samples are already wet, so even a live request must not process again;
     * a fresh selection after a sub-range bake is the one exception.
     */
    static DspChain.Config previewConfigFor(boolean withLiveFx, boolean baked,
                                            boolean subBaked, boolean hasSelection,
                                            DspChain.Config cfg) {
        boolean applyLive = withLiveFx
                && (!baked || (subBaked && hasSelection));
        return applyLive && cfg != null ? cfg : new DspChain.Config();
    }

    /**
     * Range audition cue: start from the playhead when it is inside the
     * range, otherwise from the range start. A playhead parked exactly on the
     * range end restarts the range instead of producing an empty pass.
     */
    static long auditionStartFrame(long start, long end, long cue) {
        if (end <= start) return start;
        if (cue > start && cue < end) return cue;
        return start;
    }

    private void toggleStudioPreview(boolean withLiveFx) {
        if (!isAdded()) return;
        if (studioPreviewPlayer != null) {
            boolean sameMode = previewPlaysLiveFx == withLiveFx;
            stopStudioPreview();
            paintEditorStrip();
            if (sameMode) return;
        }
        if (fxPreviewPreparing) {
            cancelRenderedFxPreviewRender();
            paintEditorStrip();
            paintFxPanelControls();
            return;
        }
        if (engine.isStartingOrRecording()) return;
        if (RecordingService.isCallActive(requireContext())) {
            showRestrictionModal(PermissionsHelper.buildActiveCallRestrictionConfig(
                    requireContext(), () -> activePermissionSheet = null));
            return;
        }
        File raw = engine.rawFile;
        if (raw == null || !raw.exists() || waveform == null) return;
        if (withLiveFx && fxPanelOpen && rackHasOfflineEffects()
                && !(dspBakedToRaw && !dspSubRangeBaked)) {
            if (fxRenderedPreviewWaveLoaded && fxRenderedPreviewFile != null
                    && fxRenderedPreviewFile.exists()
                    && fxRenderedPreviewTotalFrames > 0) {
                playLoadedRenderedFxPreview();
            } else {
                startRenderedFxPreview(raw, previewConfigFor(true,
                        dspBakedToRaw, dspSubRangeBaked, true, dspConfig));
            }
            return;
        }
        final int previewGen = ++studioPreviewGen;
        final DspChain.Config activeCfg = previewConfigFor(withLiveFx,
                dspBakedToRaw, dspSubRangeBaked,
                waveform.hasSelection(), dspConfig);
        executeStudioIo(() -> {
            final RawFloatPlayer[] slot = new RawFloatPlayer[1];
            DspChain dsp = null;
            long totalFrames = 0L;
            try {
                FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
                if (info.channels < 1 || info.channels > 2) return;
                totalFrames = info.dataBytes / 4 / info.channels;
                if (totalFrames <= 0) return;
                dsp = new DspChain(info.channels, activeCfg);
                slot[0] = new RawFloatPlayer(raw, completed -> handler.post(() -> {
                    if (studioPreviewPlayer == slot[0]) {
                        studioPreviewPlayer = null;
                        previewPlaysLiveFx = false;
                        livePreviewDsp = null;
                        abandonPreviewAudioFocus();
                        if (getContext() != null) {
                            AdMobManager.get(getContext()).setStudioAudioPlaybackActive(false);
                        }
                        try {
                            slot[0].stop();
                        } catch (Exception ignored) {}
                        if (engine.hasSession() && !engine.isStartingOrRecording()) {
                            long totalF = Math.max(1L, engine.totalFrames());
                            float endFrac = fxPanelOpen
                                    ? fxApplyTargetEnd
                                    : (waveform != null
                                            ? waveform.selectionEndFraction() : 1f);
                            boolean hasRange = fxPanelOpen
                                    ? fxApplyTargetHasSelection
                                    : (waveform != null && waveform.hasSelection());
                            long endF = completed
                                    ? (hasRange
                                            ? Math.round(endFrac * totalF)
                                            : totalF)
                                    : slot[0].positionFrames();
                            userScrolledWhilePaused = (endF < totalF - Dsp.endToleranceFrames(engine.sessionSampleRate));
                            engine.seekCursorFrame(endF);
                            if (waveform != null) {
                                waveform.setPlayheadFraction(endF / (float) totalF);
                            }
                            if (timerText != null) {
                                timerText.setText(formatTimer(engine.cursorMs()));
                            }
                        }
                        paintEditorStrip();
                        paintFxPanelControls();
                    }
                }));
            } catch (Exception e) {
                handler.post(() -> {
                    if (previewGen == studioPreviewGen && isAdded()) {
                        stopStudioPreview();
                        paintEditorStrip();
                    }
                });
                return;
            }
            final DspChain readyDsp = dsp;
            final RawFloatPlayer player = slot[0];
            final long readyTotalFrames = totalFrames;
            handler.post(() -> {
                if (!isAdded() || previewGen != studioPreviewGen
                        || engine.isStartingOrRecording()
                        || waveform == null) {
                    try { player.stop(); } catch (Exception ignored) {}
                    return;
                }
                try {
                    livePreviewDsp = readyDsp;
                    player.setDspChain(livePreviewDsp);
                    if (!requestPreviewAudioFocus()) {
                        try { player.stop(); } catch (Exception ignored) {}
                        stopStudioPreview();
                        paintEditorStrip();
                        paintFxPanelControls();
                        return;
                    }
                    if (getActivity() instanceof MainActivity) {
                        ((MainActivity) getActivity()).onStudioAudioStarted();
                    }
                    if (getContext() != null) {
                        AdMobManager.get(getContext()).setStudioAudioPlaybackActive(true);
                    }
                    studioPreviewPlayer = player;
                    scheduleWaveFrame();
                    previewPlaysLiveFx = withLiveFx;
                    previewPlaysRenderedFx = false;
                    // In effects mode the audition follows the frozen apply target,
                    // not whatever happens to be selected right now.
                    boolean rangeSel = fxPanelOpen
                            ? fxApplyTargetHasSelection
                            : waveform.hasSelection();
                    float rangeStart = fxPanelOpen
                            ? fxApplyTargetStart
                            : waveform.selectionStartFraction();
                    float rangeEnd = fxPanelOpen
                            ? fxApplyTargetEnd
                            : waveform.selectionEndFraction();
                    if (rangeSel) {
                        long start = Math.round(rangeStart * readyTotalFrames);
                        long end = Math.round(rangeEnd * readyTotalFrames);
                        start = auditionStartFrame(start, end,
                                Math.max(0L, Math.min(readyTotalFrames,
                                        engine.cursorFrames())));
                        if (end > start) {
                            player.playRange(start, end);
                        } else {
                            player.playFrom(0);
                        }
                    } else {
                        // Play from the current playhead position! If parked at the very
                        // end of the take (within 25ms), rewind to 0 so Preview plays the take.
                        long start = engine.cursorFrames();
                        if (start >= readyTotalFrames - Dsp.endPlayheadToleranceFrames(engine.sessionSampleRate)) {
                            start = 0;
                            engine.seekCursorFrame(0);
                            waveform.setPlayheadFraction(0f);
                        }
                        player.playFrom(start);
                    }
                } catch (Exception e) {
                    stopStudioPreview();
                }
                paintEditorStrip();
            });
        });
    }

    /**
     * Auditions duration-changing offline FX without touching the session:
     * a cache copy is processed in the background, then the waveform and
     * player are pointed at that copy so the new length is visible while it
     * plays. Stop still applies the rack to the real raw file.
     */
    private void startRenderedFxPreview(File raw, DspChain.Config activeCfg) {
        if (fxPreviewPreparing || isStudioRawBusy() || !isAdded()
                || waveform == null || raw == null) return;
        final DspChain.Config cfg = activeCfg;
        final float startFrac = fxApplyTargetStart;
        final float endFrac = fxApplyTargetEnd;
        final boolean hasRange = fxApplyTargetHasSelection;
        final int gen = ++fxPreviewRenderGen;
        final int baseBuckets = waveform.getBaseHistoryCount();
        final File cacheDir = requireContext().getCacheDir();
        final String rawPath = raw.getAbsolutePath();
        fxPreviewPreparing = true;
        studioIoBusy = true;
        paintEditorStrip();
        paintFxPanelControls();
        boolean submitted = executeStudioIo(() -> {
            File temp = null;
            final int ch;
            final long total;
            final long start;
            final long end;
            ConversionJobs.beginRawRead(rawPath);
            try {
                FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
                ch = Math.max(1, info.channels);
                total = info.dataBytes / 4 / ch;
                if (total <= 0) throw new IllegalStateException("empty");
                start = hasRange ? Math.round(startFrac * total) : 0L;
                long rawEnd = hasRange ? Math.round(endFrac * total) : total;
                end = rawEnd <= start ? total : rawEnd;
                temp = File.createTempFile("takeone_fxpreview_", ".wav",
                        cacheDir);
                EditEngine.copyFile(raw, temp);
            } catch (Throwable t) {
                if (temp != null) {
                    // noinspection ResultOfMethodCallIgnored
                    temp.delete();
                }
                completionHandler.post(() -> {
                    releaseStudioIoAndDrain();
                    if (gen != fxPreviewRenderGen) return;
                    fxPreviewPreparing = false;
                    if (!isAdded() || getView() == null) return;
                    if (fxHint != null) {
                        fxHint.setText(R.string.fx_preview_render_failed);
                    }
                    paintEditorStrip();
                    paintFxPanelControls();
                });
                return;
            } finally {
                ConversionJobs.endRawRead(rawPath);
            }
            completionHandler.post(() -> releaseStudioIoAndDrain());
            final File workTemp = temp;
            if (!executeFxPreview(() -> {
                if (gen != fxPreviewRenderGen || !viewAlive.get()) {
                    // noinspection ResultOfMethodCallIgnored
                    workTemp.delete();
                    return;
                }
                try {
                    DspChain chain = new DspChain(ch, cfg);
                    long regionEnd = end;
                    long newTotal = total;
                    for (AudioProcessor proc : chain.offlineProcessors()) {
                        long next = EditEngine.applyLengthChangingEffectToRange(
                                workTemp, start, regionEnd, proc, null);
                        if (next < 0) throw new IllegalStateException("render failed");
                        regionEnd = Math.max(start, Math.min(next, next - (newTotal - regionEnd)));
                        newTotal = next;
                    }
                    if (chain.hasInPlaceProcessors()) {
                        DspChain inPlace = new DspChain(ch, cfg);
                        inPlace.clearOfflineProcessors();
                        EditEngine.applyDspToRange(workTemp, start, regionEnd,
                                inPlace, null);
                    }
                    final File rendered = workTemp;
                    final long renderedTotal = newTotal;
                    final long renderedEnd = regionEnd;
                    long rawTotal = Math.max(1L, total);
                    long rFrames = Math.max(1L, regionEnd - start);
                    int regionBuckets = Math.max(1, Math.min(8192,
                            Math.round((float) rFrames * baseBuckets / rawTotal)));
                    float[] peaks = null;
                    try {
                        peaks = Dsp.loadPeaks(rendered,
                                Math.max(regionBuckets * 2, baseBuckets));
                    } catch (Exception ignored) {
                        peaks = null;
                    }
                    if (gen != fxPreviewRenderGen || !viewAlive.get()) {
                        // noinspection ResultOfMethodCallIgnored
                        rendered.delete();
                        return;
                    }
                    final float[] precomputedPeaks = peaks;
                    final int outBuckets = regionBuckets;
                    handler.post(() -> {
                        if (gen != fxPreviewRenderGen || !isAdded() || !fxPanelOpen) {
                            final File staleRendered = rendered;
                            DISCARD_EXECUTOR.execute(() -> {
                                // noinspection ResultOfMethodCallIgnored
                                staleRendered.delete();
                            });
                            return;
                        }
                        fxPreviewPreparing = false;
                        beginRenderedFxPreview(rendered, renderedTotal, start,
                                renderedEnd, precomputedPeaks, outBuckets);
                    });
                } catch (Throwable t) {
                    // noinspection ResultOfMethodCallIgnored
                    workTemp.delete();
                    handler.post(() -> {
                        if (gen != fxPreviewRenderGen) return;
                        fxPreviewPreparing = false;
                        if (isAdded() && fxHint != null) {
                            fxHint.setText(R.string.fx_preview_render_failed);
                        }
                        paintEditorStrip();
                        paintFxPanelControls();
                    });
                }
            })) {
                // noinspection ResultOfMethodCallIgnored
                workTemp.delete();
                handler.post(() -> {
                    if (gen != fxPreviewRenderGen) return;
                    fxPreviewPreparing = false;
                    paintEditorStrip();
                    paintFxPanelControls();
                });
            }
        });
        if (!submitted) {
            releaseStudioIoAndDrain();
            fxPreviewPreparing = false;
            paintEditorStrip();
            paintFxPanelControls();
        }
    }

    private void beginRenderedFxPreview(File rendered, long totalFrames,
                                        long startFrame, long regionEndFrame,
                                        float[] precomputedPeaks,
                                        int regionBuckets) {
        if (!isAdded() || waveform == null || !fxPanelOpen) {
            final File staleRendered = rendered;
            executeStudioIo(() -> {
                // noinspection ResultOfMethodCallIgnored
                staleRendered.delete();
            });
            return;
        }
        if (fxRenderedPreviewFile != null && fxRenderedPreviewFile != rendered) {
            final File stalePreview = fxRenderedPreviewFile;
            fxRenderedPreviewFile = null;
            executeStudioIo(() -> {
                // noinspection ResultOfMethodCallIgnored
                stalePreview.delete();
            });
        }
        fxRenderedPreviewFile = rendered;
        fxRenderedPreviewTotalFrames = totalFrames;
        fxRenderedPreviewStartFrame = startFrame;
        fxRenderedPreviewEndFrame = regionEndFrame;
        try {
            long rawTotal = Math.max(1L, engine.totalFrames());
            long rFrames = Math.max(1L, regionEndFrame - startFrame);
            float[] fullPeaks = precomputedPeaks != null
                    ? precomputedPeaks : new float[0];
            float[] regionPeaks = new float[regionBuckets];
            if (fullPeaks.length > 0 && totalFrames > 0) {
                for (int b = 0; b < regionBuckets; b++) {
                    long f = startFrame + (b * rFrames / regionBuckets);
                    int idx = Math.min(fullPeaks.length - 1,
                            Math.max(0, (int) (f * fullPeaks.length / totalFrames)));
                    regionPeaks[b] = fullPeaks[idx];
                }
            }
            waveform.setFxRegionStretchedPeaks(regionPeaks,
                    fxApplyTargetStart, fxApplyTargetEnd, totalFrames);
            fxRenderedPreviewWaveLoaded = true;
            fxPreviewPlayheadFrame = startFrame;
            waveform.setPlayheadFraction(
                    startFrame / (float) Math.max(1L, totalFrames));
            refreshZoomValue();
            playLoadedRenderedFxPreview();
        } catch (Exception e) {
            final File staleRendered = rendered;
            executeStudioIo(() -> {
                // noinspection ResultOfMethodCallIgnored
                staleRendered.delete();
            });
            fxRenderedPreviewFile = null;
            fxRenderedPreviewTotalFrames = 0;
            if (fxRenderedPreviewWaveLoaded) {
                restoreRawWaveformAfterRenderedPreview();
            }
            paintEditorStrip();
            paintFxPanelControls();
        }
    }

    /**
     * Plays the already-rendered live FX preview file across the stretched
     * FX region `[fxRenderedPreviewStartFrame, fxRenderedPreviewEndFrame)`
     * without re-rendering or resetting the timeline.
     */
    private void playLoadedRenderedFxPreview() {
        final File rendered = fxRenderedPreviewFile;
        final long totalFrames = fxRenderedPreviewTotalFrames;
        if (!isAdded() || waveform == null || !fxPanelOpen
                || rendered == null || !rendered.exists() || totalFrames <= 0) {
            return;
        }
        final long start = auditionStartFrame(fxRenderedPreviewStartFrame,
                fxRenderedPreviewEndFrame, fxPreviewPlayheadFrame);
        fxPreviewPlayheadFrame = start;
        waveform.setPlayheadFraction(start / (float) totalFrames);
        final int previewGen = ++studioPreviewGen;
        executeStudioIo(() -> {
            final RawFloatPlayer[] slot = new RawFloatPlayer[1];
            try {
                slot[0] = new RawFloatPlayer(rendered, completed -> handler.post(() -> {
                    if (studioPreviewPlayer != slot[0]) return;
                    studioPreviewPlayer = null;
                    previewPlaysLiveFx = false;
                    previewPlaysRenderedFx = false;
                    livePreviewDsp = null;
                    abandonPreviewAudioFocus();
                    if (getContext() != null) {
                        AdMobManager.get(getContext()).setStudioAudioPlaybackActive(false);
                    }
                    try {
                        slot[0].stop();
                    } catch (Exception ignored) {}
                    if (fxRenderedPreviewFile == rendered && totalFrames > 0) {
                        long endPos = completed
                                ? fxRenderedPreviewEndFrame
                                : Math.max(fxRenderedPreviewStartFrame,
                                        Math.min(fxRenderedPreviewEndFrame,
                                                slot[0].positionFrames()));
                        fxPreviewPlayheadFrame = endPos;
                        userScrolledWhilePaused = !completed;
                        if (waveform != null) {
                            waveform.setPlayheadFraction(
                                    endPos / (float) totalFrames);
                        }
                        if (timerText != null) {
                            long shown = completed ? totalFrames : endPos;
                            timerText.setText(formatTimer(shown * 1000L
                                    / Math.max(1, engine.sessionSampleRate)));
                        }
                    }
                    paintEditorStrip();
                    paintFxPanelControls();
                    syncStudioFabIcon();
                }));
            } catch (Exception ignored) {
                handler.post(() -> {
                    if (previewGen == studioPreviewGen && isAdded()) {
                        studioPreviewPlayer = null;
                        previewPlaysLiveFx = false;
                        previewPlaysRenderedFx = false;
                        abandonPreviewAudioFocus();
                        if (getContext() != null) {
                            AdMobManager.get(getContext()).setStudioAudioPlaybackActive(false);
                        }
                        paintEditorStrip();
                        paintFxPanelControls();
                    }
                });
                return;
            }
            final RawFloatPlayer player = slot[0];
            handler.post(() -> {
                if (!isAdded() || previewGen != studioPreviewGen
                        || !fxPanelOpen || waveform == null
                        || engine.isStartingOrRecording()
                        || fxRenderedPreviewFile != rendered) {
                    try { player.stop(); } catch (Exception ignored) {}
                    return;
                }
                try {
                    player.setDspChain(null);
                    if (!requestPreviewAudioFocus()) {
                        try { player.stop(); } catch (Exception ignored) {}
                        stopStudioPreview();
                        paintEditorStrip();
                        paintFxPanelControls();
                        return;
                    }
                    if (getActivity() instanceof MainActivity) {
                        ((MainActivity) getActivity()).onStudioAudioStarted();
                    }
                    if (getContext() != null) {
                        AdMobManager.get(getContext()).setStudioAudioPlaybackActive(true);
                    }
                    studioPreviewPlayer = player;
                    previewPlaysLiveFx = true;
                    previewPlaysRenderedFx = true;
                    scheduleWaveFrame();
                    if (fxRenderedPreviewEndFrame > start) {
                        player.playRange(start, fxRenderedPreviewEndFrame);
                    } else {
                        player.playFrom(start);
                    }
                    paintEditorStrip();
                    paintFxPanelControls();
                } catch (Exception ignored) {
                    try { player.stop(); } catch (Exception ignored2) {}
                    studioPreviewPlayer = null;
                    previewPlaysLiveFx = false;
                    previewPlaysRenderedFx = false;
                    abandonPreviewAudioFocus();
                    if (getContext() != null) {
                        AdMobManager.get(getContext()).setStudioAudioPlaybackActive(false);
                    }
                    paintEditorStrip();
                    paintFxPanelControls();
                }
            });
        });
    }

    private void cancelRenderedFxPreviewRender() {
        fxPreviewRenderGen++;
        fxPreviewPreparing = false;
    }

    /** Drops a rendered preview and returns the waveform to the session raw. */
    private void discardRenderedFxPreview() {
        if (fxRenderedPreviewFile != null) {
            final File stalePreview = fxRenderedPreviewFile;
            fxRenderedPreviewFile = null;
            executeStudioIo(() -> {
                // noinspection ResultOfMethodCallIgnored
                stalePreview.delete();
            });
        }
        fxRenderedPreviewTotalFrames = 0;
        fxRenderedPreviewStartFrame = 0;
        fxRenderedPreviewEndFrame = 0;
        fxPreviewPlayheadFrame = 0;
        previewPlaysRenderedFx = false;
        if (fxRenderedPreviewWaveLoaded) {
            restoreRawWaveformAfterRenderedPreview();
        }
    }

    private void restoreRawWaveformAfterRenderedPreview() {
        fxRenderedPreviewWaveLoaded = false;
        if (waveform != null) {
            waveform.clearFxRegionPeaks();
            long total = Math.max(1L, engine.totalFrames());
            waveform.syncFramesPerBar(total);
            long cur = Math.max(0L, Math.min(total, engine.cursorFrames()));
            waveform.setPlayheadFraction(cur / (float) total);
            refreshZoomValue();
        }
        if (timerText != null && engine.hasSession()) {
            timerText.setText(formatTimer(engine.cursorMs()));
        }
    }

    private void stopStudioPreview() {
        studioPreviewGen++;
        abandonPreviewAudioFocus();
        RawFloatPlayer player = studioPreviewPlayer;
        boolean wasRendered = previewPlaysRenderedFx;
        studioPreviewPlayer = null;
        previewPlaysLiveFx = false;
        previewPlaysRenderedFx = false;
        livePreviewDsp = null;
        if (getContext() != null) {
            AdMobManager.get(getContext()).setStudioAudioPlaybackActive(false);
        }
        if (fxPreviewPreparing) cancelRenderedFxPreviewRender();
        if (player != null) {
            long lastFrame = player.positionFrames();
            try {
                player.stop();
            } catch (Exception ignored) {}
            if (wasRendered && fxPanelOpen && fxRenderedPreviewWaveLoaded
                    && fxRenderedPreviewTotalFrames > 0) {
                // Keep the stretched FX timeline and rendered preview WAV intact
                // when pausing or scrubbing in FX mode!
                lastFrame = Math.max(fxRenderedPreviewStartFrame,
                        Math.min(fxRenderedPreviewEndFrame, lastFrame));
                fxPreviewPlayheadFrame = lastFrame;
                userScrolledWhilePaused = true;
                if (waveform != null) {
                    waveform.setPlayheadFraction(
                            lastFrame / (float) fxRenderedPreviewTotalFrames);
                }
                if (timerText != null) {
                    timerText.setText(formatTimer(lastFrame * 1000L
                            / Math.max(1, engine.sessionSampleRate)));
                }
            } else if (engine.hasSession()
                    && !engine.isStartingOrRecording()) {
                long totalF = Math.max(1L, engine.totalFrames());
                userScrolledWhilePaused = (lastFrame < totalF - Dsp.endToleranceFrames(engine.sessionSampleRate));
                engine.seekCursorFrame(lastFrame);
                if (waveform != null) {
                    waveform.setPlayheadFraction(lastFrame / (float) totalF);
                }
                if (timerText != null) {
                    timerText.setText(formatTimer(engine.cursorMs()));
                }
            }
        }
        // NOTE: Do NOT set btnPreviewPlay.setText("▶ Preview") or reset its
        // background here! btnPreviewPlay is the "Replace" toggle button and
        // is styled exclusively by paintEditorStrip() based on replaceModeArmed.
        if (btnPreviewPlay != null && isAdded()) {
            paintEditorStrip();
        }
    }

    private void paintEditorStrip() {
        if (editorStrip == null || !isAdded()) return;
        // Keep the audio editing rack always visible in Studio; only enable its
        // buttons when the recording is in the PAUSED state with audio.
        if (editorStrip.getVisibility() != View.VISIBLE
                || (editorConsoleDock != null && editorConsoleDock.getVisibility() != View.VISIBLE)) {
            setEditorStripVisible(View.VISIBLE, true);
            editorStrip.setAlpha(1f);
            editorStrip.setTranslationY(0f);
        }
        boolean canEdit = isSessionEditable();
        if (!canEdit && studioPreviewPlayer != null) {
            stopStudioPreview();
        }

        boolean proUnlocked = true;

        boolean hasSel = proUnlocked && canEdit && !replaceModeArmed
                && waveform != null && waveform.hasSelection();
        // Effects mode is a separate mode: the rack owns the selection and the
        // transport, so every other editing action is locked until it closes.
        //
        // Button state rules (TakeOne v1.3.0 is 100% free with all FX tools unlocked):
        // - Active buttons are visually enabled (alpha = 1f, 0xFFF2F4F7)
        //   and clickable (setEnabled(true), setClickable(true)).
        // - Disabled buttons (e.g. before/during recording when !canEdit,
        //   Undo/Redo with no history, or buttons locked by Replace/FX mode)
        //   are visually disabled (alpha = 0.35f, 0xFF5D6672) and
        //   NON-clickable (setEnabled(false), setClickable(false)).
        boolean fxMode = proUnlocked && canEdit && fxPanelOpen;
        boolean othersEnabled = proUnlocked && canEdit && !replaceModeArmed && !fxMode;
        boolean selectEnabled = proUnlocked && canEdit && !replaceModeArmed;
        boolean replaceEnabled = proUnlocked && canEdit && !fxMode;
        long durMs = Math.max(1L, engine.durationMs());

        // 1) Replace Mode Toggle Button (btnPreviewPlay):
        if (btnPreviewPlay != null) {
            boolean showReplaceActive = proUnlocked && replaceModeArmed
                    && (canEdit || engine.isStartingOrRecording());
            boolean tapAllowed = canEdit && (!proUnlocked || replaceEnabled);
            btnPreviewPlay.setText(R.string.edit_replace_short);
            int col = showReplaceActive ? 0xFFFFFFFF
                    : (replaceEnabled ? 0xFFF2F4F7 : 0xFF8A95A5);
            btnPreviewPlay.setSelected(showReplaceActive);
            applyEditorChipState(btnPreviewPlay, showReplaceActive, tapAllowed,
                    replaceEnabled ? 1f : (showReplaceActive ? 0.75f : 0.55f),
                    showReplaceActive ? R.drawable.bg_chip_selected : R.drawable.bg_chip,
                    col, R.drawable.ic_edit_replace);
        }

        // 2) Select Button:
        if (btnSelectRange != null) {
            boolean tapAllowed = !proUnlocked || selectEnabled;
            btnSelectRange.setText(R.string.edit_select);
            int col = !selectEnabled ? 0xFF8A95A5
                    : (hasSel ? 0xFFFFFFFF : 0xFFF2F4F7);
            btnSelectRange.setSelected(hasSel);
            applyEditorChipState(btnSelectRange, hasSel, tapAllowed,
                    selectEnabled ? 1f : 0.55f,
                    hasSel ? R.drawable.bg_chip_selected : R.drawable.bg_chip,
                    col, R.drawable.ic_edit_select);
        }

        // 3) Select & Replace Button:
        if (btnReplaceSeg != null) {
            boolean tapAllowed = !proUnlocked || othersEnabled;
            int targetReplaceSegVis = inSelectAndReplaceEditor ? View.GONE : View.VISIBLE;
            if (btnReplaceSeg.getVisibility() != targetReplaceSegVis) {
                if (editorStrip instanceof ViewGroup && editorStrip.isLaidOut()) {
                    beginPanelTransition((ViewGroup) editorStrip, 180L);
                }
                btnReplaceSeg.setVisibility(targetReplaceSegVis);
            }
            btnReplaceSeg.setText(R.string.edit_select_replace);
            int col = othersEnabled ? 0xFFF2F4F7 : 0xFF8A95A5;
            applyEditorChipState(btnReplaceSeg, false, tapAllowed,
                    othersEnabled ? 1f : 0.55f, R.drawable.bg_chip,
                    col, R.drawable.ic_edit_select_replace);
        }

        // 4) Trim Button:
        if (btnTrimCrop != null) {
            boolean tapAllowed = !proUnlocked || othersEnabled;
            btnTrimCrop.setText(R.string.edit_trim);
            int col = othersEnabled ? 0xFFF2F4F7 : 0xFF8A95A5;
            applyEditorChipState(btnTrimCrop, false, tapAllowed,
                    othersEnabled ? 1f : 0.55f, R.drawable.bg_chip,
                    col, R.drawable.ic_edit_trim);
        }

        // 5) FX Button:
        if (btnDspFx != null) {
            boolean fxAvailable = proUnlocked && canEdit && !replaceModeArmed;
            boolean tapAllowed = !proUnlocked || fxAvailable;
            boolean fxActive = fxAvailable && fxPanelOpen;
            boolean fxPending = proUnlocked && dspConfig != null && dspConfig.isActive();
            btnDspFx.setText(fxPending ? dspConfig.badgeSummary(requireContext()) : getString(R.string.fx_title_short));
            int col = !fxAvailable ? 0xFF8A95A5
                    : (fxActive ? 0xFFFFFFFF : 0xFFF2F4F7);
            btnDspFx.setSelected(fxActive);
            applyEditorChipState(btnDspFx, fxActive, tapAllowed,
                    fxAvailable ? 1f : 0.55f,
                    fxActive ? R.drawable.bg_chip_selected : R.drawable.bg_chip,
                    col, R.drawable.ic_edit_fx);
        }

        // 6) Undo & Redo Buttons:
        EditEngine.UndoJournal uj = activeUndoJournal();
        if (btnEditUndo != null) {
            boolean canUndo = othersEnabled && uj != null && uj.canUndo();
            boolean tapAllowed = !proUnlocked || canUndo;
            int col = canUndo ? 0xFFF2F4F7 : 0xFF8A95A5;
            applyEditorChipState(btnEditUndo, false, tapAllowed,
                    canUndo ? 1f : 0.55f, R.drawable.bg_chip,
                    col, R.drawable.ic_edit_undo);
        }
        if (btnEditRedo != null) {
            boolean canRedo = othersEnabled && uj != null && uj.canRedo();
            boolean tapAllowed = !proUnlocked || canRedo;
            int col = canRedo ? 0xFFF2F4F7 : 0xFF8A95A5;
            applyEditorChipState(btnEditRedo, false, tapAllowed,
                    canRedo ? 1f : 0.55f, R.drawable.bg_chip,
                    col, R.drawable.ic_edit_redo);
        }

        if (hintText != null && canEdit) {
            if (fxPanelOpen) {
                hintText.setText(R.string.hint_fx_mode);
            } else if (inSelectAndReplaceEditor) {
                hintText.setText(R.string.hint_select_replace_mode);
            } else if (studioPreviewPlayer != null) {
                hintText.setText(R.string.hint_playing_preview);
            } else if (replaceModeArmed) {
                hintText.setText(getString(R.string.hint_replace_armed,
                        formatTimer(engine.cursorMs())));
            } else if (hasSel) {
                long sMs = Math.round(waveform.selectionStartFraction() * durMs);
                long eMs = Math.round(waveform.selectionEndFraction() * durMs);
                hintText.setText(getString(R.string.hint_selection_range,
                        formatTimer(sMs), formatTimer(eMs)));
            } else if (userScrolledWhilePaused
                    || engine.cursorFrames() < engine.totalFrames() - Dsp.endPlayheadToleranceFrames(engine.sessionSampleRate)) {
                hintText.setText(getString(R.string.hint_playhead_ready,
                        formatTimer(engine.cursorMs())));
            } else {
                hintText.setText(R.string.hint_scroll_scrub);
            }
        }
        syncStudioFabIcon();
    }

    /**
     * Updates the main bottom FAB icon while paused in Studio so the user has
     * unmistakable visual feedback of what pressing the main button will do:
     * - When preview is playing: shows Pause icon.
     * - When Replace mode is selected (or parked at the end with no selection):
     *   shows Mic icon (pressing main button records/replaces audio).
     * - When scrolled back (or selection active) with Replace deselected:
     *   shows Play icon (pressing main button plays preview from playhead).
     */
    private void setChipIconAndTint(TextView btn, int iconRes, int color) {
        if (btn == null) return;
        btn.setCompoundDrawablesRelativeWithIntrinsicBounds(iconRes, 0, 0, 0);
        TextViewCompat.setCompoundDrawableTintList(btn, ColorStateList.valueOf(color));
    }

    /** Smoothly transitions editorStrip chip background, text, tint, alpha, and active-state pop. */
    private void applyEditorChipState(TextView chip, boolean active,
                                      boolean tapAllowed, float targetAlpha,
                                      int bgRes, int color, int iconRes) {
        if (chip == null) return;
        Context ctx = chip.getContext();
        Object prevTag = chip.getTag(R.id.editorStrip);
        boolean wasActive = Boolean.TRUE.equals(prevTag);
        chip.setTag(R.id.editorStrip, active);
        chip.setEnabled(tapAllowed);
        chip.setClickable(tapAllowed);

        boolean canAnimate = chip.isLaidOut() && PressAnim.areAnimatorsEnabled(ctx);
        Object prevBgObj = chip.getTag(R.id.tag_chip_bg);
        int prevBgRes = prevBgObj instanceof Integer ? (Integer) prevBgObj : 0;
        chip.setTag(R.id.tag_chip_bg, bgRes);
        if (prevBgRes != bgRes) {
            if (canAnimate && prevBgRes != 0) {
                PressAnim.crossfadeBackground(chip,
                        ContextCompat.getDrawable(ctx, prevBgRes),
                        ContextCompat.getDrawable(ctx, bgRes),
                        180);
            } else {
                chip.setBackgroundResource(bgRes);
            }
        }

        Object prevColObj = chip.getTag(R.id.tag_chip_color);
        int prevColor = prevColObj instanceof Integer ? (Integer) prevColObj : color;
        boolean hadPrevColor = prevColObj instanceof Integer;
        chip.setTag(R.id.tag_chip_color, color);
        chip.setCompoundDrawablesRelativeWithIntrinsicBounds(iconRes, 0, 0, 0);
        if (canAnimate && hadPrevColor && prevColor != color) {
            PressAnim.animateTextColor(chip, color, 180L);
            PressAnim.animateDrawableTint(chip, prevColor, color, 180L);
        } else {
            chip.setTextColor(color);
            TextViewCompat.setCompoundDrawableTintList(chip, ColorStateList.valueOf(color));
        }

        if (Math.abs(chip.getAlpha() - targetAlpha) > 0.01f) {
            chip.animate().cancel();
            if (canAnimate) {
                chip.animate()
                        .alpha(targetAlpha)
                        .setDuration(180L)
                        .setInterpolator(STUDIO_EASE_OUT)
                        .start();
            } else {
                chip.setAlpha(targetAlpha);
            }
        }
        if (active && !wasActive && canAnimate) {
            PressAnim.nudge(chip, 1.04f);
        }
    }

    private void syncStudioFabIcon() {
        if (!isAdded()) return;
        try {
            MainActivity act = activity();
            if (engine.isStartingOrRecording()) {
                act.syncFabWithEngine();
                return;
            }
            if (isSessionEditable()) {
                act.setStopVisible(true);
                if (studioPreviewPlayer != null) {
                    act.morphFabIcon(R.drawable.ic_pause);
                    return;
                }
                long totalFrames = engine.totalFrames();
                long curFrames = engine.cursorFrames();
                boolean atEnd = (curFrames >= totalFrames - Dsp.endPlayheadToleranceFrames(engine.sessionSampleRate));
                boolean hasSel = waveform != null && waveform.hasSelection();
                // In effects mode the FAB always plays: it never starts a new
                // recording, so the mic icon would be a lie.
                boolean willRecord = !fxPanelOpen
                        && (replaceModeArmed || (atEnd && !hasSel));
                act.morphFabIcon(willRecord ? R.drawable.ic_mic : R.drawable.ic_play);
                return;
            }
            act.syncFabWithEngine();
        } catch (Exception ignored) {}
    }

    private android.app.Dialog showStudioProgress(String title, String message, boolean indeterminate) {
        if (activeProgressDialog != null) {
            try { activeProgressDialog.dismiss(); } catch (Exception ignored) {}
            activeProgressDialog = null;
        }
        try {
            android.app.Dialog dialog = new android.app.Dialog(requireContext(), R.style.TakeOneCenterDialog);
            dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
            View root = LayoutInflater.from(requireContext())
                    .inflate(R.layout.dialog_progress, null);
            dialog.setContentView(root);
            ((TextView) root.findViewById(R.id.progressTitle)).setText(title);
            ((TextView) root.findViewById(R.id.progressMessage)).setText(message);
            android.widget.ProgressBar bar = root.findViewById(R.id.progressBar);
            if (bar != null) bar.setIndeterminate(indeterminate);
            dialog.setCancelable(false);
            dialog.setOnDismissListener(d -> {
                if (activeProgressDialog == d) {
                    activeProgressDialog = null;
                }
            });
            OptionsSheet.setAnchorView(getView());
            OptionsSheet.styleAsCentered(dialog);
            activeProgressDialog = dialog;
            dialog.show();
            return dialog;
        } catch (Exception ignored) {
            activeProgressDialog = null;
            return null;
        }
    }

    private void runEditOperation(boolean isTrim) {
        if (!isAdded() || editOpRunning || applyingFx) return;
        stopStudioPreview();
        if (engine.isStartingOrRecording()) return;
        final File raw = engine.rawFile;
        if (raw == null || !raw.exists() || waveform == null) return;
        if (!waveform.hasSelection()) {
            waveform.toggleSelectionAtPlayhead();
            paintEditorStrip();
            Toast.makeText(requireContext(),
                    getString(R.string.hint_drag_handles_action,
                            getString(isTrim ? R.string.edit_trim : R.string.edit_cut)),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        final float selStartFrac = waveform.selectionStartFraction();
        final float selEndFrac = waveform.selectionEndFraction();
        final EditEngine.UndoJournal uj = activeUndoJournal();

        editOpRunning = true;
        final android.app.Dialog dlg = showStudioProgress(
                getString(isTrim ? R.string.studio_trimming_audio_title
                        : R.string.studio_deleting_selection_title),
                getString(R.string.studio_processing_audio), true);
        boolean submitted = executeStudioIo(() -> {
            Throwable err = null;
            long start = 0L;
            boolean undoRecorded = false;
            long newPayloadBytes = -1L;
            try {
                FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
                long totalFrames = info.dataBytes / 4 / Math.max(1, info.channels);
                start = Math.round(selStartFrac * totalFrames);
                long end = Math.round(selEndFrac * totalFrames);
                if (!isTrim && end <= start) {
                    throw new IllegalArgumentException("Selection too short");
                }
                int undoBefore = uj != null ? uj.undoDepth() : 0;
                boolean couldRecordUndo = uj != null && uj.wouldRecord(raw);
                long editedPayloadBytes;
                if (isTrim) {
                    editedPayloadBytes = EditEngine.cropToSelection(raw, start, end, uj);
                } else {
                    editedPayloadBytes = EditEngine.deleteSelection(raw, start, end, uj);
                }
                if (editedPayloadBytes <= 0L) {
                    throw new java.io.IOException("Edit failed");
                }
                if (uj != null && couldRecordUndo) {
                    int undoAfter = uj.undoDepth();
                    undoRecorded = uj.canUndo()
                            && (undoAfter > undoBefore
                                    || (undoBefore >= EditEngine.MAX_UNDO_STEPS
                                            && undoAfter == undoBefore));
                }
                try { engine.abortStreaming(); } catch (Exception ignored) {}
                newPayloadBytes = RecordingEngine.payloadBytesOf(raw);
                if (newPayloadBytes <= 0L) {
                    throw new java.io.IOException("Edit failed");
                }
            } catch (Throwable e) {
                err = e;
            }
            final Throwable finalErr = err;
            final long finalStart = start;
            final boolean finalUndoRecorded = undoRecorded;
            final long finalPayloadBytes = newPayloadBytes;
            completionHandler.post(() -> {
                editOpRunning = false;
                if (dlg != null) {
                    try { dlg.dismiss(); } catch (Exception ignored) {}
                    if (activeProgressDialog == dlg) activeProgressDialog = null;
                }
                if (finalErr == null && finalPayloadBytes > 0L) {
                    engine.dataBytes = finalPayloadBytes;
                    long newTotal = engine.totalFrames();
                    long nextCursor = isTrim ? newTotal : Math.min(finalStart, newTotal);
                    engine.seekCursorFrame(nextCursor);
                }
                if (!isAdded() || getView() == null) return;
                if (finalErr instanceof IllegalArgumentException) {
                    Toast.makeText(requireContext(), finalErr.getMessage(),
                            Toast.LENGTH_SHORT).show();
                } else if (finalErr != null) {
                    Toast.makeText(requireContext(), getString(R.string.err_edit_failed),
                            Toast.LENGTH_SHORT).show();
                } else {
                    finishEditOperationOnUi(isTrim, finalStart,
                            finalUndoRecorded, finalPayloadBytes);
                }
                paint();
            });
        });
        if (!submitted) {
            editOpRunning = false;
            if (dlg != null) {
                try { dlg.dismiss(); } catch (Exception ignored) {}
            }
        }
    }

    private void finishEditOperationOnUi(boolean isTrim, long start,
                                         boolean undoRecorded, long newPayloadBytes) {
        if (newPayloadBytes <= 0L) {
            Toast.makeText(requireContext(), getString(R.string.err_edit_failed),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (waveform != null) {
            if (undoRecorded) waveform.recordUndoPeaks();
            if (isTrim) {
                waveform.cropToSelectionBuckets();
            } else {
                waveform.deleteSelectionBuckets();
            }
        }
        dspBakedToRaw = false;
        dspSubRangeBaked = false;
        lastEditWasSubRangeBake = false;
        userScrolledWhilePaused = false;
        engine.dataBytes = newPayloadBytes;
        long newTotal = engine.totalFrames();
        if (waveform != null) {
            waveform.syncFramesPerBar(newTotal);
        }
        long nextCursor = isTrim ? newTotal : Math.min(start, newTotal);
        engine.seekCursorFrame(nextCursor);
        if (newTotal > 0 && waveform != null) {
            waveform.setPlayheadFraction(nextCursor / (float) newTotal);
        }
        refreshZoomValue();
        if (timerText != null) {
            timerText.setText(formatTimer(engine.cursorMs()));
        }
        OptionsSheet.showTopPopup(requireContext(),
                getString(isTrim ? R.string.msg_audio_trimmed
                        : R.string.msg_selection_deleted));
    }

    private void performStudioUndo() {
        if (!isAdded() || editOpRunning || applyingFx) return;
        stopStudioPreview();
        final File raw = engine.rawFile;
        final EditEngine.UndoJournal uj = activeUndoJournal();
        if (raw == null || uj == null || !uj.canUndo()) return;
        editOpRunning = true;
        final android.app.Dialog dlg = showStudioProgress(
                getString(R.string.studio_undoing_title),
                getString(R.string.studio_restoring_audio), true);
        boolean submitted = executeStudioIo(() -> {
            boolean ok = false;
            long newPayloadBytes = -1L;
            try {
                ok = uj.undo(raw);
                if (ok) {
                    try { engine.abortStreaming(); } catch (Exception ignored) {}
                    newPayloadBytes = RecordingEngine.payloadBytesOf(raw);
                }
            } catch (Throwable ignored) {}
            final boolean restored = ok;
            final long finalPayloadBytes = newPayloadBytes;
            completionHandler.post(() -> {
                editOpRunning = false;
                if (dlg != null) {
                    try { dlg.dismiss(); } catch (Exception ignored) {}
                    if (activeProgressDialog == dlg) activeProgressDialog = null;
                }
                if (restored && finalPayloadBytes >= 0L) {
                    engine.dataBytes = finalPayloadBytes;
                    engine.seekCursorFrame(engine.totalFrames());
                }
                if (!isAdded() || getView() == null) return;
                if (restored) {
                    finishUndoRedoOnUi(raw, true, finalPayloadBytes);
                }
                paint();
            });
        });
        if (!submitted) {
            editOpRunning = false;
            if (dlg != null) {
                try { dlg.dismiss(); } catch (Exception ignored) {}
            }
        }
    }

    private void performStudioRedo() {
        if (!isAdded() || editOpRunning || applyingFx) return;
        stopStudioPreview();
        final File raw = engine.rawFile;
        final EditEngine.UndoJournal uj = activeUndoJournal();
        if (raw == null || uj == null || !uj.canRedo()) return;
        editOpRunning = true;
        final android.app.Dialog dlg = showStudioProgress(
                getString(R.string.studio_redoing_title),
                getString(R.string.studio_restoring_audio), true);
        boolean submitted = executeStudioIo(() -> {
            boolean ok = false;
            long newPayloadBytes = -1L;
            try {
                ok = uj.redo(raw);
                if (ok) {
                    try { engine.abortStreaming(); } catch (Exception ignored) {}
                    newPayloadBytes = RecordingEngine.payloadBytesOf(raw);
                }
            } catch (Throwable ignored) {}
            final boolean restored = ok;
            final long finalPayloadBytes = newPayloadBytes;
            completionHandler.post(() -> {
                editOpRunning = false;
                if (dlg != null) {
                    try { dlg.dismiss(); } catch (Exception ignored) {}
                    if (activeProgressDialog == dlg) activeProgressDialog = null;
                }
                if (restored && finalPayloadBytes >= 0L) {
                    engine.dataBytes = finalPayloadBytes;
                    engine.seekCursorFrame(engine.totalFrames());
                }
                if (!isAdded() || getView() == null) return;
                if (restored) {
                    finishUndoRedoOnUi(raw, false, finalPayloadBytes);
                }
                paint();
            });
        });
        if (!submitted) {
            editOpRunning = false;
            if (dlg != null) {
                try { dlg.dismiss(); } catch (Exception ignored) {}
            }
        }
    }

    private void finishUndoRedoOnUi(File raw, boolean isUndo, long newPayloadBytes) {
        dspBakedToRaw = false;
        dspSubRangeBaked = false;
        lastEditWasSubRangeBake = false;
        userScrolledWhilePaused = false;
        engine.dataBytes = newPayloadBytes;
        long total = engine.totalFrames();
        engine.seekCursorFrame(total);
        if (waveform != null) {
            boolean popped = isUndo ? waveform.popUndoPeaks() : waveform.popRedoPeaks();
            if (!popped) {
                waveform.loadFromFloatWavTwentyHz(raw, () -> {
                    if (!isAdded() || getView() == null) return;
                    waveform.syncFramesPerBar(engine.totalFrames());
                    refreshZoomValue();
                });
            } else {
                waveform.syncFramesPerBar(total);
                waveform.setPlayheadFraction(1f);
                refreshZoomValue();
            }
        }
        if (timerText != null) {
            timerText.setText(formatTimer(engine.durationMs()));
        }
    }

    /**
     * Opens or closes the inline Pro FX Rack in place of the Teleprompter.
     * Both cannot be open at the same time; while FX is open, the Teleprompter
     * toggle is disabled.
     */
    private void toggleFxPanel() {
        if (fxPanelOpen) {
            setFxPanelVisible(false);
            return;
        }
        if (!ensurePausedForEditing()) return;
        // Effects mode is a separate editing mode: it needs a region to
        // work on, so entering without one enables Select and asks for a
        // drag, exactly like Trim does.
        if (!ensureSelectionOrAutoEnable("FX")) return;
        setFxPanelVisible(true);
    }

    /** Smoothly shows or hides a top-bar badge with a 180ms fade + subtle scale. */
    private void setBadgeVisibleAnimated(@Nullable View view, boolean show) {
        if (view == null) return;
        Object stateTag = view.getTag();
        boolean alreadyShown = view.getVisibility() == View.VISIBLE
                && !Boolean.FALSE.equals(stateTag);
        boolean alreadyHidden = view.getVisibility() != View.VISIBLE
                && !Boolean.TRUE.equals(stateTag);
        if (show && alreadyShown) return;
        if (!show && alreadyHidden) return;
        view.setTag(show);
        view.animate().cancel();
        if (show) {
            if (view.getVisibility() != View.VISIBLE) {
                view.setAlpha(0f);
                view.setScaleX(0.92f);
                view.setScaleY(0.92f);
                view.setVisibility(View.VISIBLE);
            }
            view.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(180L)
                    .setInterpolator(STUDIO_EASE_OUT)
                    .start();
        } else {
            view.animate()
                    .alpha(0f)
                    .scaleX(0.92f)
                    .scaleY(0.92f)
                    .setDuration(180L)
                    .setInterpolator(STUDIO_EASE_OUT)
                    .withEndAction(() -> {
                        if (Boolean.FALSE.equals(view.getTag())) {
                            view.setVisibility(View.GONE);
                            view.setAlpha(1f);
                            view.setScaleX(1f);
                            view.setScaleY(1f);
                        }
                    })
                    .start();
        }
    }

    /** Updates the Studio top-left sidebar toggle visibility in two-pane mode. */
    public void syncSidebarToggle(boolean twoPane, boolean libraryCollapsed) {
        setBadgeVisibleAnimated(sidebarExpandBtn, twoPane && libraryCollapsed);
    }

    private void beginPanelTransition(ViewGroup container, long durationMs) {
        beginPanelTransition(container, durationMs, null);
    }

    private void beginPanelTransition(ViewGroup container, long durationMs,
                                      @Nullable Runnable onEnd) {
        if (container == null) return;
        // When system animators are disabled (e.g. Accessibility "Remove animations"
        // or UI tests with animator_duration_scale=0), skip TransitionManager so
        // ChangeBounds/Fade never leave stale bounds or visibility frames behind.
        if (!PressAnim.areAnimatorsEnabled(getContext())) {
            if (onEnd != null) {
                container.post(onEnd);
            }
            return;
        }
        try {
            android.transition.TransitionSet ts = new android.transition.TransitionSet();
            ts.setOrdering(android.transition.TransitionSet.ORDERING_TOGETHER);
            android.transition.ChangeBounds cb = new android.transition.ChangeBounds();
            cb.excludeTarget(R.id.timerText, true);
            ts.addTransition(cb);
            ts.addTransition(new android.transition.Fade());
            ts.setDuration(durationMs);
            ts.setInterpolator(STUDIO_EASE_OUT);
            if (onEnd != null) {
                ts.addListener(new android.transition.Transition.TransitionListener() {
                    @Override public void onTransitionStart(android.transition.Transition t) {}
                    @Override public void onTransitionEnd(android.transition.Transition t) {
                        onEnd.run();
                    }
                    @Override public void onTransitionCancel(android.transition.Transition t) {
                        onEnd.run();
                    }
                    @Override public void onTransitionPause(android.transition.Transition t) {}
                    @Override public void onTransitionResume(android.transition.Transition t) {}
                });
            }
            android.transition.TransitionManager.beginDelayedTransition(container, ts);
        } catch (Exception ignored) {
            if (onEnd != null) {
                container.post(onEnd);
            }
        }
    }

    private int panelSwapToken = 0;

    /**
     * Smoothly swaps between Teleprompter and Effects Rack. When {@code rootV}
     * already owns a {@link android.transition.TransitionManager} transition on
     * compact screens, skips competing view animators; otherwise runs a
     * token-guarded sequential 110ms fade-out -> 200ms fade-in swap.
     */
    private void crossfadePanelSwap(View outPanel, View inPanel,
                                    boolean showIn, boolean glideUp,
                                    boolean parentTransitionActive) {
        final int token = ++panelSwapToken;
        if (outPanel != null) outPanel.animate().withEndAction(null).cancel();
        if (inPanel != null) inPanel.animate().withEndAction(null).cancel();

        boolean immediate = parentTransitionActive
                || !PressAnim.areAnimatorsEnabled(getContext())
                || (outPanel != null && !outPanel.isLaidOut()
                        && inPanel != null && !inPanel.isLaidOut());
        if (immediate) {
            if (outPanel != null) {
                outPanel.setAlpha(1f);
                outPanel.setTranslationY(0f);
                outPanel.setVisibility(View.GONE);
            }
            if (inPanel != null) {
                inPanel.setAlpha(1f);
                inPanel.setTranslationY(0f);
                inPanel.setVisibility(showIn ? View.VISIBLE : View.GONE);
            }
            return;
        }

        float density = isAdded()
                ? getResources().getDisplayMetrics().density : 2f;
        float offsetPx = (glideUp ? 12f : -12f) * density;
        Runnable showIncoming = () -> {
            if (token != panelSwapToken) return;
            if (inPanel != null) {
                if (showIn) {
                    inPanel.setVisibility(View.VISIBLE);
                    inPanel.setAlpha(0f);
                    inPanel.setTranslationY(offsetPx);
                    inPanel.animate()
                            .alpha(1f)
                            .translationY(0f)
                            .setDuration(200L)
                            .setInterpolator(STUDIO_EASE_OUT)
                            .start();
                } else {
                    inPanel.setAlpha(1f);
                    inPanel.setTranslationY(0f);
                    inPanel.setVisibility(View.GONE);
                }
            }
        };

        if (outPanel != null && outPanel.getVisibility() == View.VISIBLE) {
            outPanel.animate()
                    .alpha(0f)
                    .translationY(-offsetPx * 0.5f)
                    .setDuration(110L)
                    .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                    .withEndAction(() -> {
                        if (token != panelSwapToken) return;
                        outPanel.setVisibility(View.GONE);
                        outPanel.setAlpha(1f);
                        outPanel.setTranslationY(0f);
                        showIncoming.run();
                    })
                    .start();
        } else {
            if (outPanel != null) {
                outPanel.setAlpha(1f);
                outPanel.setTranslationY(0f);
                outPanel.setVisibility(View.GONE);
            }
            showIncoming.run();
        }
    }

    private void setFxPanelVisible(boolean open) {
        if (fxPanel == null || telePanel == null) return;
        if (open && (waveform == null || !waveform.hasSelection())) {
            // Defensive: the mode only exists for a selected region.
            return;
        }
        fxPanelOpen = open;
        if (open) {
            fxEverOpened = true;
            teleWasVisibleBeforeFx =
                    telePanel.getVisibility() == View.VISIBLE;
            // Freeze the apply target: the selection at the moment the rack
            // opens is the region Stop will commit to. The view highlights it in
            // orange and clamps any learning sub-selection to it.
            fxApplyTargetHasSelection = true;
            fxApplyTargetStart = waveform.selectionStartFraction();
            fxApplyTargetEnd = waveform.selectionEndFraction();
            waveform.setFxRegionBounds(fxApplyTargetStart, fxApplyTargetEnd);
            // The view clamps the playhead into the target; mirror the
            // clamped position into the engine so transport and timer agree.
            if (engine.hasSession() && engine.totalFrames() > 0) {
                long total = engine.totalFrames();
                long target = Math.round(waveform.playheadFraction() * total);
                if (target != engine.cursorFrames()) {
                    engine.seekCursorFrame(target);
                    if (timerText != null) {
                        timerText.setText(formatTimer(engine.cursorMs()));
                    }
                }
            }
            setTelePaused(true);
            boolean parentTransitionActive = false;
            if (studioSideInspector != null) {
                desktopInspectorUserHidden = false;
                updateDesktopInspectorVisibility(true);
            } else if (compactFxHeight || tightStackedFxHeight) {
                View rootV = getView();
                if (rootV instanceof ViewGroup) {
                    beginPanelTransition((ViewGroup) rootV, 420L);
                    parentTransitionActive = true;
                }
                View strip = requireView().findViewById(R.id.recStrip);
                View topBar = rootV != null ? rootV.findViewById(R.id.studioTopBar) : null;
                if (strip != null) strip.setVisibility(View.VISIBLE);
                if (!compactFxLayoutApplied) {
                    if (waveform != null && waveform.getLayoutParams() != null) {
                        savedCompactWaveformHeight = waveform.getLayoutParams().height;
                    }
                    if (dbMeter != null && dbMeter.getLayoutParams() != null) {
                        savedCompactDbMeterHeight = dbMeter.getLayoutParams().height;
                    }
                    if (zoomValue != null && zoomValue.getLayoutParams() != null) {
                        savedCompactZoomWidth = zoomValue.getLayoutParams().width;
                        savedCompactZoomCompact = zoomValue.isCompact();
                    }
                    if (timerText != null) {
                        savedCompactTimerVisibility = timerText.getVisibility();
                        savedCompactTimerTextSizePx = timerText.getTextSize();
                    }
                    if (fxHint != null) {
                        savedCompactFxHintVisibility = fxHint.getVisibility();
                    }
                    if (strip != null) {
                        savedCompactRecPadTop = strip.getPaddingTop();
                        savedCompactRecPadBottom = strip.getPaddingBottom();
                    }
                    if (fxPanel != null) {
                        savedCompactFxPadTop = fxPanel.getPaddingTop();
                        savedCompactFxPadBottom = fxPanel.getPaddingBottom();
                        if (fxPanel.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                            savedCompactFxMarginTop = ((ViewGroup.MarginLayoutParams) fxPanel.getLayoutParams()).topMargin;
                        }
                    }
                    if (topBar != null) {
                        savedCompactTopBarPadTop = topBar.getPaddingTop();
                        savedCompactTopBarPadBottom = topBar.getPaddingBottom();
                    }
                    if (fxListContainer != null) {
                        savedCompactFxScrollPadTop = fxListContainer.getPaddingTop();
                        savedCompactFxScrollPadBottom = fxListContainer.getPaddingBottom();
                    }
                    if (strip != null && strip.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                        savedCompactRecMarginTop = ((ViewGroup.MarginLayoutParams) strip.getLayoutParams()).topMargin;
                    }
                    if (editorStrip != null && editorStrip.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                        savedCompactEditorMarginTop = ((ViewGroup.MarginLayoutParams) editorStrip.getLayoutParams()).topMargin;
                    }
                    if (timerText != null && timerText.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                        savedCompactTimerMarginTop = ((ViewGroup.MarginLayoutParams) timerText.getLayoutParams()).topMargin;
                    }
                    float d = getResources().getDisplayMetrics().density;
                    if (fxHint != null) fxHint.setVisibility(View.GONE);
                    if (zoomValue != null) {
                        zoomValue.setVisibility(View.VISIBLE);
                        zoomValue.setStacked(false);
                        zoomValue.setCompact(true);
                        ViewGroup.LayoutParams zlp = zoomValue.getLayoutParams();
                        if (zlp != null) {
                            zlp.width = Math.round(144 * d);
                            zoomValue.setLayoutParams(zlp);
                        }
                    }
                    if (timerText != null) {
                        timerText.setVisibility(View.VISIBLE);
                        timerText.setIncludeFontPadding(false);
                        applyTimerFixedSizeSp(compactFxHeight ? 13.5f : 20f);
                        if (timerText.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                            ViewGroup.MarginLayoutParams tlp = (ViewGroup.MarginLayoutParams) timerText.getLayoutParams();
                            tlp.topMargin = Math.round(2 * d);
                            timerText.setLayoutParams(tlp);
                        }
                    }
                    if (editorStrip != null && editorStrip.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                        ViewGroup.MarginLayoutParams elp = (ViewGroup.MarginLayoutParams) editorStrip.getLayoutParams();
                        elp.topMargin = Math.round((compactFxHeight ? 3 : 4) * d);
                        editorStrip.setLayoutParams(elp);
                    }
                    setHeight(waveform, Math.round(48 * d));
                    setHeight(dbMeter, Math.round((compactFxHeight ? 34 : 90) * d));
                    if (strip != null) {
                        int padV = Math.round((compactFxHeight ? 2 : 6) * d);
                        strip.setPaddingRelative(strip.getPaddingStart(), padV,
                                strip.getPaddingEnd(), padV);
                        if (strip.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                            ViewGroup.MarginLayoutParams slp = (ViewGroup.MarginLayoutParams) strip.getLayoutParams();
                            slp.topMargin = Math.round((compactFxHeight ? 2 : 6) * d);
                            strip.setLayoutParams(slp);
                        }
                    }
                    if (fxPanel != null) {
                        int fxPadV = Math.round((compactFxHeight ? 4 : 8) * d);
                        fxPanel.setPaddingRelative(fxPanel.getPaddingStart(), fxPadV,
                                fxPanel.getPaddingEnd(), fxPadV);
                        if (!compactFxHeight && fxPanel.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                            ViewGroup.MarginLayoutParams flp = (ViewGroup.MarginLayoutParams) fxPanel.getLayoutParams();
                            flp.topMargin = Math.round(6 * d);
                            fxPanel.setLayoutParams(flp);
                        }
                    }
                    if (fxListContainer != null) {
                        fxListContainer.setPaddingRelative(fxListContainer.getPaddingStart(),
                                Math.round((compactFxHeight ? 3 : 4) * d),
                                fxListContainer.getPaddingEnd(),
                                Math.round((compactFxHeight ? 10 : 12) * d));
                    }
                    if (topBar != null && compactFxHeight) {
                        int tbPadV = Math.round(2 * d);
                        topBar.setPaddingRelative(topBar.getPaddingStart(), tbPadV,
                                topBar.getPaddingEnd(), tbPadV);
                    }
                    compactFxLayoutApplied = true;
                }
            }
            crossfadePanelSwap(telePanel, fxPanel, true, true, parentTransitionActive);
            rebuildFxRackList();
            paintFxPanelControls();
            refreshFxPreviewPeaks();
            scanFxSelectionPeakAsync();
        } else {
            // Cancel any in-flight render and put the dry waveform back: the
            // effect-applied bars only exist inside effects mode.
            stopStudioPreview();
            discardRenderedFxPreview();
            cancelActiveFxPreview();
            boolean parentTransitionActive = false;
            if ((compactFxHeight || tightStackedFxHeight) && studioSideInspector == null && compactFxLayoutApplied) {
                View rootV = getView();
                if (rootV instanceof ViewGroup) {
                    beginPanelTransition((ViewGroup) rootV, 420L);
                    parentTransitionActive = true;
                }
                View strip = rootV != null ? rootV.findViewById(R.id.recStrip) : null;
                View topBar = rootV != null ? rootV.findViewById(R.id.studioTopBar) : null;
                if (savedCompactWaveformHeight != -1) {
                    setHeight(waveform, savedCompactWaveformHeight);
                }
                if (savedCompactDbMeterHeight != -1) {
                    setHeight(dbMeter, savedCompactDbMeterHeight);
                }
                if (zoomValue != null) {
                    zoomValue.setStacked(true);
                    zoomValue.setCompact(savedCompactZoomCompact);
                    ViewGroup.LayoutParams zlp = zoomValue.getLayoutParams();
                    if (zlp != null && savedCompactZoomWidth != -1) {
                        zlp.width = savedCompactZoomWidth;
                        zoomValue.setLayoutParams(zlp);
                    }
                }
                if (timerText != null) {
                    timerText.setVisibility(savedCompactTimerVisibility);
                    timerText.setIncludeFontPadding(true);
                    if (savedCompactTimerTextSizePx > 0f) {
                        timerText.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,
                                savedCompactTimerTextSizePx);
                    }
                    restoreTimerAutoSize();
                }
                if (fxHint != null) {
                    fxHint.setVisibility(savedCompactFxHintVisibility);
                }
                if (strip != null && savedCompactRecPadTop >= 0) {
                    strip.setPaddingRelative(strip.getPaddingStart(), savedCompactRecPadTop,
                            strip.getPaddingEnd(), savedCompactRecPadBottom);
                }
                if (fxPanel != null && savedCompactFxPadTop >= 0) {
                    fxPanel.setPaddingRelative(fxPanel.getPaddingStart(), savedCompactFxPadTop,
                            fxPanel.getPaddingEnd(), savedCompactFxPadBottom);
                }
                if (fxPanel != null && savedCompactFxMarginTop >= 0
                        && fxPanel.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams flp = (ViewGroup.MarginLayoutParams) fxPanel.getLayoutParams();
                    flp.topMargin = savedCompactFxMarginTop;
                    fxPanel.setLayoutParams(flp);
                }
                if (fxListContainer != null && savedCompactFxScrollPadTop >= 0) {
                    fxListContainer.setPaddingRelative(fxListContainer.getPaddingStart(), savedCompactFxScrollPadTop,
                            fxListContainer.getPaddingEnd(), savedCompactFxScrollPadBottom);
                }
                if (strip != null && savedCompactRecMarginTop >= 0
                        && strip.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams slp = (ViewGroup.MarginLayoutParams) strip.getLayoutParams();
                    slp.topMargin = savedCompactRecMarginTop;
                    strip.setLayoutParams(slp);
                }
                if (editorStrip != null && savedCompactEditorMarginTop >= 0
                        && editorStrip.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams elp = (ViewGroup.MarginLayoutParams) editorStrip.getLayoutParams();
                    elp.topMargin = savedCompactEditorMarginTop;
                    editorStrip.setLayoutParams(elp);
                }
                if (timerText != null && savedCompactTimerMarginTop >= 0
                        && timerText.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams tlp = (ViewGroup.MarginLayoutParams) timerText.getLayoutParams();
                    tlp.topMargin = savedCompactTimerMarginTop;
                    timerText.setLayoutParams(tlp);
                }
                if (topBar != null && savedCompactTopBarPadTop >= 0) {
                    topBar.setPaddingRelative(topBar.getPaddingStart(), savedCompactTopBarPadTop,
                            topBar.getPaddingEnd(), savedCompactTopBarPadBottom);
                }
                compactFxLayoutApplied = false;
            }
            crossfadePanelSwap(fxPanel, telePanel, teleWasVisibleBeforeFx, false, parentTransitionActive);
            setTeleActive(teleWasVisibleBeforeFx);
            if (studioSideInspector != null) {
                updateDesktopInspectorVisibility(true);
            }
            if (waveform != null) waveform.clearFxRegion();
        }
        paintEditorStrip();
    }

    /**
     * Measures the peak of the frozen FX apply target in the background.
     *
     * <p>Amplify exposes the same gain two ways (Amplification and New Peak
     * Amplitude). Keeping the pair consistent needs the source peak, and
     * scanning a long take must never block the UI thread. The result is only
     * published while this rack session is still open and unobsoleted.
     */
    private void scanFxSelectionPeakAsync() {
        final int gen = ++fxSelectionPeakScanGeneration;
        fxSelectionPeakDb = Float.NaN;
        if (engine == null) return;
        final File raw = engine.rawFile;
        final long total = engine.totalFrames();
        if (raw == null || !raw.exists() || total <= 0) return;
        final long start = Math.max(0L,
                Math.min(total, Math.round(fxApplyTargetStart * total)));
        final long end = Math.max(start,
                Math.min(total, Math.round(fxApplyTargetEnd * total)));
        if (end <= start) return;
        final String rawPath = raw.getAbsolutePath();
        final int engineChannels = Math.max(1, engine.channels);
        executeFxPreview(() -> {
            if (!viewAlive.get() || gen != fxSelectionPeakScanGeneration) return;
            final float[] peak = {0f};
            ConversionJobs.beginRawRead(rawPath);
            try {
                long span = end - start;
                if (span > 1_440_000L) {
                    try (java.io.RandomAccessFile raf = new java.io.RandomAccessFile(raw, "r")) {
                        Dsp.WavHeader h = Dsp.parseWavHeader(raf);
                        int ch = Math.max(1, h.channels);
                        int probes = 256;
                        int win = 1024;
                        byte[] rawBuf = new byte[win * ch * 4];
                        float[] fBuf = new float[win * ch];
                        java.nio.FloatBuffer fb = java.nio.ByteBuffer.wrap(rawBuf)
                                .order(java.nio.ByteOrder.LITTLE_ENDIAN).asFloatBuffer();
                        for (int i = 0; i < probes; i++) {
                            if (!viewAlive.get() || gen != fxSelectionPeakScanGeneration) return;
                            long pos = start + (long) i * span / probes;
                            int want = (int) Math.min(win, end - pos);
                            if (want <= 0) continue;
                            raf.seek(h.dataStart + pos * ch * 4L);
                            raf.readFully(rawBuf, 0, want * ch * 4);
                            fb.clear();
                            fb.get(fBuf, 0, want * ch);
                            float p = HardwareApiManager.get()
                                    .computeChunkPeak(fBuf, want * ch);
                            if (p > peak[0]) peak[0] = p;
                        }
                    }
                } else {
                    EditEngine.forEachFloatChunk(raw, start, end,
                            MemoryBudget.chunkFrames(32768, engineChannels),
                            (chunk, frames, ch, frameOffset) -> {
                                if (!viewAlive.get() || gen != fxSelectionPeakScanGeneration) {
                                    throw new InterruptedException("cancelled");
                                }
                                float p = HardwareApiManager.get()
                                        .computeChunkPeak(chunk, frames * ch);
                                if (p > peak[0]) peak[0] = p;
                            });
                }
            } catch (Exception ignored) {
                return;
            } finally {
                ConversionJobs.endRawRead(rawPath);
            }
            if (!viewAlive.get() || gen != fxSelectionPeakScanGeneration) return;
            final float db = peak[0] > 1e-7f
                    ? Dsp.linToDb(peak[0]) : -120f;
            handler.post(() -> {
                if (!viewAlive.get() || !isAdded() || !fxPanelOpen
                        || gen != fxSelectionPeakScanGeneration) {
                    return;
                }
                fxSelectionPeakDb = db;
            });
        });
    }

    /**
     * Schedules a re-render of the effect-applied waveform for the frozen
     * apply target.
     *
     * <p>Rapid knob turns coalesce into one render and every request bumps a
     * generation token, so a slow render built from an older rack can never
     * paint over a newer one. The render runs off the UI thread and only
     * covers the target region, which keeps it responsive on long takes.
     */
    private void cancelActiveFxPreview() {
        fxPreviewGeneration++;
        handler.removeCallbacks(fxPreviewRefresh);
        java.util.concurrent.atomic.AtomicBoolean prev = activeFxPreviewCancel;
        if (prev != null) {
            prev.set(true);
        }
    }

    private void refreshFxPreviewPeaks() {
        cancelActiveFxPreview();
        if (!isAdded() || waveform == null) return;
        if (previewPlaysRenderedFx && studioPreviewPlayer != null) {
            stopStudioPreview();
        }
        if (!fxPanelOpen) {
            discardRenderedFxPreview();
            waveform.clearFxRegion();
            return;
        }
        handler.postDelayed(fxPreviewRefresh, 80L);
    }

    private final Runnable fxPreviewRefresh = () -> {
        if (!isAdded() || waveform == null || !fxPanelOpen) return;
        if (dspConfig == null || !dspConfig.isActive()) {
            cancelActiveFxPreview();
            discardRenderedFxPreview();
            waveform.clearFxRegionPeaks();
            return;
        }
        final int baseBuckets = waveform.getBaseHistoryCount();
        if (baseBuckets <= 0) {
            discardRenderedFxPreview();
            waveform.clearFxRegionPeaks();
            return;
        }
        final File raw = engine.rawFile;
        if (raw == null || !raw.exists()) {
            discardRenderedFxPreview();
            waveform.clearFxRegionPeaks();
            return;
        }
        final int gen = ++fxPreviewGeneration;
        final java.util.concurrent.atomic.AtomicBoolean cancelToken =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicBoolean prev = activeFxPreviewCancel;
        if (prev != null) prev.set(true);
        activeFxPreviewCancel = cancelToken;

        final float startFrac = fxApplyTargetStart;
        final float endFrac = fxApplyTargetEnd;
        final int channels = Math.max(1, engine.channels);
        final DspChain chain = new DspChain(channels, dspConfig);
        if (!chain.isActive()) {
            discardRenderedFxPreview();
            waveform.clearFxRegionPeaks();
            return;
        }
        final File cacheDir = requireContext().getCacheDir();
        final boolean hasOffline = !chain.offlineProcessors().isEmpty();
        executeFxPreview(() -> {
            if (cancelToken.get()) return;
            File tempOut = null;
            if (hasOffline) {
                try {
                    tempOut = File.createTempFile(
                            "takeone_fxpreview_live_", ".wav", cacheDir);
                } catch (Exception ignored) {}
            }
            final FxPreviewPeaks.LiveRegionResult res =
                    FxPreviewPeaks.renderRegionLive(raw, chain, baseBuckets,
                            engine.sessionSampleRate, startFrac, endFrac, tempOut,
                            cancelToken);
            final File createdTemp = tempOut;
            if (cancelToken.get()) {
                if (createdTemp != null) {
                    // noinspection ResultOfMethodCallIgnored
                    createdTemp.delete();
                }
                return;
            }
            handler.post(() -> {
                if (!isAdded() || waveform == null || !fxPanelOpen
                        || gen != fxPreviewGeneration || cancelToken.get()) {
                    if (createdTemp != null) {
                        executeStudioIo(() -> {
                            // noinspection ResultOfMethodCallIgnored
                            createdTemp.delete();
                        });
                    }
                    return;
                }
                if (res == null || res.peaks == null) {
                    if (createdTemp != null) {
                        executeStudioIo(() -> {
                            // noinspection ResultOfMethodCallIgnored
                            createdTemp.delete();
                        });
                    }
                    discardRenderedFxPreview();
                    waveform.clearFxRegionPeaks();
                    return;
                }
                if (res.lengthChanged) {
                    if (fxRenderedPreviewFile != null
                            && fxRenderedPreviewFile != res.renderedWav) {
                        final File stalePreview = fxRenderedPreviewFile;
                        executeStudioIo(() -> {
                            // noinspection ResultOfMethodCallIgnored
                            stalePreview.delete();
                        });
                    }
                    fxRenderedPreviewFile = res.renderedWav;
                    fxRenderedPreviewTotalFrames = res.newTotalFrames;
                    fxRenderedPreviewStartFrame = res.startFrame;
                    fxRenderedPreviewEndFrame = res.newRegionEndFrame;
                    fxRenderedPreviewWaveLoaded = true;
                    waveform.setFxRegionStretchedPeaks(res.peaks,
                            res.gainRatios, startFrac, endFrac,
                            res.newTotalFrames);
                    fxPreviewPlayheadFrame = Math.max(
                            fxRenderedPreviewStartFrame,
                            Math.min(fxRenderedPreviewEndFrame,
                                    Math.round(waveform.playheadFraction()
                                            * fxRenderedPreviewTotalFrames)));
                    refreshZoomValue();
                    if (timerText != null && studioPreviewPlayer == null) {
                        long shownFrame = userScrolledWhilePaused
                                ? fxPreviewPlayheadFrame
                                : fxRenderedPreviewTotalFrames;
                        timerText.setText(formatTimer(shownFrame * 1000L
                                / Math.max(1, engine.sessionSampleRate)));
                    }
                    paintEditorStrip();
                    paintFxPanelControls();
                } else {
                    if (createdTemp != null) {
                        executeStudioIo(() -> {
                            // noinspection ResultOfMethodCallIgnored
                            createdTemp.delete();
                        });
                    }
                    if (fxRenderedPreviewWaveLoaded
                            || fxRenderedPreviewFile != null) {
                        discardRenderedFxPreview();
                    }
                    waveform.setFxRegionPeaks(res.peaks, res.gainRatios,
                            startFrac, endFrac);
                    refreshZoomValue();
                }
            });
        });
    };

    private void paintFxPanelControls() {
        if (fxPanel == null || !isAdded()) return;
        int activeCount = 0;
        if (dspConfig != null) {
            for (DspChain.EffectSlot slot : dspConfig.slots) {
                if (slot.enabled) activeCount++;
            }
        }
        if (fxTitle != null) {
            boolean narrowHeader = isCompactFxHeaderWidth();
            String label = getString(narrowHeader ? R.string.fx_title_short : R.string.fx_title_rack);
            fxTitle.setText(activeCount > 0
                    ? (narrowHeader
                            ? getString(R.string.fx_title_short_count, activeCount)
                            : getString(R.string.fx_title_rack_count, label, activeCount))
                    : label);
            fxTitle.setTextColor(activeCount > 0 ? 0xFFF4F6FA : 0xFF98A2B3);
        }
        if (fxPresetDropdown != null) {
            Context ctx = getContext();
            boolean useShort = false;
            if (isCompactFxHeaderWidth()) {
                float dens = Math.max(0.5f, getResources().getDisplayMetrics().density);
                float panelDp = resolveEffectiveFxPanelWidthPx() / dens;
                if (panelDp < 440f || getResources().getConfiguration().screenWidthDp < 600) {
                    useShort = true;
                }
            }
            String presetTitle = getString(R.string.fx_preset_custom);
            for (DspChain.Preset p : DspChain.Preset.values()) {
                if (p.id.equals(dspConfig.activePresetId)) {
                    presetTitle = useShort
                            ? p.localizedShortTitle(ctx)
                            : p.localizedTitle(ctx);
                    break;
                }
            }
            fxPresetDropdown.setText(getString(R.string.fx_preset_dropdown_fmt, presetTitle));
        }
        if (fxApplyBtn != null) {
            boolean canApply = activeCount > 0 && !replaceModeArmed && isSessionEditable();
            fxApplyBtn.animate().cancel();
            fxApplyBtn.animate()
                    .alpha(canApply ? 1f : 0.45f)
                    .setDuration(180L)
                    .setInterpolator(STUDIO_EASE_OUT)
                    .start();
        }
        // The panel no longer carries its own Preview/Apply buttons: in
        // effects mode the transport does both (Play auditions the
        // effect-applied audio, Stop commits it to the selection). The hint
        // line spells that out so the change is not surprising.
        boolean previewingFx = studioPreviewPlayer != null
                && previewPlaysLiveFx;
        boolean anyEnabled = dspConfig != null && dspConfig.isActive();
        boolean blocked = replaceModeArmed || !isSessionEditable();
        if (fxHint != null) {
            long durMs = Math.max(1L, engine.durationMs());
            String target = formatTimer(
                    Math.round(fxApplyTargetStart * durMs))
                    + " – " + formatTimer(
                    Math.round(fxApplyTargetEnd * durMs));
            if (blocked) {
                fxHint.setText(R.string.fx_hint_disable_replace);
            } else if (fxPreviewPreparing) {
                fxHint.setText(R.string.fx_hint_rendering_preview);
            } else if (previewingFx) {
                fxHint.setText(getString(previewPlaysRenderedFx
                        ? R.string.fx_hint_playing_rendered
                        : R.string.fx_hint_playing_effect, target));
            } else if (anyEnabled) {
                fxHint.setText(getString(rackHasOfflineEffects()
                        ? R.string.fx_hint_audition_offline
                        : R.string.fx_hint_audition, target));
            } else {
                fxHint.setText(R.string.fx_hint_add_effect);
            }
        }
        refreshFxLearnChips();
        // Keep the save path honest: while a chain is enabled but not baked,
        // the incremental part must never be adopted.
        syncFxBakeRequired();
    }

    /**
     * Mirrors the "enabled-but-unbaked FX chain" state into the engine so the
     * save path can never adopt an incremental part that skipped the chain.
     * Called from both {@link #paint()} (which runs after Undo/Trim/Replace
     * reset {@link #dspBakedToRaw}) and {@link #paintFxPanelControls()} so the
     * flag is never stale when the FX panel happens to be closed.
     */
    private void syncFxBakeRequired() {
        if (engine == null) return;
        boolean userConfiguredOrOpenedFx = fxPanelOpen || fxEverOpened;
        engine.setFxBakeRequired(!dspBakedToRaw
                && userConfiguredOrOpenedFx
                && dspConfig != null && dspConfig.isActive());
    }

    /** Small pill button used by the FX inspector's per-effect controls. */
    private TextView makeFxChip(Context ctx, String text, float density) {
        TextView chip = new TextView(ctx);
        chip.setText(text);
        chip.setTextSize(11.5f);
        chip.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        chip.setGravity(android.view.Gravity.CENTER);
        chip.setTextColor(0xFFE6EBF2);
        chip.setBackgroundResource(R.drawable.bg_fx_chip);
        int padH = Math.round(12 * density);
        int padV = Math.round(7 * density);
        chip.setPadding(padH, padV, padH, padV);
        int minTouchPx = Math.round(48 * density);
        chip.setMinHeight(minTouchPx);
        chip.setMinWidth(minTouchPx);
        chip.setMinimumWidth(minTouchPx);
        android.widget.LinearLayout.LayoutParams lp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.setMarginEnd(Math.round(6 * density));
        chip.setLayoutParams(lp);
        OptionsSheet.applyButtonRole(chip);
        chip.setFocusable(true);
        PressAnim.applySoftWithRipple(chip, 0.95f, R.drawable.ripple_rounded_10);
        return chip;
    }

    /**
     * Matches the Trim button behaviour: always enabled while the session is
     * editable, dimming slightly when selection handles are not yet active so
     * tapping it can auto-activate Select mode and prompt the user.
     */
    private void styleFxLearnChip(TextView chip) {
        boolean canEdit = isSessionEditable() && !replaceModeArmed;
        boolean hasSel = canEdit && waveform != null && waveform.hasSelection();
        chip.setEnabled(canEdit);
        chip.setClickable(canEdit);
        chip.setAlpha(!canEdit ? 0.35f : (hasSel ? 1f : 0.75f));
    }

    private void refreshFxLearnChips() {
        if (fxListContainer == null) return;
        refreshFxLearnChips(fxListContainer);
    }

    private void refreshFxLearnChips(View view) {
        if (view.getTag() == FX_LEARN_TAG && view instanceof TextView) {
            styleFxLearnChip((TextView) view);
            return;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                refreshFxLearnChips(group.getChildAt(i));
            }
        }
    }

    /** Harmonious hardware-console category accent per FX module family. */
    static int fxAccentColor(DspChain.EffectType type) {
        if (type == null) return 0xFF94A3B8;
        return fxCategoryAccent(DspChain.categoryOf(type));
    }

    /** Studio-module palette: teal Restoration, amber Dynamics, sky EQ, violet Spatial/Creative. */
    static int fxCategoryAccent(FxCategory category) {
        if (category == null) return 0xFF94A3B8;
        switch (category) {
            case RESTORATION: return 0xFF2DD4BF;
            case DYNAMICS:    return 0xFFF59E0B;
            case EQUALIZER:   return 0xFF38BDF8;
            case SPATIAL:     return 0xFFA78BFA;
            case TIME:        return 0xFF60A5FA;
            case CREATIVE:    return 0xFFC084FC;
            case ANALYZER:    return 0xFF34D399;
            case TOOLS:
            default:          return 0xFF94A3B8;
        }
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    /** Sleek dark slate rack module with subtle cool-graphite border (no harsh red outlines). */
    private static android.graphics.drawable.Drawable fxCardBackground(
            boolean enabled, int accent, float density) {
        return fxCardBackground(enabled, accent, density, true);
    }

    private static android.graphics.drawable.Drawable fxCardBackground(
            boolean enabled, int accent, float density, boolean clickable) {
        android.graphics.drawable.GradientDrawable shape =
                new android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                        enabled ? new int[]{0xFF181D28, 0xFF151922}
                                : new int[]{0xFF11151C, 0xFF101319});
        shape.setCornerRadius(14f * density);
        shape.setStroke(Math.max(1, Math.round(density)),
                enabled ? 0xFF2A3140 : 0xFF1D222D);
        android.graphics.drawable.GradientDrawable focusedShape =
                new android.graphics.drawable.GradientDrawable(
                        android.graphics.drawable.GradientDrawable.Orientation.TOP_BOTTOM,
                        enabled ? new int[]{0xFF181D28, 0xFF151922}
                                : new int[]{0xFF11151C, 0xFF101319});
        focusedShape.setCornerRadius(14f * density);
        focusedShape.setStroke(Math.max(2, Math.round(2f * density)), 0xFF4EA1FF);
        android.graphics.drawable.StateListDrawable stateBg =
                new android.graphics.drawable.StateListDrawable();
        stateBg.addState(new int[]{android.R.attr.state_focused}, focusedShape);
        stateBg.addState(new int[]{}, shape);
        if (!clickable) {
            return stateBg;
        }
        return new android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf(0x14FFFFFF),
                stateBg, null);
    }

    /** Crisp 3dp rounded category accent rail on the left edge of each FX module. */
    private static android.graphics.drawable.Drawable fxAccentRailDrawable(
            boolean enabled, int accent, float density) {
        android.graphics.drawable.GradientDrawable rail =
                new android.graphics.drawable.GradientDrawable();
        rail.setShape(android.graphics.drawable.GradientDrawable.RECTANGLE);
        rail.setCornerRadius(2f * density);
        rail.setColor(withAlpha(accent, enabled ? 0xFF : 0x38));
        return rail;
    }

    /** Luminous emerald power/enable ring when active, recessed matte circle when bypassed. */
    private static android.graphics.drawable.Drawable fxToggleBackground(
            boolean enabled, int accent, float density) {
        android.graphics.drawable.GradientDrawable g =
                new android.graphics.drawable.GradientDrawable();
        g.setShape(android.graphics.drawable.GradientDrawable.OVAL);
        if (enabled) {
            g.setColor(0x2434D399);
            g.setStroke(Math.max(1, Math.round(1.5f * density)),
                    0xFF34D399);
        } else {
            g.setColor(0xFF161B24);
            g.setStroke(Math.max(1, Math.round(1.5f * density)),
                    0xFF7D8798);
        }
        int insetPx = Math.round(11 * density);
        return new android.graphics.drawable.InsetDrawable(g, insetPx);
    }

    /**
     * True for the parameter that a slot's primary TeleValue already controls
     * ({@code amt} for percentage stages, {@code cutoff} for the HPF). Every
     * other {@link FxParameter} the processor exposes is rendered as an extra
     * knob in the expanded drawer, so multi-parameter effects get a full
     * inspector with no bespoke UI.
     */
    private static boolean isPrimaryFxParam(DspChain.EffectType type,
                                            String paramId) {
        if (type != null && !type.isLegacyStage()) {
            return paramId != null
                    && paramId.equals(DspChain.primaryParamId(type));
        }
        return "amt".equals(paramId)
                || "cutoff".equals(paramId)
                || "drive".equals(paramId)
                || "warmth".equals(paramId)
                || "presence".equals(paramId);
    }

    static String formatSlotSubtitle(DspChain.EffectSlot slot) {
        return formatSlotSubtitle(slot, null);
    }

    static String formatSlotSubtitle(DspChain.EffectSlot slot,
                                     DspChain.Config cfg) {
        return formatSlotSubtitle(null, slot, cfg);
    }

    static String formatSlotSubtitle(Context ctx,
                                     DspChain.EffectSlot slot,
                                     DspChain.Config cfg) {
        if (slot == null || slot.type == null) return "";
        StringBuilder sb = new StringBuilder();
        String enabledLabel = ctx != null ? ctx.getString(R.string.fx_slot_enabled) : "Enabled";
        String bypassedLabel = ctx != null ? ctx.getString(R.string.fx_slot_bypassed) : "Bypassed";
        sb.append(slot.enabled ? enabledLabel : bypassedLabel).append(" • ");
        AudioProcessor meta =
                FxRackChain.getPrototypeProcessor(slot.type.id);
        FxParameter primary = meta != null
                ? meta.getParam(DspChain.primaryParamId(slot.type)) : null;
        if (primary != null) {
            sb.append(primary.localizedName(ctx)).append(": ")
                    .append(primary.formatRaw(ctx, slot.value));
        } else {
            sb.append(slot.type.localizedParamLabel(ctx)).append(": ")
                    .append(String.format(Locale.getDefault(), "%d", slot.value))
                    .append(FxParameter.localizeUnitString(ctx, slot.type.unit));
        }
        if (supportsNoiseProfile(slot.type) && slot.noiseProfile != null) {
            sb.append(" • ").append(ctx != null ? ctx.getString(R.string.fx_slot_profile) : "Profile");
        }
        int mixPct = Math.round(slot.wetDry * 100f);
        if (mixPct < 100) {
            sb.append(" • ").append(ctx != null
                    ? ctx.getString(R.string.fx_slot_mix_fmt, mixPct)
                    : ("Mix " + mixPct + "%"));
        }
        boolean curveEditor = slot.type == DspChain.EffectType.PARAMETRIC_EQ6
                || slot.type == DspChain.EffectType.GRAPHIC_EQ
                || slot.type == DspChain.EffectType.FILTER_CURVE_EQ;
        if (!slot.extraParams.isEmpty() && !curveEditor) {
            if (meta != null) {
                for (FxParameter param : meta.getParameters()) {
                    if (isPrimaryFxParam(slot.type, param.id)
                            || param.type == FxParameter.Type.ACTION) {
                        continue;
                    }
                    Integer raw = slot.extraParams.get(param.id);
                    if (raw != null && raw != param.defaultRaw) {
                        sb.append(" • ").append(param.localizedName(ctx)).append(": ")
                                .append(param.formatRaw(ctx, raw));
                    }
                }
            }
        }
        sb.append(slot.expanded ? "  ▴" : "  ▾");
        return sb.toString();
    }

    /**
     * True for the effects that learn a noise profile from a selected range.
     */
    private static boolean supportsNoiseProfile(DspChain.EffectType type) {
        return type != null && type.requiresLearnedProfile();
    }

    /**
     * Learns a spectral noise profile from the current waveform selection and
     * stores it on the Noise Suppression Pro slot. The profile is persisted in
     * the rack config, so Apply FX, live preview and later sessions all use the
     * same learned floor.
     */
    private void learnNoiseProfile(DspChain.EffectSlot slot,
                                   Runnable onSlotMutated) {
        if (slot == null || !ensurePausedForEditing()) return;
        if (waveform == null) return;
        if (!waveform.hasSelection()) {
            if (fxPanelOpen) {
                float span = Math.max(0.02f, fxApplyTargetEnd - fxApplyTargetStart);
                float subSpan = Math.max(0.02f, span * 0.35f);
                float mid = 0.5f * (fxApplyTargetStart + fxApplyTargetEnd);
                waveform.selectRange(
                        Math.max(fxApplyTargetStart, mid - subSpan * 0.5f),
                        Math.min(fxApplyTargetEnd, mid + subSpan * 0.5f));
            } else {
                waveform.toggleSelectionAtPlayhead();
            }
            paintEditorStrip();
            paintFxPanelControls();
            Toast.makeText(requireContext(),
                    R.string.fx_noise_select_enabled,
                    Toast.LENGTH_LONG).show();
            return;
        }
        // In effects mode the selection starts as the apply target. Learning
        // from that is useless (it is the speech being treated), so the first
        // tap explains the two-step flow instead of learning garbage.
        boolean stillOnTarget = fxPanelOpen
                && Math.abs(waveform.selectionStartFraction()
                        - fxApplyTargetStart) < 0.0005f
                && Math.abs(waveform.selectionEndFraction()
                        - fxApplyTargetEnd) < 0.0005f;
        if (stillOnTarget) {
            float span = Math.max(0.02f, fxApplyTargetEnd - fxApplyTargetStart);
            float subSpan = Math.max(0.02f, span * 0.35f);
            float mid = 0.5f * (fxApplyTargetStart + fxApplyTargetEnd);
            waveform.selectRange(
                    Math.max(fxApplyTargetStart, mid - subSpan * 0.5f),
                    Math.min(fxApplyTargetEnd, mid + subSpan * 0.5f));
            paintEditorStrip();
            paintFxPanelControls();
            Toast.makeText(requireContext(),
                    R.string.fx_noise_select_narrowed,
                    Toast.LENGTH_LONG).show();
            return;
        }
        File rawFile = engine.rawFile;
        if (rawFile == null || !rawFile.exists()) {
            Toast.makeText(requireContext(), getString(R.string.err_no_editable_audio),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        try {
            FormatConverter.WavInfo info =
                    FormatConverter.readFloatWav(rawFile);
            long totalFrames = info.dataBytes / 4
                    / Math.max(1, info.channels);
            if (totalFrames <= 0) return;
            long start = Math.round(
                    waveform.selectionStartFraction() * totalFrames);
            long end = Math.round(
                    waveform.selectionEndFraction() * totalFrames);
            if (end <= start) {
                Toast.makeText(requireContext(),
                        R.string.fx_noise_select_valid,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            long maxFrames = 8L * Math.max(8000, info.sampleRate);
            if (end - start > maxFrames) end = start + maxFrames;
            int ch = Math.max(1, info.channels);
            final boolean isSpectral = slot.type
                    == DspChain.EffectType.SPECTRAL_NOISE_REDUCTION;
            final int fftSize = isSpectral
                    ? SpectralNoiseReductionProcessor.FFT_SIZE
                    : NoiseSuppressionProcessor.FFT_SIZE;
            final int bins = isSpectral
                    ? SpectralNoiseReductionProcessor.BINS
                    : NoiseSuppressionProcessor.BINS;
            if (end - start < fftSize) {
                Toast.makeText(requireContext(),
                        R.string.fx_noise_select_min_duration,
                        Toast.LENGTH_SHORT).show();
                return;
            }

            // Stream the noise selection in bounded 4096-frame chunks through
            // every effect ABOVE this one and accumulate the learned spectrum
            // incrementally with a small rolling overlap buffer (~16 KB RAM).
            final DspChain prefix = new DspChain(ch, prefixConfigFor(dspConfig, slot));
            final boolean prefixActive = prefix.isActive();
            if (prefixActive) {
                prefix.reset();
                prefix.prepareOffline(rawFile, start, end, info.sampleRate, ch);
            }
            final double[] accumProfile = new double[bins];
            final int[] chunkCount = {0};
            final int overlapFrames = fftSize / 2;
            final float[] carry = new float[overlapFrames * ch];
            final int[] carryValid = {0};
            final float[] windowBuf = new float[(AudioProcessor.DEFAULT_DSP_CHUNK_FRAMES
                    + overlapFrames) * ch];

            EditEngine.forEachFloatChunk(rawFile, start, end,
                    AudioProcessor.DEFAULT_DSP_CHUNK_FRAMES,
                    (chunk, frames, chunkCh, frameOffset) -> {
                        if (prefixActive) {
                            prefix.processInPlace(chunk, frames);
                        }
                        int prevF = carryValid[0];
                        int totalF = prevF + frames;
                        if (prevF > 0) {
                            System.arraycopy(carry, 0, windowBuf, 0, prevF * ch);
                        }
                        System.arraycopy(chunk, 0, windowBuf, prevF * ch, frames * ch);
                        if (totalF >= fftSize) {
                            float[] slice = (totalF * ch == windowBuf.length)
                                    ? windowBuf
                                    : java.util.Arrays.copyOf(windowBuf, totalF * ch);
                            float[] chunkProf = isSpectral
                                    ? SpectralNoiseReductionProcessor.learnProfile(slice, ch)
                                    : NoiseSuppressionProcessor.learnProfile(slice, ch);
                            if (chunkProf != null && chunkProf.length == bins) {
                                for (int b = 0; b < bins; b++) {
                                    accumProfile[b] += chunkProf[b];
                                }
                                chunkCount[0]++;
                            }
                        }
                        int nextCarry = Math.min(overlapFrames, totalF);
                        System.arraycopy(windowBuf, (totalF - nextCarry) * ch,
                                carry, 0, nextCarry * ch);
                        carryValid[0] = nextCarry;
                    });

            float[] profile = null;
            if (chunkCount[0] > 0) {
                profile = new float[bins];
                float inv = 1.0f / chunkCount[0];
                for (int b = 0; b < bins; b++) {
                    profile[b] = (float) (accumProfile[b] * inv);
                }
            }
            if (profile == null) {
                Toast.makeText(requireContext(),
                        R.string.fx_noise_select_min_duration,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            slot.noiseProfile = profile;
            if (slot.value <= 0) slot.value = slot.type.defaultVal;
            slot.enabled = true;
            onSlotMutated.run();
            rebuildFxRackList();
            long startMs = Math.round(start * 1000.0 / Math.max(1, info.sampleRate));
            long endMs = Math.round(end * 1000.0 / Math.max(1, info.sampleRate));
            double seconds = (end - start)
                    / (double) Math.max(1, info.sampleRate);
            Toast.makeText(requireContext(), getString(
                    R.string.fx_noise_profile_learned_toast,
                    formatTimer(startMs), formatTimer(endMs), seconds),
                    Toast.LENGTH_SHORT).show();
        } catch (Exception e) {
            Toast.makeText(requireContext(),
                    R.string.err_analyze_selection,
                    Toast.LENGTH_SHORT).show();
        }
    }

    /** True when the rack contains a duration-changing effect. */
    private boolean rackHasOfflineEffects() {
        if (dspConfig == null) return false;
        for (DspChain.EffectSlot s : dspConfig.slots) {
            if (s == null || !s.enabled || s.type == null) continue;
            AudioProcessor p = FxRackChain.getPrototypeProcessor(s.type.id);
            if (p != null && p.isOfflineOnly()) return true;
        }
        return false;
    }

    /**
     * Snapshot of the enabled effects above {@code target} in rack order, so a
     * learning effect samples the signal exactly as it enters that effect.
     */
    static DspChain.Config prefixConfigFor(DspChain.Config rack,
                                          DspChain.EffectSlot target) {
        DspChain.Config prefix = new DspChain.Config();
        prefix.applyPreset(DspChain.Preset.CLEAR_ALL);
        prefix.activePresetId = DspChain.Preset.CUSTOM.id;
        if (rack == null || target == null) return prefix;
        for (DspChain.EffectSlot s : rack.slots) {
            if (s == target) break;
            if (s == null || s.type == null || !s.enabled) continue;
            DspChain.EffectSlot copy = new DspChain.EffectSlot(
                    s.type, true, s.value, false, s.instanceId);
            copy.wetDry = s.wetDry;
            copy.extraParams.putAll(s.extraParams);
            copy.noiseProfile = s.noiseProfile;
            prefix.slots.add(copy);
        }
        prefix.syncLegacyFieldsFromSlots();
        return prefix;
    }

    private void commitFxSlotEdit(DspChain.EffectSlot slot) {
        if (slot == null || !isAdded()) return;
        if (dspSubRangeBaked) lastEditWasSubRangeBake = true;
        dspBakedToRaw = false;
        dspSubRangeBaked = false;
        dspConfig.activePresetId = DspChain.Preset.CUSTOM.id;
        dspConfig.syncLegacyFieldsFromSlots();
        dspConfig.save(requireContext());
        if (livePreviewDsp != null) {
            livePreviewDsp.updateConfig(dspConfig);
        }
        // The effect-applied waveform overlay follows every rack edit.
        refreshFxPreviewPeaks();
        paintEditorStrip();
        paintFxPanelControls();
    }

    /**
     * Opens one effect in an expanded, self-contained inspector. The pill body
     * stays compact; this modal gives the same slot a large curve canvas, a
     * full-width primary control and every secondary parameter without the
     * inline card's "advanced" fold.
     */
    private void showEffectDetailModal(DspChain.EffectSlot slot) {
        if (slot == null || slot.type == null || !isAdded()) return;
        final Context ctx = requireContext();
        final float density = getResources().getDisplayMetrics().density;
        final int detailSlotIdx = dspConfig != null ? dspConfig.slots.indexOf(slot) : -1;

        final android.app.Dialog dialog = new android.app.Dialog(ctx,
                R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        android.widget.LinearLayout root = new android.widget.LinearLayout(ctx);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_modal);
        int pad = Math.round(16 * density);
        root.setPadding(pad, pad, pad, Math.round(12 * density));

        android.widget.LinearLayout header =
                new android.widget.LinearLayout(ctx);
        header.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        header.setGravity(android.view.Gravity.CENTER_VERTICAL);

        final int detailAccent = fxAccentColor(slot.type);
        View detailRail = new View(ctx);
        detailRail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        detailRail.setBackground(fxAccentRailDrawable(slot.enabled, detailAccent, density));
        android.widget.LinearLayout.LayoutParams detailRailLp =
                new android.widget.LinearLayout.LayoutParams(
                        Math.max(2, Math.round(3 * density)),
                        Math.round(20 * density));
        detailRailLp.setMarginEnd(Math.round(9 * density));
        header.addView(detailRail, detailRailLp);

        TextView title = new TextView(ctx);
        title.setText(slot.type.localizedTitle(ctx));
        title.setTextSize(17f);
        title.setTextColor(0xFFF4F6FA);
        title.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        title.setPaddingRelative(0, 0, Math.round(8 * density), 0);
        header.addView(title, new android.widget.LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView enableChip = makeFxChip(ctx, "", density);
        TextView closeChip = makeFxChip(ctx, getString(R.string.close), density);
        header.addView(enableChip);
        header.addView(closeChip);
        root.addView(header);

        TextView desc = new TextView(ctx);
        desc.setText(slot.type.localizedDescription(ctx));
        desc.setTextSize(11f);
        desc.setTextColor(0xFF8A93A0);
        desc.setLineSpacing(0f, 1.08f);
        android.widget.LinearLayout.LayoutParams descLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        descLp.topMargin = Math.round(6 * density);
        root.addView(desc, descLp);

        android.widget.ScrollView scroll = new android.widget.ScrollView(ctx);
        scroll.setVerticalScrollBarEnabled(false);
        scroll.setClipToPadding(false);
        android.widget.LinearLayout body =
                new android.widget.LinearLayout(ctx);
        body.setOrientation(android.widget.LinearLayout.VERTICAL);
        body.setPadding(0, Math.round(6 * density), 0, Math.round(12 * density));
        scroll.addView(body, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        android.widget.FrameLayout scrollWrap =
                wrapScrollWithModalFades(ctx, scroll, density);
        android.widget.LinearLayout.LayoutParams scrollLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f);
        scrollLp.topMargin = Math.round(4 * density);
        root.addView(scrollWrap, scrollLp);

        final java.util.List<Runnable> refreshers = new java.util.ArrayList<>();
        final Runnable onChanged = () -> {
            commitFxSlotEdit(slot);
            for (Runnable refresh : refreshers) refresh.run();
        };

        EqCurveView[] eqHolder = new EqCurveView[1];
        boolean hasEqView = slot.type == DspChain.EffectType.PARAMETRIC_EQ6
                || slot.type == DspChain.EffectType.GRAPHIC_EQ
                || slot.type == DspChain.EffectType.FILTER_CURVE_EQ;
        if (hasEqView) {
            EqCurveView eqView;
            if (slot.type == DspChain.EffectType.PARAMETRIC_EQ6) {
                eqView = new ParametricEqView(ctx, slot, onChanged);
            } else if (slot.type == DspChain.EffectType.GRAPHIC_EQ) {
                eqView = new GraphicEqView(ctx, slot, onChanged);
            } else {
                eqView = new FilterCurveEqView(ctx, slot, onChanged);
            }
            eqHolder[0] = eqView;
            android.widget.LinearLayout.LayoutParams eqLp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            Math.round(210 * density));
            eqLp.topMargin = Math.round(10 * density);
            body.addView(eqView, eqLp);
            refreshers.add(eqView::invalidate);
        }

        DynamicsGraphView[] dynHolder = new DynamicsGraphView[1];
        if (slot.type == DspChain.EffectType.COMPRESSOR
                || slot.type == DspChain.EffectType.DYNAMIC_COMPRESSOR
                || slot.type == DspChain.EffectType.MULTIBAND_COMPRESSOR) {
            DynamicsGraphView dynView = new DynamicsGraphView(ctx, slot, onChanged);
            dynHolder[0] = dynView;
            android.widget.LinearLayout.LayoutParams dynLp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            Math.round(190 * density));
            dynLp.topMargin = Math.round(10 * density);
            body.addView(dynView, dynLp);
            refreshers.add(dynView::invalidate);
        }

        TeleValue primary = new TeleValue(ctx);
        primary.setCaption(slot.type.localizedParamLabel(ctx));
        AudioProcessor dialMeta =
                FxRackChain.getPrototypeProcessor(slot.type.id);
        String dialId = DspChain.primaryParamId(slot.type);
        FxParameter dialParam = dialMeta == null ? null
                : dialMeta.getParam(dialId);
        if (dialParam != null) {
            primary.setCaption(dialParam.localizedName(ctx));
            primary.setValueScale(Math.max(1, dialParam.scaleDivisor));
            primary.setValueFormatter(raw -> dialParam.formatRaw(ctx, raw));
        }
        primary.setCompact(false);
        primary.configure(slot.type.minVal, slot.type.maxVal,
                slot.type.stepVal, slot.value,
                dialParam != null ? dialParam.localizedUnit(ctx)
                        : FxParameter.localizeUnitString(ctx, slot.type.unit));
        if (detailSlotIdx >= 0) {
            registerTeleValue(primary, "fx_modal:" + detailSlotIdx + ":primary");
        }
        boolean primaryApplicable = dialMeta == null
                || dialMeta.isParamApplicable(dialId, slot.extraParams);
        primary.setEnabled(primaryApplicable);
        primary.setAlpha(primaryApplicable ? 1f : 0.35f);
        android.widget.LinearLayout.LayoutParams primaryLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        primaryLp.topMargin = Math.round(10 * density);
        body.addView(primary, primaryLp);
        refreshers.add(() -> {
            primary.setValue(slot.value, false);
            boolean app = dialMeta == null
                    || dialMeta.isParamApplicable(dialId, slot.extraParams);
            primary.setEnabled(app);
            primary.setAlpha(app ? 1f : 0.35f);
        });

        java.util.function.IntConsumer syncPrimaryLinks = (int val) -> {
            if (slot.type == DspChain.EffectType.NOTCH_FILTER) {
                Integer preset = slot.extraParams.get("preset");
                if (preset != null && ((preset == 1 && val != 50)
                        || (preset == 2 && val != 60))) {
                    slot.extraParams.put("preset", 0);
                }
            } else if (slot.type == DspChain.EffectType.BASS_TREBLE) {
                Integer link = slot.extraParams.get("link");
                if (link != null && link != 0) {
                    slot.extraParams.put("treble", val);
                }
            }
        };
        java.util.function.IntConsumer applyPrimary = (int value) -> {
            slot.value = value;
            syncPrimaryLinks.accept(value);
            syncCoupledFxParams(slot, dialId);
            boolean engages = slot.type.isLegacyStage()
                    ? (value > 0) : (value != slot.type.defaultVal);
            if (!slot.enabled && engages) slot.enabled = true;
            onChanged.run();
        };
        primary.setOnScrubListener(new TeleValue.OnScrubListener() {
            @Override
            public void onScrubValueChanged(int value) {
                applyPrimary.accept(value);
            }

            @Override
            public void onScrubFinished(int value) {
                applyPrimary.accept(value);
            }
        });
        primary.setOnValueChanged(applyPrimary::accept);

        TeleValue modalMixCtl = new TeleValue(ctx);
        modalMixCtl.setCaption(getString(R.string.fx_wet_dry_mix));
        modalMixCtl.setCompact(false);
        modalMixCtl.configure(0, 100, 5,
                Math.round(slot.wetDry * 100f), "%");
        if (detailSlotIdx >= 0) {
            registerTeleValue(modalMixCtl, "fx_modal:" + detailSlotIdx + ":mix");
        }
        android.widget.LinearLayout.LayoutParams modalMixLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        modalMixLp.topMargin = Math.round(8 * density);
        body.addView(modalMixCtl, modalMixLp);
        refreshers.add(() -> modalMixCtl.setValue(
                Math.round(slot.wetDry * 100f), false));
        java.util.function.IntConsumer applyModalMix = (int val) -> {
            slot.wetDry = val / 100f;
            onChanged.run();
        };
        modalMixCtl.setOnScrubListener(new TeleValue.OnScrubListener() {
            @Override
            public void onScrubValueChanged(int value) {
                applyModalMix.accept(value);
            }

            @Override
            public void onScrubFinished(int value) {
                applyModalMix.accept(value);
            }
        });
        modalMixCtl.setOnValueChanged(applyModalMix::accept);

        if (supportsNoiseProfile(slot.type)) {
            TextView profileTv = new TextView(ctx);
            profileTv.setTextSize(11f);
            profileTv.setTextColor(0xFF8A93A0);
            android.widget.LinearLayout.LayoutParams profileLp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            profileLp.topMargin = Math.round(8 * density);
            body.addView(profileTv, profileLp);
            Runnable refreshProfile = () -> {
                boolean learned = slot.noiseProfile != null;
                profileTv.setText(learned
                        ? ctx.getString(R.string.fx_noise_profile_learned,
                                slot.noiseProfile.length)
                        : ctx.getString(R.string.fx_noise_profile_adaptive));
                profileTv.setTextColor(learned
                        ? 0xFF34C759 : 0xFF8A93A0);
            };
            refreshProfile.run();
            refreshers.add(refreshProfile);

            android.widget.LinearLayout profileOps =
                    new android.widget.LinearLayout(ctx);
            profileOps.setOrientation(
                    android.widget.LinearLayout.HORIZONTAL);
            TextView learn = makeFxChip(ctx, getString(R.string.fx_learn_from_selection), density);
            learn.setTag(FX_LEARN_TAG);
            styleFxLearnChip(learn);
            learn.setOnClickListener(v ->
                    learnNoiseProfile(slot, onChanged));
            profileOps.addView(learn);
            if (fxPanelOpen) {
                // The apply target is frozen, so the user is free to pick a
                // different range for the profile without moving the target.
                TextView learnHint = makeFxChip(ctx,
                        getString(R.string.fx_drag_noise_range_hint), density);
                androidx.core.view.ViewCompat.setAccessibilityDelegate(learnHint, null);
                learnHint.setClickable(false);
                learnHint.setFocusable(false);
                learnHint.setAlpha(0.55f);
                profileOps.addView(learnHint);
            }
            if (slot.noiseProfile != null) {
                TextView clear = makeFxChip(ctx, getString(R.string.fx_clear_profile), density);
                clear.setOnClickListener(v -> {
                    slot.noiseProfile = null;
                    onChanged.run();
                });
                profileOps.addView(clear);
            }
            android.widget.LinearLayout.LayoutParams profileOpsLp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            profileOpsLp.topMargin = Math.round(4 * density);
            body.addView(profileOps, profileOpsLp);
        }

        TextView extrasTitle = new TextView(ctx);
        extrasTitle.setText(getString(R.string.fx_all_parameters));
        extrasTitle.setTextSize(11f);
        extrasTitle.setTextColor(0xFF8A93A0);
        extrasTitle.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        android.widget.LinearLayout.LayoutParams extrasLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        extrasLp.topMargin = Math.round(12 * density);
        body.addView(extrasTitle, extrasLp);

        AudioProcessor meta = FxRackChain.getPrototypeProcessor(slot.type.id);
        if (meta != null) {
            for (FxParameter param : meta.getParameters()) {
                if (isPrimaryFxParam(slot.type, param.id)) continue;
                if (slot.type == DspChain.EffectType.WARMTH_BODY
                        && "presence_freq".equals(param.id)) continue;
                if (slot.type == DspChain.EffectType.VOCAL_PRESENCE
                        && "warmth_freq".equals(param.id)) continue;
                if (slot.type == DspChain.EffectType.GRAPHIC_EQ
                        && param.id.matches("g\\d+")) continue;
                if (slot.type == DspChain.EffectType.FILTER_CURVE_EQ
                        && (param.id.startsWith("pf")
                                || param.id.startsWith("pg")
                                || "npts".equals(param.id))) continue;

                if (param.type == FxParameter.Type.BOOLEAN) {
                    TextView chip = makeFxChip(ctx, "", density);
                    androidx.core.view.ViewCompat.setAccessibilityDelegate(chip,
                            new androidx.core.view.AccessibilityDelegateCompat() {
                                @Override
                                public void onInitializeAccessibilityNodeInfo(
                                        @NonNull View host,
                                        @NonNull androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                                    super.onInitializeAccessibilityNodeInfo(host, info);
                                    int rawVal = slot.extraParams.containsKey(param.id)
                                            ? slot.extraParams.get(param.id)
                                            : param.defaultRaw;
                                    boolean on = rawVal != 0;
                                    info.setClassName(android.widget.Switch.class.getName());
                                    info.setCheckable(true);
                                    info.setChecked(on);
                                }
                            });
                    android.widget.LinearLayout.LayoutParams chipLp =
                            new android.widget.LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT);
                    chipLp.topMargin = Math.round(4 * density);
                    body.addView(chip, chipLp);
                    Runnable refresh = () -> {
                        int raw = slot.extraParams.containsKey(param.id)
                                ? slot.extraParams.get(param.id)
                                : param.defaultRaw;
                        boolean app = meta.isParamApplicable(param.id,
                                slot.extraParams);
                        chip.setText(ctx.getString(
                                raw != 0 ? R.string.fx_param_bool_on : R.string.fx_param_bool_off,
                                param.localizedName(ctx)));
                        chip.setEnabled(app);
                        chip.setClickable(app);
                        chip.setAlpha(app ? (raw != 0 ? 1f : 0.72f) : 0.35f);
                    };
                    refresh.run();
                    refreshers.add(refresh);
                    chip.setOnClickListener(v -> {
                        int raw = slot.extraParams.containsKey(param.id)
                                ? slot.extraParams.get(param.id)
                                : param.defaultRaw;
                        boolean nextOn = raw == 0;
                        slot.extraParams.put(param.id, nextOn ? 1 : 0);
                        if (slot.type == DspChain.EffectType.BASS_TREBLE
                                && "link".equals(param.id)) {
                            if (nextOn) {
                                int tVal = slot.extraParams.getOrDefault("treble", 0);
                                if (slot.value == 0 && tVal != 0) {
                                    slot.value = tVal;
                                } else if (slot.value == 0 && tVal == 0) {
                                    slot.value = 300;
                                    slot.extraParams.put("treble", 300);
                                } else {
                                    slot.extraParams.put("treble", slot.value);
                                }
                            } else if (slot.value == 300
                                    && slot.extraParams.getOrDefault("treble", 0) == 300) {
                                slot.value = 0;
                                slot.extraParams.put("treble", 0);
                            }
                        }
                        if (!slot.enabled) slot.enabled = true;
                        onChanged.run();
                    });
                    continue;
                }
                if (param.type == FxParameter.Type.ENUM
                        && param.enumLabels != null
                        && param.enumLabels.length > 0) {
                    TextView chip = makeFxChip(ctx, "", density);
                    android.widget.LinearLayout.LayoutParams chipLp =
                            new android.widget.LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT);
                    chipLp.topMargin = Math.round(4 * density);
                    body.addView(chip, chipLp);
                    Runnable refresh = () -> {
                        int cur = param.clampRaw(
                                slot.extraParams.containsKey(param.id)
                                        ? slot.extraParams.get(param.id)
                                        : param.defaultRaw);
                        chip.setText(getString(R.string.fx_param_value_fmt,
                                param.localizedName(ctx), param.localizedEnumLabel(ctx, cur)));
                        boolean app = meta.isParamApplicable(param.id,
                                slot.extraParams);
                        chip.setEnabled(app);
                        chip.setClickable(app);
                        chip.setAlpha(app ? 1f : 0.35f);
                    };
                    refresh.run();
                    refreshers.add(refresh);
                    chip.setOnClickListener(v -> {
                        int cur = param.clampRaw(
                                slot.extraParams.containsKey(param.id)
                                        ? slot.extraParams.get(param.id)
                                        : param.defaultRaw);
                        int next = (cur + 1) % param.enumLabels.length;
                        slot.extraParams.put(param.id, next);
                        if (slot.type == DspChain.EffectType.NOTCH_FILTER
                                && "preset".equals(param.id)) {
                            if (next == 1) slot.value = 50;
                            else if (next == 2) slot.value = 60;
                        }
                        if (!slot.enabled) slot.enabled = true;
                        onChanged.run();
                    });
                    continue;
                }
                if (param.type == FxParameter.Type.ACTION) {
                    TextView chip = makeFxChip(ctx, param.localizedName(ctx), density);
                    android.widget.LinearLayout.LayoutParams chipLp =
                            new android.widget.LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT);
                    chipLp.topMargin = Math.round(4 * density);
                    body.addView(chip, chipLp);
                    chip.setOnClickListener(v -> {
                        int triggers = slot.extraParams.containsKey(param.id)
                                ? slot.extraParams.get(param.id) + 1 : 1;
                        slot.extraParams.put(param.id, triggers);
                        if (!slot.enabled) slot.enabled = true;
                        onChanged.run();
                    });
                    continue;
                }
                if (param.type != FxParameter.Type.INT
                        && param.type != FxParameter.Type.FLOAT) {
                    continue;
                }

                TeleValue pc = new TeleValue(ctx);
                pc.setCaption(param.localizedName(ctx));
                pc.setValueScale(Math.max(1, param.scaleDivisor));
                pc.setValueFormatter(raw -> param.formatRaw(ctx, raw));
                pc.configure(param.minRaw, param.maxRaw,
                        param.interactionStepRaw(),
                        slot.extraParams.containsKey(param.id)
                                ? slot.extraParams.get(param.id)
                                : param.defaultRaw,
                        param.localizedUnit(ctx));
                if (detailSlotIdx >= 0) {
                    registerTeleValue(pc, "fx_modal:" + detailSlotIdx + ":" + param.id);
                }
                android.widget.LinearLayout.LayoutParams pcLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                pcLp.topMargin = Math.round(6 * density);
                body.addView(pc, pcLp);
                boolean paramApplicable = meta.isParamApplicable(param.id,
                        slot.extraParams);
                pc.setEnabled(paramApplicable);
                pc.setAlpha(paramApplicable ? 1f : 0.35f);
                refreshers.add(() -> {
                    Integer raw = slot.extraParams.get(param.id);
                    pc.setValue(raw != null ? raw : param.defaultRaw, false);
                    boolean app = meta.isParamApplicable(param.id,
                            slot.extraParams);
                    pc.setEnabled(app);
                    pc.setAlpha(app ? 1f : 0.35f);
                });
                java.util.function.IntConsumer applyExtra = (int value) -> {
                    slot.extraParams.put(param.id, value);
                    if (slot.type == DspChain.EffectType.BASS_TREBLE
                            && "treble".equals(param.id)) {
                        Integer link = slot.extraParams.get("link");
                        if (link != null && link != 0) {
                            slot.value = value;
                        }
                    }
                    syncCoupledFxParams(slot, param.id);
                    if (!slot.enabled && value != param.defaultRaw) {
                        slot.enabled = true;
                    }
                    onChanged.run();
                };
                pc.setOnScrubListener(new TeleValue.OnScrubListener() {
                    @Override
                    public void onScrubValueChanged(int value) {
                        applyExtra.accept(value);
                    }

                    @Override
                    public void onScrubFinished(int value) {
                        applyExtra.accept(value);
                    }
                });
                pc.setOnValueChanged(applyExtra::accept);
            }
        }

        androidx.core.view.ViewCompat.setAccessibilityDelegate(
                enableChip, CHECKABLE_BUTTON_DELEGATE);
        Runnable refreshHeader = () -> {
            Object prevEnabled = enableChip.getTag(R.id.tag_fx_enabled);
            boolean changed = prevEnabled instanceof Boolean
                    && ((Boolean) prevEnabled) != slot.enabled;
            enableChip.setTag(R.id.tag_fx_enabled, slot.enabled);
            enableChip.setSelected(slot.enabled);
            enableChip.setText(slot.enabled ? R.string.fx_state_active : R.string.fx_state_bypassed);
            int chipColor = slot.enabled ? 0xFF34D399 : 0xFF98A2B3;
            int titleColor = slot.enabled ? 0xFFF4F6FA : 0xFF98A2B3;
            enableChip.animate().cancel();
            enableChip.setAlpha(1.0f);
            android.graphics.drawable.Drawable targetRail =
                    fxAccentRailDrawable(slot.enabled, detailAccent, density);
            if (changed && enableChip.isLaidOut() && PressAnim.areAnimatorsEnabled(ctx)) {
                PressAnim.animateTextColor(enableChip, chipColor, 180L);
                PressAnim.animateTextColor(title, titleColor, 180L);
                PressAnim.crossfadeBackground(detailRail, detailRail.getBackground(), targetRail, 180);
            } else {
                enableChip.setTextColor(chipColor);
                detailRail.setBackground(targetRail);
                title.setTextColor(titleColor);
            }
        };
        refreshHeader.run();
        refreshers.add(refreshHeader);
        enableChip.setOnClickListener(v -> {
            slot.enabled = !slot.enabled;
            onChanged.run();
            if (PressAnim.areAnimatorsEnabled(ctx)) {
                PressAnim.nudge(enableChip, 1.06f);
            }
        });
        closeChip.setOnClickListener(v -> dialog.dismiss());

        android.widget.LinearLayout footer =
                new android.widget.LinearLayout(ctx);
        footer.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        footer.setGravity(android.view.Gravity.END);
        TextView reset = makeFxChip(ctx, getString(R.string.fx_reset_effect), density);
        TextView done = makeFxChip(ctx, getString(R.string.fx_done), density);
        done.setBackgroundResource(R.drawable.bg_fx_add_btn);
        done.setTextColor(0xFFF4F6FA);
        PressAnim.attachRipple(done, R.drawable.ripple_rounded_14);
        reset.setOnClickListener(v -> {
            slot.value = slot.type.defaultVal;
            slot.wetDry = 1f;
            slot.extraParams.clear();
            slot.noiseProfile = null;
            onChanged.run();
        });
        done.setOnClickListener(v -> dialog.dismiss());
        footer.addView(reset);
        footer.addView(done);
        android.widget.LinearLayout.LayoutParams footerLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        footerLp.topMargin = Math.round(10 * density);
        root.addView(footer, footerLp);

        dialog.setOnDismissListener(d -> {
            if (activeModalDialog == dialog) {
                activeModalDialog = null;
                if (!dismissingModalForDestroy && viewAlive.get()) {
                    fxInspectorSlotIdx = -1;
                }
            }
            if (eqHolder[0] != null) eqHolder[0].invalidate();
            if (isAdded()) rebuildFxRackList();
        });
        dialog.setContentView(root);
        android.view.Window window = dialog.getWindow();
        if (window != null) {
            window.setBackgroundDrawable(
                    new android.graphics.drawable.ColorDrawable(0x00000000));
            window.setWindowAnimations(R.style.ModalAnim);
            window.setDimAmount(PaneModalHelper.MODAL_DIM_AMOUNT);
        }
        PaneModalHelper.centerOverPane(dialog, requireActivity(), R.id.studioContainer, true);
        if (activeModalDialog != null) {
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
        }
        fxInspectorSlotIdx = dspConfig != null ? dspConfig.slots.indexOf(slot) : -1;
        fxCatalogOpen = false;
        fxCatalogCategoryIdx = 0;
        analysisModalOpen = false;
        recordingSettingsOpen = false;
        analyzerMenuOpen = false;
        fxPresetMenuOpen = false;
        stopModalOpen = false;
        trimChoiceOpen = false;
        saveChoiceOpen = false;
        fxDeleteAllOpen = false;
        activeModalDialog = dialog;
        dialog.show();
    }

    /**
     * Populates the single scrollable FX section with collapsible effect pills
     * (each having a checkmark enable/disable toggle, collapsible TeleValue
     * settings without any progress bar, and a delete button) followed by the
     * "+ Add Effect" button at the bottom of the list.
     */
    private int resolveEffectiveFxPanelWidthPx() {
        if (fxPanel != null && fxPanel.getWidth() > 0) return fxPanel.getWidth();
        if (studioSideInspector != null && studioSideInspector.getWidth() > 0) {
            return studioSideInspector.getWidth();
        }
        if (telePanel != null && telePanel.getWidth() > 0) return telePanel.getWidth();
        View root = getView();
        if (root != null && root.getWidth() > 0) {
            float d = getResources().getDisplayMetrics().density;
            return Math.max(1, root.getWidth() - Math.round(56 * d));
        }
        return getResources().getDisplayMetrics().widthPixels;
    }

    private boolean isCompactFxHeaderWidth() {
        if (studioSideInspector != null) return true;
        if (!isAdded()) return false;
        float dens = Math.max(0.5f, getResources().getDisplayMetrics().density);
        float panelDp = resolveEffectiveFxPanelWidthPx() / dens;
        return panelDp < 540f || getResources().getConfiguration().screenWidthDp < 600;
    }

    private void adaptFxHeaderForWidth(int panelWidthPx) {
        if (fxPanel == null || !isAdded() || panelWidthPx <= 0) return;
        float dens = Math.max(0.5f, getResources().getDisplayMetrics().density);
        float panelDp = panelWidthPx / dens;
        boolean compact = studioSideInspector != null || panelDp < 540f;
        if (lastCompactFxHeader != null && lastCompactFxHeader == compact) return;
        lastCompactFxHeader = compact;

        boolean ultraNarrow = panelDp < 340f;
        int btnPadH = Math.round((ultraNarrow ? 6f : (compact ? 8f : 12f)) * dens);
        int applyPadH = Math.round((ultraNarrow ? 6f : (compact ? 9f : 14f)) * dens);
        int btnMinW = Math.round((compact || ultraNarrow ? 48f : 60f) * dens);
        int gapPx = Math.round((compact ? 4f : 6f) * dens);
        float btnSp = ultraNarrow ? 10f : (compact ? 11f : 11.5f);

        View[] actionBtns = {fxToolsBtn, fxApplyBtn, fxCloseBtn};
        for (int i = 0; i < actionBtns.length; i++) {
            View b = actionBtns[i];
            if (!(b instanceof TextView)) continue;
            TextView tv = (TextView) b;
            int padH = (b == fxApplyBtn) ? applyPadH : btnPadH;
            tv.setMinWidth(btnMinW);
            tv.setPadding(padH, tv.getPaddingTop(), padH, tv.getPaddingBottom());
            tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, btnSp);
            if (tv.getLayoutParams() instanceof ViewGroup.MarginLayoutParams && i < actionBtns.length - 1) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) tv.getLayoutParams();
                if (mlp.getMarginEnd() != gapPx) {
                    mlp.setMarginEnd(gapPx);
                    tv.setLayoutParams(mlp);
                }
            }
        }
        if (fxPresetDropdown != null) {
            int pPadH = Math.round((compact ? 8f : 12f) * dens);
            fxPresetDropdown.setPadding(pPadH, fxPresetDropdown.getPaddingTop(),
                    pPadH, fxPresetDropdown.getPaddingBottom());
            fxPresetDropdown.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, compact ? 11f : 11.5f);
        }
        if (fxTitle != null) {
            fxTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, compact ? 11.5f : 12.5f);
        }
        paintFxPanelControls();
    }

    private boolean isWideFxCardWidth(int panelWidthPx) {
        if (panelWidthPx <= 0 || !isAdded()) return false;
        float dens = Math.max(0.5f, getResources().getDisplayMetrics().density);
        int padH = fxPanel != null ? (fxPanel.getPaddingLeft() + fxPanel.getPaddingRight()) : 0;
        int innerPx = Math.max(1, panelWidthPx - padH);
        float availDp = innerPx / dens;
        if (studioSideInspector == null) {
            availDp = Math.min(640f, availDp);
        }
        return availDp >= 440f;
    }

    private void attachScrollFades(android.widget.ScrollView scroll, View topFade, View bottomFade) {
        if (scroll == null) return;
        scroll.setVerticalFadingEdgeEnabled(true);
        scroll.setOnScrollChangeListener((v, scrollX, scrollY, oldScrollX, oldScrollY) ->
                syncScrollFades(scroll, topFade, bottomFade));
        scroll.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) ->
                syncScrollFades(scroll, topFade, bottomFade));
        scroll.post(() -> syncScrollFades(scroll, topFade, bottomFade));
    }

    private void syncScrollFades(android.widget.ScrollView scroll, View topFade, View bottomFade) {
        if (scroll == null) return;
        setScrollFadeVisible(topFade, scroll.canScrollVertically(-1));
        setScrollFadeVisible(bottomFade, scroll.canScrollVertically(1));
    }

    private void setScrollFadeVisible(@Nullable View fade, boolean show) {
        if (fade == null) return;
        Object prev = fade.getTag(R.id.tag_fade_visible);
        if (prev instanceof Boolean && ((Boolean) prev) == show) {
            return;
        }
        fade.setTag(R.id.tag_fade_visible, show);
        fade.animate().withEndAction(null).cancel();
        if (prev == null || !fade.isLaidOut()
                || !PressAnim.areAnimatorsEnabled(fade.getContext())) {
            fade.setAlpha(show ? 1f : 0f);
            fade.setVisibility(show ? View.VISIBLE : View.INVISIBLE);
            return;
        }
        fade.setVisibility(View.VISIBLE);
        fade.animate()
                .alpha(show ? 1f : 0f)
                .setDuration(140L)
                .setInterpolator(PressAnim.SMOOTH_OUT)
                .withEndAction(() -> {
                    if (!show && Boolean.FALSE.equals(fade.getTag(R.id.tag_fade_visible))) {
                        fade.setVisibility(View.INVISIBLE);
                    }
                })
                .start();
    }

    private android.widget.FrameLayout wrapScrollWithModalFades(
            Context ctx, android.widget.ScrollView scroll, float density) {
        android.widget.FrameLayout wrap = new android.widget.FrameLayout(ctx);
        wrap.addView(scroll, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        int fadeH = Math.round(22 * density);

        View topFade = new View(ctx);
        topFade.setBackgroundResource(R.drawable.bg_modal_fade_top);
        topFade.setClickable(false);
        topFade.setFocusable(false);
        topFade.setAlpha(0f);
        topFade.setVisibility(View.INVISIBLE);
        wrap.addView(topFade, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, fadeH,
                android.view.Gravity.TOP));

        View bottomFade = new View(ctx);
        bottomFade.setBackgroundResource(R.drawable.bg_modal_fade_bottom);
        bottomFade.setClickable(false);
        bottomFade.setFocusable(false);
        bottomFade.setAlpha(0f);
        bottomFade.setVisibility(View.INVISIBLE);
        wrap.addView(bottomFade, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, fadeH,
                android.view.Gravity.BOTTOM));

        wrap.setTag(new View[]{topFade, bottomFade});
        attachScrollFades(scroll, topFade, bottomFade);
        return wrap;
    }

    private void applyWideFxRackConstraints(int panelWidthPx) {
        if (fxPanel == null || !isAdded() || panelWidthPx <= 0) return;
        adaptFxHeaderForWidth(panelWidthPx);
        if (studioSideInspector != null) {
            View headerBar = fxPanel.findViewById(R.id.fxHeaderBar);
            if (headerBar != null) {
                ViewGroup.LayoutParams hlp = headerBar.getLayoutParams();
                if (hlp != null && hlp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                    hlp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    headerBar.setLayoutParams(hlp);
                }
            }
            if (fxListContainer != null) {
                ViewGroup.LayoutParams llp = fxListContainer.getLayoutParams();
                if (llp != null && llp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                    llp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    fxListContainer.setLayoutParams(llp);
                }
            }
            if (fxFooter != null) {
                ViewGroup.LayoutParams flp = fxFooter.getLayoutParams();
                if (flp != null && flp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                    flp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                    fxFooter.setLayoutParams(flp);
                }
            }
            return;
        }
        float dens = getResources().getDisplayMetrics().density;
        int innerAvail = Math.max(1, panelWidthPx - fxPanel.getPaddingLeft() - fxPanel.getPaddingRight());
        int maxRackW = Math.min(innerAvail, Math.round(640 * dens));
        View headerBar = fxPanel.findViewById(R.id.fxHeaderBar);
        if (headerBar != null) {
            ViewGroup.LayoutParams hlp = headerBar.getLayoutParams();
            if (hlp != null && hlp.width != maxRackW) {
                hlp.width = maxRackW;
                headerBar.setLayoutParams(hlp);
            }
        }
        if (fxListContainer != null) {
            ViewGroup.LayoutParams llp = fxListContainer.getLayoutParams();
            if (llp instanceof android.widget.FrameLayout.LayoutParams) {
                android.widget.FrameLayout.LayoutParams flp = (android.widget.FrameLayout.LayoutParams) llp;
                if (flp.width != maxRackW || flp.gravity != android.view.Gravity.CENTER_HORIZONTAL) {
                    flp.width = maxRackW;
                    flp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
                    fxListContainer.setLayoutParams(flp);
                }
            }
        }
        if (fxFooter != null) {
            int maxFooterW = Math.min(maxRackW, Math.round(420 * dens));
            ViewGroup.LayoutParams flp = fxFooter.getLayoutParams();
            if (flp instanceof android.widget.LinearLayout.LayoutParams) {
                android.widget.LinearLayout.LayoutParams llp = (android.widget.LinearLayout.LayoutParams) flp;
                if (llp.width != maxFooterW || llp.gravity != android.view.Gravity.CENTER_HORIZONTAL) {
                    llp.width = maxFooterW;
                    llp.gravity = android.view.Gravity.CENTER_HORIZONTAL;
                    fxFooter.setLayoutParams(llp);
                }
            }
        }
    }

    private void rebuildFxRackList() {
        if (fxListContainer == null || !isAdded()) return;
        Context ctx = requireContext();
        fxListContainer.removeAllViews();
        if (fxFooter != null) fxFooter.removeAllViews();
        float density = getResources().getDisplayMetrics().density;
        int pad = Math.round(8 * density);
        int gap = Math.round(5 * density);
        int panelW = resolveEffectiveFxPanelWidthPx();
        if (panelW > 0) applyWideFxRackConstraints(panelW);
        final boolean wideCard = isWideFxCardWidth(panelW);
        lastBuiltWideFxCard = wideCard;

        for (int i = 0; i < dspConfig.slots.size(); i++) {
            final DspChain.EffectSlot slot = dspConfig.slots.get(i);
            final int accent = fxAccentColor(slot.type);
            final int subEnabledColor = ContextCompat.getColor(ctx, R.color.fx_text_summary);
            android.widget.LinearLayout pill = new android.widget.LinearLayout(ctx);
            pill.setOrientation(android.widget.LinearLayout.VERTICAL);
            pill.setBackground(fxCardBackground(slot.enabled, accent, density, false));
            pill.setTag(R.id.tag_fx_enabled, slot.enabled);
            pill.setAlpha(1f);
            pill.setPadding(Math.round(10 * density), Math.round(9 * density),
                    Math.round(10 * density), Math.round(9 * density));

            android.widget.LinearLayout.LayoutParams pillLp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);

            // Header Row: [Category Rail] [Power/Enable Ring] | [Title + Silver Summary] | [Expand] [Delete]
            android.widget.LinearLayout header = new android.widget.LinearLayout(ctx);
            header.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            header.setGravity(android.view.Gravity.CENTER_VERTICAL);

            // 0) Crisp 3dp rounded category accent bar
            android.view.View accentBar = new android.view.View(ctx);
            accentBar.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            accentBar.setBackground(fxAccentRailDrawable(slot.enabled, accent, density));
            int railW = Math.max(2, Math.round(3 * density));
            int railH = Math.round(24 * density);
            android.widget.LinearLayout.LayoutParams railLp =
                    new android.widget.LinearLayout.LayoutParams(railW, railH);
            railLp.setMarginEnd(0);
            header.addView(accentBar, railLp);

            // 1) Clean circular Power / Enable Toggle
            TextView checkBtn = new TextView(ctx);
            checkBtn.setText(slot.enabled ? "✓" : "");
            checkBtn.setTextSize(12.5f);
            checkBtn.setGravity(android.view.Gravity.CENTER);
            checkBtn.setTextColor(slot.enabled ? 0xFF34D399 : 0x00000000);
            checkBtn.setBackground(fxToggleBackground(slot.enabled, accent,
                    density));
            checkBtn.setContentDescription(slot.enabled
                    ? getString(R.string.a11y_fx_enabled, slot.type.localizedTitle(ctx))
                    : getString(R.string.a11y_fx_bypassed, slot.type.localizedTitle(ctx)));
            checkBtn.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override
                public void onInitializeAccessibilityNodeInfo(View host,
                        android.view.accessibility.AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(android.widget.CheckBox.class.getName());
                    info.setCheckable(true);
                    info.setChecked(slot.enabled);
                }
            });
            int chkSz = Math.round(48 * density);
            android.widget.LinearLayout.LayoutParams chkLp =
                    new android.widget.LinearLayout.LayoutParams(chkSz, chkSz);
            chkLp.setMarginEnd(0);
            PressAnim.applySoftWithRipple(checkBtn, 0.90f, R.drawable.ripple_circle);
            header.addView(checkBtn, chkLp);

            // 2) Crisp White Title + Muted Silver Parameter Summary
            android.widget.LinearLayout titleCol = new android.widget.LinearLayout(ctx);
            titleCol.setOrientation(android.widget.LinearLayout.VERTICAL);
            TextView titleTv = new TextView(ctx);
            titleTv.setText(slot.type.localizedTitle(ctx));
            titleTv.setTextSize(13.5f);
            titleTv.setTextColor(slot.enabled ? 0xFFF4F6FA : 0xFF98A2B3);
            titleTv.setTypeface(android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.NORMAL));

            TextView subTv = new TextView(ctx);
            subTv.setText(formatSlotSubtitle(ctx, slot, dspConfig));
            subTv.setTextSize(10.5f);
            subTv.setSingleLine(true);
            subTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            subTv.setTextColor(slot.enabled ? subEnabledColor : 0xFF949EB3);
            subTv.setBackgroundResource(R.drawable.bg_fx_lcd_pill);
            subTv.setPadding(Math.round(7 * density), Math.round(2 * density),
                    Math.round(7 * density), Math.round(2 * density));
            android.widget.LinearLayout.LayoutParams subLp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            subLp.topMargin = Math.round(4 * density);
            titleCol.addView(titleTv);
            titleCol.addView(subTv, subLp);
            header.addView(titleCol, new android.widget.LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            // 3) Subtle Rounded Expand Button (opens full inspector)
            android.widget.ImageView expandBtn =
                    new android.widget.ImageView(ctx);
            expandBtn.setImageResource(R.drawable.ic_expand);
            expandBtn.setColorFilter(0xFF98A2B3);
            expandBtn.setContentDescription(
                    ctx.getString(R.string.fx_open_inspector, slot.type.localizedTitle(ctx)));
            OptionsSheet.applyButtonRole(expandBtn);
            int expandSz = Math.round(48 * density);
            int expandPad = Math.round(15 * density);
            expandBtn.setMinimumWidth(expandSz);
            expandBtn.setMinimumHeight(expandSz);
            expandBtn.setPadding(expandPad, expandPad,
                    expandPad, expandPad);
            expandBtn.setBackgroundResource(R.drawable.bg_fx_icon_btn);
            PressAnim.applySoftWithRipple(expandBtn, 0.92f, R.drawable.ripple_rounded_8);
            android.widget.LinearLayout.LayoutParams expandLp =
                    new android.widget.LinearLayout.LayoutParams(
                            expandSz, expandSz);
            expandLp.setMarginEnd(Math.round(5 * density));
            header.addView(expandBtn, expandLp);

            // 4) Subtle Rounded Delete Button (removes effect from rack)
            android.widget.ImageView delBtn = new android.widget.ImageView(ctx);
            delBtn.setImageResource(R.drawable.ic_trash);
            delBtn.setColorFilter(0xFF98A2B3);
            delBtn.setContentDescription(
                    ctx.getString(R.string.fx_remove_effect, slot.type.localizedTitle(ctx)));
            OptionsSheet.applyButtonRole(delBtn);
            int delSz = Math.round(48 * density);
            int delPad = Math.round(15 * density);
            delBtn.setMinimumWidth(delSz);
            delBtn.setMinimumHeight(delSz);
            delBtn.setPadding(delPad, delPad, delPad, delPad);
            delBtn.setBackgroundResource(R.drawable.bg_fx_icon_btn);
            PressAnim.applySoftWithRipple(delBtn, 0.92f, R.drawable.ripple_rounded_8);
            header.addView(delBtn, new android.widget.LinearLayout.LayoutParams(delSz, delSz));

            pill.addView(header);

            // Collapsible Settings Body (NO progress bar — clean TeleValue control)
            android.widget.LinearLayout body = new android.widget.LinearLayout(ctx);
            body.setOrientation(android.widget.LinearLayout.VERTICAL);
            body.setVisibility(slot.expanded ? View.VISIBLE : View.GONE);
            android.widget.LinearLayout.LayoutParams bodyLp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            bodyLp.topMargin = Math.round(8 * density);

            TextView descTv = new TextView(ctx);
            descTv.setText(slot.type.localizedDescription(ctx));
            descTv.setTextSize(9.5f);
            descTv.setTextColor(0xFF8A93A0);
            descTv.setMaxLines(2);
            descTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
            if (!compactFxCard) {
                body.addView(descTv);
            }

            TeleValue ctl = new TeleValue(ctx);
            ctl.setCaption(slot.type.localizedParamLabel(ctx));
            AudioProcessor dialMeta =
                    FxRackChain.getPrototypeProcessor(slot.type.id);
            String dialId = DspChain.primaryParamId(slot.type);
            FxParameter dialParam = dialMeta == null ? null
                    : dialMeta.getParam(dialId);
            if (dialParam != null) {
                ctl.setCaption(dialParam.localizedName(ctx));
                ctl.setValueScale(Math.max(1, dialParam.scaleDivisor));
                ctl.setValueFormatter(raw -> dialParam.formatRaw(ctx, raw));
            }
            ctl.configure(slot.type.minVal, slot.type.maxVal,
                    slot.type.stepVal, slot.value,
                    dialParam != null ? dialParam.localizedUnit(ctx)
                            : FxParameter.localizeUnitString(ctx, slot.type.unit));
            ctl.setCompact(true);
            registerTeleValue(ctl, "fx:" + i + ":primary");
            boolean primaryApplicable = dialMeta == null
                    || dialMeta.isParamApplicable(dialId, slot.extraParams);
            ctl.setEnabled(primaryApplicable);
            ctl.setAlpha(primaryApplicable ? 1f : 0.35f);
            pill.addView(body, bodyLp);

            final EqCurveView[] eqViewHolder = new EqCurveView[1];
            final DynamicsGraphView[] dynViewHolder = new DynamicsGraphView[1];
            final TeleValue[] mixCtlHolder = new TeleValue[1];
            final java.util.Map<String, TeleValue> extraControls =
                    new java.util.LinkedHashMap<>();
            Runnable onSlotMutated = () -> {
                // Keep the fact that `raw` still has a sub-range bake at the
                // top of the undo journal: the next whole-take bake/save must
                // roll it back first or the selection gets baked twice.
                if (dspSubRangeBaked) lastEditWasSubRangeBake = true;
                dspBakedToRaw = false;
                dspSubRangeBaked = false;
                dspConfig.activePresetId = DspChain.Preset.CUSTOM.id;
                dspConfig.syncLegacyFieldsFromSlots();
                dspConfig.save(ctx);
                if (livePreviewDsp != null) {
                    livePreviewDsp.updateConfig(dspConfig);
                }
                refreshFxPreviewPeaks();
                ctl.setValue(slot.value, false);
                if (mixCtlHolder[0] != null) {
                    mixCtlHolder[0].setValue(
                            Math.round(slot.wetDry * 100f), false);
                }
                AudioProcessor extraMeta =
                        FxRackChain.getPrototypeProcessor(slot.type.id);
                for (java.util.Map.Entry<String, TeleValue> entry
                        : extraControls.entrySet()) {
                    Integer v = slot.extraParams.get(entry.getKey());
                    FxParameter p = extraMeta != null
                            ? extraMeta.getParam(entry.getKey()) : null;
                    int val = v != null ? v
                            : (p != null ? p.defaultRaw : 0);
                    entry.getValue().setValue(val, false);
                    boolean applicable = extraMeta == null
                            || extraMeta.isParamApplicable(
                                    entry.getKey(), slot.extraParams);
                    entry.getValue().setEnabled(applicable);
                    entry.getValue().setAlpha(applicable ? 1f : 0.35f);
                }
                if (eqViewHolder[0] != null) {
                    eqViewHolder[0].invalidate();
                }
                if (dynViewHolder[0] != null) {
                    dynViewHolder[0].invalidate();
                }
                boolean stateChanged = !Boolean.valueOf(slot.enabled)
                        .equals(pill.getTag(R.id.tag_fx_enabled));
                pill.setTag(R.id.tag_fx_enabled, slot.enabled);
                checkBtn.setText(slot.enabled ? "✓" : "");
                checkBtn.setContentDescription(slot.enabled
                        ? getString(R.string.a11y_fx_enabled, slot.type.localizedTitle(ctx))
                        : getString(R.string.a11y_fx_bypassed, slot.type.localizedTitle(ctx)));
                int targetCheckCol = slot.enabled ? 0xFF34D399 : 0x00000000;
                int targetTitleCol = slot.enabled ? 0xFFF4F6FA : 0xFF98A2B3;
                int targetSubCol = slot.enabled ? subEnabledColor : 0xFF949EB3;
                float targetPillAlpha = 1f;
                if (stateChanged) {
                    android.graphics.drawable.Drawable targetPillBg =
                            fxCardBackground(slot.enabled, accent, density, false);
                    android.graphics.drawable.Drawable targetChkBg =
                            fxToggleBackground(slot.enabled, accent, density);
                    android.graphics.drawable.Drawable targetRailBg =
                            fxAccentRailDrawable(slot.enabled, accent, density);
                    PressAnim.crossfadeBackground(pill, pill.getBackground(), targetPillBg, 180);
                    PressAnim.crossfadeBackground(checkBtn, checkBtn.getBackground(), targetChkBg, 180);
                    PressAnim.crossfadeBackground(accentBar, accentBar.getBackground(), targetRailBg, 180);
                    PressAnim.animateTextColor(checkBtn, targetCheckCol, 180L);
                    PressAnim.animateTextColor(titleTv, targetTitleCol, 180L);
                    PressAnim.animateTextColor(subTv, targetSubCol, 180L);
                    pill.animate().cancel();
                    if (pill.isLaidOut() && PressAnim.areAnimatorsEnabled(ctx)) {
                        pill.animate()
                                .alpha(targetPillAlpha)
                                .setDuration(180L)
                                .setInterpolator(STUDIO_EASE_OUT)
                                .start();
                    } else {
                        pill.setAlpha(targetPillAlpha);
                    }
                } else {
                    subTv.setTextColor(targetSubCol);
                }
                subTv.setText(formatSlotSubtitle(ctx, slot, dspConfig));
                paintEditorStrip();
                paintFxPanelControls();
            };

            // Interactive curve editors for the Stage 3 EQ family at the top
            // of body (below descTv when shown) with compact heights.
            boolean hasEqView = slot.type == DspChain.EffectType.PARAMETRIC_EQ6
                    || slot.type == DspChain.EffectType.GRAPHIC_EQ
                    || slot.type == DspChain.EffectType.FILTER_CURVE_EQ;
            if (hasEqView) {
                EqCurveView eqView;
                if (slot.type == DspChain.EffectType.PARAMETRIC_EQ6) {
                    eqView = new ParametricEqView(ctx, slot, onSlotMutated);
                } else if (slot.type == DspChain.EffectType.GRAPHIC_EQ) {
                    eqView = new GraphicEqView(ctx, slot, onSlotMutated);
                } else {
                    eqView = new FilterCurveEqView(ctx, slot, onSlotMutated);
                }
                eqViewHolder[0] = eqView;
                int eqH = Math.round((wideCard ? 110 : (compactFxCard ? 66 : (phoneFxCompactMode ? 104 : 132))) * density);
                android.widget.LinearLayout.LayoutParams eqLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, eqH);
                eqLp.topMargin = Math.round(((compactFxCard || phoneFxCompactMode) ? 4 : 8) * density);
                body.addView(eqView, eqLp);
            }

            // Dynamics card: interactive transfer curve and live gain
            // reduction meter at the top of body with compact heights.
            if (slot.type == DspChain.EffectType.COMPRESSOR
                    || slot.type == DspChain.EffectType.DYNAMIC_COMPRESSOR
                    || slot.type == DspChain.EffectType.MULTIBAND_COMPRESSOR) {
                DynamicsGraphView dynView = new DynamicsGraphView(
                        ctx, slot, onSlotMutated);
                dynViewHolder[0] = dynView;
                int dynH = Math.round((wideCard ? 110 : (compactFxCard ? 70 : (phoneFxCompactMode ? 108 : 140))) * density);
                android.widget.LinearLayout.LayoutParams dynLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dynH);
                dynLp.topMargin = Math.round(((compactFxCard || phoneFxCompactMode) ? 4 : 8) * density);
                body.addView(dynView, dynLp);
            }

            TeleValue mixCtl = new TeleValue(ctx);
            mixCtl.setCaption(ctx.getString(R.string.fx_wet_dry_mix));
            mixCtl.setCompact(true);
            mixCtl.configure(0, 100, 5,
                    Math.round(slot.wetDry * 100f), "%");
            registerTeleValue(mixCtl, "fx:" + i + ":mix");
            mixCtlHolder[0] = mixCtl;
            mixCtl.setOnScrubListener(new TeleValue.OnScrubListener() {
                @Override
                public void onScrubValueChanged(int value) {
                    slot.wetDry = value / 100f;
                    onSlotMutated.run();
                }

                @Override
                public void onScrubFinished(int value) {
                    slot.wetDry = value / 100f;
                    onSlotMutated.run();
                }
            });
            mixCtl.setOnValueChanged(val -> {
                slot.wetDry = val / 100f;
                onSlotMutated.run();
            });

            if (wideCard && !compactFxCard) {
                android.widget.LinearLayout primaryRow = new android.widget.LinearLayout(ctx);
                primaryRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                primaryRow.setBaselineAligned(false);
                android.widget.LinearLayout.LayoutParams ctlLp =
                        new android.widget.LinearLayout.LayoutParams(
                                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                android.widget.LinearLayout.LayoutParams mixLp =
                        new android.widget.LinearLayout.LayoutParams(
                                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                mixLp.setMarginStart(Math.round(10 * density));
                primaryRow.addView(ctl, ctlLp);
                primaryRow.addView(mixCtl, mixLp);
                android.widget.LinearLayout.LayoutParams pRowLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                pRowLp.topMargin = Math.round(6 * density);
                body.addView(primaryRow, pRowLp);
            } else {
                android.widget.LinearLayout.LayoutParams ctlLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                ctlLp.topMargin = Math.round(4 * density);
                body.addView(ctl, ctlLp);
            }

            if (supportsNoiseProfile(slot.type)) {
                TextView profileTv = new TextView(ctx);
                profileTv.setText(slot.noiseProfile != null
                        ? getString(R.string.fx_noise_profile_learned,
                                slot.noiseProfile.length)
                        : getString(R.string.fx_noise_profile_adaptive));
                profileTv.setTextSize(10.5f);
                profileTv.setTextColor(slot.noiseProfile != null
                        ? 0xFF34C759 : 0xFF8A93A0);
                android.widget.LinearLayout.LayoutParams profileLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                profileLp.topMargin = Math.round(6 * density);
                body.addView(profileTv, profileLp);

                android.widget.LinearLayout profileOps =
                        new android.widget.LinearLayout(ctx);
                profileOps.setOrientation(
                        android.widget.LinearLayout.HORIZONTAL);
                TextView learnBtn = makeFxChip(ctx,
                        getString(R.string.fx_learn_from_selection), density);
                learnBtn.setTag(FX_LEARN_TAG);
                styleFxLearnChip(learnBtn);
                learnBtn.setOnClickListener(v ->
                        learnNoiseProfile(slot, onSlotMutated));
                profileOps.addView(learnBtn);
                if (slot.noiseProfile != null) {
                    TextView clearProfileBtn = makeFxChip(ctx,
                            getString(R.string.fx_clear_profile), density);
                    clearProfileBtn.setOnClickListener(v -> {
                        slot.noiseProfile = null;
                        onSlotMutated.run();
                        rebuildFxRackList();
                    });
                    profileOps.addView(clearProfileBtn);
                }
                android.widget.LinearLayout.LayoutParams profileOpsLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                profileOpsLp.topMargin = Math.round(4 * density);
                body.addView(profileOps, profileOpsLp);
            }

            checkBtn.setOnClickListener(v -> {
                slot.enabled = !slot.enabled;
                onSlotMutated.run();
                PressAnim.nudge(checkBtn, 1.12f);
            });

            androidx.core.view.ViewCompat.setAccessibilityDelegate(header,
                    new androidx.core.view.AccessibilityDelegateCompat() {
                        @Override
                        public void onInitializeAccessibilityNodeInfo(
                                @NonNull View host,
                                @NonNull androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                            super.onInitializeAccessibilityNodeInfo(host, info);
                            info.setClassName(android.widget.Button.class.getName());
                            info.setStateDescription(expandedStateDescription(ctx, slot.expanded));
                            info.addAction(
                                    new androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                                            androidx.core.view.accessibility.AccessibilityNodeInfoCompat.ACTION_CLICK,
                                            ctx.getString(slot.expanded
                                                    ? R.string.fx_collapse_effect
                                                    : R.string.fx_expand_effect,
                                                    slot.type.localizedTitle(ctx))));
                            if (slot.expanded) {
                                info.addAction(androidx.core.view.accessibility.AccessibilityNodeInfoCompat
                                        .AccessibilityActionCompat.ACTION_COLLAPSE);
                            } else {
                                info.addAction(androidx.core.view.accessibility.AccessibilityNodeInfoCompat
                                        .AccessibilityActionCompat.ACTION_EXPAND);
                            }
                        }

                        @Override
                        public boolean performAccessibilityAction(
                                @NonNull View host, int action, @Nullable Bundle args) {
                            if (action == androidx.core.view.accessibility.AccessibilityNodeInfoCompat.ACTION_EXPAND
                                    || action == androidx.core.view.accessibility.AccessibilityNodeInfoCompat.ACTION_COLLAPSE) {
                                return host.performClick();
                            }
                            return super.performAccessibilityAction(host, action, args);
                        }
                    });
            androidx.core.view.ViewCompat.setStateDescription(
                    header, expandedStateDescription(ctx, slot.expanded));
            header.setFocusable(true);
            header.setOnClickListener(v -> {
                beginPanelTransition(fxListContainer, 280L);
                slot.expanded = !slot.expanded;
                body.animate().cancel();
                body.setAlpha(1f);
                body.setVisibility(slot.expanded ? View.VISIBLE : View.GONE);
                androidx.core.view.ViewCompat.setStateDescription(
                        header, expandedStateDescription(ctx, slot.expanded));
                dspConfig.save(ctx);
                subTv.setText(formatSlotSubtitle(ctx, slot, dspConfig));
                if (fxScroll != null) {
                    fxScroll.post(() -> syncScrollFades(fxScroll, fxFadeTop, fxFadeBottom));
                }
            });
            PressAnim.applySoftWithRipple(header, 0.985f, R.drawable.ripple_rounded_10);

            expandBtn.setOnClickListener(v -> showEffectDetailModal(slot));

            delBtn.setOnClickListener(v -> {
                if (dspSubRangeBaked) lastEditWasSubRangeBake = true;
                dspBakedToRaw = false;
                dspSubRangeBaked = false;
                fxAdvancedOpen.remove(slot);
                fxCompactOptionsOpen.remove(slot);
                dspConfig.removeSlot(slot);
                dspConfig.save(ctx);
                if (livePreviewDsp != null) {
                    livePreviewDsp.updateConfig(dspConfig);
                }
                refreshFxPreviewPeaks();
                beginPanelTransition(fxListContainer, 380L);
                rebuildFxRackList();
                paintEditorStrip();
                paintFxPanelControls();
            });

            java.util.function.IntConsumer syncPrimaryLinks = (int val) -> {
                if (slot.type == DspChain.EffectType.NOTCH_FILTER) {
                    Integer pIdx = slot.extraParams.get("preset");
                    if (pIdx != null && ((pIdx == 1 && val != 50)
                            || (pIdx == 2 && val != 60))) {
                        slot.extraParams.put("preset", 0);
                    }
                } else if (slot.type == DspChain.EffectType.BASS_TREBLE) {
                    Integer linkRaw = slot.extraParams.get("link");
                    if (linkRaw != null && linkRaw != 0) {
                        slot.extraParams.put("treble", val);
                    }
                }
                syncCoupledFxParams(slot, DspChain.primaryParamId(slot.type));
            };
            TeleValue.OnScrubListener scrub = new TeleValue.OnScrubListener() {
                @Override
                public void onScrubValueChanged(int value) {
                    slot.value = value;
                    syncPrimaryLinks.accept(value);
                    boolean engages = slot.type.isLegacyStage()
                            ? (value > 0) : (value != slot.type.defaultVal);
                    if (!slot.enabled && engages) slot.enabled = true;
                    onSlotMutated.run();
                }

                @Override
                public void onScrubFinished(int value) {
                    slot.value = value;
                    syncPrimaryLinks.accept(value);
                    boolean engages = slot.type.isLegacyStage()
                            ? (value > 0) : (value != slot.type.defaultVal);
                    if (!slot.enabled && engages) slot.enabled = true;
                    onSlotMutated.run();
                    if (slot.type == DspChain.EffectType.CHANGE_TEMPO
                            || slot.type == DspChain.EffectType.CHANGE_SPEED_AND_PITCH) {
                        rebuildFxRackList();
                    }
                }
            };
            ctl.setOnScrubListener(scrub);
            ctl.setOnValueChanged(val -> {
                slot.value = val;
                syncPrimaryLinks.accept(val);
                boolean engages = slot.type.isLegacyStage()
                        ? (val > 0) : (val != slot.type.defaultVal);
                if (!slot.enabled && engages) slot.enabled = true;
                onSlotMutated.run();
                if (slot.type == DspChain.EffectType.CHANGE_TEMPO
                        || slot.type == DspChain.EffectType.CHANGE_SPEED_AND_PITCH) {
                    rebuildFxRackList();
                }
            });

            // ---- Inspector extras: ordering, blend, reset, extra params ----
            final int slotIdx = i;

            android.widget.LinearLayout ops =
                    new android.widget.LinearLayout(ctx);
            ops.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            android.widget.LinearLayout.LayoutParams opsLp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            opsLp.topMargin = Math.round(8 * density);

            TextView upBtn = makeFxChip(ctx, getString(R.string.fx_move_up), density);
            upBtn.setContentDescription(getString(R.string.fx_move_up_a11y));
            TextView downBtn = makeFxChip(ctx, getString(R.string.fx_move_down), density);
            downBtn.setContentDescription(getString(R.string.fx_move_down_a11y));
            TextView resetBtn = makeFxChip(ctx, getString(R.string.fx_reset), density);
            ops.addView(upBtn);
            ops.addView(downBtn);
            ops.addView(resetBtn);
            if (!compactFxCard) {
                body.addView(ops, opsLp);
                if (!wideCard) {
                    android.widget.LinearLayout.LayoutParams mixLp =
                            new android.widget.LinearLayout.LayoutParams(
                                    ViewGroup.LayoutParams.MATCH_PARENT,
                                    ViewGroup.LayoutParams.WRAP_CONTENT);
                    mixLp.topMargin = Math.round(6 * density);
                    body.addView(mixCtl, mixLp);
                }
            }

            boolean canUp = slotIdx > 0;
            boolean canDown = slotIdx < dspConfig.slots.size() - 1;
            upBtn.setEnabled(canUp);
            upBtn.setAlpha(canUp ? 1f : 0.35f);
            downBtn.setEnabled(canDown);
            downBtn.setAlpha(canDown ? 1f : 0.35f);
            upBtn.setOnClickListener(v -> {
                if (slotIdx <= 0) return;
                DspChain.EffectSlot moved =
                        dspConfig.slots.remove(slotIdx);
                dspConfig.slots.add(slotIdx - 1, moved);
                onSlotMutated.run();
                beginPanelTransition(fxListContainer, 380L);
                rebuildFxRackList();
            });
            downBtn.setOnClickListener(v -> {
                if (slotIdx >= dspConfig.slots.size() - 1) return;
                DspChain.EffectSlot moved =
                        dspConfig.slots.remove(slotIdx);
                dspConfig.slots.add(slotIdx + 1, moved);
                onSlotMutated.run();
                beginPanelTransition(fxListContainer, 380L);
                rebuildFxRackList();
            });
            resetBtn.setOnClickListener(v -> {
                slot.value = slot.type.defaultVal;
                slot.wetDry = 1f;
                slot.extraParams.clear();
                slot.noiseProfile = null;
                onSlotMutated.run();
                beginPanelTransition(fxListContainer, 380L);
                rebuildFxRackList();
            });

            // Secondary processor parameters, laid out two per row so the
            // dense Pro cards stay readable on narrow phones. The legacy
            // stages only surface their own extra knobs; their primary dial
            // stays above.
            java.util.List<View> secondaryViews = new java.util.ArrayList<>();
            AudioProcessor meta = FxRackChain.getPrototypeProcessor(slot.type.id);
            if (meta != null) {
                for (FxParameter param : meta.getParameters()) {
                    if (isPrimaryFxParam(slot.type, param.id)) continue;
                    // The warmth and presence cards share one tone processor;
                    // each card only edits its own corner frequency.
                    if (slot.type == DspChain.EffectType.WARMTH_BODY
                            && "presence_freq".equals(param.id)) continue;
                    if (slot.type == DspChain.EffectType.VOCAL_PRESENCE
                            && "warmth_freq".equals(param.id)) continue;
                    // Curve editors own these params: graphic bands and
                    // filter-curve nodes are dragged on the canvas instead.
                    if (slot.type == DspChain.EffectType.GRAPHIC_EQ
                            && param.id.matches("g\\d+")) continue;
                    if (slot.type == DspChain.EffectType.FILTER_CURVE_EQ
                            && (param.id.startsWith("pf")
                                    || param.id.startsWith("pg")
                                    || "npts".equals(param.id))) continue;
                    if (param.type == FxParameter.Type.BOOLEAN) {
                        TextView b = makeFxChip(ctx, param.localizedName(ctx), density);
                        final int rawBool = slot.extraParams.containsKey(
                                param.id)
                                ? slot.extraParams.get(param.id)
                                : param.defaultRaw;
                        final boolean on = rawBool != 0;
                        b.setText(getString(
                                on ? R.string.fx_param_bool_on
                                        : R.string.fx_param_bool_off,
                                param.localizedName(ctx)));
                        androidx.core.view.ViewCompat.setAccessibilityDelegate(b,
                                new androidx.core.view.AccessibilityDelegateCompat() {
                                    @Override
                                    public void onInitializeAccessibilityNodeInfo(
                                            @NonNull View host,
                                            @NonNull androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                                        super.onInitializeAccessibilityNodeInfo(host, info);
                                        info.setClassName(android.widget.Switch.class.getName());
                                        info.setCheckable(true);
                                        info.setChecked(on);
                                    }
                                });
                        boolean boolApplicable = meta.isParamApplicable(
                                param.id, slot.extraParams);
                        b.setEnabled(boolApplicable);
                        b.setClickable(boolApplicable);
                        b.setAlpha(boolApplicable ? 1f : 0.35f);
                        b.setOnClickListener(v -> {
                            boolean nextOn = !on;
                            slot.extraParams.put(param.id, nextOn ? 1 : 0);
                            if (slot.type == DspChain.EffectType.BASS_TREBLE
                                    && "link".equals(param.id)) {
                                if (nextOn) {
                                    int tVal = slot.extraParams.getOrDefault("treble", 0);
                                    if (slot.value == 0 && tVal != 0) {
                                        slot.value = tVal;
                                    } else if (slot.value == 0 && tVal == 0) {
                                        slot.value = 300;
                                        slot.extraParams.put("treble", 300);
                                    } else {
                                        slot.extraParams.put("treble", slot.value);
                                    }
                                } else if (slot.value == 300
                                        && slot.extraParams.getOrDefault("treble", 0) == 300) {
                                    slot.value = 0;
                                    slot.extraParams.put("treble", 0);
                                }
                            }
                            if (!slot.enabled) slot.enabled = true;
                            onSlotMutated.run();
                            rebuildFxRackList();
                        });
                        secondaryViews.add(b);
                        continue;
                    }
                    if (param.type == FxParameter.Type.ENUM
                            && param.enumLabels != null
                            && param.enumLabels.length > 0) {
                        TextView eChip = makeFxChip(ctx, param.localizedName(ctx), density);
                        final int curIdx = param.clampRaw(
                                slot.extraParams.containsKey(param.id)
                                        ? slot.extraParams.get(param.id)
                                        : param.defaultRaw);
                        eChip.setText(ctx.getString(R.string.fx_param_value_fmt,
                                param.localizedName(ctx), param.localizedEnumLabel(ctx, curIdx)));
                        boolean enumApplicable = meta.isParamApplicable(
                                param.id, slot.extraParams);
                        eChip.setEnabled(enumApplicable);
                        eChip.setClickable(enumApplicable);
                        eChip.setAlpha(enumApplicable ? 1f : 0.35f);
                        eChip.setOnClickListener(v -> {
                            int nextIdx = (curIdx + 1) % param.enumLabels.length;
                            slot.extraParams.put(param.id, nextIdx);
                            if (slot.type == DspChain.EffectType.NOTCH_FILTER
                                    && "preset".equals(param.id)) {
                                if (nextIdx == 1) slot.value = 50;
                                else if (nextIdx == 2) slot.value = 60;
                            }
                            if (!slot.enabled) slot.enabled = true;
                            onSlotMutated.run();
                            rebuildFxRackList();
                        });
                        secondaryViews.add(eChip);
                        continue;
                    }
                    if (param.type == FxParameter.Type.ACTION) {
                        TextView actChip = makeFxChip(ctx, param.localizedName(ctx), density);
                        actChip.setOnClickListener(v -> {
                            int triggers = slot.extraParams.containsKey(param.id)
                                    ? slot.extraParams.get(param.id) + 1 : 1;
                            slot.extraParams.put(param.id, triggers);
                            if (!slot.enabled) slot.enabled = true;
                            onSlotMutated.run();
                            rebuildFxRackList();
                        });
                        secondaryViews.add(actChip);
                        continue;
                    }
                    if (param.type != FxParameter.Type.INT
                            && param.type != FxParameter.Type.FLOAT) {
                        continue;
                    }
                    TeleValue pc = new TeleValue(ctx);
                    pc.setCaption(param.localizedName(ctx));
                    pc.setValueScale(Math.max(1, param.scaleDivisor));
                    pc.setValueFormatter(raw -> param.formatRaw(ctx, raw));
                    pc.configure(param.minRaw, param.maxRaw,
                            param.interactionStepRaw(),
                            slot.extraParams.containsKey(param.id)
                                    ? slot.extraParams.get(param.id)
                                    : param.defaultRaw,
                            param.localizedUnit(ctx));
                    pc.setCompact(true);
                    registerTeleValue(pc, "fx:" + i + ":" + param.id);
                    boolean numApplicable = meta.isParamApplicable(
                            param.id, slot.extraParams);
                    pc.setEnabled(numApplicable);
                    pc.setAlpha(numApplicable ? 1f : 0.35f);
                    extraControls.put(param.id, pc);
                    java.util.function.IntConsumer syncSecondaryLinks = (int value) -> {
                        slot.extraParams.put(param.id, value);
                        if (slot.type == DspChain.EffectType.BASS_TREBLE
                                && "treble".equals(param.id)) {
                            Integer linkRaw = slot.extraParams.get("link");
                            if (linkRaw != null && linkRaw != 0) {
                                slot.value = value;
                            }
                        }
                        syncCoupledFxParams(slot, param.id);
                        if (!slot.enabled && value != param.defaultRaw) {
                            slot.enabled = true;
                        }
                    };
                    pc.setOnScrubListener(new TeleValue.OnScrubListener() {
                        @Override
                        public void onScrubValueChanged(int value) {
                            syncSecondaryLinks.accept(value);
                            onSlotMutated.run();
                        }

                        @Override
                        public void onScrubFinished(int value) {
                            syncSecondaryLinks.accept(value);
                            onSlotMutated.run();
                            if (slot.type == DspChain.EffectType.CHANGE_TEMPO
                                    || slot.type == DspChain.EffectType.CHANGE_SPEED_AND_PITCH) {
                                rebuildFxRackList();
                            }
                        }
                    });
                    pc.setOnValueChanged(val -> {
                        syncSecondaryLinks.accept(val);
                        onSlotMutated.run();
                        if (slot.type == DspChain.EffectType.CHANGE_TEMPO
                                || slot.type == DspChain.EffectType.CHANGE_SPEED_AND_PITCH) {
                            rebuildFxRackList();
                        }
                    });
                    secondaryViews.add(pc);
                }
            }
            if (compactFxCard) {
                final android.widget.LinearLayout compactOptionsBox =
                        new android.widget.LinearLayout(ctx);
                compactOptionsBox.setOrientation(android.widget.LinearLayout.VERTICAL);
                final boolean optionsOpen = fxCompactOptionsOpen.contains(slot);
                compactOptionsBox.setVisibility(optionsOpen ? View.VISIBLE : View.GONE);

                android.widget.LinearLayout.LayoutParams cDescLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                cDescLp.topMargin = Math.round(6 * density);
                compactOptionsBox.addView(descTv, cDescLp);
                compactOptionsBox.addView(ops, opsLp);
                android.widget.LinearLayout.LayoutParams cMixLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                cMixLp.topMargin = Math.round(6 * density);
                compactOptionsBox.addView(mixCtl, cMixLp);
                addFxExtraGrid(compactOptionsBox, secondaryViews, density, false);

                final TextView optionsToggle = makeFxChip(ctx,
                        getString(optionsOpen ? R.string.fx_options_collapse : R.string.fx_options_expand),
                        density);
                optionsToggle.setContentDescription(ctx.getString(R.string.fx_options_toggle));
                android.widget.LinearLayout.LayoutParams optLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                optLp.topMargin = Math.round(6 * density);
                body.addView(optionsToggle, optLp);
                body.addView(compactOptionsBox);
                androidx.core.view.ViewCompat.setAccessibilityDelegate(optionsToggle,
                        new androidx.core.view.AccessibilityDelegateCompat() {
                            @Override
                            public void onInitializeAccessibilityNodeInfo(
                                    @NonNull View host,
                                    @NonNull androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                                super.onInitializeAccessibilityNodeInfo(host, info);
                                info.setClassName(android.widget.Button.class.getName());
                                boolean exp = fxCompactOptionsOpen.contains(slot);
                                info.setStateDescription(expandedStateDescription(ctx, exp));
                                if (exp) {
                                    info.addAction(androidx.core.view.accessibility.AccessibilityNodeInfoCompat
                                            .AccessibilityActionCompat.ACTION_COLLAPSE);
                                } else {
                                    info.addAction(androidx.core.view.accessibility.AccessibilityNodeInfoCompat
                                            .AccessibilityActionCompat.ACTION_EXPAND);
                                }
                            }

                            @Override
                            public boolean performAccessibilityAction(
                                    @NonNull View host, int action, @Nullable Bundle args) {
                                if (action == androidx.core.view.accessibility.AccessibilityNodeInfoCompat.ACTION_EXPAND
                                        || action == androidx.core.view.accessibility.AccessibilityNodeInfoCompat.ACTION_COLLAPSE) {
                                    return host.performClick();
                                }
                                return super.performAccessibilityAction(host, action, args);
                            }
                        });
                androidx.core.view.ViewCompat.setStateDescription(
                        optionsToggle, expandedStateDescription(ctx, optionsOpen));
                optionsToggle.setOnClickListener(v -> {
                    beginPanelTransition(fxListContainer, 260L);
                    boolean show = compactOptionsBox.getVisibility() != View.VISIBLE;
                    compactOptionsBox.animate().cancel();
                    compactOptionsBox.setAlpha(1f);
                    compactOptionsBox.setVisibility(show ? View.VISIBLE : View.GONE);
                    if (show) {
                        fxCompactOptionsOpen.add(slot);
                    } else {
                        fxCompactOptionsOpen.remove(slot);
                    }
                    optionsToggle.setText(getString(show ? R.string.fx_options_collapse : R.string.fx_options_expand));
                    optionsToggle.setContentDescription(ctx.getString(R.string.fx_options_toggle));
                    androidx.core.view.ViewCompat.setStateDescription(
                            optionsToggle, expandedStateDescription(ctx, show));
                    syncScrollFades(fxScroll, fxFadeTop, fxFadeBottom);
                    if (fxScroll != null) {
                        fxScroll.post(() -> syncScrollFades(fxScroll, fxFadeTop, fxFadeBottom));
                    }
                });
            } else if (hasEqView && !secondaryViews.isEmpty()) {
                // The curve canvas is the primary EQ editor; its numeric
                // frequency/gain/Q parameters stay one tap away instead of
                // forming a wall of steppers under the graph.
                final android.widget.LinearLayout advancedBox =
                        new android.widget.LinearLayout(ctx);
                advancedBox.setOrientation(android.widget.LinearLayout.VERTICAL);
                final boolean advancedOpen = fxAdvancedOpen.contains(slot);
                advancedBox.setVisibility(advancedOpen
                        ? View.VISIBLE : View.GONE);
                addFxExtraGrid(advancedBox, secondaryViews, density, wideCard);

                final TextView advancedToggle = makeFxChip(ctx,
                        advancedOpen ? getString(R.string.fx_hide_advanced_controls)
                                : getString(R.string.fx_show_advanced_controls,
                                        secondaryViews.size()),
                        density);
                android.widget.LinearLayout.LayoutParams advLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                advLp.topMargin = Math.round(6 * density);
                body.addView(advancedToggle, advLp);
                body.addView(advancedBox);
                applyExpandableToggleA11y(advancedToggle,
                        () -> fxAdvancedOpen.contains(slot));
                advancedToggle.setOnClickListener(v -> {
                    beginPanelTransition(fxListContainer, 260L);
                    boolean show = advancedBox.getVisibility() != View.VISIBLE;
                    advancedBox.animate().cancel();
                    advancedBox.setAlpha(1f);
                    advancedBox.setVisibility(show ? View.VISIBLE : View.GONE);
                    if (show) {
                        fxAdvancedOpen.add(slot);
                    } else {
                        fxAdvancedOpen.remove(slot);
                    }
                    advancedToggle.setText(show
                            ? getString(R.string.fx_hide_advanced_controls)
                            : getString(R.string.fx_show_advanced_controls,
                                    secondaryViews.size()));
                    androidx.core.view.ViewCompat.setStateDescription(advancedToggle,
                            show ? getString(R.string.a11y_expanded)
                                    : getString(R.string.a11y_collapsed));
                    if (fxScroll != null) {
                        fxScroll.post(() -> syncScrollFades(fxScroll, fxFadeTop, fxFadeBottom));
                    }
                });
            } else {
                addFxExtraGrid(body, secondaryViews, density, wideCard);
            }

            pillLp.topMargin = fxListContainer.getChildCount() > 0 ? Math.round(8 * density) : 0;
            fxListContainer.addView(pill, pillLp);
        }

        // Bottom action row: split horizontally into "+ Add Effect" and "Delete All"
        android.widget.LinearLayout bottomActionRow =
                new android.widget.LinearLayout(ctx);
        bottomActionRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        bottomActionRow.setGravity(android.view.Gravity.CENTER_VERTICAL);
        android.widget.LinearLayout.LayoutParams actionRowLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        boolean compactFooter = compactFxLayoutApplied
                || (studioSideInspector == null && getResources().getConfiguration().screenHeightDp < 600);
        actionRowLp.topMargin = Math.round((compactFooter ? 4 : 8) * density);

        int addPadH = Math.round(12 * density);
        int addPadV = Math.round((compactFooter ? 6 : 10) * density);
        TextView addBtn = new TextView(ctx);
        addBtn.setText(getString(R.string.fx_add_effect_btn));
        addBtn.setContentDescription(getString(R.string.fx_add_effect));
        addBtn.setTextSize(12.5f);
        addBtn.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        addBtn.setGravity(android.view.Gravity.CENTER);
        addBtn.setTextColor(0xFFF4F6FA);
        addBtn.setBackgroundResource(R.drawable.bg_fx_add_btn);
        addBtn.setPadding(addPadH, addPadV, addPadH, addPadV);
        addBtn.setMinHeight(Math.round(48 * density));
        OptionsSheet.applyButtonRole(addBtn);
        addBtn.setFocusable(true);
        android.widget.LinearLayout.LayoutParams addLp =
                new android.widget.LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.45f);
        addLp.setMarginEnd(Math.round(6 * density));
        PressAnim.applySoftWithRipple(addBtn, 0.96f, R.drawable.ripple_rounded_14);
        addBtn.setOnClickListener(v -> showAddEffectSearchDialog());
        bottomActionRow.addView(addBtn, addLp);

        TextView deleteAllBtn = new TextView(ctx);
        deleteAllBtn.setText(getString(R.string.fx_delete_all));
        deleteAllBtn.setTextSize(12f);
        deleteAllBtn.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        deleteAllBtn.setGravity(android.view.Gravity.CENTER);
        boolean hasAnySlots = !dspConfig.slots.isEmpty();
        deleteAllBtn.setTextColor(hasAnySlots ? 0xFFE56B6F : 0xFF5D6672);
        deleteAllBtn.setBackgroundColor(0x00000000);
        deleteAllBtn.setPadding(addPadV, addPadV, addPadV, addPadV);
        deleteAllBtn.setMinHeight(Math.round(48 * density));
        OptionsSheet.applyButtonRole(deleteAllBtn);
        deleteAllBtn.setFocusable(true);
        deleteAllBtn.setEnabled(hasAnySlots);
        deleteAllBtn.setAlpha(hasAnySlots ? 0.92f : 0.38f);
        android.widget.LinearLayout.LayoutParams delAllLp =
                new android.widget.LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.55f);
        delAllLp.setMarginStart(Math.round(4 * density));
        PressAnim.applySoftWithRipple(deleteAllBtn, 0.96f, R.drawable.ripple_rounded_14);
        deleteAllBtn.setOnClickListener(v -> showFxDeleteAllConfirm());
        deleteAllBtn.setClickable(hasAnySlots);
        bottomActionRow.addView(deleteAllBtn, delAllLp);
        if (fxFooter != null) fxFooter.addView(bottomActionRow, actionRowLp);
        else fxListContainer.addView(bottomActionRow, actionRowLp);
        if (fxScroll != null) {
            fxScroll.post(() -> syncScrollFades(fxScroll, fxFadeTop, fxFadeBottom));
        }
    }

    private void showFxDeleteAllConfirm() {
        if (!isAdded() || dspConfig == null || dspConfig.slots.isEmpty()) return;
        if (activeModalDialog != null) {
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
        }
        fxInspectorSlotIdx = -1;
        fxCatalogOpen = false;
        recordingSettingsOpen = false;
        analysisModalOpen = false;
        analyzerMenuOpen = false;
        fxPresetMenuOpen = false;
        stopModalOpen = false;
        trimChoiceOpen = false;
        saveChoiceOpen = false;
        fxDeleteAllOpen = true;
        OptionsSheet.setAnchorView(getView());
        android.app.Dialog dialog = OptionsSheet.showConfirm(requireContext(),
                getString(R.string.fx_delete_all_title),
                getString(R.string.fx_delete_all_msg),
                getString(R.string.fx_delete_all),
                R.drawable.ic_trash,
                true,
                () -> {
                    if (!isAdded() || dspConfig == null) return;
                    if (dspSubRangeBaked) lastEditWasSubRangeBake = true;
                    dspBakedToRaw = false;
                    dspSubRangeBaked = false;
                    fxAdvancedOpen.clear();
                    fxCompactOptionsOpen.clear();
                    dspConfig.clearRack();
                    dspConfig.save(requireContext());
                    if (livePreviewDsp != null) {
                        livePreviewDsp.updateConfig(dspConfig);
                    }
                    refreshFxPreviewPeaks();
                    beginPanelTransition(fxListContainer, 380L);
                    rebuildFxRackList();
                    paintEditorStrip();
                    paintFxPanelControls();
                });
        activeModalDialog = dialog;
        if (dialog != null) {
            dialog.setOnDismissListener(d -> {
                if (activeModalDialog == d) activeModalDialog = null;
                if (!dismissingModalForDestroy && viewAlive.get()) fxDeleteAllOpen = false;
            });
        }
    }

    /**
     * Lays extra FX parameters out in two compact columns. Two-per-row cuts
     * the vertical run of a Pro card roughly in half on a phone, while a lone
     * control (or an odd tail) still gets the full width.
     */
    private void addFxExtraGrid(android.widget.LinearLayout body,
                                java.util.List<View> views, float density,
                                boolean wideCard) {
        if (body == null || views == null || views.isEmpty()) return;
        Context ctx = requireContext();
        if (compactFxCard) {
            for (int i = 0; i < views.size(); i++) {
                android.widget.LinearLayout.LayoutParams lp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.topMargin = Math.round(4 * density);
                body.addView(views.get(i), lp);
            }
            return;
        }
        int gap = Math.round((wideCard ? 10 : 5) * density);
        for (int i = 0; i < views.size(); i += 2) {
            android.widget.LinearLayout row = new android.widget.LinearLayout(ctx);
            row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            row.setBaselineAligned(false);
            boolean pair = i + 1 < views.size();
            android.widget.LinearLayout.LayoutParams lp =
                    new android.widget.LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            row.addView(views.get(i), lp);
            if (pair) {
                android.widget.LinearLayout.LayoutParams rp =
                        new android.widget.LinearLayout.LayoutParams(
                                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                rp.setMarginStart(gap);
                row.addView(views.get(i + 1), rp);
            } else if (wideCard) {
                android.widget.Space spacer = new android.widget.Space(ctx);
                android.widget.LinearLayout.LayoutParams sp =
                        new android.widget.LinearLayout.LayoutParams(
                                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
                sp.setMarginStart(gap);
                row.addView(spacer, sp);
            }
            android.widget.LinearLayout.LayoutParams rowLp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            rowLp.topMargin = Math.round(4 * density);
            body.addView(row, rowLp);
        }
    }

    /** Dropdown menu of premade presets (templates of effects and their settings). */
    private int fxPresetIcon(DspChain.Preset p) {
        switch (p) {
            case VOICE_POLISH: return R.drawable.ic_preset_voice_polish;
            case PODCAST_BROADCAST: return R.drawable.ic_preset_podcast;
            case NOISY_ROOM: return R.drawable.ic_preset_noisy_room;
            case WARM_VOCAL: return R.drawable.ic_preset_warm_vocal;
            case CRISP_CLARITY: return R.drawable.ic_preset_crisp;
            case CLEAR_ALL: return R.drawable.ic_preset_flat;
            default: return R.drawable.ic_edit_fx;
        }
    }

    private void showAnalysisToolsMenu() {
        if (!isAdded()) return;
        List<OptionsSheet.Item> items = new ArrayList<>();
        items.add(OptionsSheet.Item.detail(R.drawable.ic_analyzer_spectrum,
                getString(R.string.analyzer_plot_spectrum),
                getString(R.string.analyzer_plot_spectrum_sub), false,
                () -> analyzeRegion(true)));
        items.add(OptionsSheet.Item.detail(R.drawable.ic_analyzer_diagnostics,
                getString(R.string.analyzer_diagnostics),
                getString(R.string.analyzer_diagnostics_sub), false,
                () -> analyzeRegion(false)));
        if (activeModalDialog != null) {
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
        }
        fxInspectorSlotIdx = -1;
        fxCatalogOpen = false;
        fxCatalogCategoryIdx = 0;
        recordingSettingsOpen = false;
        analysisModalOpen = false;
        fxPresetMenuOpen = false;
        stopModalOpen = false;
        trimChoiceOpen = false;
        saveChoiceOpen = false;
        fxDeleteAllOpen = false;
        analyzerMenuOpen = true;
        OptionsSheet.setAnchorView(getView());
        android.app.Dialog dialog = OptionsSheet.showOptions(requireContext(),
                getString(R.string.analyzer_sheet_title),
                getString(R.string.analyzer_sheet_sub),
                items);
        activeModalDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeModalDialog == d) activeModalDialog = null;
            if (!dismissingModalForDestroy && viewAlive.get()) analyzerMenuOpen = false;
        });
    }

    private void analyzeRegion(boolean spectrum) {
        if (!isAdded() || engine == null || isStudioRawBusy()) return;
        final File raw = engine.rawFile;
        if (raw == null) {
            Toast.makeText(requireContext(), getString(R.string.err_no_audio_loaded),
                    Toast.LENGTH_SHORT).show();
            return;
        }
        final Context appCtx = requireContext().getApplicationContext();
        final boolean hasSelection = waveform != null && waveform.hasSelection();
        final float selStartFrac = hasSelection ? waveform.selectionStartFraction() : 0f;
        final float selEndFrac = hasSelection ? waveform.selectionEndFraction() : 0f;
        final long cursorFrames = engine.cursorFrames();
        final String rawPath = raw.getAbsolutePath();

        studioIoBusy = true;
        boolean submitted = executeStudioIo(() -> {
            ConversionJobs.beginRawRead(rawPath);
            try {
                if (!raw.exists()) {
                    postAnalysisError(appCtx.getString(R.string.err_no_audio_loaded));
                    return;
                }
            final long startFrame;
            final long endFrame;
            final int sampleRate;
            final int channels;
            try {
                FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
                channels = Math.max(1, info.channels);
                sampleRate = info.sampleRate > 0
                        ? info.sampleRate : engine.sessionSampleRate;
                long totalFrames = info.dataBytes / 4L / channels;
                long start;
                long end;
                if (hasSelection) {
                    start = Math.round(selStartFrac * totalFrames);
                    end = Math.round(selEndFrac * totalFrames);
                } else {
                    long cursor = Math.max(0L,
                            Math.min(totalFrames, cursorFrames));
                    start = Math.max(0L, cursor - 32768L);
                    end = Math.min(totalFrames, start + 65536L);
                }
                start = Math.max(0L, Math.min(totalFrames, start));
                end = Math.max(start, Math.min(totalFrames, end));
                long maxFrames = 65536L;
                if (end - start > maxFrames) {
                    long mid = start + (end - start) / 2L;
                    start = Math.max(start, mid - maxFrames / 2L);
                    end = Math.min(end, start + maxFrames);
                }
                if (end <= start) {
                    postAnalysisError(appCtx.getString(R.string.err_analysis_no_selection));
                    return;
                }
                startFrame = start;
                endFrame = end;
            } catch (Exception e) {
                postAnalysisError(appCtx.getString(R.string.err_analysis_read_failed));
                return;
            }

            try {
                float[] buf = EditEngine.readFloatSelection(
                        raw, startFrame, endFrame);
                int frames = buf == null ? 0 : buf.length / channels;
                if (frames <= 0) {
                    postAnalysisError(appCtx.getString(R.string.err_analysis_empty_range));
                    return;
                }
                final String title;
                final String message;
                if (spectrum) {
                    int fft = 256;
                    int limit = Math.min(65536, Math.max(1, frames));
                    while (fft * 2 <= limit) fft *= 2;
                    PlotSpectrumDialog.Result result =
                            PlotSpectrumDialog.analyze(buf, frames, channels,
                                    sampleRate, fft);
                    title = appCtx.getString(R.string.spectrum_peak_frequency);
                    message = PlotSpectrumDialog.summarize(appCtx, result);
                } else {
                    AudioDiagnosticsTool.Report report =
                            AudioDiagnosticsTool.analyze(buf, frames, channels,
                                    sampleRate, 3);
                    title = appCtx.getString(R.string.analyzer_diagnostics);
                    message = report.summary(appCtx);
                }
                if (!isAdded()) return;
                final android.app.Activity activity = getActivity();
                if (activity == null || activity.isFinishing() || activity.isDestroyed()) {
                    return;
                }
                activity.runOnUiThread(() -> {
                    if (!isAdded() || activity.isFinishing() || activity.isDestroyed()) {
                        return;
                    }
                    showAnalysisSummary(title, message);
                });
            } catch (Exception e) {
                postAnalysisError(appCtx.getString(R.string.err_analysis_failed));
            }
            } finally {
                ConversionJobs.endRawRead(rawPath);
                completionHandler.post(() -> releaseStudioIoAndDrain());
            }
        });
        if (!submitted) {
            releaseStudioIoAndDrain();
        }
    }

    private void postAnalysisError(String message) {
        if (!isAdded()) return;
        final android.app.Activity activity = getActivity();
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        activity.runOnUiThread(() -> {
            if (isAdded() && !activity.isFinishing() && !activity.isDestroyed()) {
                Toast.makeText(requireContext(), message,
                        Toast.LENGTH_SHORT).show();
            }
        });
    }

    private void showAnalysisSummary(String title, String message) {
        if (!isAdded()) return;
        final Context ctx = requireContext();
        final float density = getResources().getDisplayMetrics().density;
        final android.app.Dialog dialog = new android.app.Dialog(ctx,
                R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        android.widget.LinearLayout root = new android.widget.LinearLayout(ctx);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_modal);
        int pad = Math.round(18 * density);
        root.setPadding(pad, pad, pad, Math.round(14 * density));

        TextView heading = new TextView(ctx);
        heading.setLayoutParams(new android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        heading.setGravity(android.view.Gravity.CENTER);
        heading.setText(title);
        heading.setTextSize(17f);
        heading.setTextColor(0xFFF2F4F7);
        heading.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        root.addView(heading);

        android.widget.ScrollView scroll = new android.widget.ScrollView(ctx);
        TextView body = new TextView(ctx);
        String shown = ctx.getString(R.string.analyzer_diagnostics).equals(title)
                ? message.replace(" • ", "  \n") : message;
        body.setText(shown);
        body.setTextSize(13f);
        body.setTextColor(0xFFC7CDD6);
        body.setLineSpacing(0f, 1.35f);
        body.setMinHeight(Math.round(56 * density));
        body.setPadding(Math.round(4 * density),
                Math.round(12 * density), Math.round(4 * density), 0);
        scroll.addView(body);
        android.widget.LinearLayout.LayoutParams scrollLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        1f);
        scrollLp.topMargin = Math.round(10 * density);
        root.addView(scroll, scrollLp);

        TextView close = makeFxChip(ctx, getString(R.string.close), density);
        close.setOnClickListener(v -> dialog.dismiss());
        android.widget.LinearLayout.LayoutParams closeLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        closeLp.topMargin = Math.round(8 * density);
        closeLp.gravity = android.view.Gravity.END;
        root.addView(close, closeLp);

        dialog.setOnDismissListener(d -> {
            if (activeModalDialog == dialog) {
                activeModalDialog = null;
                if (!dismissingModalForDestroy && viewAlive.get()) {
                    analysisModalOpen = false;
                    analysisModalTitle = null;
                    analysisModalMessage = null;
                }
            }
        });
        dialog.setContentView(root);
        OptionsSheet.setAnchorView(getView());
        OptionsSheet.styleAsWideCentered(dialog);
        if (activeModalDialog != null) {
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
        }
        fxInspectorSlotIdx = -1;
        fxCatalogOpen = false;
        fxCatalogCategoryIdx = 0;
        recordingSettingsOpen = false;
        analyzerMenuOpen = false;
        fxPresetMenuOpen = false;
        stopModalOpen = false;
        trimChoiceOpen = false;
        saveChoiceOpen = false;
        fxDeleteAllOpen = false;
        analysisModalOpen = true;
        analysisModalTitle = title;
        analysisModalMessage = message;
        activeModalDialog = dialog;
        dialog.show();
    }

    private void showFxPresetsMenu() {
        if (!isAdded()) return;
        DspChain.Preset[] presets = {
                DspChain.Preset.VOICE_POLISH,
                DspChain.Preset.PODCAST_BROADCAST,
                DspChain.Preset.NOISY_ROOM,
                DspChain.Preset.WARM_VOCAL,
                DspChain.Preset.CRISP_CLARITY,
                DspChain.Preset.CLEAR_ALL
        };
        List<OptionsSheet.Item> items = new ArrayList<>();
        for (DspChain.Preset p : presets) {
            final DspChain.Preset pick = p;
            boolean checked = p.id.equals(dspConfig.activePresetId);
            items.add(new OptionsSheet.Item(fxPresetIcon(p),
                    p.localizedTitle(requireContext()), false, checked, () -> {
                if (!isAdded() || dspConfig == null) return;
                if (dspSubRangeBaked) lastEditWasSubRangeBake = true;
                dspBakedToRaw = false;
                dspSubRangeBaked = false;
                dspConfig.applyPreset(pick);
                dspConfig.save(requireContext());
                if (livePreviewDsp != null) {
                    livePreviewDsp.updateConfig(dspConfig);
                }
                refreshFxPreviewPeaks();
                beginPanelTransition(fxListContainer, 380L);
                rebuildFxRackList();
                paintFxPanelControls();
                paintEditorStrip();
                if (fxPresetDropdown != null) {
                    PressAnim.nudge(fxPresetDropdown, 1.04f);
                }
            }));
        }
        if (activeModalDialog != null) {
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
        }
        fxInspectorSlotIdx = -1;
        fxCatalogOpen = false;
        fxCatalogCategoryIdx = 0;
        recordingSettingsOpen = false;
        analysisModalOpen = false;
        analyzerMenuOpen = false;
        stopModalOpen = false;
        trimChoiceOpen = false;
        saveChoiceOpen = false;
        fxDeleteAllOpen = false;
        fxPresetMenuOpen = true;
        OptionsSheet.setAnchorView(getView());
        android.app.Dialog dialog = OptionsSheet.showOptions(requireContext(),
                getString(R.string.fx_presets_title),
                getString(R.string.fx_presets_sub),
                items);
        activeModalDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeModalDialog == d) activeModalDialog = null;
            if (!dismissingModalForDestroy && viewAlive.get()) fxPresetMenuOpen = false;
        });
    }

    /** Searchable menu of available effects opened by "+ Add Effect". */
    private void showAddEffectSearchDialog() {
        showAddEffectSearchDialog(null, 0);
    }

    private void showAddEffectSearchDialog(@Nullable String initialQuery) {
        showAddEffectSearchDialog(initialQuery, 0);
    }

    private void showAddEffectSearchDialog(@Nullable String initialQuery, int initialCategoryIdx) {
        if (!isAdded()) return;
        Context ctx = requireContext();
        android.app.Dialog d = new android.app.Dialog(ctx, R.style.TakeOneCenterDialog);
        d.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);

        float density = getResources().getDisplayMetrics().density;
        android.util.DisplayMetrics dm = getResources().getDisplayMetrics();
        boolean compactH = (dm.heightPixels / density) < 560f;
        int pad = Math.round((compactH ? 14 : 18) * density);
        android.widget.ScrollView dialogScroll = new android.widget.ScrollView(ctx);
        dialogScroll.setFillViewport(true);
        dialogScroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
        dialogScroll.setBackgroundResource(R.drawable.bg_modal);
        android.widget.LinearLayout root = new android.widget.LinearLayout(ctx);
        root.setOrientation(android.widget.LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        TextView title = new TextView(ctx);
        title.setText(getString(R.string.fx_add_effect));
        title.setTextSize(17f);
        title.setTextColor(0xFFF2F4F7);
        title.setGravity(android.view.Gravity.CENTER);
        title.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        root.addView(title);

        android.widget.EditText searchBox = new android.widget.EditText(ctx);
        searchBox.setHint(getString(R.string.fx_search_effects_hint));
        searchBox.setHintTextColor(0xFF949EB3);
        searchBox.setTextColor(0xFFF2F4F7);
        searchBox.setTextSize(13.5f);
        searchBox.setSingleLine(true);
        searchBox.setBackgroundResource(R.drawable.bg_search);
        int sPad = Math.round(10 * density);
        searchBox.setPadding(sPad, sPad, sPad, sPad);
        int minSearchH = Math.round(48 * density);
        searchBox.setMinHeight(minSearchH);
        searchBox.setMinimumHeight(minSearchH);
        android.widget.LinearLayout.LayoutParams sLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        sLp.topMargin = Math.round(10 * density);
        root.addView(searchBox, sLp);

        android.widget.ScrollView listScroll = new android.widget.ScrollView(ctx);
        listScroll.setVerticalScrollBarEnabled(false);
        listScroll.setClipToPadding(false);
        listScroll.setOnTouchListener((v, event) -> {
            if (v.getParent() != null) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    v.getParent().requestDisallowInterceptTouchEvent(false);
                } else if (v.canScrollVertically(-1) || v.canScrollVertically(1)) {
                    v.getParent().requestDisallowInterceptTouchEvent(true);
                }
            }
            return false;
        });
        android.widget.LinearLayout listCol = new android.widget.LinearLayout(ctx);
        listCol.setOrientation(android.widget.LinearLayout.VERTICAL);
        listCol.setPadding(0, Math.round(6 * density), 0, Math.round(12 * density));
        listScroll.addView(listCol);
        android.widget.FrameLayout listWrap =
                wrapScrollWithModalFades(ctx, listScroll, density);
        final int minListH = Math.round(120 * density);
        final int maxListH = Math.max(minListH, Math.min(Math.round((compactH ? 260 : 400) * density),
                Math.round(dm.heightPixels * (compactH ? 0.44f : 0.50f))));
        android.widget.FrameLayout listContainer = new android.widget.FrameLayout(ctx) {
            @Override
            protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
                int mode = MeasureSpec.getMode(heightMeasureSpec);
                int size = MeasureSpec.getSize(heightMeasureSpec);
                if (mode == MeasureSpec.UNSPECIFIED) {
                    heightMeasureSpec = MeasureSpec.makeMeasureSpec(maxListH, MeasureSpec.AT_MOST);
                } else if (size > maxListH) {
                    heightMeasureSpec = MeasureSpec.makeMeasureSpec(maxListH, mode);
                }
                super.onMeasure(widthMeasureSpec, heightMeasureSpec);
                if (getMeasuredHeight() < minListH) {
                    super.onMeasure(widthMeasureSpec,
                            MeasureSpec.makeMeasureSpec(minListH, MeasureSpec.EXACTLY));
                }
            }
        };
        listContainer.setMinimumHeight(minListH);
        listContainer.addView(listWrap, new android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        android.widget.LinearLayout.LayoutParams scLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        scLp.topMargin = Math.round((compactH ? 6 : 10) * density);
        root.addView(listContainer, scLp);

        // Category filter chips: the catalog now spans eight families, so a
        // search box alone is not enough to find an effect quickly.
        final FxCategory[] categories = {
                null, FxCategory.EQUALIZER, FxCategory.DYNAMICS,
                FxCategory.RESTORATION, FxCategory.SPATIAL, FxCategory.TIME,
                FxCategory.CREATIVE, FxCategory.TOOLS, FxCategory.ANALYZER};
        final String[] categoryLabels = {
                getString(R.string.fx_cat_all),
                getString(R.string.fx_cat_eq_filters),
                getString(R.string.fx_cat_dynamics),
                getString(R.string.fx_cat_restoration),
                getString(R.string.fx_cat_spatial),
                getString(R.string.fx_cat_pitch_time),
                getString(R.string.fx_cat_creative),
                getString(R.string.fx_cat_tools),
                getString(R.string.fx_cat_analyzers)};
        final int startCat = (initialCategoryIdx >= 0 && initialCategoryIdx < categories.length)
                ? initialCategoryIdx : 0;
        final FxCategory[] selected = {categories[startCat]};
        final android.widget.HorizontalScrollView chipScroll =
                new android.widget.HorizontalScrollView(ctx);
        chipScroll.setHorizontalScrollBarEnabled(false);
        chipScroll.setHorizontalFadingEdgeEnabled(true);
        chipScroll.setFadingEdgeLength(Math.round(18 * density));
        android.widget.LinearLayout chipRow =
                new android.widget.LinearLayout(ctx);
        chipRow.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        chipScroll.addView(chipRow);
        android.widget.LinearLayout.LayoutParams chipLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        chipLp.topMargin = Math.round(8 * density);
        root.addView(chipScroll, chipLp);
        final android.widget.TextView[] chipViews =
                new android.widget.TextView[categories.length];

        Runnable populateList = () -> {
            String q = searchBox.getText().toString().trim().toLowerCase(Locale.getDefault());
            FxCategory filter = selected[0];
            listCol.removeAllViews();
            // The catalog is listed alphabetically so a long effect list stays
            // navigable.
            java.util.List<DspChain.EffectType> catalog =
                    new java.util.ArrayList<>(java.util.Arrays.asList(
                            DspChain.EffectType.values()));
            final Collator collator = Collator.getInstance(Locale.getDefault());
            collator.setStrength(Collator.PRIMARY);
            java.util.Collections.sort(catalog,
                    new java.util.Comparator<DspChain.EffectType>() {
                        @Override
                        public int compare(DspChain.EffectType a,
                                           DspChain.EffectType b) {
                            return collator.compare(a.localizedTitle(ctx), b.localizedTitle(ctx));
                        }
                    });
            for (DspChain.EffectType t : catalog) {
                if (filter != null
                        && DspChain.categoryOf(t) != filter) {
                    continue;
                }
                if (!q.isEmpty()
                        && !t.localizedTitle(ctx).toLowerCase(Locale.getDefault()).contains(q)
                        && !t.localizedDescription(ctx).toLowerCase(Locale.getDefault()).contains(q)) {
                    continue;
                }
                android.widget.LinearLayout row = new android.widget.LinearLayout(ctx);
                row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
                row.setGravity(android.view.Gravity.CENTER_VERTICAL);
                int rowAccent = fxAccentColor(t);
                row.setFocusable(true);
                row.setBackground(fxCardBackground(true, rowAccent, density));
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    row.setForeground(ContextCompat.getDrawable(ctx, R.drawable.ripple_rounded_14));
                }
                row.setMinimumHeight(Math.round(48 * density));
                row.setPadding(sPad, Math.round(9 * density), sPad, Math.round(9 * density));
                OptionsSheet.applyButtonRole(row);
                android.widget.LinearLayout.LayoutParams rLp =
                        new android.widget.LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT);
                rLp.topMargin = Math.round(6 * density);

                View rowRail = new View(ctx);
                rowRail.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
                rowRail.setBackground(fxAccentRailDrawable(true, rowAccent, density));
                android.widget.LinearLayout.LayoutParams railLp =
                        new android.widget.LinearLayout.LayoutParams(
                                Math.max(2, Math.round(3 * density)),
                                Math.round(24 * density));
                railLp.setMarginEnd(Math.round(10 * density));
                row.addView(rowRail, railLp);

                android.widget.LinearLayout textCol = new android.widget.LinearLayout(ctx);
                textCol.setOrientation(android.widget.LinearLayout.VERTICAL);
                TextView rTitle = new TextView(ctx);
                rTitle.setText(t.localizedTitle(ctx));
                rTitle.setTextSize(13.5f);
                rTitle.setTextColor(0xFFF4F6FA);
                rTitle.setTypeface(android.graphics.Typeface.create(
                        "sans-serif-medium", android.graphics.Typeface.NORMAL));

                TextView rSub = new TextView(ctx);
                rSub.setText(t.localizedDescription(ctx));
                rSub.setTextSize(11f);
                rSub.setTextColor(0xFF98A2B3);

                textCol.addView(rTitle);
                textCol.addView(rSub);
                row.addView(textCol, new android.widget.LinearLayout.LayoutParams(
                        0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
                PressAnim.applySoft(row, 0.97f);
                row.setOnClickListener(v -> {
                    if (!isAdded() || dspConfig == null) return;
                    if (dspSubRangeBaked) lastEditWasSubRangeBake = true;
                    dspBakedToRaw = false;
                    dspSubRangeBaked = false;
                    dspConfig.addOrFocusSlot(t);
                    dspConfig.save(ctx);
                    if (livePreviewDsp != null) {
                        livePreviewDsp.updateConfig(dspConfig);
                    }
                    refreshFxPreviewPeaks();
                    beginPanelTransition(fxListContainer, 380L);
                    rebuildFxRackList();
                    paintFxPanelControls();
                    paintEditorStrip();
                    d.dismiss();
                });
                listCol.addView(row, rLp);
            }
            Object tag = listWrap.getTag();
            if (tag instanceof View[]) {
                View[] fades = (View[]) tag;
                if (fades.length == 2) {
                    listScroll.post(() -> syncScrollFades(listScroll, fades[0], fades[1]));
                }
            }
        };

        final int[] activeCategoryIdx = {startCat};
        for (int i = 0; i < categories.length; i++) {
            final int index = i;
            TextView chip = makeFxChip(ctx, categoryLabels[i], density);
            chip.setBackgroundResource(R.drawable.bg_pill_option);
            androidx.core.view.ViewCompat.setAccessibilityDelegate(
                    chip, CHECKABLE_BUTTON_DELEGATE);
            chip.setSelected(i == startCat);
            PressAnim.attachRipple(chip, R.drawable.ripple_rounded_16);
            chipViews[i] = chip;
            android.widget.LinearLayout.LayoutParams clp =
                    new android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.setMarginEnd(Math.round(5 * density));
            chipRow.addView(chip, clp);
            chip.setOnClickListener(v -> {
                int prev = activeCategoryIdx[0];
                if (prev == index) return;
                activeCategoryIdx[0] = index;
                fxCatalogCategoryIdx = index;
                selected[0] = categories[index];
                TextView oldChip = chipViews[prev];
                TextView newChip = chipViews[index];
                oldChip.setSelected(false);
                newChip.setSelected(true);
                PressAnim.crossfadeBackground(oldChip,
                        ContextCompat.getDrawable(ctx, R.drawable.bg_pill_option_selected),
                        ContextCompat.getDrawable(ctx, R.drawable.bg_pill_option), 180);
                PressAnim.animateTextColor(oldChip, 0xFF9AA3AF, 180L);
                PressAnim.crossfadeBackground(newChip,
                        ContextCompat.getDrawable(ctx, R.drawable.bg_pill_option),
                        ContextCompat.getDrawable(ctx, R.drawable.bg_pill_option_selected), 180);
                PressAnim.animateTextColor(newChip, 0xFFFFFFFF, 180L);
                beginPanelTransition(listCol, 180L);
                populateList.run();
            });
        }
        // Highlight the initial category chip ("All" by default, or restored category).
        chipViews[startCat].setSelected(true);
        chipViews[startCat].setTextColor(0xFFFFFFFF);
        chipViews[startCat].setBackgroundResource(R.drawable.bg_pill_option_selected);
        if (initialQuery != null && !initialQuery.isEmpty()) {
            searchBox.setText(initialQuery);
            try {
                searchBox.setSelection(initialQuery.length());
            } catch (Exception ignored) {}
        }
        populateList.run();

        searchBox.addTextChangedListener(new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {
                fxCatalogQuery = s != null ? s.toString() : "";
                populateList.run();
            }
            @Override public void afterTextChanged(android.text.Editable s) {}
        });

        TextView cancelBtn = new TextView(ctx);
        cancelBtn.setText(R.string.cancel);
        cancelBtn.setGravity(android.view.Gravity.CENTER);
        cancelBtn.setMinHeight(Math.round(48 * density));
        cancelBtn.setMinimumHeight(Math.round(48 * density));
        cancelBtn.setTextColor(0xFF9AA3AF);
        cancelBtn.setTextSize(13.5f);
        cancelBtn.setBackgroundResource(R.drawable.bg_btn_ghost);
        cancelBtn.setPadding(sPad, sPad, sPad, sPad);
        OptionsSheet.applyButtonRole(cancelBtn);
        cancelBtn.setFocusable(true);
        PressAnim.applyWithRipple(cancelBtn, R.drawable.ripple_rounded_16);
        cancelBtn.setOnClickListener(v -> d.dismiss());
        android.widget.LinearLayout.LayoutParams cancelLp =
                new android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
        cancelLp.topMargin = Math.round(10 * density);
        root.addView(cancelBtn, cancelLp);

        d.setOnDismissListener(dlg -> {
            if (activeFxCatalogSearchInput == searchBox) {
                activeFxCatalogSearchInput = null;
            }
            if (activeModalDialog == d) {
                activeModalDialog = null;
                if (!dismissingModalForDestroy && viewAlive.get()) {
                    fxCatalogOpen = false;
                    fxCatalogQuery = null;
                    fxCatalogCategoryIdx = 0;
                }
            }
        });
        dialogScroll.addView(root, new android.widget.ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        d.setContentView(dialogScroll);
        OptionsSheet.setAnchorView(getView());
        OptionsSheet.styleAsWideCentered(d);
        android.view.Window w = d.getWindow();
        if (w != null) {
            w.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        if (activeModalDialog != null) {
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
        }
        fxInspectorSlotIdx = -1;
        analysisModalOpen = false;
        recordingSettingsOpen = false;
        analyzerMenuOpen = false;
        fxPresetMenuOpen = false;
        stopModalOpen = false;
        trimChoiceOpen = false;
        saveChoiceOpen = false;
        fxDeleteAllOpen = false;
        fxCatalogOpen = true;
        fxCatalogQuery = initialQuery != null ? initialQuery : "";
        fxCatalogCategoryIdx = startCat;
        activeFxCatalogSearchInput = searchBox;
        activeModalDialog = d;
        d.show();
    }


    /**
     * Applies enabled effects from the FX rack to the selected audio region
     * when a selection is active, or to the entire take when no region is
     * selected. Works identically on both the normal recording and the
     * Select & Replace sub-editor recording.
     */
    private boolean commitDspFx(final boolean closePanelOnSuccess) {
        if (isStudioRawBusy()) return false;
        if (!ensurePausedForEditing()) return false;
        if (replaceModeArmed) {
            Toast.makeText(requireContext(),
                    R.string.fx_err_disable_replace_apply,
                    Toast.LENGTH_SHORT).show();
            return false;
        }
        stopStudioPreview();
        if (dspConfig == null) return false;
        dspConfig.syncLegacyFieldsFromSlots();
        if (!dspConfig.isActive()) {
            Toast.makeText(requireContext(),
                    R.string.fx_err_enable_one_effect,
                    Toast.LENGTH_SHORT).show();
            return false;
        }
        if (waveform == null) return false;
        final boolean hadSel = fxPanelOpen
                ? fxApplyTargetHasSelection
                : waveform.hasSelection();
        final File raw = engine.rawFile;
        if (raw == null || !raw.exists()) return false;
        if (!hadSel && dspBakedToRaw && !dspSubRangeBaked) {
            Toast.makeText(requireContext(),
                    R.string.fx_err_already_applied,
                    Toast.LENGTH_SHORT).show();
            return false;
        }
        final EditEngine.UndoJournal uj = activeUndoJournal();
        final boolean needRollbackSubBake = !hadSel
                && (dspSubRangeBaked || lastEditWasSubRangeBake)
                && uj != null && uj.canUndo();

        final float selStartFrac = hadSel
                ? (fxPanelOpen ? fxApplyTargetStart : waveform.selectionStartFraction())
                : 0f;
        final float selEndFrac = hadSel
                ? (fxPanelOpen ? fxApplyTargetEnd : waveform.selectionEndFraction())
                : 1f;
        if (hadSel && selEndFrac <= selStartFrac) {
            Toast.makeText(requireContext(),
                    R.string.fx_err_select_valid_region,
                    Toast.LENGTH_SHORT).show();
            return false;
        }

        // Always route FX commits through the async worker path so WAV header
        // read, DSP pass, undo snapshot, WAV write, and peak reload never block
        // the main thread.

        applyingFx = true;
        cancelActiveFxPreview();
        waveform.clearFxRegionPeaks();
        waveform.recordUndoPeaks();

        final android.app.Dialog progress = showStudioProgress(
                getString(R.string.studio_applying_effects_title),
                getString(R.string.studio_processing_audio_pct, 0), false);
        final android.widget.ProgressBar bar = progress != null ? progress.findViewById(R.id.progressBar) : null;
        final TextView msg = progress != null ? progress.findViewById(R.id.progressMessage) : null;
        final int[] lastPct = {-1};
        final EditEngine.Progress progressCb = pct -> {
            if (pct == lastPct[0]) return;
            lastPct[0] = pct;
            handler.post(() -> {
                try {
                    if (bar != null) bar.setProgress(pct);
                    if (msg != null && isAdded()) {
                        msg.setText(getString(R.string.studio_processing_audio_pct, pct));
                    }
                } catch (Exception ignored) {}
            });
        };

        final Context appCtx = requireContext().getApplicationContext();
        boolean submitted = executeStudioIo(() -> {
            boolean rolledBackSub = false;
            boolean ok = false;
            boolean snapshotRecorded = true;
            boolean ujPushedByCommit = false;
            boolean rawMutated = false;
            boolean usedOffline = false;
            long finalRegionEnd = 0L;
            float[] fullOfflinePeaks = null;
            String errMsg = null;
            try {
                FormatConverter.WavInfo preInfo = FormatConverter.readFloatWav(raw);
                long preTotalFrames = preInfo.dataBytes / 4 / Math.max(1, preInfo.channels);
                DspChain chain = new DspChain(preInfo.channels, dspConfig);
                if (!chain.isActive()) {
                    errMsg = appCtx.getString(R.string.fx_err_adjust_param_first);
                } else if (preTotalFrames <= 0) {
                    errMsg = appCtx.getString(R.string.err_fx_failed);
                } else {
                    long estStart = hadSel ? Math.round(selStartFrac * preTotalFrames) : 0L;
                    long estEnd = hadSel ? Math.round(selEndFrac * preTotalFrames) : preTotalFrames;
                    finalRegionEnd = estEnd;
                    if (hadSel && estEnd <= estStart) {
                        errMsg = appCtx.getString(R.string.fx_err_select_valid_region);
                    } else {
                        DspChain inPlaceChain = chain.hasInPlaceProcessors()
                                ? new DspChain(preInfo.channels, dspConfig) : null;
                        if (inPlaceChain != null) inPlaceChain.clearOfflineProcessors();

                        if (needRollbackSubBake && uj.undo(raw)) {
                            rolledBackSub = true;
                        }
                        FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
                        long totalFrames = info.dataBytes / 4 / Math.max(1, info.channels);
                        long start = hadSel ? Math.round(selStartFrac * totalFrames) : 0L;
                        long end = hadSel ? Math.round(selEndFrac * totalFrames) : totalFrames;
                        finalRegionEnd = end;
                        java.util.List<AudioProcessor> offline = chain.offlineProcessors();
                        if (!offline.isEmpty()) {
                            usedOffline = true;
                            int inPlaceTail = inPlaceChain != null
                                    ? Math.max(0, inPlaceChain.getTailFrames()) : 0;
                            if (uj != null) {
                                int xfade = Dsp.crossfadeFrameCount(info.sampleRate > 0 ? info.sampleRate : engine.sessionSampleRate);
                                long snapStart = Math.max(0L, start - xfade);
                                long snapEnd = Math.min(totalFrames,
                                        end + xfade + inPlaceTail);
                                boolean recorded = uj.recordRangeSnapshot(raw,
                                        info.dataStart + snapStart * info.channels * 4L,
                                        Math.max(0L, (snapEnd - snapStart) * info.channels * 4L));
                                if (!recorded) {
                                    snapshotRecorded = false;
                                    errMsg = appCtx.getString(R.string.fx_err_record_undo_failed);
                                } else {
                                    ujPushedByCommit = true;
                                }
                            }
                            if (errMsg == null) {
                                long regionEnd = end;
                                int stepIdx = 0;
                                int totalSteps = offline.size() + (inPlaceChain != null ? 1 : 0);
                                for (AudioProcessor proc : offline) {
                                    FormatConverter.WavInfo curInfo = FormatConverter.readFloatWav(raw);
                                    long curTotalBefore = curInfo.dataBytes / 4 / Math.max(1, curInfo.channels);
                                    long newTotal = EditEngine.applyLengthChangingEffectToRange(
                                            raw, start, regionEnd, proc, null);
                                    if (newTotal < 0) {
                                        if (uj != null && ujPushedByCommit) {
                                            if (rawMutated) {
                                                uj.undo(raw);
                                                uj.clearRedo();
                                            } else {
                                                uj.discardTopUndo();
                                            }
                                            ujPushedByCommit = false;
                                        }
                                        snapshotRecorded = false;
                                        errMsg = appCtx.getString(R.string.fx_err_apply_here_failed);
                                        break;
                                    }
                                    rawMutated = true;
                                    regionEnd = Math.max(start, Math.min(newTotal, newTotal - (curTotalBefore - regionEnd)));
                                    stepIdx++;
                                    progressCb.onProgress(Math.min(90, stepIdx * 85 / Math.max(1, totalSteps)));
                                }
                                if (errMsg == null) {
                                    if (inPlaceChain != null) {
                                        EditEngine.applyDspToRangeWithProgress(
                                                raw, start, regionEnd, inPlaceChain,
                                                p -> progressCb.onProgress(50 + p / 2));
                                        rawMutated = true;
                                    }
                                    finalRegionEnd = regionEnd;
                                    fullOfflinePeaks = WaveformView.computeFullPeaksForWav(raw);
                                    ok = true;
                                }
                            }
                        } else {
                            if (uj != null) {
                                long frameBytes = info.channels * 4L;
                                int tailFrames = Math.max(0, chain.getTailFrames());
                                long maxTouchedEndFrame = Math.min(totalFrames, end + tailFrames);
                                snapshotRecorded = uj.recordRangeSnapshot(
                                        raw,
                                        info.dataStart + start * frameBytes,
                                        Math.max(0L, (maxTouchedEndFrame - start) * frameBytes));
                                if (!snapshotRecorded) {
                                    ujPushedByCommit = false;
                                    errMsg = appCtx.getString(R.string.fx_err_record_undo_failed);
                                } else {
                                    ujPushedByCommit = true;
                                }
                            }
                            if (errMsg == null) {
                                progressCb.onProgress(10);
                                EditEngine.applyDspToRangeWithProgress(
                                        raw, start, end, chain,
                                        p -> progressCb.onProgress(10 + (p * 90) / 100));
                                rawMutated = true;
                                ok = true;
                            }
                        }
                        if (ok) {
                            engine.abortStreaming();
                        }
                    }
                }
            } catch (Throwable t) {
                errMsg = appCtx.getString(R.string.err_fx_failed);
                ok = false;
                if (uj != null && ujPushedByCommit) {
                    try {
                        if (rawMutated) {
                            uj.undo(raw);
                            uj.clearRedo();
                        } else {
                            uj.discardTopUndo();
                        }
                    } catch (Throwable ignored) {}
                    snapshotRecorded = false;
                }
            }

            long newPayloadBytes = -1L;
            if (ok || rolledBackSub) {
                newPayloadBytes = RecordingEngine.payloadBytesOf(raw);
            }

            final boolean fRolledBackSub = rolledBackSub;
            final boolean fOk = ok;
            final boolean fSnapshotRecorded = snapshotRecorded;
            final boolean fUsedOffline = usedOffline;
            final long fRegionEnd = finalRegionEnd;
            final long fNewPayloadBytes = newPayloadBytes;
            final float[] fFullOfflinePeaks = fullOfflinePeaks;
            final String fErrMsg = errMsg;

            completionHandler.post(() -> {
                applyingFx = false;
                if (progress != null) {
                    try { progress.dismiss(); } catch (Exception ignored) {}
                    if (activeProgressDialog == progress) activeProgressDialog = null;
                }
                if (fNewPayloadBytes >= 0 && (fOk || fRolledBackSub)) {
                    engine.dataBytes = fNewPayloadBytes;
                    if (fOk && fUsedOffline) {
                        long newTotalFrames = engine.totalFrames();
                        long nextCursor = Math.min(newTotalFrames, Math.max(0L, fRegionEnd));
                        engine.seekCursorFrame(nextCursor);
                    } else {
                        engine.seekCursorFrame(engine.cursorFrames());
                    }
                }
                if (!isAdded() || getView() == null) return;
                if (fRolledBackSub && waveform != null) {
                    // Discard the pre-apply snapshot of the rolled-back sub-range
                    // state so the real pre-sub-bake peaks remain at the top.
                    waveform.discardTopUndoPeaks();
                }
                if (!fOk) {
                    if (fRolledBackSub) {
                        lastEditWasSubRangeBake = false;
                        dspSubRangeBaked = false;
                        if (fNewPayloadBytes >= 0) {
                            engine.dataBytes = fNewPayloadBytes;
                        }
                        if (waveform != null) {
                            waveform.popUndoPeaks();
                        }
                        syncFxBakeRequired();
                    } else if (waveform != null) {
                        waveform.discardTopUndoPeaks();
                    }
                    Toast.makeText(requireContext(),
                            fErrMsg != null ? fErrMsg : getString(R.string.err_fx_failed),
                            Toast.LENGTH_SHORT).show();
                    paint();
                    paintFxPanelControls();
                    return;
                }
                if (!fSnapshotRecorded && waveform != null) {
                    waveform.discardTopUndoPeaks();
                }
                if (fNewPayloadBytes >= 0) {
                    engine.dataBytes = fNewPayloadBytes;
                }
                lastEditWasSubRangeBake = false;
                if (fUsedOffline) {
                    long newTotalFrames = engine.totalFrames();
                    long nextCursor = Math.min(newTotalFrames, Math.max(0L, fRegionEnd));
                    engine.seekCursorFrame(nextCursor);
                    dspBakedToRaw = true;
                    dspSubRangeBaked = hadSel;
                    if (waveform != null) {
                        if (fFullOfflinePeaks != null && fFullOfflinePeaks.length > 0) {
                            waveform.applyFullPeaksImmediate(fFullOfflinePeaks, newTotalFrames);
                        } else {
                            waveform.loadFromFloatWavTwentyHz(raw, null);
                        }
                        waveform.syncFramesPerBar(newTotalFrames);
                        if (newTotalFrames > 0) {
                            waveform.setPlayheadFraction(nextCursor / (float) newTotalFrames);
                        }
                        waveform.clearSelection();
                    }
                    refreshZoomValue();
                    if (timerText != null) {
                        timerText.setText(formatTimer(engine.cursorMs()));
                    }
                } else {
                    dspBakedToRaw = true;
                    dspSubRangeBaked = hadSel;
                    if (waveform != null) {
                        waveform.reloadSelectionPeaksFromWav(raw,
                                hadSel ? selStartFrac : 0f,
                                hadSel ? selEndFrac : 1f);
                        waveform.clearSelection();
                    }
                }
                resetFxRackAfterApply(!closePanelOnSuccess);
                syncFxBakeRequired();
                OptionsSheet.showTopPopup(requireContext(),
                        getString(R.string.msg_effects_applied));
                if (closePanelOnSuccess) {
                    setFxPanelVisible(false);
                }
                paint();
                paintFxPanelControls();
            });
        });
        if (!submitted) {
            applyingFx = false;
            if (waveform != null) waveform.discardTopUndoPeaks();
            if (progress != null) {
                try { progress.dismiss(); } catch (Exception ignored) {}
            }
            return false;
        }
        return true;
    }

    /** Preserves the user's FX rack after a bake while marking the audio committed. */
    private void resetFxRackAfterApply(boolean refreshPreview) {
        if (dspConfig == null) return;
        try {
            dspConfig.save(requireContext());
        } catch (Exception ignored) {}
        if (livePreviewDsp != null) {
            livePreviewDsp.updateConfig(dspConfig);
        }
        if (refreshPreview) {
            refreshFxPreviewPeaks();
        }
        rebuildFxRackList();
    }

    private void paint() {
        if (getView() == null || !isAdded()) return;
        syncFxBakeRequired();
        // A capture paused outside the studio (call, notification, mic
        // disconnect) must park the prompter too — and a resume must
        // release it — even though no studio button was involved.
        if (lastPaintedState == RecordingEngine.State.RECORDING
                && engine.state != RecordingEngine.State.RECORDING) {
            setTelePaused(true);
        } else if (lastPaintedState == RecordingEngine.State.PAUSED
                && engine.state == RecordingEngine.State.RECORDING) {
            setTelePaused(false);
        }
        lastPaintedState = engine.state;
        lastPaintedInFlightStart = inFlightStart;
        lastPaintedName = String.valueOf(displayName());
        boolean hasSession = engine.hasSession();
        boolean rec = engine.isStartingOrRecording();
        boolean connecting = inFlightStart
                || (rec && engine.state != RecordingEngine.State.RECORDING);
        boolean paused = !rec && engine.state == RecordingEngine.State.PAUSED;

        String name = displayName();
        if (name != null) {
            statusText.setText(name);
            takeNameView.setText(name);
        } else {
            statusText.setText(R.string.studio_ready);
            takeNameView.setText(nextTakeName());
        }

        stateLabel.setText(connecting ? getString(R.string.studio_connecting)
                : !hasSession ? getString(R.string.studio_ready)
                : rec ? getString(R.string.studio_recording)
                : paused ? getString(R.string.studio_paused)
                : getString(R.string.studio_ready));
        statusText.setAlpha(1f);
        statusText.setTextColor(name != null
                ? ContextCompat.getColor(requireContext(), R.color.text_secondary)
                : 0xFF8E98AD);

        if (!hasSession) {
            hintText.setText(name != null
                    ? getString(R.string.studio_tap_to_start)
                    : getString(R.string.studio_hint));
        } else if (rec) {
            hintText.setText(R.string.studio_recording_hint);
        } else if (paused) {
            hintText.setText(R.string.studio_paused_hint);
        } else {
            hintText.setText(editSourceId != -1
                    ? getString(R.string.studio_tap_to_start)
                    : getString(R.string.studio_recovered));
        }

        // Unfinalised indicator: the pending marker means raw 32-bit float
        // bytes are streamed but the take is not finalised yet.
        boolean unfin = hasSession && isUnfinalised();
        setBadgeVisibleAnimated(draftBadge, unfin);

        String settingsSubText = getString(R.string.preset_format_arrow_fmt,
                preset.shortLabel, TakeSaver.labelFor(preset, saveFormat));
        formatBadge.setText(settingsSubText);
        formatBadge.setEnabled(!saving);
        formatBadge.setClickable(!saving);
        formatBadge.setAlpha(saving ? 0.35f : 1f);
        settingsName.setText(preset.titleRes);
        settingsSub.setText(settingsSubText);
        settingsRow.setContentDescription(getString(
                R.string.a11y_settings_row_desc,
                getString(preset.titleRes),
                settingsSubText));
        settingsRow.setEnabled(!saving);
        settingsRow.setClickable(!saving);
        float targetSettingsAlpha = saving ? 0.45f : 1f;
        if (Math.abs(settingsRow.getAlpha() - targetSettingsAlpha) > 0.01f) {
            settingsRow.animate().cancel();
            settingsRow.animate()
                    .alpha(targetSettingsAlpha)
                    .setDuration(180L)
                    .setInterpolator(STUDIO_EASE_OUT)
                    .start();
        }
        setTeleActive(telePanel.getVisibility() == View.VISIBLE);

        statusDot.setBackgroundResource(rec ? R.drawable.dot_live : R.drawable.bg_round_btn);
        if (rec) startDotPulse(); else stopDotPulse();
        statusDot.setAlpha(rec ? 1f : 0.35f);
        updateInputSourceChip();
        paintEditorStrip();

        syncStudioFabIcon();
    }

    private boolean isUnfinalised() {
        try {
            File raw = engine.rawFile;
            if (raw == null) return false;
            return new File(raw.getAbsolutePath() + ".pending").exists();
        } catch (Exception e) {
            return false;
        }
    }

    private void startDotPulse() {
        stopDotPulse();
        statusDot.setAlpha(1f);
        dotPulse = ObjectAnimator.ofFloat(statusDot, View.ALPHA, 1f, 0.25f);
        dotPulse.setDuration(700);
        dotPulse.setRepeatCount(ObjectAnimator.INFINITE);
        dotPulse.setRepeatMode(ObjectAnimator.REVERSE);
        dotPulse.start();
    }

    private void stopDotPulse() {
        if (dotPulse != null) {
            dotPulse.cancel();
            dotPulse = null;
        }
    }

    // ---- files ----

    private String nextTakeName() {
        // A take still converting is not in the repository yet, so counting
        // rows alone handed the next recording the same "Take N" as the one
        // already encoding. Count those and never reuse a live title.
        List<Take> existing = TakesRepository.all();
        List<ConversionJob> converting = ConversionJobs.active();
        int n = existing.size() + converting.size() + 1;
        while (true) {
            String candidate = isAdded()
                    ? getString(R.string.take_default_name, n)
                    : "Take " + n;
            boolean taken = false;
            for (Take t : existing) {
                if (candidate.equalsIgnoreCase(t.title)) { taken = true; break; }
            }
            if (!taken) {
                for (ConversionJob j : converting) {
                    if (candidate.equalsIgnoreCase(j.title)) { taken = true; break; }
                }
            }
            if (!taken) return candidate;
            n++;
        }
    }

    private static String prettyBase(File f) {
        return f.getName().replaceFirst("\\.[^.]+$", "").replace('_', ' ');
    }

    /** Centisecond timer (one more decimal place than before). */
    static String formatTimer(long ms) {
        return TimeFmt.formatTimer(ms);
    }

    private MainActivity activity() {
        return (MainActivity) requireActivity();
    }

    // ---- Phase 2: Hardware Mic Switching, Pro Gating, Clip Badge & Hot-Plug Banners ----

    private void setupPhase2InputUi() {
        Context ctx = getContext();
        if (ctx == null) return;
        Context appCtx = ctx.getApplicationContext();
        ProEntitlementManager proMgr = ProEntitlementManager.get(appCtx);
        lastKnownProEntitlement = proMgr.isPro();

        if (inputSourceBtn != null) {
            OptionsSheet.applyButtonRole(inputSourceBtn);
            int rippleRes = (inputSourceLabel == null)
                    ? R.drawable.ripple_circle
                    : R.drawable.ripple_pill_20;
            PressAnim.applySoftWithRipple(inputSourceBtn, 0.94f, rippleRes);
            inputSourceBtn.setOnClickListener(v -> openInputPickerSheet());
        }
        if (inputBannerDismiss != null) {
            OptionsSheet.applyButtonRole(inputBannerDismiss);
            PressAnim.applySoftWithRipple(inputBannerDismiss, 0.92f, R.drawable.ripple_circle);
            inputBannerDismiss.setOnClickListener(v -> hideInputStatusBanner());
        }
        if (inputBannerAction != null) {
            OptionsSheet.applyButtonRole(inputBannerAction);
            PressAnim.applySoftWithRipple(inputBannerAction, 0.95f, R.drawable.ripple_rounded_16);
        }

        studioProListener = new ProEntitlementManager.EntitlementListener() {
            @Override
            public void onEntitlementChanged(
                    @NonNull ProEntitlementManager.EntitlementSnapshot snapshot) {
                boolean nowPro = snapshot.isPro();
                boolean lapsed = lastKnownProEntitlement && !nowPro;
                boolean upgraded = !lastKnownProEntitlement && nowPro;
                lastKnownProEntitlement = nowPro;
                if (!isAdded() || getView() == null) return;
                if (lapsed) {
                    handleLapsedProInputFallback();
                } else if (upgraded) {
                    AudioInputCatalog.get(requireContext()).clearLapsedProFallback();
                }
                updateInputSourceChip();
                paint();
            }
        };
        proMgr.addListener(studioProListener);

        catalogListener = new AudioInputCatalog.Listener() {
            @Override
            public void onDevicesChanged(@NonNull List<AudioInputDevice> devices,
                                         @NonNull AudioInputDevice selected) {
                if (!isAdded() || getView() == null) return;
                updateInputSourceChip();
            }

            @Override
            public void onExternalDeviceConnected(@NonNull AudioInputDevice device) {
                if (!isAdded() || getView() == null) return;
                if (engine != null && (engine.isStartingOrRecording() || inFlightStart)) return;
                String name = device.displayName != null && !device.displayName.isEmpty()
                        ? device.displayName
                        : InputPickerSheet.categorySubtitle(requireContext(), device.category);
                showInputStatusBanner(
                        getString(R.string.input_hotplug_connected_fmt, android.text.BidiFormatter.getInstance().unicodeWrap(name)),
                        getString(R.string.input_hotplug_switch_cta),
                        () -> {
                            if (!isAdded()) return;
                            if (engine != null && (engine.isStartingOrRecording() || inFlightStart)) {
                                Toast.makeText(requireContext(), R.string.input_locked_while_recording, Toast.LENGTH_SHORT).show();
                                return;
                            }
                            hideInputStatusBanner();
                            if (!ProEntitlementManager.get(requireContext()).isPro()) {
                                if (activeModalDialog != null && activeModalDialog.isShowing()) {
                                    try { activeModalDialog.dismiss(); } catch (Throwable ignored) {}
                                }
                                activeModalDialog = ProUpgradeSheet.show(
                                        requireActivity(),
                                        getView(),
                                        () -> {
                                            if (activeModalDialog != null && !activeModalDialog.isShowing()) {
                                                activeModalDialog = null;
                                            }
                                        });
                                return;
                            }
                            Runnable doSwitch = () -> {
                                if (!isAdded()) return;
                                AudioInputCatalog catalog = AudioInputCatalog.get(requireContext());
                                AudioInputDevice matched = resolveRefreshedDevice(catalog, device);
                                if (matched != null) {
                                    catalog.selectDevice(matched);
                                }
                                updateInputSourceChip();
                                if (inputSourceBtn != null
                                        && PressAnim.areAnimatorsEnabled(requireContext())) {
                                    PressAnim.nudge(inputSourceBtn, 1.04f);
                                }
                            };
                            if (device.isBluetooth() && device.requiresBluetoothPermission) {
                                requestBluetoothPermissionForExplicitSelection(
                                        device.inputDeviceKey, doSwitch);
                            } else {
                                doSwitch.run();
                            }
                        });
            }

            @Override
            public void onActiveDeviceDisconnected(@NonNull AudioInputDevice device,
                                                   boolean seamlessSwitched,
                                                   long pausedAtMs) {
                if (!isAdded() || getView() == null) return;
                String name = device.displayName != null && !device.displayName.isEmpty()
                        ? device.displayName
                        : InputPickerSheet.categorySubtitle(requireContext(), device.category);
                if (seamlessSwitched) {
                    showInputStatusBanner(
                            getString(R.string.input_hotplug_switched_fmt, android.text.BidiFormatter.getInstance().unicodeWrap(name)), null, null);
                } else {
                    showInputStatusBanner(
                            getString(R.string.input_hotplug_paused_fmt,
                                    android.text.BidiFormatter.getInstance().unicodeWrap(name), formatTimer(Math.max(0L, pausedAtMs))),
                            null, null);
                }
                updateInputSourceChip();
                paint();
                syncStudioFabIcon();
            }

            @Override
            public void onMonitorKilled(boolean unsafeOutput) {
                if (!isAdded() || getView() == null) return;
                showInputStatusBanner(
                        getString(R.string.input_live_monitor_killed_banner), null, null);
            }
        };
        AudioInputCatalog.get(appCtx).addListener(catalogListener);
        if (engine != null) {
            engine.setRoutingFallbackListener((requestedName, actualName) -> {
                if (!isAdded() || getView() == null) return;
                String fallbackLabel = (actualName != null && !actualName.isEmpty())
                        ? actualName
                        : getString(R.string.input_default_name);
                showInputStatusBanner(
                        getString(R.string.input_requested_unavailable_fmt, android.text.BidiFormatter.getInstance().unicodeWrap(fallbackLabel)),
                        null, null);
                updateInputSourceChip();
            });
        }
        updateInputSourceChip();
    }

    private void handleLapsedProInputFallback() {
        if (!isAdded()) return;
        Context ctx = requireContext();
        AudioInputCatalog.get(ctx).applyLapsedProFallback();
        showInputStatusBanner(getString(R.string.input_lapsed_pro_banner), null, null);
        if (engine != null && engine.hasSession()
                && engine.dataBytes == 0 && !engine.isInSubSession()
                && !engine.isStartingOrRecording()) {
            if (studioIoBusy) {
                pendingEmptySessionSampleRate = RecordingEngine.DEFAULT_SAMPLE_RATE;
                pendingEmptySessionChannelSync = true;
                return;
            }
            final int defaultCh = preset != null ? preset.channels : 1;
            studioIoBusy = true;
            if (!executeStudioIo(() -> {
                try {
                    engine.updateEmptySessionSampleRate(RecordingEngine.DEFAULT_SAMPLE_RATE);
                    engine.updateEmptySessionChannels(defaultCh);
                } catch (Exception ignored) {}
                completionHandler.post(() -> {
                    releaseStudioIoAndDrain();
                    if (isAdded() && getView() != null) {
                        if (waveform != null && engine != null) {
                            waveform.setSampleRate(engine.sessionSampleRate);
                        }
                        updateInputSourceChip();
                        paint();
                        drainPendingEmptySessionSync();
                    }
                });
            })) {
                releaseStudioIoAndDrain();
            }
        }
    }

    private void syncEmptySessionChannelsIfNeeded() {
        if (!isAdded() || engine == null) return;
        if (!engine.hasSession() || engine.dataBytes > 0
                || engine.isInSubSession() || engine.isStartingOrRecording()) {
            pendingEmptySessionChannelSync = false;
            return;
        }
        if (studioIoBusy) {
            pendingEmptySessionChannelSync = true;
            return;
        }
        pendingEmptySessionChannelSync = false;
        Context ctx = requireContext();
        boolean isPro = ProEntitlementManager.get(ctx).isPro();
        AudioInputDevice.InputChannelMode mode =
                AudioInputCatalog.get(ctx).getEffectiveInputChannelMode(isPro);
        final int effectiveOutCh = (mode == AudioInputDevice.InputChannelMode.AUTO_STEREO)
                ? preset.channels : 1;
        studioIoBusy = true;
        if (!executeStudioIo(() -> {
            try {
                engine.updateEmptySessionChannels(effectiveOutCh);
            } catch (Exception ignored) {}
            completionHandler.post(() -> {
                releaseStudioIoAndDrain();
                if (isAdded() && getView() != null) {
                    paint();
                    drainPendingEmptySessionSync();
                }
            });
        })) {
            releaseStudioIoAndDrain();
        }
    }

    private void applyEmptySessionSampleRateIfNeeded(int sampleRate) {
        if (!isAdded() || engine == null) return;
        if (!engine.hasSession() || engine.dataBytes > 0
                || engine.isInSubSession() || engine.isStartingOrRecording()) {
            pendingEmptySessionSampleRate = 0;
            updateInputSourceChip();
            paint();
            return;
        }
        if (studioIoBusy) {
            pendingEmptySessionSampleRate = sampleRate;
            updateInputSourceChip();
            paint();
            return;
        }
        pendingEmptySessionSampleRate = 0;
        studioIoBusy = true;
        if (!executeStudioIo(() -> {
            try {
                engine.updateEmptySessionSampleRate(sampleRate);
            } catch (Exception ignored) {}
            completionHandler.post(() -> {
                releaseStudioIoAndDrain();
                if (isAdded() && getView() != null) {
                    if (waveform != null && engine != null) {
                        waveform.setSampleRate(engine.sessionSampleRate);
                    }
                    updateInputSourceChip();
                    paint();
                    drainPendingEmptySessionSync();
                }
            });
        })) {
            releaseStudioIoAndDrain();
        }
    }

    private void releaseStudioIoAndDrain() {
        studioIoBusy = false;
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            drainPendingEmptySessionSync();
        } else {
            completionHandler.post(this::drainPendingEmptySessionSync);
        }
    }

    private void drainPendingEmptySessionSync() {
        if (!isAdded() || studioIoBusy || engine == null) return;
        if (pendingEmptySessionSampleRate > 0) {
            int nextSr = pendingEmptySessionSampleRate;
            pendingEmptySessionSampleRate = 0;
            applyEmptySessionSampleRateIfNeeded(nextSr);
            return;
        }
        if (pendingEmptySessionChannelSync) {
            pendingEmptySessionChannelSync = false;
            syncEmptySessionChannelsIfNeeded();
        }
    }

    @Nullable
    private static String extractRoutedDeviceName(@Nullable android.media.AudioDeviceInfo routed) {
        if (routed == null) return null;
        try {
            CharSequence prod = routed.getProductName();
            if (prod != null) {
                String trimmed = prod.toString().trim();
                if (!trimmed.isEmpty()) return trimmed;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    @NonNull
    @android.annotation.SuppressLint("InlinedApi")
    private static String categoryTagForRoutedDevice(@NonNull Context ctx,
                                                     @Nullable android.media.AudioDeviceInfo routed,
                                                     @NonNull AudioInputDevice.Category fallbackCat) {
        if (routed != null) {
            try {
                return InputPickerSheet.categoryShortTag(
                        ctx, AudioInputCatalog.categoryForAndroidType(routed.getType()));
            } catch (Throwable ignored) {}
        }
        return InputPickerSheet.categoryShortTag(ctx, fallbackCat);
    }

    private void updateInputSourceChip() {
        if (!isAdded() || inputSourceBtn == null) return;
        Context ctx = requireContext();
        AudioInputCatalog catalog = AudioInputCatalog.get(ctx);
        AudioInputDevice selected = catalog.getSelectedDevice();
        boolean isPro = ProEntitlementManager.get(ctx).isPro();
        android.media.AudioDeviceInfo routed = engine != null
                ? engine.getActiveRoutedDevice() : null;
        AudioInputDevice.Category cat = routed != null
                ? AudioInputCatalog.categoryForAndroidType(routed.getType())
                : ((isPro && selected != null)
                        ? selected.category
                        : AudioInputDevice.Category.AUTO_DEFAULT);
        String routedName = extractRoutedDeviceName(routed);
        String label;
        if (routedName != null) {
            label = routedName;
        } else if (routed != null) {
            label = InputPickerSheet.categoryShortTag(ctx, cat);
        } else if (isPro && selected != null && !selected.isAutoDefault()
                && selected.displayName != null && !selected.displayName.isEmpty()) {
            label = selected.displayName;
        } else {
            label = getString(R.string.input_default_name);
        }
        int sr = (engine != null && engine.hasSession() && (engine.dataBytes > 0 || engine.isInSubSession()))
                ? engine.sessionSampleRate
                : (isPro ? catalog.getSelectedSampleRate() : RecordingEngine.DEFAULT_SAMPLE_RATE);
        String rateShort = InputPickerSheet.formatSampleRateShort(sr);
        android.text.BidiFormatter bidi = android.text.BidiFormatter.getInstance();

        if (inputSourceIcon != null) {
            inputSourceIcon.setImageResource(InputPickerSheet.iconForCategory(cat));
        }
        if (inputSourceLabel != null) {
            inputSourceLabel.setText(bidi.unicodeWrap(label));
        }
        if (inputSourceRate != null) {
            inputSourceRate.setText(InputPickerSheet.formatSampleRateLabel(ctx, sr));
        }

        boolean locked = engine != null && (engine.isStartingOrRecording() || inFlightStart);
        String desc = getString(R.string.a11y_input_source_desc, bidi.unicodeWrap(label), rateShort);
        inputSourceBtn.setContentDescription(desc);
        androidx.appcompat.widget.TooltipCompat.setTooltipText(inputSourceBtn, desc);
        ViewCompat.setStateDescription(inputSourceBtn,
                locked ? getString(R.string.a11y_input_locked_recording) : null);
        inputSourceBtn.setAlpha(locked ? 0.85f : 1.0f);
    }

    private void openInputPickerSheet() {
        if (!isAdded() || getActivity() == null) return;
        if (engine != null && (engine.isStartingOrRecording() || inFlightStart)) {
            Toast.makeText(requireContext(), R.string.input_locked_while_recording,
                    Toast.LENGTH_SHORT).show();
            return;
        }
        if (activeModalDialog != null) {
            try { activeModalDialog.dismiss(); } catch (Exception ignored) {}
            activeModalDialog = null;
        }
        final Context ctx = requireContext();
        final AudioInputCatalog catalog = AudioInputCatalog.get(ctx);
        InputPickerSheet.HostCallbacks callbacks = new InputPickerSheet.HostCallbacks() {
            @Override
            public boolean isCaptureActive() {
                return engine != null && (engine.isStartingOrRecording() || inFlightStart);
            }

            @NonNull
            @Override
            public InputPickerSheet.PickerState loadState() {
                InputPickerSheet.PickerState st = new InputPickerSheet.PickerState();
                List<AudioInputDevice> live = catalog.getDevices();
                List<InputPickerSheet.DeviceOption> opts = new ArrayList<>();
                for (AudioInputDevice d : live) {
                    opts.add(InputPickerSheet.DeviceOption.from(d));
                }
                st.devices = opts;
                boolean isPro = ProEntitlementManager.get(ctx).isPro();
                AudioInputDevice sel = catalog.getSelectedDeviceForCapture(isPro);
                android.media.AudioDeviceInfo routed = engine != null
                        ? engine.getActiveRoutedDevice() : null;
                String routedName = extractRoutedDeviceName(routed);
                st.hasLiveRoutedDevice = (routed != null);
                if (sel != null) {
                    st.selectedDeviceKey = sel.inputDeviceKey;
                    st.selectedCategory = sel.category;
                }
                if (routedName != null) {
                    st.activeRoutedName = routedName;
                    st.activeRoutedCategoryTag = categoryTagForRoutedDevice(
                            ctx, routed, st.selectedCategory);
                } else if (routed != null) {
                    String tag = categoryTagForRoutedDevice(ctx, routed, st.selectedCategory);
                    st.activeRoutedName = tag;
                    st.activeRoutedCategoryTag = tag;
                } else if (isPro && sel != null) {
                    st.activeRoutedName = sel.isAutoDefault()
                            ? getString(R.string.input_default_name)
                            : sel.displayName;
                    st.activeRoutedCategoryTag = InputPickerSheet.categoryShortTag(
                            ctx, sel.category);
                }
                boolean hasAudio = engine != null
                        && (engine.dataBytes > 0 || engine.isInSubSession());
                st.sessionLocked = hasAudio;
                st.sampleRate = hasAudio ? engine.sessionSampleRate : catalog.getEffectiveSessionSampleRate(isPro);
                st.channelMode = hasAudio
                        ? catalog.getInputChannelMode()
                        : catalog.getEffectiveInputChannelMode(isPro);
                st.gainDb = catalog.getInputGainDb();
                st.softClipGuard = catalog.isSoftClipGuardEnabled();
                st.micDirection = catalog.getMicDirection();
                st.micFieldDim = catalog.getMicFieldDimension();
                st.micDirectionSupported = catalog.isMicDirectionSupported();
                st.liveMonitorEnabled = catalog.isLiveMonitorEnabled();
                st.hasSafeMonitoringOutput = catalog.hasSafeMonitoringOutput();
                st.monitoringOutputIsUsb = catalog.isSafeMonitoringOutputUsb();
                st.seamlessFallbackEnabled = catalog.isSeamlessUnplugFallbackEnabled();
                return st;
            }

            @Override
            public void onSelectDevice(@NonNull InputPickerSheet.DeviceOption option) {
                if (option.sourceDevice != null) {
                    catalog.selectDevice(option.sourceDevice);
                }
                updateInputSourceChip();
                if (inputSourceBtn != null && isAdded()
                        && PressAnim.areAnimatorsEnabled(requireContext())) {
                    PressAnim.nudge(inputSourceBtn, 1.04f);
                }
            }

            @Override
            public void onSelectSampleRate(int sampleRate) {
                catalog.setSelectedSampleRate(sampleRate);
                applyEmptySessionSampleRateIfNeeded(sampleRate);
            }

            @Override
            public void onSelectChannelMode(@NonNull AudioInputDevice.InputChannelMode mode) {
                catalog.setInputChannelMode(mode);
                syncEmptySessionChannelsIfNeeded();
                updateInputSourceChip();
            }

            @Override
            public void onGainChanged(float gainDb) {
                catalog.setInputGainDb(gainDb);
            }

            @Override
            public void onSoftClipChanged(boolean enabled) {
                catalog.setSoftClipGuardEnabled(enabled);
            }

            @Override
            public void onMicDirectionChanged(int direction) {
                catalog.setMicDirection(direction);
            }

            @Override
            public void onMicFieldDimChanged(float dim) {
                catalog.setMicFieldDimension(dim, ProEntitlementManager.get(ctx).isPro());
            }

            @Override
            public void onLiveMonitorChanged(boolean enabled) {
                catalog.setLiveMonitorEnabled(enabled);
            }

            @Override
            public void onSeamlessFallbackChanged(boolean enabled) {
                catalog.setSeamlessUnplugFallbackEnabled(enabled);
            }

            @Override
            @android.annotation.SuppressLint("InlinedApi")
            public void onRequestBluetoothPermission(@NonNull InputPickerSheet.DeviceOption option) {
                if (!isAdded()) return;
                requestBluetoothPermissionForExplicitSelection(option.inputDeviceKey, () -> {
                    if (!isAdded()) return;
                    AudioInputCatalog refreshedCatalog = AudioInputCatalog.get(requireContext());
                    refreshedCatalog.refresh();
                    AudioInputDevice stale = option.sourceDevice != null
                            ? option.sourceDevice
                            : new AudioInputDevice(
                                    option.deviceId,
                                    option.androidDeviceType,
                                    "",
                                    option.inputDeviceKey,
                                    option.category,
                                    android.media.MediaRecorder.AudioSource.MIC,
                                    option.displayName,
                                    option.supportedSampleRates,
                                    option.supportedChannelCounts,
                                    option.supportsMicDirection,
                                    option.requiresBluetoothPermission);
                    AudioInputDevice matched = resolveRefreshedDevice(refreshedCatalog, stale);
                    if (matched != null) {
                        refreshedCatalog.selectDevice(matched);
                    }
                    updateInputSourceChip();
                    if (inputSourceBtn != null
                            && PressAnim.areAnimatorsEnabled(requireContext())) {
                        PressAnim.nudge(inputSourceBtn, 1.04f);
                    }
                });
            }

            @Override
            public void onDismissed() {
                if (!dismissingModalForDestroy && viewAlive.get()) {
                    inputPickerOpen = false;
                }
                if (activeModalDialog != null && !activeModalDialog.isShowing()) {
                    activeModalDialog = null;
                }
            }
        };

        android.app.Dialog dialog = InputPickerSheet.show(requireActivity(), getView(), callbacks);
        activeModalDialog = dialog;
        inputPickerOpen = (dialog != null);
    }

    @Nullable
    private AudioInputDevice resolveRefreshedDevice(@NonNull AudioInputCatalog catalog,
                                                    @NonNull AudioInputDevice stale) {
        List<AudioInputDevice> current = catalog.getDevices();
        if (stale.deviceId != 0 && stale.deviceId != AudioInputDevice.AUTO_DEVICE_ID) {
            for (AudioInputDevice d : current) {
                if (d.deviceId == stale.deviceId) {
                    return d;
                }
            }
        }
        AudioInputDevice categoryTypeFallback = null;
        for (AudioInputDevice d : current) {
            if (d.category == stale.category && d.androidDeviceType == stale.androidDeviceType) {
                if (!stale.isBluetooth() || !d.requiresBluetoothPermission) {
                    return d;
                }
                if (categoryTypeFallback == null) {
                    categoryTypeFallback = d;
                }
            }
        }
        if (stale.isBluetooth()) {
            for (AudioInputDevice d : current) {
                if (d.isBluetooth() && !d.requiresBluetoothPermission) {
                    return d;
                }
            }
        }
        return categoryTypeFallback;
    }

    private void updateClipBadge(boolean clipping) {
        if (clipBadge == null || !isAdded()) return;
        if (clipping) {
            if (clipBadgeHiding) {
                clipBadgeHiding = false;
                clipBadge.animate().withEndAction(null).cancel();
                clipBadge.setAlpha(1f);
                clipBadge.setScaleX(1f);
                clipBadge.setScaleY(1f);
            }
            long now = android.os.SystemClock.elapsedRealtime();
            boolean shouldAnnounce = (now - lastClipAnnounceElapsedMs) >= CLIP_ANNOUNCE_COOLDOWN_MS;
            if (clipBadge.getVisibility() != View.VISIBLE) {
                if (shouldAnnounce) {
                    lastClipAnnounceElapsedMs = now;
                    ViewCompat.setAccessibilityLiveRegion(
                            clipBadge, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE);
                } else {
                    ViewCompat.setAccessibilityLiveRegion(
                            clipBadge, ViewCompat.ACCESSIBILITY_LIVE_REGION_NONE);
                }
                if (PressAnim.areAnimatorsEnabled(requireContext())) {
                    PressAnim.reveal(clipBadge, 0.92f, 1f, 180L);
                } else {
                    clipBadge.setAlpha(1f);
                    clipBadge.setVisibility(View.VISIBLE);
                }
            }
        } else if (clipBadge.getVisibility() == View.VISIBLE && !clipBadgeHiding) {
            if (PressAnim.areAnimatorsEnabled(requireContext())) {
                clipBadgeHiding = true;
                clipBadge.animate().withEndAction(null).cancel();
                clipBadge.animate()
                        .alpha(0f)
                        .setDuration(220L)
                        .setInterpolator(PressAnim.SMOOTH_OUT)
                        .withEndAction(() -> {
                            if (!clipBadgeHiding) return;
                            clipBadgeHiding = false;
                            if (clipBadge != null) {
                                clipBadge.setVisibility(View.GONE);
                                clipBadge.setAlpha(1f);
                                clipBadge.setScaleX(1f);
                                clipBadge.setScaleY(1f);
                                ViewCompat.setAccessibilityLiveRegion(
                                        clipBadge, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE);
                            }
                        })
                        .start();
            } else {
                clipBadgeHiding = false;
                clipBadge.setVisibility(View.GONE);
                clipBadge.setScaleX(1f);
                clipBadge.setScaleY(1f);
                ViewCompat.setAccessibilityLiveRegion(
                        clipBadge, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE);
            }
        }
    }

    private void showInputStatusBanner(@NonNull String message,
                                       @Nullable String actionLabel,
                                       @Nullable Runnable onAction) {
        if (inputStatusBanner == null || inputBannerText == null || !isAdded()) return;
        inputBannerText.setText(message);
        if (inputBannerAction != null) {
            if (actionLabel != null && onAction != null) {
                inputBannerAction.setText(actionLabel);
                inputBannerAction.setVisibility(View.VISIBLE);
                inputBannerAction.setOnClickListener(v -> onAction.run());
            } else {
                inputBannerAction.setVisibility(View.GONE);
                inputBannerAction.setOnClickListener(null);
            }
        }
        ViewCompat.setAccessibilityLiveRegion(
                inputStatusBanner, ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE);
        bannerHiding = false;
        inputStatusBanner.animate().withEndAction(null).cancel();
        inputStatusBanner.setAlpha(1f);
        inputStatusBanner.setScaleX(1f);
        inputStatusBanner.setScaleY(1f);
        if (inputStatusBanner.getVisibility() != View.VISIBLE) {
            if (PressAnim.areAnimatorsEnabled(requireContext())) {
                PressAnim.reveal(inputStatusBanner, 0.96f, 1f, 200L);
            } else {
                inputStatusBanner.setAlpha(1f);
                inputStatusBanner.setVisibility(View.VISIBLE);
            }
        }
    }

    private void hideInputStatusBanner() {
        if (inputStatusBanner == null) return;
        if (inputStatusBanner.getVisibility() != View.VISIBLE) return;
        if (getContext() != null && PressAnim.areAnimatorsEnabled(getContext())) {
            bannerHiding = true;
            inputStatusBanner.animate().withEndAction(null).cancel();
            inputStatusBanner.animate()
                    .alpha(0f)
                    .setDuration(180L)
                    .setInterpolator(PressAnim.SMOOTH_OUT)
                    .withEndAction(() -> {
                        if (bannerHiding && inputStatusBanner != null) {
                            bannerHiding = false;
                            inputStatusBanner.setVisibility(View.GONE);
                            inputStatusBanner.setAlpha(1f);
                        }
                    })
                    .start();
        } else {
            bannerHiding = false;
            inputStatusBanner.setVisibility(View.GONE);
        }
    }
}
