package com.takeone.studio;

import android.annotation.SuppressLint;
import android.content.Context;
import android.graphics.Canvas;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import androidx.core.view.ViewCompat;

/**
 * Interactive canvas for the filter-curve EQ: draggable nodes on a log-f axis
 * with piecewise-linear dB interpolation (the same curve the FIR designer
 * uses). Drag moves a node; long-press on empty space inserts one, long-press
 * on a node removes it.
 */
final class FilterCurveEqView extends EqCurveView {

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable longPress = this::onLongPress;
    private static final int MIN_PTS = 2;
    private static final int MAX_PTS = FilterCurveEqProcessor.MAX_NODES;
    private int active = -1;
    private int focusedNode = 0;
    private boolean keyboardEditMode = false;
    private float downX;
    private float downY;
    private boolean longPressFired;

    FilterCurveEqView(Context ctx, DspChain.EffectSlot slot, Runnable onMutated) {
        super(ctx, slot, 24f, onMutated);
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        updateAccessibilityDescription();
    }

    private int nodeCount() {
        return Math.max(2, Math.min(FilterCurveEqProcessor.MAX_NODES,
                extra("npts", 8)));
    }

    private double[][] readNodes() {
        int n = nodeCount();
        double[][] nodes = new double[n][2];
        for (int i = 0; i < n; i++) {
            nodes[i][0] = extra("pf" + i, (int) FilterCurveEqProcessor.defaultFreq(i));
            nodes[i][1] = extra("pg" + i, 0) / 100.0;
        }
        for (int i = 1; i < n; i++) {
            double[] v = nodes[i];
            int j = i - 1;
            while (j >= 0 && nodes[j][0] > v[0]) {
                nodes[j + 1] = nodes[j];
                j--;
            }
            nodes[j + 1] = v;
        }
        return nodes;
    }

    private void writeNodes(double[][] nodes) {
        putExtra("npts", nodes.length);
        for (int i = 0; i < nodes.length; i++) {
            putExtra("pf" + i, (int) Math.round(nodes[i][0]));
            putExtra("pg" + i, (int) Math.round(nodes[i][1] * 100.0));
        }
    }

    @Override
    protected float responseDb(float f) {
        double[][] nodes = readNodes();
        double out = slot.value / 100.0;
        return (float) (out + curveDbAt(nodes, f));
    }

    private static double curveDbAt(double[][] nodes, double f) {
        if (f <= nodes[0][0]) return nodes[0][1];
        int last = nodes.length - 1;
        if (f >= nodes[last][0]) return nodes[last][1];
        for (int i = 0; i < last; i++) {
            double f0 = nodes[i][0], f1 = nodes[i + 1][0];
            if (f >= f0 && f <= f1) {
                double t = (Math.log(f) - Math.log(f0))
                        / Math.max(1e-9, Math.log(f1) - Math.log(f0));
                return nodes[i][1] + t * (nodes[i + 1][1] - nodes[i][1]);
            }
        }
        return nodes[last][1];
    }

