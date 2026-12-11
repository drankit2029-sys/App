package com.takeone.studio;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.util.AttributeSet;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Region;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.InsetDrawable;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.text.method.DigitsKeyListener;
import android.util.ArrayMap;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.TouchDelegate;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;
import androidx.core.content.ContextCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

import java.text.DecimalFormatSymbols;
import java.text.NumberFormat;
import java.util.Locale;

/**
 * Three-way value control: minus, value, plus.
 *
 * <ul>
 *   <li><b>Tap</b> minus/plus to step the value.</li>
 *   <li><b>Double-tap the value</b> to type an exact number.</li>
 *   <li><b>Tap and scroll left/right</b> anywhere on the control to scrub the
 *       value continuously, without lifting off.</li>
 * </ul>
 *
 * A single tap deliberately does nothing: no popup list and no keyboard.
 * Used for teleprompter text size / speed / words-per-line, the FX rack and
 * waveform zoom, so the same muscle memory applies everywhere.
 */
public class TeleValue extends LinearLayout {

    public interface OnValueChanged {
        void onValueChanged(int value);
    }

    /**
     * Continuous scrub notifications. Unlike {@link OnValueChanged}, these fire
     * while the finger is still down; the final committed value is reported
     * through {@link #onScrubFinished(int)} rather than the discrete listener.
     */
    public interface OnScrubListener {
        void onScrubValueChanged(int value);
        void onScrubFinished(int value);
    }

    private static final int DOUBLE_TAP_MS = 280;

    private int min;
    private int max = 100;
    private int step = 1;
    private int value;
    private String unit = "";

    public interface StepRule {
        int stepFor(int currentValue, int direction);
    }

    /**
     * Optional presentation override so a consumer can render dB, Hz or ratio
     * labels without subclassing. When unset, the numeric value is joined
     * with the configured unit.
     */
    public interface ValueFormatter {
        String formatValueText(int value);
    }

    private int valueScale = 1;
    private boolean keyboardEditMode = false;
    private StepRule stepRule;
    private ValueFormatter valueFormatter;

    public void setValueFormatter(ValueFormatter formatter) {
        this.valueFormatter = formatter;
        if (label != null) {
            label.setText(formatValueText(value));
        }
        updateAccessibilityDescription();
    }

    /**
     * Fixed-point divisor for high-resolution controls (e.g. 100 for basis
     * points where 10000 = 100% and 92 = 0.92%). Default is 1 (integer).
     */
    public void setValueScale(int scale) {
        this.valueScale = Math.max(1, scale);
        if (label != null) {
            label.setText(formatValueText(value));
        }
        updateAccessibilityDescription();
    }

    public int getValueScale() {
        return valueScale;
    }

    public void setStepRule(StepRule rule) {
        this.stepRule = rule;
    }

    private int effectiveStep(int fromValue, int dir) {
        if (stepRule != null) {
            return Math.max(1, stepRule.stepFor(fromValue, dir));
        }
        return Math.max(1, step);
    }

    private String formatNumberPart(int v) {
        Locale loc = Locale.getDefault();
        if (valueScale <= 1) {
            return String.format(loc, "%d", v);
        }
        if (v % valueScale == 0) {
            return String.format(loc, "%d", v / valueScale);
        }
        double d = v / (double) valueScale;
        DecimalFormatSymbols dfs = DecimalFormatSymbols.getInstance(loc);
        String sep = String.valueOf(dfs.getDecimalSeparator());
        String zero = String.valueOf(dfs.getZeroDigit());
        if (Math.abs((long) v) >= 10L * valueScale) {
            String s = String.format(loc, "%.1f", d);
            if (s.endsWith(sep + zero) || s.endsWith(sep + "0")) {
                s = s.substring(0, s.length() - sep.length() - 1);
            }
            return s;
        }
        String s = String.format(loc, "%.2f", d);
        while (s.contains(sep) && (s.endsWith(zero) || s.endsWith("0") || s.endsWith(sep))) {
            if (s.endsWith(sep)) {
                s = s.substring(0, s.length() - 1);
                break;
            }
            s = s.substring(0, s.length() - 1);
        }
        return s;
    }

    private String formatValueText(int v) {
        if (valueFormatter != null) {
            return valueFormatter.formatValueText(v);
        }
        String num = formatNumberPart(v);
        return unit.isEmpty() ? num : num + unit;
    }

    private OnValueChanged listener;
    private OnScrubListener scrubListener;

    private TextView caption;
    private LinearLayout controlRow;
    private boolean stacked;
    private TextView minus;
    private TextView plus;
    private TextView label;

    private float downX;
    private boolean scrubbing;
    private boolean verticalScrubbing;
    private boolean verticalScrubEnabled;
    private float downY;
    private int activePointerId = -1;
    private boolean movedBeyondSlop;
    private int dragStartValue;
    private float dragStartPos;
    private long lastTapAt = -DOUBLE_TAP_MS - 1;
    private boolean compact;
    private Dialog keyboardDialog;
    private EditText keyboardDialogInput;
    private String stateKey;

    public void setStateKey(String key) {
        this.stateKey = key;
    }

    public String getStateKey() {
        return stateKey;
    }

    public boolean isKeyboardDialogOpen() {
        return keyboardDialog != null && keyboardDialog.isShowing();
    }

    public String getKeyboardDialogDraft() {
        if (keyboardDialog != null && keyboardDialog.isShowing() && keyboardDialogInput != null) {
            CharSequence text = keyboardDialogInput.getText();
            return text != null ? text.toString() : "";
        }
        return null;
    }

