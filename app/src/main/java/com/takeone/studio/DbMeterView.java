package com.takeone.studio;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;

/**
 * Slim vertical dBFS meter (-60..0&nbsp;dB) with dual pre-/post-fader ticks and
 * colorblind-safe hatched top-cap clipping indicator.
 *
 * <p>Designed to live as a thin rail beside the timer: a rounded capsule
 * track with a soft glow at the fill head, a single continuous colour ramp
 * rather than hard colour bands, a solid post-fader peak-hold tick, an
 * optional hollow pre-fader tick when digital input gain trim is non-zero,
 * and a hatched top-cap clip indicator at {@code >= -0.5 dBFS}.
 */
public class DbMeterView extends View {

    private static final float FLOOR_DB = -60f;
    /** -0.5 dBFS linear amplitude threshold (10^(-0.5/20) ≈ 0.944). */
    public static final float CLIP_THRESHOLD = 0.944f;
    private static final int[] FILL_COLORS = {0xFFFF453A, 0xFFFF9F0A, 0xFF34C759};
    private static final float[] FILL_STOPS = {0f, 0.30f, 0.62f};

    private final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint peakPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint preFaderTickPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint clipCapPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint clipHatchPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF rect = new RectF();

    private float level;        // 0..1 smoothed post-fader
    private float peak;         // 0..1 peak-hold post-fader
    private float preFaderPeak; // 0..1 peak-hold pre-fader
    private boolean showPreFaderTick;
    private boolean clipping;
    private float radius;
    private LinearGradient fillShader;
    private int shaderHeight = -1;

    public DbMeterView(Context context) {
        super(context);
        init();
    }

    public DbMeterView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    private void init() {
        trackPaint.setColor(0xFF171B21);
        glowPaint.setColor(0x66FFFFFF);
        glowPaint.setAlpha(70);
        peakPaint.setColor(0xFFF2F4F7);
        peakPaint.setStrokeCap(Paint.Cap.ROUND);

        float density = getResources().getDisplayMetrics().density;
        preFaderTickPaint.setColor(0xCC98A2B3);
        preFaderTickPaint.setStyle(Paint.Style.STROKE);
        preFaderTickPaint.setStrokeWidth(Math.max(1.5f, 1.0f * density));

        clipCapPaint.setColor(0xFFC8231A);
        clipHatchPaint.setColor(0xFFF4F6FA);
        clipHatchPaint.setStrokeWidth(Math.max(1.4f, 1.0f * density));
        clipHatchPaint.setStrokeCap(Paint.Cap.ROUND);
    }

