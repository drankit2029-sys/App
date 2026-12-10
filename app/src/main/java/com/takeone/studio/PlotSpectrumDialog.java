package com.takeone.studio;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Locale;

/**
 * Stage 7 spectrum analyser: computes a Welch periodogram over a region and
 * reports the dominant peak frequency together with the nearest musical
 * note.
 *
 * <p>The analysis is pure maths so it can be unit tested without Android;
 * {@link #show(Activity, Result)} presents the result as a smooth,
 * Studio-pane-centered modal dialog.
 */
final class PlotSpectrumDialog {

    private PlotSpectrumDialog() {}

    /** Result of a spectrum analysis. */
    static final class Result {
        /** Average power per bin (length fftSize / 2 + 1). */
        final float[] power;
        final int fftSize;
        final int sampleRate;
        /** Frequency of the strongest bin in Hz. */
        final float peakHz;
        /** The strongest bin's magnitude in dBFS. */
        final float peakDb;
        /** Nearest equal-tempered note name, e.g. "A4". */
        final String peakNote;
        /** True when the peak bin is close enough to the note to name it. */
        final boolean noteIsClose;

        Result(float[] power, int fftSize, int sampleRate, float peakHz,
               float peakDb, String peakNote, boolean noteIsClose) {
            this.power = power;
            this.fftSize = fftSize;
            this.sampleRate = sampleRate;
            this.peakHz = peakHz;
            this.peakDb = peakDb;
            this.peakNote = peakNote;
            this.noteIsClose = noteIsClose;
        }
    }

    /** Analyses the given interleaved region. */
    static Result analyze(float[] buf, int frames, int channels, int sampleRate,
                          int fftSize) {
        int n = Math.max(64, Integer.highestOneBit(Math.max(64, fftSize)));
        float[] power = StftProcessor.welchSpectrum(buf, frames, channels, n, 1f);
        int peakBin = 0;
        float peak = 0f;
        for (int b = 1; b < power.length; b++) {
            if (power[b] > peak) {
                peak = power[b];
                peakBin = b;
            }
        }
        float hz = peakBin * (float) sampleRate / n;
        float db = Dsp.linToDb((float) Math.sqrt(Math.max(0.0, peak)));
        String[] noteInfo = nearestNote(hz);
        return new Result(power, n, sampleRate, hz, db, noteInfo[0],
                Boolean.parseBoolean(noteInfo[1]));
    }

    /**
     * Returns the nearest equal-tempered note name and whether the input is
     * within 25 cents of it.
     */
    static String[] nearestNote(float hz) {
        if (hz <= 0f) return new String[]{"—", "false"};
        // MIDI note number: A4 (440 Hz) is note 69.
        double midi = 12.0 * (Math.log(hz / 440.0) / Math.log(2.0)) + 69.0;
        int rounded = (int) Math.round(midi);
        double cents = (midi - rounded) * 100.0;
        int index = ((rounded % 12) + 12) % 12;
        int octave = rounded / 12 - 1;
        String name = NOTE_NAMES[index] + octave;
        boolean close = Math.abs(cents) <= 25.0;
        return new String[]{name, String.valueOf(close)};
    }

    /** Equal-tempered note names, index 0 = C. */
    private static final String[] NOTE_NAMES = {"C", "C#", "D", "D#", "E", "F",
            "F#", "G", "G#", "A", "A#", "B"};

    /** Human-readable summary used by the studio dialog. */
    static String summarize(Result r) {
        return String.format(Locale.US,
                "Peak: %.1f Hz (%s) • %.1f dBFS • FFT %d @ %d Hz",
                r.peakHz, r.peakNote, r.peakDb, r.fftSize, r.sampleRate);
    }

    /** Localized human-readable summary used by the studio dialog. */
    static String summarize(@NonNull Context ctx, @NonNull Result r) {
        return ctx.getString(R.string.spectrum_summary,
                r.peakHz, r.peakNote, r.peakDb, r.fftSize, r.sampleRate);
    }

    /**
     * Shows the spectrum analysis result in a Studio-pane-centered modal with
     * smooth scale+fade window animations.
     */
    @NonNull
    static Dialog show(@NonNull Activity activity, @NonNull Result result) {
        return showSummary(activity,
                activity.getString(R.string.spectrum_peak_frequency),
                summarize(activity, result));
    }

