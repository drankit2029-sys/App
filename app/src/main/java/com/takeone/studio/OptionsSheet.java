package com.takeone.studio;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.Gravity;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.OvershootInterpolator;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.graphics.Insets;
import androidx.core.view.ViewCompat;
import androidx.core.view.WindowInsetsCompat;

import java.lang.ref.WeakReference;
import java.util.List;

/**
 * Centered modal dialogs (overlaying the current screen) replacing the old
 * bottom sheets. Sort options appear as distinct pills, rename is a centered
 * input modal, deletes ask for confirmation, and every success/failure gets
 * its own styled popup. All dialogs pop/scale in and out with generous,
 * comfortable widths in both single-pane and two-pane modes.
 */
public final class OptionsSheet {

    /** Maximum width in dp for standard centered dialogs on single-pane screens. */
    public static final int MAX_DIALOG_WIDTH_DP = 420;
    /** Maximum width in dp for wide centered dialogs on single-pane screens. */
    public static final int MAX_WIDE_DIALOG_WIDTH_DP = 480;
    /** Maximum width in dp for the 2-pane landscape Recording Settings dialog. */
    public static final int MAX_SETTINGS_LAND_WIDTH_DP = 520;

    private OptionsSheet() {}

    private static WeakReference<View> pendingAnchor;

    /**
     * Registers the view (or pane) that triggered the next modal dialog so
     * {@link PaneModalHelper} centers it over the owning pane in two-pane mode.
     * Consumed and cleared automatically inside {@link #styleAsCentered} /
     * {@link #styleAsWideCentered} / {@link #styleAsCenteredWithMaxWidth}.
     */
    public static void setAnchorView(@Nullable View anchor) {
        pendingAnchor = anchor != null ? new WeakReference<>(anchor) : null;
    }

    @Nullable
    private static View consumeAnchorView() {
        View anchor = pendingAnchor != null ? pendingAnchor.get() : null;
        pendingAnchor = null;
        return anchor;
    }

    private static java.lang.ref.WeakReference<Dialog> activeTopPopup;
    private static final Handler TOP_POPUP_HANDLER =
            new Handler(Looper.getMainLooper());

    private static final androidx.core.view.AccessibilityDelegateCompat BUTTON_ROLE_DELEGATE =
            new androidx.core.view.AccessibilityDelegateCompat() {
                @Override
                public void onInitializeAccessibilityNodeInfo(
                        @NonNull View host,
                        @NonNull androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(android.widget.Button.class.getName());
                }
            };

    private static final androidx.core.view.AccessibilityDelegateCompat RADIO_ROLE_DELEGATE =
            new androidx.core.view.AccessibilityDelegateCompat() {
                @Override
                public void onInitializeAccessibilityNodeInfo(
                        @NonNull View host,
                        @NonNull androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(android.widget.RadioButton.class.getName());
                    info.setCheckable(true);
                    info.setChecked(host.isSelected());
                }
            };

    static void applyButtonRole(@Nullable View v) {
        if (v != null) {
            v.setFocusable(true);
            ViewCompat.setAccessibilityDelegate(v, BUTTON_ROLE_DELEGATE);
        }
    }

    static void applyRadioRole(@Nullable View v) {
        if (v != null) {
            ViewCompat.setAccessibilityDelegate(v, RADIO_ROLE_DELEGATE);
        }
    }

    public static final class Item {
        public final int icon;
        public final String label;
        public final String sub;
        public final boolean destructive;
        public final boolean checked;
        public final Runnable action;

        public Item(int icon, String label, boolean destructive, boolean checked,
                    Runnable action) {
            this(icon, label, null, destructive, checked, action);
        }

        public Item(int icon, String label, String sub, boolean destructive,
                    boolean checked, Runnable action) {
            this.icon = icon;
            this.label = label;
            this.sub = sub;
            this.destructive = destructive;
            this.checked = checked;
            this.action = action;
        }

        public static Item of(int icon, String label, Runnable action) {
            return new Item(icon, label, false, false, action);
        }

        public static Item danger(int icon, String label, Runnable action) {
            return new Item(icon, label, true, false, action);
        }

        /** Two-line row: title + smaller spec line (presets, save formats). */
        public static Item detail(String label, String sub, boolean checked,
                                  Runnable action) {
            return new Item(0, label, sub, false, checked, action);
        }

        /** Two-line row with a leading icon. */
        public static Item detail(int icon, String label, String sub,
                                  boolean checked, Runnable action) {
            return new Item(icon, label, sub, false, checked, action);
        }
    }

    /** One save-format toggle chip inside the unified recording dialog. */
    public static final class Chip {
        public final String label;
        /** Approximate storage per minute, e.g. "17 MB/min". */
        public final String size;
        public final boolean checked;
        public final Runnable action;

        public Chip(String label, String size, boolean checked,
                    Runnable action) {
            this.label = label;
            this.size = size;
            this.checked = checked;
            this.action = action;
        }

        public static Chip of(String label, String size, boolean checked,
                              Runnable action) {
            return new Chip(label, size, checked, action);
        }
    }

    /**
     * Live state behind the unified recording dialog. Lists are re-queried
     * after every tap so checkmarks follow the actual selection; order must
     * be stable across calls.
     */
    public interface SettingsState {
        java.util.List<Item> presets();
        java.util.List<Chip> formats();
        String formatHint();
    }

    public interface SaveCallback {
        void onSave(String text);
    }

    /** Input modal that also reports when the user backs out / cancels. */
    public static void showInputWithCancel(Context ctx, String title, String initial,
                                           String saveLabel, SaveCallback callback,
                                           Runnable onCancel) {
        showInputInternal(ctx, title, initial, saveLabel, callback, onCancel, false);
    }

    /**
     * Same, but {@code allowSame} skips the "already the current name" error so
     * accepting the suggested default is one tap.
     */
    public static void showInputWithCancel(Context ctx, String title, String initial,
                                           String saveLabel, SaveCallback callback,
                                           Runnable onCancel, boolean allowSame) {
        showInputInternal(ctx, title, initial, saveLabel, callback, onCancel, allowSame);
    }

    // ---- centered pill options (sort, export, …) ----

    public static void show(Context ctx, String title, List<Item> items) {
        showOptions(ctx, title, null, items);
    }

    public static Dialog showOptions(Context ctx, String title, String subtitle,
                                     List<Item> items) {
        Dialog dialog = new Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_options, null);
        dialog.setContentView(root);

        TextView titleView = root.findViewById(R.id.dialogTitle);
        titleView.setText(title);
        TextView subView = root.findViewById(R.id.dialogSubtitle);
        if (subtitle != null && !subtitle.isEmpty()) {
            subView.setText(subtitle);
            subView.setVisibility(View.VISIBLE);
        }

        ScrollView optScroll = root.findViewById(R.id.optScroll);
        attachScrollEdgeFades(optScroll,
                root.findViewById(R.id.optScrollFadeTop),
                root.findViewById(R.id.optScrollFadeBottom));

        LinearLayout container = root.findViewById(R.id.dialogOptions);
        LayoutInflater inflater = LayoutInflater.from(ctx);
        for (int i = 0; i < items.size(); i++) {
            final Item item = items.get(i);
            View pillWrap = new FrameLayout(ctx);
            LinearLayout.LayoutParams wrapLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) wrapLp.topMargin = dp(ctx, 8);
            pillWrap.setLayoutParams(wrapLp);

            View row = inflater.inflate(R.layout.dialog_pill_row, (FrameLayout) pillWrap, false);
            row.setBackgroundResource(item.checked
                    ? R.drawable.bg_pill_option_selected
                    : R.drawable.bg_pill_option);
            TextView label = row.findViewById(R.id.pillLabel);
            label.setText(item.label);
            if (item.destructive) {
                label.setTextColor(0xFFFF8078);
            } else if (item.checked) {
                label.setTextColor(0xFFF2F4F7);
            }
            TextView sub = row.findViewById(R.id.pillSub);
            if (sub != null) {
                if (item.sub != null && !item.sub.isEmpty()) {
                    sub.setText(item.sub);
                    sub.setVisibility(View.VISIBLE);
                } else {
                    sub.setVisibility(View.GONE);
                }
            }
            ImageView iconView = row.findViewById(R.id.pillIcon);
            if (item.icon != 0) {
                iconView.setImageResource(item.icon);
            } else {
                iconView.setImageResource(R.drawable.ic_wave);
            }
            iconView.setAlpha(item.checked ? 1f : 0.8f);
            iconView.setColorFilter(item.destructive
                    ? 0xFFFF8078 : 0xFFF2F4F7);
            iconView.setVisibility(View.VISIBLE);
            ImageView check = row.findViewById(R.id.pillCheck);
            check.setColorFilter(0xFFFF3B30);
            check.setVisibility(item.checked ? View.VISIBLE : View.GONE);

