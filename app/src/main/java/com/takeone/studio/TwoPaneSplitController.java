package com.takeone.studio;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.view.HapticFeedbackConstants;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.PointerIcon;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.animation.PathInterpolator;
import android.widget.LinearLayout;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

/**
 * Manages the resizable, collapsible two-pane split layout on tablets,
 * foldables, and wide desktop windows (w680dp+).
 *
 * <p>Enforces a disciplined desktop DAW sidebar width range ({@link #MIN_LIBRARY_DP} = 280dp,
 * {@link #MAX_LIBRARY_DP} = 380dp) while protecting a generous Studio workspace floor
 * ({@link #MIN_STUDIO_DP} = 460dp on roomy displays, >= 360dp on compact 680dp two-pane
 * windows). Default sidebar width adapts smoothly from ~300–333dp on medium tablets
 * (840–1024dp) and caps cleanly at 360dp on ultra-wide 1200dp+ desktops so Studio
 * receives maximum horizontal space.
 *
 * <p>Supports desktop hover cursor/grip feedback, smooth 280ms animated collapse to 0dp
 * (via the header sidebar toggle button, divider double-tap, or dragging deliberately past
 * the snap-collapse threshold {@code minLibPx - 64dp} with haptic + fade preview), and
 * flicker-free expand back to the saved clamped width.
 */
public final class TwoPaneSplitController {

    public static final int MIN_LIBRARY_DP = 280;
    public static final int MIN_STUDIO_DP = 460;
    public static final int MAX_LIBRARY_DP = 380;
    public static final int PROPORTIONAL_FALLBACK_THRESHOLD_DP = MIN_LIBRARY_DP + MIN_STUDIO_DP;

    private static final int COMPACT_MIN_LIBRARY_FLOOR_DP = 248;
    private static final int COMPACT_MIN_STUDIO_FLOOR_DP = 360;
    private static final float COMPACT_LIBRARY_RATIO = 0.38f;
    private static final float COMPACT_STUDIO_MIN_RATIO = 0.54f;
    private static final int DEFAULT_LIBRARY_MIN_DP = 300;
    private static final int DEFAULT_LIBRARY_MAX_DP = 360;
    private static final int DEFAULT_LIBRARY_RATIO_PCT = 33;
    private static final int SNAP_COLLAPSE_OVERSHOOT_DP = 64;
    private static final long COLLAPSE_ANIM_MS = 280L;
    private static final long DOUBLE_TAP_WINDOW_MS = 320L;

    private static final float GRIP_IDLE_ALPHA = 0.85f;
    private static final float GRIP_HOVER_ALPHA = 0.96f;
    private static final float HAIRLINE_IDLE_ALPHA = 0.70f;

    private static final PathInterpolator SPLIT_INTERPOLATOR =
            new PathInterpolator(0.22f, 1f, 0.36f, 1f);

    private static final String STATE_COLLAPSED = "split_library_collapsed";
    private static final String STATE_SAVED_WIDTH_DP = "split_library_width_dp";

    public interface CollapseListener {
        void onCollapseStateChanged(boolean collapsed);
    }

    private final ViewGroup twoPaneRow;
    private final View libraryPane;
    private final View dividerGutter;
    private final View dividerHairline;
    private final View dividerGrip;
    private final View studioContainer;
    private final float density;
    private final int touchSlop;
    private final CollapseListener listener;

    private boolean collapsed = false;
    private int savedLibraryWidthDp = -1;
    private int currentLibraryWidthPx = -1;
    private ValueAnimator widthAnimator;

    // Drag & hover gesture state
    private float dragStartRawX;
    private int dragStartWidthPx;
    private boolean dragging;
    private boolean pressing;
    private boolean hovering;
    private boolean dividerFocused;
    private boolean pastSnapThreshold;
    private long lastTapUpTime;

