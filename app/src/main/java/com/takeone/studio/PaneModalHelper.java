package com.takeone.studio;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.View;
import android.view.ViewParent;
import android.view.Window;
import android.view.WindowManager;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Sizes and centers modal {@link Dialog} windows generously on single-pane
 * phones and cleanly over their owning pane ({@code R.id.libraryPane} or
 * {@code R.id.studioPane}/{@code R.id.studioContainer}) in active two-pane
 * split layouts, so dialogs never appear small or squeezed, never straddle
 * the split divider, and stay bounded within 92% of screen height.
 */
public final class PaneModalHelper {

    /** Standard backdrop dim amount shared by all centered TakeOne modal dialogs. */
    public static final float MODAL_DIM_AMOUNT = 0.68f;

    /** Single-pane horizontal margin (each side) for standard modals (24dp total). */
    private static final int SINGLE_STD_MARGIN_TOTAL_DP = 24;
    /** Single-pane horizontal margin (each side) for wide modals (20dp total). */
    private static final int SINGLE_WIDE_MARGIN_TOTAL_DP = 20;
    /** Single-pane maximum width for standard modals. */
    private static final int SINGLE_STD_MAX_WIDTH_DP = 420;
    /** Single-pane maximum width for wide modals. */
    private static final int SINGLE_WIDE_MAX_WIDTH_DP = 480;

    /** Two-pane preferred horizontal margin total inside the owning pane (32dp total). */
    private static final int TWO_PANE_MARGIN_TOTAL_DP = 32;
    /** Two-pane minimum horizontal margin total inside the owning pane (20dp total). */
    private static final int TWO_PANE_MIN_MARGIN_TOTAL_DP = 20;
    /** Two-pane maximum width for standard modals. */
    private static final int TWO_PANE_STD_MAX_WIDTH_DP = 460;
    /** Two-pane maximum width for wide Studio modals. */
    private static final int TWO_PANE_WIDE_MAX_WIDTH_DP = 520;
    /** Minimum comfortable width floor in two-pane mode (capped by paneWidth - 20dp). */
    private static final int TWO_PANE_MIN_COMFORTABLE_WIDTH_DP = 320;

    /** Maximum dialog height as a fraction of the host window height. */
    private static final float MAX_HEIGHT_FRACTION = 0.92f;

    private static final class Placement {
        @Nullable final WeakReference<Activity> activity;
        @Nullable final WeakReference<View> anchorPane;
        final int paneViewId;
        final boolean wide;

        Placement(@Nullable Activity activity,
                  @Nullable View anchorPane,
                  int paneViewId,
                  boolean wide) {
            this.activity = activity != null ? new WeakReference<>(activity) : null;
            this.anchorPane = anchorPane != null ? new WeakReference<>(anchorPane) : null;
            this.paneViewId = paneViewId;
            this.wide = wide;
        }
    }

    /**
     * Tracks centered dialogs and their placement metadata so open modals can
     * be re-centered on fold/rotation and safely dismissed on Activity destroy.
     */
    private static final WeakHashMap<Dialog, Placement> ACTIVE_DIALOGS = new WeakHashMap<>();
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private static final WeakHashMap<Dialog, View.OnAttachStateChangeListener> DETACH_LISTENERS =
            new WeakHashMap<>();

    private PaneModalHelper() {}

    /**
     * Sizes and centers {@code dialog} over the pane that contains
     * {@code anchorPane} when active two-pane mode is visible; otherwise sizes
     * and centers it comfortably on screen. Preserves wide sizing if already
     * applied to {@code dialog}.
     */
    public static void centerOverPane(@NonNull Dialog dialog, @Nullable View anchorPane) {
        centerOverPane(dialog, anchorPane, isMarkedWide(dialog));
    }

    /**
     * Sizes and centers {@code dialog} over the pane that contains
     * {@code anchorPane} when active two-pane mode is visible; otherwise sizes
     * and centers it comfortably on screen.
     *
     * @param wide {@code true} for wide modals (Recording Settings, Teleprompter
     *             Editor, FX Presets, option lists, Spectrum Analyzer).
     */
    public static void centerOverPane(@NonNull Dialog dialog,
                                      @Nullable View anchorPane,
                                      boolean wide) {
        centerOverPaneInternal(dialog, null, anchorPane, View.NO_ID, wide);
    }

    /**
     * Centers {@code dialog} over the pane identified by {@code paneViewId}
     * (for example {@code R.id.studioContainer}, {@code R.id.studioPane}, or
     * {@code R.id.libraryPane}) when {@code activity} is in active two-pane mode.
     */
    public static void centerOverPane(@NonNull Dialog dialog,
                                      @Nullable Activity activity,
                                      int paneViewId) {
        centerOverPane(dialog, activity, paneViewId, isMarkedWide(dialog));
    }

