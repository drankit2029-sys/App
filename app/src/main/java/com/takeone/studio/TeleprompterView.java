package com.takeone.studio;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

/**
 * Teleprompter surface.
 *
 * <p>Renders the script itself rather than an EditText so it can wrap strictly
 * to what actually fits, centre every line, and fade the copy out linearly
 * towards the top and bottom so the performer's eye is pulled to the opaque
 * centre line.
 *
 * <p>The script is split once into <b>segments</b> — one segment per display
 * line. Rendering then draws only the {@link #visibleLineCount()} segments that
 * fall inside the viewport, padded with empty segments at both ends, so the
 * last line of the script still reaches the centre line and never scrolls off
 * past the end.
 */
public class TeleprompterView extends View {

    /** Line height as a fraction of the rendered text size. */
    private static final float LINE_HEIGHT_EM = 1.5f;

    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint maskPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint focusRingPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final android.graphics.Xfermode dstInXfermode =
            new PorterDuffXfermode(PorterDuff.Mode.DST_IN);
    private String[] windowScratch;
    private Shader maskShader;
    private float maskFadeStart = -1f;
    private float maskOpaqueTop = -1f;
    private float maskOpaqueBottom = -1f;
    private int maskH = -1;
    private static final int[] MASK_COLORS =
            {0x00000000, 0x00000000, 0x55000000, 0xFF000000, 0xFF000000, 0x00000000};
    private static final String[] EMPTY_WINDOW = new String[0];

    /** One entry per display line. Never null; blank lines are "". */
    private final List<String> segments = new ArrayList<>();

    private String script = "";
    private float textSizePx = 44f;
    private int wordsPerLine = TeleMath.MIN_WORDS_PER_LINE;
    private int textColor = 0xFFF2F4F7;
    private boolean mirror;

    private float fadePx = 0f;

    /**
     * Downward shift of the reading centre, in pixels. The control chrome
     * overlays the top of the panel, so the brightest line must sit at the
     * middle of the *visible* area — not the middle of the view.
     */
    private float centerShiftPx = 0f;
    private float topInsetPx = 0f;

    private float scrollOffset = 0f;
    private float maxScroll = 0f;

    /** Cache key for the wrap, so scrolling never re-wraps the script. */
    private int wrapWidth = -1;
    private int wrapHeight = -1;
    private float wrapSizePx = -1f;
    private int wrapWpl = -1;

    public TeleprompterView(Context context) {
        super(context);
        init();
    }

