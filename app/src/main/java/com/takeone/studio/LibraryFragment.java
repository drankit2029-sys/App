package com.takeone.studio;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ArgbEvaluator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Dialog;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.TransitionDrawable;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputMethodManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;
import androidx.documentfile.provider.DocumentFile;
import androidx.fragment.app.Fragment;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;
import androidx.recyclerview.widget.SimpleItemAnimator;

import com.google.android.material.snackbar.Snackbar;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.text.Collator;
import java.util.Locale;
import java.util.Set;

public class LibraryFragment extends Fragment implements TakesAdapter.Listener {

    /** Dedicated single-thread daemon executor for off-main-thread repository and SAF I/O. */
    private static final java.util.concurrent.ExecutorService libIoExec =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "takeone-lib-io");
                t.setDaemon(true);
                return t;
            });

    /** A4-12: focus holder for library playback; released in stopPlayback(). */
    private boolean openingEdit = false;
    private int rawPreviewGen = 0;
    private boolean refreshDeferredForLayout = false;
    private android.media.AudioManager playAudioManager;
    private android.media.AudioFocusRequest playFocusRequest;
    private android.media.AudioManager.OnAudioFocusChangeListener
            playFocusListener;

    /**
     * Lazily created (so its body can post to {@code handler}, which is
     * declared later in this class) listener that pauses library playback
     * when a call or another app takes audio focus.
     */
    private android.media.AudioManager.OnAudioFocusChangeListener
            playFocusListener() {
        if (playFocusListener == null) {
            playFocusListener = focus -> {
                if (focus == android.media.AudioManager.AUDIOFOCUS_LOSS
                        || focus == android.media.AudioManager
                                .AUDIOFOCUS_LOSS_TRANSIENT
                        || focus == android.media.AudioManager
                                .AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                    handler.post(this::pausePlayback);
                }
            };
        }
        return playFocusListener;
    }

    private static final int PLAY_FOCUS =
            android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK;

    /**
     * A4-12: library playback never asked for focus, so it could duck or
     * bleed into a live microphone take. Request transient-may-duck focus and
     * refuse while the studio is actually capturing.
     *
     * @return false when playback should not start.
     */
    private boolean acquirePlaybackFocus() {
        try {
            if (RecordingEngine.get().state == RecordingEngine.State.RECORDING) {
                // Playing back through the speaker straight into an open mic.
                return false;
            }
            if (playAudioManager == null) {
                playAudioManager = (android.media.AudioManager)
                        requireContext().getApplicationContext()
                                .getSystemService(Context.AUDIO_SERVICE);
            }
            if (playAudioManager == null) return true;
            Object token = HardwareApiManager.get().requestAudioFocus(
                    playAudioManager, playFocusListener(), handler,
                    PLAY_FOCUS,
                    android.media.AudioAttributes.CONTENT_TYPE_SPEECH);
            if (android.os.Build.VERSION.SDK_INT
                    >= android.os.Build.VERSION_CODES.O
                    && token instanceof android.media.AudioFocusRequest) {
                playFocusRequest = (android.media.AudioFocusRequest) token;
            }
            return token != null;
        } catch (Throwable t) {
            return false;
        }
    }

    private void releasePlaybackFocus() {
        try {
            if (playAudioManager == null) return;
            HardwareApiManager.get().abandonAudioFocus(
                    playAudioManager, playFocusRequest, playFocusListener());
            playFocusRequest = null;
        } catch (Exception ignored) {}
    }

    /** A4-08: jobs cancelled by the user; their done-broadcast is not a failure. */
    private final Set<String> cancelledJobs =
            java.util.Collections.newSetFromMap(
                    new java.util.concurrent.ConcurrentHashMap<String, Boolean>());

    private enum Filter { ALL, FAV, DAY, WEEK, SHORT, WAV, FLAC, OPUS, AMR, M4A }
    private enum Sort { NEWEST, OLDEST, NAME, LONGEST, SHORTEST }

    private TakesAdapter adapter;
    private RecyclerView list;
    private TextView libraryTitle;
    private TextView subtitle;
    private View chipScroll;
    private View chipRow;
    private View importBtnView;
    private View searchToggleView;
    private View sortBtnView;
    private View infoBtnView;
    private View sidebarCollapseBtnView;
    private View selCloseView;
    private View.OnLayoutChangeListener rootLayoutListener;
    private int lastResponsiveWidthPx = -1;
    private int defaultListBottomPadPx = 0;
    private int imeBottomInsetPx = 0;
    private int defaultEmptyBottomPadPx = 0;
    private LinearLayout emptyState;
    private TextView emptyTitle;
    private TextView emptySub;
    private LinearLayout searchBar;
    private EditText searchInput;
    private ImageView searchClear;
    private LinearLayout normalHeader;
    private LinearLayout selectionBar;
    private android.widget.FrameLayout libraryAdContainer;
    private TextView selCount;
    private TextView selAll;
    private ImageView selExport;
    private ImageView selDelete;
    private TextView[] chips;
    private Filter[] chipFilters;

    private String query = "";
    private String rawQuery = "";
    private Filter filter = Filter.ALL;
    private Sort sort = Sort.NEWEST;
    private List<Take> visible = new ArrayList<>();

    private final Set<Long> selection = new HashSet<>();
    private boolean selectionMode = false;

    private static final int CHIP_TEXT_ACTIVE = 0xFFFFFFFF;
    private static final int CHIP_TEXT_IDLE = 0xFF9AA3AF;
    private static final long MOTION_MS = 220L;

    private ValueAnimator searchBarAnimator;
    private boolean searchOpen = false;
    private boolean headerInSelection = false;
    private int headerSwapToken = 0;
    private int lastSelectionCount = -1;
    private int activeChipIndex = 0;
    private Boolean lastEmptyState = null;
    private int emptySwapToken = 0;
    private boolean hasAnimatedInitialLoad = false;
    private String lastSubtitleText = null;

    // Playback: real file via MediaPlayer, raw preview via AudioTrack,
    // demo takes via simulated clock. No popups.
    /** Progress repaint cadence — 100ms + fine SeekBar steps = smooth motion. */
    private static final long PROGRESS_MS = 100;
    private MediaPlayer player;
    private long playingId = -1;
    private boolean playPaused = false;
    private boolean simMode = false;
    private boolean rawMode = false;
    private RawFloatPlayer rawPlayer;
    private long simBase = 0;
    private long simStartedAt = 0;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Handler completionHandler = new Handler(Looper.getMainLooper());
    private Runnable pendingExportAdRunnable;
    private Dialog activeEditProgressDialog;
    private Dialog activeConvertingShareDialog;
    private ConversionJobs.Listener activeConvertingShareListener;
    private Dialog activeRenameDialog;
    private boolean dismissingForDestroy = false;
    private Dialog activeTransientModal;
    @Nullable private boolean[] activeModalPreserveOnDestroy;
    private boolean sortDialogOpen = false;
    private boolean exportDialogOpen = false;
    private long exportDialogTakeId = -1L;
    private boolean exportDialogBulk = false;
    private boolean privacyDialogOpen = false;
    private boolean settingsProDialogOpen = false;
    private boolean proUpgradeDialogOpen = false;
    @Nullable private String proUpgradeSelectedSku = null;
    private long convShareTakeId = -1L;
    private long deleteConfirmTakeId = -1L;
    private boolean deleteConfirmBulk = false;
    private long cancelConvTakeId = -1L;
    private long pendingRenameTakeId = -1L;
    private String pendingRenameDraft;
    private long restoredExpandedId = -1L;
    private long restoredPlayingId = -1L;
    private boolean restoredPlayPaused = false;
    private long restoredPlayPosMs = 0L;
    private boolean wasPlayingBeforeBackground = false;

    private BroadcastReceiver convReceiver;

    private long lastBackPress = 0;

    private static final String STATE_PENDING_EXPORT_TAKE_IDS = "pending_export_take_ids";
    private ActivityResultLauncher<Uri> openTreeLauncher;
    private ActivityResultLauncher<String[]> openImportLauncher;
    private List<Take> pendingExportTakes;
    private long[] pendingExportTakeIds;

    @Override
    public void onCreate(@Nullable Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        if (savedInstanceState != null) {
            pendingExportTakeIds = savedInstanceState.getLongArray(STATE_PENDING_EXPORT_TAKE_IDS);
            restoredExpandedId = savedInstanceState.getLong("lib_expanded_id", -1L);
            restoredPlayingId = savedInstanceState.getLong("lib_playing_id", -1L);
            restoredPlayPaused = savedInstanceState.getBoolean("lib_play_paused", false);
            restoredPlayPosMs = savedInstanceState.getLong("lib_play_pos_ms", 0L);
            pendingRenameTakeId = savedInstanceState.getLong("lib_rename_id", -1L);
            pendingRenameDraft = savedInstanceState.getString("lib_rename_draft", null);
            sortDialogOpen = savedInstanceState.getBoolean("lib_sort_dialog_open", false);
            exportDialogOpen = savedInstanceState.getBoolean("lib_export_dialog_open", false);
            exportDialogTakeId = savedInstanceState.getLong("lib_export_take_id", -1L);
            exportDialogBulk = savedInstanceState.getBoolean("lib_export_bulk", false);
            privacyDialogOpen = savedInstanceState.getBoolean("lib_privacy_dialog_open", false);
            settingsProDialogOpen = savedInstanceState.getBoolean("lib_settings_pro_dialog_open", false);
            proUpgradeDialogOpen = savedInstanceState.getBoolean("lib_pro_upgrade_dialog_open", false);
            proUpgradeSelectedSku = savedInstanceState.getString("lib_pro_selected_sku", null);
            convShareTakeId = savedInstanceState.getLong("lib_conv_share_take_id", -1L);
            deleteConfirmTakeId = savedInstanceState.getLong("lib_delete_confirm_take_id", -1L);
            deleteConfirmBulk = savedInstanceState.getBoolean("lib_delete_confirm_bulk", false);
            cancelConvTakeId = savedInstanceState.getLong("lib_cancel_conv_take_id", -1L);
        }
        openTreeLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenDocumentTree(), uri -> {
                    List<Take> takes = pendingExportTakes;
                    long[] savedIds = pendingExportTakeIds;
                    pendingExportTakes = null;
                    pendingExportTakeIds = null;
                    if (uri == null) return;
                    if (takes == null && savedIds != null && savedIds.length > 0) {
                        Set<Long> idSet = new HashSet<>(savedIds.length);
                        for (long id : savedIds) idSet.add(id);
                        List<Take> resolved = new ArrayList<>();
                        for (Take t : TakesRepository.all()) {
                            if (t != null && idSet.contains(t.id) && t.hasFile()) {
                                resolved.add(t);
                            }
                        }
                        takes = resolved;
                    }
                    if (takes == null || takes.isEmpty()) return;
                    exportTakesToFolder(takes, uri);
                });
        openImportLauncher = registerForActivityResult(
                new ActivityResultContracts.OpenDocument(), uri -> {
                    if (uri != null) importAudio(uri);
                });
    }

    @Nullable
    @Override
    public View onCreateView(@NonNull LayoutInflater inflater, @Nullable ViewGroup container,
                             @Nullable Bundle savedInstanceState) {
        return inflater.inflate(R.layout.fragment_library, container, false);
    }

    @Override
    public void onViewCreated(@NonNull View v, @Nullable Bundle savedInstanceState) {
        sort = loadSort();

        libraryTitle = v.findViewById(R.id.libraryTitle);
        subtitle = v.findViewById(R.id.librarySubtitle);
        chipScroll = v.findViewById(R.id.chipScroll);
        chipRow = v.findViewById(R.id.chipRow);
        list = v.findViewById(R.id.takesList);
        emptyState = v.findViewById(R.id.emptyState);
        defaultListBottomPadPx = list != null ? list.getPaddingBottom() : 0;
        defaultEmptyBottomPadPx = emptyState != null ? emptyState.getPaddingBottom() : 0;
        lastResponsiveWidthPx = -1;
        emptyTitle = v.findViewById(R.id.emptyTitle);
        emptySub = v.findViewById(R.id.emptySub);
        searchBar = v.findViewById(R.id.searchBar);
        searchInput = v.findViewById(R.id.searchInput);
        searchClear = v.findViewById(R.id.searchClear);
        normalHeader = v.findViewById(R.id.normalHeader);
        selectionBar = v.findViewById(R.id.selectionBar);
        libraryAdContainer = v.findViewById(R.id.libraryAdContainer);
        applyLibraryAdBottomMargin();
        selCount = v.findViewById(R.id.selCount);
        selAll = v.findViewById(R.id.selAll);
        selExport = v.findViewById(R.id.selExport);
        selDelete = v.findViewById(R.id.selDelete);

        chips = new TextView[]{
                v.findViewById(R.id.chipAll), v.findViewById(R.id.chipFav),
                v.findViewById(R.id.chipDay), v.findViewById(R.id.chipWeek),
                v.findViewById(R.id.chipShort), v.findViewById(R.id.chipWav),
                v.findViewById(R.id.chipFlac), v.findViewById(R.id.chipOpus),
                v.findViewById(R.id.chipAmr), v.findViewById(R.id.chipM4a)};
        chipFilters = new Filter[]{Filter.ALL, Filter.FAV, Filter.DAY, Filter.WEEK,
                Filter.SHORT, Filter.WAV, Filter.FLAC, Filter.OPUS, Filter.AMR,
                Filter.M4A};
        searchOpen = false;
        headerInSelection = selectionMode;
        headerSwapToken = 0;
        lastSelectionCount = -1;
        lastEmptyState = null;
        hasAnimatedInitialLoad = false;
        lastSubtitleText = null;

        final AccessibilityDelegateCompat chipRoleDelegate =
                new AccessibilityDelegateCompat() {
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
        for (int i = 0; i < chips.length; i++) {
            final Filter f = chipFilters[i];
            androidx.core.view.ViewCompat.setAccessibilityDelegate(chips[i], chipRoleDelegate);
            chips[i].setOnClickListener(view -> {
                if (filter == f) return;
                filter = f;
                paintChipsAnimated();
                if (adapter != null) adapter.triggerListEntrance();
                refresh();
            });
        }

        adapter = new TakesAdapter(this);
        if (savedInstanceState != null) {
            restoredExpandedId = savedInstanceState.getLong("lib_expanded_id", restoredExpandedId);
            if (restoredPlayingId == -1L) {
                restoredPlayingId = savedInstanceState.getLong("lib_playing_id", -1L);
                restoredPlayPaused = savedInstanceState.getBoolean("lib_play_paused", false);
                restoredPlayPosMs = savedInstanceState.getLong("lib_play_pos_ms", 0L);
            }
            if (pendingRenameTakeId == -1L) {
                pendingRenameTakeId = savedInstanceState.getLong("lib_rename_id", -1L);
                pendingRenameDraft = savedInstanceState.getString("lib_rename_draft", null);
            }
        }
        if (restoredExpandedId != -1L) {
            adapter.setExpandedId(restoredExpandedId);
        }
        list.setLayoutManager(new LinearLayoutManager(requireContext()));
        // Disable harsh change-flash animations while preserving smooth list behavior.
        RecyclerView.ItemAnimator itemAnimator = list.getItemAnimator();
        if (itemAnimator instanceof SimpleItemAnimator) {
            ((SimpleItemAnimator) itemAnimator).setSupportsChangeAnimations(false);
        }
        list.setAdapter(adapter);
        Activity host = getActivity();
        boolean isTwoPaneHost = host instanceof MainActivity && ((MainActivity) host).isTwoPane();
        if (isTwoPaneHost) {
            list.setPaddingRelative(list.getPaddingStart(), list.getPaddingTop(),
                    list.getPaddingEnd(), Math.round(dp(28f)));
        }
        list.setClipToPadding(false);
        imeBottomInsetPx = 0;
        ViewCompat.setOnApplyWindowInsetsListener(list, (rv, insets) -> {
            Insets sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            Activity act = getActivity();
            View root = act != null ? act.findViewById(R.id.root) : null;
            int rootPadBottom = root != null ? root.getPaddingBottom() : 0;
            int extraIme = Math.max(0, ime.bottom - rootPadBottom);
            int bottomInset = Math.max(sysBars.bottom, extraIme);
            imeBottomInsetPx = bottomInset;
            boolean twoPaneNow = act instanceof MainActivity && ((MainActivity) act).isTwoPane();
            int baseBottom = twoPaneNow ? Math.round(dp(28f)) : defaultListBottomPadPx;
            rv.setPaddingRelative(rv.getPaddingStart(), rv.getPaddingTop(),
                    rv.getPaddingEnd(), baseBottom + bottomInset);
            boolean imeVis = insets.isVisible(WindowInsetsCompat.Type.ime());
            if (act instanceof MainActivity) {
                ((MainActivity) act).setImeVisible(imeVis);
            }
            return insets;
        });
        ViewCompat.requestApplyInsets(list);

        searchToggleView = v.findViewById(R.id.searchToggle);
        sortBtnView = v.findViewById(R.id.sortBtn);
        infoBtnView = v.findViewById(R.id.infoBtn);
        selCloseView = v.findViewById(R.id.selClose);
        searchToggleView.setOnClickListener(view -> toggleSearch());
        sortBtnView.setOnClickListener(this::showSortMenu);
        infoBtnView.setOnClickListener(btn -> showSettingsAndProSheet());
        View importBtn = v.findViewById(R.id.importBtn);
        importBtnView = importBtn;
        if (importBtn != null) {
            importBtn.setOnClickListener(view -> {
                if (openImportLauncher != null) {
                    Context appCtx = requireContext().getApplicationContext();
                    AdMobManager.get(appCtx).suppressNextAppOpen();
                    try {
                        openImportLauncher.launch(new String[]{
                                "audio/*", "application/ogg"});
                    } catch (Exception e) {
                        AdMobManager.get(appCtx).clearSuppressNextAppOpen();
                    }
                }
            });
        }
        View sidebarCollapseBtn = v.findViewById(R.id.sidebarCollapseBtn);
        sidebarCollapseBtnView = sidebarCollapseBtn;
        if (sidebarCollapseBtn != null) {
            boolean showCollapse = host instanceof MainActivity
                    && ((MainActivity) host).isTwoPane();
            sidebarCollapseBtn.setVisibility(showCollapse ? View.VISIBLE : View.GONE);
            sidebarCollapseBtn.setOnClickListener(view -> {
                Activity a = getActivity();
                if (a instanceof MainActivity) {
                    ((MainActivity) a).setLibraryCollapsed(true);
                }
            });
            PressAnim.applySoft(sidebarCollapseBtn, 0.92f);
        }

        // Accessibility button roles on header and selection controls.
        OptionsSheet.applyButtonRole(importBtn);
        OptionsSheet.applyButtonRole(searchToggleView);
        OptionsSheet.applyButtonRole(sortBtnView);
        OptionsSheet.applyButtonRole(infoBtnView);
        OptionsSheet.applyButtonRole(sidebarCollapseBtn);
        OptionsSheet.applyButtonRole(selCloseView);
        OptionsSheet.applyButtonRole(selExport);
        OptionsSheet.applyButtonRole(selDelete);
        OptionsSheet.applyButtonRole(selAll);
        OptionsSheet.applyButtonRole(searchClear);

        // Press feedback on every tappable header / selection control.
        PressAnim.applySoft(v.findViewById(R.id.searchToggle), 0.92f);
        PressAnim.applySoft(v.findViewById(R.id.sortBtn), 0.92f);
        PressAnim.applySoft(v.findViewById(R.id.infoBtn), 0.92f);
        if (importBtn != null) PressAnim.applySoft(importBtn, 0.92f);
        PressAnim.applySoft(v.findViewById(R.id.selClose), 0.92f);
        PressAnim.apply(selAll);
        PressAnim.applySoft(selExport, 0.92f);
        PressAnim.applySoft(selDelete, 0.92f);
        PressAnim.applySoft(searchClear, 0.92f);
        for (TextView chip : chips) PressAnim.applySoft(chip, 0.96f);

        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int st, int c, int a) {}
            @Override public void onTextChanged(CharSequence s, int st, int b, int c) {
                rawQuery = s.toString();
                query = rawQuery.trim().toLowerCase(Locale.getDefault());
                animateSearchClear(!query.isEmpty());
                refresh();
            }
            @Override public void afterTextChanged(Editable s) {}
        });
        searchInput.setOnEditorActionListener((tv, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                hideKeyboard();
                searchInput.clearFocus();
                return true;
            }
            return false;
        });
        searchClear.setOnClickListener(view -> searchInput.setText(""));

        v.findViewById(R.id.selClose).setOnClickListener(view -> exitSelection());
        selAll.setOnClickListener(view -> toggleSelectAll());
        selDelete.setOnClickListener(view -> deleteSelected());
        selExport.setOnClickListener(view -> showMassExportOptions());

        rootLayoutListener = (view, left, top, right, bottom,
                oldLeft, oldTop, oldRight, oldBottom) -> {
            int w = right - left;
            if (w > 0 && w != lastResponsiveWidthPx) {
                applyResponsiveLayout(w);
            }
        };
        v.addOnLayoutChangeListener(rootLayoutListener);
        v.post(() -> {
            if (isAdded() && getView() != null && getView().getWidth() > 0) {
                applyResponsiveLayout(getView().getWidth());
            }
        });

        if (savedInstanceState != null) {
            String savedFilter = savedInstanceState.getString("lib_filter", null);
            if (savedFilter != null) {
                try {
                    filter = Filter.valueOf(savedFilter);
                } catch (IllegalArgumentException ignored) {
                    filter = Filter.ALL;
                }
            }
            boolean savedSelMode = savedInstanceState.getBoolean("lib_sel_mode", false);
            long[] savedIds = savedInstanceState.getLongArray("lib_sel_ids");
            selection.clear();
            if (savedIds != null) {
                for (long id : savedIds) selection.add(id);
            }
            selectionMode = savedSelMode;
            headerInSelection = selectionMode;
            if (normalHeader != null && selectionBar != null) {
                normalHeader.setVisibility(selectionMode ? View.GONE : View.VISIBLE);
                selectionBar.setVisibility(selectionMode ? View.VISIBLE : View.GONE);
            }
            setSelectionFabVisibility(selectionMode);

            boolean savedSearchOpen = savedInstanceState.getBoolean("lib_search_open", false);
            String savedQuery = savedInstanceState.getString("lib_query", "");
            if (savedQuery == null) savedQuery = "";
            searchOpen = savedSearchOpen;
            if (searchOpen && searchBar != null) {
                searchBar.setVisibility(View.VISIBLE);
                searchBar.setAlpha(1f);
                if (!savedQuery.isEmpty() && searchInput != null) {
                    searchInput.setText(savedQuery);
                    searchInput.setSelection(savedQuery.length());
                }
                rawQuery = savedQuery;
                query = savedQuery.trim().toLowerCase(Locale.getDefault());
                if (searchClear != null) {
                    searchClear.setVisibility(query.isEmpty() ? View.GONE : View.VISIBLE);
                    searchClear.setAlpha(query.isEmpty() ? 0f : 1f);
                }
            } else {
                rawQuery = savedQuery;
                query = savedQuery.trim().toLowerCase(Locale.getDefault());
            }
        }

        paintChips();
        refresh();
        if (getActivity() != null && libraryAdContainer != null) {
            AdMobManager.get(requireContext()).bindLibraryAd(
                    requireActivity(), libraryAdContainer,
                    selectionMode || isSearchOpen());
        }

        // Registered LAST, on purpose. TakesRepository.onReady runs its
        // callback SYNCHRONOUSLY when the library is already loaded, and this
        // is reached on every return from the studio (repo is loaded) and on
        // any cold start where the load finished first. Registering before
        // the adapter exists meant refresh() ran with a null adapter and
        // NPE'd the whole process on the main thread.
        TakesRepository.init(requireContext());
        TakesRepository.onReady(() -> {
            if (isAdded() && getView() != null) {
                if (restoredExpandedId != -1L && adapter != null && adapter.getExpandedId() == -1L) {
                    adapter.setExpandedId(restoredExpandedId);
                }
                refresh();
                restoredExpandedId = -1L;
                maybeRestorePlayback();
                maybeRestoreRenameDialog();
                maybeRestoreTransientModal();
            }
        });
    }

    private final TakesRepository.Listener repoListener = () -> {
        try {
            handler.post(() -> {
                if (!isAdded() || getView() == null || adapter == null) return;
                refreshImmediate();
            });
        } catch (Exception ignored) {}
    };

    @Override
    public void onSaveInstanceState(@NonNull Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putString("lib_filter", filter != null ? filter.name() : Filter.ALL.name());
        outState.putBoolean("lib_search_open", searchOpen);
        String savedRawQuery = (searchInput != null && searchInput.getText() != null)
                ? searchInput.getText().toString()
                : (rawQuery != null ? rawQuery : "");
        outState.putString("lib_query", savedRawQuery);
        outState.putBoolean("lib_sel_mode", selectionMode);
        long[] ids = new long[selection.size()];
        int idx = 0;
        for (Long id : selection) {
            if (id != null) ids[idx++] = id;
        }
        outState.putLongArray("lib_sel_ids", ids);
        outState.putLong("lib_expanded_id", adapter != null ? adapter.getExpandedId() : restoredExpandedId);
        long savePlayId = playingId != -1 ? playingId : restoredPlayingId;
        if (savePlayId != -1L) {
            boolean savePlayPaused = playingId != -1
                    ? (playPaused && !wasPlayingBeforeBackground)
                    : restoredPlayPaused;
            long savePlayPosMs = playingId != -1
                    ? currentPlaybackPositionMs()
                    : restoredPlayPosMs;
            outState.putLong("lib_playing_id", savePlayId);
            outState.putBoolean("lib_play_paused", savePlayPaused);
            outState.putLong("lib_play_pos_ms", Math.max(0L, savePlayPosMs));
        }
        if (pendingExportTakes != null && !pendingExportTakes.isEmpty()) {
            long[] expIds = new long[pendingExportTakes.size()];
            int expIdx = 0;
            for (Take t : pendingExportTakes) {
                if (t != null) expIds[expIdx++] = t.id;
            }
            if (expIdx < expIds.length) {
                expIds = java.util.Arrays.copyOf(expIds, expIdx);
            }
            outState.putLongArray(STATE_PENDING_EXPORT_TAKE_IDS, expIds);
        } else if (pendingExportTakeIds != null && pendingExportTakeIds.length > 0) {
            outState.putLongArray(STATE_PENDING_EXPORT_TAKE_IDS, pendingExportTakeIds);
        }
        if (pendingRenameTakeId != -1L) {
            outState.putLong("lib_rename_id", pendingRenameTakeId);
            if (pendingRenameDraft != null) {
                outState.putString("lib_rename_draft", pendingRenameDraft);
            }
        }
        outState.putBoolean("lib_sort_dialog_open", sortDialogOpen);
        outState.putBoolean("lib_export_dialog_open", exportDialogOpen);
        outState.putLong("lib_export_take_id", exportDialogTakeId);
        outState.putBoolean("lib_export_bulk", exportDialogBulk);
        outState.putBoolean("lib_privacy_dialog_open", privacyDialogOpen);
        outState.putBoolean("lib_settings_pro_dialog_open", settingsProDialogOpen);
        outState.putBoolean("lib_pro_upgrade_dialog_open", proUpgradeDialogOpen);
        if (proUpgradeSelectedSku != null) {
            outState.putString("lib_pro_selected_sku", proUpgradeSelectedSku);
        }
        outState.putLong("lib_conv_share_take_id", convShareTakeId);
        outState.putLong("lib_delete_confirm_take_id", deleteConfirmTakeId);
        outState.putBoolean("lib_delete_confirm_bulk", deleteConfirmBulk);
        outState.putLong("lib_cancel_conv_take_id", cancelConvTakeId);
    }

    @Override
    public void onResume() {
        super.onResume();
        TakesRepository.addListener(repoListener);
        ConversionJobs.addListener(jobsListener);
        registerConvReceiver();
        boolean collapsed = getActivity() instanceof MainActivity
                && ((MainActivity) getActivity()).isLibraryCollapsed();
        if (!collapsed) {
            AdMobManager ads = AdMobManager.get(requireContext());
            ads.onLibraryResumed();
            if (libraryAdContainer != null && getActivity() != null
                    && !ads.isLibraryAdLoaded() && !ads.isLibraryAdLoading()) {
                ads.bindLibraryAd(requireActivity(), libraryAdContainer,
                        selectionMode || isSearchOpen());
            }
        }
        wasPlayingBeforeBackground = false;
        refresh();
        maybeRestorePlayback();
        maybeRestoreRenameDialog();
        notifyHostBackStateChanged();
    }

    @Override
    public void onPause() {
        super.onPause();
        pauseForBackground();
        AdMobManager.get(requireContext()).onLibraryPaused();
        TakesRepository.removeListener(repoListener);
        ConversionJobs.removeListener(jobsListener);
        unregisterConvReceiver();
    }

    /**
     * Last live-job set that triggered a structural refresh. Must be declared
     * before {@link #jobsListener}, which reads it during initialization.
     */
    private String lastStructuralSig = "";

    private final ConversionJobs.Listener jobsListener = () -> {
        try {
            handler.post(() -> {
                if (!isAdded() || getView() == null || adapter == null) return;
                // Structural change (job added/finished/cancelled) needs a
                // full rebind; bare progress ticks only repaint their rows.
                Set<Long> shown = new HashSet<>();
                for (Take t : visible) {
                    if (t.converting) shown.add(t.id);
                }
                Set<Long> live = new HashSet<>();
                for (ConversionJob j : ConversionJobs.active()) {
                    live.add(j.takeId());
                }
                if (!shown.equals(live)) {
                    // A conversion finishing is not a routine structural tick:
                    // the raw it was previewing from is gone, so tear the
                    // preview down first and skip the 500ms debounce that
                    // would otherwise leave a dead, clickable card on screen.
                    //
                    // Only act on a real transition, though. This condition can
                    // hold continuously (a job whose card the active filter
                    // hides, or a job left QUEUED with no worker), and
                    // refreshing on every progress tick then rebinds the whole
                    // list hundreds of times: the UI thread never goes idle,
                    // which starves accessibility queries. One refresh per
                    // distinct set of live jobs is the whole requirement.
                    String sig = new java.util.TreeSet<>(live).toString();
                    if (!sig.equals(lastStructuralSig)) {
                        lastStructuralSig = sig;
                        if (rawMode && playingId != -1) {
                            Take cur = findVisible(playingId);
                            if (cur != null && cur.converting
                                    && ConversionJobs.forTakeId(
                                            playingId) == null) {
                                stopPlayback();
                            }
                        }
                        refreshImmediate();
                    }
                    return;
                }
                lastStructuralSig = "";
                for (Take t : visible) {
                    if (!t.converting) continue;
                    ConversionJob j = ConversionJobs.forTakeId(t.id);
                    if (j == null) continue;
                    int pct = Math.max(0, Math.min(100, j.progress));
                    if (pct == t.convProgress) continue;
                    t.convProgress = pct;
                    String status = null;
                    try {
                        status = getString(R.string.conv_card_status,
                                t.convFormat, pct);
                        t.dateLabel = status;
                    } catch (Exception ignored) {}
                    // Direct holder paint: no notify calls on the progress
                    // hot path, so rapid ticks can never race a layout pass.
                    // Off-screen rows pick the values up on their next bind.
                    if (adapter != null && list != null) {
                        try {
                            adapter.paintConvProgress(list, t.id, pct, status);
                        } catch (Exception ignored) {}
                    }
                }
            });
        } catch (Exception ignored) {}
    };

    private void registerConvReceiver() {
        if (convReceiver != null) return;
        try {
            convReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    String action = intent.getAction();
                    if (RecordingService.BROADCAST_DONE.equals(action)) {
                        handler.post(() -> {
                            if (!isAdded()) return;
                            refreshImmediate();
                        });
                        return;
                    }
                    if (!ConversionService.BROADCAST_CONVERSION_DONE.equals(
                            action)) {
                        return;
                    }
                    boolean ok = intent.getBooleanExtra(
                            ConversionService.EXTRA_OK, false);
                    String jobId = intent.getStringExtra(
                            ConversionService.EXTRA_JOB_ID);
                    String msg = intent.getStringExtra(
                            ConversionService.EXTRA_MESSAGE);
                    handler.post(() -> {
                        if (!isAdded()) return;
                        // Stop only when this job's own raw preview ends; an
                        // unrelated completed conversion must not interrupt
                        // playback of another take's raw.
                        if (rawMode && jobId != null) {
                            Take cur = findVisible(playingId);
                            if (cur != null && jobId.equals(cur.convJobId)) {
                                stopPlayback();
                            }
                        }
                        requestStructuralRefresh();
                        if (ok) {
                            // Studio already shows the 2-word "Take saved"
                            // banner; never add a bottom snackbar here.
                        } else if ("cancelled".equals(msg)
                                || (jobId != null
                                        && cancelledJobs.remove(jobId))) {
                            // The user cancelled this one (in-app or from the
                            // notification shade); it is not a failure and
                            // must not claim the raw was kept.
                        } else {
                            OptionsSheet.setAnchorView(getView());
                            OptionsSheet.showResult(requireContext(), false,
                                    getString(R.string.err_save_failed), null);
                        }
                    });
                }
            };
            IntentFilter f = new IntentFilter(
                    ConversionService.BROADCAST_CONVERSION_DONE);
            f.addAction(RecordingService.BROADCAST_DONE);
            androidx.core.content.ContextCompat.registerReceiver(
                    requireContext(), convReceiver, f,
                    androidx.core.content.ContextCompat.RECEIVER_NOT_EXPORTED);
        } catch (Exception ignored) {
            convReceiver = null;
        }
    }

    private void unregisterConvReceiver() {
        if (convReceiver == null) return;
        try {
            requireContext().unregisterReceiver(convReceiver);
        } catch (Exception ignored) {}
        convReceiver = null;
    }

    @Override
    public void onDestroyView() {
        handler.removeCallbacksAndMessages(null);
        if (activeEditProgressDialog != null) {
            try {
                activeEditProgressDialog.dismiss();
            } catch (Exception ignored) {}
            activeEditProgressDialog = null;
        }
        if (activeConvertingShareListener != null) {
            try {
                ConversionJobs.removeListener(activeConvertingShareListener);
            } catch (Exception ignored) {}
            activeConvertingShareListener = null;
        }
        if (activeRenameDialog != null) {
            try {
                activeRenameDialog.dismiss();
            } catch (Exception ignored) {}
            activeRenameDialog = null;
        }
        if (activeConvertingShareDialog != null || activeTransientModal != null) {
            dismissingForDestroy = true;
            if (activeConvertingShareDialog != null) {
                try {
                    activeConvertingShareDialog.dismiss();
                } catch (Exception ignored) {}
                activeConvertingShareDialog = null;
            }
            if (activeTransientModal != null) {
                if (activeModalPreserveOnDestroy != null) {
                    activeModalPreserveOnDestroy[0] = true;
                    activeModalPreserveOnDestroy = null;
                }
                try {
                    activeTransientModal.dismiss();
                } catch (Exception ignored) {}
                activeTransientModal = null;
            }
            dismissingForDestroy = false;
        }
        structuralPending = false;
        View rootView = getView();
        if (rootView != null && rootLayoutListener != null) {
            rootView.removeOnLayoutChangeListener(rootLayoutListener);
        }
        rootLayoutListener = null;
        lastResponsiveWidthPx = -1;
        if (searchBarAnimator != null) {
            searchBarAnimator.cancel();
            searchBarAnimator = null;
        }
        headerSwapToken++;
        if (playingId != -1) {
            restoredPlayingId = playingId;
            restoredPlayPaused = playPaused && !wasPlayingBeforeBackground;
            restoredPlayPosMs = currentPlaybackPositionMs();
        }
        if (pendingExportAdRunnable != null) {
            handler.removeCallbacks(pendingExportAdRunnable);
            pendingExportAdRunnable = null;
        }
        stopPlayback();
        if (getContext() != null) {
            AdMobManager.get(getContext()).onLibraryDestroyed();
        }
        imeBottomInsetPx = 0;
        Activity destroyHost = getActivity();
        if (destroyHost instanceof MainActivity) {
            ((MainActivity) destroyHost).setImeVisible(false);
        }
        libraryAdContainer = null;
        super.onDestroyView();
    }

    // ---- search ----

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private int computeLibraryAdBottomMarginPx(boolean twoPane) {
        if (!twoPane) {
            return getResources().getDimensionPixelSize(R.dimen.fab_wrap_size)
                    + getResources().getDimensionPixelSize(R.dimen.fab_bar_margin_bottom)
                    + Math.round(dp(12f));
        }
        return Math.round(dp(8f));
    }

    private void applyLibraryAdBottomMargin() {
        if (!isAdded() || libraryAdContainer == null
                || !(libraryAdContainer.getLayoutParams() instanceof ViewGroup.MarginLayoutParams)) {
            return;
        }
        Activity host = getActivity();
        boolean twoPane = host instanceof MainActivity && ((MainActivity) host).isTwoPane();
        ViewGroup.MarginLayoutParams mlp =
                (ViewGroup.MarginLayoutParams) libraryAdContainer.getLayoutParams();
        int bottom = computeLibraryAdBottomMarginPx(twoPane);
        if (mlp.bottomMargin != bottom) {
            mlp.bottomMargin = bottom;
            libraryAdContainer.setLayoutParams(mlp);
        }
    }

    /**
     * Adapts header chrome, search bar, chip strip, list margins, and empty
     * state to the actual Library pane width: sleek and non-truncating inside
     * 300-360dp desktop sidebars, balanced on phones, and cleanly centered
     * (max 560dp content column) when shown full-width on wide tablets.
     */
    private void applyResponsiveLayout(int widthPx) {
        if (widthPx <= 0 || widthPx == lastResponsiveWidthPx
                || !isAdded() || getView() == null) {
            return;
        }
        lastResponsiveWidthPx = widthPx;
        float density = Math.max(1f, getResources().getDisplayMetrics().density);
        int widthDp = Math.round(widthPx / density);

        if (adapter != null) {
            adapter.setPaneWidthDp(widthDp);
        }

        Activity host = getActivity();
        boolean twoPane = host instanceof MainActivity
                && ((MainActivity) host).isTwoPane();
        boolean narrow = widthDp < 380;
        boolean wideStandalone = !twoPane && widthDp >= 560;

        int sidePadPx;
        if (wideStandalone) {
            int maxContentPx = Math.round(dp(560f));
            sidePadPx = Math.max(Math.round(dp(24f)), (widthPx - maxContentPx) / 2);
        } else if (narrow) {
            sidePadPx = Math.round(dp(12f));
        } else {
            sidePadPx = Math.round(dp(16f));
        }

        if (normalHeader != null) {
            int hdrStart = narrow
                    ? Math.max(Math.round(dp(8f)), sidePadPx - Math.round(dp(2f)))
                    : sidePadPx + Math.round(dp(4f));
            int hdrEnd = narrow ? Math.round(dp(8f)) : sidePadPx;
            normalHeader.setPaddingRelative(hdrStart, normalHeader.getPaddingTop(),
                    hdrEnd, normalHeader.getPaddingBottom());
        }
        if (selectionBar != null) {
            int selStart = Math.max(Math.round(dp(8f)), sidePadPx - Math.round(dp(4f)));
            int selEnd = narrow ? Math.round(dp(8f)) : sidePadPx;
            selectionBar.setPaddingRelative(selStart, selectionBar.getPaddingTop(),
                    selEnd, selectionBar.getPaddingBottom());
        }

        int btnSize = Math.round(dp(48f));
        int btnPad = Math.round(dp(narrow ? 14f : 13f));
        int btnGap = narrow ? Math.round(dp(widthDp < 340 ? 0f : 2f)) : Math.round(dp(6f));
        View[] headerBtns = new View[]{
                importBtnView, searchToggleView, sortBtnView,
                infoBtnView, sidebarCollapseBtnView
        };
        for (View b : headerBtns) {
            if (b == null) continue;
            ViewGroup.LayoutParams lp = b.getLayoutParams();
            if (lp != null) {
                lp.width = btnSize;
                lp.height = btnSize;
                if (lp instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                    if (b == importBtnView) {
                        mlp.setMarginEnd(btnGap);
                    } else if (b != searchToggleView) {
                        mlp.setMarginStart(btnGap);
                    }
                }
                b.setLayoutParams(lp);
            }
            b.setPadding(btnPad, btnPad, btnPad, btnPad);
        }

        View[] selBtns = new View[]{selCloseView, selExport, selDelete};
        for (View b : selBtns) {
            if (b == null) continue;
            ViewGroup.LayoutParams lp = b.getLayoutParams();
            if (lp != null) {
                lp.width = btnSize;
                lp.height = btnSize;
                if (b == selDelete && lp instanceof ViewGroup.MarginLayoutParams) {
                    ((ViewGroup.MarginLayoutParams) lp).setMarginStart(btnGap);
                }
                b.setLayoutParams(lp);
            }
            b.setPadding(btnPad, btnPad, btnPad, btnPad);
        }

        if (libraryTitle != null) {
            float titleSp = widthDp < 340 ? 20f
                    : (narrow ? 21f : (wideStandalone ? 26f : 24f));
            libraryTitle.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, titleSp);
        }

        if (searchBar != null
                && searchBar.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp =
                    (ViewGroup.MarginLayoutParams) searchBar.getLayoutParams();
            mlp.setMarginStart(sidePadPx);
            mlp.setMarginEnd(sidePadPx);
            searchBar.setLayoutParams(mlp);
        }

        if (chipRow != null) {
            chipRow.setPadding(sidePadPx, chipRow.getPaddingTop(),
                    sidePadPx, chipRow.getPaddingBottom());
        }

        if (libraryAdContainer != null
                && libraryAdContainer.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp =
                    (ViewGroup.MarginLayoutParams) libraryAdContainer.getLayoutParams();
            mlp.setMarginStart(sidePadPx);
            mlp.setMarginEnd(sidePadPx);
            mlp.bottomMargin = computeLibraryAdBottomMarginPx(twoPane);
            libraryAdContainer.setLayoutParams(mlp);
        }

        if (list != null) {
            int listSidePad = wideStandalone
                    ? Math.max(0, sidePadPx - Math.round(dp(16f))) : 0;
            int listBottomPad = twoPane ? Math.round(dp(28f)) : defaultListBottomPadPx;
            list.setPadding(listSidePad, list.getPaddingTop(),
                    listSidePad, listBottomPad + imeBottomInsetPx);
        }

        if (emptyState != null) {
            int emptySidePad = Math.max(Math.round(dp(24f)), sidePadPx);
            int emptyBottomPad = twoPane ? Math.round(dp(28f)) : defaultEmptyBottomPadPx;
            emptyState.setPadding(emptySidePad, emptyState.getPaddingTop(),
                    emptySidePad, emptyBottomPad);
        }
    }

    private void animateSearchClear(boolean show) {
        if (searchClear == null) return;
        boolean visibleNow = searchClear.getVisibility() == View.VISIBLE
                && searchClear.getAlpha() > 0.5f;
        if (show == visibleNow) return;
        searchClear.animate().cancel();
        if (show) {
            if (searchClear.getVisibility() != View.VISIBLE) {
                searchClear.setAlpha(0f);
                searchClear.setScaleX(0.85f);
                searchClear.setScaleY(0.85f);
                searchClear.setVisibility(View.VISIBLE);
            }
            searchClear.animate()
                    .alpha(1f).scaleX(1f).scaleY(1f)
                    .setDuration(150L)
                    .setInterpolator(PressAnim.SMOOTH_OUT)
                    .start();
        } else {
            searchClear.animate()
                    .alpha(0f).scaleX(0.85f).scaleY(0.85f)
                    .setDuration(130L)
                    .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                    .withEndAction(() -> {
                        if (query.isEmpty() && searchClear != null) {
                            searchClear.setVisibility(View.GONE);
                            searchClear.setAlpha(1f);
                            searchClear.setScaleX(1f);
                            searchClear.setScaleY(1f);
                        }
                    })
                    .start();
        }
    }

    private void toggleSearch() {
        if (searchOpen) {
            closeSearch();
        } else {
            openSearch();
        }
    }

    private void openSearch() {
        if (searchBar == null) return;
        searchOpen = true;
        notifyHostBackStateChanged();
        if (searchBarAnimator != null) {
            searchBarAnimator.cancel();
            searchBarAnimator = null;
        }
        final boolean wasVisible = searchBar.getVisibility() == View.VISIBLE
                && searchBar.getHeight() > 0;
        final int startH = wasVisible ? searchBar.getHeight() : 0;
        final float startAlpha = wasVisible ? searchBar.getAlpha() : 0f;
        final float slidePx = dp(6f);

        searchBar.setVisibility(View.VISIBLE);
        int widthSpec;
        View root = getView();
        if (root != null && root.getWidth() > 0) {
            int margins = 0;
            ViewGroup.LayoutParams lp = searchBar.getLayoutParams();
            if (lp instanceof ViewGroup.MarginLayoutParams) {
                ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
                margins = mlp.leftMargin + mlp.rightMargin;
            }
            int availW = Math.max(0, root.getWidth() - margins);
            widthSpec = View.MeasureSpec.makeMeasureSpec(availW, View.MeasureSpec.EXACTLY);
        } else {
            widthSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED);
        }
        searchBar.measure(widthSpec,
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
        final int targetH = searchBar.getMeasuredHeight();

        if (targetH > 0) {
            searchBar.getLayoutParams().height = startH;
            searchBar.setAlpha(startAlpha);
            searchBar.setTranslationY(wasVisible ? searchBar.getTranslationY() : -slidePx);
            searchBar.requestLayout();
            final float startTy = searchBar.getTranslationY();

            ValueAnimator anim = ValueAnimator.ofInt(startH, targetH);
            anim.setDuration(MOTION_MS);
            anim.setInterpolator(PressAnim.SMOOTH_OUT);
            anim.addUpdateListener(a -> {
                if (searchBar == null) return;
                int val = (int) a.getAnimatedValue();
                float frac = a.getAnimatedFraction();
                searchBar.getLayoutParams().height = val;
                float alphaFrac = Math.max(0f, Math.min(1f, (frac - 0.25f) / 0.75f));
                searchBar.setAlpha(startAlpha + (1f - startAlpha) * alphaFrac);
                searchBar.setTranslationY(startTy * (1f - frac));
                searchBar.requestLayout();
            });
            anim.addListener(new AnimatorListenerAdapter() {
                private boolean cancelled = false;

                @Override
                public void onAnimationCancel(Animator animation) {
                    cancelled = true;
                }

                @Override
                public void onAnimationEnd(Animator animation) {
                    if (cancelled || searchBar == null) return;
                    searchBar.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                    searchBar.setAlpha(1f);
                    searchBar.setTranslationY(0f);
                    searchBar.requestLayout();
                    searchBarAnimator = null;
                }
            });
            searchBarAnimator = anim;
            anim.start();
        } else {
            searchBar.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
            searchBar.setAlpha(1f);
            searchBar.setTranslationY(0f);
        }

        if (getContext() != null && libraryAdContainer != null) {
            AdMobManager.get(getContext()).updateLibraryAdVisibility(
                    libraryAdContainer, true);
        }
        searchInput.requestFocus();
        InputMethodManager imm = (InputMethodManager)
                requireContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null) imm.showSoftInput(searchInput, InputMethodManager.SHOW_IMPLICIT);
    }

    private void closeSearch() {
        hideKeyboard();
        try {
            searchInput.clearFocus();
        } catch (Exception ignored) {}
        if (searchBar == null) {
            searchOpen = false;
            notifyHostBackStateChanged();
            return;
        }
        if (!searchOpen && searchBar.getVisibility() != View.VISIBLE) return;
        searchOpen = false;
        notifyHostBackStateChanged();
        if (searchBarAnimator != null) {
            searchBarAnimator.cancel();
            searchBarAnimator = null;
        }
        if (!query.isEmpty()) searchInput.setText("");
        if (getContext() != null && libraryAdContainer != null) {
            AdMobManager ads = AdMobManager.get(getContext());
            if (!selectionMode && getActivity() != null
                    && !ads.isLibraryAdLoaded() && !ads.isLibraryAdLoading()) {
                ads.bindLibraryAd(requireActivity(), libraryAdContainer, false);
            } else {
                ads.updateLibraryAdVisibility(libraryAdContainer, selectionMode);
            }
        }
        final int startH = searchBar.getHeight() > 0
                ? searchBar.getHeight() : searchBar.getMeasuredHeight();
        final float startAlpha = searchBar.getAlpha();
        final float slidePx = dp(6f);
        if (startH <= 0) {
            searchBar.setVisibility(View.GONE);
            searchBar.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
            searchBar.setAlpha(1f);
            searchBar.setTranslationY(0f);
            return;
        }
        ValueAnimator anim = ValueAnimator.ofInt(startH, 0);
        anim.setDuration(200L);
        anim.setInterpolator(PressAnim.SMOOTH_OUT);
        anim.addUpdateListener(a -> {
            if (searchBar == null) return;
            int val = (int) a.getAnimatedValue();
            float frac = a.getAnimatedFraction();
            searchBar.getLayoutParams().height = val;
            searchBar.setAlpha(startAlpha * (1f - frac));
            searchBar.setTranslationY(-slidePx * frac);
            searchBar.requestLayout();
        });
        anim.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled = false;

            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                if (cancelled || searchBar == null) return;
                searchBar.setVisibility(View.GONE);
                searchBar.getLayoutParams().height = ViewGroup.LayoutParams.WRAP_CONTENT;
                searchBar.setAlpha(1f);
                searchBar.setTranslationY(0f);
                searchBar.requestLayout();
                searchBarAnimator = null;
            }
        });
        searchBarAnimator = anim;
        anim.start();
    }

    private boolean isSearchOpen() {
        return searchBar != null && searchOpen;
    }

    public boolean hasBackConsumableState() {
        return selectionMode || isSearchOpen();
    }

    private void notifyHostBackStateChanged() {
        Activity host = getActivity();
        if (host instanceof MainActivity) {
            ((MainActivity) host).updateBackCallbackEnabled();
        }
    }

    private void hideKeyboard() {
        InputMethodManager imm = (InputMethodManager)
                requireContext().getSystemService(Context.INPUT_METHOD_SERVICE);
        if (imm != null && getView() != null) {
            imm.hideSoftInputFromWindow(getView().getWindowToken(), 0);
        }
    }

    // ---- filtering / sorting ----

    private void paintChips() {
        for (int i = 0; i < chips.length; i++) {
            boolean active = chipFilters[i] == filter;
            if (active) activeChipIndex = i;
            chips[i].setSelected(active);
            Object tag = chips[i].getTag();
            if (tag instanceof ValueAnimator) ((ValueAnimator) tag).cancel();
            chips[i].setTag(null);
            chips[i].setBackgroundResource(active
                    ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            chips[i].setTextColor(active ? CHIP_TEXT_ACTIVE : CHIP_TEXT_IDLE);
            chips[i].setAlpha(1f);
        }
    }

    private void paintChipsAnimated() {
        Context ctx = getContext();
        int prevIndex = activeChipIndex;
        int nextIndex = prevIndex;
        for (int i = 0; i < chips.length; i++) {
            if (chipFilters[i] == filter) {
                nextIndex = i;
                break;
            }
        }
        activeChipIndex = nextIndex;
        for (int i = 0; i < chips.length; i++) {
            TextView chip = chips[i];
            boolean active = i == nextIndex;
            chip.setSelected(active);
            boolean changed = (i == prevIndex || i == nextIndex) && prevIndex != nextIndex;
            if (!changed || ctx == null) {
                chip.setBackgroundResource(active
                        ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
                chip.setTextColor(active ? CHIP_TEXT_ACTIVE : CHIP_TEXT_IDLE);
                continue;
            }
            Drawable fromBg = ContextCompat.getDrawable(ctx,
                    active ? R.drawable.bg_chip : R.drawable.bg_chip_selected);
            Drawable toBg = ContextCompat.getDrawable(ctx,
                    active ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            if (fromBg != null && toBg != null) {
                TransitionDrawable td = new TransitionDrawable(
                        new Drawable[]{fromBg.mutate(), toBg.mutate()});
                td.setCrossFadeEnabled(true);
                chip.setBackground(td);
                td.startTransition(200);
            } else {
                chip.setBackgroundResource(active
                        ? R.drawable.bg_chip_selected : R.drawable.bg_chip);
            }
            Object prevAnim = chip.getTag();
            if (prevAnim instanceof ValueAnimator) {
                ((ValueAnimator) prevAnim).cancel();
            }
            int fromColor = chip.getCurrentTextColor();
            int toColor = active ? CHIP_TEXT_ACTIVE : CHIP_TEXT_IDLE;
            ValueAnimator colorAnim = ValueAnimator.ofObject(
                    new ArgbEvaluator(), fromColor, toColor);
            colorAnim.setDuration(200L);
            colorAnim.setInterpolator(PressAnim.SMOOTH_OUT);
            colorAnim.addUpdateListener(a -> chip.setTextColor((int) a.getAnimatedValue()));
            colorAnim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    if (chip.getTag() == animation) chip.setTag(null);
                }
            });
            chip.setTag(colorAnim);
            colorAnim.start();
        }
    }

    private void clearTransientModalFlags() {
        sortDialogOpen = false;
        exportDialogOpen = false;
        exportDialogTakeId = -1L;
        exportDialogBulk = false;
        privacyDialogOpen = false;
        settingsProDialogOpen = false;
        proUpgradeDialogOpen = false;
        proUpgradeSelectedSku = null;
        convShareTakeId = -1L;
        deleteConfirmTakeId = -1L;
        deleteConfirmBulk = false;
        cancelConvTakeId = -1L;
    }

    private void dismissActiveTransientModal() {
        activeModalPreserveOnDestroy = null;
        if (activeTransientModal != null) {
            try {
                activeTransientModal.dismiss();
            } catch (Exception ignored) {}
            activeTransientModal = null;
        }
    }

    private Take findTakeForModalRestore(long takeId) {
        Take t = TakesRepository.find(takeId);
        if (t == null) t = findVisible(takeId);
        if (t == null) {
            for (Take c : convertingCards()) {
                if (c != null && c.id == takeId) {
                    return c;
                }
            }
        }
        return t;
    }

    private Dialog showTrackedConfirmDialog(String title, String message,
                                            String confirmLabel, int iconRes,
                                            boolean danger, Runnable onConfirm,
                                            Runnable onUserDismiss) {
        Context ctx = requireContext();
        Dialog dialog = new Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_confirm, null);
        dialog.setContentView(root);

        TextView titleView = root.findViewById(R.id.dialogTitle);
        titleView.setText(title);
        ViewCompat.setAccessibilityHeading(titleView, true);
        ((TextView) root.findViewById(R.id.dialogMessage)).setText(message);
        ImageView icon = root.findViewById(R.id.dialogIcon);
        icon.setImageResource(iconRes);
        View iconBg = icon != null && icon.getParent() instanceof View
                ? (View) icon.getParent() : null;

        TextView cancel = root.findViewById(R.id.dialogCancel);
        TextView confirm = root.findViewById(R.id.dialogConfirm);
        cancel.setText(ctx.getString(R.string.cancel));
        confirm.setText(confirmLabel);
        if (danger) {
            confirm.setBackgroundResource(R.drawable.bg_btn_primary);
            confirm.setTextColor(0xFFFFFFFF);
        } else {
            confirm.setBackgroundResource(R.drawable.bg_btn_safe);
            confirm.setTextColor(0xFFF2F4F7);
        }
        OptionsSheet.applyButtonRole(cancel);
        OptionsSheet.applyButtonRole(confirm);
        PressAnim.apply(cancel);
        PressAnim.apply(confirm);

        cancel.setOnClickListener(v -> dialog.dismiss());
        final boolean[] settled = {false};
        confirm.setOnClickListener(v -> {
            if (settled[0]) return;
            settled[0] = true;
            Runnable finish = () -> {
                dialog.dismiss();
                if (onConfirm != null) onConfirm.run();
            };
            if (PressAnim.areAnimatorsEnabled(ctx) && v.isLaidOut()) {
                v.postDelayed(finish, 55L);
            } else {
                finish.run();
            }
        });

        activeTransientModal = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeTransientModal == d) activeTransientModal = null;
            if (!dismissingForDestroy && onUserDismiss != null) {
                onUserDismiss.run();
            }
        });
        OptionsSheet.setAnchorView(getView());
        OptionsSheet.styleAsCentered(dialog);
        dialog.show();
        if (iconBg != null) PressAnim.pop(iconBg);
        return dialog;
    }

    private void showSettingsAndProSheet() {
        Activity act = getActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || !isAdded() || getView() == null) return;
        dismissActiveTransientModal();
        clearTransientModalFlags();
        settingsProDialogOpen = true;
        final Dialog[] ref = {null};
        final boolean[] preserveStateOnDestroy = {false};
        Dialog d = SettingsAndProSheet.show(
                act,
                getView(),
                this::showProUpgradeSheet,
                this::showPrivacyInfoDialog,
                () -> {
                    if (activeTransientModal == ref[0]) {
                        activeTransientModal = null;
                        activeModalPreserveOnDestroy = null;
                    }
                    if (!preserveStateOnDestroy[0]) {
                        settingsProDialogOpen = false;
                    }
                });
        ref[0] = d;
        if (d != null) {
            activeTransientModal = d;
            activeModalPreserveOnDestroy = preserveStateOnDestroy;
        } else {
            settingsProDialogOpen = false;
        }
    }

    private void showProUpgradeSheet() {
        showProUpgradeSheet(null);
    }

    private void showProUpgradeSheet(@Nullable String initialSelectedSku) {
        Activity act = getActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || !isAdded() || getView() == null) return;
        dismissActiveTransientModal();
        clearTransientModalFlags();
        proUpgradeDialogOpen = true;
        proUpgradeSelectedSku = initialSelectedSku;
        final Dialog[] ref = {null};
        final boolean[] preserveStateOnDestroy = {false};
        Dialog d = ProUpgradeSheet.show(
                act,
                getView(),
                () -> {
                    if (activeTransientModal == ref[0]) {
                        activeTransientModal = null;
                        activeModalPreserveOnDestroy = null;
                    }
                    if (!preserveStateOnDestroy[0]) {
                        proUpgradeDialogOpen = false;
                        proUpgradeSelectedSku = null;
                    }
                },
                initialSelectedSku,
                sku -> proUpgradeSelectedSku = sku);
        ref[0] = d;
        if (d != null) {
            activeTransientModal = d;
            activeModalPreserveOnDestroy = preserveStateOnDestroy;
        } else {
            proUpgradeDialogOpen = false;
            proUpgradeSelectedSku = null;
        }
    }

    private void showPrivacyInfoDialog() {
        Activity act = getActivity();
        if (act == null || act.isFinishing() || act.isDestroyed() || !isAdded() || getView() == null) return;
        dismissActiveTransientModal();
        clearTransientModalFlags();
        privacyDialogOpen = true;
        AdMobManager ads = AdMobManager.get(act);
        ProEntitlementManager entitlementManager = ProEntitlementManager.get(act);
        boolean isPro = entitlementManager.isPro();
        OptionsSheet.setAnchorView(getView());
        boolean showUmpOptions = !isPro && ads.isPrivacyOptionsRequired();
        java.util.function.Consumer<android.widget.TextView> onPrivacyOptionsClick =
                b -> ads.showPrivacyOptionsForm(act, ok -> {
                    if (!ok && isAdded() && !act.isFinishing() && !act.isDestroyed()) {
                        android.widget.Toast.makeText(act.getApplicationContext(),
                                R.string.privacy_options_unavailable,
                                android.widget.Toast.LENGTH_SHORT).show();
                    }
                });
        Dialog d = OptionsSheet.showInfo(act,
                getString(R.string.privacy_title),
                getString(R.string.privacy_body),
                getString(R.string.privacy_policy_link_label),
                getString(R.string.privacy_policy_url),
                showUmpOptions,
                getString(R.string.privacy_options),
                onPrivacyOptionsClick,
                isPro);
        final boolean[] preserveStateOnDestroy = {false};
        activeTransientModal = d;
        activeModalPreserveOnDestroy = preserveStateOnDestroy;
        ProEntitlementManager.EntitlementListener privacyProListener = snapshot -> {
            if (!d.isShowing() || act.isFinishing() || act.isDestroyed()) return;
            boolean proNow = snapshot.isPro();
            android.widget.TextView proStatusView = d.findViewById(R.id.privacyProStatus);
            if (proStatusView != null) {
                proStatusView.setVisibility(proNow ? View.VISIBLE : View.GONE);
            }
            android.widget.TextView optionsBtn = d.findViewById(R.id.privacyOptionsBtn);
            if (optionsBtn != null) {
                boolean showOptionsNow = !proNow && ads.isPrivacyOptionsRequired();
                if (showOptionsNow) {
                    optionsBtn.setText(act.getString(R.string.privacy_options));
                    OptionsSheet.applyButtonRole(optionsBtn);
                    PressAnim.apply(optionsBtn);
                    optionsBtn.setOnClickListener(v -> onPrivacyOptionsClick.accept(optionsBtn));
                    optionsBtn.setVisibility(View.VISIBLE);
                } else {
                    optionsBtn.setVisibility(View.GONE);
                }
            }
            PaneModalHelper.reclampHeight(d);
        };
        entitlementManager.addListener(privacyProListener);
        d.setOnDismissListener(dialog -> {
            entitlementManager.removeListener(privacyProListener);
            if (activeTransientModal == dialog) {
                activeTransientModal = null;
                activeModalPreserveOnDestroy = null;
            }
            if (!preserveStateOnDestroy[0]) {
                privacyDialogOpen = false;
            }
        });
    }

    private void maybeRestoreTransientModal() {
        if (!isAdded() || getView() == null) return;
        if (activeTransientModal != null && activeTransientModal.isShowing()) return;
        View root = getView();
        if (sortDialogOpen) {
            root.post(() -> {
                if (!isAdded() || getView() == null || !sortDialogOpen) return;
                if (activeTransientModal != null && activeTransientModal.isShowing()) return;
                showSortMenu(sortBtnView);
            });
        } else if (exportDialogOpen) {
            final boolean isBulk = exportDialogBulk;
            final long takeId = exportDialogTakeId;
            root.post(() -> {
                if (!isAdded() || getView() == null || !exportDialogOpen) return;
                if (activeTransientModal != null && activeTransientModal.isShowing()) return;
                if (isBulk) {
                    showMassExportOptions();
                    if (activeTransientModal == null) {
                        exportDialogOpen = false;
                        exportDialogBulk = false;
                    }
                } else if (takeId != -1L) {
                    Take t = TakesRepository.find(takeId);
                    if (t == null) t = findVisible(takeId);
                    if (t != null) {
                        showSingleExportOptions(t);
                    } else {
                        exportDialogOpen = false;
                        exportDialogTakeId = -1L;
                    }
                } else {
                    exportDialogOpen = false;
                }
            });
        } else if (settingsProDialogOpen) {
            root.post(() -> {
                if (!isAdded() || getView() == null || !settingsProDialogOpen) return;
                if (activeTransientModal != null && activeTransientModal.isShowing()) return;
                showSettingsAndProSheet();
            });
        } else if (proUpgradeDialogOpen) {
            final String savedSku = proUpgradeSelectedSku;
            root.post(() -> {
                if (!isAdded() || getView() == null || !proUpgradeDialogOpen) return;
                if (activeTransientModal != null && activeTransientModal.isShowing()) return;
                showProUpgradeSheet(savedSku);
            });
        } else if (privacyDialogOpen) {
            root.post(() -> {
                if (!isAdded() || getView() == null || !privacyDialogOpen) return;
                if (activeTransientModal != null && activeTransientModal.isShowing()) return;
                showPrivacyInfoDialog();
            });
        } else if (convShareTakeId != -1L) {
            final long takeId = convShareTakeId;
            root.post(() -> {
                if (!isAdded() || getView() == null || convShareTakeId != takeId) return;
                if (activeTransientModal != null && activeTransientModal.isShowing()) return;
                Take t = findTakeForModalRestore(takeId);
                if (t != null && t.converting) {
                    showConvertingShareWarning(t);
                } else {
                    convShareTakeId = -1L;
                }
            });
        } else if (deleteConfirmBulk) {
            root.post(() -> {
                if (!isAdded() || getView() == null || !deleteConfirmBulk) return;
                if (activeTransientModal != null && activeTransientModal.isShowing()) return;
                if (!selection.isEmpty()) {
                    deleteSelected();
                } else {
                    deleteConfirmBulk = false;
                }
            });
        } else if (deleteConfirmTakeId != -1L) {
            final long takeId = deleteConfirmTakeId;
            root.post(() -> {
                if (!isAdded() || getView() == null || deleteConfirmTakeId != takeId) return;
                if (activeTransientModal != null && activeTransientModal.isShowing()) return;
                Take t = findTakeForModalRestore(takeId);
                if (t != null && !t.converting) {
                    onDelete(t);
                } else {
                    deleteConfirmTakeId = -1L;
                }
            });
        } else if (cancelConvTakeId != -1L) {
            final long takeId = cancelConvTakeId;
            root.post(() -> {
                if (!isAdded() || getView() == null || cancelConvTakeId != takeId) return;
                if (activeTransientModal != null && activeTransientModal.isShowing()) return;
                Take t = findTakeForModalRestore(takeId);
                if (t != null && t.converting) {
                    showCancelConversionConfirm(t);
                } else {
                    cancelConvTakeId = -1L;
                }
            });
        }
    }

    private void showSortMenu(View anchor) {
        if (!isAdded() || getView() == null) return;
        dismissActiveTransientModal();
        clearTransientModalFlags();
        sortDialogOpen = true;
        Sort[] values = Sort.values();
        List<OptionsSheet.Item> items = new ArrayList<>();
        for (Sort s : values) {
            final Sort option = s;
            items.add(new OptionsSheet.Item(sortIcon(option),
                    sortLabel(option), false, option == sort,
                    () -> {
                        sort = option;
                        saveSort();
                        if (adapter != null) adapter.triggerListEntrance();
                        refresh();
                        OptionsSheet.setAnchorView(getView());
                        OptionsSheet.showTopPopup(requireContext(), getString(R.string.library_list_sorted));
                    }));
        }
        int total = TakesRepository.all().size();
        OptionsSheet.setAnchorView(getView());
        Dialog d = OptionsSheet.showOptions(requireContext(),
                getString(R.string.sort_by),
                getString(R.string.sort_subtitle, total),
                items);
        activeTransientModal = d;
        d.setOnDismissListener(dialog -> {
            if (activeTransientModal == dialog) activeTransientModal = null;
            if (!dismissingForDestroy) {
                sortDialogOpen = false;
            }
        });
    }

    private int sortIcon(Sort s) {
        switch (s) {
            case NAME: return R.drawable.ic_pencil;
            case LONGEST: return R.drawable.ic_wave;
            case SHORTEST: return R.drawable.ic_scissors;
            default: return R.drawable.ic_sort;
        }
    }

    private String sortLabel(Sort s) {
        switch (s) {
            case OLDEST: return getString(R.string.sort_oldest);
            case NAME: return getString(R.string.sort_name);
            case LONGEST: return getString(R.string.sort_longest);
            case SHORTEST: return getString(R.string.sort_shortest);
            default: return getString(R.string.sort_newest);
        }
    }

    private Sort loadSort() {
        try {
            int ord = requireContext().getSharedPreferences("takeone", Context.MODE_PRIVATE)
                    .getInt("sort", 0);
            Sort[] all = Sort.values();
            if (ord >= 0 && ord < all.length) return all[ord];
        } catch (Exception ignored) {}
        return Sort.NEWEST;
    }

    private void saveSort() {
        try {
            SharedPreferences p = requireContext()
                    .getSharedPreferences("takeone", Context.MODE_PRIVATE);
            p.edit().putInt("sort", sort.ordinal()).apply();
        } catch (Exception ignored) {}
    }

    /**
     * Copies the picked document directly into the takes directory in its
     * original format and registers it as an imported take. Its 32-bit float
     * file is created lazily the first time the user presses Edit.
     */
    private void importAudio(Uri uri) {
        final Context appCtx = requireContext().getApplicationContext();
        new Thread(() -> {
            File out = null;
            try {
                File dir = RecordingEngine.takesDir(appCtx);
                AudioImporter.ImportedAudio imp =
                        AudioImporter.importOriginal(appCtx, uri, dir);
                out = imp.file;
                TakesRepository.addImported(
                        imp.file, imp.durationMs, imp.title, imp.badge);
            } catch (Exception | Error e) {
                if (out != null) {
                    // noinspection ResultOfMethodCallIgnored
                    out.delete();
                }
                out = null;
            }
            final File imported = out;
            handler.post(() -> {
                if (!isAdded() || getView() == null) return;
                refresh();
                if (imported != null) {
                    OptionsSheet.setAnchorView(getView());
                    OptionsSheet.showTopPopup(requireContext(), getString(R.string.library_audio_imported));
                } else {
                    OptionsSheet.setAnchorView(getView());
                    OptionsSheet.showResult(requireContext(), false,
                            getString(R.string.err_import_failed), null);
                }
            });
        }, "takeone-import").start();
    }

    /** External refresh (e.g. MainActivity after library init or Studio save). */
    public void refreshExternal() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(this::refreshExternal);
            return;
        }
        if (isAdded() && getView() != null && adapter != null) refresh();
    }

    /** Stops any active or paused Library playback (called when Studio starts audio). */
    public void stopPlaybackIfActive() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(this::stopPlaybackIfActive);
            return;
        }
        if (playingId != -1 || player != null || rawPlayer != null) {
            stopPlayback();
        }
    }

    private boolean isStudioActivelyRecording() {
        if (RecordingEngine.get().isActivelyRecording()) {
            return true;
        }
        Activity host = getActivity();
        return host instanceof MainActivity
                && ((MainActivity) host).isStudioActivelyRecording();
    }

    private void showCannotPlayWhileRecordingToast() {
        Context ctx = getContext();
        if (ctx != null) {
            Toast.makeText(ctx, ctx.getString(R.string.err_cannot_play_while_recording),
                    Toast.LENGTH_SHORT).show();
        }
    }

    private void notifyLibraryPlaybackStarted() {
        Activity host = getActivity();
        if (host instanceof MainActivity) {
            ((MainActivity) host).onLibraryPlaybackStarted();
        }
    }

    private void notifyTakesDeleted(Set<Long> deletedIds) {
        if (deletedIds == null || deletedIds.isEmpty()) return;
        Activity host = getActivity();
        if (host instanceof MainActivity) {
            ((MainActivity) host).onTakesDeletedFromLibrary(deletedIds);
        }
    }

    private void notifyTakeRenamed(long takeId, String newTitle) {
        if (newTitle == null || newTitle.trim().isEmpty()) return;
        Activity host = getActivity();
        if (host instanceof MainActivity) {
            ((MainActivity) host).onTakeRenamedInLibrary(takeId, newTitle.trim());
        }
    }

    private void refresh() {
        // Defensive: refresh() is reachable from lifecycle callbacks that can
        // fire before onViewCreated has built the adapter (and from a queued
        // repository callback racing a destroyed view). Never let a render
        // helper take the process down.
        if (adapter == null || getView() == null) return;
        if (list != null && list.isComputingLayout()) {
            if (!refreshDeferredForLayout) {
                refreshDeferredForLayout = true;
                list.post(() -> {
                    refreshDeferredForLayout = false;
                    if (isAdded() && getView() != null && adapter != null) {
                        refresh();
                    }
                });
            }
            return;
        }
        long now = System.currentTimeMillis();
        List<Take> converting = convertingCards();
        List<Take> shownConverting = new ArrayList<>();
        for (Take t : converting) {
            if (passesFilter(t, now)) shownConverting.add(t);
        }
        List<Take> out = new ArrayList<>(shownConverting);
        for (Take t : TakesRepository.all()) {
            if (!passesFilter(t, now)) continue;
            out.add(t);
        }
        Comparator<Take> cmp;
        switch (sort) {
            case OLDEST: cmp = (a, b) -> Long.compare(a.timestamp, b.timestamp); break;
            case NAME: {
                Collator collator = Collator.getInstance(Locale.getDefault());
                collator.setStrength(Collator.PRIMARY);
                cmp = (a, b) -> collator.compare(
                        a.title != null ? a.title : "",
                        b.title != null ? b.title : "");
                break;
            }
            case LONGEST: cmp = (a, b) -> Long.compare(b.durationMs, a.durationMs); break;
            case SHORTEST: cmp = (a, b) -> Long.compare(a.durationMs, b.durationMs); break;
            default: cmp = (a, b) -> Long.compare(b.timestamp, a.timestamp); break;
        }
        // Active conversions pin to the top in job order; the library sort
        // applies to finished takes only.
        List<Take> finished = new ArrayList<>(out.subList(shownConverting.size(),
                out.size()));
        Collections.sort(finished, cmp);
        out = new ArrayList<>(shownConverting);
        out.addAll(finished);
        visible = out;

        if (TakesRepository.isReady()) {
            Set<Long> alive = new HashSet<>();
            for (Take t : TakesRepository.all()) alive.add(t.id);
            selection.retainAll(alive);
            if (selectionMode && selection.isEmpty()) {
                selectionMode = false;
                setSelectionFabVisibility(false);
            }
        }

        // A finished conversion replaces a synthetic card (negative id) with
        // its real take (positive id). Under stable ids RecyclerView treats
        // that as a remove+insert and runs overlapping remove/add/move
        // animations against a holder that is never rebound, which is what
        // took the process down. Structural changes are rare and the list
        // rebinds in one pass anyway.
        if (rawMode && playingId != -1) {
            Take cur = findVisible(playingId);
            if (cur != null && cur.converting
                    && ConversionJobs.forTakeId(playingId) == null) {
                stopPlayback();
            }
        } else if (!rawMode && playingId != -1
                && TakesRepository.find(playingId) == null) {
            stopPlayback();
        }
        if (!hasAnimatedInitialLoad && !out.isEmpty()) {
            hasAnimatedInitialLoad = true;
            adapter.triggerListEntrance();
        }
        final boolean deferEmptyClear = out.isEmpty()
                && Boolean.FALSE.equals(lastEmptyState)
                && list != null && list.getVisibility() == View.VISIBLE
                && getView() != null && getView().isLaidOut()
                && PressAnim.areAnimatorsEnabled(getContext());
        final List<Take> applyOut = out;
        final Runnable applyListState = () -> {
            if (adapter != null) {
                adapter.setTakesAndState(applyOut, playingId, playPaused,
                        selection, selectionMode);
            }
        };
        if (!deferEmptyClear) {
            applyListState.run();
        }
        if (restoredPlayingId != -1L && TakesRepository.isReady() && isResumed()) {
            maybeRestorePlayback();
        }
        if (pendingRenameTakeId != -1L && TakesRepository.isReady() && isResumed()) {
            maybeRestoreRenameDialog();
        }

        int total = TakesRepository.all().size();
        boolean scoped = !query.isEmpty() || filter != Filter.ALL;
        int conv = shownConverting.size();
        // A4-12: converting cards are synthetic rows that live outside the
        // Room set, so counting them made "3 of 2 takes" appear.
        String base = scoped
                ? getString(R.string.search_count, out.size() - conv, total)
                : getString(total == 1 ? R.string.take_count_one
                        : R.string.take_count, total);
        String nextSubtitle = base + "  •  " + sortLabel(sort)
                + (conv > 0 ? "  •  " + getString(R.string.conv_active, conv)
                        : "");
        if (!nextSubtitle.equals(lastSubtitleText)) {
            boolean shouldFadeSub = lastSubtitleText != null && subtitle.isLaidOut();
            lastSubtitleText = nextSubtitle;
            subtitle.setText(nextSubtitle);
            if (shouldFadeSub) {
                subtitle.animate().cancel();
                subtitle.setAlpha(0.6f);
                subtitle.animate()
                        .alpha(1f)
                        .setDuration(160L)
                        .setInterpolator(PressAnim.SMOOTH_OUT)
                        .start();
            }
        }

        boolean empty = out.isEmpty();
        if (empty) {
            if (total == 0) {
                emptyTitle.setText(R.string.library_empty_title);
                emptySub.setText(R.string.library_empty_sub);
            } else {
                emptyTitle.setText(R.string.no_matches);
                emptySub.setText(query.isEmpty()
                        ? getString(R.string.no_matches_sub, "")
                        : getString(R.string.no_matches_sub, query));
            }
        }
        updateEmptyStateVisibility(empty, deferEmptyClear ? applyListState : null);
        paintSelectionBar();
        if (getContext() != null && libraryAdContainer != null) {
            AdMobManager ads = AdMobManager.get(getContext());
            boolean hideForUi = selectionMode || isSearchOpen();
            if (!hideForUi && getActivity() != null
                    && !ads.isLibraryAdLoaded() && !ads.isLibraryAdLoading()) {
                ads.bindLibraryAd(requireActivity(), libraryAdContainer, false);
            } else {
                ads.updateLibraryAdVisibility(libraryAdContainer, hideForUi);
            }
        }
    }

    private void updateEmptyStateVisibility(boolean empty, Runnable onListHidden) {
        if (list == null || emptyState == null) return;
        boolean animate = lastEmptyState != null && lastEmptyState != empty
                && getView() != null && getView().isLaidOut()
                && PressAnim.areAnimatorsEnabled(getContext());
        lastEmptyState = empty;
        final int token = ++emptySwapToken;
        list.animate().withEndAction(null).cancel();
        emptyState.animate().withEndAction(null).cancel();
        if (!animate) {
            list.setAlpha(1f);
            list.setVisibility(empty ? View.GONE : View.VISIBLE);
            emptyState.setAlpha(1f);
            emptyState.setTranslationY(0f);
            emptyState.setVisibility(empty ? View.VISIBLE : View.GONE);
            return;
        }
        if (empty) {
            Runnable showEmpty = () -> {
                if (token != emptySwapToken || emptyState == null) return;
                emptyState.setAlpha(0f);
                emptyState.setTranslationY(dp(8f));
                emptyState.setVisibility(View.VISIBLE);
                emptyState.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(180L)
                        .setInterpolator(PressAnim.SMOOTH_OUT)
                        .start();
            };
            if (list.getVisibility() == View.VISIBLE) {
                list.animate()
                        .alpha(0f)
                        .setDuration(110L)
                        .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                        .withEndAction(() -> {
                            if (token != emptySwapToken || list == null) return;
                            if (onListHidden != null) onListHidden.run();
                            list.setVisibility(View.GONE);
                            list.setAlpha(1f);
                            showEmpty.run();
                        })
                        .start();
            } else {
                if (onListHidden != null) onListHidden.run();
                list.setVisibility(View.GONE);
                list.setAlpha(1f);
                showEmpty.run();
            }
        } else {
            Runnable showList = () -> {
                if (token != emptySwapToken || list == null) return;
                list.setAlpha(0f);
                list.setVisibility(View.VISIBLE);
                list.animate()
                        .alpha(1f)
                        .setDuration(180L)
                        .setInterpolator(PressAnim.SMOOTH_OUT)
                        .start();
            };
            if (emptyState.getVisibility() == View.VISIBLE) {
                emptyState.animate()
                        .alpha(0f)
                        .setDuration(110L)
                        .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                        .withEndAction(() -> {
                            if (token != emptySwapToken || emptyState == null) return;
                            emptyState.setVisibility(View.GONE);
                            emptyState.setAlpha(1f);
                            emptyState.setTranslationY(0f);
                            showList.run();
                        })
                        .start();
            } else {
                emptyState.setVisibility(View.GONE);
                emptyState.setAlpha(1f);
                emptyState.setTranslationY(0f);
                showList.run();
            }
        }
    }

    /**
     * Coalesced full rebind for structural job changes. Back-to-back dataset
     * swaps (appear → progress → disappear) must never stack overlapping
     * layout passes, so requests inside the window collapse into one.
     */
    private long lastStructuralMs = 0;
    /** Structural refresh with no debounce, for completion/cancellation. */
    private void refreshImmediate() {
        structuralPending = false;
        lastStructuralMs = SystemClock.elapsedRealtime();
        if (isAdded() && getView() != null) refresh();
    }

    private boolean structuralPending = false;
    private static final long STRUCTURAL_MIN_GAP_MS = 500;

    private void requestStructuralRefresh() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastStructuralMs < STRUCTURAL_MIN_GAP_MS) {
            if (structuralPending) return;
            structuralPending = true;
            long wait = STRUCTURAL_MIN_GAP_MS - (now - lastStructuralMs);
            handler.postDelayed(() -> {
                structuralPending = false;
                lastStructuralMs = SystemClock.elapsedRealtime();
                if (isAdded() && getView() != null) refresh();
            }, wait);
            return;
        }
        lastStructuralMs = now;
        refresh();
    }

    /**
     * Whether a row (finished take or converting card) survives the active
     * filter chip and search query. Converting cards carry the job title in
     * {@code title} and the target container in {@code format}, so the same
     * predicate applies to both.
     */
    private boolean passesFilter(Take t, long now) {
        switch (filter) {
            case FAV: if (!t.favorite) return false; break;
            case DAY: if (now - t.timestamp > 24L * 3600_000L) return false; break;
            case WEEK: if (now - t.timestamp > 7L * 24 * 3600_000L) return false; break;
            case SHORT: if (t.durationMs >= 5L * 60_000L) return false; break;
            case WAV:
                if (t.format == null
                        || !t.format.toUpperCase(Locale.US)
                        .startsWith("WAV")) return false;
                break;
            case FLAC:
                if (!"FLAC".equalsIgnoreCase(t.format)) return false;
                break;
            case OPUS:
                if (!"OPUS".equalsIgnoreCase(t.format)) return false;
                break;
            case AMR:
                if (t.format == null
                        || !t.format.toUpperCase(Locale.US)
                        .startsWith("AMR")) return false;
                break;
            case M4A: if (!"M4A".equalsIgnoreCase(t.format)) return false; break;
            default: break;
        }
        if (!query.isEmpty() && (t.title == null
                || !t.title.toLowerCase(Locale.getDefault()).contains(query))) return false;
        return true;
    }

    /**
     * Synthetic cards for active background conversions. They are never
     * persisted (no Room row, stable negative ids) and always pin above
     * finished takes so conversions are visible at a glance.
     */
    private List<Take> convertingCards() {
        List<Take> cards = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (ConversionJob job : ConversionJobs.active()) {
            String target;
            try {
                target = TakeSaver.labelFor(
                        RecordPreset.of(job.presetId),
                        SaveFormat.of(job.formatId));
            } catch (Exception e) {
                target = "";
            }
            String size;
            try {
                size = job.rawBytes > 0L ? Dsp.sizeLabel(job.rawBytes) : "";
            } catch (Exception e) {
                size = "";
            }
            Take t = new Take(job.takeId(), job.title, job.durationMs, now,
                    size, target, false, "");
            t.converting = true;
            t.convProgress = Math.max(0, Math.min(100, job.progress));
            t.convFormat = target;
            t.convJobId = job.jobId;
            t.convRawPath = job.rawPath;
            t.dateLabel = getString(R.string.conv_card_status, target,
                    t.convProgress);
            ConversionJobs.noteTakeRaw(t.id, job.rawPath);
            cards.add(t);
        }
        return cards;
    }

    /** Jumps to the top where active-conversion cards live. */
    private void scrollToConversions() {
        try {
            if (list != null) list.scrollToPosition(0);
        } catch (Exception ignored) {}
    }

    // ---- selection ----

    private void setSelectionFabVisibility(boolean active) {
        Activity host = getActivity();
        if (host instanceof MainActivity) {
            ((MainActivity) host).setLibrarySelectionActive(active);
        }
    }

    private void enterSelection(Take take) {
        if (take.converting) return; // converting takes cannot be selected
        selectionMode = true;
        setSelectionFabVisibility(true);
        selection.add(take.id);
        adapter.collapseAll();
        adapter.setSelection(selection, true);
        paintSelectionBar();
        if (getContext() != null && libraryAdContainer != null) {
            AdMobManager.get(getContext()).updateLibraryAdVisibility(libraryAdContainer, true);
        }
    }

    private void exitSelection() {
        selectionMode = false;
        setSelectionFabVisibility(false);
        selection.clear();
        adapter.setSelection(selection, false);
        paintSelectionBar();
        if (getContext() != null && libraryAdContainer != null) {
            AdMobManager ads = AdMobManager.get(getContext());
            boolean hideForUi = isSearchOpen();
            if (!hideForUi && getActivity() != null
                    && !ads.isLibraryAdLoaded() && !ads.isLibraryAdLoading()) {
                ads.bindLibraryAd(requireActivity(), libraryAdContainer, false);
            } else {
                ads.updateLibraryAdVisibility(libraryAdContainer, hideForUi);
            }
        }
    }

    private void toggleSelection(Take take) {
        if (take.converting) return; // converting takes cannot be selected
        if (selection.contains(take.id)) selection.remove(take.id);
        else selection.add(take.id);
        if (selection.isEmpty()) {
            exitSelection();
            return;
        }
        // setSelection rebinds on content change, so the tapped card (and only
        // the tapped card) animates — badges, border and shrink together.
        adapter.setSelection(selection, true);
        paintSelectionBar();
    }

    private void toggleSelectAll() {
        // AUDIT-3-03 fix: exclude active converting cards (`t.converting`),
        // matching `enterSelection` and `toggleSelection`. Including them
        // made the count comparison never true and selected a card that
        // refuses selection.
        List<Take> selectable = new ArrayList<>();
        for (Take t : visible) {
            if (!t.converting) selectable.add(t);
        }
        boolean allSel = !selectable.isEmpty()
                && selection.size() == selectable.size();
        selection.clear();
        if (!allSel) {
            for (Take t : selectable) selection.add(t.id);
        }
        if (selection.isEmpty()) {
            exitSelection();
            return;
        }
        adapter.setSelection(selection, true);
        paintSelectionBar();
    }

    private void paintSelectionBar() {
        boolean showSel = selectionMode;
        if (showSel != headerInSelection) {
            headerInSelection = showSel;
            final int token = ++headerSwapToken;
            final View outgoing = showSel ? normalHeader : selectionBar;
            final View incoming = showSel ? selectionBar : normalHeader;
            final float slidePx = dp(6f);
            final float outDy = showSel ? -slidePx : slidePx;
            final float inStartDy = showSel ? slidePx : -slidePx;

            outgoing.animate().cancel();
            incoming.animate().cancel();
            if (outgoing.getVisibility() == View.VISIBLE && getView() != null
                    && getView().isLaidOut()) {
                outgoing.animate()
                        .alpha(0f)
                        .translationY(outDy)
                        .setDuration(100L)
                        .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                        .withEndAction(() -> {
                            if (token != headerSwapToken) return;
                            outgoing.setVisibility(View.GONE);
                            outgoing.setAlpha(1f);
                            outgoing.setTranslationY(0f);
                            incoming.setVisibility(View.VISIBLE);
                            incoming.setAlpha(0f);
                            incoming.setTranslationY(inStartDy);
                            incoming.animate()
                                    .alpha(1f)
                                    .translationY(0f)
                                    .setDuration(180L)
                                    .setInterpolator(PressAnim.SMOOTH_OUT)
                                    .start();
                        })
                        .start();
            } else {
                outgoing.setVisibility(View.GONE);
                outgoing.setAlpha(1f);
                outgoing.setTranslationY(0f);
                incoming.setVisibility(View.VISIBLE);
                incoming.setAlpha(1f);
                incoming.setTranslationY(0f);
            }
        }
        if (!selectionMode) {
            lastSelectionCount = -1;
            return;
        }
        int count = selection.size();
        selCount.setText(getString(R.string.selected_count, count));
        if (count != lastSelectionCount) {
            lastSelectionCount = count;
            selCount.animate().cancel();
            selCount.setScaleX(0.94f);
            selCount.setScaleY(0.94f);
            selCount.animate()
                    .scaleX(1f).scaleY(1f)
                    .setDuration(160L)
                    .setInterpolator(PressAnim.SMOOTH_OUT)
                    .start();
        }
        boolean hasFile = false;
        for (Take t : TakesRepository.all()) {
            if (selection.contains(t.id) && t.hasFile()) {
                hasFile = true;
                break;
            }
        }
        float targetExportAlpha = hasFile ? 1f : 0.35f;
        float targetDeleteAlpha = selection.isEmpty() ? 0.35f : 1f;
        selExport.setClickable(hasFile);
        if (selExport.isLaidOut()) {
            selExport.animate().cancel();
            selExport.animate().alpha(targetExportAlpha)
                    .setDuration(150L).setInterpolator(PressAnim.SMOOTH_OUT).start();
            selDelete.animate().cancel();
            selDelete.animate().alpha(targetDeleteAlpha)
                    .setDuration(150L).setInterpolator(PressAnim.SMOOTH_OUT).start();
        } else {
            selExport.setAlpha(targetExportAlpha);
            selDelete.setAlpha(targetDeleteAlpha);
        }
    }

    // ---- playback (silent: no popups) ----

    @Override
    public void onPlay(Take take) {
        if (selectionMode) {
            toggleSelection(take);
            return;
        }
        boolean pausingCurrent = (playingId == take.id && !playPaused);
        if (!pausingCurrent && isStudioActivelyRecording()) {
            showCannotPlayWhileRecordingToast();
            return;
        }
        // Focus is acquired inside startRawPreview()/startPlayback(), AFTER
        // stopPlayback(): acquiring here and then stopping releases the focus
        // before the new player ever starts. The toggle branches below are
        // pause/resume of an already-focused player.
        if (take.converting) {
            startRawPreview(take);
            return;
        }
        if (playingId == take.id) {
            adapter.expandDirectIfNeeded(list, take.id);
            if (playPaused) resumePlayback();
            else pausePlayback();
            return;
        }
        // Long takes resume where they stopped; short ones restart.
        long resume = take.lastPositionMs;
        if (resume < 10_000 || resume > take.durationMs - 10_000) resume = 0;
        startPlayback(take, resume);
    }

    /**
     * Previews the stored raw of a take that is still converting. The final
     * file does not exist yet; the raw is a valid float WAV and plays
     * straight through AudioTrack.
     */
    private void startRawPreview(Take take) {
        startRawPreview(take, 0L, false);
    }

    private void startRawPreview(Take take, long startPosMs, boolean startPaused) {
        if (startPosMs == 0L && !startPaused && playingId == take.id && rawMode) {
            adapter.expandDirectIfNeeded(list, take.id);
            if (playPaused) resumePlayback();
            else pausePlayback();
            return;
        }
        if (!startPaused && isStudioActivelyRecording()) {
            showCannotPlayWhileRecordingToast();
            return;
        }
        stopPlayback();
        if (!startPaused && !acquirePlaybackFocus()) {
            snackText(getString(R.string.playback_busy));
            return;
        }
        final int gen = ++rawPreviewGen;
        final long id = take.id;
        final String rawPath = take.convRawPath;
        final String convFmt = take.convFormat;
        libIoExec.execute(() -> {
            RawFloatPlayer created = null;
            try {
                File raw = rawPath != null ? new File(rawPath) : null;
                if (raw != null && raw.exists()) {
                    created = new RawFloatPlayer(raw, completed -> handler.post(() -> {
                        // Pause/seek completions report completed=false: only a real
                        // end-of-stream should snap the scrubber and tear down.
                        if (!completed || !isAdded()) return;
                        if (playingId == id && rawMode) {
                            Take t = findVisible(id);
                            if (t != null) {
                                adapter.paintProgress(list, id, t.durationMs);
                            }
                            stopPlayback();
                            refresh();
                        }
                    }));
                }
            } catch (Exception ignored) {
                created = null;
            }
            final RawFloatPlayer readyPlayer = created;
            handler.post(() -> {
                if (!isAdded() || !isResumed() || gen != rawPreviewGen) {
                    if (readyPlayer != null) {
                        try {
                            readyPlayer.stop();
                        } catch (Exception ignored) {}
                    }
                    if (playingId == -1 && rawPlayer == null && player == null) {
                        releasePlaybackFocus();
                    }
                    return;
                }
                if (readyPlayer == null) {
                    rawPlayer = null;
                    releasePlaybackFocus();
                    snackText(getString(R.string.edit_no_audio));
                    return;
                }
                if (!startPaused && isStudioActivelyRecording()) {
                    try {
                        readyPlayer.stop();
                    } catch (Exception ignored) {}
                    releasePlaybackFocus();
                    showCannotPlayWhileRecordingToast();
                    return;
                }
                rawPlayer = readyPlayer;
                rawMode = true;
                playingId = id;
                long clampedPos = Math.max(0L, Math.min(startPosMs, take.durationMs));
                if (clampedPos > 0L) {
                    rawPlayer.seekToMs(clampedPos);
                }
                if (startPaused) {
                    playPaused = true;
                    adapter.setProgress(list, id, clampedPos);
                    adapter.expandDirectIfNeeded(list, id);
                    adapter.paintPlayState(list, playingId, true);
                } else {
                    playPaused = false;
                    adapter.setProgress(list, id, clampedPos);
                    adapter.expandDirectIfNeeded(list, id);
                    adapter.paintPlayState(list, playingId, false);
                    notifyLibraryPlaybackStarted();
                    rawPlayer.play();
                    AdMobManager.get(requireContext()).setLibraryAudioPlaybackActive(true);
                    AdMobManager.get(requireContext()).updateLibraryAdVisibility(libraryAdContainer, selectionMode || isSearchOpen());
                    handler.post(progressTick);
                    if (startPosMs == 0L) {
                        snackText(getString(R.string.conv_preview_hint, convFmt));
                    }
                }
            });
        });
    }

    private Take findVisible(long id) {
        for (Take t : visible) {
            if (t.id == id) return t;
        }
        return null;
    }

    private void maybeRestorePlayback() {
        if (restoredPlayingId == -1L || !isAdded() || !isResumed() || getView() == null) return;
        if (!TakesRepository.isReady()) return;
        if (playingId != -1 || player != null || rawPlayer != null) {
            restoredPlayingId = -1L;
            return;
        }
        long targetId = restoredPlayingId;
        boolean targetPaused = restoredPlayPaused;
        long targetPosMs = restoredPlayPosMs;
        restoredPlayingId = -1L;
        restoredPlayPaused = false;
        restoredPlayPosMs = 0L;
        Take take = TakesRepository.find(targetId);
        if (take == null) take = findVisible(targetId);
        if (take == null) return;
        if (take.converting) {
            if (!targetPaused && isStudioActivelyRecording()) return;
            startRawPreview(take, targetPosMs, targetPaused);
            return;
        }
        if (!take.hasFile()) return;
        if (!targetPaused && isStudioActivelyRecording()) return;
        startPlayback(take, targetPosMs, targetPaused);
    }

    private long currentPlaybackPositionMs() {
        if (playingId == -1) return 0L;
        if (rawMode) {
            return rawPlayer != null ? Math.max(0L, rawPlayer.positionMs()) : 0L;
        }
        if (simMode) {
            return simPosition();
        }
        if (player != null) {
            try {
                return Math.max(0L, player.getCurrentPosition());
            } catch (Exception ignored) {}
        }
        Take t = TakesRepository.find(playingId);
        return t != null ? Math.max(0L, t.lastPositionMs) : 0L;
    }

    private void startPlayback(Take take, long startPos) {
        startPlayback(take, startPos, false);
    }

    private void startPlayback(Take take, long startPos, boolean startPaused) {
        if (!startPaused && isStudioActivelyRecording()) {
            showCannotPlayWhileRecordingToast();
            return;
        }
        stopPlayback();
        wasPlayingBeforeBackground = false;
        if (take.hasFile()) {
            if (!startPaused && !acquirePlaybackFocus()) {
                snackText(getString(R.string.playback_busy));
                return;
            }
            try {
                MediaPlayer p = new MediaPlayer();
                player = p;
                p.setDataSource(take.filePath);
                // Async prepare: the synchronous call blocks the UI for files
                // on removable/slow storage (ANR).
                p.setOnErrorListener((mp, what, extra) -> {
                    if (player != mp || !isAdded()) return true;
                    snackText(getString(R.string.couldnt_play));
                    stopPlayback();
                    return true;
                });
                final long id = take.id;
                final boolean[] started = {false};
                p.setOnPreparedListener(mp -> {
                    if (player != mp) return;
                    if (!isResumed()) {
                        stopPlayback();
                        return;
                    }
                    started[0] = true;
                    if (startPos > 0) {
                        try {
                            mp.seekTo((int) Math.min(startPos, mp.getDuration()));
                        } catch (Exception ignored) {}
                    }
                    mp.setOnCompletionListener(done -> {
                        if (adapter.isTracking(id, list)) {
                            try {
                                done.seekTo(0);
                                done.start();
                            } catch (Exception e) {
                                completePlayback(id);
                            }
                        } else {
                            completePlayback(id);
                        }
                    });
                    if (startPaused) {
                        simMode = false;
                        playingId = id;
                        playPaused = true;
                        long clampedPos = Math.max(0L, Math.min(startPos, mp.getDuration()));
                        if (adapter != null) {
                            adapter.setProgress(list, id, clampedPos);
                            adapter.expandDirectIfNeeded(list, id);
                            adapter.paintPlayState(list, playingId, true);
                        }
                        return;
                    }
                    if (isStudioActivelyRecording()) {
                        stopPlayback();
                        showCannotPlayWhileRecordingToast();
                        return;
                    }
                    notifyLibraryPlaybackStarted();
                    mp.start();
                    simMode = false;
                    finalizePlaybackStart(id, startPos);
                });
                p.prepareAsync();
            } catch (Exception e) {
                stopPlayback();
                return;
            }
            return;
        } else {
            snackText(getString(R.string.no_audio_file));
            return;
        }
    }

    private void finalizePlaybackStart(long takeId, long startPos) {
        playingId = takeId;
        playPaused = false;
        // Drop any stale near-end position so replay starts exactly at startPos
        // instead of snapping to where the last playthrough left off.
        adapter.setProgress(list, takeId, startPos);
        adapter.expandDirectIfNeeded(list, takeId);
        adapter.paintPlayState(list, playingId, false);
        AdMobManager.get(requireContext()).setLibraryAudioPlaybackActive(true);
        AdMobManager.get(requireContext()).updateLibraryAdVisibility(libraryAdContainer, selectionMode || isSearchOpen());
        handler.post(progressTick);
    }

    private void pausePlayback() {
        if (playingId == -1 || playPaused) return;
        persistCurrentPosition();
        if (rawMode && rawPlayer != null) {
            try {
                rawPlayer.pause();
            } catch (Exception ignored) {}
        } else if (!simMode && player != null) {
            try {
                player.pause();
            } catch (Exception ignored) {}
        } else {
            simBase = simPosition();
        }
        playPaused = true;
        if (getContext() != null) {
            AdMobManager.get(getContext()).setLibraryAudioPlaybackActive(false);
            AdMobManager.get(getContext()).updateLibraryAdVisibility(libraryAdContainer, selectionMode || isSearchOpen());
        }
        adapter.paintPlayState(list, playingId, true);
        handler.removeCallbacks(progressTick);
        releasePlaybackFocus();
    }

    private void resumePlayback() {
        if (playingId == -1 || !playPaused) return;
        if (isStudioActivelyRecording()) {
            showCannotPlayWhileRecordingToast();
            return;
        }
        if (!simMode && !acquirePlaybackFocus()) {
            snackText(getString(R.string.playback_busy));
            return;
        }
        notifyLibraryPlaybackStarted();
        if (rawMode && rawPlayer != null) {
            try {
                rawPlayer.play();
            } catch (Exception ignored) {}
        } else if (!simMode && player != null) {
            try {
                player.start();
            } catch (Exception ignored) {}
        } else {
            simStartedAt = SystemClock.elapsedRealtime();
        }
        playPaused = false;
        if (getContext() != null) {
            AdMobManager.get(getContext()).setLibraryAudioPlaybackActive(true);
            AdMobManager.get(getContext()).updateLibraryAdVisibility(libraryAdContainer, selectionMode || isSearchOpen());
        }
        adapter.paintPlayState(list, playingId, false);
        handler.post(progressTick);
    }

    private void pauseForBackground() {
        rawPreviewGen++;
        if (playingId != -1 && !playPaused) {
            wasPlayingBeforeBackground = true;
            pausePlayback();
        } else if (playingId == -1 && player != null) {
            wasPlayingBeforeBackground = false;
            stopPlayback();
        } else {
            wasPlayingBeforeBackground = false;
        }
    }

    private void completePlayback(long id) {
        if (playingId != id) return;
        // Land the scrubber exactly on the end first so progress visibly
        // reaches 100% instead of stopping one tick short.
        Take t = TakesRepository.find(id);
        if (t != null) adapter.paintProgress(list, id, t.durationMs);
        stopPlayback(); // single UI update; rebind already restores scrubber + icon
        // Finished: next play starts over instead of resuming the tail.
        TakesRepository.updatePosition(id, 0);
    }

    private void stopPlayback() {
        rawPreviewGen++;
        persistCurrentPosition();
        handler.removeCallbacks(progressTick);
        playingId = -1;
        playPaused = false;
        rawMode = false;
        if (getContext() != null) {
            AdMobManager.get(getContext()).setLibraryAudioPlaybackActive(false);
            AdMobManager.get(getContext()).updateLibraryAdVisibility(libraryAdContainer, selectionMode || isSearchOpen());
        }
        if (rawPlayer != null) {
            try {
                rawPlayer.stop();
            } catch (Exception ignored) {}
            rawPlayer = null;
        }
        if (adapter != null) adapter.paintPlayState(list, -1, false);
        if (player != null) {
            try {
                player.stop();
            } catch (Exception ignored) {}
            try {
                player.release();
            } catch (Exception ignored) {}
            player = null;
        }
        releasePlaybackFocus();
    }

    private long simPosition() {
        Take t = TakesRepository.find(playingId);
        long pos = simBase + (SystemClock.elapsedRealtime() - simStartedAt);
        return t == null ? pos : Math.min(pos, t.durationMs);
    }

    /** Persists where the current take stopped (pause / switch / exit). */
    private void persistCurrentPosition() {
        if (playingId == -1) return;
        if (rawMode) return; // converting rows have no stored position
        long pos;
        if (simMode) {
            pos = simPosition();
        } else if (player != null) {
            try {
                pos = player.getCurrentPosition();
            } catch (Exception e) {
                return;
            }
        } else {
            return;
        }
        TakesRepository.updatePosition(playingId, pos);
    }

    private final Runnable progressTick = new Runnable() {
        @Override
        public void run() {
            if (playingId == -1 || playPaused || getView() == null) return;
            if (rawMode) {
                Take t = findVisible(playingId);
                if (t == null || rawPlayer == null) {
                    stopPlayback();
                    return;
                }
                long pos = rawPlayer.positionMs();
                if (pos >= t.durationMs) {
                    if (adapter.isTracking(playingId, list)) {
                        rawPlayer.seekToMs(0);
                        adapter.paintProgress(list, playingId, 0);
                        handler.postDelayed(this, PROGRESS_MS);
                        return;
                    }
                    completeRawPreview(playingId);
                    return;
                }
                adapter.paintProgress(list, playingId, pos);
                handler.postDelayed(this, PROGRESS_MS);
                return;
            }
            Take t = TakesRepository.find(playingId);
            if (t == null) {
                stopPlayback();
                return;
            }
            long pos;
            if (simMode) {
                pos = simPosition();
                if (pos >= t.durationMs) {
                    // Loop while the user is still scrubbing; otherwise finish.
                    if (adapter.isTracking(playingId, list)) {
                        simBase = 0;
                        simStartedAt = SystemClock.elapsedRealtime();
                        adapter.paintProgress(list, playingId, 0);
                        handler.postDelayed(this, PROGRESS_MS);
                        return;
                    }
                    completePlayback(playingId);
                    return;
                }
            } else if (player != null) {
                try {
                    pos = player.getCurrentPosition();
                } catch (Exception e) {
                    return;
                }
            } else {
                return;
            }
            adapter.paintProgress(list, playingId, pos);
            handler.postDelayed(this, PROGRESS_MS);
        }
    };

    private void completeRawPreview(long id) {
        if (playingId != id) return;
        Take t = findVisible(id);
        if (t != null) adapter.paintProgress(list, id, t.durationMs);
        stopPlayback();
        refresh();
    }

    @Override
    public void onSeek(Take take, long posMs) {
        TakesRepository.updatePosition(take.id, posMs);
        if (playingId == take.id && !playPaused) {
            if (rawMode && rawPlayer != null) {
                try {
                    rawPlayer.seekToMs(posMs);
                } catch (Exception ignored) {}
            } else if (!simMode && player != null) {
                try {
                    player.seekTo((int) posMs);
                } catch (Exception ignored) {}
            } else if (simMode) {
                simBase = Math.min(posMs, take.durationMs);
                simStartedAt = SystemClock.elapsedRealtime();
            }
        } else if (playingId == take.id) {
            if (rawMode && rawPlayer != null) {
                try {
                    rawPlayer.seekToMs(posMs);
                } catch (Exception ignored) {}
            } else if (!simMode && player != null) {
                try {
                    player.seekTo((int) posMs);
                } catch (Exception ignored) {}
            } else {
                simBase = Math.min(posMs, take.durationMs);
            }
            adapter.paintProgress(list, take.id, posMs);
        } else {
            if (take.converting) {
                startRawPreview(take);
                if (posMs > 0 && rawPlayer != null) {
                    try {
                        rawPlayer.seekToMs(posMs);
                    } catch (Exception ignored) {}
                }
            } else {
                startPlayback(take, posMs);
            }
        }
    }

    // ---- card actions ----

    @Override
    public void onCardClick(Take take) {
        if (selectionMode) {
            toggleSelection(take);
            return;
        }
        // In-place expand, no list rebind -> no flicker.
        adapter.toggleExpandedDirect(list, take.id);
    }

    @Override
    public void onCardLongPress(Take take) {
        if (take.converting) return;
        if (!selectionMode) enterSelection(take);
    }

    @Override
    public void onFavorite(Take take) {
        if (take.converting) return;
        if (selectionMode) {
            toggleSelection(take);
            return;
        }
        TakesRepository.toggleFavorite(take.id);
        if (filter == Filter.FAV && !take.favorite) {
            refresh(); // item leaves the Favorites filter
        } else {
            // Paint only the heart, no rebind -> no flicker, pop animation survives.
            adapter.paintFavorite(list, take.id, take.favorite);
        }
    }

    @Override
    public void onRename(Take take) {
        if (take == null || !isAdded()) return;
        showRenameDialog(take, null);
    }

    private void maybeRestoreRenameDialog() {
        if (pendingRenameTakeId == -1L || !isAdded() || !isResumed() || getView() == null) return;
        if (activeRenameDialog != null && activeRenameDialog.isShowing()) return;
        if (!TakesRepository.isReady()) return;
        long targetId = pendingRenameTakeId;
        String draft = pendingRenameDraft;
        Take take = TakesRepository.find(targetId);
        if (take == null) {
            take = findVisible(targetId);
        }
        if (take == null) {
            for (Take c : convertingCards()) {
                if (c != null && c.id == targetId) {
                    take = c;
                    break;
                }
            }
        }
        if (take == null) {
            pendingRenameTakeId = -1L;
            pendingRenameDraft = null;
            return;
        }
        showRenameDialog(take, draft);
    }

    private void showRenameDialog(Take take, @Nullable String restoredDraft) {
        if (take == null || !isAdded()) return;
        if (activeRenameDialog != null) {
            try {
                activeRenameDialog.dismiss();
            } catch (Exception ignored) {}
            activeRenameDialog = null;
        }
        final String originalTitle = take.title != null ? take.title : "";
        final String startText = restoredDraft != null ? restoredDraft : originalTitle;
        pendingRenameTakeId = take.id;
        pendingRenameDraft = startText;

        Context ctx = requireContext();
        Dialog dialog = new Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_input, null);
        dialog.setContentView(root);

        ((TextView) root.findViewById(R.id.dialogTitle)).setText(
                getString(R.string.rename_title));
        EditText input = root.findViewById(R.id.dialogInput);
        TextView error = root.findViewById(R.id.dialogError);
        input.setText(startText);
        input.setHint(ctx.getString(R.string.rename_hint));
        try {
            input.setSelection(input.getText().length());
        } catch (Exception ignored) {}
        input.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {}

            @Override
            public void afterTextChanged(Editable s) {
                if (pendingRenameTakeId == take.id) {
                    pendingRenameDraft = s != null ? s.toString() : "";
                }
                if (error.getVisibility() == View.VISIBLE) {
                    error.setVisibility(View.GONE);
                }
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

        Runnable hideIme = () -> {
            try {
                InputMethodManager imm = (InputMethodManager)
                        ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null && input.getWindowToken() != null) {
                    imm.hideSoftInputFromWindow(input.getWindowToken(), 0);
                }
            } catch (Exception ignored) {}
        };
        cancel.setOnClickListener(v -> {
            hideIme.run();
            pendingRenameTakeId = -1L;
            pendingRenameDraft = null;
            if (activeRenameDialog == dialog) activeRenameDialog = null;
            dialog.dismiss();
        });
        dialog.setOnCancelListener(d -> {
            pendingRenameTakeId = -1L;
            pendingRenameDraft = null;
            if (activeRenameDialog == dialog) activeRenameDialog = null;
        });
        save.setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            if (text.isEmpty()) {
                String errMsg = ctx.getString(R.string.rename_empty_error);
                boolean wasVisible = error.getVisibility() == View.VISIBLE;
                error.setText(errMsg);
                error.setVisibility(View.VISIBLE);
                if (wasVisible) error.announceForAccessibility(errMsg);
                return;
            }
            if (text.equals(originalTitle.trim())) {
                String errMsg = ctx.getString(R.string.rename_same_error);
                boolean wasVisible = error.getVisibility() == View.VISIBLE;
                error.setText(errMsg);
                error.setVisibility(View.VISIBLE);
                if (wasVisible) error.announceForAccessibility(errMsg);
                return;
            }
            hideIme.run();
            pendingRenameTakeId = -1L;
            pendingRenameDraft = null;
            if (activeRenameDialog == dialog) activeRenameDialog = null;
            dialog.dismiss();
            applyTakeRename(take, text);
        });

        activeRenameDialog = dialog;
        OptionsSheet.setAnchorView(getView());
        OptionsSheet.styleAsCentered(dialog);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                            | android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dialog.show();
        input.post(() -> {
            input.requestFocus();
            try {
                InputMethodManager imm = (InputMethodManager)
                        ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
            } catch (Exception ignored) {}
        });
    }

    private void applyTakeRename(Take take, String text) {
        // A converting card can finish while this modal input is open. Capture
        // only identifiers in the dialog callback: if the job is still active
        // the helper updates it, and if it already finished the helper renames
        // the completed take instead of silently dropping the new name.
        try {
            String clean = text != null ? text.trim() : "";
            if (take.converting || take.id < 0) {
                final String jobId = take.convJobId;
                final long takeId = take.id;
                final String rawPath = take.convRawPath;
                libIoExec.execute(() -> {
                    String applied = "";
                    Long doneId = null;
                    try {
                        applied = ConversionJobs.renameConvertingOrCompleted(
                                jobId, takeId, rawPath, clean);
                        if (!applied.isEmpty()) {
                            doneId = ConversionJobs.completedTakeIdForRaw(rawPath);
                        }
                    } catch (Exception ignored) {
                        applied = "";
                    }
                    final String finalApplied = applied;
                    final Long finalDoneId = doneId;
                    handler.post(() -> {
                        if (!isAdded()) return;
                        if (finalApplied.isEmpty()) {
                            OptionsSheet.setAnchorView(getView());
                            OptionsSheet.showResult(requireContext(), false,
                                    getString(R.string.rename_failed_title),
                                    getString(R.string.rename_failed_msg));
                            return;
                        }
                        notifyTakeRenamed(takeId, finalApplied);
                        if (finalDoneId != null && finalDoneId > 0) {
                            notifyTakeRenamed(finalDoneId, finalApplied);
                        }
                        refreshImmediate();
                        OptionsSheet.setAnchorView(getView());
                        OptionsSheet.showTopPopup(requireContext(),
                                getString(R.string.library_take_renamed));
                    });
                });
                return;
            }
            final long takeId = take.id;
            libIoExec.execute(() -> {
                boolean ok = true;
                try {
                    TakesRepository.rename(takeId, clean);
                } catch (Exception e) {
                    ok = false;
                }
                final boolean success = ok;
                handler.post(() -> {
                    if (!isAdded()) return;
                    if (success) {
                        if (!clean.isEmpty()) {
                            notifyTakeRenamed(takeId, clean);
                        }
                        refresh();
                        OptionsSheet.setAnchorView(getView());
                        OptionsSheet.showTopPopup(requireContext(),
                                getString(R.string.library_take_renamed));
                    } else {
                        OptionsSheet.setAnchorView(getView());
                        OptionsSheet.showResult(requireContext(), false,
                                getString(R.string.rename_failed_title),
                                getString(R.string.rename_failed_msg));
                    }
                });
            });
        } catch (Exception e) {
            OptionsSheet.setAnchorView(getView());
            OptionsSheet.showResult(requireContext(), false,
                    getString(R.string.rename_failed_title),
                    getString(R.string.rename_failed_msg));
        }
    }

    @Override
    public void onExport(Take take) {
        if (selectionMode) {
            toggleSelection(take);
            return;
        }
        if (take.converting) {
            showConvertingShareWarning(take);
            return;
        }
        if (!take.hasFile()) return;
        showSingleExportOptions(take);
    }

    /**
     * The finished file is not ready, so sharing is blocked — but the stored
     * raw can be shared instead, with a live look at where the conversion
     * stands and where to watch it.
     */
    private void showConvertingShareWarning(Take take) {
        if (!isAdded() || take == null) return;
        if (activeConvertingShareListener != null) {
            try {
                ConversionJobs.removeListener(activeConvertingShareListener);
            } catch (Exception ignored) {}
            activeConvertingShareListener = null;
        }
        if (activeConvertingShareDialog != null) {
            try {
                activeConvertingShareDialog.dismiss();
            } catch (Exception ignored) {}
            activeConvertingShareDialog = null;
        }
        dismissActiveTransientModal();
        clearTransientModalFlags();
        convShareTakeId = take.id;
        ConversionJob job = ConversionJobs.forTakeId(take.id);
        File raw = take.convRawPath != null ? new File(take.convRawPath) : null;
        Dialog dialog = new Dialog(requireContext(),
                R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(requireContext())
                .inflate(R.layout.dialog_progress, null);
        dialog.setContentView(root);
        TextView titleView = root.findViewById(R.id.progressTitle);
        TextView msgView = root.findViewById(R.id.progressMessage);
        ProgressBar bar = root.findViewById(R.id.progressBar);
        titleView.setText(R.string.conv_share_title);
        bar.setMax(100);
        Runnable paintWarn = () -> {
            try {
                ConversionJob j = job != null ? ConversionJobs.get(job.jobId)
                        : ConversionJobs.forTakeId(take.id);
                int pct = j != null ? Math.max(0, Math.min(100, j.progress))
                        : take.convProgress;
                bar.setProgress(pct);
                msgView.setText(getString(R.string.conv_share_msg,
                        take.title, take.convFormat, pct));
            } catch (Exception ignored) {}
        };
        paintWarn.run();
        // Live progress inside this dialog, plus the list behind it.
        ConversionJobs.Listener progressPaint = () -> {
            try {
                if (dialog.isShowing()) {
                    handler.post(paintWarn);
                }
            } catch (Exception ignored) {}
        };
        activeConvertingShareDialog = dialog;
        activeTransientModal = dialog;
        activeConvertingShareListener = progressPaint;
        ConversionJobs.addListener(progressPaint);
        LinearLayout buttons = new LinearLayout(requireContext());
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setGravity(android.view.Gravity.CENTER);
        int pad = Math.round(8 * getResources().getDisplayMetrics().density);
        buttons.setPadding(0, pad * 2, 0, 0);
        TextView share = warnButton(getString(R.string.conv_share_wav));
        share.setOnClickListener(v -> {
            try {
                ConversionJobs.removeListener(progressPaint);
            } catch (Exception ignored) {}
            if (activeConvertingShareListener == progressPaint) {
                activeConvertingShareListener = null;
            }
            try {
                dialog.dismiss();
            } catch (Exception ignored) {}
            if (activeConvertingShareDialog == dialog) {
                activeConvertingShareDialog = null;
            }
            if (raw == null || !raw.exists()) {
                snackText(getString(R.string.edit_no_audio));
                return;
            }
            shareRawSnapshot(raw, take);
        });
        TextView viewAll = warnButton(getString(R.string.conv_view_all));
        viewAll.setOnClickListener(v -> {
            try {
                dialog.dismiss();
            } catch (Exception ignored) {}
            // Conversions pin to the top of the library with all filters
            // cleared so every active job is visible.
            query = "";
            rawQuery = "";
            try {
                if (searchInput != null) searchInput.setText("");
            } catch (Exception ignored) {}
            filter = Filter.ALL;
            paintChips();
            refresh();
            scrollToConversions();
        });
        TextView cancel = warnButton(getString(R.string.cancel));
        cancel.setOnClickListener(v -> {
            try {
                dialog.dismiss();
            } catch (Exception ignored) {}
        });
        buttons.addView(share, buttonParams(1f));
        buttons.addView(viewAll, buttonParams(1f));
        buttons.addView(cancel, buttonParams(1f));
        ((ViewGroup) root).addView(buttons);
        dialog.setOnDismissListener(d -> {
            try {
                ConversionJobs.removeListener(progressPaint);
            } catch (Exception ignored) {}
            if (activeConvertingShareListener == progressPaint) {
                activeConvertingShareListener = null;
            }
            if (activeConvertingShareDialog == d) {
                activeConvertingShareDialog = null;
            }
            if (activeTransientModal == d) {
                activeTransientModal = null;
            }
            if (!dismissingForDestroy) {
                convShareTakeId = -1L;
            }
        });
        OptionsSheet.setAnchorView(getView());
        OptionsSheet.styleAsCentered(dialog);
        dialog.show();
    }

    /**
     * Shares a stable copy of a converting take's raw WAV. The raw is deleted
     * as soon as the conversion finishes, so handing its FileProvider URI to
     * another app can race that deletion; a cache copy keeps the share valid.
     */
    private void shareRawSnapshot(File raw, Take take) {
        final Context app = requireContext().getApplicationContext();
        final File dir = new File(app.getCacheDir(), "shared");
        final File copy = new File(dir, "take_" + take.id + ".wav");
        final String rawPath = raw.getAbsolutePath();
        new Thread(() -> {
            boolean ok = false;
            ConversionJobs.beginRawRead(rawPath);
            try {
                if (!dir.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    dir.mkdirs();
                } else {
                    long cutoff = System.currentTimeMillis() - 3600_000L;
                    File[] stale = dir.listFiles();
                    if (stale != null) {
                        for (File f : stale) {
                            if (f != null && f.isFile() && f.lastModified() < cutoff) {
                                //noinspection ResultOfMethodCallIgnored
                                f.delete();
                            }
                        }
                    }
                }
                try (java.io.InputStream in = new FileInputStream(raw);
                     java.io.OutputStream out = new FileOutputStream(copy)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                ok = copy.length() > 0;
            } catch (Exception ignored) {
            } finally {
                ConversionJobs.endRawRead(rawPath);
            }
            final boolean success = ok;
            handler.post(() -> {
                if (!isAdded()) return;
                if (!success) {
                    snackText(getString(R.string.edit_no_audio));
                    return;
                }
                Take wav = new Take(take.id,
                        getString(R.string.share_raw_wav_title_fmt,
                                androidx.core.text.BidiFormatter.getInstance().unicodeWrap(take.title)),
                        take.durationMs, System.currentTimeMillis(),
                        take.sizeLabel, "WAV", false, copy.getAbsolutePath());
                shareFiles(singleton(wav));
            });
        }, "share-raw-copy").start();
    }

    private TextView warnButton(String text) {
        TextView b = new TextView(requireContext());
        b.setText(text);
        b.setTextSize(13);
        b.setGravity(android.view.Gravity.CENTER);
        b.setTextColor(0xFFF2F4F7);
        b.setBackgroundResource(R.drawable.bg_btn_ghost);
        int minH = Math.round(dp(48f));
        b.setMinHeight(minH);
        b.setMinimumHeight(minH);
        int v = Math.round(10 * getResources().getDisplayMetrics().density);
        int h = Math.round(6 * getResources().getDisplayMetrics().density);
        b.setPadding(h, v, h, v);
        b.setSingleLine(true);
        b.setEllipsize(android.text.TextUtils.TruncateAt.END);
        OptionsSheet.applyButtonRole(b);
        PressAnim.applyWithRipple(b, R.drawable.ripple_rounded_16);
        return b;
    }

    private LinearLayout.LayoutParams buttonParams(float weight) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.WRAP_CONTENT, weight);
        int m = Math.round(4 * getResources().getDisplayMetrics().density);
        p.setMargins(m, 0, m, 0);
        return p;
    }

    /** Singular export: Share or Export to another folder (folder picker). */
    private void showSingleExportOptions(Take take) {
        if (take == null || !isAdded() || getView() == null) return;
        dismissActiveTransientModal();
        clearTransientModalFlags();
        exportDialogOpen = true;
        exportDialogTakeId = take.id;
        exportDialogBulk = false;
        List<OptionsSheet.Item> items = new ArrayList<>();
        items.add(OptionsSheet.Item.of(R.drawable.ic_share,
                getString(R.string.export_share), () -> shareFiles(singleton(take))));
        items.add(OptionsSheet.Item.of(R.drawable.ic_folder,
                getString(R.string.export_save), () -> launchFolderPicker(singleton(take))));
        OptionsSheet.setAnchorView(getView());
        Dialog d = OptionsSheet.showOptions(requireContext(), getString(R.string.action_export),
                take.title + "\n" + getString(R.string.export_current_location,
                        currentTakesDirLabel()),
                items);
        activeTransientModal = d;
        d.setOnDismissListener(dialog -> {
            if (activeTransientModal == dialog) activeTransientModal = null;
            if (!dismissingForDestroy) {
                exportDialogOpen = false;
                exportDialogTakeId = -1L;
                exportDialogBulk = false;
            }
        });
    }

    @Override
    public void onEdit(Take take) {
        if (selectionMode) {
            toggleSelection(take);
            return;
        }
        final File src;
        if (take.converting) {
            // Edit from the stored raw: the punch-in copies bytes out, so
            // the running conversion is never invalidated. The negative
            // source id lets the replace flow resolve the original later.
            src = new File(take.convRawPath);
            if (!src.exists()) {
                snackText(getString(R.string.edit_no_audio));
                return;
            }
        } else {
            if (!take.hasFile()) {
                snackText(getString(R.string.edit_no_audio));
                return;
            }
            src = new File(take.filePath);
        }
        Runnable launchEdit = () -> {
            if (!isAdded()) return;
            if (playingId == take.id) stopPlayback();
            startEditFromFile(src, take.id, take.title);
        };
        Activity host = getActivity();
        if (host instanceof MainActivity) {
            ((MainActivity) host).requestEditTakeFromLibrary(take.id, launchEdit);
        } else {
            if (RecordingEngine.get().hasSession()) {
                snackText(getString(R.string.edit_busy));
                return;
            }
            launchEdit.run();
        }
    }

    /**
     * Punch-in edit from any readable source file (a finished take or the
     * stored raw of a converting one). The source is only ever read, so
     * editing can never invalidate a running conversion.
     */
    /** Session channels for an imported file: mono stays mono (BUG-08). */
    private static int sessionChannels(File session) {
        try {
            FormatConverter.WavInfo info =
                    FormatConverter.readFloatWav(session);
            if (info.channels == 1 || info.channels == 2) {
                return info.channels;
            }
        } catch (Exception ignored) {}
        return 2;
    }

    private void startEditFromFile(File src, long sourceId, String sourceTitle) {
        if (openingEdit) return;
        openingEdit = true;
        // A4-02: capture the application context now (we are on the UI
        // thread). The worker below must not call requireContext(): a
        // fragment detached mid-import would otherwise abort after having
        // already written a session file.
        final android.content.Context appCtx =
                requireContext().getApplicationContext();
        // Resolve the persistent 32-bit float master and probe its WAV header
        // off the main thread so large takes never stall the UI.
        final long immutableRecordingId =
                ConversionJobs.resolveRecordingId(sourceId);
        libIoExec.execute(() -> {
            final File floatSrc = TakesRepository.resolveFloatMaster(
                    immutableRecordingId, src);
            final boolean alreadyFloat = AudioImporter.isNativeFloatWav(floatSrc);
            final boolean showProgress = !alreadyFloat
                    || (floatSrc != null && floatSrc.length() > 16L * 1024L * 1024L);
            completionHandler.post(() -> {
                if (!isAdded() || getView() == null) {
                    openingEdit = false;
                    return;
                }
                // Decode a copy to 32-bit float (or fast-copy from the stored 32-bit
                // float master) and punch in from its end. The original stays in the
                // library until the user picks replace/new.
                final Dialog progress;
                final ProgressBar bar;
                final TextView msg;
                if (showProgress) {
                    if (activeEditProgressDialog != null) {
                        try {
                            activeEditProgressDialog.dismiss();
                        } catch (Exception ignored) {}
                        activeEditProgressDialog = null;
                    }
                    progress = showDeterminateProgress(
                            alreadyFloat ? getString(R.string.library_opening_editor_title) : getString(R.string.importing_title),
                            alreadyFloat ? getString(R.string.library_preparing_audio_pct, 0) : getString(R.string.importing_msg, 0));
                    activeEditProgressDialog = progress;
                    progress.setOnDismissListener(d -> {
                        if (activeEditProgressDialog == d) {
                            activeEditProgressDialog = null;
                        }
                    });
                    ProgressBar b;
                    TextView m;
                    try {
                        b = progress.findViewById(R.id.progressBar);
                        m = progress.findViewById(R.id.progressMessage);
                    } catch (Exception e) {
                        openingEdit = false;
                        try {
                            progress.dismiss();
                        } catch (Exception ignored) {}
                        if (activeEditProgressDialog == progress) {
                            activeEditProgressDialog = null;
                        }
                        return;
                    }
                    bar = b;
                    msg = m;
                } else {
                    progress = null;
                    bar = null;
                    msg = null;
                }
                new Thread(() -> {
                    File session = null;
                    String fail = null;
                    try {
                        // STU-03: hold the raw while we decode it so the conversion
                        // worker cannot delete/move it mid-import.
                        ConversionJobs.beginRawRead(src.getAbsolutePath());
                        session = AudioImporter.takeToFloatWav(floatSrc,
                                RecordingEngine.takesDir(appCtx),
                                RecordingEngine.sanitize(sourceTitle),
                                !showProgress ? null : pct -> handler.post(() -> {
                                    if (!isAdded()) return;
                                    try {
                                        if (bar != null) bar.setProgress(pct);
                                        if (msg != null) {
                                            msg.setText(alreadyFloat
                                                    ? getString(R.string.library_preparing_audio_pct, pct)
                                                    : getString(R.string.importing_msg, pct));
                                        }
                                    } catch (Exception ignored) {}
                                }));
                        // For imported recordings (or any legacy take without a float32
                        // master), persist the newly created 32-bit float file on the
                        // first Edit so subsequent edits reuse it without converting.
                        if (alreadyFloat && floatSrc != null) {
                            WaveformView.copyPeaksSidecar(floatSrc, session);
                        }
                        if (!alreadyFloat && immutableRecordingId > 0 && src.exists()) {
                            TakesRepository.saveFloatMasterCopy(
                                    immutableRecordingId, session, src);
                        }
                        RecordingEngine.get().attachExisting(
                                appCtx, session,
                                sourceTitle, sessionChannels(session),
                                RecordingEngine.payloadBytesOf(session));
                        // Stash the lineage here on the worker thread: if the
                        // fragment detaches before the UI post below runs, the
                        // session must still carry its edit link or all later edits
                        // and recordings are blocked.
                        EditLink.save(appCtx, sourceId, sourceTitle,
                                session.getAbsolutePath());
                    } catch (Throwable e) {
                        fail = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                        if (session != null && session.exists()) {
                            // noinspection ResultOfMethodCallIgnored
                            session.delete();
                        }
                    } finally {
                        ConversionJobs.endRawRead(src.getAbsolutePath());
                    }
                    final File done = session;
                    final String failure = fail;
                    completionHandler.post(() -> {
                        openingEdit = false;
                        if (progress != null) {
                            try {
                                progress.dismiss();
                            } catch (Exception ignored) {}
                            if (activeEditProgressDialog == progress) {
                                activeEditProgressDialog = null;
                            }
                        }
                        if (!isAdded()) {
                            if (done != null && failure == null) {
                                libIoExec.execute(() -> {
                                    try {
                                        RecordingEngine eng = RecordingEngine.get();
                                        if (done.equals(eng.rawFile)) {
                                            eng.abortAndDelete();
                                            EditLink.clear(appCtx);
                                        }
                                    } catch (Exception ignored) {}
                                });
                            }
                            return;
                        }
                        if (done != null && failure == null) {
                            try {
                                ((MainActivity) requireActivity())
                                        .openStudioWithEdit(done, sourceId, sourceTitle);
                            } catch (Exception e) {
                                RecordingEngine.get().abortAndDelete();
                                OptionsSheet.setAnchorView(getView());
                                OptionsSheet.showResult(requireContext(), false,
                                        getString(R.string.import_failed_title),
                                        getString(R.string.import_failed_msg, sourceTitle));
                            }
                        } else {
                            OptionsSheet.setAnchorView(getView());
                            OptionsSheet.showResult(requireContext(), false,
                                    getString(R.string.import_failed_title),
                                    getString(R.string.import_failed_msg, sourceTitle));
                        }
                    });
                }, "takeone-edit-prep").start();
            });
        });
    }

    /** Styled determinate progress dialog (import / conversion prep). */
    private Dialog showDeterminateProgress(String title, String message) {
        Dialog dialog = new Dialog(requireContext(), R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(requireContext())
                .inflate(R.layout.dialog_progress, null);
        dialog.setContentView(root);
        ((TextView) root.findViewById(R.id.progressTitle)).setText(title);
        ((TextView) root.findViewById(R.id.progressMessage)).setText(message);
        dialog.setCancelable(false);
        OptionsSheet.setAnchorView(getView());
        OptionsSheet.styleAsCentered(dialog);
        dialog.show();
        return dialog;
    }

    @Override
    public void onCancelConversion(Take take) {
        showCancelConversionConfirm(take);
    }

    @Override
    public void onDelete(Take take) {
        if (take == null || !isAdded() || getView() == null) return;
        if (take.converting) {
            showCancelConversionConfirm(take);
            return;
        }
        dismissActiveTransientModal();
        clearTransientModalFlags();
        deleteConfirmTakeId = take.id;
        showTrackedConfirmDialog(
                getString(R.string.delete_one_title),
                getString(R.string.delete_one_msg, take.title),
                getString(R.string.delete_confirm),
                R.drawable.ic_trash, true,
                () -> performDeleteSingle(take),
                () -> {
                    deleteConfirmTakeId = -1L;
                    deleteConfirmBulk = false;
                });
    }

    /** Delete on a converting card means cancel the conversion. */
    private void showCancelConversionConfirm(Take take) {
        if (take == null || !isAdded() || getView() == null) return;
        ConversionJob job = ConversionJobs.forTakeId(take.id);
        String target = take.convFormat != null ? take.convFormat : "";
        dismissActiveTransientModal();
        clearTransientModalFlags();
        cancelConvTakeId = take.id;
        showTrackedConfirmDialog(
                getString(R.string.conv_cancel_title),
                getString(R.string.conv_cancel_msg, take.title, target),
                getString(R.string.delete_confirm),
                R.drawable.ic_trash, true,
                () -> {
                    if (playingId == take.id) stopPlayback();
                    Set<Long> deletedIds = new HashSet<>();
                    deletedIds.add(take.id);
                    notifyTakesDeleted(deletedIds);
                    if (job != null) {
                        final String jobId = job.jobId;
                        final String rawPath = take.convRawPath;
                        if (jobId != null) {
                            // Stop the done-broadcast from painting a false
                            // "couldn't save" over the confirmed cancel.
                            cancelledJobs.add(jobId);
                        }
                        // Tell the worker first so it stops touching a raw we
                        // are about to delete, then cancel the registry entry off-main.
                        try {
                            ConversionService.cancelJob(requireContext()
                                    .getApplicationContext(), jobId);
                        } catch (Exception ignored) {}
                        libIoExec.execute(() -> {
                            Long deletedDoneId = null;
                            try {
                                if (!ConversionJobs.cancel(jobId, true)) {
                                    // The conversion finished while this dialog was
                                    // open: cancel() found nothing to cancel, so
                                    // delete the finished take instead of orphaning it
                                    // under a "cancelled" message.
                                    Long doneId = ConversionJobs.completedTakeIdForRaw(rawPath);
                                    if (doneId != null) {
                                        deletedDoneId = doneId;
                                        TakesRepository.delete(doneId);
                                    }
                                }
                            } catch (Exception ignored) {}
                            final Long finalDoneId = deletedDoneId;
                            handler.post(() -> {
                                if (!isAdded()) return;
                                if (finalDoneId != null) {
                                    Set<Long> doneSet = new HashSet<>();
                                    doneSet.add(finalDoneId);
                                    notifyTakesDeleted(doneSet);
                                }
                                refresh();
                                OptionsSheet.setAnchorView(getView());
                                OptionsSheet.showTopPopup(requireContext(),
                                        getString(R.string.library_conversion_cancelled));
                            });
                        });
                    } else {
                        refresh();
                        OptionsSheet.setAnchorView(getView());
                        OptionsSheet.showTopPopup(requireContext(),
                                getString(R.string.library_conversion_cancelled));
                    }
                },
                () -> cancelConvTakeId = -1L);
    }

    private void performDeleteSingle(Take take) {
        if (playingId == take.id) stopPlayback();
        final Set<Long> ids = new HashSet<>();
        ids.add(take.id);
        notifyTakesDeleted(ids);
        selection.remove(take.id);
        if (selectionMode && selection.isEmpty()) {
            selectionMode = false;
            setSelectionFabVisibility(false);
        }
        libIoExec.execute(() -> {
            TakesRepository.RestoreOp op = null;
            boolean failed = false;
            try {
                op = TakesRepository.deleteMany(ids);
            } catch (Exception e) {
                failed = true;
            }
            final TakesRepository.RestoreOp restoreOp = op;
            final boolean isFailed = failed;
            handler.post(() -> {
                if (!isAdded()) return;
                if (isFailed) {
                    OptionsSheet.setAnchorView(getView());
                    OptionsSheet.showResult(requireContext(), false,
                            getString(R.string.delete_failed_title),
                            getString(R.string.delete_failed_msg));
                } else {
                    refresh();
                    snackUndo(getString(R.string.take_deleted), restoreOp);
                }
            });
        });
    }

    private void deleteSelected() {
        if (selection.isEmpty() || !isAdded() || getView() == null) return;
        final int n = selection.size();
        dismissActiveTransientModal();
        clearTransientModalFlags();
        deleteConfirmBulk = true;
        showTrackedConfirmDialog(
                getString(R.string.delete_many_title, n),
                getString(R.string.delete_many_msg),
                getString(R.string.delete_confirm),
                R.drawable.ic_trash, true,
                () -> {
                    if (selection.contains(playingId)) stopPlayback();
                    final Set<Long> deletedIds = new HashSet<>(selection);
                    notifyTakesDeleted(deletedIds);
                    selection.clear();
                    selectionMode = false;
                    setSelectionFabVisibility(false);
                    libIoExec.execute(() -> {
                        TakesRepository.RestoreOp op = null;
                        boolean failed = false;
                        try {
                            op = TakesRepository.deleteMany(deletedIds);
                        } catch (Exception e) {
                            failed = true;
                        }
                        final TakesRepository.RestoreOp restoreOp = op;
                        final boolean isFailed = failed;
                        handler.post(() -> {
                            if (!isAdded()) return;
                            if (isFailed) {
                                OptionsSheet.setAnchorView(getView());
                                OptionsSheet.showResult(requireContext(), false,
                                        getString(R.string.delete_failed_title),
                                        getString(R.string.delete_failed_msg));
                            } else {
                                refresh();
                                snackUndo(getString(R.string.takes_deleted, n), restoreOp);
                            }
                        });
                    });
                },
                () -> {
                    deleteConfirmTakeId = -1L;
                    deleteConfirmBulk = false;
                });
    }

    private void snackUndo(String text, TakesRepository.RestoreOp op) {
        View root = getView();
        if (root == null) return;
        Snackbar sb = Snackbar.make(root, text, Snackbar.LENGTH_LONG)
                .setAction(R.string.undo, v -> libIoExec.execute(() -> {
                    TakesRepository.restore(op);
                    handler.post(() -> {
                        if (!isAdded()) return;
                        refresh();
                    });
                }));
        styleSnack(sb);
        sb.show();
    }

    private void snack(int resId) {
        View root = getView();
        if (root == null) return;
        Snackbar sb = Snackbar.make(root, resId, Snackbar.LENGTH_SHORT);
        styleSnack(sb);
        sb.show();
    }

    private void snackText(String text) {
        View root = getView();
        if (root == null) return;
        Snackbar sb = Snackbar.make(root, text, Snackbar.LENGTH_SHORT);
        styleSnack(sb);
        sb.show();
    }

    private void styleSnack(Snackbar sb) {
        try {
            sb.setAnimationMode(com.google.android.material.snackbar
                    .BaseTransientBottomBar.ANIMATION_MODE_SLIDE);
            View sbView = sb.getView();
            sbView.setBackgroundResource(R.drawable.bg_btn_ghost);
            sb.setActionTextColor(0xFFFF6961);
        } catch (Exception ignored) {}
    }

    // ---- export: share + save to device ----

    private List<Take> singleton(Take t) {
        List<Take> l = new ArrayList<>();
        l.add(t);
        return l;
    }

    private void showMassExportOptions() {
        if (!isAdded() || getView() == null) return;
        List<Take> files = new ArrayList<>();
        for (Take t : TakesRepository.all()) {
            if (selection.contains(t.id) && t.hasFile()) files.add(t);
        }
        if (files.isEmpty()) return;
        dismissActiveTransientModal();
        clearTransientModalFlags();
        exportDialogOpen = true;
        exportDialogTakeId = -1L;
        exportDialogBulk = true;
        final int n = files.size();
        List<OptionsSheet.Item> items = new ArrayList<>();
        items.add(OptionsSheet.Item.of(R.drawable.ic_share,
                getString(R.string.export_share_multi, n), () -> shareFiles(files)));
        items.add(OptionsSheet.Item.of(R.drawable.ic_folder,
                getString(R.string.export_save_multi, n),
                () -> launchFolderPicker(files)));
        OptionsSheet.setAnchorView(getView());
        Dialog d = OptionsSheet.showOptions(requireContext(), getString(R.string.action_export),
                getString(R.string.export_subtitle, n) + "\n"
                        + getString(R.string.export_current_location,
                        currentTakesDirLabel()),
                items);
        activeTransientModal = d;
        d.setOnDismissListener(dialog -> {
            if (activeTransientModal == dialog) activeTransientModal = null;
            if (!dismissingForDestroy) {
                exportDialogOpen = false;
                exportDialogTakeId = -1L;
                exportDialogBulk = false;
            }
        });
    }

    private void shareFiles(List<Take> takes) {
        try {
            String authority = requireContext().getPackageName() + ".fileprovider";
            ArrayList<Uri> uris = new ArrayList<>();
            for (Take t : takes) {
                File f = new File(t.filePath);
                if (!f.exists() || f.length() == 0) continue;
                uris.add(FileProvider.getUriForFile(requireContext(), authority, f));
            }
            if (uris.isEmpty()) {
                snackText(getString(R.string.no_audio_file));
                return;
            }
            Intent intent;
            if (uris.size() == 1) {
                intent = new Intent(Intent.ACTION_SEND);
                intent.putExtra(Intent.EXTRA_STREAM, uris.get(0));
            } else {
                intent = new Intent(Intent.ACTION_SEND_MULTIPLE);
                intent.putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris);
            }
            intent.setType("audio/*");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            final Intent chooser = Intent.createChooser(
                    intent, getString(R.string.action_export));
            if (getActivity() != null) {
                final Context appCtx = requireContext().getApplicationContext();
                AdMobManager.get(appCtx).onShareRequested(
                        getActivity(),
                        () -> {
                            if (!isAdded()) {
                                AdMobManager.get(appCtx).clearSuppressNextAppOpen();
                                return;
                            }
                            try {
                                startActivity(chooser);
                            } catch (Exception e) {
                                AdMobManager.get(appCtx).clearSuppressNextAppOpen();
                                if (isAdded()) {
                                    OptionsSheet.setAnchorView(getView());
                                    OptionsSheet.showResult(requireContext(), false,
                                            getString(R.string.library_export_failed), null);
                                }
                            }
                        });
            } else {
                startActivity(chooser);
            }
        } catch (Exception e) {
            OptionsSheet.setAnchorView(getView());
            OptionsSheet.showResult(requireContext(), false,
                    getString(R.string.library_export_failed), null);
        }
    }

    // ---- unified export: user picks a folder (SAF), we copy file(s) there ----

    /** Both single-card and multi-select export go through this one picker. */
    private void launchFolderPicker(List<Take> takes) {
        List<Take> withFiles = new ArrayList<>();
        for (Take t : takes) {
            if (t != null && t.hasFile()) withFiles.add(t);
        }
        if (withFiles.isEmpty()) {
            OptionsSheet.setAnchorView(getView());
            OptionsSheet.showResult(requireContext(), false,
                    getString(R.string.couldnt_save_title),
                    getString(R.string.couldnt_save));
            return;
        }
        pendingExportTakes = withFiles;
        pendingExportTakeIds = null;
        try {
            AdMobManager.get(requireContext()).suppressNextAppOpen();
            openTreeLauncher.launch(null);
        } catch (Exception e) {
            AdMobManager.get(requireContext()).clearSuppressNextAppOpen();
            pendingExportTakes = null;
            pendingExportTakeIds = null;
            OptionsSheet.setAnchorView(getView());
            OptionsSheet.showResult(requireContext(), false,
                    getString(R.string.couldnt_save_title),
                    getString(R.string.couldnt_export));
        }
    }

    private void exportTakesToFolder(List<Take> takes, Uri treeUri) {
        final Context app = requireContext().getApplicationContext();
        final List<Take> copy = new ArrayList<>(takes);
        libIoExec.execute(() -> {
            final String folderLabel = resolveFolderLabel(app, treeUri);
            final List<String> savedNames = new ArrayList<>();
            for (Take t : copy) {
                String name = saveOneToTree(app, t, treeUri);
                if (name != null) savedNames.add(name);
            }
            final int n = savedNames.size();
            final int total = copy.size();
            handler.post(() -> {
                if (getView() == null || !isAdded()) return;
                if (n == total) {
                    OptionsSheet.setAnchorView(getView());
                    OptionsSheet.showTopPopup(requireContext(), getString(R.string.export_complete_title));
                    if (pendingExportAdRunnable != null) {
                        handler.removeCallbacks(pendingExportAdRunnable);
                        pendingExportAdRunnable = null;
                    }
                    if (getActivity() != null) {
                        Runnable exportAdRunnable = () -> {
                            pendingExportAdRunnable = null;
                            Activity act = getActivity();
                            if (act != null && isAdded() && AdMobManager.isActivityInForeground(act)) {
                                AdMobManager.get(act).onExportCompleted(act);
                            }
                        };
                        pendingExportAdRunnable = exportAdRunnable;
                        handler.postDelayed(exportAdRunnable, 350L);
                    }
                } else if (n > 0) {
                    OptionsSheet.setAnchorView(getView());
                    OptionsSheet.showResult(requireContext(), false,
                            getString(R.string.library_export_partial), null);
                } else {
                    OptionsSheet.setAnchorView(getView());
                    OptionsSheet.showResult(requireContext(), false,
                            getString(R.string.library_export_failed), null);
                }
            });
        });
    }

    /**
     * Copies one take into the user-picked tree URI.
     *
     * @return the file name actually created, or null on failure.
     */
    private String saveOneToTree(Context ctx, Take t, Uri treeUri) {
        File src = new File(t.filePath);
        if (!src.exists()) return null;
        try {
            DocumentFile dir = DocumentFile.fromTreeUri(ctx, treeUri);
            if (dir == null || !dir.canWrite()) return null;
            String wanted = safeName(src.getName());
            String uniqueName = uniqueDocName(dir, wanted);
            String mime = mimeFor(uniqueName);
            DocumentFile out = dir.createFile(mime, uniqueName);
            if (out == null) return null;
            // Some providers append their canonical extension to a name that
            // already has one ("audio/3gpp" turns ".3gp" into ".3gp.3ga").
            // Rename back to the exact requested name when that happens.
            String createdName = out.getName();
            if (createdName != null && !createdName.equals(uniqueName)) {
                try {
                    out.renameTo(uniqueName);
                } catch (Exception ignored) {}
            }
            try (InputStream in = new FileInputStream(src);
                 OutputStream outStream = ctx.getContentResolver().openOutputStream(
                         out.getUri())) {
                if (outStream == null) {
                    try {
                        out.delete();
                    } catch (Exception ignored) {}
                    return null;
                }
                copyStream(in, outStream);
            }
            String actual = out.getName();
            return actual != null ? actual : uniqueName;
        } catch (Exception e) {
            return null;
        }
    }

    private String uniqueDocName(DocumentFile dir, String wanted) {
        // Some providers append ".mp4" to an .m4a name behind our back, so a
        // bare findFile(wanted) misses the file that is actually on disk.
        if (dir.findFile(wanted) == null
                && dir.findFile(wanted + ".mp4") == null) {
            return wanted;
        }
        String base = wanted;
        String ext = "";
        int dot = wanted.lastIndexOf('.');
        if (dot > 0) {
            base = wanted.substring(0, dot);
            ext = wanted.substring(dot);
        }
        int i = 2;
        while (true) {
            String candidate = base + " (" + i + ")" + ext;
            if (dir.findFile(candidate) == null
                    && dir.findFile(candidate + ".mp4") == null) {
                return candidate;
            }
            i++;
        }
    }

    private String mimeFor(String name) {
        String lower = name.toLowerCase(Locale.US);
        if (lower.endsWith(".wav")) return "audio/wav";
        // "audio/mp4" makes the provider append ".mp4" to .m4a names
        // ("Take.m4a.mp4"); mp4a-latm resolves to ".m4a" instead.
        if (lower.endsWith(".m4a")) return "audio/mp4a-latm";
        if (lower.endsWith(".mp4")) return "audio/mp4";
        if (lower.endsWith(".mp3")) return "audio/mpeg";
        if (lower.endsWith(".opus") || lower.endsWith(".ogg")) {
            return "audio/ogg";
        }
        if (lower.endsWith(".flac")) return "audio/flac";
        if (lower.endsWith(".webm")) return "audio/webm";
        if (lower.endsWith(".3gp") || lower.endsWith(".3gpp")
                || lower.endsWith(".3ga")) return "audio/3gpp";
        return "audio/*";
    }

    /** Best-effort human-readable label for the picked folder. */
    private String resolveFolderLabel(Context ctx, Uri treeUri) {
        if (treeUri == null) return "";
        String name = null;
        try {
            try (Cursor c = ctx.getContentResolver().query(
                    treeUri, new String[]{OpenableColumns.DISPLAY_NAME},
                    null, null, null)) {
                if (c != null && c.moveToFirst()) {
                    int col = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                    if (col >= 0) name = c.getString(col);
                }
            }
        } catch (Exception ignored) {}
        if (name == null || name.isEmpty()) {
            try {
                name = Uri.decode(treeUri.getLastPathSegment());
            } catch (Exception ignored) {}
        }
        if (name == null || name.isEmpty()) return treeUri.toString();
        // Tree URIs look like "primary:Download/Backup" — keep the tail.
        int colon = name.lastIndexOf(':');
        if (colon >= 0 && colon < name.length() - 1) name = name.substring(colon + 1);
        int slash = name.lastIndexOf('/');
        if (slash >= 0 && slash < name.length() - 1 && name.contains(":")) {
            name = name.substring(slash + 1);
        }
        return name;
    }

    /** User-facing storage description for the export dialog. */
    private String currentTakesDirLabel() {
        return getString(R.string.export_private_location);
    }

    private void copyStream(InputStream in, OutputStream out) throws Exception {
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
        out.flush();
    }

    private String safeName(String name) {
        return name.replaceAll("[\\\\/:*?\"<>|]", "_");
    }

    // ---- back handling ----
    // Order: selection -> open search -> double-press exit. True = consumed.

    public boolean onBackPressed() {
        if (selectionMode) {
            exitSelection();
            return true;
        }
        if (isSearchOpen()) {
            closeSearch();
            return true;
        }
        long now = SystemClock.elapsedRealtime();
        if (now - lastBackPress < 2000) {
            return false; // let the activity exit
        }
        lastBackPress = now;
        snack(R.string.press_back_exit);
        return true;
    }
}