    /**
     * Centers {@code dialog} over the pane identified by {@code paneViewId}
     * when {@code activity} is in active two-pane mode, using standard or wide
     * modal width bounds.
     */
    public static void centerOverPane(@NonNull Dialog dialog,
                                      @Nullable Activity activity,
                                      int paneViewId,
                                      boolean wide) {
        Activity host = activity != null ? activity : resolveActivity(dialog.getContext());
        if (host == null) {
            host = dialog.getOwnerActivity();
        }
        View targetPane = null;
        if (host != null) {
            targetPane = host.findViewById(paneViewId);
            if ((targetPane == null || targetPane.getWidth() <= 0)
                    && paneViewId == R.id.studioContainer) {
                targetPane = host.findViewById(R.id.studioPane);
            }
        }
        centerOverPaneInternal(dialog, host, targetPane, paneViewId, wide);
    }

    private static void centerOverPaneInternal(@NonNull Dialog dialog,
                                               @Nullable Activity explicitActivity,
                                               @Nullable View anchorPane,
                                               int paneViewId,
                                               boolean wide) {
        Window w = dialog.getWindow();
        if (w == null) return;

        ensureSmoothAnimations(w);

        Activity activity = explicitActivity;
        if (activity == null) {
            activity = resolveActivity(
                    anchorPane != null ? anchorPane.getContext() : dialog.getContext());
        }
        if (activity == null) {
            activity = dialog.getOwnerActivity();
        }

        synchronized (ACTIVE_DIALOGS) {
            ACTIVE_DIALOGS.put(dialog, new Placement(activity, anchorPane, paneViewId, wide));
        }
        AdMobManager.registerModalDialog(dialog);
        attachModalDetachListener(dialog, w);

        if (activity == null) {
            applySinglePaneCentering(dialog, w, null, wide);
            return;
        }

        View libraryPane = activity.findViewById(R.id.libraryPane);
        View studioPane = resolveStudioPane(activity);
        if (!isTwoPaneActive(libraryPane, studioPane)) {
            applySinglePaneCentering(dialog, w, activity, wide);
            return;
        }

        View owningPane = resolveOwningPane(anchorPane, libraryPane, studioPane);
        if (owningPane == null || owningPane.getWidth() <= 0) {
            applySinglePaneCentering(dialog, w, activity, wide);
            return;
        }

        applyPaneCentering(dialog, w, activity, owningPane, wide);
    }

    private static void attachModalDetachListener(@NonNull Dialog dialog, @NonNull Window w) {
        View decor = w.getDecorView();
        if (decor == null) return;
        View.OnAttachStateChangeListener listener;
        final WeakReference<Dialog> dialogRef = new WeakReference<>(dialog);
        synchronized (DETACH_LISTENERS) {
            if (DETACH_LISTENERS.containsKey(dialog)) {
                return;
            }
            listener = new View.OnAttachStateChangeListener() {
                @Override
                public void onViewAttachedToWindow(@NonNull View v) {
                }

                @Override
                public void onViewDetachedFromWindow(@NonNull View v) {
                    v.removeOnAttachStateChangeListener(this);
                    Dialog d = dialogRef.get();
                    if (d != null) {
                        View.OnAttachStateChangeListener removed;
                        synchronized (DETACH_LISTENERS) {
                            removed = DETACH_LISTENERS.remove(d);
                        }
                        if (removed == null) {
                            return;
                        }
                        synchronized (ACTIVE_DIALOGS) {
                            ACTIVE_DIALOGS.remove(d);
                        }
                        AdMobManager.unregisterModalDialog(d);
                    }
                }
            };
            DETACH_LISTENERS.put(dialog, listener);
        }
        decor.addOnAttachStateChangeListener(listener);
        if (!decor.isAttachedToWindow()) {
            final WeakReference<View> decorRef = new WeakReference<>(decor);
            MAIN_HANDLER.post(() -> {
                Dialog d = dialogRef.get();
                if (d == null || d.isShowing()) {
                    return;
                }
                View.OnAttachStateChangeListener removed;
                synchronized (DETACH_LISTENERS) {
                    removed = DETACH_LISTENERS.remove(d);
                }
                if (removed == null) {
                    return;
                }
                View dv = decorRef.get();
                if (dv != null) {
                    dv.removeOnAttachStateChangeListener(removed);
                }
                synchronized (ACTIVE_DIALOGS) {
                    ACTIVE_DIALOGS.remove(d);
                }
                AdMobManager.unregisterModalDialog(d);
            });
        }
    }