    public TeleprompterView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setSubpixelText(true);
        textPaint.setLinearText(true);
        focusRingPaint.setStyle(Paint.Style.STROKE);
        focusRingPaint.setColor(0xFF4EA1FF);
        setWillNotDraw(false);
        // Without this the view never receives touch events for dragging.
        setClickable(true);
        setFocusable(true);
        setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_YES);
        setContentDescription(getContext().getString(R.string.a11y_teleprompter_script));
    }

    @Override
    public void onInitializeAccessibilityNodeInfo(
            android.view.accessibility.AccessibilityNodeInfo info) {
        super.onInitializeAccessibilityNodeInfo(info);
        info.setClassName("android.widget.ScrollView");
        float max = maxScroll();
        info.setScrollable(max > 0f);
        if (scrollOffset < max) {
            info.addAction(android.view.accessibility.AccessibilityNodeInfo
                    .ACTION_SCROLL_FORWARD);
        }
        if (scrollOffset > 0f) {
            info.addAction(android.view.accessibility.AccessibilityNodeInfo
                    .ACTION_SCROLL_BACKWARD);
        }
        StringBuilder sb = new StringBuilder(script == null ? "" : script);
        if (sb.length() > 2000) {
            sb.setLength(2000);
            sb.append("\u2026");
        }
        info.setContentDescription(getContext().getString(
                R.string.a11y_teleprompter_script_content, sb.toString()));
    }

    @Override
    public boolean performAccessibilityAction(int action, android.os.Bundle arguments) {
        if (action == android.view.accessibility.AccessibilityNodeInfo
                .ACTION_SCROLL_FORWARD) {
            float before = scrollOffset;
            scrollBy(Math.max(100f, getHeight() * 0.75f));
            return scrollOffset != before;
        }
        if (action == android.view.accessibility.AccessibilityNodeInfo
                .ACTION_SCROLL_BACKWARD) {
            float before = scrollOffset;
            scrollBy(-Math.max(100f, getHeight() * 0.75f));
            return scrollOffset != before;
        }
        return super.performAccessibilityAction(action, arguments);
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (maxScroll() > 0f) {
            float before = scrollOffset;
            switch (keyCode) {
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    scrollBy(Math.max(lineHeight() * 2f, getHeight() * 0.25f));
                    if (scrollOffset != before) return true;
                    break;
                case KeyEvent.KEYCODE_PAGE_DOWN:
                    scrollBy(Math.max(100f, getHeight() * 0.75f));
                    if (scrollOffset != before) return true;
                    break;
                case KeyEvent.KEYCODE_DPAD_UP:
                    scrollBy(-Math.max(lineHeight() * 2f, getHeight() * 0.25f));
                    if (scrollOffset != before) return true;
                    break;
                case KeyEvent.KEYCODE_PAGE_UP:
                    scrollBy(-Math.max(100f, getHeight() * 0.75f));
                    if (scrollOffset != before) return true;
                    break;
                default:
                    break;
            }
        }
        return super.onKeyDown(keyCode, event);
    }

    public void setTextColor(int color) {
        textColor = color;
        invalidate();
    }

    public void setMirror(boolean m) {
        mirror = m;
        invalidate();
    }

    public void setScript(String text) {
        script = text == null ? "" : text;
        // A new script always starts at the top; preserving an old fractional
        // line across unrelated content would show an arbitrary position.
        scrollOffset = 0f;
        wrapWidth = -1; // force a re-split
        rewrap();
        invalidate();
    }

    public String getScript() {
        return script;
    }

    public void setTextSizePx(float px) {
        // A 240 sp ceiling keeps pathological programmatic callers from
        // forcing the wrap loop into one word per line at absurd sizes.
        px = Math.min(px, 240f * getResources().getDisplayMetrics().density);
        if (px > 0f && Math.abs(px - textSizePx) > 0.5f) {
            float linePosition = linePosition();
            textSizePx = px;
            rewrap();
            restoreLinePosition(linePosition);
            invalidate();
        }
    }

    public float getTextSizePx() {
        return textSizePx;
    }

    /** Size actually being drawn. Kept while live scrubbing commits go through
     * {@link #setTextSizePx(float)} on every move. */
    public float renderedTextSizePx() {
        return textSizePx;
    }

    /**
     * Shifts the reading centre down so the focused line lands in the middle
     * of the visible area when chrome overlays the top of the panel.
     */
    public void setCenterShiftPx(float px) {
        float clamped = Math.max(0f, px);
        if (Math.abs(clamped - centerShiftPx) > 0.5f) {
            centerShiftPx = clamped;
            invalidate();
        }
    }

    /**
     * Sets the top inset (in pixels) occupied by the overlaid teleprompter chrome
     * so script lines are clipped and faded smoothly strictly below the chrome's
     * bottom border without ever being hard-chopped behind it.
     */
    public void setTopInsetPx(float px) {
        float clamped = Math.max(0f, px);
        if (Math.abs(clamped - topInsetPx) > 0.5f) {
            topInsetPx = clamped;
            invalidate();
        }
    }

    public void setWordsPerLine(int wpl) {
        int w = Math.max(TeleMath.MIN_WORDS_PER_LINE, wpl);
        if (w != wordsPerLine) {
            float linePosition = linePosition();
            wordsPerLine = w;
            rewrap();
            restoreLinePosition(linePosition);
            invalidate();
        }
    }

    public int getWordsPerLine() {
        return wordsPerLine;
    }

    /**
     * Words actually shown on a wrapped line. The requested count is clamped
     * to the measured width during {@link #rewrap()}, so callers must use this
     * value—not the requested value—when converting reading speed into pixels.
     */
    public int effectiveWordsPerLine() {
        int width = getWidth();
        if (width <= 0) {
            return Math.max(TeleMath.MIN_WORDS_PER_LINE,
                    Math.min(TeleMath.MAX_WORDS_PER_LINE, wordsPerLine));
        }
        float pad = getPaddingLeft() + getPaddingRight();
        return TeleMath.wordsPerLine(Math.round(Math.max(1f, width - pad)),
                textSizePx, wordsPerLine);
    }

    public float lineHeight() {
        return renderedTextSizePx() * LINE_HEIGHT_EM;
    }

    /** Current scroll position measured in lines, independent of text size. */
    public float linePosition() {
        float lh = lineHeight();
        return lh > 0f ? scrollOffset / lh : 0f;
    }

    public void restoreLinePosition(float linePosition) {
        setScrollOffset(linePosition * lineHeight());
    }

    /** How many display lines fit in the viewport right now. */
    public int visibleLineCount() {
        int h = getHeight();
        if (h <= 0) return 0;
        return (int) Math.ceil(h / lineHeight());
    }

    /** Number of segments the script was split into. */
    public int segmentCount() {
        return segments.size();
    }

    public String segmentAt(int i) {
        return (i < 0 || i >= segments.size()) ? "" : segments.get(i);
    }

    public float contentHeight() {
        return Math.max(0, segments.size()) * lineHeight();
    }

    public float maxScroll() {
        return maxScroll;
    }

    public float scrollOffset() {
        return scrollOffset;
    }

    public void setScrollOffset(float px) {
        float clamped = Math.max(0f, Math.min(maxScroll, px));
        if (Math.abs(clamped - scrollOffset) > 0.0005f) {
            scrollOffset = clamped;
            invalidate();
        }
    }

    public void scrollBy(float dy) {
        setScrollOffset(scrollOffset + dy);
    }

    public void rewind() {
        setScrollOffset(0f);
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        float preservedLine = (oldw > 0 && oldh > 0 && scrollOffset > 0f)
                ? linePosition() : -1f;
        super.onSizeChanged(w, h, oldw, oldh);
        fadePx = h * 0.44f;
        // Height feeds the scroll bounds, so the cached split is only reusable
        // when the height is unchanged too.
        rewrap();
        if (preservedLine > 0f) {
            restoreLinePosition(preservedLine);
        }
    }

    private static final String SPLIT_REGEX =
            "[\\s\\u00A0\\u1680\\u2000-\\u200A\\u202F\\u205F\\u3000\\uFEFF]+";

    private String[] splitWords(String trimmed, float avail) {
        String[] raw = trimmed.split(SPLIT_REGEX);
        java.util.List<String> pieces = new ArrayList<>();
        for (String w : raw) {
            if (w.isEmpty()) continue;
            if (textPaint.measureText(w) <= avail) {
                pieces.add(w);
                continue;
            }
            // Overlong unbreakable token (URL, path, compound): cut at the
            // widest character boundary that fits the panel width.
            int start = 0;
            while (start < w.length()) {
                int end = start + 1;
                while (end <= w.length()
                        && textPaint.measureText(w.substring(start, end)) <= avail) {
                    end++;
                }
                int fit = Math.max(start + 1, end - 1);
                pieces.add(w.substring(start, fit));
                start = fit;
            }
        }
        return pieces.toArray(new String[0]);
    }

    /**
     * Splits the script into display-line segments.
     *
     * <p>Widths are measured with {@link Paint#measureText} rather than
     * estimated from a character count. That matters: an estimate makes the
     * same words wrap differently between layout passes, which is what makes
     * the prompter look like it is flickering when you scroll.
     */
    private void rewrap() {
        int width = getWidth();
        if (width <= 0 || script.trim().isEmpty()) {
            if (segments.size() != 0 || !script.trim().isEmpty()) {
                segments.clear();
            }
            wrapWidth = width;
            wrapHeight = getHeight();
            wrapSizePx = textSizePx;
            wrapWpl = wordsPerLine;
            recomputeMaxScroll();
            return;
        }
        // Nothing changed — keep the existing split so scrolling is stable.
        // The bounds are still recomputed below because they depend on height,
        // which is not part of the split itself.
        if (width == wrapWidth && getHeight() == wrapHeight
                && textSizePx == wrapSizePx && wordsPerLine == wrapWpl
                && !segments.isEmpty()) {
            recomputeMaxScroll();
            return;
        }

        textPaint.setTextSize(textSizePx);
        float padL = getPaddingLeft();
        float padR = getPaddingRight();
        float avail = Math.max(1f, width - padL - padR);

        int wpl = TeleMath.wordsPerLine(Math.round(avail), textSizePx,
                wordsPerLine);

        segments.clear();
        String space = " ";
        float spaceW = textPaint.measureText(space);
        for (String paragraph : script.split("\\n", -1)) {
            String trimmed = paragraph.trim();
            if (trimmed.isEmpty()) {
                segments.add("");
                continue;
            }
            String[] words = splitWords(trimmed, avail);
            int i = 0;
            while (i < words.length) {
                StringBuilder line = new StringBuilder(words[i]);
                float lineW = textPaint.measureText(words[i]);
                int take = 1;
                while (i + take < words.length && take < wpl) {
                    float nextW = lineW + spaceW
                            + textPaint.measureText(words[i + take]);
                    if (nextW > avail) break;
                    line.append(space).append(words[i + take]);
                    lineW = nextW;
                    take++;
                }
                segments.add(line.toString());
                i += take;
            }
        }

        wrapWidth = width;
        wrapHeight = getHeight();
        wrapSizePx = textSizePx;
        wrapWpl = wordsPerLine;
        recomputeMaxScroll();
    }

    /**
     * Scroll bounds. The last segment must be able to reach the centre line,
     * otherwise the tail of the script scrolls past the bottom and the panel
     * goes blank.
     *
     * <p>First baseline is {@code h/2 - scrollOffset} and segment k sits at
     * {@code h/2 - scrollOffset + k*lh}. Requiring the final segment
     * (k = n-1) to land on the centre line gives
     * {@code scrollOffset = (n-1)*lh - centreOffset}.
     */
    private void recomputeMaxScroll() {
        int h = getHeight();
        if (h <= 0 || segments.isEmpty()) {
            maxScroll = 0f;
            return;
        }
        float lh = lineHeight();
        float centreOffset = lh * 0.36f;
        float total = contentHeight();
        maxScroll = Math.max(0f, total - lh - centreOffset);
        if (scrollOffset > maxScroll) scrollOffset = maxScroll;
    }

    /**
     * Baseline for the beginning of the visible window.
     *
     * <p>The absolute baseline of segment {@code absoluteIndex} is always
     * {@code centreY - scrollOffset + absoluteIndex * lineHeight}. When
     * only the visible window is drawn, its first segment is therefore not at
     * the nominal first baseline: the window start must retain
     * {@code firstSegment * lineHeight}. Omitting that term is what used to
     * make every line snap upward by one full line each time scrolling crossed
     * a line boundary.
     */
    static float windowStartBaseline(float centreY, float scrollOffset,
                                     int firstSegment, float lineHeight) {
        return centreY - scrollOffset + firstSegment * lineHeight;
    }

    /**
     * First segment to draw for a scroll position: one line above the top
     * edge, so the uppermost line slides smoothly out of the panel instead
     * of popping out of existence while still well inside it.
     */
    static int drawStartForScroll(float centreY, float scrollOffset,
                                  float lineHeight) {
        return (int) Math.floor((scrollOffset - centreY) / lineHeight) - 1;
    }

    /**
     * How many segments to draw starting at {@code drawFrom} (whose baseline
     * is {@code drawBaseline}) so the window reaches past the bottom edge
     * with one line of margin.
     */
    static int drawCountForScroll(float drawBaseline, float lineHeight,
                                  int viewHeight) {
        int n = (int) Math.ceil(
                (viewHeight + lineHeight - drawBaseline) / lineHeight) + 1;
        return Math.max(0, n);
    }

    /**
     * Returns exactly {@code visibleLines} segments starting at
     * {@code firstSegment}, substituting {@code ""} for any index outside the
     * script.
     */
    /** Static form used by tests and layout helpers (fresh array). */
    static String[] windowForScroll(List<String> segments, int visibleLines,
                                    int firstSegment) {
        if (visibleLines <= 0) return new String[0];
        String[] out = new String[visibleLines];
        for (int i = 0; i < visibleLines; i++) {
            int idx = firstSegment + i;
            // Empty segments at both ends instead of crashing.
            out[i] = (idx < 0 || idx >= segments.size()) ? "" : segments.get(idx);
        }
        return out;
    }

    /** Allocation-free form for the VSYNC path; prefix of the buffer is the window. */
    private String[] cachedWindowForScroll(List<String> segments,
                                           int visibleLines,
                                           int firstSegment) {
        if (visibleLines <= 0) return EMPTY_WINDOW;
        if (windowScratch == null || windowScratch.length < visibleLines) {
            windowScratch = new String[Math.max(visibleLines, 8)];
        }
        for (int i = 0; i < visibleLines; i++) {
            int idx = firstSegment + i;
            windowScratch[i] = (idx < 0 || idx >= segments.size()) ? "" : segments.get(idx);
        }
        return windowScratch;
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        float lh = lineHeight();
        int count = visibleLineCount();

        // Reading centre: the middle of the visible area, pushed down when
        // chrome overlays the top of the panel.
        float centreY = h / 2f + centerShiftPx;
        int drawFrom;
        float drawBaseline;
        int drawCount;
        if (segments.isEmpty()) {
            drawFocusRing(canvas, w, h);
            return;
        }
        if (totalLinesFits(count)) {
            drawFrom = 0;
            drawBaseline = centreY - (segments.size() - 1) * lh / 2f
                    + lh * 0.36f;
            drawCount = segments.size();
        } else {
            // The window starts at the top edge — not one line above the
            // reading centre. Starting at the scroll position only drew a
            // single line above the centre, so every line vanished abruptly
            // a couple of lines above the middle instead of travelling up
            // to the top of the panel.
            drawFrom = drawStartForScroll(centreY, scrollOffset, lh);
            drawBaseline = windowStartBaseline(centreY, scrollOffset,
                    drawFrom, lh);
            drawCount = drawCountForScroll(drawBaseline, lh, h);
        }
        String[] window = cachedWindowForScroll(segments, drawCount, drawFrom);

        float topInset = Math.max(0f, Math.min(h * 0.80f, topInsetPx));
        int save = canvas.save();
        if (topInset > 0.5f) {
            canvas.clipRect(0f, topInset, w, h);
        }
        if (mirror) {
            canvas.translate(w, 0);
            canvas.scale(-1f, 1f);
        }
        int layer = canvas.saveLayer(0, topInset, w, h, null);

        textPaint.setColor(textColor);
        textPaint.setTextSize(renderedTextSizePx());
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setShader(null);
        textPaint.setXfermode(null);

        float centreX = w / 2f;
        float baseline = drawBaseline;
        float baselineAlphaFloor = 0.30f;
        for (int i = 0; i < drawCount; i++) {
            String line = window[i];
            // Fade is symmetric about the reading centre, not the view
            // centre, so the brightest line is always the middle one.
            float a = TeleMath.fadeAlpha(baseline - centerShiftPx, h, fadePx);
            if (!line.isEmpty() && a > 0.01f) {
                textPaint.setAlpha(Math.round(255f
                        * Math.max(baselineAlphaFloor, a)));
                canvas.drawText(line, centreX, baseline, textPaint);
            }
            baseline += lh;
        }
        textPaint.setAlpha(255);

        maskPaint.setXfermode(dstInXfermode);
        // Opaque band follows the reading centre within the visible region
        // [topInset, h], reserving smooth top (>= 24dp) and bottom (>= 28dp)
        // fade zones so lines never hard-chop behind teleChrome or the bottom border.
        float dens = getResources().getDisplayMetrics().density;
        float visibleH = Math.max(1f, h - topInset);
        // Reserve a zero-alpha buffer below topInset so top-line ascenders dissolve
        // completely before the clip edge, then ease smoothly into full opacity.
        float topZeroPx = topInset > 0.5f ? Math.min(visibleH * 0.08f, 6f * dens) : 0f;
        float fadeStart = Math.max(0f, Math.min(0.82f, (topInset + topZeroPx) / h));
        float topFadePx = Math.min(visibleH * 0.32f, Math.max(30f * dens, visibleH * 0.20f));
        float bottomFadePx = Math.min(visibleH * 0.30f, Math.max(28f * dens, visibleH * 0.18f));
        float opaqueTop = Math.max(fadeStart + (topFadePx / h),
                Math.min(0.86f, (centreY - visibleH * 0.22f) / h));
        float opaqueBottom = Math.min(1f - (bottomFadePx / h),
                (centreY + visibleH * 0.25f) / h);
        if (opaqueBottom < opaqueTop + 0.04f) {
            float mid = Math.max(fadeStart + 0.04f, Math.min(0.92f, (fadeStart + 1f) * 0.5f));
            opaqueTop = Math.max(fadeStart + 0.02f, mid - 0.04f);
            opaqueBottom = Math.min(0.96f, mid + 0.04f);
        }
        float topEaseMid = fadeStart + (opaqueTop - fadeStart) * 0.55f;
        if (maskShader == null || maskH != h
                || Math.abs(fadeStart - maskFadeStart) > 1e-4f
                || Math.abs(opaqueTop - maskOpaqueTop) > 1e-4f
                || Math.abs(opaqueBottom - maskOpaqueBottom) > 1e-4f) {
            maskShader = new LinearGradient(0, 0, 0, h, MASK_COLORS,
                    new float[]{0f, fadeStart, topEaseMid, opaqueTop, opaqueBottom, 1f},
                    Shader.TileMode.CLAMP);
            maskH = h;
            maskFadeStart = fadeStart;
            maskOpaqueTop = opaqueTop;
            maskOpaqueBottom = opaqueBottom;
        }
        maskPaint.setShader(maskShader);
        canvas.drawRect(0, topInset, w, h, maskPaint);
        maskPaint.setShader(null);
        maskPaint.setXfermode(null);
        canvas.restoreToCount(layer);
        canvas.restoreToCount(save);
        drawFocusRing(canvas, w, h);
    }

    @Override
    protected void onFocusChanged(boolean gainFocus, int direction,
                                  android.graphics.Rect previouslyFocusedRect) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect);
        invalidate();
    }

    private void drawFocusRing(Canvas canvas, int w, int h) {
        if (!isFocused()) return;
        float stroke = Math.max(2f, 2f * getResources().getDisplayMetrics().density);
        focusRingPaint.setStrokeWidth(stroke);
        focusRingPaint.setColor(0xFF4EA1FF);
        float inset = stroke * 0.5f;
        canvas.drawRect(inset, inset, w - inset, h - inset, focusRingPaint);
    }

    /**
     * True when every wrapped segment fits the viewport.
     */
    private boolean totalLinesFits(int visibleCount) {
        return segments.size() <= visibleCount && scrollOffset <= 0.01f;
    }

    // ---- dragging the script by hand ----

    private float downX;
    private float downY;
    private float lastTouchY;
    private int activePointer = -1;
    private boolean dragging;

    /** True only while the user's finger is actively dragging the script. */
    public boolean isDragging() {
        return dragging;
    }

    @Override
    protected void onDetachedFromWindow() {
        dragging = false;
        activePointer = -1;
        super.onDetachedFromWindow();
    }

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (maxScroll() <= 0f) {
            // Nothing to scroll: let taps through, but do not claim drags.
            return super.onTouchEvent(event);
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                activePointer = event.getPointerId(0);
                downX = event.getX();
                downY = event.getY();
                lastTouchY = event.getY();
                dragging = false;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(true);
                }
                return true;
            case MotionEvent.ACTION_MOVE: {
                int idx = event.findPointerIndex(activePointer);
                if (idx < 0) return true;
                float y = event.getY(idx);
                float dy = y - lastTouchY;
                // A4-11: the horizontal term used event.getX() - event.getX(0),
                // which is always 0, so any horizontal swipe with a little
                // vertical movement started a scroll. Compare against the
                // recorded downX instead.
                if (!dragging && Math.abs(y - downY) > touchSlopPx()
                        && Math.abs(y - downY)
                        > Math.abs(event.getX(idx) - downX)) {
                    dragging = true;
                    // Re-anchor so the first frames of travel do not jump by
                    // the slop that was just crossed.
                    lastTouchY = y;
                }
                if (dragging) {
                    // Drag down moves the text down, i.e. back through the script.
                    scrollBy(-dy);
                    lastTouchY = y;
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                activePointer = -1;
                if (!dragging) performClick();
                dragging = false;
                if (getParent() != null) {
                    getParent().requestDisallowInterceptTouchEvent(false);
                }
                return true;
            default:
                return true;
        }
    }

    private float touchSlopPx() {
        return getResources().getDisplayMetrics().density * 8f;
    }

    @Override
    public boolean performClick() {
        return super.performClick();
    }

    private String[] windowOf(int count, int from) {
        return windowForScroll(segments, count, from);
    }
}