    public TwoPaneSplitController(ViewGroup twoPaneRow,
                                  View libraryPane,
                                  View dividerGutter,
                                  View dividerGrip,
                                  View studioContainer,
                                  CollapseListener listener) {
        this.twoPaneRow = twoPaneRow;
        this.libraryPane = libraryPane;
        this.dividerGutter = dividerGutter;
        this.dividerHairline = dividerGutter != null
                ? dividerGutter.findViewById(R.id.dividerHairline)
                : null;
        this.dividerGrip = dividerGrip;
        this.studioContainer = studioContainer;
        this.density = twoPaneRow.getResources().getDisplayMetrics().density;
        this.touchSlop = ViewConfiguration.get(twoPaneRow.getContext()).getScaledTouchSlop();
        this.listener = listener;

        installLayoutClampListener();
        installDividerGestures();
    }

    public boolean isCollapsed() {
        return collapsed;
    }

    public void saveState(Bundle outState) {
        if (outState == null) return;
        outState.putBoolean(STATE_COLLAPSED, collapsed);
        outState.putInt(STATE_SAVED_WIDTH_DP, savedLibraryWidthDp);
    }

    public void restoreState(Bundle savedInstanceState) {
        if (savedInstanceState == null) return;
        savedLibraryWidthDp = savedInstanceState.getInt(STATE_SAVED_WIDTH_DP, -1);
        boolean wasCollapsed = savedInstanceState.getBoolean(STATE_COLLAPSED, false);
        setCollapsed(wasCollapsed, false);
    }

    public void toggle() {
        setCollapsed(!collapsed, true);
    }

    /**
     * Collapses or expands the Library pane with optional smooth 280ms
     * PathInterpolator(0.22, 1, 0.36, 1) animation and zero frame flicker.
     */
    public void setCollapsed(boolean collapse, boolean animate) {
        boolean stateChanged = (this.collapsed != collapse);
        boolean animatorRunning = widthAnimator != null && widthAnimator.isRunning();
        boolean visibilityMatches = collapse
                ? libraryPane.getVisibility() == View.GONE
                : libraryPane.getVisibility() == View.VISIBLE && getLeftMargin(libraryPane) == 0;

        if (!stateChanged && !animatorRunning && visibilityMatches) {
            if (!collapse && twoPaneRow.getWidth() > 0) {
                clampForCurrentBounds();
            }
            return;
        }

        this.collapsed = collapse;
        cancelAnimator();

        int totalW = twoPaneRow.getWidth();
        if (totalW <= 0) {
            // Layout has not measured yet; apply visibility now and let
            // OnLayoutChangeListener clamp the expanded width on first pass.
            applyVisibilityImmediate(collapse);
            if (stateChanged && listener != null) {
                listener.onCollapseStateChanged(collapsed);
            }
            return;
        }

        if (collapse) {
            int curW = libraryPane.getVisibility() == View.VISIBLE
                    ? Math.max(libraryPane.getWidth(), getLayoutWidth(libraryPane))
                    : 0;
            if (curW > 0) {
                int clampedCur = clampLibraryWidthPx(curW, totalW);
                savedLibraryWidthDp = Math.round(clampedCur / density);
            }
            if (!animate || curW <= 0) {
                applyVisibilityImmediate(true);
            } else {
                animateLibraryWidth(curW, 0, true);
            }
        } else {
            int targetW = resolveTargetExpandedWidthPx(totalW);
            currentLibraryWidthPx = targetW;
            savedLibraryWidthDp = Math.round(targetW / density);
            if (!animate) {
                applyExpandedWidthImmediate(targetW);
            } else {
                boolean wasHidden = libraryPane.getVisibility() != View.VISIBLE;
                int dividerW = resolveDividerWidthPx();
                int hiddenMargin = -(targetW + dividerW);
                setFixedWidth(libraryPane, targetW);
                ensureStudioFlexWeight();
                if (wasHidden) {
                    setLeftMargin(libraryPane, hiddenMargin);
                    libraryPane.setAlpha(0f);
                    libraryPane.setVisibility(View.VISIBLE);
                    if (dividerGutter != null) {
                        dividerGutter.setAlpha(0f);
                        dividerGutter.setVisibility(View.VISIBLE);
                    }
                } else if (dividerGutter != null && dividerGutter.getVisibility() != View.VISIBLE) {
                    dividerGutter.setAlpha(0f);
                    dividerGutter.setVisibility(View.VISIBLE);
                }
                animateLibraryWidth(wasHidden ? 0 : targetW, targetW, false);
            }
        }

        if (listener != null) {
            listener.onCollapseStateChanged(collapsed);
        }
    }