    /**
     * Re-centers all currently showing dialogs owned by {@code activity} after
     * a configuration change (fold/unfold, rotation, split resize).
     */
    public static void recenterAll(@Nullable Activity activity) {
        if (activity == null) return;
        final List<Map.Entry<Dialog, Placement>> snapshot;
        synchronized (ACTIVE_DIALOGS) {
            snapshot = new ArrayList<>(ACTIVE_DIALOGS.entrySet());
        }
        for (Map.Entry<Dialog, Placement> entry : snapshot) {
            Dialog d = entry.getKey();
            Placement p = entry.getValue();
            if (d == null || p == null || !d.isShowing()) {
                if (d != null) {
                    synchronized (ACTIVE_DIALOGS) {
                        ACTIVE_DIALOGS.remove(d);
                    }
                }
                continue;
            }
            Activity owner = resolveOwnerActivity(d, p);
            if (owner != activity) continue;
            if (p.paneViewId != View.NO_ID) {
                centerOverPane(d, activity, p.paneViewId, p.wide);
            } else {
                View anchor = p.anchorPane != null ? p.anchorPane.get() : null;
                centerOverPane(d, anchor, p.wide);
            }
        }
    }

    /**
     * Re-runs window-insets height clamping for a currently showing dialog after
     * dynamic content visibility or text updates.
     */
    public static void reclampHeight(@Nullable Dialog dialog) {
        if (dialog == null || !dialog.isShowing() || dialog.getWindow() == null) return;
        View decor = dialog.getWindow().getDecorView();
        if (decor != null) {
            decor.post(() -> {
                if (dialog.isShowing()) {
                    ViewCompat.requestApplyInsets(decor);
                }
            });
        }
    }

    /**
     * Safely dismisses all tracked dialogs owned by {@code activity} (for
     * example in {@code Activity.onDestroy()}) to prevent {@code WindowLeaked}.
     */
    public static void dismissAllForActivity(@Nullable Activity activity) {
        if (activity == null) return;
        List<Map.Entry<Dialog, Placement>> snapshot;
        synchronized (ACTIVE_DIALOGS) {
            snapshot = new ArrayList<>(ACTIVE_DIALOGS.entrySet());
        }
        for (Map.Entry<Dialog, Placement> entry : snapshot) {
            Dialog d = entry.getKey();
            Placement p = entry.getValue();
            if (d == null) continue;
            Activity owner = resolveOwnerActivity(d, p);
            if (owner != activity) continue;
            synchronized (ACTIVE_DIALOGS) {
                ACTIVE_DIALOGS.remove(d);
            }
            View.OnAttachStateChangeListener listener;
            synchronized (DETACH_LISTENERS) {
                listener = DETACH_LISTENERS.remove(d);
            }
            if (listener != null && d.getWindow() != null && d.getWindow().getDecorView() != null) {
                d.getWindow().getDecorView().removeOnAttachStateChangeListener(listener);
            }
            AdMobManager.unregisterModalDialog(d);
            if (d.isShowing()) {
                try {
                    d.dismiss();
                } catch (Exception ignored) {
                }
            }
        }
    }

    @Nullable
    private static Activity resolveOwnerActivity(@NonNull Dialog d, @Nullable Placement p) {
        Activity owner = (p != null && p.activity != null) ? p.activity.get() : null;
        if (owner == null) {
            owner = resolveActivity(d.getContext());
        }
        if (owner == null) {
            owner = d.getOwnerActivity();
        }
        return owner;
    }

    /**
     * Unwraps a {@link Context} (including {@link ContextWrapper} / theme
     * wrappers used by {@link Dialog}) to locate the underlying {@link Activity}.
     */
    @Nullable
    public static Activity resolveActivity(@Nullable Context ctx) {
        Context c = ctx;
        while (c instanceof ContextWrapper) {
            if (c instanceof Activity) {
                return (Activity) c;
            }
            Context base = ((ContextWrapper) c).getBaseContext();
            if (base == c) break;
            c = base;
        }
        return null;
    }

    /**
     * Ensures the dialog window uses the app's smooth scale+fade animation style
     * when no explicit animation style has been assigned.
     */
    public static void ensureSmoothAnimations(@Nullable Window w) {
        if (w == null) return;
        WindowManager.LayoutParams lp = w.getAttributes();
        if (lp != null && lp.windowAnimations == 0) {
            w.setWindowAnimations(R.style.ModalAnim);
        }
    }