    private void ensureFillShader(int h) {
        if (h > 0 && (fillShader == null || shaderHeight != h)) {
            shaderHeight = h;
            fillShader = new LinearGradient(0, 0, 0, h,
                    FILL_COLORS, FILL_STOPS, Shader.TileMode.CLAMP);
            fillPaint.setShader(fillShader);
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        ensureFillShader(h);
    }

    /** Push one 0..1 peak sample; call at the studio tick cadence. */
    public void setLevel(float v) {
        setLevels(v, v, false);
    }

    /**
     * Push post-fader and pre-fader 0..1 peak samples. When {@code gainNonZero}
     * is {@code true}, renders a distinct hollow pre-fader tick alongside the
     * solid post-fader bar so users can distinguish hardware ADC clipping from
     * digital gain overload.
     */
    public void setLevels(float postFader, float preFader, boolean gainNonZero) {
        float v = Math.max(0f, Math.min(1f, postFader));
        float pre = Math.max(0f, Math.min(1f, preFader));
        showPreFaderTick = gainNonZero;
        clipping = v >= CLIP_THRESHOLD;
        if (v <= 0.0001f && level <= 0.0001f && peak <= 0.0001f && preFaderPeak <= 0.0001f) {
            level = 0f;
            peak = 0f;
            preFaderPeak = 0f;
            return;
        }
        // Fast attack so transients are not hidden, slow release so the bar
        // does not flicker between words.
        level = v > level ? v : level + (v - level) * 0.22f;
        if (level <= 0.0001f) level = 0f;
        peak = Math.max(v, peak - 0.010f);
        if (peak <= 0.0001f) peak = 0f;
        if (gainNonZero) {
            preFaderPeak = Math.max(pre, preFaderPeak - 0.010f);
            if (preFaderPeak <= 0.0001f) preFaderPeak = 0f;
        } else {
            preFaderPeak = 0f;
        }
        invalidate();
    }

    /** Returns {@code true} if the current or held post-fader peak is at or above -0.5 dBFS. */
    public boolean isClipping() {
        return clipping || peak >= CLIP_THRESHOLD;
    }

    public void reset() {
        level = 0f;
        peak = 0f;
        preFaderPeak = 0f;
        showPreFaderTick = false;
        clipping = false;
        invalidate();
    }

    private static float toDb(float v) {
        if (v <= 0.0001f) return FLOOR_DB;
        return Math.max(FLOOR_DB, 20f * (float) Math.log10(v));
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        radius = Math.min(w / 2f, 6f);
        float top = 0f;
        float bottom = h;

        rect.set(0, top, w, bottom);
        canvas.drawRoundRect(rect, radius, radius, trackPaint);

        float db = toDb(level);
        float frac = (db - FLOOR_DB) / (0f - FLOOR_DB);
        float fillTop = bottom - frac * (bottom - top);
        if (fillTop < bottom - 0.5f) {
            // One smooth ramp across the full height: red at the top, amber
            // through the mids, green near the floor.
            ensureFillShader(h);
            rect.set(0, fillTop, w, bottom);
            canvas.drawRoundRect(rect, radius, radius, fillPaint);

            // Soft cap highlight at the fill head.
            float capH = Math.min(10f, Math.max(3f, h * 0.02f));
            rect.set(0, fillTop, w, Math.min(bottom, fillTop + capH));
            canvas.drawRoundRect(rect, radius, radius, glowPaint);
        }

        // Solid post-fader peak-hold tick
        if (peak > 0.0001f) {
            float pdb = toDb(peak);
            float pfrac = (pdb - FLOOR_DB) / (0f - FLOOR_DB);
            float py = bottom - pfrac * (bottom - top);
            if (py > top && py < bottom) {
                peakPaint.setStrokeWidth(Math.max(1.5f, w * 0.16f));
                canvas.drawLine(w * 0.22f, py, w * 0.78f, py, peakPaint);
            }
        }

        // Hollow/muted pre-fader peak tick when digital gain trim is non-zero
        if (showPreFaderTick && preFaderPeak > 0.0001f) {
            float preDb = toDb(preFaderPeak);
            float preFrac = (preDb - FLOOR_DB) / (0f - FLOOR_DB);
            float preY = bottom - preFrac * (bottom - top);
            if (preY > top + 2f && preY < bottom - 2f) {
                float notchH = Math.max(3f, w * 0.35f);
                rect.set(1f, preY - notchH / 2f, w - 1f, preY + notchH / 2f);
                canvas.drawRoundRect(rect, 1.5f, 1.5f, preFaderTickPaint);
            }
        }

        // Colorblind-safe hatched top-cap clip indicator (>= -0.5 dBFS)
        if (clipping || peak >= CLIP_THRESHOLD) {
            float clipCapH = Math.min(14f, Math.max(8f, h * 0.08f));
            rect.set(0f, top, w, top + clipCapH);
            canvas.drawRoundRect(rect, radius, radius, clipCapPaint);
            float step = Math.max(3f, clipCapH / 3f);
            for (float y = top + 2f; y < top + clipCapH - 1f; y += step) {
                canvas.drawLine(1.5f, y + 2f, w - 1.5f, Math.max(top + 1f, y - 1f), clipHatchPaint);
            }
        }
    }
}