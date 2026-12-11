package com.takeone.studio;

import android.content.Context;

import androidx.annotation.StringRes;

/**
 * Coarse grouping for the FX rack, mirroring the eight effect-catalog
 * categories in the pro-audio roadmap (EQ/Filters, Dynamics, Restoration,
 * Spatial, Time, Creative, Timeline tools, Analyzers).
 */
public enum FxCategory {
    EQUALIZER("EQ & Filters", R.string.fx_cat_eq_filters),
    DYNAMICS("Dynamics & Mastering", R.string.fx_cat_dynamics),
    RESTORATION("Noise Removal & Restoration", R.string.fx_cat_restoration),
    SPATIAL("Delay, Reverb & Spatial", R.string.fx_cat_spatial),
    TIME("Pitch, Speed & Time", R.string.fx_cat_pitch_time),
    CREATIVE("Distortion, Modulation & Creative", R.string.fx_cat_creative),
    TOOLS("Fades & Timeline Tools", R.string.fx_cat_tools),
    ANALYZER("Generators & Analyzers", R.string.fx_cat_analyzers);

    public final String label;
    @StringRes
    public final int labelRes;

    FxCategory(String label, @StringRes int labelRes) {
        this.label = label;
        this.labelRes = labelRes;
    }

    /** Localized category label for UI surfaces; falls back to {@link #label} when {@code ctx} is null. */
    public String label(Context ctx) {
        return ctx != null ? ctx.getString(labelRes) : label;
    }
}