    private static boolean isMarkedWide(@NonNull Dialog dialog) {
        final Placement p;
        synchronized (ACTIVE_DIALOGS) {
            p = ACTIVE_DIALOGS.get(dialog);
        }
        if (p != null && p.wide) {
            return true;
        }
        Window w = dialog.getWindow();
        if (w == null) return false;
        WindowManager.LayoutParams lp = w.getAttributes();
        return lp != null && lp.width > dp(dialog.getContext(), SINGLE_STD_MAX_WIDTH_DP);
    }

    @Nullable
    private static View resolveStudioPane(@NonNull Activity activity) {
        View studioPane = activity.findViewById(R.id.studioPane);
        if (studioPane != null && studioPane.getVisibility() == View.VISIBLE
                && studioPane.getWidth() > 0) {
            return studioPane;
        }
        return activity.findViewById(R.id.studioContainer);
    }

    private static boolean isTwoPaneActive(@Nullable View libraryPane,
                                           @Nullable View studioPane) {
        return libraryPane != null
                && studioPane != null
                && libraryPane.getVisibility() == View.VISIBLE
                && libraryPane.getWidth() > 0
                && studioPane.getVisibility() == View.VISIBLE
                && studioPane.getWidth() > 0;
    }

    @Nullable
    private static View resolveOwningPane(@Nullable View anchor,
                                          @NonNull View libraryPane,
                                          @NonNull View studioPane) {
        if (anchor == null) return null;
        View cursor = anchor;
        while (cursor != null) {
            int id = cursor.getId();
            if (cursor == studioPane || id == R.id.studioPane || id == R.id.studioContainer) {
                return studioPane;
            }
            if (cursor == libraryPane || id == R.id.libraryPane) {
                return libraryPane;
            }
            ViewParent parent = cursor.getParent();
            cursor = (parent instanceof View) ? (View) parent : null;
        }
        return null;
    }

    private static void applySinglePaneCentering(@NonNull Dialog dialog,
                                                 @NonNull Window w,
                                                 @Nullable Activity activity,
                                                 boolean wide) {
        Context ctx = dialog.getContext();
        int screenWidth = resolveWindowWidth(ctx, activity);
        int screenHeight = resolveWindowHeight(ctx, activity);
        Insets safeInsets = resolveSafeInsets(activity, w);
        int safeWidth = Math.max(1, screenWidth - safeInsets.left - safeInsets.right);

        int marginTotalPx = dp(ctx, wide ? SINGLE_WIDE_MARGIN_TOTAL_DP : SINGLE_STD_MARGIN_TOTAL_DP);
        int maxWidthPx = dp(ctx, wide ? SINGLE_WIDE_MAX_WIDTH_DP : SINGLE_STD_MAX_WIDTH_DP);
        int dialogWidth = Math.max(1, Math.min(safeWidth - marginTotalPx, maxWidthPx));
        int safeOffsetX = (safeInsets.left - safeInsets.right) / 2;

        applyWindowLayoutAndMaxHeight(w, dialogWidth, safeOffsetX, screenHeight);
    }

    private static void applyPaneCentering(@NonNull Dialog dialog,
                                           @NonNull Window w,
                                           @NonNull Activity activity,
                                           @NonNull View pane,
                                           boolean wide) {
        Context ctx = dialog.getContext();
        int windowWidth = resolveWindowWidth(ctx, activity);
        int windowHeight = resolveWindowHeight(ctx, activity);
        int paneWidth = pane.getWidth();
        if (windowWidth <= 0 || paneWidth <= 0) {
            applySinglePaneCentering(dialog, w, activity, wide);
            return;
        }

        Insets safeInsets = resolveSafeInsets(activity, w);
        int safeWindowWidth = Math.max(1, windowWidth - safeInsets.left - safeInsets.right);

        int preferredMarginPx = dp(ctx, TWO_PANE_MARGIN_TOTAL_DP);
        int minMarginPx = dp(ctx, TWO_PANE_MIN_MARGIN_TOTAL_DP);
        int maxWidthPx = dp(ctx, wide ? TWO_PANE_WIDE_MAX_WIDTH_DP : TWO_PANE_STD_MAX_WIDTH_DP);
        int comfortableFloorPx = Math.min(
                Math.max(1, paneWidth - minMarginPx),
                dp(ctx, TWO_PANE_MIN_COMFORTABLE_WIDTH_DP));

        int preferredWidth = Math.min(Math.max(1, paneWidth - preferredMarginPx), maxWidthPx);
        int dialogWidth = Math.max(preferredWidth, comfortableFloorPx);
        dialogWidth = Math.max(1, Math.min(dialogWidth, safeWindowWidth - minMarginPx));

        int[] paneLoc = new int[2];
        pane.getLocationInWindow(paneLoc);
        int paneCenterX = paneLoc[0] + paneWidth / 2;
        int screenCenterX = windowWidth / 2;
        int rawDx = paneCenterX - screenCenterX;

        int edgeMarginPx = minMarginPx / 2;
        int baseLeft = (windowWidth - dialogWidth) / 2;
        int minLeft = safeInsets.left + edgeMarginPx;
        int maxLeft = Math.max(minLeft, windowWidth - safeInsets.right - dialogWidth - edgeMarginPx);
        int clampedLeft = Math.max(minLeft, Math.min(maxLeft, baseLeft + rawDx));

        applyWindowLayoutAndMaxHeight(w, dialogWidth, clampedLeft - baseLeft, windowHeight);
    }