    private static String buildAllowedNumericChars(boolean decimal, boolean signed) {
        DecimalFormatSymbols dfs = DecimalFormatSymbols.getInstance(Locale.getDefault());
        StringBuilder sb = new StringBuilder("0123456789");
        char zero = dfs.getZeroDigit();
        if (zero != '0') {
            for (int i = 0; i < 10; i++) {
                sb.append((char) (zero + i));
            }
        }
        if (decimal) {
            sb.append(".,");
            char decSep = dfs.getDecimalSeparator();
            if (decSep != '.' && decSep != ',') {
                sb.append(decSep);
            }
        }
        if (signed) {
            sb.append('-');
            char minusSign = dfs.getMinusSign();
            if (minusSign != '-') {
                sb.append(minusSign);
            }
        }
        return sb.toString();
    }
    private final Paint focusRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF focusRingRect = new RectF();

    public TeleValue(Context context) {
        this(context, null);
    }

    /** Required for XML inflation; without it the studio screen crashes. */
    public TeleValue(Context context, AttributeSet attrs) {
        super(context, attrs);
        build(context);
    }

    private void build(Context ctx) {
        setOrientation(VERTICAL);
        setGravity(Gravity.CENTER_HORIZONTAL);
        setFocusable(true);
        setWillNotDraw(false);
        focusRingPaint.setStyle(Paint.Style.STROKE);

        caption = new TextView(ctx);
        caption.setTextSize(8.5f);
        caption.setGravity(Gravity.CENTER);
        caption.setTextColor(0xFF8A93A0);
        caption.setSingleLine(true);
        caption.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        caption.setVisibility(GONE);
        addView(caption, new LayoutParams(LayoutParams.MATCH_PARENT,
                LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, 0, 0, 0);
        controlRow = row;
        applyControlRowBackground(dp(ctx, 26));

        int touchSize = dp(ctx, 48);
        minus = button(ctx, "−");
        plus = button(ctx, "+");
        minus.setMinWidth(touchSize);
        minus.setMinHeight(touchSize);
        plus.setMinWidth(touchSize);
        plus.setMinHeight(touchSize);
        applyStepperVisualSize(minus, dp(ctx, 24), touchSize, touchSize);
        applyStepperVisualSize(plus, dp(ctx, 24), touchSize, touchSize);

        label = new TextView(ctx);
        label.setTextColor(0xFFF2F4F7);
        label.setTextSize(12);
        label.setGravity(Gravity.CENTER);
        label.setSingleLine(true);
        label.setMaxLines(1);
        label.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        // The system long-press listener is intentionally not used: Android
        // would schedule the keyboard as soon as the finger rests, even if the
        // user then begins a scrub. A value hold is detected below instead.
        label.setLongClickable(false);

        row.addView(minus, new LayoutParams(touchSize, touchSize));
        LinearLayout.LayoutParams lp =
                new LinearLayout.LayoutParams(0,
                        LayoutParams.WRAP_CONTENT, 1f);
        row.addView(label, lp);
        row.addView(plus, new LayoutParams(touchSize, touchSize));

        setMinimumHeight(touchSize);
        addView(row, new LayoutParams(LayoutParams.MATCH_PARENT, touchSize));
        addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or_, ob) -> updateStepperTouchDelegates());

        minus.setOnClickListener(v -> {
            int s = effectiveStep(value, -1);
            int next = value - s;
            // If stepping down lands within one step of min, snap to min.
            if (value > min && next < min) next = min;
            setValue(next, true);
        });
        plus.setOnClickListener(v -> {
            int s = effectiveStep(value, 1);
            setValue(value + s, true);
        });