    /**
     * Re-clamps the current split width whenever the parent container resizes
     * (initial layout, rotation, split-screen resize, foldable unfold, desktop window resize).
     */
    public void clampForCurrentBounds() {
        int totalW = twoPaneRow.getWidth();
        if (totalW <= 0) return;
        if (collapsed) {
            applyVisibilityImmediate(true);
            return;
        }
        if (widthAnimator != null && widthAnimator.isRunning()) return;
        int targetW = resolveTargetExpandedWidthPx(totalW);
        if (currentLibraryWidthPx != targetW || getLayoutWidth(libraryPane) != targetW) {
            applyExpandedWidthImmediate(targetW);
        }
    }

    /**
     * Computes the disciplined ergonomic [minPx, maxPx] range for the Library sidebar.
     *
     * <p>Roomy displays ({@code availWidthPx >= dp(280) + dp(460)}) strictly enforce
     * 280dp Library / 460dp Studio minimums and cap Library at 380dp so ultra-wide
     * 1200dp+ desktops keep maximum horizontal space for Studio. Narrower foldables
     * and 680dp split windows compute balanced proportional bounds that still allow
     * smooth resizing while protecting Studio (>= 360dp floor).
     */
    public int[] computeWidthBoundsPx(int totalWidthPx) {
        int availWidthPx = computeAvailableWidthPx(totalWidthPx);
        int targetMinLibPx = dp(MIN_LIBRARY_DP);
        int targetMinStudioPx = dp(MIN_STUDIO_DP);
        int targetMaxLibPx = dp(MAX_LIBRARY_DP);

        int minLibPx;
        int minStudioPx;
        if (availWidthPx < targetMinLibPx + targetMinStudioPx) {
            // Dynamic proportional split on narrower foldables / 680dp–756dp windows.
            int scaledLibPx = Math.round(availWidthPx * COMPACT_LIBRARY_RATIO);
            int compactLibFloorPx = dp(COMPACT_MIN_LIBRARY_FLOOR_DP);
            int compactStudioFloorPx = dp(COMPACT_MIN_STUDIO_FLOOR_DP);
            int maxSafeLibForStudioPx = Math.max(1, availWidthPx - compactStudioFloorPx);

            if (maxSafeLibForStudioPx < compactLibFloorPx) {
                minLibPx = Math.max(1, scaledLibPx);
                minStudioPx = Math.max(1, availWidthPx - minLibPx);
            } else {
                minLibPx = Math.min(maxSafeLibForStudioPx,
                        Math.min(targetMinLibPx, Math.max(compactLibFloorPx, scaledLibPx)));
                int desiredMinStudioPx = Math.max(compactStudioFloorPx,
                        Math.round(availWidthPx * COMPACT_STUDIO_MIN_RATIO));
                minStudioPx = Math.min(desiredMinStudioPx, Math.max(1, availWidthPx - minLibPx));
            }
        } else {
            minLibPx = targetMinLibPx;
            minStudioPx = targetMinStudioPx;
        }
        int maxLibPx = Math.max(minLibPx, Math.min(targetMaxLibPx, availWidthPx - minStudioPx));
        return new int[]{minLibPx, maxLibPx};
    }

    public int clampLibraryWidthPx(int desiredPx, int totalWidthPx) {
        int[] bounds = computeWidthBoundsPx(totalWidthPx);
        return Math.max(bounds[0], Math.min(bounds[1], desiredPx));
    }

    private int resolveTargetExpandedWidthPx(int totalWidthPx) {
        int desiredPx;
        if (savedLibraryWidthDp > 0) {
            desiredPx = dp(savedLibraryWidthDp);
        } else {
            int availWidthPx = computeAvailableWidthPx(totalWidthPx);
            int proportionalPx = Math.round(availWidthPx * (DEFAULT_LIBRARY_RATIO_PCT / 100f));
            desiredPx = Math.max(dp(DEFAULT_LIBRARY_MIN_DP),
                    Math.min(dp(DEFAULT_LIBRARY_MAX_DP), proportionalPx));
        }
        return clampLibraryWidthPx(desiredPx, totalWidthPx);
    }

