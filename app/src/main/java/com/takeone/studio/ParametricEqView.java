package com.takeone.studio;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Bundle;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.core.view.ViewCompat;

/**
 * Interactive canvas for the 6-band parametric EQ. All six bands have a
 * draggable handle: bands 2-5 move in both frequency and gain, while the
 * low-cut (band 1) and high-cut (band 6) handles move horizontally to set
 * their corner frequency. The graph therefore always exposes six band
 * handles, not only the four bell/shelf bands.
 */
final class ParametricEqView extends EqCurveView {

    private static final String[] FREQ_IDS = {
            "b1f", "b2f", "b3f", "b4f", "b5f", "b6f"};
    /** Null for bands 1 and 6, which are cuts without a gain parameter. */
    private static final String[] GAIN_IDS = {
            null, "b2g", "b3g", "b4g", "b5g", null};

    private final ParametricEq6BandProcessor scratch;
    private final Paint cutLabel = new Paint(Paint.ANTI_ALIAS_FLAG);
    private int active = -1;
    private int focusedBand = 0;
    private boolean keyboardEditMode = false;

    ParametricEqView(Context ctx, DspChain.EffectSlot slot, Runnable onMutated) {
        super(ctx, slot, 18f, onMutated);
        cutLabel.setColor(0xFF0B0D10);
        cutLabel.setTextAlign(Paint.Align.CENTER);
        cutLabel.setTextSize(9 * density);
        AudioProcessor p = FxRackChain.createProcessor("eq6");
        scratch = (ParametricEq6BandProcessor) p;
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
        float zero = yForDb(0, h);
        for (int i = 0; i < FREQ_IDS.length; i++) {
            FxParameter fq = param(FREQ_IDS[i]);
            if (fq == null) continue;
            float x = xForFreq(fq.getCurrentRaw(), w);
            boolean cut = GAIN_IDS[i] == null;
            float y = zero;
            if (!cut) {
                FxParameter gn = param(GAIN_IDS[i]);
                if (gn == null) continue;
                y = yForDb(gn.getCurrentRaw() / 100f, h);
            }
            boolean keyFocused = isFocused() && i == focusedBand;
            if (i == active) {
                handle.setColor(0xFF4EA1FF);
            } else if (keyFocused) {
                handle.setColor(keyboardEditMode ? 0xFFFFB347 : 0xFF4EA1FF);
            } else if (cut) {
                handle.setColor(0xFFFFB020);
            } else {
                handle.setColor(0xFFF2F4F7);
            }
            float radius = cut ? 8 * density : 7 * density;
            if (keyFocused) {
                focusRing.setStrokeWidth(Math.max(2f, 2f * density));
                focusRing.setColor(keyboardEditMode ? 0xFFFFB347 : 0xFF4EA1FF);
                canvas.drawCircle(x, y, radius + 3 * density, focusRing);
            }
            canvas.drawCircle(x, y, radius, handle);
            canvas.drawCircle(x, y, 3 * density, grid);
            if (cut) {
                String num = i == 0 ? "1" : "6";
                canvas.drawText(num, x, y + 3 * density, cutLabel);
            }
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
                active = nearestHandle(e.getX(), e.getY(), w, h);
                if (active >= 0) {
                    disallowParentIntercept(true);
                    return true;
                }
                return false;
            }
            case MotionEvent.ACTION_MOVE: {
                if (active < 0) return false;
                FxParameter fq = param(FREQ_IDS[active]);
                if (fq == null) return false;
                int freq = Math.round(freqForX(e.getX(), w));
                fq.setCurrentRaw(fq.clampRaw(freq));
                putExtra(FREQ_IDS[active], fq.getCurrentRaw());
                String gainId = GAIN_IDS[active];
                if (gainId != null) {
                    FxParameter gn = param(gainId);
                    if (gn != null) {
                        int gain = Math.round(dbForY(e.getY(), h) * 100f);
                        gn.setCurrentRaw(gn.clampRaw(gain));
                        putExtra(gainId, gn.getCurrentRaw());
                    }
                }
                if (!slot.enabled) slot.enabled = true;
                onMutated.run();
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                if (active < 0) return false;
                disallowParentIntercept(false);
                commitActive(active);
                active = -1;
                invalidate();
                return true;
            }
            default:
                return false;
        }
    }

    private int nearestHandle(float x, float y, int w, int h) {
        int best = -1;
        float bestD = 30 * density;
        float zero = yForDb(0, h);
        for (int i = 0; i < FREQ_IDS.length; i++) {
            FxParameter fq = param(FREQ_IDS[i]);
            if (fq == null) continue;
            float hx = xForFreq(fq.getCurrentRaw(), w);
            float hy = zero;
            String gainId = GAIN_IDS[i];
            if (gainId != null) {
                FxParameter gn = param(gainId);
                if (gn == null) continue;
                hy = yForDb(gn.getCurrentRaw() / 100f, h);
            }
            float d = (float) Math.hypot(hx - x, hy - y);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    private void commitActive(int idx) {
        if (idx >= 0 && idx < FREQ_IDS.length) {
            FxParameter fq = param(FREQ_IDS[idx]);
            if (fq != null) {
                putExtra(FREQ_IDS[idx], fq.getCurrentRaw());
            }
            String gainId = GAIN_IDS[idx];
            if (gainId != null) {
                FxParameter gn = param(gainId);
                if (gn != null) putExtra(gainId, gn.getCurrentRaw());
            }
        }
        if (!slot.enabled) slot.enabled = true;
        onMutated.run();
    }

    /** Number of draggable band handles exposed by the canvas (six). */
    static int bandCount() {
        return FREQ_IDS.length;
    }

    private void updateAccessibilityDescription() {
        syncFromSlot();
        int idx = active >= 0 && active < FREQ_IDS.length
                ? active
                : Math.max(0, Math.min(FREQ_IDS.length - 1, focusedBand));
        focusedBand = idx;
        FxParameter fq = param(FREQ_IDS[idx]);
        int hz = fq != null ? fq.getCurrentRaw() : 0;
        String gainId = GAIN_IDS[idx];
        if (gainId != null) {
            FxParameter gn = param(gainId);
            float gainDb = gn != null ? gn.getCurrentRaw() / 100f : 0f;
            setContentDescription(getContext().getString(
                    R.string.a11y_parametric_eq_band,
                    idx + 1, FREQ_IDS.length, hz, gainDb));
        } else {
            String kind = getContext().getString(
                    idx == 0 ? R.string.a11y_eq_low_cut : R.string.a11y_eq_high_cut);
            setContentDescription(getContext().getString(
                    R.string.a11y_parametric_eq_cut_band,
                    idx + 1, FREQ_IDS.length, kind, hz));
        }
    }

    private void stepFocusedBand(int direction) {
        syncFromSlot();
        focusedBand = Math.max(0, Math.min(FREQ_IDS.length - 1, focusedBand));
        String gainId = GAIN_IDS[focusedBand];
        if (gainId != null) {
            FxParameter gn = param(gainId);
            if (gn != null) {
                gn.setCurrentRaw(gn.clampRaw(gn.getCurrentRaw() + direction * 150));
            }
        } else {
            FxParameter fq = param(FREQ_IDS[focusedBand]);
            if (fq != null) {
                int cur = fq.getCurrentRaw();
                int stepHz = Math.max(10, Math.round(cur * 0.10f));
                fq.setCurrentRaw(fq.clampRaw(cur + direction * stepHz));
            }
        }
        commitActive(focusedBand);
        updateAccessibilityDescription();
        invalidate();
    }

    private boolean stepFocusedBandFreq(double factor) {
        syncFromSlot();
        focusedBand = Math.max(0, Math.min(FREQ_IDS.length - 1, focusedBand));
        if (GAIN_IDS[focusedBand] == null) return false;
        FxParameter fq = param(FREQ_IDS[focusedBand]);
        if (fq == null) return false;
        int cur = fq.getCurrentRaw();
        int next = fq.clampRaw((int) Math.round(cur * factor));
        if (next == cur) {
            int delta = factor >= 1.0 ? 1 : -1;
            next = fq.clampRaw(cur + delta);
        }
        if (next == cur) return false;
        fq.setCurrentRaw(next);
        commitActive(focusedBand);
        updateAccessibilityDescription();
        invalidate();
        return true;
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
    public void onInitializeAccessibilityNodeInfo(AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        updateAccessibilityDescription();
        info.setContentDescription(getContentDescription());
        info.setClassName(android.widget.SeekBar.class.getName());
        info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD);
        info.addAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
        if (focusedBand > 0) {
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                    R.id.a11y_action_prev_band,
                    getContext().getString(R.string.a11y_action_prev_band)));
        }
        if (focusedBand < FREQ_IDS.length - 1) {
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                    R.id.a11y_action_next_band,
                    getContext().getString(R.string.a11y_action_next_band)));
        }
        if (focusedBand >= 0 && focusedBand < GAIN_IDS.length && GAIN_IDS[focusedBand] != null) {
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                    R.id.a11y_action_freq_down,
                    getContext().getString(R.string.a11y_action_freq_down)));
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                    R.id.a11y_action_freq_up,
                    getContext().getString(R.string.a11y_action_freq_up)));
        }
    }

    @Override
    public boolean performAccessibilityAction(int action, Bundle arguments) {
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
            stepFocusedBand(1);
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            return true;
        }
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
            stepFocusedBand(-1);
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
            if (focusedBand >= FREQ_IDS.length - 1) return false;
            focusedBand++;
            updateAccessibilityDescription();
            invalidate();
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            announceForAccessibility(getContentDescription());
            return true;
        }
        if (action == R.id.a11y_action_freq_down) {
            if (!stepFocusedBandFreq(1.0 / 1.15)) return false;
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            announceForAccessibility(getContentDescription());
            return true;
        }
        if (action == R.id.a11y_action_freq_up) {
            if (!stepFocusedBandFreq(1.15)) return false;
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            announceForAccessibility(getContentDescription());
            return true;
        }
        return super.performAccessibilityAction(action, arguments);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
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
            case KeyEvent.KEYCODE_LEFT_BRACKET:
                if (focusedBand >= 0 && focusedBand < GAIN_IDS.length
                        && GAIN_IDS[focusedBand] != null) {
                    if (stepFocusedBandFreq(1.0 / 1.15)) {
                        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                        announceForAccessibility(getContentDescription());
                    }
                    return true;
                }
                return super.onKeyDown(keyCode, event);
            case KeyEvent.KEYCODE_RIGHT_BRACKET:
                if (focusedBand >= 0 && focusedBand < GAIN_IDS.length
                        && GAIN_IDS[focusedBand] != null) {
                    if (stepFocusedBandFreq(1.15)) {
                        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                        announceForAccessibility(getContentDescription());
                    }
                    return true;
                }
                return super.onKeyDown(keyCode, event);
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (event != null && event.isShiftPressed()
                        && focusedBand >= 0 && focusedBand < GAIN_IDS.length
                        && GAIN_IDS[focusedBand] != null) {
                    if (stepFocusedBandFreq(1.0 / 1.15)) {
                        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                        announceForAccessibility(getContentDescription());
                    }
                    return true;
                }
                if (focusedBand <= 0) return super.onKeyDown(keyCode, event);
                focusedBand--;
                updateAccessibilityDescription();
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                invalidate();
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (event != null && event.isShiftPressed()
                        && focusedBand >= 0 && focusedBand < GAIN_IDS.length
                        && GAIN_IDS[focusedBand] != null) {
                    if (stepFocusedBandFreq(1.15)) {
                        sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                        announceForAccessibility(getContentDescription());
                    }
                    return true;
                }
                if (focusedBand >= FREQ_IDS.length - 1) return super.onKeyDown(keyCode, event);
                focusedBand++;
                updateAccessibilityDescription();
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                invalidate();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (!keyboardEditMode) return super.onKeyDown(keyCode, event);
                stepFocusedBand(1);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (!keyboardEditMode) return super.onKeyDown(keyCode, event);
                stepFocusedBand(-1);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            case KeyEvent.KEYCODE_PLUS:
            case KeyEvent.KEYCODE_NUMPAD_ADD:
                stepFocusedBand(1);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            case KeyEvent.KEYCODE_MINUS:
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT:
                stepFocusedBand(-1);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            default:
                return super.onKeyDown(keyCode, event);
        }
    }
}
