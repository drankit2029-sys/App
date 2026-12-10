package com.takeone.studio;

import android.content.Context;

import java.text.DecimalFormatSymbols;
import java.util.Locale;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Strongly typed, serializable parameter descriptor for an
 * {@link AudioProcessor}. A processor declares the parameters it exposes and
 * the FX inspector renders one control per parameter, so multi-knob effects
 * need no bespoke UI.
 *
 * &lt;p&gt;Values are stored as integer &quot;raw&quot; counts so that stepping, clamping and
 * persistence are exact; {@link #getFloat()} rescales by
 * {@link #scaleDivisor} (e.g. raw 350 with divisor 100 is 3.50). Display
 * formatting is scale-aware (dB suffix, enum labels) and can be overridden
 * with a {@link ValueFormatter}.
 */
public final class FxParameter {

    public enum Type { FLOAT, INT, BOOLEAN, ENUM, ACTION, CURVE_NODES }

    public enum Scale { LINEAR, LOGARITHMIC, DECIBEL, PIECEWISE_FREQ }

    /** Optional display override; when set, {@link #formatDisplay()} uses it. */
    public interface ValueFormatter {
        String format(FxParameter p, int rawValue);
    }

    public final String id;
    public final String name;
    public final String unit;
    public final Type type;
    public final Scale scale;
    public final int minRaw;
    public final int maxRaw;
    public final int stepRaw;
    public final int defaultRaw;
    public final int scaleDivisor;
    public final String[] enumLabels;

    private volatile int currentRaw;
    private volatile ValueFormatter formatter;

    private FxParameter(String id, String name, String unit, Type type,
                        Scale scale, int minRaw, int maxRaw, int stepRaw,
                        int defaultRaw, int scaleDivisor, String[] enumLabels) {
        this.id = id;
        this.name = name;
        this.unit = unit == null ? "" : unit;
        this.type = type;
        this.scale = scale;
        this.minRaw = minRaw;
        this.maxRaw = maxRaw;
        this.stepRaw = Math.max(1, stepRaw);
        this.scaleDivisor = Math.max(1, scaleDivisor);
        this.enumLabels = enumLabels;
        this.defaultRaw = Math.max(minRaw, Math.min(maxRaw, defaultRaw));
        this.currentRaw = clampRaw(defaultRaw);
    }

    /** Integer parameter in {@code unit} (e.g. " Hz", "%"). */
    public static FxParameter intParam(String id, String name, String unit,
                                       int min, int max, int step, int def) {
        return new FxParameter(id, name, unit, Type.INT, Scale.LINEAR,
                min, max, step, def, 1, null);
    }
    /** Fractional parameter stored scaled by 100 (two decimal places). */
    public static FxParameter floatParam(String id, String name, String unit,
                                         float min, float max, float def) {
        return new FxParameter(id, name, unit, Type.FLOAT, Scale.LINEAR,
                Math.round(min * 100f), Math.round(max * 100f), 1,
                Math.round(def * 100f), 100, null);
    }

    /** Fractional Q/slope parameter (no unit suffix). */
    public static FxParameter qParam(String id, String name,
                                     float min, float max, float def) {
        return floatParam(id, name, "", min, max, def);
    }

    /** Decibel parameter (displays a " dB" suffix). */
    public static FxParameter dbParam(String id, String name,
                                      float minDb, float maxDb, float defDb) {
        FxParameter p = new FxParameter(id, name, " dB", Type.FLOAT,
                Scale.DECIBEL, Math.round(minDb * 100f), Math.round(maxDb * 100f),
                1, Math.round(defDb * 100f), 100, null);
        return p;
    }

    public static FxParameter boolParam(String id, String name, boolean def) {
        return new FxParameter(id, name, "", Type.BOOLEAN, Scale.LINEAR,
                0, 1, 1, def ? 1 : 0, 1, null);
    }

    public static FxParameter enumParam(String id, String name,
                                        String[] labels, int defIndex) {
        return new FxParameter(id, name, "", Type.ENUM, Scale.LINEAR,
                0, Math.max(0, labels.length - 1), 1, defIndex, 1, labels);
    }

    /** One-shot command parameter (renders as a button, holds no value). */
    public static FxParameter actionParam(String id, String name) {
        return new FxParameter(id, name, "", Type.ACTION, Scale.LINEAR,
                0, 0, 1, 0, 1, null);
    }

    public int getCurrentRaw() {
        return currentRaw;
    }

    /**
     * The step a control should use when the user drags or taps the value.
     *
     * <p>Fixed-point parameters are stored in raw counts ({@code scaleDivisor}
     * counts per display unit), so their storage granularity is far finer than
     * anything the user can read on the label. Dragging with the storage
     * granularity makes a one-decimal control (a Q of 25.0, a 0.1 dB
     * threshold) crawl: the value changes but the label barely moves, and
     * crossing the range takes hundreds of swipes.
     *
     * <p>The interaction step is therefore derived from the *displayed*
     * precision: one tenth of a display unit for fractional and decibel
     * parameters, one count for integer ones. That matches what the label
     * can actually show, so every drag tick produces a visible change.
     */
    public int interactionStepRaw() {
        int span = Math.max(0, maxRaw - minRaw);
        if (type == Type.INT) {
            return Math.max(1, Math.min(span, stepRaw));
        }
        if (scaleDivisor <= 1) {
            return Math.max(1, Math.min(span, stepRaw));
        }
        if (scale == Scale.DECIBEL && span >= 24 * scaleDivisor) {
            int halfDb = Math.max(1, scaleDivisor / 2);
            int step = Math.max(stepRaw, halfDb);
            return Math.max(1, Math.min(span, step));
        }
        // One tenth of a display unit, in raw counts.
        int tenth = Math.max(1, scaleDivisor / 10);
        int step = Math.max(1, Math.max(stepRaw, tenth));
        // The step must never be coarser than the range itself, or a narrow
        // control could not reach its own bounds.
        return Math.max(1, Math.min(span, step));
    }

    public void setCurrentRaw(int raw) {
        this.currentRaw = clampRaw(raw);
    }

    public void resetToDefault() {
        this.currentRaw = clampRaw(defaultRaw);
    }

    public int clampRaw(int raw) {
        int v = Math.max(minRaw, Math.min(maxRaw, raw));
        if (type == Type.ENUM || type == Type.BOOLEAN || type == Type.ACTION) {
            return v;
        }
        if (stepRaw > 1 && v < maxRaw) {
            int steps = Math.round((v - minRaw) / (float) stepRaw);
            v = minRaw + steps * stepRaw;
            v = Math.max(minRaw, Math.min(maxRaw, v));
        }
        return v;
    }

    public float getFloat() {
        return currentRaw / (float) scaleDivisor;
    }

    public void setFloat(float v) {
        this.currentRaw = clampRaw(Math.round(v * scaleDivisor));
    }

    public boolean getBoolean() {
        return currentRaw != 0;
    }

    public void setBoolean(boolean b) {
        this.currentRaw = b ? 1 : 0;
    }

    public int getEnumIndex() {
        return currentRaw;
    }

    public void setEnumIndex(int idx) {
        this.currentRaw = clampRaw(idx);
    }

    public String getEnumLabel() {
        return getEnumLabel(currentRaw);
    }

    public String getEnumLabel(int rawIndex) {
        if (enumLabels == null || rawIndex < 0
                || rawIndex >= enumLabels.length) {
            return "";
        }
        return enumLabels[rawIndex];
    }

    public void setValueFormatter(ValueFormatter f) {
        this.formatter = f;
    }

    /** Human readable value for the current raw setting. */
    public String formatDisplay() {
        return formatRaw(currentRaw);
    }

    /** Localized human readable value for the current raw setting. */
    public String formatDisplay(Context ctx) {
        return formatRaw(ctx, currentRaw);
    }

    /**
     * Stateless display formatter for an arbitrary {@code rawValue}. Safe to
     * call on shared prototype descriptors without mutating {@link #currentRaw}.
     */
    public String formatRaw(int rawValue) {
        return formatRaw(null, rawValue);
    }

    /**
     * Localized stateless display formatter for an arbitrary {@code rawValue}.
     * Uses localized On/Off strings and {@link Locale#getDefault()} when a
     * {@link Context} is supplied, preserving {@link Locale#US} formatting for
     * pure-Java unit tests when {@code ctx} is null.
     */
    public String formatRaw(Context ctx, int rawValue) {
        int raw = clampRaw(rawValue);
        if (formatter != null) {
            return formatter.format(this, raw);
        }
        if (type == Type.BOOLEAN) {
            if (ctx != null) {
                return ctx.getString(raw != 0 ? R.string.fx_value_on : R.string.fx_value_off);
            }
            return raw != 0 ? "On" : "Off";
        }
        if (type == Type.ENUM) {
            return getEnumLabel(raw);
        }
        if (type == Type.ACTION) {
            return name;
        }
        if (scaleDivisor <= 1) {
            return unit.isEmpty() ? String.valueOf(raw)
                    : raw + unit;
        }
        Locale loc = ctx != null ? Locale.getDefault() : Locale.US;
        double d = raw / (double) scaleDivisor;
        String num;
        if (scale == Scale.DECIBEL) {
            if (scaleDivisor >= 100 && (Math.abs(raw) % 10) != 0) {
                num = String.format(loc, "%+.2f", d);
            } else {
                num = String.format(loc, "%+.1f", d);
            }
        } else if (Math.abs(d) >= 10 || raw % scaleDivisor == 0) {
            char decSep = DecimalFormatSymbols.getInstance(loc).getDecimalSeparator();
            num = trimTrailingZeros(String.format(loc, "%.1f", d), decSep);
        } else {
            char decSep = DecimalFormatSymbols.getInstance(loc).getDecimalSeparator();
            num = trimTrailingZeros(String.format(loc, "%.2f", d), decSep);
        }
        return unit.isEmpty() ? num : num + unit;
    }

    private static String trimTrailingZeros(String s, char decSep) {
        String sep = String.valueOf(decSep);
        if (!s.contains(sep)) return s;
        while (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(sep)) s = s.substring(0, s.length() - 1);
        return s;
    }

    public JSONObject toJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("name", name);
            o.put("unit", unit);
            o.put("type", type.name());
            o.put("scale", scale.name());
            o.put("min", minRaw);
            o.put("max", maxRaw);
            o.put("step", stepRaw);
            o.put("def", defaultRaw);
            o.put("div", scaleDivisor);
            o.put("cur", currentRaw);
            if (enumLabels != null) {
                JSONArray a = new JSONArray();
                for (String l : enumLabels) a.put(l);
                o.put("enums", a);
            }
            return o;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    /** Rebuilds a parameter from {@link #toJson()} output. */
    public static FxParameter fromJson(JSONObject o) {
        if (o == null) return null;
        String id = o.optString("id", "");
        String[] enums = null;
        JSONArray ea = o.optJSONArray("enums");
        if (ea != null && ea.length() > 0) {
            enums = new String[ea.length()];
            for (int i = 0; i < enums.length; i++) enums[i] = ea.optString(i, "");
        }
        Type t;
        Scale sc;
        try {
            t = Type.valueOf(o.optString("type", Type.INT.name()));
        } catch (Exception e) {
            t = Type.INT;
        }
        try {
            sc = Scale.valueOf(o.optString("scale", Scale.LINEAR.name()));
        } catch (Exception e) {
            sc = Scale.LINEAR;
        }
        FxParameter p = new FxParameter(id, o.optString("name", ""),
                o.optString("unit", ""), t, sc,
                o.optInt("min", 0), o.optInt("max", 100),
                o.optInt("step", 1), o.optInt("def", 0),
                o.optInt("div", 1), enums);
        p.currentRaw = p.clampRaw(o.optInt("cur", p.defaultRaw));
        return p;
    }
}