    private int computeAvailableWidthPx(int totalWidthPx) {
        return Math.max(1, totalWidthPx - resolveDividerWidthPx());
    }

    private int resolveDividerWidthPx() {
        if (dividerGutter == null) return 0;
        int w = Math.max(0, dividerGutter.getWidth());
        if (w == 0 && dividerGutter.getLayoutParams() != null) {
            w = Math.max(0, dividerGutter.getLayoutParams().width);
        }
        return w > 0 ? w : dp(48);
    }

    private void installLayoutClampListener() {
        twoPaneRow.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int newW = r - l;
            int oldW = or - ol;
            if (newW > 0 && (newW != oldW || currentLibraryWidthPx <= 0)) {
                twoPaneRow.post(this::clampForCurrentBounds);
            }
        });
    }

    @SuppressLint("ClickableViewAccessibility")
    private void installDividerGestures() {
        if (dividerGutter == null) return;

        installDividerAccessibility();

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            try {
                dividerGutter.setPointerIcon(PointerIcon.getSystemIcon(
                        dividerGutter.getContext(),
                        PointerIcon.TYPE_HORIZONTAL_DOUBLE_ARROW));
            } catch (Exception ignored) {}
        }

        dividerGutter.setOnKeyListener((v, keyCode, event) -> {
            if (event == null || event.getAction() != KeyEvent.ACTION_DOWN) return false;
            boolean isRtl = ViewCompat.getLayoutDirection(twoPaneRow)
                    == ViewCompat.LAYOUT_DIRECTION_RTL;
            int step = isRtl ? -dp(24) : dp(24);
            if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                return adjustSplitByPx(step);
            } else if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                return adjustSplitByPx(-step);
            }
            return false;
        });

        dividerGutter.setOnFocusChangeListener((v, hasFocus) -> {
            dividerFocused = hasFocus;
            updateGripVisualState();
        });

        dividerGutter.setOnHoverListener((v, ev) -> {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_HOVER_ENTER) {
                hovering = true;
                updateGripVisualState();
                return true;
            } else if (action == MotionEvent.ACTION_HOVER_EXIT) {
                hovering = false;
                updateGripVisualState();
                return true;
            }
            return false;
        });

        dividerGutter.setOnTouchListener((v, ev) -> {
            int totalW = twoPaneRow.getWidth();
            if (totalW <= 0) return false;

            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    cancelAnimator();
                    dragStartRawX = ev.getRawX();
                    dragStartWidthPx = collapsed ? 0
                            : Math.max(libraryPane.getWidth(), getLayoutWidth(libraryPane));
                    dragging = false;
                    pressing = true;
                    pastSnapThreshold = false;
                    updateGripVisualState();
                    return true;

                case MotionEvent.ACTION_MOVE: {
                    boolean isRtl = ViewCompat.getLayoutDirection(twoPaneRow)
                            == ViewCompat.LAYOUT_DIRECTION_RTL;
                    float dx = ev.getRawX() - dragStartRawX;
                    if (isRtl) dx = -dx;
                    if (!dragging && Math.abs(dx) >= touchSlop) {
                        dragging = true;
                    }
                    if (!dragging) return true;

                    int[] bounds = computeWidthBoundsPx(totalW);
                    int minLibPx = bounds[0];
                    int maxLibPx = bounds[1];
                    int rawDesired = Math.round(dragStartWidthPx + dx);
                    int snapThresholdPx = minLibPx - dp(SNAP_COLLAPSE_OVERSHOOT_DP);

                    if (rawDesired < minLibPx) {
                        // Hold dynamic minimum width visually while giving clear
                        // fade + haptic feedback as user pulls past snap-collapse threshold.
                        setFixedWidth(libraryPane, minLibPx);
                        ensureStudioFlexWeight();
                        float pullRatio = Math.min(1f,
                                (minLibPx - rawDesired) / (float) Math.max(1, dp(SNAP_COLLAPSE_OVERSHOOT_DP)));
                        libraryPane.setAlpha(1f - 0.62f * pullRatio);
                        boolean nowPast = rawDesired < snapThresholdPx;
                        if (nowPast != pastSnapThreshold) {
                            pastSnapThreshold = nowPast;
                            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        }
                    } else {
                        pastSnapThreshold = false;
                        int clamped = Math.max(minLibPx, Math.min(maxLibPx, rawDesired));
                        currentLibraryWidthPx = clamped;
                        savedLibraryWidthDp = Math.round(clamped / density);
                        libraryPane.setAlpha(1f);
                        setFixedWidth(libraryPane, clamped);
                        ensureStudioFlexWeight();
                    }
                    return true;
                }

                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    pressing = false;
                    updateGripVisualState();
                    if (!dragging) {
                        long now = SystemClock.elapsedRealtime();
                        if (now - lastTapUpTime <= DOUBLE_TAP_WINDOW_MS) {
                            lastTapUpTime = 0L;
                            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                            toggle();
                        } else {
                            lastTapUpTime = now;
                        }
                        return true;
                    }
                    dragging = false;
                    if (pastSnapThreshold) {
                        pastSnapThreshold = false;
                        setCollapsed(true, true);
                    } else {
                        libraryPane.animate()
                                .alpha(1f)
                                .setDuration(200)
                                .setInterpolator(SPLIT_INTERPOLATOR)
                                .start();
                        clampForCurrentBounds();
                    }
                    return true;

                default:
                    return false;
            }
        });
    }

    private void installDividerAccessibility() {
        dividerGutter.setFocusable(true);
        dividerGutter.setClickable(true);
        dividerGutter.setContentDescription(
                dividerGutter.getContext().getString(R.string.pane_toggle));
        dividerGutter.setOnClickListener(v -> {
            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            toggle();
        });
        ViewCompat.setAccessibilityDelegate(dividerGutter, new AccessibilityDelegateCompat() {
            @Override
            public void onInitializeAccessibilityNodeInfo(@NonNull View host,
                                                          @NonNull AccessibilityNodeInfoCompat info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                android.content.Context ctx = host.getContext();
                info.setClassName(android.widget.Button.class.getName());
                info.setContentDescription(ctx.getString(R.string.pane_toggle));
                boolean currentlyCollapsed = isCollapsed();
                info.setStateDescription(ctx.getString(
                        currentlyCollapsed ? R.string.a11y_collapsed : R.string.a11y_expanded));
                info.setClickable(true);
                info.setScrollable(true);
                info.addAction(AccessibilityNodeInfoCompat.ACTION_CLICK);
                info.addAction(currentlyCollapsed
                        ? AccessibilityNodeInfoCompat.ACTION_EXPAND
                        : AccessibilityNodeInfoCompat.ACTION_COLLAPSE);
                info.addAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD);
                info.addAction(AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD);
            }

            @Override
            public boolean performAccessibilityAction(@NonNull View host,
                                                      int action,
                                                      @Nullable Bundle args) {
                if (action == AccessibilityNodeInfoCompat.ACTION_CLICK) {
                    host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                    toggle();
                    return true;
                } else if (action == AccessibilityNodeInfoCompat.ACTION_EXPAND) {
                    if (isCollapsed()) {
                        host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        setCollapsed(false, true);
                        return true;
                    }
                    return false;
                } else if (action == AccessibilityNodeInfoCompat.ACTION_COLLAPSE) {
                    if (!isCollapsed()) {
                        host.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        setCollapsed(true, true);
                        return true;
                    }
                    return false;
                } else if (action == AccessibilityNodeInfoCompat.ACTION_SCROLL_FORWARD) {
                    return adjustSplitByPx(dp(24));
                } else if (action == AccessibilityNodeInfoCompat.ACTION_SCROLL_BACKWARD) {
                    return adjustSplitByPx(-dp(24));
                }
                return super.performAccessibilityAction(host, action, args);
            }
        });
    }

    private boolean adjustSplitByPx(int deltaPx) {
        int totalW = twoPaneRow.getWidth();
        if (totalW <= 0) return false;
        if (collapsed) {
            if (deltaPx > 0) {
                setCollapsed(false, true);
                return true;
            }
            return false;
        }
        int curW = Math.max(libraryPane.getWidth(), getLayoutWidth(libraryPane));
        int clamped = clampLibraryWidthPx(curW + deltaPx, totalW);
        if (clamped == curW) return false;
        cancelAnimator();
        currentLibraryWidthPx = clamped;
        savedLibraryWidthDp = Math.round(clamped / density);
        applyExpandedWidthImmediate(clamped);
        return true;
    }

    private void updateGripVisualState() {
        boolean active = pressing || dividerFocused;
        boolean elevated = hovering && !pressing;
        if (dividerGrip != null) {
            dividerGrip.setBackgroundResource(active
                    ? R.drawable.bg_divider_grip_active
                    : R.drawable.bg_divider_grip);
            dividerGrip.animate().cancel();
            dividerGrip.animate()
                    .scaleX(active ? 1.35f : (elevated ? 1.18f : 1f))
                    .scaleY(active ? 1.22f : (elevated ? 1.08f : 1f))
                    .alpha(active ? 1f : (elevated ? GRIP_HOVER_ALPHA : GRIP_IDLE_ALPHA))
                    .setDuration(active ? 110 : (elevated ? 140 : 200))
                    .setInterpolator(SPLIT_INTERPOLATOR)
                    .start();
        }
        if (dividerHairline != null) {
            dividerHairline.animate().cancel();
            dividerHairline.animate()
                    .alpha(active || elevated ? 1f : HAIRLINE_IDLE_ALPHA)
                    .scaleX(active ? 1.5f : 1f)
                    .setDuration(active ? 110 : 180)
                    .setInterpolator(SPLIT_INTERPOLATOR)
                    .start();
        }
    }

    private void setLeftMargin(View v, int marginPx) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams mlp = (ViewGroup.MarginLayoutParams) lp;
            if (mlp.getMarginStart() != marginPx) {
                mlp.setMarginStart(marginPx);
                v.setLayoutParams(mlp);
            }
        }
    }

    private int getLeftMargin(View v) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        return (lp instanceof ViewGroup.MarginLayoutParams) ? ((ViewGroup.MarginLayoutParams) lp).getMarginStart() : 0;
    }

    /**
     * Zero-squish hardware-accelerated slide animation for Library collapse/expand:
     * keeps {@code libraryPane} at its fixed expanded width while sliding {@code marginStart}
     * smoothly off-screen so LibraryFragment never re-measures or wraps text mid-flight,
     * while Studio glides open in lockstep.
     */
    private void animateLibraryWidth(int fromPx, int toPx, boolean collapsing) {
        cancelAnimator();
        final int fixedPaneW = Math.max(fromPx, toPx);
        final int dividerW = resolveDividerWidthPx();
        final int hiddenMargin = -(fixedPaneW + dividerW);

        setFixedWidth(libraryPane, fixedPaneW);
        ensureStudioFlexWeight();
        libraryPane.setLayerType(View.LAYER_TYPE_HARDWARE, null);

        final int startMargin;
        final int endMargin;
        if (collapsing) {
            startMargin = getLeftMargin(libraryPane);
            endMargin = hiddenMargin;
        } else {
            int curM = libraryPane.getVisibility() == View.VISIBLE ? getLeftMargin(libraryPane) : hiddenMargin;
            startMargin = curM < 0 ? curM : hiddenMargin;
            endMargin = 0;
            setLeftMargin(libraryPane, startMargin);
        }

        final float startAlpha = collapsing ? libraryPane.getAlpha() : Math.min(libraryPane.getAlpha(), 0.15f);
        final float endAlpha = collapsing ? 0f : 1f;
        final float startDividerAlpha = dividerGutter != null ? dividerGutter.getAlpha() : 1f;
        final float endDividerAlpha = collapsing ? 0f : 1f;

        widthAnimator = ValueAnimator.ofInt(startMargin, endMargin);
        widthAnimator.setDuration(COLLAPSE_ANIM_MS);
        widthAnimator.setInterpolator(SPLIT_INTERPOLATOR);
        widthAnimator.addUpdateListener(anim -> {
            int marginVal = (int) anim.getAnimatedValue();
            float frac = anim.getAnimatedFraction();
            setLeftMargin(libraryPane, marginVal);
            libraryPane.setAlpha(startAlpha + (endAlpha - startAlpha) * frac);
            if (dividerGutter != null) {
                dividerGutter.setAlpha(startDividerAlpha + (endDividerAlpha - startDividerAlpha) * frac);
            }
        });
        widthAnimator.addListener(new AnimatorListenerAdapter() {
            private boolean cancelled;

            @Override
            public void onAnimationCancel(Animator animation) {
                cancelled = true;
                libraryPane.setLayerType(View.LAYER_TYPE_NONE, null);
            }

            @Override
            public void onAnimationEnd(Animator animation) {
                libraryPane.setLayerType(View.LAYER_TYPE_NONE, null);
                if (widthAnimator == animation) {
                    widthAnimator = null;
                }
                if (cancelled) return;
                if (collapsing) {
                    applyVisibilityImmediate(true);
                } else {
                    setLeftMargin(libraryPane, 0);
                    applyExpandedWidthImmediate(fixedPaneW);
                }
            }
        });
        widthAnimator.start();
    }

    private void applyVisibilityImmediate(boolean collapse) {
        if (collapse) {
            // Hide first before resetting margin/alpha so no intermediate frame flashes on screen.
            libraryPane.setVisibility(View.GONE);
            setLeftMargin(libraryPane, 0);
            libraryPane.setAlpha(1f);
            if (dividerGutter != null) {
                dividerGutter.setVisibility(View.GONE);
                dividerGutter.setAlpha(1f);
            }
        } else {
            setLeftMargin(libraryPane, 0);
            libraryPane.setVisibility(View.VISIBLE);
            libraryPane.setAlpha(1f);
            if (dividerGutter != null) {
                dividerGutter.setVisibility(View.VISIBLE);
                dividerGutter.setAlpha(1f);
            }
        }
        ensureStudioFlexWeight();
    }

    private void applyExpandedWidthImmediate(int widthPx) {
        currentLibraryWidthPx = widthPx;
        setLeftMargin(libraryPane, 0);
        libraryPane.setVisibility(View.VISIBLE);
        libraryPane.setAlpha(1f);
        setFixedWidth(libraryPane, widthPx);
        if (dividerGutter != null) {
            dividerGutter.setVisibility(View.VISIBLE);
            dividerGutter.setAlpha(1f);
        }
        ensureStudioFlexWeight();
    }

    private void setFixedWidth(View v, int widthPx) {
        ViewGroup.LayoutParams lp = v.getLayoutParams();
        if (lp instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
            if (llp.width != widthPx || llp.weight != 0f) {
                llp.width = widthPx;
                llp.weight = 0f;
                v.setLayoutParams(llp);
            }
        } else if (lp != null && lp.width != widthPx) {
            lp.width = widthPx;
            v.setLayoutParams(lp);
        }
    }

    private void ensureStudioFlexWeight() {
        if (studioContainer == null) return;
        ViewGroup.LayoutParams lp = studioContainer.getLayoutParams();
        if (lp instanceof LinearLayout.LayoutParams) {
            LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) lp;
            if (llp.width != 0 || llp.weight != 1f) {
                llp.width = 0;
                llp.weight = 1f;
                studioContainer.setLayoutParams(llp);
            }
        }
    }

    private static int getLayoutWidth(View v) {
        return v != null && v.getLayoutParams() != null ? v.getLayoutParams().width : 0;
    }

    private void cancelAnimator() {
        if (widthAnimator != null) {
            widthAnimator.cancel();
            widthAnimator = null;
        }
    }

    private int dp(int value) {
        return Math.round(value * density);
    }
}