    @Override
    protected void onDrawHandles(Canvas canvas, int w, int h) {
        double[][] nodes = readNodes();
        for (int i = 0; i < nodes.length; i++) {
            float x = xForFreq((float) nodes[i][0], w);
            float y = yForDb((float) nodes[i][1], h);
            boolean keyFocused = isFocused() && i == focusedNode;
            if (i == active) {
                handle.setColor(0xFF4EA1FF);
            } else if (keyFocused) {
                handle.setColor(keyboardEditMode ? 0xFFFFB347 : 0xFF4EA1FF);
            } else {
                handle.setColor(0xFFF2F4F7);
            }
            if (keyFocused) {
                focusRing.setStrokeWidth(Math.max(2f, 2f * density));
                focusRing.setColor(keyboardEditMode ? 0xFFFFB347 : 0xFF4EA1FF);
                canvas.drawCircle(x, y, 9 * density, focusRing);
            }
            canvas.drawCircle(x, y, 6 * density, handle);
            canvas.drawCircle(x, y, 2.5f * density, grid);
        }
        if (active >= 0 && active < nodes.length) {
            String txt = Math.round(nodes[active][0]) + " Hz  "
                    + String.format(java.util.Locale.getDefault(), "%+.1f dB",
                    nodes[active][1]);
            canvas.drawText(txt, 8 * density, 12 * density, label);
        } else {
            canvas.drawText(getContext().getString(R.string.fx_filter_curve_hud, nodes.length),
                    8 * density, 12 * density, label);
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    @Override
    public boolean onTouchEvent(MotionEvent e) {
        int w = getWidth();
        int h = getHeight();
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN: {
                downX = e.getX();
                downY = e.getY();
                longPressFired = false;
                active = nearestNode(downX, downY, w, h);
                disallowParentIntercept(true);
                handler.postDelayed(longPress, 480);
                return true;
            }
            case MotionEvent.ACTION_MOVE: {
                if (longPressFired) return true;
                if (Math.hypot(e.getX() - downX, e.getY() - downY) > 12 * density) {
                    handler.removeCallbacks(longPress);
                }
                if (active < 0) return true;
                double[][] nodes = readNodes();
                double lo = active > 0 ? nodes[active - 1][0] + 1 : F_MIN;
                double hi = active < nodes.length - 1
                        ? nodes[active + 1][0] - 1 : F_MAX;
                if (hi < lo) hi = lo;
                double f = Math.max(lo, Math.min(hi, freqForX(e.getX(), w)));
                double g = dbForY(e.getY(), h);
                nodes[active][0] = f;
                nodes[active][1] = g;
                writeNodes(nodes);
                if (!slot.enabled) slot.enabled = true;
                onMutated.run();
                invalidate();
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL: {
                disallowParentIntercept(false);
                handler.removeCallbacks(longPress);
                if (active >= 0 && !longPressFired) {
                    if (!slot.enabled) slot.enabled = true;
                    onMutated.run();
                }
                active = -1;
                invalidate();
                return true;
            }
            default:
                return false;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        handler.removeCallbacks(longPress);
        active = -1;
        longPressFired = false;
        super.onDetachedFromWindow();
    }

    private void onLongPress() {
        int w = getWidth();
        int h = getHeight();
        double[][] nodes = readNodes();
        int hit = nearestNode(downX, downY, w, h);
        if (hit >= 0) {
            if (nodes.length <= 2) return;
            longPressFired = true;
            double[][] out = new double[nodes.length - 1][2];
            for (int i = 0, j = 0; i < nodes.length; i++) {
                if (i != hit) out[j++] = nodes[i];
            }
            writeNodes(out);
            active = -1;
        } else {
            if (nodes.length >= FilterCurveEqProcessor.MAX_NODES) return;
            longPressFired = true;
            double f = freqForX(downX, w);
            double g = dbForY(downY, h);
            int insert = nodes.length;
            for (int i = 0; i < nodes.length; i++) {
                if (nodes[i][0] > f) {
                    insert = i;
                    break;
                }
            }
            double[][] out = new double[nodes.length + 1][2];
            for (int i = 0, j = 0; i < out.length; i++) {
                if (i == insert) {
                    out[i][0] = f;
                    out[i][1] = g;
                } else {
                    out[i] = nodes[j++];
                }
            }
            writeNodes(out);
            active = insert;
        }
        if (!slot.enabled) slot.enabled = true;
        onMutated.run();
        invalidate();
    }

    private int nearestNode(float x, float y, int w, int h) {
        double[][] nodes = readNodes();
        int best = -1;
        float bestD = 34 * density;
        for (int i = 0; i < nodes.length; i++) {
            float nx = xForFreq((float) nodes[i][0], w);
            float ny = yForDb((float) nodes[i][1], h);
            float d = (float) Math.hypot(nx - x, ny - y);
            if (d < bestD) {
                bestD = d;
                best = i;
            }
        }
        return best;
    }

    private void updateAccessibilityDescription() {
        double[][] nodes = readNodes();
        if (nodes.length == 0) {
            setContentDescription(getContext().getString(R.string.a11y_filter_curve_eq));
            return;
        }
        int idx = active >= 0 && active < nodes.length
                ? active
                : Math.max(0, Math.min(nodes.length - 1, focusedNode));
        focusedNode = idx;
        setContentDescription(getContext().getString(
                R.string.a11y_filter_curve_eq_point,
                idx + 1, nodes.length, Math.round(nodes[idx][0]), nodes[idx][1]));
    }

    private void stepFocusedNodeGain(double deltaDb) {
        double[][] nodes = readNodes();
        if (nodes.length == 0) return;
        focusedNode = Math.max(0, Math.min(nodes.length - 1, focusedNode));
        nodes[focusedNode][1] = Math.max(-dbRange, Math.min(dbRange, nodes[focusedNode][1] + deltaDb));
        writeNodes(nodes);
        if (!slot.enabled) slot.enabled = true;
        updateAccessibilityDescription();
        if (onMutated != null) onMutated.run();
        invalidate();
    }

    private boolean stepFocusedNodeFreq(double factor) {
        double[][] nodes = readNodes();
        if (nodes.length == 0) return false;
        focusedNode = Math.max(0, Math.min(nodes.length - 1, focusedNode));
        double lo = focusedNode > 0 ? nodes[focusedNode - 1][0] + 1 : F_MIN;
        double hi = focusedNode < nodes.length - 1
                ? nodes[focusedNode + 1][0] - 1 : F_MAX;
        if (hi < lo) hi = lo;
        double cur = nodes[focusedNode][0];
        double next = Math.max(lo, Math.min(hi, cur * factor));
        if (Math.abs(next - cur) < 0.5) return false;
        nodes[focusedNode][0] = next;
        writeNodes(nodes);
        if (!slot.enabled) slot.enabled = true;
        updateAccessibilityDescription();
        if (onMutated != null) onMutated.run();
        invalidate();
        return true;
    }

    private boolean addPointAtFocused() {
        double[][] nodes = readNodes();
        if (nodes.length >= MAX_PTS) return false;
        double f;
        double g;
        if (nodes.length == 0) {
            f = 1000.0;
            g = 0.0;
        } else {
            int idx = Math.max(0, Math.min(nodes.length - 1, focusedNode));
            double cand = -1.0;
            if (idx < nodes.length - 1 && nodes[idx + 1][0] - nodes[idx][0] > 2.0) {
                cand = Math.sqrt(nodes[idx][0] * nodes[idx + 1][0]);
            } else if (idx > 0 && nodes[idx][0] - nodes[idx - 1][0] > 2.0) {
                cand = Math.sqrt(nodes[idx - 1][0] * nodes[idx][0]);
            }
            if (cand <= 0.0) {
                double bestRatio = 1.0;
                double bestF = Math.sqrt(F_MIN * F_MAX);
                if (nodes[0][0] > F_MIN + 2.0) {
                    double r = nodes[0][0] / F_MIN;
                    if (r > bestRatio) {
                        bestRatio = r;
                        bestF = Math.sqrt(F_MIN * nodes[0][0]);
                    }
                }
                for (int i = 0; i < nodes.length - 1; i++) {
                    if (nodes[i + 1][0] - nodes[i][0] > 2.0) {
                        double r = nodes[i + 1][0] / Math.max(1.0, nodes[i][0]);
                        if (r > bestRatio) {
                            bestRatio = r;
                            bestF = Math.sqrt(nodes[i][0] * nodes[i + 1][0]);
                        }
                    }
                }
                double lastF = nodes[nodes.length - 1][0];
                if (F_MAX > lastF + 2.0) {
                    double r = F_MAX / Math.max(1.0, lastF);
                    if (r > bestRatio) {
                        bestF = Math.sqrt(lastF * F_MAX);
                    }
                }
                cand = bestF;
            }
            f = Math.max(F_MIN, Math.min(F_MAX, cand));
            g = curveDbAt(nodes, f);
        }
        int insert = nodes.length;
        for (int i = 0; i < nodes.length; i++) {
            if (nodes[i][0] > f) {
                insert = i;
                break;
            }
        }
        double[][] out = new double[nodes.length + 1][2];
        for (int i = 0, j = 0; i < out.length; i++) {
            if (i == insert) {
                out[i][0] = f;
                out[i][1] = g;
            } else {
                out[i] = nodes[j++];
            }
        }
        focusedNode = insert;
        writeNodes(out);
        if (!slot.enabled) slot.enabled = true;
        updateAccessibilityDescription();
        if (onMutated != null) onMutated.run();
        invalidate();
        return true;
    }

    private boolean removeFocusedPoint() {
        double[][] nodes = readNodes();
        if (nodes.length <= MIN_PTS) return false;
        int rem = Math.max(0, Math.min(nodes.length - 1, focusedNode));
        double[][] out = new double[nodes.length - 1][2];
        for (int i = 0, j = 0; i < nodes.length; i++) {
            if (i != rem) out[j++] = nodes[i];
        }
        focusedNode = Math.max(0, Math.min(out.length - 1, rem));
        writeNodes(out);
        if (!slot.enabled) slot.enabled = true;
        updateAccessibilityDescription();
        if (onMutated != null) onMutated.run();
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
        double[][] nodes = readNodes();
        if (focusedNode > 0) {
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                    R.id.a11y_action_prev_point,
                    getContext().getString(R.string.a11y_action_prev_point)));
        }
        if (focusedNode < nodes.length - 1) {
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                    R.id.a11y_action_next_point,
                    getContext().getString(R.string.a11y_action_next_point)));
        }
        if (nodes.length > 0 && focusedNode >= 0 && focusedNode < nodes.length) {
            double lo = focusedNode > 0 ? nodes[focusedNode - 1][0] + 1 : F_MIN;
            double hi = focusedNode < nodes.length - 1
                    ? nodes[focusedNode + 1][0] - 1 : F_MAX;
            if (nodes[focusedNode][0] > lo + 0.5) {
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                        R.id.a11y_action_freq_down,
                        getContext().getString(R.string.a11y_action_freq_down)));
            }
            if (nodes[focusedNode][0] < hi - 0.5) {
                info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                        R.id.a11y_action_freq_up,
                        getContext().getString(R.string.a11y_action_freq_up)));
            }
        }
        if (nodes.length < MAX_PTS) {
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                    R.id.a11y_action_add_point,
                    getContext().getString(R.string.a11y_action_add_point)));
        }
        if (nodes.length > MIN_PTS) {
            info.addAction(new AccessibilityNodeInfo.AccessibilityAction(
                    R.id.a11y_action_remove_point,
                    getContext().getString(R.string.a11y_action_remove_point)));
        }
    }

    @Override
    public boolean performAccessibilityAction(int action, Bundle arguments) {
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) {
            stepFocusedNodeGain(1.5);
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            return true;
        }
        if (action == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD) {
            stepFocusedNodeGain(-1.5);
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            return true;
        }
        if (action == R.id.a11y_action_prev_point) {
            if (focusedNode <= 0) return false;
            focusedNode--;
            updateAccessibilityDescription();
            invalidate();
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            announceForAccessibility(getContentDescription());
            return true;
        }
        if (action == R.id.a11y_action_next_point) {
            int count = nodeCount();
            if (focusedNode >= count - 1) return false;
            focusedNode++;
            updateAccessibilityDescription();
            invalidate();
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            announceForAccessibility(getContentDescription());
            return true;
        }
        if (action == R.id.a11y_action_freq_down) {
            if (!stepFocusedNodeFreq(1.0 / 1.15)) return false;
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            announceForAccessibility(getContentDescription());
            return true;
        }
        if (action == R.id.a11y_action_freq_up) {
            if (!stepFocusedNodeFreq(1.15)) return false;
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            announceForAccessibility(getContentDescription());
            return true;
        }
        if (action == R.id.a11y_action_add_point) {
            if (!addPointAtFocused()) return false;
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            announceForAccessibility(getContentDescription());
            return true;
        }
        if (action == R.id.a11y_action_remove_point) {
            if (!removeFocusedPoint()) return false;
            sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
            announceForAccessibility(getContentDescription());
            return true;
        }
        return super.performAccessibilityAction(action, arguments);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        double[][] nodes = readNodes();
        if (nodes.length == 0) return super.onKeyDown(keyCode, event);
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
            case KeyEvent.KEYCODE_INSERT:
                if (addPointAtFocused()) {
                    sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                    announceForAccessibility(getContentDescription());
                    return true;
                }
                return super.onKeyDown(keyCode, event);
            case KeyEvent.KEYCODE_DEL:
            case KeyEvent.KEYCODE_FORWARD_DEL:
                if (removeFocusedPoint()) {
                    sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                    announceForAccessibility(getContentDescription());
                    return true;
                }
                return super.onKeyDown(keyCode, event);
            case KeyEvent.KEYCODE_LEFT_BRACKET:
                stepFocusedNodeFreq(1.0 / 1.15);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                announceForAccessibility(getContentDescription());
                return true;
            case KeyEvent.KEYCODE_RIGHT_BRACKET:
                stepFocusedNodeFreq(1.15);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                announceForAccessibility(getContentDescription());
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
                if (event != null && event.isShiftPressed()) {
                    stepFocusedNodeFreq(1.0 / 1.15);
                    sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                    announceForAccessibility(getContentDescription());
                    return true;
                }
                if (focusedNode <= 0) return super.onKeyDown(keyCode, event);
                focusedNode--;
                updateAccessibilityDescription();
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                invalidate();
                return true;
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                if (event != null && event.isShiftPressed()) {
                    stepFocusedNodeFreq(1.15);
                    sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                    announceForAccessibility(getContentDescription());
                    return true;
                }
                if (focusedNode >= nodes.length - 1) return super.onKeyDown(keyCode, event);
                focusedNode++;
                updateAccessibilityDescription();
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                invalidate();
                return true;
            case KeyEvent.KEYCODE_DPAD_UP:
                if (!keyboardEditMode) return super.onKeyDown(keyCode, event);
                stepFocusedNodeGain(1.5);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (!keyboardEditMode) return super.onKeyDown(keyCode, event);
                stepFocusedNodeGain(-1.5);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            case KeyEvent.KEYCODE_PLUS:
            case KeyEvent.KEYCODE_NUMPAD_ADD:
                stepFocusedNodeGain(1.5);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            case KeyEvent.KEYCODE_MINUS:
            case KeyEvent.KEYCODE_NUMPAD_SUBTRACT:
                stepFocusedNodeGain(-1.5);
                sendAccessibilityEvent(AccessibilityEvent.TYPE_VIEW_SELECTED);
                return true;
            default:
                return super.onKeyDown(keyCode, event);
        }
    }
}
