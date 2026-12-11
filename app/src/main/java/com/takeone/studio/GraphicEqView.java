package com.takeone.studio;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.core.view.ViewCompat;

/**
 * Interactive canvas for the graphic EQ: one vertical handle per band of the
 * selected layout (10 or 31 bands). Dragging a handle vertically sets that
 * band's gain; the live response curve is rebuilt from the same biquads the
 * processor uses.
 */
final class GraphicEqView extends EqCurveView {

    private static final double[] FREQ_10 = {
            31.25, 62.5, 125, 250, 500, 1000, 2000, 4000, 8000, 16000};
    private static final double[] FREQ_31 = {
            20, 25, 31.5, 40, 50, 63, 80, 100, 125, 160, 200, 250, 315, 400,
            500, 630, 800, 1000, 1250, 1600, 2000, 2500, 3150, 4000, 5000,
            6300, 8000, 10000, 12500, 16000, 20000};

    private final GraphicEqProcessor scratch;
    private int active = -1;
    private int focusedBand = 0;
    private boolean keyboardEditMode = false;

    GraphicEqView(Context ctx, DspChain.EffectSlot slot, Runnable onMutated) {
        super(ctx, slot, 20f, onMutated);
        scratch = (GraphicEqProcessor) FxRackChain.createProcessor("geq");
        scratch.prepare(DspChain.SAMPLE_RATE, 2);
        syncFromSlot();
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        updateAccessibilityDescription();
    }

    @Override
    protected void syncFromSlot() {
        for (FxParameter param : scratch.getParameters()) {
            int raw = "out".equals(param.id)
                    ? slot.value
                    : extra(param.id, param.defaultRaw);
            param.setCurrentRaw(param.clampRaw(raw));
        }
    }

    private double[] freqs() {
        FxParameter layout = param("bands");
        return layout != null && layout.getCurrentRaw() == 1
                ? FREQ_31 : FREQ_10;
    }

    private int bandCount() {
        return freqs().length;
    }

    @Override
    protected float responseDb(float f) {
        return (float) Dsp.cascadeMagDb(scratch.buildSections(), f,
                DspChain.SAMPLE_RATE);
    }

    private FxParameter param(String id) {
        for (FxParameter p : scratch.getParameters()) {
            if (p.id.equals(id)) return p;
        }
        return null;
    }