        // A single tap is intentionally inert; only a double-tap opens the
        // exact-value keyboard.
        label.setOnClickListener(v -> {
            if (scrubbing || movedBeyondSlop) return;
            long now = android.os.SystemClock.uptimeMillis();
            if (now - lastTapAt < DOUBLE_TAP_MS) {
                lastTapAt = 0;
                showKeyboardInput();
            } else {
                lastTapAt = now;
            }
        });
    }

    @Override
    public void setEnabled(boolean enabled) {
        super.setEnabled(enabled);
        setAlpha(enabled ? 1f : 0.35f);
        updateStepperButtons();
        if (label != null) {
            label.setEnabled(enabled);
            label.setClickable(enabled);
        }
    }

    private void updateStepperButtons() {
        if (minus == null || plus == null) return;
        boolean enabled = isEnabled();
        boolean canDec = enabled && value > min;
        boolean canInc = enabled && value < max;
        minus.setEnabled(canDec);
        minus.setClickable(canDec);
        minus.setAlpha(canDec ? 1f : 0.35f);
        plus.setEnabled(canInc);
        plus.setClickable(canInc);
        plus.setAlpha(canInc ? 1f : 0.35f);
    }

    private void clearChildPress() {
        if (minus != null) {
            minus.cancelLongPress();
            minus.setPressed(false);
        }
        if (plus != null) {
            plus.cancelLongPress();
            plus.setPressed(false);
        }
        if (label != null) {
            label.cancelLongPress();
            label.setPressed(false);
        }
    }

    private TextView button(Context ctx, String glyph) {
        TextView t = new TextView(ctx);
        t.setText(glyph);
        t.setTextSize(15);
        t.setGravity(Gravity.CENTER);
        t.setTextColor(0xFFF2F4F7);
        t.setBackgroundResource(R.drawable.bg_round_btn);
        t.setContentDescription(ctx.getString(
                glyph.equals("+") ? R.string.tele_increase : R.string.tele_decrease));
        OptionsSheet.applyButtonRole(t);
        PressAnim.applySoftWithRipple(t, 0.90f, R.drawable.ripple_circle);
        return t;
    }

    private void applyStepperVisualSize(TextView btn, int visualSizePx,
            int viewWidthPx, int viewHeightPx) {
        Context ctx = getContext();
        if (ctx == null || btn == null) return;
        int hInset = Math.max(0, (viewWidthPx - visualSizePx) / 2);
        int vInset = Math.max(0, (viewHeightPx - visualSizePx) / 2);
        Drawable bg = ContextCompat.getDrawable(ctx, R.drawable.bg_round_btn);
        if (bg != null) {
            btn.setBackground(new InsetDrawable(bg.mutate(), hInset, vInset, hInset, vInset));
        }
    }

    private void applyControlRowBackground(int pillHeightPx) {
        Context ctx = getContext();
        if (ctx == null || controlRow == null) return;
        if (stacked) {
            controlRow.setBackgroundResource(R.drawable.bg_search);
            return;
        }
        int touchH = dp(ctx, 48);
        int vInset = Math.max(0, (touchH - pillHeightPx) / 2);
        Drawable bg = ContextCompat.getDrawable(ctx, R.drawable.bg_search);
        if (bg != null) {
            controlRow.setBackground(new InsetDrawable(bg.mutate(), 0, vInset, 0, vInset));
        }
    }

    public boolean isStacked() {
        return stacked;
    }

    /** Small name shown above the stepper, so controls need no external label. */
    public void setCaption(String s) {
        if (caption == null) return;
        if (s == null || s.isEmpty()) {
            caption.setVisibility(GONE);
        } else {
            caption.setText(s);
            caption.setVisibility(VISIBLE);
        }
        updateAccessibilityDescription();
    }

    /**
     * Stacks minus/value/plus vertically for a narrow rail, such as waveform
     * zoom. Gesture handling is unchanged: a horizontal scrub still adjusts
     * the value, while taps retain their four behaviours.
     */
    public void setStacked(boolean stacked) {
        if (controlRow == null || minus == null || label == null || plus == null) {
            return;
        }
        this.stacked = stacked;
        Context ctx = getContext();
        int button = dp(ctx, stacked ? 24 : (compact ? 22 : 24));
        int touchSize = dp(ctx, 48);
        applyControlRowBackground(dp(ctx, compact ? 22 : 26));
        controlRow.setOrientation(stacked ? VERTICAL : HORIZONTAL);
        controlRow.setGravity(stacked ? Gravity.CENTER_HORIZONTAL
                : Gravity.CENTER_VERTICAL);
        detachFromParent(minus);
        detachFromParent(label);
        detachFromParent(plus);
        controlRow.removeAllViews();
        if (stacked) {
            // Label spans the full width on top so values ("24sp", "140wpm",
            // "6 wpl", "0.92%") never clip, while minus and plus sit
            // side-by-side below with real 48dp x 48dp touch bounds (96dp total).
            controlRow.setPadding(0, dp(ctx, 2), 0, 0);
            minus.setMinWidth(touchSize);
            minus.setMinHeight(touchSize);
            plus.setMinWidth(touchSize);
            plus.setMinHeight(touchSize);
            applyStepperVisualSize(minus, button, touchSize, touchSize);
            applyStepperVisualSize(plus, button, touchSize, touchSize);
            label.setTextSize(11f);
            label.setMinWidth(0);
            label.setPadding(dp(ctx, 2), 0, dp(ctx, 2), 0);
            controlRow.setLayoutParams(new LayoutParams(
                    LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            controlRow.addView(label, new LayoutParams(
                    LayoutParams.MATCH_PARENT, dp(ctx, 20)));
            LinearLayout stepperRow = new LinearLayout(ctx);
            stepperRow.setOrientation(HORIZONTAL);
            stepperRow.setGravity(Gravity.CENTER);
            stepperRow.addView(minus, new LayoutParams(touchSize, touchSize));
            stepperRow.addView(plus, new LayoutParams(touchSize, touchSize));
            controlRow.addView(stepperRow, new LayoutParams(
                    LayoutParams.MATCH_PARENT, touchSize));
        } else {
            controlRow.setPadding(0, 0, 0, 0);
            applyStepperVisualSize(minus, button, touchSize, touchSize);
            applyStepperVisualSize(plus, button, touchSize, touchSize);
            label.setTextSize(compact ? 11f : 12f);
            label.setMinWidth(dp(ctx, compact ? 40 : 44));
            label.setPadding(dp(ctx, 3), 0, dp(ctx, 3), 0);
            controlRow.setLayoutParams(new LayoutParams(
                    LayoutParams.MATCH_PARENT, touchSize));
            controlRow.addView(minus, new LayoutParams(touchSize, touchSize));
            controlRow.addView(label, new LayoutParams(0,
                    LayoutParams.WRAP_CONTENT, 1f));
            controlRow.addView(plus, new LayoutParams(touchSize, touchSize));
        }
        requestLayout();
    }

    /**
     * Compacts the control for dense FX cards: smaller caption, label and
     * stepper buttons without changing its gestures. Ignored in stacked mode
     * because that rail already has its own sizing.
     */
    public void setCompact(boolean compact) {
        this.compact = compact;
        Context ctx = getContext();
        if (ctx == null) return;
        if (caption != null) {
            caption.setTextSize(compact ? 8f : 8.5f);
        }
        if (label != null) {
            label.setTextSize(compact ? 11f : 12f);
            if (!stacked) {
                label.setMinWidth(dp(ctx, compact ? 40 : 44));
                label.setPadding(dp(ctx, 3), 0, dp(ctx, 3), 0);
            }
        }
        if (!stacked && controlRow != null
                && minus != null && plus != null) {
            int visualSize = dp(ctx, compact ? 22 : 24);
            int pillHeight = dp(ctx, compact ? 22 : 26);
            int touchSize = dp(ctx, 48);
            applyStepperVisualSize(minus, visualSize, touchSize, touchSize);
            applyStepperVisualSize(plus, visualSize, touchSize, touchSize);
            applyControlRowBackground(pillHeight);
            minus.setLayoutParams(new LayoutParams(touchSize, touchSize));
            plus.setLayoutParams(new LayoutParams(touchSize, touchSize));
            if (controlRow.getLayoutParams() instanceof LayoutParams) {
                LayoutParams rp = (LayoutParams)
                        controlRow.getLayoutParams();
                rp.height = touchSize;
                controlRow.setLayoutParams(rp);
            }
        }
        requestLayout();
    }

    public boolean isCompact() {
        return compact;
    }

    /** Values the wheel may show when {@code step > 1}, padded to range. */
    private int[] steppedValues() {
        java.util.ArrayList<Integer> out = new java.util.ArrayList<>();
        if (stepRule != null) {
            int cur = min;
            out.add(cur);
            while (cur < max) {
                int s = Math.max(1, stepRule.stepFor(cur, 1));
                int next = (cur == min && s > 1)
                        ? ((cur / s) + 1) * s
                        : cur + s;
                if (next <= cur) next = cur + 1;
                if (next >= max) {
                    out.add(max);
                    break;
                }
                out.add(next);
                cur = next;
            }
        } else {
            int rem = ((min % step) + step) % step;
            int first = (rem == 0) ? min : Math.min(max, min + (step - rem));
            if (first > min && (valueScale > 1 || min < 0)) {
                out.add(min);
            }
            for (int v = first; v <= max; v += step) {
                out.add(v);
            }
            if (!out.isEmpty() && out.get(out.size() - 1) < max) {
                out.add(max);
            }
            if (out.isEmpty()) {
                for (int v = min; v <= max; v++) out.add(v);
            }
        }
        int[] arr = new int[out.size()];
        for (int i = 0; i < out.size(); i++) arr[i] = out.get(i);
        return arr;
    }

    private String[] steppedLabels() {
        int[] vals = steppedValues();
        String[] out = new String[vals.length];
        for (int i = 0; i < vals.length; i++) {
            out[i] = formatValueText(vals[i]);
        }
        return out;
    }

    /** Test hook: the wheel labels for the configured step. */
    String[] steppedLabelsForTest() {
        return steppedLabels();
    }

    public void configure(int min, int max, int step, int value, String unit) {
        this.min = min;
        this.max = max;
        this.step = Math.max(1, step);
        this.unit = unit == null ? "" : unit;
        setValue(value, false);
        updateStepperButtons();
    }

    public void setOnValueChanged(OnValueChanged l) {
        listener = l;
    }

    public void setOnScrubListener(OnScrubListener l) {
        scrubListener = l;
    }

    /**
     * Allows vertical drags to scrub the value (drag up increases), reported
     * through the same {@link OnScrubListener} as horizontal scrubs. Off by
     * default so a vertical pass over an unrelated control stays inert.
     */
    public void setVerticalScrub(boolean enabled) {
        verticalScrubEnabled = enabled;
    }

    public int getValue() {
        return value;
    }

    public int getMin() {
        return min;
    }

    private int clamp(int v) {
        return Math.max(min, Math.min(max, v));
    }

    public void setValue(int v, boolean notify) {
        int nv = clamp(v);
        String formatted = formatValueText(nv);
        if (nv == value && label != null
                && formatted.contentEquals(label.getText())) {
            updateStepperButtons();
            return;
        }
        value = nv;
        if (label != null) {
            label.setText(formatted);
        }
        updateStepperButtons();
        updateAccessibilityDescription();
        if (notify && listener != null) listener.onValueChanged(value);
    }

    // ---- keyboard ----

    private String captionTitle() {
        CharSequence cap = caption != null ? caption.getText() : null;
        if (cap != null && cap.length() > 0) {
            return cap.toString();
        }
        return getContext().getString(R.string.tele_value_picker);
    }

    private void styleModalWindow(Dialog dialog) {
        OptionsSheet.setAnchorView(this);
        OptionsSheet.styleAsCentered(dialog);
    }

    /** Overridable presentation hook so gesture routing is unit-testable. */
    protected void showKeyboardInput() {
        showKeyboardInputInternal(null);
    }

    /** Opens the keyboard input dialog pre-populated with a saved draft string. */
    public void showKeyboardInputWithDraft(String draft) {
        showKeyboardInputInternal(draft);
    }

    private void showKeyboardInputInternal(String initialDraft) {
        final Context ctx = getContext();
        if (ctx == null) return;
        if (keyboardDialog != null && keyboardDialog.isShowing()) return;
        try {
            final Dialog d = new Dialog(ctx, R.style.TakeOneCenterDialog);
            keyboardDialog = d;
            d.setOnDismissListener(dd -> {
                if (keyboardDialog == d) {
                    keyboardDialog = null;
                    keyboardDialogInput = null;
                }
            });
            d.requestWindowFeature(Window.FEATURE_NO_TITLE);

            ScrollView scroll = new ScrollView(ctx);
            scroll.setFillViewport(true);
            scroll.setOverScrollMode(View.OVER_SCROLL_IF_CONTENT_SCROLLS);
            scroll.setBackgroundResource(R.drawable.bg_modal);
            HardwareApiManager.get().setElevationCompat(scroll, dp(ctx, 16));

            int pad = dp(ctx, 20);
            LinearLayout box = new LinearLayout(ctx);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(pad, pad, pad, pad);

            String titleText = captionTitle();
            String minText = formatValueText(min);
            String maxText = formatValueText(max);

            TextView title = new TextView(ctx);
            title.setText(titleText);
            title.setGravity(Gravity.CENTER);
            title.setTextColor(0xFFF2F4F7);
            title.setTextSize(18);
            title.setTypeface(android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.NORMAL));
            box.addView(title, new LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT));

            TextView sub = new TextView(ctx);
            sub.setText(ctx.getString(R.string.range_dash_fmt,
                    formatValueText(min), formatValueText(max)));
            sub.setGravity(Gravity.CENTER);
            sub.setTextColor(0xFF9AA3AF);
            sub.setTextSize(12);
            LayoutParams subLp = new LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT);
            subLp.topMargin = dp(ctx, 4);
            box.addView(sub, subLp);

            LinearLayout inputBox = new LinearLayout(ctx);
            inputBox.setOrientation(LinearLayout.VERTICAL);
            inputBox.setBackgroundResource(R.drawable.bg_search);
            inputBox.setPadding(dp(ctx, 14), dp(ctx, 2),
                    dp(ctx, 14), dp(ctx, 2));
            LayoutParams ibLp = new LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT);
            ibLp.topMargin = dp(ctx, 16);

            final EditText input = new EditText(ctx);
            input.setId(View.generateViewId());
            title.setLabelFor(input.getId());
            input.setHint(ctx.getString(
                    R.string.a11y_tele_input_hint, titleText, minText, maxText));
            input.setContentDescription(ctx.getString(
                    R.string.a11y_tele_input_desc, titleText, minText, maxText));
            input.setBackground(null);
            input.setGravity(Gravity.CENTER);
            input.setTextColor(0xFFF2F4F7);
            input.setHintTextColor(0xFF949EB3);
            input.setTextSize(16);
            input.setSingleLine(true);
            input.setMaxLines(1);
            // Signed keyboards appear only for ranges that can go negative
            // (e.g. a -24..+24 dB trim), so every existing positive-only
            // control keeps its familiar keypad.
            boolean signed = min < 0;
            boolean decimal = valueScale > 1;
            int inputType = InputType.TYPE_CLASS_NUMBER;
            if (signed) {
                inputType |= InputType.TYPE_NUMBER_FLAG_SIGNED;
            }
            if (decimal) {
                inputType |= InputType.TYPE_NUMBER_FLAG_DECIMAL;
            }
            input.setInputType(inputType);
            char localeZero = DecimalFormatSymbols.getInstance(Locale.getDefault()).getZeroDigit();
            if (decimal || localeZero != '0') {
                input.setKeyListener(DigitsKeyListener.getInstance(
                        buildAllowedNumericChars(decimal, signed)));
                input.setRawInputType(inputType);
            }
            keyboardDialogInput = input;
            if (initialDraft != null) {
                input.setText(initialDraft);
                try {
                    input.setSelection(initialDraft.length());
                } catch (Exception ignored) {
                }
            } else {
                input.setText(formatNumberPart(value));
                input.setSelectAllOnFocus(true);
            }
            inputBox.addView(input, new LayoutParams(
                    LayoutParams.MATCH_PARENT, dp(ctx, 50)));
            box.addView(inputBox, ibLp);

            LinearLayout row = new LinearLayout(ctx);
            row.setOrientation(LinearLayout.HORIZONTAL);
            LayoutParams rowLp = new LayoutParams(LayoutParams.MATCH_PARENT,
                    LayoutParams.WRAP_CONTENT);
            rowLp.topMargin = dp(ctx, 14);

            TextView cancelBtn = new TextView(ctx);
            cancelBtn.setText(ctx.getString(R.string.cancel));
            cancelBtn.setTextSize(14);
            cancelBtn.setTypeface(android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.NORMAL));
            cancelBtn.setGravity(Gravity.CENTER);
            cancelBtn.setTextColor(0xFF9AA3AF);
            cancelBtn.setBackgroundResource(R.drawable.bg_btn_ghost);

            TextView okBtn = new TextView(ctx);
            okBtn.setText(ctx.getString(R.string.settings_done));
            okBtn.setTextSize(14);
            okBtn.setTypeface(android.graphics.Typeface.create(
                    "sans-serif-medium", android.graphics.Typeface.NORMAL));
            okBtn.setGravity(Gravity.CENTER);
            okBtn.setTextColor(0xFFFFFFFF);
            okBtn.setBackgroundResource(R.drawable.bg_btn_primary);

            LayoutParams half = new LayoutParams(0, dp(ctx, 48), 1f);
            half.setMarginEnd(dp(ctx, 6));
            LayoutParams half2 = new LayoutParams(0, dp(ctx, 48), 1f);
            half2.setMarginStart(dp(ctx, 6));
            row.addView(cancelBtn, half);
            row.addView(okBtn, half2);
            box.addView(row, rowLp);
            cancelBtn.setFocusable(true);
            okBtn.setFocusable(true);
            OptionsSheet.applyButtonRole(cancelBtn);
            OptionsSheet.applyButtonRole(okBtn);
            PressAnim.applyWithRipple(cancelBtn, R.drawable.ripple_rounded_16);
            PressAnim.applyWithRipple(okBtn, R.drawable.ripple_rounded_16);

            scroll.addView(box, new ScrollView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            d.setContentView(scroll);
            input.setImeOptions(android.view.inputmethod.EditorInfo
                    .IME_ACTION_DONE);
            input.setOnEditorActionListener((v2, actionId, ev) -> {
                if (actionId == android.view.inputmethod.EditorInfo
                        .IME_ACTION_DONE) {
                    if (commitTyped(input)) d.dismiss();
                    return true;
                }
                return false;
            });
            cancelBtn.setOnClickListener(v -> d.dismiss());
            okBtn.setOnClickListener(v -> {
                if (commitTyped(input)) d.dismiss();
            });
            styleModalWindow(d);
            Window w = d.getWindow();
            if (w != null) {
                w.setSoftInputMode(WindowManager.LayoutParams
                        .SOFT_INPUT_STATE_VISIBLE
                        | WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
            }
            d.setOnShowListener(dd -> input.requestFocus());
            d.show();
            input.post(() -> {
                android.view.inputmethod.InputMethodManager imm =
                        (android.view.inputmethod.InputMethodManager) ctx
                                .getSystemService(Context.INPUT_METHOD_SERVICE);
                if (imm != null) {
                    imm.showSoftInput(input,
                            android.view.inputmethod.InputMethodManager
                                    .SHOW_IMPLICIT);
                }
            });
            // Back / outside-tap dismisses WITHOUT committing: cancelling
            // must never mutate the value.
        } catch (Exception ignored) {
            keyboardDialog = null;
            keyboardDialogInput = null;
        }
    }

    /** Parses and commits the typed value exactly once.
     * @return true when the dialog may close */
    private boolean commitTyped(EditText input) {
        try {
            String raw = input.getText().toString().trim();
            if (raw.isEmpty()) {
                input.setError(null);
                return true;
            }
            double parsed;
            try {
                java.text.ParsePosition pp = new java.text.ParsePosition(0);
                Number n = NumberFormat.getInstance(Locale.getDefault()).parse(raw, pp);
                if (n != null && pp.getIndex() == raw.length()) {
                    parsed = n.doubleValue();
                } else {
                    parsed = Double.parseDouble(raw.replace(',', '.'));
                }
            } catch (Exception ex) {
                parsed = Double.parseDouble(raw.replace(',', '.'));
            }
            int v = valueScale > 1
                    ? (int) Math.round(parsed * valueScale)
                    : (int) Math.round(parsed);
            // Typed entry must honor the same step grid as scrubbing.
            if (step > 1) v = Math.round(v / (float) step) * step;
            setValue(v, true);
            input.setError(null);
            return true;
        } catch (Exception e) {
            if (getContext() != null) {
                input.setError(getContext().getString(R.string.tele_value_invalid));
            }
            return false;
        }
    }

    /**
     * Horizontal scrubs are intercepted here rather than in an
     * {@code OnTouchListener}: the minus, value and plus children are all
     * clickable, so they consume ACTION_DOWN and the parent would never see
     * the gesture at all.
     *
     * <p>Only a clean tap reaches the children. Motion beyond touch slop is
     * consumed here, so a scrolling finger can never turn into a value change
     * or a stray double-tap.
     */
    @Override
    public boolean dispatchTouchEvent(MotionEvent ev) {
        if (!isEnabled()) {
            return false;
        }
        switch (ev.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = ev.getX();
                downY = ev.getY();
                activePointerId = eventPointerId(ev, 0);
                movedBeyondSlop = false;
                scrubbing = false;
                verticalScrubbing = false;
                return super.dispatchTouchEvent(ev);
            case MotionEvent.ACTION_POINTER_DOWN:
                // A second finger invalidates tap and double-tap semantics.
                movedBeyondSlop = true;
                clearChildPress();
                return true;
            case MotionEvent.ACTION_MOVE: {
                int pointerIndex = ev.findPointerIndex(activePointerId);
                if (pointerIndex < 0) return true;
                float x = ev.getX(pointerIndex);
                float y = ev.getY(pointerIndex);
                float dx = x - downX;
                float dy = y - downY;
                float slop = ViewConfiguration.get(getContext())
                        .getScaledTouchSlop();
                if (!movedBeyondSlop
                        && Math.max(Math.abs(dx), Math.abs(dy)) > slop) {
                    movedBeyondSlop = true;
                    clearChildPress();
                }
                if (!scrubbing && !verticalScrubbing) {
                    // Claim the gesture once its direction is clear. A
                    // vertical move is consumed so it cannot become a tap
                    // when the finger lifts — unless vertical scrubbing is
                    // enabled, in which case it drives the value.
                    if (!movedBeyondSlop) {
                        return super.dispatchTouchEvent(ev);
                    }
                    if (Math.abs(dx) > Math.abs(dy)) {
                        scrubbing = true;
                        lastTapAt = 0;
                        dragStartValue = value;
                        dragStartPos = x;
                        if (getParent() != null) {
                            getParent().requestDisallowInterceptTouchEvent(true);
                        }
                    } else if (verticalScrubEnabled) {
                        verticalScrubbing = true;
                        lastTapAt = 0;
                        dragStartValue = value;
                        // Anchor at the current position like horizontal
                        // scrub does: anchoring at the touch-down point
                        // makes the value jump by the slop distance.
                        dragStartPos = y;
                        if (getParent() != null) {
                            getParent().requestDisallowInterceptTouchEvent(true);
                        }
                    } else {
                        return true;
                    }
                }
                if (verticalScrubbing) {
                    // Drag upward increases the value, drag downward decreases it,
                    // matching the direction the finger moves away from the
                    // starting point.
                    int delta = (int) Math.round((dragStartPos - y)
                            / dp(getContext(), 7));
                    int s = effectiveStep(dragStartValue, delta >= 0 ? 1 : -1);
                    setLiveValue(dragStartValue + delta * s);
                    return true;
                }
                float dxScrub = (getLayoutDirection() == View.LAYOUT_DIRECTION_RTL)
                        ? (dragStartPos - x) : (x - dragStartPos);
                int delta = (int) Math.round(dxScrub / dp(getContext(), 7));
                scrubTo(dragStartValue, delta);
                return true;
            }
            case MotionEvent.ACTION_POINTER_UP: {
                int lifted = eventPointerId(ev, ev.getActionIndex());
                if (lifted == activePointerId) {
                    return finishInterruptedGesture();
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (scrubbing || verticalScrubbing) {
                    scrubbing = false;
                    verticalScrubbing = false;
                    if (getParent() != null) {
                        getParent().requestDisallowInterceptTouchEvent(false);
                    }
                    // A scrub reports through the scrub listener only. The
                    // discrete listener remains reserved for +/- and keyboard
                    // commits.
                    if (scrubListener != null) scrubListener.onScrubFinished(value);
                    performClick();
                    return true;
                }
                if (movedBeyondSlop) {
                    movedBeyondSlop = false;
                    return true;
                }
                return super.dispatchTouchEvent(ev);
            default:
                return super.dispatchTouchEvent(ev);
        }
    }

    private boolean finishInterruptedGesture() {
        activePointerId = -1;
        if (scrubbing || verticalScrubbing) {
            scrubbing = false;
            verticalScrubbing = false;
            if (getParent() != null) {
                getParent().requestDisallowInterceptTouchEvent(false);
            }
            if (scrubListener != null) scrubListener.onScrubFinished(value);
            performClick();
        }
        movedBeyondSlop = true;
        return true;
    }

    private static int eventPointerId(MotionEvent ev, int pointerIndex) {
        try {
            return ev.getPointerId(pointerIndex);
        } catch (Exception e) {
            return -1;
        }
    }

    private void setLiveValue(int v) {
        int before = value;
        setValue(v, false);
        if (value != before && scrubListener != null) {
            scrubListener.onScrubValueChanged(value);
        }
    }

    /**
     * Applies a scrub delta measured in 7dp ticks. Without a step rule this
     * is one fixed step per tick; with a piecewise rule (e.g. zoom) each
     * tick steps from the running value so bracket boundaries are honored
     * instead of extrapolating a single step across the whole drag.
     */
    private void scrubTo(int startValue, int delta) {
        if (delta == 0) {
            setLiveValue(startValue);
            return;
        }
        if (stepRule == null) {
            int s = effectiveStep(startValue, delta >= 0 ? 1 : -1);
            setLiveValue(startValue + delta * s);
            return;
        }
        int dir = delta >= 0 ? 1 : -1;
        int v = startValue;
        for (int i = 0; i < Math.abs(delta); i++) {
            v += dir * effectiveStep(v, dir);
        }
        setLiveValue(v);
    }

    private void updateAccessibilityDescription() {
        String formatted = formatValueText(value);
        CharSequence cap = caption != null ? caption.getText() : null;
        Context ctx = getContext();
        boolean hasCap = cap != null && cap.length() > 0;
        if (hasCap) {
            if (ctx != null) {
                setContentDescription(ctx.getString(
                        R.string.a11y_tele_value_desc, cap.toString(), formatted));
            } else {
                setContentDescription(cap + ", " + formatted);
            }
        } else {
            setContentDescription(formatted);
        }
        if (ctx != null) {
            if (minus != null) {
                minus.setContentDescription(hasCap
                        ? ctx.getString(R.string.tele_decrease_param, cap.toString())
                        : ctx.getString(R.string.tele_decrease));
            }
            if (plus != null) {
                plus.setContentDescription(hasCap
                        ? ctx.getString(R.string.tele_increase_param, cap.toString())
                        : ctx.getString(R.string.tele_increase));
            }
        }
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        updateAccessibilityDescription();
        info.setContentDescription(getContentDescription());
        info.setClassName(android.widget.SeekBar.class.getName());
        info.setRangeInfo(AccessibilityNodeInfo.RangeInfo.obtain(
                AccessibilityNodeInfo.RangeInfo.RANGE_TYPE_INT, min, max, value));
        if (isEnabled()) {
            info.setClickable(true);
            AccessibilityNodeInfoCompat compat = AccessibilityNodeInfoCompat.wrap(info);
            Context ctx = getContext();
            if (ctx != null) {
                compat.addAction(new AccessibilityNodeInfoCompat.AccessibilityActionCompat(
                        AccessibilityNodeInfoCompat.ACTION_CLICK,
                        ctx.getString(R.string.tele_enter_value)));
            }
            if (value < max) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_FORWARD);
            }
            if (value > min) {
                info.addAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_BACKWARD);
            }
        }
    }

    @Override
    public boolean performAccessibilityAction(int action, Bundle arguments) {
        if (super.performAccessibilityAction(action, arguments)) {
            return true;
        }
        if (!isEnabled()) return false;
        if (action == AccessibilityNodeInfoCompat.ACTION_CLICK) {
            showKeyboardInput();
            return true;
        }
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
            int s = effectiveStep(value, 1);
            setValue(value + s, true);
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            return true;
        }
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
            int s = effectiveStep(value, -1);
            int next = value - s;
            if (value > min && next < min) next = min;
            setValue(next, true);
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            return true;
        }
        return false;
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction,
                                  @androidx.annotation.Nullable Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        if (!gainFocus && keyboardEditMode) {
            keyboardEditMode = false;
            Context ctx = getContext();
            if (ctx != null) {
                ViewCompat.setStateDescription(this,
                        ctx.getString(R.string.a11y_graph_mode_nav));
            } else {
                ViewCompat.setStateDescription(this, null);
            }
        }
        invalidate();
    }

    @Override
    protected void dispatchDraw(Canvas canvas) {
        super.dispatchDraw(canvas);
        if (isFocused()) {
            float density = getResources().getDisplayMetrics().density;
            float strokePx = keyboardEditMode ? (3f * density) : (2f * density);
            focusRingPaint.setStrokeWidth(strokePx);
            focusRingPaint.setColor(keyboardEditMode ? 0xFF7CC4FF : 0xFF4EA1FF);
            float half = strokePx * 0.5f;
            focusRingRect.set(half, half, getWidth() - half, getHeight() - half);
            float radius = 12f * density;
            canvas.drawRoundRect(focusRingRect, radius, radius, focusRingPaint);
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (!isEnabled()) {
            return super.onKeyDown(keyCode, event);
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: {
                keyboardEditMode = !keyboardEditMode;
                Context ctx = getContext();
                if (ctx != null) {
                    String modeDesc = ctx.getString(keyboardEditMode
                            ? R.string.a11y_graph_mode_edit
                            : R.string.a11y_graph_mode_nav);
                    ViewCompat.setStateDescription(this, modeDesc);
                    announceForAccessibility(modeDesc);
                }
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                invalidate();
                return true;
            }
            case KeyEvent.KEYCODE_ESCAPE:
                if (keyboardEditMode) {
                    keyboardEditMode = false;
                    Context ctx = getContext();
                    if (ctx != null) {
                        String navDesc = ctx.getString(R.string.a11y_graph_mode_nav);
                        ViewCompat.setStateDescription(this, navDesc);
                        announceForAccessibility(navDesc);
                    }
                    invalidate();
                    return true;
                }
                return super.onKeyDown(keyCode, event);
            case KeyEvent.KEYCODE_DPAD_RIGHT:
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN: {
                if (!keyboardEditMode) {
                    return super.onKeyDown(keyCode, event);
                }
                boolean rtl = getLayoutDirection() == View.LAYOUT_DIRECTION_RTL;
                boolean increment;
                if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
                    increment = true;
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
                    increment = false;
                } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    increment = !rtl;
                } else {
                    increment = rtl;
                }
                if (increment) {
                    int s = effectiveStep(value, 1);
                    setValue(value + s, true);
                } else {
                    int s = effectiveStep(value, -1);
                    int next = value - s;
                    if (value > min && next < min) next = min;
                    setValue(next, true);
                }
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            }
            case KeyEvent.KEYCODE_PLUS:
            case KeyEvent.KEYCODE_EQUALS:
            case KeyEvent.KEYCODE_NUMPAD_ADD: {
                int s = effectiveStep(value, 1);
                setValue(value + s, true);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            }
            case KeyEvent.KEYCODE_MINUS:
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT: {
                int s = effectiveStep(value, -1);
                int next = value - s;
                if (value > min && next < min) next = min;
                setValue(next, true);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            }
            default:
                return super.onKeyDown(keyCode, event);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        keyboardEditMode = false;
        scrubbing = false;
        verticalScrubbing = false;
        movedBeyondSlop = false;
        if (keyboardDialog != null) {
            try {
                if (keyboardDialog.isShowing()) {
                    keyboardDialog.dismiss();
                }
            } catch (Exception ignored) {
            }
            keyboardDialog = null;
            keyboardDialogInput = null;
        }
        super.onDetachedFromWindow();
    }

    private static void detachFromParent(View v) {
        if (v != null && v.getParent() instanceof android.view.ViewGroup) {
            ((android.view.ViewGroup) v.getParent()).removeView(v);
        }
    }

    private void updateStepperTouchDelegates() {
        if (controlRow == null || minus == null || plus == null) return;
        // Both horizontal and stacked steppers have real 48dp x 48dp view bounds;
        // clearing any TouchDelegate prevents clipped dispatch and label interception.
        setTouchDelegate(null);
    }

    private static void clampRectToBounds(Rect rect, int maxW, int maxH) {
        if (rect.left < 0) {
            int shift = -rect.left;
            rect.left = 0;
            rect.right = Math.min(maxW, rect.right + shift);
        }
        if (rect.right > maxW) {
            int shift = rect.right - maxW;
            rect.right = maxW;
            rect.left = Math.max(0, rect.left - shift);
        }
        if (rect.top < 0) {
            int shift = -rect.top;
            rect.top = 0;
            rect.bottom = Math.min(maxH, rect.bottom + shift);
        }
        if (rect.bottom > maxH) {
            int shift = rect.bottom - maxH;
            rect.bottom = maxH;
            rect.top = Math.max(0, rect.top - shift);
        }
        rect.left = Math.max(0, Math.min(maxW, rect.left));
        rect.right = Math.max(rect.left, Math.min(maxW, rect.right));
        rect.top = Math.max(0, Math.min(maxH, rect.top));
        rect.bottom = Math.max(rect.top, Math.min(maxH, rect.bottom));
    }

    private static void expandRectToMinSize(Rect rect, int minSizePx) {
        int dw = minSizePx - rect.width();
        if (dw > 0) {
            int half = (dw + 1) / 2;
            rect.left -= half;
            rect.right += half;
        }
        int dh = minSizePx - rect.height();
        if (dh > 0) {
            int half = (dh + 1) / 2;
            rect.top -= half;
            rect.bottom += half;
        }
    }

    private static final class DualTouchDelegate extends TouchDelegate {
        private final TouchDelegate first;
        private final TouchDelegate second;
        private final Rect firstBounds;
        private final View firstTarget;
        private final Rect secondBounds;
        private final View secondTarget;

        DualTouchDelegate(View parent,
                          Rect firstBounds, View firstTarget,
                          Rect secondBounds, View secondTarget) {
            super(new Rect(), parent);
            this.firstBounds = new Rect(firstBounds);
            this.firstTarget = firstTarget;
            this.secondBounds = new Rect(secondBounds);
            this.secondTarget = secondTarget;
            this.first = new TouchDelegate(this.firstBounds, firstTarget);
            this.second = new TouchDelegate(this.secondBounds, secondTarget);
        }

        @Override
        public boolean onTouchEvent(MotionEvent event) {
            float x = event.getX();
            float y = event.getY();
            boolean handled = first.onTouchEvent(event);
            if (!handled) {
                event.setLocation(x, y);
                handled = second.onTouchEvent(event);
            }
            return handled;
        }

        @NonNull
        @Override
        @RequiresApi(Build.VERSION_CODES.Q)
        public AccessibilityNodeInfo.TouchDelegateInfo getTouchDelegateInfo() {
            ArrayMap<Region, View> targetMap = new ArrayMap<>(2);
            if (!firstBounds.isEmpty() && firstTarget != null) {
                targetMap.put(new Region(firstBounds), firstTarget);
            }
            if (!secondBounds.isEmpty() && secondTarget != null) {
                targetMap.put(new Region(secondBounds), secondTarget);
            }
            return new AccessibilityNodeInfo.TouchDelegateInfo(targetMap);
        }
    }

    private static int dp(Context c, int v) {
        return Math.round(v * c.getResources().getDisplayMetrics().density);
    }
}
