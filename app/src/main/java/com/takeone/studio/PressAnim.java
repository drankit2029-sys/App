package com.takeone.studio;

import android.animation.ValueAnimator;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.TransitionDrawable;
import android.os.Build;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;
import android.view.animation.PathInterpolator;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.ColorInt;
import androidx.annotation.DrawableRes;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.core.widget.ImageViewCompat;
import androidx.core.widget.TextViewCompat;

/**
 * Tactile press physics and shared studio motion curves.
 *
 * <p>Touch-down uses a crisp 90ms ease-out scale to {@code 0.96f}; release uses
 * a silky 180ms gentle deceleration back to {@code 1.0f}. Prior animations are
 * always cancelled so rapid taps never stutter or stick, and nothing mutates
 * layout params so it safely coexists with RecyclerView selection scales.
 */
public final class PressAnim {

    /** Material FastOutSlowIn cubic-bezier curve shared across UI transitions. */
    public static final PathInterpolator FAST_OUT_SLOW_IN =
            new PathInterpolator(0.4f, 0f, 0.2f, 1f);
    /** Smooth exponential ease-out curve for panel expansions and release physics. */
    public static final PathInterpolator SMOOTH_OUT =
            new PathInterpolator(0.22f, 1f, 0.36f, 1f);
    /** Crisp press-in ease-out curve. */
    private static final PathInterpolator PRESS_IN =
            new PathInterpolator(0.2f, 0f, 0f, 1f);

    private static final long PRESS_DOWN_MS = 90L;
    private static final long RELEASE_UP_MS = 180L;
    private static final float DEFAULT_PRESSED_SCALE = 0.96f;

    private PressAnim() {}