    @Override
    protected void onDrawHandles(Canvas canvas, int w, int h) {
        double[] fs = freqs();
        float zero = yForDb(0, h);
        for (int i = 0; i < fs.length; i++) {
            FxParameter g = param("g" + i);
            if (g == null) continue;
            float x = xForFreq((float) fs[i], w);
            float y = yForDb(g.getCurrentRaw() / 100f, h);
            grid.setColor(0xFF2E3946);
            canvas.drawLine(x, zero, x, y, grid);
            grid.setColor(0xFF232B36);
            boolean keyFocused = isFocused() && i == focusedBand;
            float radius = (fs.length > 16 ? 3.5f : 6f) * density;
            if (i == active) {
                handle.setColor(0xFF4EA1FF);
            } else if (keyFocused) {
                handle.setColor(keyboardEditMode ? 0xFFFFB347 : 0xFF4EA1FF);
            } else {
                handle.setColor(0xFFC7D0DB);
            }
            if (keyFocused) {
                focusRing.setStrokeWidth(Math.max(2f, 2f * density));
                focusRing.setColor(keyboardEditMode ? 0xFFFFB347 : 0xFF4EA1FF);
                canvas.drawCircle(x, y, radius + 3f * density, focusRing);
            }
            canvas.drawCircle(x, y, radius, handle);
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int w = getWidth();
        int h = getHeight();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                syncFromSlot();
                active = nearestBand(e.getX(), w);
                if (active >= 0) {
                    disallowParentIntercept(true);
                    return true;
                }
                return false;
            }
            case MotionEvent.ACTION_MOVE: {
                if (active < 0) return false;
                FxParameter g = param("g" + active);
                if (g == null) return false;
                int raw = Math.round(dbForY(e.getY(), h) * 100f);
                g.setCurrentRaw(g.clampRaw(raw));
                putExtra("g" + active, g.getCurrentRaw());
                if (!slot.enabled) slot.enabled = true;
                onMutated.run();
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (active < 0) return false;
                disallowParentIntercept(false);
                FxParameter g = param("g" + active);
                if (g != null) putExtra("g" + active, g.getCurrentRaw());
                if (!slot.enabled) slot.enabled = true;
                active = -1;
                onMutated.run();
                invalidate();
                return true;
            }
            default:
                return false;
        }
    }

    private int nearestBand(float x, int w) {
        double[] fs = freqs();
        int best = -1;
        float bestD = Float.MAX_VALUE;
        for (int i = 0; i < fs.length; i++) {
            float d = Math.abs(xForFreq((float) fs[i], w) - x);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    private void updateAccessibilityDescription() {
        syncFromSlot();
        double[] fs = freqs();
        if (fs.length == 0) {
            setContentDescription(getContext().getString(R.string.a11y_graphic_eq));
            return;
        }
        int idx = active >= 0 && active < fs.length
                ? active
                : Math.max(0, Math.min(fs.length - 1, focusedBand));
        focusedBand = idx;
        FxParameter g = param("g" + idx);
        float gainDb = g != null ? g.getCurrentRaw() / 100f : 0f;
        setContentDescription(getContext().getString(
                R.string.a11y_graphic_eq_band,
                idx + 1, fs.length, Math.round(fs[idx]), gainDb));
    }

    private void stepFocusedBandGain(int deltaRaw) {
        syncFromSlot();
        int count = bandCount();
        if (count <= 0) return;
        focusedBand = Math.max(0, Math.min(count - 1, focusedBand));
        FxParameter g = param("g" + focusedBand);
        if (g == null) return;
        g.setCurrentRaw(g.clampRaw(g.getCurrentRaw() + deltaRaw));
        putExtra("g" + focusedBand, g.getCurrentRaw());
        if (!slot.enabled) slot.enabled = true;
        updateAccessibilityDescription();
        if (onMutated != null) onMutated.run();
        invalidate();
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        updateAccessibilityDescription();
        info.setContentDescription(getContentDescription());
        info.setClassName(android.widget.SeekBar.class.getName());
        info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
        info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
        int count = bandCount();
        if (focusedBand > 0) {
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                    R.id.a11y_action_prev_band,
                    getContext().getString(R.string.a11y_action_prev_band)));
        }
        if (focusedBand < count - 1) {
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                    R.id.a11y_action_next_band,
                    getContext().getString(R.string.a11y_action_next_band)));
        }
    }

    @Override
    public boolean performAccessibilityAction(int action, Bundle arguments) {
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
            stepFocusedBandGain(150);
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            return true;
        }
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
            stepFocusedBandGain(-150);
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            return true;
        }
        if (action == R.id.a11y_action_prev_band) {
            if (focusedBand <= 0) return false;
            focusedBand--;
            updateAccessibilityDescription();
            invalidate();
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            announceForAccessibility(getContentDescription());
            return true;
        }
        if (action == R.id.a11y_action_next_band) {
            int count = bandCount();
            if (focusedBand >= count - 1) return false;
            focusedBand++;
            updateAccessibilityDescription();
            invalidate();
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            announceForAccessibility(getContentDescription());
            return true;
        }
        return super.performAccessibilityAction(action, arguments);
    }

    @Override
    protected boolean isKeyboardEditMode() {
        return keyboardEditMode;
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction,
                                  android.graphics.Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        if (!gainFocus) {
            keyboardEditMode = false;
            ViewCompat.setStateDescription(this, getContext().getString(R.string.a11y_graph_mode_nav));
        }
        invalidate();
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        int count = bandCount();
        if (count <= 0) return super.onKeyDown(keyCode, event);
        switch (keyCode) {
            case KeyEvent.KEYCODE_DPAD_CENTER:
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: {
                keyboardEditMode = !keyboardEditMode;
                String modeDesc = getContext().getString(keyboardEditMode
                        ? R.string.a11y_graph_mode_edit : R.string.a11y_graph_mode_nav);
                ViewCompat.setStateDescription(this, modeDesc);
                announceForAccessibility(modeDesc);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                invalidate();
                return true;
            }
            case KeyEvent.KEYCODE_ESCAPE:
                if (keyboardEditMode) {
                    keyboardEditMode = false;
                    String navDesc = getContext().getString(R.string.a11y_graph_mode_nav);
                    ViewCompat.setStateDescription(this, navDesc);
                    announceForAccessibility(navDesc);
                    invalidate();
                    return true;
                }
                return false;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (focusedBand <= 0) return super.onKeyDown(keyCode, event);
                focusedBand--;
                updateAccessibilityDescription();
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                invalidate();
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (focusedBand >= count - 1) return super.onKeyDown(keyCode, event);
                focusedBand++;
                updateAccessibilityDescription();
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                invalidate();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (!keyboardEditMode) return super.onKeyDown(keyCode, event);
                stepFocusedBandGain(150);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (!keyboardEditMode) return super.onKeyDown(keyCode, event);
                stepFocusedBandGain(-150);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            case KeyEvent.KEYCODE_PLUS:
            case KeyEvent.KEYCODE_NUMPAD_ADD:
                stepFocusedBandGain(150);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            case KeyEvent.KEYCODE_MINUS:
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT:
                stepFocusedBandGain(-150);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            default:
                return super.onKeyDown(keyCode, event);
        }
    }
}