    private static void applyWindowLayoutAndMaxHeight(@NonNull Window w,
                                                      int dialogWidth,
                                                      int offsetX,
                                                      int screenHeight) {
        w.setLayout(dialogWidth, WindowManager.LayoutParams.WRAP_CONTENT);
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.width = dialogWidth;
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        lp.gravity = Gravity.CENTER;
        lp.x = offsetX;
        lp.y = 0;
        lp.horizontalMargin = 0f;
        w.setAttributes(lp);

        View decor = w.getDecorView();
        if (decor != null) {
            decor.setPadding(0, 0, 0, 0);
            clampHeightIfNeeded(w, decor, dialogWidth, screenHeight);
        }
    }

    private static void clampHeightIfNeeded(@NonNull final Window w,
                                            @NonNull final View decor,
                                            final int dialogWidth,
                                            final int screenHeight) {
        ViewCompat.setOnApplyWindowInsetsListener(decor, (v, insets) -> {
            Insets safeBars = insets.getInsets(
                    WindowInsetsCompat.Type.systemBars()
                            | WindowInsetsCompat.Type.displayCutout());
            Insets ime = insets.getInsets(WindowInsetsCompat.Type.ime());
            int hostHeight = screenHeight > 0
                    ? screenHeight
                    : v.getResources().getDisplayMetrics().heightPixels;
            int availableHeight = Math.max(1,
                    hostHeight - safeBars.top - Math.max(safeBars.bottom, ime.bottom));
            int maxCap = Math.max(1, Math.round(availableHeight * MAX_HEIGHT_FRACTION));
            v.measure(
                    View.MeasureSpec.makeMeasureSpec(dialogWidth, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            int desiredHeight = v.getMeasuredHeight();
            int clampedHeight = desiredHeight > 0
                    ? Math.min(desiredHeight, maxCap)
                    : maxCap;
            int targetHeight = (desiredHeight > 0 && desiredHeight <= maxCap)
                    ? WindowManager.LayoutParams.WRAP_CONTENT
                    : clampedHeight;
            WindowManager.LayoutParams lp = w.getAttributes();
            if (lp != null && lp.height != targetHeight) {
                w.setLayout(dialogWidth, targetHeight);
            }
            return insets;
        });
        decor.post(() -> ViewCompat.requestApplyInsets(decor));
    }

    @NonNull
    private static Insets resolveSafeInsets(@Nullable Activity activity,
                                            @Nullable Window fallbackWindow) {
        View decorView = (activity != null && activity.getWindow() != null)
                ? activity.getWindow().getDecorView() : null;
        if (decorView == null && fallbackWindow != null) {
            decorView = fallbackWindow.getDecorView();
        }
        if (decorView != null) {
            WindowInsetsCompat rootInsets = ViewCompat.getRootWindowInsets(decorView);
            if (rootInsets != null) {
                return rootInsets.getInsets(
                        WindowInsetsCompat.Type.systemBars()
                                | WindowInsetsCompat.Type.displayCutout());
            }
        }
        return Insets.NONE;
    }

    private static int resolveWindowWidth(@NonNull Context ctx, @Nullable Activity activity) {
        View decorView = (activity != null && activity.getWindow() != null)
                ? activity.getWindow().getDecorView() : null;
        if (decorView != null && decorView.getWidth() > 0) {
            return decorView.getWidth();
        }
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        return dm.widthPixels;
    }

    private static int resolveWindowHeight(@NonNull Context ctx, @Nullable Activity activity) {
        View decorView = (activity != null && activity.getWindow() != null)
                ? activity.getWindow().getDecorView() : null;
        if (decorView != null && decorView.getHeight() > 0) {
            return decorView.getHeight();
        }
        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        return dm.heightPixels;
    }

    private static int dp(@NonNull Context ctx, int dp) {
        return Math.round(dp * ctx.getResources().getDisplayMetrics().density);
    }
}
