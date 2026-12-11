package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Shader;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.TransitionDrawable;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.TextView;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.lang.reflect.Field;

/**
 * Robolectric regression suite locking in Phase 3 polish fixes:
 * cached DbMeterView shader, ParametricEqView label paint preservation,
 * PressAnim animator-scale guards, TeleValue circular steppers,
 * PaneModalHelper dim constant, and shape-exact oval ripples on icon buttons.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class Phase3PolishTest {

    private Activity createThemedActivity() {
        Activity a = Robolectric.buildActivity(Activity.class).setup().get();
        a.setTheme(R.style.Theme_TakeOne);
        return a;
    }

    private static void assertOvalMaskedRipple(String name, Drawable d) {
        assertNotNull(name + " drawable must be non-null", d);
        assertTrue(name + " must be a RippleDrawable, got " + d.getClass().getSimpleName(),
                d instanceof RippleDrawable);
        RippleDrawable rd = (RippleDrawable) d;
        Drawable mask = rd.findDrawableByLayerId(android.R.id.mask);
        assertNotNull(name + " must define @android:id/mask (no borderless wash)", mask);
        assertTrue(name + " mask must be a GradientDrawable, got " + mask.getClass().getSimpleName(),
                mask instanceof GradientDrawable);
        assertEquals(name + " mask must be OVAL",
                GradientDrawable.OVAL, ((GradientDrawable) mask).getShape());
    }

    @Test
    public void dbMeterView_cachesLinearGradientAcrossFrames_andRebuildsOnResize() throws Exception {
        Context ctx = createThemedActivity();
        DbMeterView meter = new DbMeterView(ctx);
        meter.measure(
                View.MeasureSpec.makeMeasureSpec(24, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(200, View.MeasureSpec.EXACTLY));
        meter.layout(0, 0, 24, 200);
        meter.setLevel(0.8f);

        Bitmap bmp1 = Bitmap.createBitmap(24, 200, Bitmap.Config.ARGB_8888);
        Canvas canvas1 = new Canvas(bmp1);

        Field fillPaintField = DbMeterView.class.getDeclaredField("fillPaint");
        fillPaintField.setAccessible(true);
        Paint fillPaint = (Paint) fillPaintField.get(meter);
        assertNotNull(fillPaint);

        meter.draw(canvas1);
        Shader firstShader = fillPaint.getShader();
        assertNotNull("fillPaint shader must be populated after draw", firstShader);

        meter.draw(canvas1);
        Shader secondShader = fillPaint.getShader();
        assertSame("LinearGradient must be reused across frames at same height",
                firstShader, secondShader);

        // Resize height -> shader must rebuild
        meter.measure(
                View.MeasureSpec.makeMeasureSpec(24, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY));
        meter.layout(0, 0, 24, 320);
        Bitmap bmp2 = Bitmap.createBitmap(24, 320, Bitmap.Config.ARGB_8888);
        meter.draw(new Canvas(bmp2));
        Shader resizedShader = fillPaint.getShader();
        assertNotNull(resizedShader);
        assertNotSame("LinearGradient must rebuild when view height changes",
                firstShader, resizedShader);
    }

    @Test
    public void parametricEqView_onDraw_preservesBaseLabelPaint() {
        Context ctx = createThemedActivity();
        DspChain.EffectSlot slot = new DspChain.EffectSlot(DspChain.EffectType.PARAMETRIC_EQ6, true, 0, true);
        ParametricEqView eqView = new ParametricEqView(ctx, slot, () -> {});
        eqView.measure(
                View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(180, View.MeasureSpec.EXACTLY));
        eqView.layout(0, 0, 300, 180);

        Bitmap bmp = Bitmap.createBitmap(300, 180, Bitmap.Config.ARGB_8888);
        eqView.draw(new Canvas(bmp));

        assertEquals("Base EqCurveView.label color must not be mutated",
                0xFF8A93A0, eqView.label.getColor());
        assertEquals("Base EqCurveView.label alignment must remain LEFT",
                Paint.Align.LEFT, eqView.label.getTextAlign());
    }

    @Test
    public void pressAnim_areAnimatorsEnabled_respectsDurationScaleZero() {
        Context ctx = createThemedActivity();
        float prev = Settings.Global.getFloat(
                ctx.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
        try {
            Settings.Global.putFloat(
                    ctx.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 1f);
            assertTrue("Expected animators enabled at scale=1",
                    PressAnim.areAnimatorsEnabled(ctx));

            Settings.Global.putFloat(
                    ctx.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, 0f);
            assertFalse("Expected animators disabled at scale=0",
                    PressAnim.areAnimatorsEnabled(ctx));

            View v = new View(ctx);
            v.layout(0, 0, 100, 40);
            Drawable from = new ColorDrawable(Color.BLACK);
            Drawable to = new ColorDrawable(Color.WHITE);
            PressAnim.crossfadeBackground(v, from, to, 180);
            assertFalse("crossfadeBackground must not wrap TransitionDrawable at scale=0",
                    v.getBackground() instanceof TransitionDrawable);
            assertSame("crossfadeBackground must snap directly to target drawable at scale=0",
                    to, v.getBackground());

            TextView tv = new TextView(ctx);
            tv.setTextColor(Color.BLACK);
            tv.layout(0, 0, 100, 40);
            PressAnim.animateTextColor(tv, Color.RED, 180L);
            assertEquals("animateTextColor must snap synchronously at scale=0",
                    Color.RED, tv.getCurrentTextColor());
        } finally {
            Settings.Global.putFloat(
                    ctx.getContentResolver(), Settings.Global.ANIMATOR_DURATION_SCALE, prev);
        }
    }

    @Test
    public void teleValue_hasSquare24dpCircularSteppersWithOvalRipple() throws Exception {
        Context ctx = createThemedActivity();
        TeleValue tv = new TeleValue(ctx);
        tv.configure(0, 10, 1, 0, "");

        Field minusF = TeleValue.class.getDeclaredField("minus");
        Field plusF = TeleValue.class.getDeclaredField("plus");
        minusF.setAccessible(true);
        plusF.setAccessible(true);
        TextView minus = (TextView) minusF.get(tv);
        TextView plus = (TextView) plusF.get(tv);
        assertNotNull(minus);
        assertNotNull(plus);

        int expectedPx = Math.round(48f * ctx.getResources().getDisplayMetrics().density);
        assertEquals("minus width must be 48dp", expectedPx, minus.getLayoutParams().width);
        assertEquals("minus height must be 48dp", expectedPx, minus.getLayoutParams().height);
        assertEquals("plus width must be 48dp", expectedPx, plus.getLayoutParams().width);
        assertEquals("plus height must be 48dp", expectedPx, plus.getLayoutParams().height);

        assertOvalMaskedRipple("TeleValue.minus foreground", minus.getForeground());
        assertOvalMaskedRipple("TeleValue.plus foreground", plus.getForeground());
        assertEquals("minus at min value must keep 0.35f disabled alpha",
                0.35f, minus.getAlpha(), 0.01f);
        assertEquals("plus below max value must keep 1.0f alpha",
                1.0f, plus.getAlpha(), 0.01f);
    }

    @Test
    public void paneModalHelper_modalDimAmount_isStandard068() {
        assertEquals(0.68f, PaneModalHelper.MODAL_DIM_AMOUNT, 1e-4f);
    }

    @Test
    public void iconButtons_useOvalMaskedRipple_notBorderlessBackground() {
        Context ctx = createThemedActivity();
        LayoutInflater inflater = LayoutInflater.from(ctx);

        View takeCard = inflater.inflate(R.layout.item_take, new FrameLayout(ctx), false);
        View favIcon = takeCard.findViewById(R.id.favIcon);
        View chevron = takeCard.findViewById(R.id.chevron);
        assertNotNull(favIcon);
        assertNotNull(chevron);
        assertOvalMaskedRipple("item_take.favIcon background", favIcon.getBackground());
        assertOvalMaskedRipple("item_take.chevron background", chevron.getBackground());

        View studio = inflater.inflate(R.layout.fragment_studio, new FrameLayout(ctx), false);
        View backBtn = studio.findViewById(R.id.backBtn);
        assertNotNull(backBtn);
        assertOvalMaskedRipple("fragment_studio.backBtn background", backBtn.getBackground());
        assertTrue("backBtn must be clickable", backBtn.isClickable());
        assertTrue("backBtn must be focusable", backBtn.isFocusable());
    }
}