    /**
     * Returns {@code false} when system animators are disabled (accessibility
     * "Remove animations" or CI {@code animator_duration_scale=0}). Safe on
     * {@code minSdk 24} and Robolectric.
     */
    public static boolean areAnimatorsEnabled(@Nullable Context ctx) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    && !ValueAnimator.areAnimatorsEnabled()) {
                return false;
            }
            if (ctx != null) {
                float scale = Settings.Global.getFloat(
                        ctx.getContentResolver(),
                        Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
                if (scale <= 0f) return false;
            }
        } catch (Exception ignored) {
        }
        return true;
    }

    /** Attaches a shape-exact masked ripple drawable to the view's foreground (minSdk 24+). */
    public static void attachRipple(@Nullable View v, @DrawableRes int rippleRes) {
        if (v == null || rippleRes == 0) return;
        Drawable d = ContextCompat.getDrawable(v.getContext(), rippleRes);
        if (d != null) {
            v.setForeground(d);
        }
    }

    /** Combines tactile scale/alpha press physics with a shape-exact foreground ripple. */
    public static void applyWithRipple(@Nullable View v, @DrawableRes int rippleRes) {
        if (v == null) return;
        attachRipple(v, rippleRes);
        apply(v);
    }

    /** Combines alpha-safe scale press physics with a shape-exact foreground ripple. */
    public static void applySoftWithRipple(@Nullable View v,
                                           float pressedScale,
                                           @DrawableRes int rippleRes) {
        if (v == null) return;
        attachRipple(v, rippleRes);
        applySoft(v, pressedScale);
    }

    /**
     * Crossfades a view's background from {@code from} to {@code to} using a
     * {@link TransitionDrawable}, snapping directly to {@code to} when
     * animators are disabled or the view is not yet laid out.
     */
    public static void crossfadeBackground(@Nullable View v,
                                           @Nullable Drawable from,
                                           @Nullable Drawable to,
                                           int durationMs) {
        if (v == null) return;
        if (to == null) {
            v.setBackground(null);
            return;
        }
        if (!areAnimatorsEnabled(v.getContext()) || !v.isLaidOut()
                || from == null || durationMs <= 0) {
            v.setBackground(to);
            return;
        }
        Drawable startLayer = from;
        if (startLayer instanceof TransitionDrawable) {
            TransitionDrawable prev = (TransitionDrawable) startLayer;
            int count = prev.getNumberOfLayers();
            if (count > 0) {
                startLayer = prev.getDrawable(count - 1);
            }
        }
        if (startLayer == null) {
            v.setBackground(to);
            return;
        }
        Drawable fromCopy = startLayer.getConstantState() != null
                ? startLayer.getConstantState().newDrawable(v.getResources()).mutate()
                : startLayer.mutate();
        Drawable toCopy = to.getConstantState() != null
                ? to.getConstantState().newDrawable(v.getResources()).mutate()
                : to.mutate();
        TransitionDrawable td = new TransitionDrawable(new Drawable[]{fromCopy, toCopy});
        td.setCrossFadeEnabled(true);
        v.setBackground(td);
        td.startTransition(durationMs);
    }

    /**
     * Smoothly animates a {@link TextView}'s text color using an isolated view
     * tag ({@code R.id.tag_color_anim}), snapping when animators are disabled.
     */
    public static void animateTextColor(@Nullable TextView tv,
                                        @ColorInt int toColor,
                                        long durationMs) {
        if (tv == null) return;
        Object prior = tv.getTag(R.id.tag_color_anim);
        if (prior instanceof ValueAnimator) {
            ((ValueAnimator) prior).cancel();
            tv.setTag(R.id.tag_color_anim, null);
        }
        int fromColor = tv.getCurrentTextColor();
        if (!areAnimatorsEnabled(tv.getContext()) || !tv.isLaidOut()
                || fromColor == toColor || durationMs <= 0L) {
            tv.setTextColor(toColor);
            return;
        }
        ValueAnimator anim = ValueAnimator.ofArgb(fromColor, toColor);
        anim.setDuration(durationMs);
        anim.setInterpolator(SMOOTH_OUT);
        anim.addUpdateListener(a -> tv.setTextColor((Integer) a.getAnimatedValue()));
        tv.setTag(R.id.tag_color_anim, anim);
        anim.start();
    }

    /**
     * Smoothly animates a {@link TextView}'s compound drawable tint using an
     * isolated view tag ({@code R.id.tag_tint_anim}), snapping when animators
     * are disabled.
     */
    public static void animateDrawableTint(@Nullable TextView tv,
                                           @ColorInt int fromColor,
                                           @ColorInt int toColor,
                                           long durationMs) {
        if (tv == null) return;
        Object prior = tv.getTag(R.id.tag_tint_anim);
        if (prior instanceof ValueAnimator) {
            ((ValueAnimator) prior).cancel();
            tv.setTag(R.id.tag_tint_anim, null);
        }
        if (!areAnimatorsEnabled(tv.getContext()) || !tv.isLaidOut()
                || fromColor == toColor || durationMs <= 0L) {
            TextViewCompat.setCompoundDrawableTintList(tv, ColorStateList.valueOf(toColor));
            return;
        }
        ValueAnimator anim = ValueAnimator.ofArgb(fromColor, toColor);
        anim.setDuration(durationMs);
        anim.setInterpolator(SMOOTH_OUT);
        anim.addUpdateListener(a -> TextViewCompat.setCompoundDrawableTintList(
                tv, ColorStateList.valueOf((Integer) a.getAnimatedValue())));
        tv.setTag(R.id.tag_tint_anim, anim);
        anim.start();
    }

    /**
     * Smoothly animates an {@link ImageView}'s image tint using an isolated
     * view tag ({@code R.id.tag_tint_anim}), snapping when animators are disabled.
     */
    public static void animateDrawableTint(@Nullable ImageView iv,
                                           @ColorInt int fromColor,
                                           @ColorInt int toColor,
                                           long durationMs) {
        if (iv == null) return;
        Object prior = iv.getTag(R.id.tag_tint_anim);
        if (prior instanceof ValueAnimator) {
            ((ValueAnimator) prior).cancel();
            iv.setTag(R.id.tag_tint_anim, null);
        }
        if (!areAnimatorsEnabled(iv.getContext()) || !iv.isLaidOut()
                || fromColor == toColor || durationMs <= 0L) {
            ImageViewCompat.setImageTintList(iv, ColorStateList.valueOf(toColor));
            return;
        }
        ValueAnimator anim = ValueAnimator.ofArgb(fromColor, toColor);
        anim.setDuration(durationMs);
        anim.setInterpolator(SMOOTH_OUT);
        anim.addUpdateListener(a -> ImageViewCompat.setImageTintList(
                iv, ColorStateList.valueOf((Integer) a.getAnimatedValue())));
        iv.setTag(R.id.tag_tint_anim, anim);
        anim.start();
    }

    @SuppressLint("ClickableViewAccessibility")
    public static void apply(View v) {
        if (v == null) return;
        final boolean[] pressed = {false};
        v.setOnTouchListener((view, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    // A disabled or non-clickable control must not give press feedback.
                    if (!view.isEnabled() || !view.isClickable()) return false;
                    if (!areAnimatorsEnabled(view.getContext())) return false;
                    pressed[0] = true;
                    view.animate().cancel();
                    view.animate()
                            .scaleX(DEFAULT_PRESSED_SCALE)
                            .scaleY(DEFAULT_PRESSED_SCALE)
                            .alpha(0.92f)
                            .translationZ(view.getElevation() > 0f ? -1.5f : 0f)
                            .setDuration(PRESS_DOWN_MS)
                            .setInterpolator(PRESS_IN)
                            .start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!pressed[0]) return false;
                    pressed[0] = false;
                    view.animate().cancel();
                    view.animate()
                            .scaleX(1f).scaleY(1f)
                            .alpha(1f)
                            .translationZ(0f)
                            .setDuration(RELEASE_UP_MS)
                            .setInterpolator(SMOOTH_OUT)
                            .start();
                    break;
                default:
                    break;
            }
            return false; // let click listeners still fire
        });
    }

    public static void applyAll(View... views) {
        if (views == null) return;
        for (View v : views) apply(v);
    }

    /**
     * Gentler variant for elements that already manage their own alpha
     * (icons, chips, tinted controls): scales smoothly with gentle release
     * without touching alpha.
     */
    @SuppressLint("ClickableViewAccessibility")
    public static void applySoft(View v, final float pressedScale) {
        if (v == null) return;
        final boolean[] pressed = {false};
        v.setOnTouchListener((view, ev) -> {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    if (!view.isEnabled() || !view.isClickable()) return false;
                    if (!areAnimatorsEnabled(view.getContext())) return false;
                    pressed[0] = true;
                    view.animate().cancel();
                    view.animate()
                            .scaleX(pressedScale).scaleY(pressedScale)
                            .setDuration(PRESS_DOWN_MS)
                            .setInterpolator(PRESS_IN)
                            .start();
                    break;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    if (!pressed[0]) return false;
                    pressed[0] = false;
                    view.animate().cancel();
                    view.animate()
                            .scaleX(1f).scaleY(1f)
                            .setDuration(RELEASE_UP_MS)
                            .setInterpolator(SMOOTH_OUT)
                            .start();
                    break;
                default:
                    break;
            }
            return false;
        });
    }

    /**
     * Small confirmation pulse for icons — crisp rise and silky settle.
     */
    public static void nudge(View v, float peak) {
        if (v == null || !areAnimatorsEnabled(v.getContext())) return;
        v.animate().cancel();
        v.animate().scaleX(peak).scaleY(peak)
                .setDuration(PRESS_DOWN_MS)
                .setInterpolator(PRESS_IN)
                .withEndAction(() -> v.animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(RELEASE_UP_MS)
                        .setInterpolator(SMOOTH_OUT)
                        .start())
                .start();
    }

    /** One-shot entrance pop used for dialog icons and split transport buttons. */
    public static void pop(View v) {
        if (v == null) return;
        if (!areAnimatorsEnabled(v.getContext())) {
            v.animate().cancel();
            v.setScaleX(1f);
            v.setScaleY(1f);
            v.setAlpha(1f);
            return;
        }
        v.animate().cancel();
        v.setScaleX(0.86f);
        v.setScaleY(0.86f);
        v.setAlpha(0f);
        v.animate()
                .scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(220L)
                .setInterpolator(SMOOTH_OUT)
                .start();
    }

    /**
     * Tactile micro-scale pulse (1.0 -> peak -> 1.0) over {@code totalDurationMs}
     * with a crisp rise and smooth studio deceleration settle.
     */
    public static void pulse(View v, float peak, long totalDurationMs) {
        if (v == null || !areAnimatorsEnabled(v.getContext())) return;
        long clamped = Math.max(100L, totalDurationMs);
        long upMs = Math.max(40L, Math.round(clamped * 0.40f));
        long downMs = Math.max(60L, clamped - upMs);
        v.animate().cancel();
        v.setScaleX(1f);
        v.setScaleY(1f);
        v.animate()
                .scaleX(peak).scaleY(peak)
                .setDuration(upMs)
                .setInterpolator(PRESS_IN)
                .withEndAction(() -> v.animate()
                        .scaleX(1f).scaleY(1f)
                        .setDuration(downMs)
                        .setInterpolator(SMOOTH_OUT)
                        .start())
                .start();
    }

    /**
     * Smooth scale + fade reveal for badges and icons without jarring overshoot.
     */
    public static void reveal(View v, float startScale, float targetAlpha, long durationMs) {
        if (v == null) return;
        v.animate().cancel();
        if (!areAnimatorsEnabled(v.getContext())) {
            v.setScaleX(1f);
            v.setScaleY(1f);
            v.setAlpha(targetAlpha);
            v.setVisibility(View.VISIBLE);
            return;
        }
        v.setScaleX(startScale);
        v.setScaleY(startScale);
        v.setAlpha(0f);
        v.setVisibility(View.VISIBLE);
        v.animate()
                .scaleX(1f).scaleY(1f).alpha(targetAlpha)
                .setDuration(durationMs)
                .setInterpolator(SMOOTH_OUT)
                .start();
    }
}