    /**
     * Shows a Studio-owned spectrum/analysis summary modal centered over
     * {@code R.id.studioContainer} in two-pane mode.
     */
    @NonNull
    static Dialog showSummary(@NonNull Context ctx,
                              @NonNull String title,
                              @Nullable String message) {
        final float density = ctx.getResources().getDisplayMetrics().density;
        final Dialog dialog = new Dialog(ctx, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout root = new LinearLayout(ctx);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundResource(R.drawable.bg_modal);
        int pad = Math.round(18 * density);
        root.setPadding(pad, pad, pad, Math.round(14 * density));

        TextView heading = new TextView(ctx);
        heading.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        heading.setGravity(Gravity.CENTER);
        heading.setText(title);
        heading.setTextSize(17f);
        heading.setTextColor(0xFFF2F4F7);
        heading.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        root.addView(heading);

        ScrollView scroll = new ScrollView(ctx);
        scroll.setVerticalFadingEdgeEnabled(false);
        scroll.setClipToPadding(false);

        TextView body = new TextView(ctx);
        body.setText(message != null ? message : "");
        body.setTextSize(13f);
        body.setTextColor(0xFFC7CDD6);
        body.setLineSpacing(0f, 1.35f);
        body.setPadding(Math.round(4 * density),
                Math.round(8 * density),
                Math.round(4 * density),
                Math.round(14 * density));
        scroll.addView(body);

        FrameLayout scrollWrap = new FrameLayout(ctx);
        scrollWrap.addView(scroll, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        int fadePx = Math.round(16 * density);
        View topFade = new View(ctx);
        topFade.setBackgroundResource(R.drawable.bg_modal_fade_top);
        topFade.setClickable(false);
        topFade.setFocusable(false);
        topFade.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        topFade.setAlpha(0f);
        FrameLayout.LayoutParams topLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, fadePx);
        topLp.gravity = Gravity.TOP;
        scrollWrap.addView(topFade, topLp);

        View bottomFade = new View(ctx);
        bottomFade.setBackgroundResource(R.drawable.bg_modal_fade_bottom);
        bottomFade.setClickable(false);
        bottomFade.setFocusable(false);
        bottomFade.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        bottomFade.setAlpha(0f);
        FrameLayout.LayoutParams botLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, fadePx);
        botLp.gravity = Gravity.BOTTOM;
        scrollWrap.addView(bottomFade, botLp);

        final Runnable updateFades = () -> {
            topFade.setAlpha(scroll.canScrollVertically(-1) ? 1f : 0f);
            bottomFade.setAlpha(scroll.canScrollVertically(1) ? 1f : 0f);
        };
        scroll.setOnScrollChangeListener((v, sx, sy, osx, osy) -> updateFades.run());
        scroll.post(updateFades);

        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                1f);
        scrollLp.topMargin = Math.round(8 * density);
        root.addView(scrollWrap, scrollLp);

        TextView close = new TextView(ctx);
        close.setText(ctx.getString(R.string.close));
        close.setTextSize(13f);
        close.setTextColor(0xFFF2F4F7);
        close.setTypeface(android.graphics.Typeface.create(
                "sans-serif-medium", android.graphics.Typeface.NORMAL));
        close.setGravity(Gravity.CENTER);
        close.setBackgroundResource(R.drawable.bg_btn_ghost);
        close.setPadding(Math.round(18 * density), Math.round(8 * density),
                Math.round(18 * density), Math.round(8 * density));
        close.setMinHeight(Math.round(48 * density));
        OptionsSheet.applyButtonRole(close);
        PressAnim.apply(close);
        close.setOnClickListener(v -> dialog.dismiss());
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        closeLp.topMargin = Math.round(14 * density);
        closeLp.gravity = Gravity.END;
        root.addView(close, closeLp);

        dialog.setContentView(root);
        OptionsSheet.styleAsWideCentered(dialog);
        Window w = dialog.getWindow();
        if (w != null) {
            w.setWindowAnimations(R.style.ModalAnim);
        }
        Activity activity = PaneModalHelper.resolveActivity(ctx);
        PaneModalHelper.centerOverPane(dialog, activity, R.id.studioContainer, true);
        dialog.show();
        return dialog;
    }
}