            ViewCompat.setAccessibilityDelegate(row,
                    new androidx.core.view.AccessibilityDelegateCompat() {
                        @Override
                        public void onInitializeAccessibilityNodeInfo(
                                @NonNull View host,
                                @NonNull androidx.core.view.accessibility.AccessibilityNodeInfoCompat info) {
                            super.onInitializeAccessibilityNodeInfo(host, info);
                            info.setClassName(android.widget.Button.class.getName());
                            info.setCheckable(true);
                            info.setChecked(item.checked);
                        }
                    });
            PressAnim.apply(row);
            final boolean[] settled = {false};
            row.setOnClickListener(v -> {
                if (settled[0]) return;
                settled[0] = true;
                Runnable finish = () -> {
                    dialog.dismiss();
                    if (item.action != null) item.action.run();
                };
                if (PressAnim.areAnimatorsEnabled(ctx) && v.isLaidOut()) {
                    v.postDelayed(finish, 55L);
                } else {
                    finish.run();
                }
            });
            ((FrameLayout) pillWrap).addView(row);
            container.addView(pillWrap);

            // Staggered entrance: each pill slides up + fades in.
            if (PressAnim.areAnimatorsEnabled(ctx)) {
                row.setAlpha(0f);
                row.setTranslationY(dp(ctx, 14));
                row.animate()
                        .alpha(1f).translationY(0f)
                        .setStartDelay(60 + i * 55L)
                        .setDuration(260)
                        .setInterpolator(new DecelerateInterpolator(1.4f))
                        .start();
            }
        }

        TextView cancel = root.findViewById(R.id.dialogCancel);
        cancel.setText(ctx.getString(R.string.cancel));
        applyButtonRole(cancel);
        PressAnim.apply(cancel);
        cancel.setOnClickListener(v -> dialog.dismiss());

        styleAsWideCentered(dialog);
        dialog.show();
        return dialog;
    }

    /**
     * Two primary choices rendered side by side, with the redundant bottom
     * Cancel button removed. Used by the Back/Stop/Edit/Trim modals.
     */
    public static Dialog showTwoChoiceModal(Context ctx, String title,
                                            String subtitle,
                                            Item first, Item second) {
        Dialog dialog = new Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_options, null);
        dialog.setContentView(root);

        TextView titleView = root.findViewById(R.id.dialogTitle);
        titleView.setText(title != null ? title : "");
        ViewCompat.setAccessibilityHeading(titleView, true);
        TextView subView = root.findViewById(R.id.dialogSubtitle);
        if (subtitle != null && !subtitle.isEmpty()) {
            subView.setText(subtitle);
            subView.setVisibility(View.VISIBLE);
        }

        View scrollWrap = root.findViewById(R.id.optScrollWrap);
        if (scrollWrap != null) scrollWrap.setVisibility(View.GONE);
        View scroll = root.findViewById(R.id.optScroll);
        if (scroll != null) scroll.setVisibility(View.GONE);
        TextView cancel = root.findViewById(R.id.dialogCancel);
        if (cancel != null) cancel.setVisibility(View.GONE);
        LinearLayout row = root.findViewById(R.id.optHorizontalRow);
        row.setVisibility(View.VISIBLE);
        row.removeAllViews();

        Item[] pair = new Item[]{first, second};
        for (int i = 0; i < pair.length; i++) {
            Item item = pair[i];
            if (item == null) continue;
            TextView btn = new TextView(ctx);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
            if (i > 0) lp.setMarginStart(dp(ctx, 10));
            btn.setLayoutParams(lp);
            btn.setMinHeight(dp(ctx, 48));
            btn.setGravity(Gravity.CENTER);
            btn.setText(item.label);
            btn.setTextSize(14f);
            btn.setTypeface(btn.getTypeface(), android.graphics.Typeface.BOLD);
            btn.setPadding(dp(ctx, 10), dp(ctx, 8), dp(ctx, 10), dp(ctx, 8));
            if (item.icon != 0) {
                btn.setCompoundDrawablesRelativeWithIntrinsicBounds(
                        item.icon, 0, 0, 0);
                btn.setCompoundDrawablePadding(dp(ctx, 6));
            }
            if (item.destructive) {
                btn.setBackgroundResource(R.drawable.bg_btn_danger);
                btn.setTextColor(0xFFFF8078);
            } else {
                btn.setBackgroundResource(R.drawable.bg_btn_safe);
                btn.setTextColor(0xFFF2F4F7);
            }
            applyButtonRole(btn);
            btn.setFocusable(true);
            PressAnim.applyWithRipple(btn, R.drawable.ripple_rounded_16);
            btn.setOnClickListener(v -> {
                dialog.dismiss();
                if (item.action != null) item.action.run();
            });
            row.addView(btn);
        }

        styleAsCentered(dialog);
        dialog.show();
        return dialog;
    }

    // ---- unified recording settings: presets + format toggles ----

    /**
     * One dialog for everything that shapes the next take:
     * - In portrait mode: split vertically in half (presets on top, save
     *   formats below).
     * - In landscape mode: split in half side-by-side (left pane = presets,
     *   right pane = save formats), matching the 2-pane Studio UI so all
     *   options fit cleanly without overflowing.
     */
    public static Dialog showRecordingSettings(Context ctx, String title,
                                               String presetLabel, String presetHint,
                                               String formatLabel, SettingsState state,
                                               String doneLabel) {
        Dialog dialog = new Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
        boolean isLand = dm.widthPixels > dm.heightPixels;

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_modal);
        HardwareApiManager.get().setElevationCompat(root, dp(ctx, 16));
        boolean compactH = (dm.heightPixels / dm.density) < 560f;
        int pad = dp(ctx, (isLand || compactH) ? 14 : 18);
        root.setPadding(pad, pad, pad, pad);

        TextView titleView = new TextView(ctx);
        titleView.setText(title);
        titleView.setTextSize(isLand ? 16 : 18);
        titleView.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        titleView.setGravity(Gravity.CENTER);
        titleView.setTextColor(0xFFF2F4F7);
        root.addView(titleView);

        // Two-pane container: HORIZONTAL 50/50 split in landscape, VERTICAL split in portrait
        LinearLayout splitContainer = new LinearLayout(ctx);
        splitContainer.setId(R.id.dialogOptions);
        splitContainer.setOrientation(isLand ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        splitContainer.setClipToPadding(false);
        splitContainer.setPadding(0, dp(ctx, 8), 0, dp(ctx, 14));

        ScrollView bodyScroll = new ScrollView(ctx);
        bodyScroll.setScrollbarFadingEnabled(false);
        bodyScroll.setVerticalFadingEdgeEnabled(false);
        bodyScroll.setClipToPadding(false);
        bodyScroll.addView(splitContainer,
                new ScrollView.LayoutParams(
                        ScrollView.LayoutParams.MATCH_PARENT,
                        ScrollView.LayoutParams.WRAP_CONTENT));
        FrameLayout bodyWrap = wrapScrollWithEdgeFades(ctx, bodyScroll, 16);
        LinearLayout.LayoutParams splitLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
                1f);
        splitLp.topMargin = dp(ctx, (isLand || compactH) ? 6 : 8);
        root.addView(bodyWrap, splitLp);

        LinearLayout presetPane = new LinearLayout(ctx);
        presetPane.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams presetPaneLp = isLand
                ? new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                : new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        if (isLand) presetPaneLp.setMarginEnd(dp(ctx, 8));
        splitContainer.addView(presetPane, presetPaneLp);

        View divider = new View(ctx);
        divider.setBackgroundColor(0x22FFFFFF);
        LinearLayout.LayoutParams dlp = isLand
                ? new LinearLayout.LayoutParams(dp(ctx, 1), LinearLayout.LayoutParams.MATCH_PARENT)
                : new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(ctx, 1));
        if (!isLand) {
            dlp.topMargin = dp(ctx, 10);
            dlp.bottomMargin = dp(ctx, 2);
        }
        splitContainer.addView(divider, dlp);

        LinearLayout formatPane = new LinearLayout(ctx);
        formatPane.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams formatPaneLp = isLand
                ? new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                : new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        if (isLand) formatPaneLp.setMarginStart(dp(ctx, 8));
        splitContainer.addView(formatPane, formatPaneLp);

        // Populate Left / Top Half: Recording Presets
        presetPane.addView(sectionLabel(ctx, presetLabel, isLand ? 2 : 6));
        if (presetHint != null && !presetHint.isEmpty()) {
            TextView hint = new TextView(ctx);
            hint.setText(presetHint);
            hint.setTextSize(12f);
            hint.setTextColor(0xFF9AA3AF);
            LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            hlp.bottomMargin = dp(ctx, 2);
            presetPane.addView(hint, hlp);
        }

        LayoutInflater inflater = LayoutInflater.from(ctx);
        java.util.List<View> pillRows = new java.util.ArrayList<>();
        java.util.List<TextView> pillLabels = new java.util.ArrayList<>();
        java.util.List<ImageView> pillChecks = new java.util.ArrayList<>();
        java.util.List<Integer> pillDefaultColors = new java.util.ArrayList<>();
        final java.util.List<View> chipViews = new java.util.ArrayList<>();
        final java.util.List<TextView> chipNames = new java.util.ArrayList<>();
        final java.util.List<TextView> chipSizes = new java.util.ArrayList<>();
        final TextView formatHintView = new TextView(ctx);
        formatHintView.setTextSize(12f);
        formatHintView.setTextColor(0xFF9AA3AF);
        for (Item item : state.presets()) {
            final Item it = item;
            View row = inflater.inflate(R.layout.dialog_pill_row, presetPane, false);
            row.setMinimumHeight(dp(ctx, isLand ? 48 : 50));
            LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            rlp.topMargin = dp(ctx, isLand ? 5 : 6);
            presetPane.addView(row, rlp);
            TextView label = row.findViewById(R.id.pillLabel);
            label.setText(it.label);
            if (isLand) label.setTextSize(13);
            TextView sub = row.findViewById(R.id.pillSub);
            if (sub != null) {
                if (it.sub != null && !it.sub.isEmpty()) {
                    sub.setSingleLine(false);
                    sub.setMaxLines(2);
                    sub.setText(it.sub);
                    if (isLand) sub.setTextSize(12f);
                    sub.setVisibility(View.VISIBLE);
                } else {
                    sub.setVisibility(View.GONE);
                }
            }
            ImageView dot = row.findViewById(R.id.pillIcon);
            if (it.icon != 0) {
                dot.setImageResource(it.icon);
                dot.setPadding(0, 0, 0, 0);
            } else {
                dot.setImageResource(R.drawable.bg_thumb);
                int inset = dp(ctx, 5);
                dot.setPadding(inset, inset, inset, inset);
            }
            dot.setVisibility(View.VISIBLE);
            ImageView check = row.findViewById(R.id.pillCheck);
            row.setSelected(it.checked);
            applyRadioRole(row);
            pillRows.add(row);
            pillLabels.add(label);
            pillChecks.add(check);
            pillDefaultColors.add(label.getTextColors().getDefaultColor());
            PressAnim.apply(row);
            row.setOnClickListener(v -> {
                if (it.action != null) it.action.run();
                rebindSettings(state, pillRows, pillLabels, pillChecks,
                        pillDefaultColors, chipViews, chipNames, chipSizes,
                        formatHintView, true);
            });
        }

        // Populate Right / Bottom Half: Save Formats
        formatPane.addView(sectionLabel(ctx, formatLabel, isLand ? 2 : 8));
        LinearLayout.LayoutParams flp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        flp.bottomMargin = dp(ctx, 4);
        formatPane.addView(formatHintView, flp);

        android.widget.GridLayout grid = new android.widget.GridLayout(ctx);
        grid.setColumnCount(3);
        grid.setUseDefaultMargins(false);
        formatPane.addView(grid, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT));
        for (Chip chip : state.formats()) {
            final Chip c = chip;
            LinearLayout cell = new LinearLayout(ctx);
            cell.setOrientation(LinearLayout.VERTICAL);
            cell.setGravity(Gravity.CENTER);
            cell.setBackgroundResource(R.drawable.bg_chip);
            int hPad = dp(ctx, 5);
            int vPadCell = dp(ctx, isLand ? 6 : 7);
            cell.setPadding(hPad, vPadCell, hPad, vPadCell);
            cell.setMinimumHeight(dp(ctx, 48));
            cell.setSelected(c.checked);
            cell.setFocusable(true);
            applyRadioRole(cell);

            TextView name = new TextView(ctx);
            name.setText(c.label);
            name.setTextSize(12f);
            name.setTypeface(null, android.graphics.Typeface.BOLD);
            name.setGravity(Gravity.CENTER);
            name.setSingleLine(true);
            name.setEllipsize(android.text.TextUtils.TruncateAt.END);
            cell.addView(name);

            TextView size = new TextView(ctx);
            size.setText(c.size);
            size.setTextSize(12f);
            size.setGravity(Gravity.CENTER);
            size.setSingleLine(true);
            size.setAlpha(c.checked ? 1.0f : 0.85f);
            cell.addView(size);

            android.widget.GridLayout.LayoutParams glp =
                    new android.widget.GridLayout.LayoutParams();
            glp.width = 0;
            glp.columnSpec = android.widget.GridLayout.spec(
                    android.widget.GridLayout.UNDEFINED, 1f);
            int m = dp(ctx, 3);
            glp.setMargins(m, m, m, m);
            cell.setLayoutParams(glp);
            grid.addView(cell);
            chipViews.add(cell);
            chipNames.add(name);
            chipSizes.add(size);
            PressAnim.applyWithRipple(cell, R.drawable.ripple_pill_20);
            cell.setOnClickListener(v -> {
                if (c.action != null) c.action.run();
                rebindSettings(state, pillRows, pillLabels, pillChecks,
                        pillDefaultColors, chipViews, chipNames, chipSizes,
                        formatHintView, true);
            });
        }

        TextView done = new TextView(ctx);
        done.setText(doneLabel);
        done.setTextSize(14);
        done.setTypeface(null, android.graphics.Typeface.BOLD);
        done.setTextColor(0xFFFFFFFF);
        done.setGravity(Gravity.CENTER);
        done.setBackgroundResource(R.drawable.bg_btn_primary);
        done.setMinHeight(dp(ctx, 48));
        done.setFocusable(true);
        applyButtonRole(done);
        int vPad = dp(ctx, isLand ? 9 : 12);
        done.setPadding(dp(ctx, 16), vPad, dp(ctx, 16), vPad);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        blp.topMargin = dp(ctx, (isLand || compactH) ? 8 : 14);
        root.addView(done, blp);
        PressAnim.applyWithRipple(done, R.drawable.ripple_rounded_16);
        done.setOnClickListener(v -> dialog.dismiss());

        dialog.setContentView(root);
        rebindSettings(state, pillRows, pillLabels, pillChecks,
                pillDefaultColors, chipViews, chipNames, chipSizes,
                formatHintView, false);
        styleAsWideCentered(dialog);
        dialog.show();
        return dialog;
    }

    private static TextView sectionLabel(Context ctx, String text, int topMarginDp) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(12f);
        tv.setLetterSpacing(0.1f);
        tv.setTextColor(0xFF9AA3AF);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, topMarginDp);
        tv.setLayoutParams(lp);
        return tv;
    }

    private static void rebindSettings(SettingsState state,
                                       java.util.List<View> pillRows,
                                       java.util.List<TextView> pillLabels,
                                       java.util.List<ImageView> pillChecks,
                                       java.util.List<Integer> pillColors,
                                       java.util.List<View> chipViews,
                                       java.util.List<TextView> chipNames,
                                       java.util.List<TextView> chipSizes,
                                       TextView hintView,
                                       boolean animate) {
        java.util.List<Item> presets;
        java.util.List<Chip> formats;
        try {
            presets = state.presets();
            formats = state.formats();
        } catch (Exception ignored) {
            return;
        }
        for (int i = 0; i < pillRows.size() && i < presets.size(); i++) {
            Item it = presets.get(i);
            View row = pillRows.get(i);
            row.setSelected(it.checked);
            Context ctx = row.getContext();
            int targetBg = it.checked
                    ? R.drawable.bg_pill_option_selected
                    : R.drawable.bg_pill_option;
            Object prevBgObj = row.getTag(R.id.tag_chip_bg);
            int prevBg = prevBgObj instanceof Integer ? (Integer) prevBgObj : 0;
            row.setTag(R.id.tag_chip_bg, targetBg);
            boolean animRow = animate && prevBg != 0 && prevBg != targetBg
                    && row.isLaidOut() && PressAnim.areAnimatorsEnabled(ctx);
            if (animRow) {
                PressAnim.crossfadeBackground(row,
                        androidx.core.content.ContextCompat.getDrawable(ctx, prevBg),
                        androidx.core.content.ContextCompat.getDrawable(ctx, targetBg),
                        180);
            } else {
                row.setBackgroundResource(targetBg);
            }
            int targetLabelColor = it.checked ? 0xFFF2F4F7 : pillColors.get(i);
            if (animRow) {
                PressAnim.animateTextColor(pillLabels.get(i), targetLabelColor, 180L);
            } else {
                pillLabels.get(i).setTextColor(targetLabelColor);
            }
            ImageView check = pillChecks.get(i);
            check.setColorFilter(0xFFFF3B30);
            boolean wasVisible = check.getVisibility() == View.VISIBLE;
            if (animRow && wasVisible != it.checked) {
                if (it.checked) {
                    PressAnim.reveal(check, 0.65f, 1f, 160L);
                } else {
                    check.animate().cancel();
                    check.animate()
                            .scaleX(0.65f)
                            .scaleY(0.65f)
                            .alpha(0f)
                            .setDuration(120L)
                            .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                            .withEndAction(() -> {
                                check.setVisibility(View.GONE);
                                check.setAlpha(1f);
                                check.setScaleX(1f);
                                check.setScaleY(1f);
                            })
                            .start();
                }
            } else {
                check.animate().cancel();
                check.setAlpha(1f);
                check.setScaleX(1f);
                check.setScaleY(1f);
                check.setVisibility(it.checked ? View.VISIBLE : View.GONE);
            }
            ImageView dot = row.findViewById(R.id.pillIcon);
            if (dot != null) dot.setColorFilter(it.icon != 0
                    ? (it.checked ? 0xFFFF3B30 : 0xFF9AA4B2)
                    : (it.checked ? 0xFFFF3B30 : 0xFF7D8798));
        }
        for (int i = 0; i < chipViews.size() && i < formats.size(); i++) {
            Chip c = formats.get(i);
            View chip = chipViews.get(i);
            chip.setSelected(c.checked);
            Context ctx = chip.getContext();
            int targetBg = c.checked
                    ? R.drawable.bg_chip_selected
                    : R.drawable.bg_chip;
            Object prevBgObj = chip.getTag(R.id.tag_chip_bg);
            int prevBg = prevBgObj instanceof Integer ? (Integer) prevBgObj : 0;
            chip.setTag(R.id.tag_chip_bg, targetBg);
            boolean animChip = animate && prevBg != 0 && prevBg != targetBg
                    && chip.isLaidOut() && PressAnim.areAnimatorsEnabled(ctx);
            if (animChip) {
                PressAnim.crossfadeBackground(chip,
                        androidx.core.content.ContextCompat.getDrawable(ctx, prevBg),
                        androidx.core.content.ContextCompat.getDrawable(ctx, targetBg),
                        180);
            } else {
                chip.setBackgroundResource(targetBg);
            }
            int col = c.checked ? 0xFFFFFFFF : 0xFF9AA3AF;
            chipSizes.get(i).setAlpha(c.checked ? 1.0f : 0.85f);
            if (animChip) {
                PressAnim.animateTextColor(chipNames.get(i), col, 180L);
                PressAnim.animateTextColor(chipSizes.get(i), col, 180L);
            } else {
                chipNames.get(i).setTextColor(col);
                chipSizes.get(i).setTextColor(col);
            }
            chipSizes.get(i).setText(c.size);
            chipNames.get(i).setText(c.label);
        }
        try {
            hintView.setText(state.formatHint());
        } catch (Exception ignored) {}
    }

    // ---- centered rename / input modal ----

    public static void showInput(Context ctx, String title, String initial,
                                 String saveLabel, SaveCallback callback) {
        showInputInternal(ctx, title, initial, saveLabel, callback, null, false);
    }

    private static void showInputInternal(Context ctx, String title, String initial,
                                          String saveLabel, SaveCallback callback,
                                          Runnable onCancel, boolean allowSame) {
        Dialog dialog = new Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_input, null);
        dialog.setContentView(root);

        ((TextView) root.findViewById(R.id.dialogTitle)).setText(title);
        EditText input = root.findViewById(R.id.dialogInput);
        TextView error = root.findViewById(R.id.dialogError);
        input.setText(initial == null ? "" : initial);
        input.setHint(ctx.getString(R.string.rename_hint));
        try {
            input.setSelection(input.getText().length());
        } catch (Exception ignored) {}

        TextView cancel = root.findViewById(R.id.dialogCancel);
        TextView save = root.findViewById(R.id.dialogSave);
        cancel.setText(ctx.getString(R.string.cancel));
        save.setText(saveLabel);
        applyButtonRole(cancel);
        applyButtonRole(save);
        PressAnim.apply(cancel);
        PressAnim.apply(save);

        final boolean[] settled = {false};
        cancel.setOnClickListener(v -> {
            hideKeyboard(ctx, input);
            settled[0] = true;
            dialog.dismiss();
            if (onCancel != null) onCancel.run();
        });
        try {
            dialog.setOnCancelListener(d -> {
                if (!settled[0] && onCancel != null) onCancel.run();
            });
        } catch (Exception ignored) {}
        save.setOnClickListener(v -> {
            String text = input.getText().toString().trim();
            if (text.isEmpty()) {
                String errMsg = ctx.getString(R.string.rename_empty_error);
                boolean wasVisible = error.getVisibility() == View.VISIBLE;
                error.setText(errMsg);
                error.setVisibility(View.VISIBLE);
                if (wasVisible) error.announceForAccessibility(errMsg);
                shake(input);
                return;
            }
            if (!allowSame && text.equals(initial != null ? initial.trim() : "")) {
                String errMsg = ctx.getString(R.string.rename_same_error);
                boolean wasVisible = error.getVisibility() == View.VISIBLE;
                error.setText(errMsg);
                error.setVisibility(View.VISIBLE);
                if (wasVisible) error.announceForAccessibility(errMsg);
                shake(input);
                return;
            }
            hideKeyboard(ctx, input);
            settled[0] = true;
            dialog.dismiss();
            if (callback != null) callback.onSave(text);
        });

        styleAsCentered(dialog);
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(
                    WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE
                            | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        }
        dialog.show();
        input.post(() -> {
            input.requestFocus();
            InputMethodManager imm = (InputMethodManager)
                    ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT);
        });
    }

    // ---- confirm delete modal ----

    public static Dialog showConfirm(Context ctx, String title, String message,
                                     String confirmLabel, boolean danger,
                                     Runnable onConfirm) {
        return showConfirm(ctx, title, message, confirmLabel,
                danger ? R.drawable.ic_trash : R.drawable.ic_check, danger, onConfirm);
    }

    public static Dialog showConfirm(Context ctx, String title, String message,
                                     String confirmLabel, int iconRes,
                                     boolean danger, Runnable onConfirm) {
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
        View iconBg = root.findViewById(R.id.dialogIconBg);
        if (iconBg == null && icon != null && icon.getParent() instanceof View) {
            iconBg = (View) icon.getParent();
        }
        if (!danger) {
            if (iconRes == R.drawable.ic_warning) {
                if (iconBg != null) {
                    iconBg.setBackgroundResource(R.drawable.bg_icon_warning);
                }
                if (icon != null) {
                    icon.setColorFilter(ContextCompat.getColor(ctx, R.color.perm_warning));
                }
            } else {
                if (iconBg != null) {
                    iconBg.setBackgroundResource(R.drawable.bg_icon_info);
                }
                if (icon != null) {
                    icon.setColorFilter(ContextCompat.getColor(ctx, R.color.perm_info));
                }
            }
        }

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
        applyButtonRole(cancel);
        applyButtonRole(confirm);
        PressAnim.apply(cancel);
        PressAnim.apply(confirm);

        final boolean[] settled = {false};
        final Runnable[] pendingFinish = {null};
        confirm.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {}
            @Override
            public void onViewDetachedFromWindow(View v) {
                if (pendingFinish[0] != null) {
                    v.removeCallbacks(pendingFinish[0]);
                    pendingFinish[0] = null;
                }
            }
        });
        cancel.setOnClickListener(v -> {
            if (pendingFinish[0] != null) {
                confirm.removeCallbacks(pendingFinish[0]);
                pendingFinish[0] = null;
            }
            dialog.dismiss();
        });
        confirm.setOnClickListener(v -> {
            if (settled[0]) return;
            settled[0] = true;
            Runnable finish = () -> {
                pendingFinish[0] = null;
                if (dialog.isShowing()) {
                    try { dialog.dismiss(); } catch (Throwable ignored) {}
                }
                if (onConfirm != null) onConfirm.run();
            };
            if (PressAnim.areAnimatorsEnabled(ctx) && v.isLaidOut()) {
                pendingFinish[0] = finish;
                v.postDelayed(finish, 55L);
            } else {
                finish.run();
            }
        });

        styleAsCentered(dialog);
        dialog.show();
        if (iconBg != null && PressAnim.areAnimatorsEnabled(ctx)) PressAnim.pop(iconBg);
        return dialog;
    }

    /** Non-compact modal with a scrollable body for long text. */
    public static void showInfo(Context ctx, String title, String body) {
        showInfo(ctx, title, body, null, null, false, null);
    }

    /** Same, with an optional external link rendered below the body. */
    public static void showInfo(Context ctx, String title, String body,
                                String linkLabel, String linkUrl) {
        showInfo(ctx, title, body, linkLabel, linkUrl, false, null);
    }

    /** Adds the Google UMP privacy-options entry point when required. */
    public static void showInfo(Context ctx, String title, String body,
                                String linkLabel, String linkUrl,
                                boolean showPrivacyOptions,
                                Runnable onPrivacyOptions) {
        showInfo(ctx, title, body, linkLabel, linkUrl,
                showPrivacyOptions,
                ctx.getString(R.string.privacy_options),
                onPrivacyOptions != null ? (btn -> onPrivacyOptions.run()) : null);
    }

    /**
     * Shows the Privacy &amp; Data info dialog with Google UMP's regional
     * privacy-options entry point when required.
     */
    public static Dialog showInfo(Context ctx, String title, String body,
                                  String linkLabel, String linkUrl,
                                  boolean showPrivacyOptions,
                                  String privacyOptionsLabel,
                                  java.util.function.Consumer<TextView> onPrivacyOptions) {
        return showInfo(ctx, title, body, linkLabel, linkUrl,
                showPrivacyOptions, privacyOptionsLabel, onPrivacyOptions, false);
    }

    public static Dialog showInfo(Context ctx, String title, String body,
                                  String linkLabel, String linkUrl,
                                  boolean showPrivacyOptions,
                                  String privacyOptionsLabel,
                                  java.util.function.Consumer<TextView> onPrivacyOptions,
                                  boolean isProActive) {
        Dialog dialog = new Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_privacy, null);
        dialog.setContentView(root);
        TextView titleView = root.findViewById(R.id.privacyTitle);
        titleView.setText(title);
        ViewCompat.setAccessibilityHeading(titleView, true);
        ((TextView) root.findViewById(R.id.privacyBody)).setText(body);
        ScrollView privacyScroll = root.findViewById(R.id.privacyScroll);
        attachScrollEdgeFades(privacyScroll,
                root.findViewById(R.id.privacyScrollFadeTop),
                root.findViewById(R.id.privacyScrollFadeBottom));

        android.widget.TextView link = root.findViewById(R.id.privacyLink);
        if (linkLabel != null && linkUrl != null && !linkUrl.isEmpty()) {
            link.setText(linkLabel);
            link.setVisibility(View.VISIBLE);
            link.setContentDescription(
                    ctx.getString(R.string.a11y_link_opens_browser_fmt, linkLabel));
            link.setOnClickListener(v -> {
                try {
                    android.content.Intent i = new android.content.Intent(
                            android.content.Intent.ACTION_VIEW,
                            android.net.Uri.parse(linkUrl));
                    i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    AdMobManager.get(v.getContext()).suppressNextAppOpen();
                    v.getContext().startActivity(i);
                } catch (Exception ignored) {
                    AdMobManager.get(v.getContext()).clearSuppressNextAppOpen();
                    android.widget.Toast.makeText(v.getContext(),
                            R.string.privacy_link_failed,
                            android.widget.Toast.LENGTH_SHORT).show();
                }
            });
        } else {
            link.setVisibility(View.GONE);
        }
        TextView privacyProStatus = root.findViewById(R.id.privacyProStatus);
        if (privacyProStatus != null) {
            privacyProStatus.setVisibility(isProActive ? View.VISIBLE : View.GONE);
        }
        TextView privacyOptions = root.findViewById(R.id.privacyOptionsBtn);
        applyButtonRole(link);
        PressAnim.apply(link);
        if (privacyOptions != null) {
            if (!isProActive && showPrivacyOptions && onPrivacyOptions != null) {
                if (privacyOptionsLabel != null && !privacyOptionsLabel.isEmpty()) {
                    privacyOptions.setText(privacyOptionsLabel);
                }
                privacyOptions.setVisibility(View.VISIBLE);
                applyButtonRole(privacyOptions);
                PressAnim.apply(privacyOptions);
                privacyOptions.setOnClickListener(v -> onPrivacyOptions.accept(privacyOptions));
            } else {
                privacyOptions.setVisibility(View.GONE);
            }
        }
        View okBtn = root.findViewById(R.id.privacyOk);
        applyButtonRole(okBtn);
        PressAnim.apply(okBtn);
        okBtn.setOnClickListener(v -> dialog.dismiss());
        styleAsCentered(dialog);
        dialog.show();
        return dialog;
    }

    // ---- permission rationale / permanently-denied / restriction modal ----

    public enum PermissionType {
        MICROPHONE,
        NOTIFICATIONS,
        BLUETOOTH,
        RESTRICTION
    }

    public interface PermissionSheetHandle {
        Dialog getDialog();
        void transitionToPermanentlyDenied();
        void dismiss();
    }

    public static final class PermissionConfig {
        public final PermissionType type;
        public final int iconRes;
        public final String title;
        public final String body;
        @Nullable public final String calloutHeader;
        @Nullable public final String calloutBody;
        public final boolean startsPermanentlyDenied;
        @Nullable public final String deniedTitle;
        @Nullable public final String deniedBody;
        @Nullable public final String stepsHeader;
        @Nullable public final List<String> steps;
        public final String primaryLabel;
        @Nullable public final String deniedPrimaryLabel;
        @Nullable public final String secondaryLabel;
        @Nullable public final String deniedSecondaryLabel;
        @Nullable public final String deniedAnnouncement;
        public final boolean dismissOnPrimary;
        @Nullable public final Runnable onRequestSystemPermission;
        @Nullable public final Runnable onOpenSettings;
        @Nullable public final Runnable onSecondary;

        private PermissionConfig(Builder b) {
            this.type = b.type;
            this.iconRes = b.iconRes;
            this.title = b.title;
            this.body = b.body;
            this.calloutHeader = b.calloutHeader;
            this.calloutBody = b.calloutBody;
            this.startsPermanentlyDenied = b.startsPermanentlyDenied;
            this.deniedTitle = b.deniedTitle;
            this.deniedBody = b.deniedBody;
            this.stepsHeader = b.stepsHeader;
            this.steps = b.steps != null ? new java.util.ArrayList<>(b.steps) : null;
            this.primaryLabel = b.primaryLabel;
            this.deniedPrimaryLabel = b.deniedPrimaryLabel;
            this.secondaryLabel = b.secondaryLabel;
            this.deniedSecondaryLabel = b.deniedSecondaryLabel;
            this.deniedAnnouncement = b.deniedAnnouncement;
            this.dismissOnPrimary = b.dismissOnPrimary;
            this.onRequestSystemPermission = b.onRequestSystemPermission;
            this.onOpenSettings = b.onOpenSettings;
            this.onSecondary = b.onSecondary;
        }

        public static final class Builder {
            private final PermissionType type;
            private int iconRes;
            private String title = "";
            private String body = "";
            @Nullable private String calloutHeader;
            @Nullable private String calloutBody;
            private boolean startsPermanentlyDenied;
            @Nullable private String deniedTitle;
            @Nullable private String deniedBody;
            @Nullable private String stepsHeader;
            @Nullable private List<String> steps;
            private String primaryLabel = "";
            @Nullable private String deniedPrimaryLabel;
            @Nullable private String secondaryLabel;
            @Nullable private String deniedSecondaryLabel;
            @Nullable private String deniedAnnouncement;
            private boolean dismissOnPrimary = true;
            @Nullable private Runnable onRequestSystemPermission;
            @Nullable private Runnable onOpenSettings;
            @Nullable private Runnable onSecondary;

            public Builder(PermissionType type) {
                this.type = type != null ? type : PermissionType.MICROPHONE;
            }

            public Builder iconRes(int iconRes) {
                this.iconRes = iconRes;
                return this;
            }

            public Builder title(String title) {
                this.title = title != null ? title : "";
                return this;
            }

            public Builder body(String body) {
                this.body = body != null ? body : "";
                return this;
            }

            public Builder callout(@Nullable String header, @Nullable String body) {
                this.calloutHeader = header;
                this.calloutBody = body;
                return this;
            }

            public Builder startsPermanentlyDenied(boolean permanentlyDenied) {
                this.startsPermanentlyDenied = permanentlyDenied;
                return this;
            }

            public Builder deniedState(@Nullable String deniedTitle,
                                       @Nullable String deniedBody,
                                       @Nullable String stepsHeader,
                                       @Nullable List<String> steps,
                                       @Nullable String deniedPrimaryLabel,
                                       @Nullable String deniedSecondaryLabel,
                                       @Nullable String deniedAnnouncement) {
                this.deniedTitle = deniedTitle;
                this.deniedBody = deniedBody;
                this.stepsHeader = stepsHeader;
                this.steps = steps;
                this.deniedPrimaryLabel = deniedPrimaryLabel;
                this.deniedSecondaryLabel = deniedSecondaryLabel;
                this.deniedAnnouncement = deniedAnnouncement;
                return this;
            }

            public Builder primaryLabel(String label) {
                this.primaryLabel = label != null ? label : "";
                return this;
            }

            public Builder secondaryLabel(@Nullable String label) {
                this.secondaryLabel = label;
                return this;
            }

            public Builder dismissOnPrimary(boolean dismiss) {
                this.dismissOnPrimary = dismiss;
                return this;
            }

            public Builder onRequestSystemPermission(@Nullable Runnable r) {
                this.onRequestSystemPermission = r;
                return this;
            }

            public Builder onOpenSettings(@Nullable Runnable r) {
                this.onOpenSettings = r;
                return this;
            }

            public Builder onSecondary(@Nullable Runnable r) {
                this.onSecondary = r;
                return this;
            }

            public PermissionConfig build() {
                return new PermissionConfig(this);
            }
        }
    }

    /**
     * Shows TakeOne's unified 3-zone permission modal supporting State A
     * (prominent disclosure / rationale) and in-place animated transition to
     * State B (permanently denied Settings steps), as well as hardware/call
     * restriction notices.
     */
    public static PermissionSheetHandle showPermissionSheet(Context ctx,
                                                            PermissionConfig config) {
        Dialog dialog = new Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_permission, null);
        dialog.setContentView(root);

        ScrollView permScroll = root.findViewById(R.id.permScroll);
        View fadeTop = root.findViewById(R.id.permScrollFadeTop);
        View fadeBottom = root.findViewById(R.id.permScrollFadeBottom);
        attachScrollEdgeFades(permScroll, fadeTop, fadeBottom);

        FrameLayout iconBadge = root.findViewById(R.id.permIconBadge);
        ImageView iconView = root.findViewById(R.id.permIcon);
        TextView titleView = root.findViewById(R.id.permTitle);
        if (titleView != null) {
            ViewCompat.setAccessibilityHeading(titleView, true);
        }
        TextView bodyView = root.findViewById(R.id.permBody);
        LinearLayout calloutCard = root.findViewById(R.id.permCalloutCard);
        ImageView calloutIcon = root.findViewById(R.id.permCalloutIcon);
        TextView calloutHeader = root.findViewById(R.id.permCalloutHeader);
        TextView calloutBody = root.findViewById(R.id.permCalloutBody);
        LinearLayout stepsCard = root.findViewById(R.id.permStepsCard);
        TextView stepsHeader = root.findViewById(R.id.permStepsHeader);
        LinearLayout stepsContainer = root.findViewById(R.id.permStepsContainer);
        TextView primaryBtn = root.findViewById(R.id.permPrimaryBtn);
        TextView secondaryBtn = root.findViewById(R.id.permSecondaryBtn);

        // Configure semantic icon badge, icon tint, and callout card styling.
        int badgeBgRes;
        int defaultIconRes;
        int iconTintColor;
        boolean isRestriction = config.type == PermissionType.RESTRICTION;
        switch (config.type) {
            case NOTIFICATIONS:
                badgeBgRes = R.drawable.bg_icon_info;
                defaultIconRes = R.drawable.ic_notifications;
                iconTintColor = ContextCompat.getColor(ctx, R.color.perm_info);
                break;
            case BLUETOOTH:
                badgeBgRes = R.drawable.bg_icon_info;
                defaultIconRes = R.drawable.ic_bluetooth;
                iconTintColor = ContextCompat.getColor(ctx, R.color.perm_info);
                break;
            case RESTRICTION:
                badgeBgRes = R.drawable.bg_icon_warning;
                defaultIconRes = R.drawable.ic_warning;
                iconTintColor = ContextCompat.getColor(ctx, R.color.perm_warning);
                break;
            case MICROPHONE:
            default:
                badgeBgRes = R.drawable.bg_icon_danger;
                defaultIconRes = R.drawable.ic_mic;
                iconTintColor = ContextCompat.getColor(ctx, R.color.record);
                break;
        }
        iconBadge.setBackgroundResource(badgeBgRes);
        iconView.setImageResource(config.iconRes != 0 ? config.iconRes : defaultIconRes);
        iconView.setColorFilter(iconTintColor);

        if (isRestriction) {
            calloutCard.setBackgroundResource(R.drawable.bg_callout_warning);
            calloutIcon.setImageResource(R.drawable.ic_warning);
            calloutIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.perm_warning));
            primaryBtn.setBackgroundResource(R.drawable.bg_btn_perm_ghost);
            primaryBtn.setTextColor(ContextCompat.getColor(ctx, R.color.text_primary));
        } else {
            calloutCard.setBackgroundResource(R.drawable.bg_callout_card);
            calloutIcon.setImageResource(R.drawable.ic_info);
            calloutIcon.setColorFilter(ContextCompat.getColor(ctx, R.color.perm_info));
            primaryBtn.setBackgroundResource(R.drawable.bg_btn_perm_primary);
            primaryBtn.setTextColor(ContextCompat.getColor(ctx, R.color.white));
        }

        // Populate State A callout card.
        boolean hasCallout = (config.calloutHeader != null && !config.calloutHeader.isEmpty())
                || (config.calloutBody != null && !config.calloutBody.isEmpty());
        if (hasCallout) {
            calloutHeader.setText(config.calloutHeader != null ? config.calloutHeader : "");
            calloutBody.setText(config.calloutBody != null ? config.calloutBody : "");
            calloutCard.setVisibility(View.VISIBLE);
        } else {
            calloutCard.setVisibility(View.GONE);
        }

        // Populate State B steps card (ready for immediate or animated display).
        stepsHeader.setText(config.stepsHeader != null ? config.stepsHeader : "");
        populatePermissionSteps(ctx, stepsContainer, config.steps);

        final boolean[] inDeniedState = {config.startsPermanentlyDenied};
        final boolean[] secondaryFired = {false};
        final boolean[] actionCompleted = {false};

        if (inDeniedState[0]) {
            titleView.setText(nonEmpty(config.deniedTitle, config.title));
            bodyView.setText(nonEmpty(config.deniedBody, config.body));
            primaryBtn.setText(nonEmpty(config.deniedPrimaryLabel, config.primaryLabel));
            bindSecondaryButton(secondaryBtn,
                    config.deniedSecondaryLabel != null
                            ? config.deniedSecondaryLabel
                            : config.secondaryLabel);
            calloutCard.setVisibility(View.GONE);
            stepsCard.setVisibility(View.VISIBLE);
        } else {
            titleView.setText(config.title);
            bodyView.setText(config.body);
            primaryBtn.setText(config.primaryLabel);
            bindSecondaryButton(secondaryBtn, config.secondaryLabel);
            stepsCard.setVisibility(View.GONE);
        }

        PressAnim.apply(primaryBtn);
        PressAnim.apply(secondaryBtn);
        applyButtonRole(primaryBtn);
        applyButtonRole(secondaryBtn);

        final Runnable fireSecondaryOnce = () -> {
            if (secondaryFired[0] || actionCompleted[0]) return;
            secondaryFired[0] = true;
            if (config.onSecondary != null) {
                config.onSecondary.run();
            }
        };

        final boolean[] requestInFlight = {false};
        primaryBtn.setOnClickListener(v -> {
            if (actionCompleted[0]) return;
            if (inDeniedState[0]) {
                actionCompleted[0] = true;
                primaryBtn.setEnabled(false);
                try {
                    if (dialog.isShowing()) dialog.dismiss();
                } catch (Exception ignored) {}
                if (config.onOpenSettings != null) {
                    config.onOpenSettings.run();
                }
                return;
            }
            if (isRestriction) {
                actionCompleted[0] = true;
                primaryBtn.setEnabled(false);
                try {
                    if (dialog.isShowing()) dialog.dismiss();
                } catch (Exception ignored) {}
                if (config.onRequestSystemPermission != null) {
                    config.onRequestSystemPermission.run();
                } else if (config.onSecondary != null) {
                    config.onSecondary.run();
                }
                return;
            }
            if (config.dismissOnPrimary) {
                actionCompleted[0] = true;
                primaryBtn.setEnabled(false);
                try {
                    if (dialog.isShowing()) dialog.dismiss();
                } catch (Exception ignored) {}
            } else {
                if (requestInFlight[0]) return;
                requestInFlight[0] = true;
                primaryBtn.setEnabled(false);
            }
            if (config.onRequestSystemPermission != null) {
                config.onRequestSystemPermission.run();
            }
        });

        secondaryBtn.setOnClickListener(v -> {
            try {
                if (dialog.isShowing()) dialog.dismiss();
            } catch (Exception ignored) {}
            fireSecondaryOnce.run();
        });

        // Play Prominent Disclosure compliance: outside-tap or Back invokes onSecondary,
        // NEVER onRequestSystemPermission.
        dialog.setCancelable(true);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnCancelListener(d -> fireSecondaryOnce.run());

        styleAsCentered(dialog);
        dialog.show();

        // Guarded icon badge spring pop (do NOT duplicate root-view enter animation).
        if (PressAnim.areAnimatorsEnabled(ctx)) {
            iconBadge.animate().cancel();
            iconBadge.setScaleX(0.85f);
            iconBadge.setScaleY(0.85f);
            iconBadge.setAlpha(0f);
            iconBadge.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .alpha(1f)
                    .setStartDelay(60L)
                    .setDuration(260L)
                    .setInterpolator(new OvershootInterpolator(1.6f))
                    .start();
        }

        return new PermissionSheetHandle() {
            @Override
            public Dialog getDialog() {
                return dialog;
            }

            @Override
            public void transitionToPermanentlyDenied() {
                if (inDeniedState[0]) return;
                inDeniedState[0] = true;
                requestInFlight[0] = false;
                primaryBtn.setEnabled(true);

                String nextTitle = nonEmpty(config.deniedTitle, config.title);
                String nextBody = nonEmpty(config.deniedBody, config.body);
                String nextPrimary = nonEmpty(config.deniedPrimaryLabel, config.primaryLabel);
                String nextSecondary = config.deniedSecondaryLabel != null
                        ? config.deniedSecondaryLabel
                        : config.secondaryLabel;

                boolean hasExplicitAnnouncement = config.deniedAnnouncement != null
                        && !config.deniedAnnouncement.isEmpty();
                ViewCompat.setAccessibilityLiveRegion(
                        titleView,
                        hasExplicitAnnouncement
                                ? ViewCompat.ACCESSIBILITY_LIVE_REGION_NONE
                                : ViewCompat.ACCESSIBILITY_LIVE_REGION_POLITE);
                titleView.setText(nextTitle);
                bodyView.setText(nextBody);
                primaryBtn.setText(nextPrimary);
                bindSecondaryButton(secondaryBtn, nextSecondary);

                boolean animEnabled = PressAnim.areAnimatorsEnabled(ctx);
                if (animEnabled) {
                    PressAnim.nudge(iconBadge, 1.06f);
                    calloutCard.animate().withEndAction(null).cancel();
                    stepsCard.animate().withEndAction(null).cancel();
                    if (calloutCard.getVisibility() == View.VISIBLE) {
                        calloutCard.animate()
                                .alpha(0f)
                                .setDuration(140L)
                                .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                                .withEndAction(() -> {
                                    if (!dialog.isShowing()) return;
                                    calloutCard.setVisibility(View.GONE);
                                    calloutCard.setAlpha(1f);
                                    stepsCard.setAlpha(0f);
                                    stepsCard.setVisibility(View.VISIBLE);
                                    stepsCard.animate()
                                            .alpha(1f)
                                            .setDuration(200L)
                                            .setInterpolator(PressAnim.SMOOTH_OUT)
                                            .start();
                                    PaneModalHelper.reclampHeight(dialog);
                                    permScroll.post(() -> {
                                        if (!dialog.isShowing()) return;
                                        setScrollFadeVisible(fadeTop, permScroll.canScrollVertically(-1));
                                        setScrollFadeVisible(fadeBottom, permScroll.canScrollVertically(1));
                                    });
                                })
                                .start();
                    } else {
                        stepsCard.setAlpha(0f);
                        stepsCard.setVisibility(View.VISIBLE);
                        stepsCard.animate()
                                .alpha(1f)
                                .setDuration(200L)
                                .setInterpolator(PressAnim.SMOOTH_OUT)
                                .start();
                        PaneModalHelper.reclampHeight(dialog);
                        permScroll.post(() -> {
                            if (!dialog.isShowing()) return;
                            setScrollFadeVisible(fadeTop, permScroll.canScrollVertically(-1));
                            setScrollFadeVisible(fadeBottom, permScroll.canScrollVertically(1));
                        });
                    }
                } else {
                    calloutCard.setVisibility(View.GONE);
                    calloutCard.setAlpha(1f);
                    stepsCard.setVisibility(View.VISIBLE);
                    stepsCard.setAlpha(1f);
                    PaneModalHelper.reclampHeight(dialog);
                    permScroll.post(() -> {
                        if (!dialog.isShowing()) return;
                        setScrollFadeVisible(fadeTop, permScroll.canScrollVertically(-1));
                        setScrollFadeVisible(fadeBottom, permScroll.canScrollVertically(1));
                    });
                }

                if (config.deniedAnnouncement != null && !config.deniedAnnouncement.isEmpty()) {
                    titleView.announceForAccessibility(config.deniedAnnouncement);
                }
            }

            @Override
            public void dismiss() {
                actionCompleted[0] = true;
                if (iconBadge != null) iconBadge.animate().cancel();
                if (calloutCard != null) calloutCard.animate().withEndAction(null).cancel();
                if (stepsCard != null) stepsCard.animate().withEndAction(null).cancel();
                try {
                    if (dialog.isShowing()) dialog.dismiss();
                } catch (Exception ignored) {}
            }
        };
    }

    private static void populatePermissionSteps(Context ctx,
                                                LinearLayout container,
                                                @Nullable List<String> steps) {
        container.removeAllViews();
        if (steps == null || steps.isEmpty()) return;
        int badgeSize = dp(ctx, 22);
        int textColor = ContextCompat.getColor(ctx, R.color.fx_text_summary);
        int badgeTextColor = ContextCompat.getColor(ctx, R.color.text_primary);
        for (int i = 0; i < steps.size(); i++) {
            String stepText = steps.get(i);
            if (stepText == null || stepText.isEmpty()) continue;

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT);
            if (i > 0) rowLp.topMargin = dp(ctx, 8);
            row.setLayoutParams(rowLp);

            TextView badge = new TextView(ctx);
            badge.setLayoutParams(new LinearLayout.LayoutParams(badgeSize, badgeSize));
            badge.setBackgroundResource(R.drawable.bg_step_badge);
            badge.setGravity(Gravity.CENTER);
            badge.setText(String.valueOf(i + 1));
            badge.setTextSize(11f);
            badge.setTypeface(null, android.graphics.Typeface.BOLD);
            badge.setTextColor(badgeTextColor);
            badge.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
            row.addView(badge);

            TextView tv = new TextView(ctx);
            LinearLayout.LayoutParams tvLp = new LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            tvLp.setMarginStart(dp(ctx, 10));
            tv.setLayoutParams(tvLp);
            tv.setText(stepText);
            tv.setTextSize(12.5f);
            tv.setLineSpacing(dp(ctx, 2), 1f);
            tv.setTextColor(textColor);
            row.addView(tv);

            container.addView(row);
        }
    }

    private static void bindSecondaryButton(TextView btn, @Nullable String label) {
        if (label != null && !label.isEmpty()) {
            btn.setText(label);
            btn.setVisibility(View.VISIBLE);
        } else {
            btn.setVisibility(View.GONE);
        }
    }

    private static String nonEmpty(@Nullable String preferred, @Nullable String fallback) {
        if (preferred != null && !preferred.isEmpty()) return preferred;
        return fallback != null ? fallback : "";
    }

    // ---- success / failure result popup ----

    static void dismissTopPopupIfShowing() {
        TOP_POPUP_HANDLER.removeCallbacksAndMessages(null);
        Dialog d = activeTopPopup != null ? activeTopPopup.get() : null;
        activeTopPopup = null;
        if (d != null) {
            try {
                d.dismiss();
            } catch (Exception ignored) {}
        }
    }

    static String compactTwoWords(String text) {
        if (text == null) return "";
        String clean = text.trim().replaceAll("\\s+", " ");
        if (clean.isEmpty()) return "";
        String[] parts = clean.split(" ");
        if (parts.length <= 2) return clean;
        return parts[0] + " " + parts[1];
    }

    public static void showResult(Context ctx, boolean success,
                                  String title, String message) {
        showResult(ctx, success, title, message, null);
    }

    /** @return the shown dialog, so callers/tests can drive or dismiss it. */
    public static android.app.Dialog showResult(Context ctx, boolean success,
                                  String title, String message,
                                  Runnable onOk) {
        Dialog liveActive = activeTopPopup != null ? activeTopPopup.get() : null;
        if (liveActive != null) {
            try {
                if (liveActive.isShowing()) liveActive.dismiss();
            } catch (Exception ignored) {}
        }
        activeTopPopup = null;
        TOP_POPUP_HANDLER.removeCallbacksAndMessages(null);

        Dialog dialog = new Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_result, null);
        dialog.setContentView(root);

        FrameLayout iconBg = root.findViewById(R.id.resultIconBg);
        ImageView icon = root.findViewById(R.id.resultIcon);
        iconBg.setBackgroundResource(success
                ? R.drawable.bg_icon_success : R.drawable.bg_icon_danger);
        icon.setImageResource(success ? R.drawable.ic_check : R.drawable.ic_close);
        icon.setColorFilter(success ? 0xFF4ADE80 : 0xFFFF3B30);

        ((TextView) root.findViewById(R.id.resultTitle))
                .setText(compactTwoWords(title));
        TextView msg = root.findViewById(R.id.resultMessage);
        if (msg != null) {
            if (message != null && !message.trim().isEmpty()) {
                msg.setText(message);
                msg.setVisibility(View.VISIBLE);
            } else {
                msg.setText("");
                msg.setVisibility(View.GONE);
            }
        }
        TextView ok = root.findViewById(R.id.resultOk);
        if (ok != null) {
            ok.setVisibility(View.GONE);
        }

        final boolean[] fired = {false};
        final Runnable fire = () -> {
            if (fired[0]) return;
            fired[0] = true;
            if (onOk != null) {
                try {
                    onOk.run();
                } catch (Exception ignored) {}
            }
        };
        final boolean[] dismissing = {false};
        final Runnable safeDismiss = () -> {
            try {
                if (dialog.isShowing()) dialog.dismiss();
            } catch (Exception ignored) {}
        };
        final Runnable dismissAnimated = () -> {
            if (dismissing[0] || !dialog.isShowing()) return;
            dismissing[0] = true;
            TOP_POPUP_HANDLER.removeCallbacksAndMessages(null);
            if (!PressAnim.areAnimatorsEnabled(ctx)
                    || !root.isAttachedToWindow() || !root.isLaidOut()) {
                safeDismiss.run();
                fire.run();
                return;
            }
            root.animate().cancel();
            root.animate()
                    .translationY(-dp(ctx, 20))
                    .alpha(0f)
                    .setDuration(160L)
                    .setInterpolator(PressAnim.FAST_OUT_SLOW_IN)
                    .withEndAction(() -> {
                        safeDismiss.run();
                        fire.run();
                    })
                    .start();
        };
        if (ok != null) {
            applyButtonRole(ok);
            ok.setOnClickListener(v -> dismissAnimated.run());
        }
        PressAnim.applySoft(root, 0.98f);
        root.setOnClickListener(v -> dismissAnimated.run());
        dialog.setOnDismissListener(dd -> {
            if (activeTopPopup != null && activeTopPopup.get() == dialog) {
                activeTopPopup = null;
            }
            fire.run();
        });

        dialog.setCancelable(true);
        styleAsTopPopup(dialog);
        activeTopPopup = new java.lang.ref.WeakReference<>(dialog);
        dialog.show();
        PressAnim.pop(iconBg);

        TOP_POPUP_HANDLER.postDelayed(dismissAnimated, recommendedResultTimeoutMs(ctx));
        return dialog;
    }

    private static long recommendedResultTimeoutMs(Context ctx) {
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q && ctx != null) {
            try {
                android.view.accessibility.AccessibilityManager am =
                        (android.view.accessibility.AccessibilityManager) ctx.getSystemService(
                                Context.ACCESSIBILITY_SERVICE);
                if (am != null) {
                    return Math.max(1600L, am.getRecommendedTimeoutMillis(
                            1600,
                            android.view.accessibility.AccessibilityManager.FLAG_CONTENT_TEXT));
                }
            } catch (Exception ignored) {}
        }
        return 1600L;
    }

    /**
     * Shows a centered modal error popup with a title, message, and OK button.
     */
    public static Dialog showErrorPopup(Context ctx, String title, String message) {
        Dialog dialog = new Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(ctx).inflate(R.layout.dialog_result, null);
        dialog.setContentView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        FrameLayout iconBg = root.findViewById(R.id.resultIconBg);
        ImageView icon = root.findViewById(R.id.resultIcon);
        if (iconBg != null) iconBg.setBackgroundResource(R.drawable.bg_icon_danger);
        if (icon != null) {
            icon.setImageResource(R.drawable.ic_close);
            icon.setColorFilter(0xFFFF3B30);
        }

        TextView titleView = root.findViewById(R.id.resultTitle);
        if (titleView != null) {
            titleView.setMaxWidth(Integer.MAX_VALUE);
            titleView.setMaxLines(3);
            titleView.setText(title != null && !title.trim().isEmpty()
                    ? title.trim() : ctx.getString(R.string.err_generic_title));
            if (titleView.getParent() instanceof View) {
                View textCol = (View) titleView.getParent();
                ViewGroup.LayoutParams colLp = textCol.getLayoutParams();
                if (colLp instanceof LinearLayout.LayoutParams) {
                    LinearLayout.LayoutParams llp = (LinearLayout.LayoutParams) colLp;
                    llp.width = 0;
                    llp.weight = 1f;
                    textCol.setLayoutParams(llp);
                }
            }
        }
        TextView msgView = root.findViewById(R.id.resultMessage);
        if (msgView != null) {
            msgView.setMaxWidth(Integer.MAX_VALUE);
            msgView.setMaxLines(4);
            msgView.setText(message != null && !message.trim().isEmpty()
                    ? message.trim()
                    : ctx.getString(R.string.err_generic_retry));
            msgView.setVisibility(View.VISIBLE);
        }
        TextView okBtn = root.findViewById(R.id.resultOk);
        if (okBtn != null) {
            okBtn.setText(ctx.getString(R.string.action_ok));
            okBtn.setVisibility(View.VISIBLE);
            applyButtonRole(okBtn);
            PressAnim.apply(okBtn);
            okBtn.setOnClickListener(v -> dialog.dismiss());
        }

        dialog.setCancelable(true);
        styleAsCentered(dialog);
        dialog.show();
        if (iconBg != null) PressAnim.pop(iconBg);
        return dialog;
    }

    /** Lightweight, non-blocking confirmation banner at the top. */
    public static void showTopPopup(Context ctx, String title, String ignoredMessage) {
        showResult(ctx, true, title, null, null);
    }

    public static void showTopPopup(Context ctx, String title) {
        showResult(ctx, true, title, null, null);
    }

    // ---- helpers ----

    /**
     * Anchors a dialog at the top edge as a floating banner: no dim, no
     * outside-touch blocking, no focus stealing, full width with a small inset.
     */
    public static void styleAsTopPopup(Dialog dialog) {
        Window w = dialog.getWindow();
        if (w == null) return;
        Context ctx = dialog.getContext();
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
        w.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                | WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
        w.setDimAmount(0f);
        w.setGravity(Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        w.setWindowAnimations(R.style.TopPopupAnim);
        WindowManager.LayoutParams lp = w.getAttributes();
        lp.width = WindowManager.LayoutParams.WRAP_CONTENT;
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
        lp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
        lp.x = 0;
        int yOffset = dp(ctx, 84);
        Activity activity = PaneModalHelper.resolveActivity(ctx);
        if (activity != null && activity.getWindow() != null) {
            View activityDecor = activity.getWindow().getDecorView();
            if (activityDecor != null) {
                WindowInsetsCompat rootInsets = ViewCompat.getRootWindowInsets(activityDecor);
                if (rootInsets != null) {
                    Insets safeInsets = rootInsets.getInsets(
                            WindowInsetsCompat.Type.systemBars()
                                    | WindowInsetsCompat.Type.displayCutout());
                    yOffset = safeInsets.top + dp(ctx, 56);
                }
            }
        }
        lp.y = yOffset;
        w.setAttributes(lp);
        View decor = w.getDecorView();
        if (decor != null) decor.setPadding(0, 0, 0, 0);
    }

    public static void styleAsCentered(Dialog dialog) {
        styleCentered(dialog, false);
    }

    /** Wider centred dialog for option menus, Recording Settings, and analysers. */
    public static void styleAsWideCentered(Dialog dialog) {
        styleCentered(dialog, true);
    }

    public static void styleAsCenteredWithMaxWidth(Dialog dialog, int maxWidthDp) {
        styleCentered(dialog, maxWidthDp > MAX_DIALOG_WIDTH_DP);
    }

    static void attachScrollEdgeFades(@Nullable ScrollView scroll,
                                              @Nullable View topFade,
                                              @Nullable View bottomFade) {
        if (scroll == null) return;
        scroll.setVerticalFadingEdgeEnabled(false);
        scroll.setClipToPadding(false);
        final Runnable update = () -> {
            setScrollFadeVisible(topFade, scroll.canScrollVertically(-1));
            setScrollFadeVisible(bottomFade, scroll.canScrollVertically(1));
        };
        scroll.setOnScrollChangeListener((v, sx, sy, osx, osy) -> update.run());
        View.OnLayoutChangeListener layoutListener =
                (v, left, top, right, bottom, oldLeft, oldTop, oldRight, oldBottom) ->
                        scroll.post(update);
        scroll.addOnLayoutChangeListener(layoutListener);
        if (scroll.getChildCount() > 0) {
            View child = scroll.getChildAt(0);
            if (child != null) {
                child.addOnLayoutChangeListener(layoutListener);
            }
        }
        scroll.post(update);
    }

    private static FrameLayout wrapScrollWithEdgeFades(Context ctx,
                                                       ScrollView scroll,
                                                       int fadeHeightDp) {
        FrameLayout wrap = new FrameLayout(ctx);
        wrap.addView(scroll, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT));

        int fadePx = dp(ctx, fadeHeightDp);
        View topFade = new View(ctx);
        topFade.setBackgroundResource(R.drawable.bg_modal_fade_top);
        topFade.setClickable(false);
        topFade.setFocusable(false);
        topFade.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        topFade.setAlpha(0f);
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, fadePx);
        topLp.gravity = Gravity.TOP;
        wrap.addView(topFade, topLp);

        View bottomFade = new View(ctx);
        bottomFade.setBackgroundResource(R.drawable.bg_modal_fade_bottom);
        bottomFade.setClickable(false);
        bottomFade.setFocusable(false);
        bottomFade.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        bottomFade.setAlpha(0f);
        FrameLayout.LayoutParams botLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, fadePx);
        botLp.gravity = Gravity.BOTTOM;
        wrap.addView(bottomFade, botLp);

        attachScrollEdgeFades(scroll, topFade, bottomFade);
        return wrap;
    }

    private static void setScrollFadeVisible(@Nullable View fade, boolean show) {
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

    private static void styleCentered(Dialog dialog, boolean wide) {
        View consumedAnchor = consumeAnchorView();
        Window w = dialog.getWindow();
        if (w == null) return;
        w.setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT));
        w.setWindowAnimations(R.style.ModalAnim);
        w.setDimAmount(PaneModalHelper.MODAL_DIM_AMOUNT);
        PaneModalHelper.centerOverPane(dialog, consumedAnchor, wide);
    }

    private static void hideKeyboard(Context ctx, View v) {
        try {
            InputMethodManager imm = (InputMethodManager)
                    ctx.getSystemService(Context.INPUT_METHOD_SERVICE);
            if (imm != null) imm.hideSoftInputFromWindow(v.getWindowToken(), 0);
        } catch (Exception ignored) {}
    }

    private static void shake(View v) {
        if (v == null || !PressAnim.areAnimatorsEnabled(v.getContext())
                || !v.isAttachedToWindow()) {
            return;
        }
        v.animate().withEndAction(null).cancel();
        v.animate()
                .translationX(14f).setDuration(55)
                .withEndAction(() -> {
                    if (!v.isAttachedToWindow()) return;
                    v.animate().translationX(-12f).setDuration(55)
                            .withEndAction(() -> {
                                if (!v.isAttachedToWindow()) return;
                                v.animate().translationX(8f).setDuration(55)
                                        .withEndAction(() -> {
                                            if (!v.isAttachedToWindow()) return;
                                            v.animate().translationX(0f).setDuration(80).start();
                                        }).start();
                            }).start();
                })
                .start();
    }

    private static int dp(Context ctx, int dp) {
        return Math.round(dp * ctx.getResources().getDisplayMetrics().density);
    }
}
