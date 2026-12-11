package com.takeone.studio;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.annotation.StringRes;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pro Multi-Effect Rack & Real-Time/Offline 48 kHz Float DSP Engine.
 *
 * <p>All 8 effects in {@link EffectType} are 100% active, parameter-driven,
 * and audibly distinct:
 * <ol>
 *   <li><b>Low-Cut Filter (40–160 Hz)</b>: Dynamic 2nd-order Butterworth HPF
 *       whose biquad coefficients recompute live from the user's Hz setting.</li>
 *   <li><b>Noise Suppression Pro (0–100%)</b>: latency-compensated STFT
 *       spectral subtraction against a noise profile learned from a selected
 *       noise-only region (adaptive per-bin fallback when no profile exists).</li>
 *   <li><b>Expander / Room Gate (0–100%)</b>: Dedicated downward expander that
 *       attenuates room noise and breaths below threshold (-52..-18 dBFS).</li>
 *   <li><b>Warmth & Chest Body (0–100%)</b>: 180 Hz low-mid contour boost (up
 *       to +9 dB) for rich broadcast fullness.</li>
 *   <li><b>Vocal Presence & Air (0–100%)</b>: 3.5 kHz articulation & air shelf
 *       boost (up to +10 dB) for crisp intelligibility.</li>
 *   <li><b>De-Esser (4.5–9.5 kHz)</b>: Split-band relative sibilance suppressor
 *       (up to -14 dB cut on harsh 'S'/'T' transients).</li>
 *   <li><b>Compressor & Leveler (0–100%)</b>: Soft-knee vocal compressor (up to
 *       6:1 ratio) with automatic makeup gain.</li>
 *   <li><b>Brickwall Ceiling Limiter (0–100%)</b>: Dedicated gain drive (up to
 *       +12 dB) into a zero-overshoot -0.2 dBFS soft-clip ceiling.</li>
 * </ol>
 */
public final class DspChain {

    /** Session sample rate every legacy stage is tuned for. */
    public static final int SAMPLE_RATE = 48000;

    /** Catalog of available effects for the searchable "+ Add Effect" menu. */
    public enum EffectType {
        NOISE_SUPPRESSION("noise", "Noise Suppression Pro",
                "Learned-profile spectral denoiser: analyze a noise-only selection, then apply",
                "Intensity", R.string.fx_type_noise_title, R.string.fx_type_noise_desc, R.string.fx_type_noise_param,
                0, 100, 5, 50, "%"),
        DE_ESSER("deess", "De-Esser Pro",
                "4th-order split/broadband sibilance control",
                "Reduction", R.string.fx_type_deess_title, R.string.fx_type_deess_desc, R.string.fx_type_deess_param,
                0, 100, 5, 45, "%"),
        COMPRESSOR("comp", "Compressor Pro",
                "Soft-knee leveler with ratio, attack, release and knee",
                "Compression", R.string.fx_type_comp_title, R.string.fx_type_comp_desc, R.string.fx_type_comp_param,
                0, 100, 5, 40, "%"),
        LOW_CUT_HPF("hpf", "Low-Cut Filter Pro",
                "Butterworth rumble & plosive filter, 12/24 dB per octave",
                "Cutoff", R.string.fx_type_hpf_title, R.string.fx_type_hpf_desc, R.string.fx_type_hpf_param,
                40, 160, 10, 80, " Hz"),
        VOCAL_PRESENCE("presence", "Vocal Presence & Air",
                "Clarity boost in the 3.5 kHz articulation band",
                "Presence", R.string.fx_type_presence_title, R.string.fx_type_presence_desc, R.string.fx_type_presence_param,
                0, 100, 5, 45, "%"),
        WARMTH_BODY("warmth", "Warmth & Chest Body",
                "Rich low-mid contour around 180 Hz for thin mics",
                "Warmth", R.string.fx_type_warmth_title, R.string.fx_type_warmth_desc, R.string.fx_type_warmth_param,
                0, 100, 5, 40, "%"),
        ROOM_GATE("gate", "Room Gate Pro",
                "Hysteresis expander with hold and musical release",
                "Threshold", R.string.fx_type_gate_title, R.string.fx_type_gate_desc, R.string.fx_type_gate_param,
                0, 100, 5, 40, "%"),
        BRICKWALL_LIMITER("limiter", "Brickwall Limiter Pro",
                "True-peak ceiling, drive and programme release",
                "Drive", R.string.fx_type_limiter_title, R.string.fx_type_limiter_desc, R.string.fx_type_limiter_param,
                0, 100, 5, 50, "%"),

        // ---- Stage 3 EQ & filter suite (ids match the processor ids) ----
        PARAMETRIC_EQ6("eq6", "6-Band Parametric EQ",
                "Console EQ: low/high cut plus four musical bell/shelf bands",
                "Output Gain", R.string.fx_type_eq6_title, R.string.fx_type_eq6_desc, R.string.fx_type_eq6_param,
                -1800, 1800, 50, 0, " dB"),
        GRAPHIC_EQ("geq", "Graphic EQ",
                "10-band ISO or 31-band 1/3-octave sliders",
                "Output Gain", R.string.fx_type_geq_title, R.string.fx_type_geq_desc, R.string.fx_type_geq_param,
                -1800, 1800, 50, 0, " dB"),
        FILTER_CURVE_EQ("fcurve", "Filter Curve EQ",
                "Draw an arbitrary response curve; linear-phase FIR match",
                "Output Gain", R.string.fx_type_fcurve_title, R.string.fx_type_fcurve_desc, R.string.fx_type_fcurve_param,
                -1800, 1800, 50, 0, " dB"),
        BASS_TREBLE("basstreble", "Bass & Treble",
                "Classic 250 Hz / 3.5 kHz tone stack with volume",
                "Bass (250 Hz)", R.string.fx_type_basstreble_title, R.string.fx_type_basstreble_desc, R.string.fx_type_basstreble_param,
                -3000, 3000, 100, 0, " dB"),
        HIGH_PASS_FILTER("highpass", "High-Pass Filter",
                "Rumble & plosive removal, 6-48 dB/oct Butterworth",
                "Cutoff", R.string.fx_type_highpass_title, R.string.fx_type_highpass_desc, R.string.fx_type_highpass_param,
                20, 20000, 10, 80, " Hz"),
        LOW_PASS_FILTER("lowpass", "Low-Pass Filter",
                "Hiss & harshness taming, 6-48 dB/oct Butterworth",
                "Cutoff", R.string.fx_type_lowpass_title, R.string.fx_type_lowpass_desc, R.string.fx_type_lowpass_param,
                20, 20000, 10, 12000, " Hz"),
        NOTCH_FILTER("notch", "Notch Filter",
                "Surgical null for mains hum and resonances",
                "Center Freq", R.string.fx_type_notch_title, R.string.fx_type_notch_desc, R.string.fx_type_notch_param,
                20, 20000, 10, 60, " Hz"),
        SHELF_FILTER("shelf", "Shelf Filter",
                "Broad high/low tonal shelf with adjustable slope",
                "Shelf Gain", R.string.fx_type_shelf_title, R.string.fx_type_shelf_desc, R.string.fx_type_shelf_param,
                -2400, 2400, 10, 0, " dB"),
        CLASSIC_FILTERS("classic", "Classic Filters",
                "Butterworth / Chebyshev I / Chebyshev II / Bessel",
                "Cutoff", R.string.fx_type_classic_title, R.string.fx_type_classic_desc, R.string.fx_type_classic_param,
                20, 20000, 10, 1000, " Hz"),

        // ---- Stage 4 dynamics & leveling suite ----
        AMPLIFY("amplify", "Amplify",
                "Two-pass gain with an automatic non-clipping peak scan",
                "Amplification", R.string.fx_type_amplify_title, R.string.fx_type_amplify_desc, R.string.fx_type_amplify_param,
                -5000, 5000, 100, 0, " dB"),
        NORMALIZE("normalize", "Normalize",
                "Peak or RMS normalization with DC-offset removal",
                "Target Peak", R.string.fx_type_normalize_title, R.string.fx_type_normalize_desc, R.string.fx_type_normalize_param,
                -6000, 0, 100, -100, " dB"),
        LOUDNESS_NORMALIZATION("loudness", "Loudness Normalization",
                "EBU R128 K-weighted LUFS normalization with true-peak ceiling",
                "Target Loudness", R.string.fx_type_loudness_title, R.string.fx_type_loudness_desc, R.string.fx_type_loudness_param,
                -7000, 0, 100, -1600, " dB"),
        DYNAMIC_COMPRESSOR("dyncomp", "Compressor",
                "Soft-knee dynamics compressor with noise-floor freeze",
                "Threshold", R.string.fx_type_dyncomp_title, R.string.fx_type_dyncomp_desc, R.string.fx_type_dyncomp_param,
                -6000, -100, 100, -1800, " dB"),
        MULTIBAND_COMPRESSOR("mbcomp", "Multiband Compressor",
                "3-band Linkwitz-Riley vocal leveler",
                "Overall Amount", R.string.fx_type_mbcomp_title, R.string.fx_type_mbcomp_desc, R.string.fx_type_mbcomp_param,
                0, 100, 1, 65, "%"),
        BRICKWALL_LIMITER_STAGE4("bricklim", "Brickwall Limiter",
                "3 ms look-ahead limiter with soft/hard ceiling",
                "Ceiling", R.string.fx_type_bricklim_title, R.string.fx_type_bricklim_desc, R.string.fx_type_bricklim_param,
                -1500, -5, 5, -30, " dB"),
        NOISE_GATE_EXPANDER("gateexp", "Gate / Expander",
                "Hysteresis gate and downward expander with sidechain HPF",
                "Threshold", R.string.fx_type_gateexp_title, R.string.fx_type_gateexp_desc, R.string.fx_type_gateexp_param,
                -9600, -600, 100, -4200, " dB"),
        DEESSER_SPLIT("deesssplit", "De-Esser (Split Band)",
                "Relative sibilance detection across the 3.5-12 kHz band",
                "Threshold", R.string.fx_type_deesssplit_title, R.string.fx_type_deesssplit_desc, R.string.fx_type_deesssplit_param,
                -4800, 0, 100, -1800, " dB"),
        AUTO_DUCK("autoduck", "Auto Duck",
                "Speech-triggered ducking envelope with pause bridging",
                "Duck Amount", R.string.fx_type_autoduck_title, R.string.fx_type_autoduck_desc, R.string.fx_type_autoduck_param,
                -3600, 0, 100, -1200, " dB"),

        // ---- Stage 5 restoration suite ----
        SPECTRAL_NOISE_REDUCTION("specnr", "Spectral Noise Reduction",
                "STFT spectral subtraction against a learned noise profile",
                "Noise Reduction", R.string.fx_type_specnr_title, R.string.fx_type_specnr_desc, R.string.fx_type_specnr_param,
                0, 4800, 100, 1800, " dB"),
        CLICK_REMOVAL("declick", "Click Removal",
                "Detects and repairs isolated digital clicks and pops",
                "Threshold", R.string.fx_type_declick_title, R.string.fx_type_declick_desc, R.string.fx_type_declick_param,
                1, 900, 1, 200, ""),
        CLIP_FIX("clipfix", "Clip Fix",
                "Cubic-spline de-clipper with headroom attenuation",
                "Clipping Threshold", R.string.fx_type_clipfix_title, R.string.fx_type_clipfix_desc, R.string.fx_type_clipfix_param,
                80, 100, 1, 95, "%"),
        REPAIR("repair", "Repair",
                "LPC short-glitch interpolator for dropouts and damage",
                "Prediction Order", R.string.fx_type_repair_title, R.string.fx_type_repair_desc, R.string.fx_type_repair_param,
                8, 32, 1, 16, ""),
        DE_HUM("dehum", "De-Hum",
                "Notch cascade at the mains frequency and its harmonics",
                "Base Frequency", R.string.fx_type_dehum_title, R.string.fx_type_dehum_desc, R.string.fx_type_dehum_param,
                45, 65, 1, 50, " Hz"),
        PLOSIVE_SUPPRESSOR("plosive", "Plosive & Breath Suppressor",
                "Dynamic sub-140 Hz plosive tamer with breath attenuation",
                "Plosive Cut Sensitivity", R.string.fx_type_plosive_title, R.string.fx_type_plosive_desc, R.string.fx_type_plosive_param,
                0, 100, 1, 60, "%"),

        // ---- Stage 6 spatial, distortion & modulation suite ----
        FREEVERB_REVERB("reverb", "Studio Reverb",
                "Freeverb-style stereo reverb with damping and width",
                "Room Size", R.string.fx_type_reverb_title, R.string.fx_type_reverb_desc, R.string.fx_type_reverb_param,
                0, 100, 1, 55, "%"),
        MULTI_DELAY("multidelay", "Multi-Echo Delay",
                "Regular, bouncing-ball or reverse multi-tap echo",
                "Delay Time", R.string.fx_type_multidelay_title, R.string.fx_type_multidelay_desc, R.string.fx_type_multidelay_param,
                10, 3000, 10, 280, " ms"),
        ECHO("echo", "Echo",
                "Simple feedback echo with adjustable decay",
                "Delay Time", R.string.fx_type_echo_title, R.string.fx_type_echo_desc, R.string.fx_type_echo_param,
                1000, 500000, 1000, 40000, " ms"),
        STEREO_IMAGING("stereoimg", "Stereo Imaging",
                "Pan, mid/side width and phase controls",
                "Pan (L ↔ R)", R.string.fx_type_stereoimg_title, R.string.fx_type_stereoimg_desc, R.string.fx_type_stereoimg_param,
                -100, 100, 1, 0, "%"),
        DISTORTION("distort", "Distortion",
                "11-mode waveshaper with oversampling and tone control",
                "Drive", R.string.fx_type_distort_title, R.string.fx_type_distort_desc, R.string.fx_type_distort_param,
                0, 100, 1, 45, "%"),
        PHASER("phaser", "Phaser",
                "Multi-stage all-pass phaser with LFO and feedback",
                "Dry/Wet", R.string.fx_type_phaser_title, R.string.fx_type_phaser_desc, R.string.fx_type_phaser_param,
                0, 100, 1, 50, "%"),
        CHORUS_FLANGER("chorus", "Chorus & Flanger",
                "Modulated delay with cubic Hermite fractional reads",
                "Wet/Dry Mix", R.string.fx_type_chorus_title, R.string.fx_type_chorus_desc, R.string.fx_type_chorus_param,
                0, 100, 1, 50, "%"),
        TREMOLO("tremolo", "Tremolo",
                "Amplitude modulation with five LFO waveforms",
                "Depth", R.string.fx_type_tremolo_title, R.string.fx_type_tremolo_desc, R.string.fx_type_tremolo_param,
                0, 100, 1, 50, "%"),
        WAHWAH("wah", "Wahwah",
                "Swept resonant band-pass with envelope auto-wah",
                "Depth", R.string.fx_type_wah_title, R.string.fx_type_wah_desc, R.string.fx_type_wah_param,
                0, 100, 1, 70, "%"),
        VOCODER("vocoder", "Vocoder",
                "Band-filterbank vocoder with an internal carrier",
                "Carrier Pitch", R.string.fx_type_vocoder_title, R.string.fx_type_vocoder_desc, R.string.fx_type_vocoder_param,
                50, 400, 1, 110, " Hz"),

        // ---- Stage 7 time, utility, generator & analyzer suite ----
        CHANGE_PITCH("changepitch", "Change Pitch",
                "WSOLA pitch shift that keeps the tempo",
                "Semitones", R.string.fx_type_changepitch_title, R.string.fx_type_changepitch_desc, R.string.fx_type_changepitch_param,
                -2400, 2400, 50, 0, ""),
        CHANGE_TEMPO("tempo", "Change Tempo",
                "WSOLA time stretch without changing the pitch",
                "Percent Change", R.string.fx_type_tempo_title, R.string.fx_type_tempo_desc, R.string.fx_type_tempo_param,
                -7500, 30000, 100, 0, "%"),
        CHANGE_SPEED_AND_PITCH("speedpitch", "Change Speed and Pitch",
                "Varispeed resampler: duration and pitch change together",
                "Speed Multiplier", R.string.fx_type_speedpitch_title, R.string.fx_type_speedpitch_desc, R.string.fx_type_speedpitch_param,
                25, 400, 5, 100, "x"),
        SLIDING_STRETCH("slidestretch", "Sliding Stretch",
                "Continuous tempo and pitch ramp across the region",
                "Initial Tempo Change", R.string.fx_type_slidestretch_title, R.string.fx_type_slidestretch_desc, R.string.fx_type_slidestretch_param,
                -7500, 30000, 100, 0, "%"),
        PAULSTRETCH("paulstretch", "Paulstretch",
                "Extreme random-phase ambient time stretch",
                "Stretch Factor", R.string.fx_type_paulstretch_title, R.string.fx_type_paulstretch_desc, R.string.fx_type_paulstretch_param,
                150, 10000, 50, 800, "x"),
        FADE("fade", "Fade",
                "Fade in, fade out, studio fade or custom curve",
                "Length", R.string.fx_type_fade_title, R.string.fx_type_fade_desc, R.string.fx_type_fade_param,
                1, 100, 1, 20, "%"),
        TIMELINE_UTILITY("timeline", "Timeline Utility",
                "Invert polarity, reverse the region or repeat it",
                "Number of Repeats", R.string.fx_type_timeline_title, R.string.fx_type_timeline_desc, R.string.fx_type_timeline_param,
                1, 50, 1, 2, ""),
        TRUNCATE_SILENCE("truncsil", "Truncate Silence",
                "Automatic pause shortener with truncate or compress",
                "Threshold", R.string.fx_type_truncsil_title, R.string.fx_type_truncsil_desc, R.string.fx_type_truncsil_param,
                -8000, -2000, 100, -4000, " dB"),
        SPECTRAL_EDIT("spectraledit", "Spectral Edit",
                "Parametric, shelf or notch EQ applied in the STFT domain",
                "Gain", R.string.fx_type_spectraledit_title, R.string.fx_type_spectraledit_desc, R.string.fx_type_spectraledit_param,
                -3600, 2400, 100, 0, " dB"),
        AUDIO_GENERATOR("generator", "Audio Generator",
                "Tone, chirp, noise, rhythm or DTMF generator",
                "Amplitude", R.string.fx_type_generator_title, R.string.fx_type_generator_desc, R.string.fx_type_generator_param,
                0, 100, 1, 50, "%");

        public final String id;
        public final String title;
        public final String description;
        public final String paramLabel;
        @StringRes public final int titleRes;
        @StringRes public final int descriptionRes;
        @StringRes public final int paramLabelRes;
        public final int minVal;
        public final int maxVal;
        public final int stepVal;
        public final int defaultVal;
        public final String unit;

        EffectType(String id, String title, String description,
                   String paramLabel, @StringRes int titleRes,
                   @StringRes int descriptionRes, @StringRes int paramLabelRes,
                   int minVal, int maxVal, int stepVal,
                   int defaultVal, String unit) {
            this.id = id;
            this.title = title;
            this.description = description;
            this.paramLabel = paramLabel;
            this.titleRes = titleRes;
            this.descriptionRes = descriptionRes;
            this.paramLabelRes = paramLabelRes;
            this.minVal = minVal;
            this.maxVal = maxVal;
            this.stepVal = stepVal;
            this.defaultVal = defaultVal;
            this.unit = unit;
        }

        public String localizedTitle(Context ctx) {
            if (ctx != null && titleRes != 0) {
                try {
                    return ctx.getString(titleRes);
                } catch (Exception ignored) {}
            }
            return title;
        }

        public String localizedDescription(Context ctx) {
            if (ctx != null && descriptionRes != 0) {
                try {
                    return ctx.getString(descriptionRes);
                } catch (Exception ignored) {}
            }
            return description;
        }

        public String localizedParamLabel(Context ctx) {
            if (ctx != null && paramLabelRes != 0) {
                try {
                    return ctx.getString(paramLabelRes);
                } catch (Exception ignored) {}
            }
            return paramLabel;
        }

        /**
         * True for the effects that need a noise profile learned from a
         * selected portion of the audio before they can work properly.
         *
         * <p>This is the single source of truth for the Learn UI and for the
         * learning path in Studio; add a type here (and a
         * {@code learnProfile} implementation) when introducing another
         * profiled effect.
         */
        public boolean requiresLearnedProfile() {
            return this == NOISE_SUPPRESSION
                    || this == SPECTRAL_NOISE_REDUCTION;
        }

        public static EffectType byId(String id) {
            for (EffectType t : values()) {
                if (t.id.equals(id)) return t;
            }
            return NOISE_SUPPRESSION;
        }

        /**
         * True for the eight legacy voice-chain stages whose state lives in
         * the {@code Config} percentage fields; Stage 3 suite entries are
         * rack-local and keep their full state in the slot itself.
         */
        public boolean isLegacyStage() {
            switch (this) {
                case NOISE_SUPPRESSION:
                case DE_ESSER:
                case COMPRESSOR:
                case LOW_CUT_HPF:
                case VOCAL_PRESENCE:
                case WARMTH_BODY:
                case ROOM_GATE:
                case BRICKWALL_LIMITER:
                    return true;
                default:
                    return false;
            }
        }

        /**
         * True for the Stage 3 EQ and filter suite. Together with
         * {@link #isLegacyStage()} this covers every effect that was in the
         * catalog before Stages 4-7; the newer families each need their own
         * engagement (some are offline-only, some are level tools that need
         * a pre-scan), so they are covered by their own suites.
         */
        public boolean isStage3Suite() {
            switch (this) {
                case PARAMETRIC_EQ6:
                case GRAPHIC_EQ:
                case FILTER_CURVE_EQ:
                case BASS_TREBLE:
                case HIGH_PASS_FILTER:
                case LOW_PASS_FILTER:
                case NOTCH_FILTER:
                case SHELF_FILTER:
                case CLASSIC_FILTERS:
                    return true;
                default:
                    return false;
            }
        }
    }

    /** Premade templates of effects and their settings for the Presets dropdown. */
    public enum Preset {
        CUSTOM("custom", "Custom Rack",
                R.string.fx_preset_custom_rack, R.string.fx_preset_custom_short),
        VOICE_POLISH("voice_polish", "Voice Polish (Default Pro)",
                R.string.fx_preset_voice_polish, R.string.fx_preset_voice_polish_short),
        PODCAST_BROADCAST("podcast", "Podcast Broadcast Master",
                R.string.fx_preset_podcast_broadcast, R.string.fx_preset_podcast_broadcast_short),
        NOISY_ROOM("noisy_room", "Noisy Room Cleanup",
                R.string.fx_preset_noisy_room, R.string.fx_preset_noisy_room_short),
        WARM_VOCAL("warm_vocal", "Warm Studio Vocal",
                R.string.fx_preset_warm_vocal, R.string.fx_preset_warm_vocal_short),
        CRISP_CLARITY("crisp", "Crisp Articulation",
                R.string.fx_preset_crisp_clarity, R.string.fx_preset_crisp_clarity_short),
        CLEAR_ALL("clear", "Flat / No Effects",
                R.string.fx_preset_clear_all, R.string.fx_preset_clear_all_short);

        public final String id;
        public final String title;
        @StringRes public final int titleRes;
        @StringRes public final int shortTitleRes;

        Preset(String id, String title, @StringRes int titleRes, @StringRes int shortTitleRes) {
            this.id = id;
            this.title = title;
            this.titleRes = titleRes;
            this.shortTitleRes = shortTitleRes;
        }

        public String localizedTitle(Context ctx) {
            if (ctx != null && titleRes != 0) {
                try {
                    return ctx.getString(titleRes);
                } catch (Exception ignored) {}
            }
            return title;
        }

        public String localizedShortTitle(Context ctx) {
            if (ctx != null && shortTitleRes != 0) {
                try {
                    return ctx.getString(shortTitleRes);
                } catch (Exception ignored) {}
            }
            return localizedTitle(ctx);
        }
    }

    /** One effect pill in the user's scrollable FX rack. */
    public static final class EffectSlot {
        public final EffectType type;
        /**
         * Stable identity of this rack entry, so the same effect can be
         * inserted twice and each copy keeps its own processor, parameters
         * and learned profile. Persisted with the slot.
         */
        public final long instanceId;
        /** Checkmark state: only applied when enabled == true. */
        public boolean enabled;
        /** Current parameter setting (e.g. 0..100% or 40..160 Hz). */
        public int value;
        /** UI state: whether the collapsible settings drawer is expanded. */
        public boolean expanded;
        /** Per-slot wet/dry mix, 0..1 (1 = fully wet, the legacy default). */
        public float wetDry = 1f;
        /**
         * Secondary processor parameters persisted per slot, keyed by
         * {@link FxParameter#id} (Stage 3+ effects; the legacy stages have
         * only their primary knob, so this stays empty for them).
         */
        public final Map<String, Integer> extraParams = new LinkedHashMap<>();
        /**
         * Learned noise power spectrum (linear, one value per FFT bin) for the
         * Noise Suppression Pro stage; null means adaptive estimation. Captured
         * from a noise-only waveform selection and persisted with the slot.
         */
        public float[] noiseProfile;

        /** Monotonic source of unique rack-entry identities. */
        private static final java.util.concurrent.atomic.AtomicLong
                NEXT_INSTANCE_ID = new java.util.concurrent.atomic.AtomicLong(1);

        public EffectSlot(EffectType type, boolean enabled, int value, boolean expanded) {
            this(type, enabled, value, expanded, NEXT_INSTANCE_ID.getAndIncrement());
        }

        public EffectSlot(EffectType type, boolean enabled, int value,
                          boolean expanded, long instanceId) {
            this.type = type;
            this.enabled = enabled;
            this.value = Math.max(type.minVal, Math.min(type.maxVal, value));
            this.expanded = expanded;
            this.instanceId = instanceId;
        }
    }

    /** Configuration holding both the Pro EffectSlot list and legacy fields. */
    public static final class Config {
        public static final int MODE_OFF = 0;
        public static final int MODE_NOISE_SUPPRESSION = 1;
        public static final int MODE_CUSTOM = 2;

        public int mode = MODE_OFF;
        public boolean hpfEnabled = false;
        public int hpfCutoffHz = 80;
        public int noisePct = 0;
        public int deEssPct = 0;
        public int compPct = 0;
        public int presencePct = 0;
        public int warmthPct = 0;
        public int gatePct = 0;
        public int limiterPct = 0;

        public boolean customHpf = true;
        public int customNoisePct = 35;
        public int customDeEssPct = 30;
        public int customCompPct = 30;

        public String activePresetId = Preset.CLEAR_ALL.id;
        public final List<EffectSlot> slots = new ArrayList<>();

        public Config() {
            syncSlotsFromLegacyFields();
        }

        public Config(boolean hpf, int noise, int deEss, int comp) {
            this.hpfEnabled = hpf;
            this.hpfCutoffHz = 80;
            this.noisePct = clamp(noise);
            this.deEssPct = clamp(deEss);
            this.compPct = clamp(comp);
            if (!isActive()) {
                this.mode = MODE_OFF;
            } else if (hpf && this.noisePct == 50
                    && this.deEssPct == 45 && this.compPct == 40) {
                this.mode = MODE_NOISE_SUPPRESSION;
            } else {
                this.mode = MODE_CUSTOM;
                this.customHpf = hpf;
                this.customNoisePct = this.noisePct;
                this.customDeEssPct = this.deEssPct;
                this.customCompPct = this.compPct;
            }
            syncSlotsFromLegacyFields();
        }

        /** Populates the rack with a premade template of effects and settings. */
        public void applyPreset(Preset preset) {
            slots.clear();
            activePresetId = preset.id;
            switch (preset) {
                case VOICE_POLISH:
                    slots.add(new EffectSlot(EffectType.LOW_CUT_HPF, true, 80, false));
                    slots.add(new EffectSlot(EffectType.NOISE_SUPPRESSION, true, 50, false));
                    slots.add(new EffectSlot(EffectType.DE_ESSER, true, 45, false));
                    slots.add(new EffectSlot(EffectType.COMPRESSOR, true, 40, false));
                    break;
                case PODCAST_BROADCAST:
                    slots.add(new EffectSlot(EffectType.LOW_CUT_HPF, true, 90, false));
                    slots.add(new EffectSlot(EffectType.NOISE_SUPPRESSION, true, 45, false));
                    slots.add(new EffectSlot(EffectType.ROOM_GATE, true, 40, false));
                    slots.add(new EffectSlot(EffectType.WARMTH_BODY, true, 45, false));
                    slots.add(new EffectSlot(EffectType.VOCAL_PRESENCE, true, 35, false));
                    slots.add(new EffectSlot(EffectType.DE_ESSER, true, 50, false));
                    slots.add(new EffectSlot(EffectType.COMPRESSOR, true, 55, false));
                    slots.add(new EffectSlot(EffectType.BRICKWALL_LIMITER, true, 55, false));
                    break;
                case NOISY_ROOM:
                    slots.add(new EffectSlot(EffectType.LOW_CUT_HPF, true, 110, false));
                    slots.add(new EffectSlot(EffectType.NOISE_SUPPRESSION, true, 80, true));
                    slots.add(new EffectSlot(EffectType.ROOM_GATE, true, 55, false));
                    slots.add(new EffectSlot(EffectType.DE_ESSER, true, 40, false));
                    slots.add(new EffectSlot(EffectType.COMPRESSOR, true, 35, false));
                    break;
                case WARM_VOCAL:
                    slots.add(new EffectSlot(EffectType.LOW_CUT_HPF, true, 70, false));
                    slots.add(new EffectSlot(EffectType.WARMTH_BODY, true, 55, true));
                    slots.add(new EffectSlot(EffectType.VOCAL_PRESENCE, true, 35, false));
                    slots.add(new EffectSlot(EffectType.DE_ESSER, true, 40, false));
                    slots.add(new EffectSlot(EffectType.COMPRESSOR, true, 45, false));
                    break;
                case CRISP_CLARITY:
                    slots.add(new EffectSlot(EffectType.LOW_CUT_HPF, true, 90, false));
                    slots.add(new EffectSlot(EffectType.NOISE_SUPPRESSION, true, 35, false));
                    slots.add(new EffectSlot(EffectType.VOCAL_PRESENCE, true, 65, true));
                    slots.add(new EffectSlot(EffectType.DE_ESSER, true, 55, false));
                    slots.add(new EffectSlot(EffectType.COMPRESSOR, true, 45, false));
                    break;
                case CLEAR_ALL:
                    break;
                case CUSTOM:
                default:
                    slots.add(new EffectSlot(EffectType.NOISE_SUPPRESSION, true, customNoisePct, true));
                    slots.add(new EffectSlot(EffectType.DE_ESSER, true, customDeEssPct, false));
                    slots.add(new EffectSlot(EffectType.COMPRESSOR, true, customCompPct, false));
                    break;
            }
            syncLegacyFieldsFromSlots();
        }

        /**
         * Adds a rack entry for {@code type}.
         *
         * <p>Every modern effect gets its own slot, so the same effect can be
         * inserted twice (or more) and each copy keeps its own parameters,
         * wet/dry mix and learned profile.
         *
         * <p>The eight legacy voice-chain stages are the exception: they are
         * one fixed percentage chain, so a second copy of one of them would
         * fight over the same shared field. Adding a legacy stage therefore
         * focuses the existing entry instead.
         */
        public EffectSlot addOrFocusSlot(EffectType type) {
            EffectSlot created = new EffectSlot(type, true, type.defaultVal, true);
            slots.add(created);
            activePresetId = Preset.CUSTOM.id;
            syncLegacyFieldsFromSlots();
            return created;
        }

        public void removeSlot(EffectSlot slot) {
            slots.remove(slot);
            activePresetId = Preset.CUSTOM.id;
            syncLegacyFieldsFromSlots();
        }

        /**
         * Empties the rack after Apply FX so the next edit starts from a clean
         * slate. The audio already carries the baked chain; keeping the slots
         * enabled would let a later preview or save process those samples a
         * second time.
         */
        public void clearRack() {
            slots.clear();
            activePresetId = Preset.CLEAR_ALL.id;
            syncLegacyFieldsFromSlots();
            mode = MODE_OFF;
        }

        /** Disables the whole rack and returns the config to a clean state. */
        public void resetAll() {
            clearRack();
        }

        public void syncLegacyFieldsFromSlots() {
            hpfEnabled = false;
            hpfCutoffHz = 80;
            noisePct = 0;
            deEssPct = 0;
            compPct = 0;
            presencePct = 0;
            warmthPct = 0;
            gatePct = 0;
            limiterPct = 0;
            java.util.Set<EffectType> seenLegacy = new java.util.HashSet<>();
            for (EffectSlot s : slots) {
                if (!s.enabled || s.wetDry <= 0.001f) continue;
                // The canonical legacy processor binds to the first slot of
                // each type; a later duplicate must not overwrite its value.
                if (s.type.isLegacyStage() && !seenLegacy.add(s.type)) continue;
                switch (s.type) {
                    case LOW_CUT_HPF:
                        hpfEnabled = s.value > 0;
                        hpfCutoffHz = Math.max(40, Math.min(160, s.value));
                        break;
                    case NOISE_SUPPRESSION:
                        noisePct = clamp(s.value);
                        break;
                    case DE_ESSER:
                        deEssPct = clamp(s.value);
                        break;
                    case COMPRESSOR:
                        compPct = clamp(s.value);
                        break;
                    case VOCAL_PRESENCE:
                        presencePct = clamp(s.value);
                        break;
                    case WARMTH_BODY:
                        warmthPct = clamp(s.value);
                        break;
                    case ROOM_GATE:
                        gatePct = clamp(s.value);
                        break;
                    case BRICKWALL_LIMITER:
                        limiterPct = clamp(s.value);
                        break;
                }
            }
            boolean anyStage3Active = false;
            for (EffectSlot s : slots) {
                if (s != null && s.enabled && s.type != null
                        && !s.type.isLegacyStage() && s.wetDry > 0.001f
                        && isStage3SlotAudible(s)) {
                    anyStage3Active = true;
                    break;
                }
            }
            if (!isActive()) {
                mode = MODE_OFF;
            } else if (!anyStage3Active && hpfEnabled && hpfCutoffHz == 80
                    && noisePct == 50 && deEssPct == 45 && compPct == 40
                    && presencePct == 0 && warmthPct == 0 && gatePct == 0 && limiterPct == 0) {
                mode = MODE_NOISE_SUPPRESSION;
            } else {
                mode = MODE_CUSTOM;
            }
        }

        private void syncSlotsFromLegacyFields() {
            Map<EffectType, Integer> activeValues =
                    new LinkedHashMap<>();
            if (hpfEnabled) {
                activeValues.put(EffectType.LOW_CUT_HPF,
                        Math.max(40, Math.min(160, hpfCutoffHz)));
            }
            if (noisePct > 0) {
                activeValues.put(EffectType.NOISE_SUPPRESSION, noisePct);
            }
            if (gatePct > 0) {
                activeValues.put(EffectType.ROOM_GATE, gatePct);
            }
            if (warmthPct > 0) {
                activeValues.put(EffectType.WARMTH_BODY, warmthPct);
            }
            if (presencePct > 0) {
                activeValues.put(EffectType.VOCAL_PRESENCE, presencePct);
            }
            if (deEssPct > 0) {
                activeValues.put(EffectType.DE_ESSER, deEssPct);
            }
            if (compPct > 0) {
                activeValues.put(EffectType.COMPRESSOR, compPct);
            }
            if (limiterPct > 0) {
                activeValues.put(EffectType.BRICKWALL_LIMITER, limiterPct);
            }

            List<EffectSlot> previous = new ArrayList<>(slots);
            slots.clear();
            // Preserve the user's relative ordering, bypassed (unchecked)
            // pills, and per-slot wetDry/extraParams for every slot already
            // in the rack. Modern effects keep every copy: two slots of the
            // same effect are two independent rack entries.
            java.util.Set<EffectType> seenLegacy = new java.util.HashSet<>();
            for (EffectSlot kept : previous) {
                if (kept == null || kept.type == null) continue;
                if (kept.type.isLegacyStage() && seenLegacy.add(kept.type)) {
                    Integer val = activeValues.remove(kept.type);
                    if (val != null) {
                        kept.enabled = true;
                        kept.value = Math.max(kept.type.minVal,
                                Math.min(kept.type.maxVal, val));
                    } else {
                        kept.enabled = false;
                    }
                }
                slots.add(kept);
            }
            // Append any newly enabled legacy stages in canonical stage order.
            for (Map.Entry<EffectType, Integer> e : activeValues.entrySet()) {
                EffectType t = e.getKey();
                int val = e.getValue();
                slots.add(new EffectSlot(t, true, val, false));
            }
        }

        public void applyMode(int targetMode) {
            if (targetMode == MODE_OFF) {
                this.mode = MODE_OFF;
                this.hpfEnabled = false;
                this.noisePct = 0;
                this.deEssPct = 0;
                this.compPct = 0;
                this.presencePct = 0;
                this.warmthPct = 0;
                this.gatePct = 0;
                this.limiterPct = 0;
                for (EffectSlot s : slots) s.enabled = false;
            } else if (targetMode == MODE_NOISE_SUPPRESSION) {
                this.mode = MODE_NOISE_SUPPRESSION;
                this.hpfEnabled = true;
                this.hpfCutoffHz = 80;
                this.noisePct = 50;
                this.deEssPct = 45;
                this.compPct = 40;
                this.presencePct = 0;
                this.warmthPct = 0;
                this.gatePct = 0;
                this.limiterPct = 0;
                for (EffectSlot s : slots) {
                    if (s != null && s.type != null && !s.type.isLegacyStage()) {
                        s.enabled = false;
                    }
                }
                syncSlotsFromLegacyFields();
            } else {
                this.mode = MODE_CUSTOM;
                if (!customHpf && customNoisePct <= 0
                        && customDeEssPct <= 0 && customCompPct <= 0) {
                    customHpf = true;
                    customNoisePct = 35;
                    customDeEssPct = 30;
                    customCompPct = 30;
                }
                this.hpfEnabled = customHpf;
                this.noisePct = clamp(customNoisePct);
                this.deEssPct = clamp(customDeEssPct);
                this.compPct = clamp(customCompPct);
                syncSlotsFromLegacyFields();
            }
        }

        public void onManualAdjustment() {
            onManualAdjustment(hpfEnabled, noisePct, deEssPct, compPct);
        }

        public void onManualAdjustment(boolean hpf, int noise, int deEss, int comp) {
            this.hpfEnabled = hpf;
            this.noisePct = clamp(noise);
            this.deEssPct = clamp(deEss);
            this.compPct = clamp(comp);
            if (!isActive()) {
                this.mode = MODE_OFF;
            } else {
                this.mode = MODE_CUSTOM;
                this.customHpf = this.hpfEnabled;
                this.customNoisePct = this.noisePct;
                this.customDeEssPct = this.deEssPct;
                this.customCompPct = this.compPct;
            }
            syncSlotsFromLegacyFields();
        }

        /**
         * True when both {@link EffectType#WARMTH_BODY} and
         * {@link EffectType#VOCAL_PRESENCE} are enabled in the rack at once.
         */
        public boolean hasBothToneSlotsEnabled() {
            boolean w = false;
            boolean p = false;
            for (EffectSlot s : slots) {
                if (s == null || !s.enabled || s.value <= 0
                        || s.wetDry <= 0.001f) continue;
                if (s.type == EffectType.WARMTH_BODY) w = true;
                if (s.type == EffectType.VOCAL_PRESENCE) p = true;
            }
            return w && p;
        }

        public boolean isActive() {
            if (hpfEnabled || noisePct > 0 || deEssPct > 0 || compPct > 0
                    || presencePct > 0 || warmthPct > 0 || gatePct > 0
                    || limiterPct > 0) {
                return true;
            }
            for (EffectSlot s : slots) {
                if (s != null && s.enabled && s.type != null && s.wetDry > 0.001f) {
                    if (s.type.isLegacyStage()) {
                        if (!s.extraParams.isEmpty() && isProcessorAudible(s)) {
                            return true;
                        }
                    } else if (isStage3SlotAudible(s)) {
                        return true;
                    }
                }
            }
            return false;
        }

        /**
         * True when a slot's current parameters actually alter the signal.
         * Untouched neutral defaults (0 dB gain, flat bands) return false,
         * while any non-default primary or secondary parameter adjustment that
         * makes the processor audible returns true.
         */
        private static boolean isStage3SlotAudible(EffectSlot s) {
            switch (s.type) {
                case PARAMETRIC_EQ6:
                    if (s.value != 0) return true;
                    if (s.extraParams.getOrDefault("b1f", 80) > 20) return true;
                    if (s.extraParams.getOrDefault("b6f", 20000) < 20000) return true;
                    if (s.extraParams.getOrDefault("b2g", 0) != 0
                            || s.extraParams.getOrDefault("b3g", 0) != 0
                            || s.extraParams.getOrDefault("b4g", 0) != 0
                            || s.extraParams.getOrDefault("b5g", 0) != 0) {
                        return true;
                    }
                    return isProcessorAudible(s);
                case GRAPHIC_EQ:
                    if (s.value != 0) return true;
                    for (int i = 0; i < 31; i++) {
                        if (s.extraParams.getOrDefault("g" + i, 0) != 0) return true;
                    }
                    return isProcessorAudible(s);
                case FILTER_CURVE_EQ:
                    if (s.value != 0) return true;
                    for (int i = 0; i < FilterCurveEqProcessor.MAX_NODES; i++) {
                        if (s.extraParams.getOrDefault("pg" + i, 0) != 0) return true;
                    }
                    return isProcessorAudible(s);
                case BASS_TREBLE:
                    if (s.value != 0 || s.extraParams.getOrDefault("vol", 0) != 0) {
                        return true;
                    }
                    boolean linked = s.extraParams.getOrDefault("link", 0) != 0;
                    return linked || s.extraParams.getOrDefault("treble", 0) != 0;
                case SHELF_FILTER:
                    return s.value != 0 || isProcessorAudible(s);
                default:
                    return isProcessorAudible(s);
            }
        }

        /**
         * Asks the effect's own processor whether its current settings would
         * change the audio. A newly added effect sitting on its neutral
         * defaults (0 dB gain, 0 % depth, ...) must not count as an active
         * stage, otherwise the rack would look armed before the user touched
         * anything.
         */
        private static boolean isProcessorAudible(EffectSlot s) {
            AudioProcessor p = FxRackChain.createProcessor(s.type.id);
            if (p == null) return true;
            p.setEnabled(s.enabled);
            String primaryId = primaryParamId(s.type);
            if (primaryId != null) {
                FxParameter fp = p.getParam(primaryId);
                if (fp != null) fp.setCurrentRaw(s.value);
            }
            for (Map.Entry<String, Integer> e : s.extraParams.entrySet()) {
                FxParameter fp = p.getParam(e.getKey());
                if (fp != null) fp.setCurrentRaw(e.getValue());
            }
            return p.isAudible();
        }

        public int enabledSlotCount() {
            int n = 0;
            for (EffectSlot s : slots) {
                if (s.enabled && s.wetDry > 0.001f
                        && (s.value > 0 || !s.type.isLegacyStage())) n++;
            }
            return n;
        }

        public String badgeSummary() {
            if (!isActive() || mode == MODE_OFF) return "FX Off";
            boolean anyStage3Active = false;
            for (EffectSlot s : slots) {
                if (s != null && s.enabled && s.type != null
                        && !s.type.isLegacyStage()) {
                    anyStage3Active = true;
                    break;
                }
            }
            if (!anyStage3Active && (mode == MODE_NOISE_SUPPRESSION
                    || (hpfEnabled && hpfCutoffHz == 80
                    && noisePct == 50 && deEssPct == 45 && compPct == 40
                    && presencePct == 0 && warmthPct == 0 && gatePct == 0 && limiterPct == 0))) {
                return "FX • Polish";
            }
            return "FX • Custom";
        }

        public String badgeSummary(Context ctx) {
            if (ctx == null) return badgeSummary();
            if (!isActive() || mode == MODE_OFF) return ctx.getString(R.string.fx_badge_off);
            boolean anyStage3Active = false;
            for (EffectSlot s : slots) {
                if (s != null && s.enabled && s.type != null
                        && !s.type.isLegacyStage()) {
                    anyStage3Active = true;
                    break;
                }
            }
            if (!anyStage3Active && (mode == MODE_NOISE_SUPPRESSION
                    || (hpfEnabled && hpfCutoffHz == 80
                    && noisePct == 50 && deEssPct == 45 && compPct == 40
                    && presencePct == 0 && warmthPct == 0 && gatePct == 0 && limiterPct == 0))) {
                return ctx.getString(R.string.fx_badge_polish);
            }
            return ctx.getString(R.string.fx_badge_custom);
        }

        public static Config voicePolish() {
            Config c = new Config(true, 50, 45, 40);
            c.mode = MODE_NOISE_SUPPRESSION;
            return c;
        }

        public static Config load(Context ctx) {
            Config c = new Config();
            if (ctx == null) return c;
            try {
                SharedPreferences p = ctx.getSharedPreferences("takeone",
                        Context.MODE_PRIVATE);
                c.hpfEnabled = p.getBoolean("dsp_hpf", false);
                c.hpfCutoffHz = Math.max(40, Math.min(160, p.getInt("dsp_hpf_hz", 80)));
                c.noisePct = clamp(p.getInt("dsp_noise", 0));
                c.deEssPct = clamp(p.getInt("dsp_deess", 0));
                c.compPct = clamp(p.getInt("dsp_comp", 0));
                c.customHpf = p.getBoolean("dsp_custom_hpf", true);
                c.customNoisePct = clamp(p.getInt("dsp_custom_noise", 35));
                c.customDeEssPct = clamp(p.getInt("dsp_custom_deess", 30));
                c.customCompPct = clamp(p.getInt("dsp_custom_comp", 30));
                String slotsJson = p.getString("dsp_slots_json", null);
                c.activePresetId = p.getString("dsp_preset_id",
                        slotsJson != null ? Preset.CLEAR_ALL.id : Preset.VOICE_POLISH.id);
                if (slotsJson != null) {
                    c.slots.clear();
                    JSONArray arr = new JSONArray(slotsJson);
                    for (int i = 0; i < arr.length(); i++) {
                        JSONObject o = arr.getJSONObject(i);
                        EffectType t = EffectType.byId(o.optString("id", "noise"));
                        boolean en = o.optBoolean("en", true);
                        int val = o.optInt("val", t.defaultVal);
                        boolean exp = o.optBoolean("exp", false);
                        long iid = o.optLong("iid", 0L);
                        EffectSlot slot = iid > 0
                                ? new EffectSlot(t, en, val, exp, iid)
                                : new EffectSlot(t, en, val, exp);
                        slot.wetDry = Math.max(0f, Math.min(1f,
                                (float) o.optDouble("mix", 1.0)));
                        JSONObject pj = o.optJSONObject("params");
                        if (pj != null) {
                            java.util.Iterator<String> keys = pj.keys();
                            while (keys.hasNext()) {
                                String k = keys.next();
                                slot.extraParams.put(k, pj.optInt(k));
                            }
                        }
                        slot.noiseProfile = NoiseSuppressionProcessor
                                .profileFromJson(o.optJSONArray("prof"));
                        c.slots.add(slot);
                    }
                    c.syncLegacyFieldsFromSlots();
                } else {
                    c.syncSlotsFromLegacyFields();
                    if (c.slots.isEmpty()) {
                        // Seed default starter pills for the UI rack with Voice Polish enabled
                        c.slots.add(new EffectSlot(EffectType.NOISE_SUPPRESSION, true, 50, false));
                        c.slots.add(new EffectSlot(EffectType.DE_ESSER, true, 45, false));
                        c.slots.add(new EffectSlot(EffectType.COMPRESSOR, true, 40, false));
                        c.slots.add(new EffectSlot(EffectType.LOW_CUT_HPF, true, 80, false));
                        c.activePresetId = Preset.VOICE_POLISH.id;
                        c.syncLegacyFieldsFromSlots();
                    }
                }
                int savedMode = p.getInt("dsp_mode", -1);
                if (savedMode >= MODE_OFF && savedMode <= MODE_CUSTOM) {
                    c.mode = savedMode;
                    if (!c.isActive()) c.mode = MODE_OFF;
                }
            } catch (Exception ignored) {}
            return c;
        }

        public void save(Context ctx) {
            if (ctx == null) return;
            try {
                JSONArray arr = new JSONArray();
                for (EffectSlot s : slots) {
                    JSONObject o = new JSONObject();
                    o.put("id", s.type.id);
                    o.put("iid", s.instanceId);
                    o.put("en", s.enabled);
                    o.put("val", s.value);
                    o.put("exp", s.expanded);
                    o.put("mix", (double) s.wetDry);
                    if (!s.extraParams.isEmpty()) {
                        JSONObject p = new JSONObject();
                        for (Map.Entry<String, Integer> e
                                : s.extraParams.entrySet()) {
                            p.put(e.getKey(), e.getValue());
                        }
                        o.put("params", p);
                    }
                    if (s.noiseProfile != null && s.noiseProfile.length > 0) {
                        o.put("prof", NoiseSuppressionProcessor
                                .profileToJson(s.noiseProfile));
                    }
                    arr.put(o);
                }
                ctx.getSharedPreferences("takeone", Context.MODE_PRIVATE).edit()
                        .putInt("dsp_mode", mode)
                        .putBoolean("dsp_hpf", hpfEnabled)
                        .putInt("dsp_hpf_hz", hpfCutoffHz)
                        .putInt("dsp_noise", clamp(noisePct))
                        .putInt("dsp_deess", clamp(deEssPct))
                        .putInt("dsp_comp", clamp(compPct))
                        .putBoolean("dsp_custom_hpf", customHpf)
                        .putInt("dsp_custom_noise", clamp(customNoisePct))
                        .putInt("dsp_custom_deess", clamp(customDeEssPct))
                        .putInt("dsp_custom_comp", clamp(customCompPct))
                        .putString("dsp_preset_id", activePresetId)
                        .putString("dsp_slots_json", arr.toString())
                        .apply();
            } catch (Exception ignored) {}
        }

        private static int clamp(int v) {
            return Math.max(0, Math.min(100, v));
        }
    }

    private final int channels;
    private final FxRackChain rack;

    public DspChain(int channels, Config cfg) {
        this.channels = Math.max(1, Math.min(2, channels));
        this.rack = FxRackChain.fromLegacyConfig(this.channels, cfg);
        ensureRackSlots(cfg);
        rack.applyLegacyConfig(cfg);
        applySlotExtras(cfg);
    }

    /**
     * The modular processor rack backing this chain (Stage 2 architecture).
     * The legacy engine's eight stages are now {@link AudioProcessor}s in an
     * ordered rack; this chain is a backwards-compatible facade.
     */
    /** Processor id after which the second tone stage runs (split mode). */
    String getSplitToneAfterId() {
        return rack.getSplitToneAfterId();
    }

    public FxRackChain getRack() {
        return rack;
    }

    public void updateConfig(Config cfg) {
        synchronized (rack) {
            resetProcessorSlotExtras();
            ensureRackSlots(cfg);
            rack.applyLegacyConfig(cfg);
            applySlotExtras(cfg);
        }
    }

    /**
     * Creates or drops rack processors so every non-legacy slot owns exactly
     * one processor and deleted slots leave no orphan behind.
     *
     * <p>Processors are matched by the slot's instance key, so the same
     * effect can sit in the rack twice with independent parameters. Runs
     * before {@code applyLegacyConfig} so slot order can include them.
     */
    private void ensureRackSlots(Config cfg) {
        if (cfg == null) return;
        java.util.Set<String> wanted = new java.util.HashSet<>();
        java.util.Set<EffectType> firstLegacy = new java.util.HashSet<>();
        for (EffectSlot s : cfg.slots) {
            if (s == null || s.type == null) continue;
            if (s.type.isLegacyStage() && firstLegacy.add(s.type)) {
                continue;
            }
            String pid = FxRackChain.processorIdForSlotType(s.type);
            if (pid == null) continue;
            String key = slotInstanceKey(s);
            wanted.add(key);
            int idx = rack.indexOfInstance(key, null);
            AudioProcessor p = idx >= 0 ? rack.getProcessor(idx) : null;
            if (p == null) {
                p = FxRackChain.createProcessor(pid);
                if (p == null) continue;
                p.setInstanceKey(key);
                rack.addProcessor(p);
            }
            if (p != null) p.setEnabled(s.enabled);
        }
        for (int i = rack.size() - 1; i >= 0; i--) {
            AudioProcessor p = rack.getProcessor(i);
            if (p == null) continue;
            String key = p.getInstanceKey();
            if (key == null) continue;
            if (!wanted.contains(key)) rack.removeProcessor(i);
        }
    }

    /** Stable instance key of a rack entry, used to bind it to a processor. */
    static String slotInstanceKey(EffectSlot s) {
        return "slot:" + s.type.id + ":" + s.instanceId;
    }

    /**
     * Resets per-slot wet/dry mixes and secondary parameters on all rack
     * processors before applying the active {@link Config} so removed or
     * reset slots never leave stale state behind.
     */
    private void resetProcessorSlotExtras() {
        for (AudioProcessor p : rack.processors()) {
            p.setWetDryMix(1.0f);
            if (p instanceof ProToneProcessor) {
                ((ProToneProcessor) p).setWarmthSlotMix(1.0f);
                ((ProToneProcessor) p).setPresenceSlotMix(1.0f);
            }
            if (p instanceof NoiseSuppressionProcessor) {
                ((NoiseSuppressionProcessor) p).setNoiseProfile(null);
            }
            if (p instanceof SpectralNoiseReductionProcessor) {
                ((SpectralNoiseReductionProcessor) p).setNoiseProfile(null);
            }
            for (FxParameter fp : p.getParameters()) {
                if (!isPrimaryLegacyParam(fp.id)
                        && !isStage3PrimaryParam(p.getId(), fp.id)) {
                    fp.resetToDefault();
                }
            }
        }
    }

    private static boolean isPrimaryLegacyParam(String paramId) {
        return "amt".equals(paramId)
                || "cutoff".equals(paramId)
                || "drive".equals(paramId)
                || "warmth".equals(paramId)
                || "presence".equals(paramId);
    }

    private static boolean isStage3PrimaryParam(String procId, String paramId) {
        if (procId == null || paramId == null) return false;
        return paramId.equals(primaryParamId(EffectType.byId(procId)));
    }

    /**
     * Pushes per-slot wet/dry mixes and any persisted secondary parameters
     * into the rack. Warmth and Presence each carry their own slot mix into
     * the shared tone processor, so the two halves honour separate wet/dry
     * values whether they run combined or split around another effect.
     */
    private void applySlotExtras(Config cfg) {
        if (cfg == null) return;
        boolean bothToneEnabled = cfg.hasBothToneSlotsEnabled();
        for (DspChain.EffectSlot s : cfg.slots) {
            AudioProcessor p = processorForSlot(s);
            if (p == null) continue;
            if (s.type == EffectType.WARMTH_BODY
                    || s.type == EffectType.VOCAL_PRESENCE) {
                if (p instanceof ProToneProcessor) {
                    if (s.type == EffectType.WARMTH_BODY) {
                        ((ProToneProcessor) p).setWarmthSlotMix(s.wetDry);
                    } else {
                        ((ProToneProcessor) p).setPresenceSlotMix(s.wetDry);
                    }
                }
                if (!bothToneEnabled && s.enabled && s.value > 0) {
                    p.setWetDryMix(s.wetDry);
                }
            } else if (s.type != EffectType.BRICKWALL_LIMITER || s.enabled) {
                // When the Brickwall Limiter slot is unchecked, it may still
                // run as the automatic safety ceiling for upstream gain
                // stages; keep its mix at 100% when disabled so an unchecked
                // slot's mix never weakens safety limiting.
                p.setWetDryMix(s.wetDry);
            }
            if (s.type == EffectType.NOISE_SUPPRESSION
                    && p instanceof NoiseSuppressionProcessor) {
                ((NoiseSuppressionProcessor) p).setNoiseProfile(
                        s.noiseProfile);
            }
            if (s.type == EffectType.SPECTRAL_NOISE_REDUCTION
                    && p instanceof SpectralNoiseReductionProcessor) {
                ((SpectralNoiseReductionProcessor) p).setNoiseProfile(
                        s.noiseProfile);
            }
            if (!s.type.isLegacyStage() || p.getInstanceKey() != null) {
                p.setEnabled(s.enabled);
                if (s.type.isLegacyStage()) {
                    configureLegacySlotProcessor(p, s);
                } else {
                    FxParameter fp = p.getParam(primaryParamId(s.type));
                    if (fp != null) fp.setCurrentRaw(s.value);
                }
            }
            String primaryId = primaryParamId(s.type);
            for (Map.Entry<String, Integer> e : s.extraParams.entrySet()) {
                String key = e.getKey();
                if (isPrimaryLegacyParam(key)) continue;
                if (primaryId != null && primaryId.equals(key)) continue;
                FxParameter fp = p.getParam(key);
                if (fp != null) fp.setCurrentRaw(e.getValue());
            }
            if (s.type.isLegacyStage() && p.getInstanceKey() == null
                    && s.enabled && !s.extraParams.isEmpty()) {
                if (s.type == EffectType.BRICKWALL_LIMITER && p instanceof ProLimiterProcessor) {
                    boolean hasExtra = s.extraParams.getOrDefault("limiter_ceiling", -20) < -25
                            || s.extraParams.getOrDefault("limiter_release", 80) != 80;
                    if (hasExtra) p.setEnabled(true);
                } else {
                    p.setEnabled(true);
                }
            }
            p.prepare(rack.getSampleRate(), channels);
        }
    }

    /** Processor parameter driven by the slot card's main dial. */
    static String primaryParamId(EffectType type) {
        if (type == null) return null;
        switch (type) {
            case NOISE_SUPPRESSION:
            case DE_ESSER:
            case COMPRESSOR:
            case ROOM_GATE:
                return "amt";
            case LOW_CUT_HPF:
                return "cutoff";
            case VOCAL_PRESENCE:
                return "presence";
            case WARMTH_BODY:
                return "warmth";
            case BRICKWALL_LIMITER:
                return "drive";
            case PARAMETRIC_EQ6:
            case GRAPHIC_EQ:
            case FILTER_CURVE_EQ:
                return "out";
            case BASS_TREBLE:
                return "bass";
            case HIGH_PASS_FILTER:
            case LOW_PASS_FILTER:
            case NOTCH_FILTER:
            case CLASSIC_FILTERS:
                return "freq";
            case SHELF_FILTER:
                return "gain";
            // Stage 4 dynamics suite.
            case AMPLIFY:
                return "amp_gain";
            case NORMALIZE:
                return "norm_target";
            case LOUDNESS_NORMALIZATION:
                return "loud_target";
            case DYNAMIC_COMPRESSOR:
                return "dyncomp_thresh";
            case MULTIBAND_COMPRESSOR:
                return "mb_amount";
            case BRICKWALL_LIMITER_STAGE4:
                return "lim_ceiling";
            case NOISE_GATE_EXPANDER:
                return "gate_thresh";
            case DEESSER_SPLIT:
                return "deess_thresh";
            case AUTO_DUCK:
                return "duck_amount";
            // Stage 5 restoration suite.
            case SPECTRAL_NOISE_REDUCTION:
                return "snr_reduction";
            case CLICK_REMOVAL:
                return "click_thresh";
            case CLIP_FIX:
                return "clip_thresh";
            case REPAIR:
                return "repair_order";
            case DE_HUM:
                return "hum_freq";
            case PLOSIVE_SUPPRESSOR:
                return "plosive_sens";
            // Stage 6 spatial / creative suite.
            case FREEVERB_REVERB:
                return "rv_size";
            case MULTI_DELAY:
                return "md_time";
            case ECHO:
                return "echo_time";
            case STEREO_IMAGING:
                return "st_pan";
            case DISTORTION:
                return "dist_drive";
            case PHASER:
                return "ph_mix";
            case CHORUS_FLANGER:
                return "ch_mix";
            case TREMOLO:
                return "tr_depth";
            case WAHWAH:
                return "wah_depth";
            case VOCODER:
                return "vc_pitch";
            // Stage 7 time / utility / generator suite.
            case CHANGE_PITCH:
                return "pitch_semitones";
            case CHANGE_TEMPO:
                return "tempo_percent";
            case CHANGE_SPEED_AND_PITCH:
                return "speed_mult";
            case SLIDING_STRETCH:
                return "slide_init";
            case PAULSTRETCH:
                return "paul_factor";
            case FADE:
                return "fade_len";
            case TIMELINE_UTILITY:
                return "tl_repeats";
            case TRUNCATE_SILENCE:
                return "ts_thresh";
            case SPECTRAL_EDIT:
                return "se_gain";
            case AUDIO_GENERATOR:
                return "gen_amp";
            default:
                return null;
        }
    }

    /**
     * The processor that serves a rack entry.
     *
     * <p>The legacy stages are a fixed chain, so they share one processor
     * each. Every other effect is bound to its own rack entry by instance
     * key, which is what lets the same effect appear in the rack twice.
     */
    static void configureLegacySlotProcessor(AudioProcessor p, EffectSlot s) {
        if (p == null || s == null || s.type == null) return;
        switch (s.type) {
            case LOW_CUT_HPF:
                if (p instanceof ProHpfProcessor) {
                    ((ProHpfProcessor) p).setLegacyState(
                            s.enabled && s.value > 0,
                            Math.max(40, Math.min(160, s.value)));
                }
                break;
            case NOISE_SUPPRESSION:
                if (p instanceof NoiseSuppressionProcessor) {
                    ((NoiseSuppressionProcessor) p).setLegacyAmount(s.value);
                    p.setEnabled(s.enabled && s.value > 0);
                }
                break;
            case ROOM_GATE:
                if (p instanceof ProGateProcessor) {
                    ((ProGateProcessor) p).setLegacyAmount(s.value);
                    p.setEnabled(s.enabled && s.value > 0);
                }
                break;
            case WARMTH_BODY:
                if (p instanceof ProToneProcessor) {
                    ((ProToneProcessor) p).setLegacyAmounts(s.value, 0);
                    ((ProToneProcessor) p).setWarmthSlotMix(s.wetDry);
                    p.setEnabled(s.enabled && s.value > 0);
                }
                break;
            case VOCAL_PRESENCE:
                if (p instanceof ProToneProcessor) {
                    ((ProToneProcessor) p).setLegacyAmounts(0, s.value);
                    ((ProToneProcessor) p).setPresenceSlotMix(s.wetDry);
                    p.setEnabled(s.enabled && s.value > 0);
                }
                break;
            case DE_ESSER:
                if (p instanceof ProDeEsserProcessor) {
                    ((ProDeEsserProcessor) p).setLegacyAmount(s.value);
                    p.setEnabled(s.enabled && s.value > 0);
                }
                break;
            case COMPRESSOR:
                if (p instanceof ProCompressorProcessor) {
                    ((ProCompressorProcessor) p).setLegacyAmount(s.value);
                    p.setEnabled(s.enabled && s.value > 0);
                }
                break;
            case BRICKWALL_LIMITER:
                if (p instanceof ProLimiterProcessor) {
                    ((ProLimiterProcessor) p).setLegacyState(s.value, false);
                    boolean hasExtra = s.extraParams.getOrDefault("limiter_ceiling", -20) < -25
                            || s.extraParams.getOrDefault("limiter_release", 80) != 80;
                    p.setEnabled(s.enabled && (s.value > 0 || hasExtra));
                }
                break;
            default:
                break;
        }
    }

    private AudioProcessor processorForSlot(EffectSlot slot) {
        if (slot == null || slot.type == null) return null;
        EffectType type = slot.type;
        String key = slotInstanceKey(slot);
        int instIdx = rack.indexOfInstance(key, null);
        if (instIdx >= 0) return rack.getProcessor(instIdx);
        switch (type) {
            case LOW_CUT_HPF:
                return rack.getProcessor(rack.indexOf("hpf"));
            case NOISE_SUPPRESSION:
                return rack.getProcessor(rack.indexOf("noise"));
            case ROOM_GATE:
                return rack.getProcessor(rack.indexOf("gate"));
            case DE_ESSER:
                return rack.getProcessor(rack.indexOf("deess"));
            case COMPRESSOR:
                return rack.getProcessor(rack.indexOf("comp"));
            case BRICKWALL_LIMITER:
                return rack.getProcessor(rack.indexOf("limiter"));
            case WARMTH_BODY:
            case VOCAL_PRESENCE:
                return rack.getProcessor(rack.indexOf("tone"));
            default: {
                String pid = FxRackChain.processorIdForSlotType(type);
                if (pid == null) return null;
                int idx = rack.indexOfInstance(key, pid);
                return idx >= 0 ? rack.getProcessor(idx) : null;
            }
        }
    }

    public boolean isActive() {
        return rack.isActive();
    }

    public void reset() {
        synchronized (rack) {
            rack.reset();
        }
    }

    /** Total algorithmic latency (frames) of the active rack. */
    public int getLatencyFrames() {
        synchronized (rack) {
            return rack.getLatencyFrames();
        }
    }

    /**
     * The catalog category an effect belongs to. Derived from the
     * registered processor so the "+ Add Effect" dialog can group the whole
     * catalog without a second hand-maintained table.
     */
    public static FxCategory categoryOf(EffectType type) {
        if (type == null) return FxCategory.EQUALIZER;
        AudioProcessor p = FxRackChain.getPrototypeProcessor(type.id);
        if (p != null) return p.getCategory();
        // Legacy stages share a handful of processors.
        switch (type) {
            case NOISE_SUPPRESSION:
            case ROOM_GATE:
            case DE_ESSER:
                return FxCategory.RESTORATION;
            case COMPRESSOR:
            case BRICKWALL_LIMITER:
                return FxCategory.DYNAMICS;
            case LOW_CUT_HPF:
            case VOCAL_PRESENCE:
            case WARMTH_BODY:
                return FxCategory.EQUALIZER;
            default:
                return FxCategory.EQUALIZER;
        }
    }

    /** Longest tail (frames) reported by any enabled processor. */
    public int getTailFrames() {
        synchronized (rack) {
            return rack.getTailFrames();
        }
    }

    /**
     * Runs the two-pass analysis hook on every enabled processor so the
     * level tools can measure the exact range that is about to be rendered.
     */
    public void prepareOffline(File raw, long startFrame, long endFrame,
                               int sampleRate, int channels) throws Exception {
        synchronized (rack) {
            rack.prepareOffline(raw, startFrame, endFrame, sampleRate, channels);
        }
    }

    /** The first enabled processor that renders its region offline. */
    public AudioProcessor findOfflineProcessor() {
        synchronized (rack) {
            for (AudioProcessor p : rack.processors()) {
                if (!p.isEnabled()) continue;
                if (!p.isOfflineOnly()) continue;
                if (!p.isAudible() || p.getWetDryMix() <= 0.001f) continue;
                return p;
            }
            return null;
        }
    }

    /** Every enabled processor that renders its region offline, in order. */
    public java.util.List<AudioProcessor> offlineProcessors() {
        synchronized (rack) {
            java.util.List<AudioProcessor> out = new java.util.ArrayList<>();
            for (AudioProcessor p : rack.processors()) {
                if (!p.isEnabled() || !p.isOfflineOnly()
                        || !p.isAudible() || p.getWetDryMix() <= 0.001f) continue;
                out.add(p);
            }
            return out;
        }
    }

    /** True when the rack still has processors that run in place. */
    public boolean hasInPlaceProcessors() {
        synchronized (rack) {
            for (AudioProcessor p : rack.processors()) {
                if (!p.isEnabled() || p.isOfflineOnly()) continue;
                if (p.isAudible()) return true;
            }
            return false;
        }
    }

    /**
     * Disables every offline processor so the remaining chain can be applied
     * in place over a region that an offline effect already rewrote.
     */
    public void clearOfflineProcessors() {
        synchronized (rack) {
            for (AudioProcessor p : rack.processors()) {
                if (p.isOfflineOnly()) p.setEnabled(false);
            }
        }
    }

    public void setSampleRate(int sampleRate) {
        synchronized (rack) {
            rack.setSampleRate(sampleRate);
        }
    }

    public void processInPlace(float[] buf, int frames) {
        synchronized (rack) {
            rack.processInPlace(buf, frames);
        }
    }

    /**
     * Renders an entire region through both offline processors (such as
     * Change Speed and Pitch, Change Tempo, Change Pitch, Audio Generator,
     * Fade, Timeline Utility, Truncate Silence, Paulstretch, Sliding Stretch)
     * and the in-place processor chain in rack order, returning the processed
     * interleaved buffer.
     */
    /**
     * Chunked file-to-file region renderer: runs all active offline processors
     * and in-place processors over {@code [startFrame, endFrame)} of {@code raw},
     * writing the resulting 32-bit float WAV region into {@code outRegionWav}
     * without allocating full-take arrays in RAM.
     *
     * @return the number of output frames written to {@code outRegionWav}, or -1
     *         on failure.
     */
    public long renderRegionToFile(File raw, long startFrame, long endFrame,
                                   int sampleRate, File outRegionWav)
            throws Exception {
        if (raw == null || !raw.exists() || outRegionWav == null) return -1L;
        FormatConverter.WavInfo info = FormatConverter.readFloatWav(raw);
        int ch = Math.max(1, info.channels);
        int sr = sampleRate > 0 ? sampleRate : info.sampleRate;
        setSampleRate(sr);
        long totalFrames = info.dataBytes / 4L / ch;
        startFrame = Math.max(0L, Math.min(totalFrames, startFrame));
        endFrame = Math.max(startFrame, Math.min(totalFrames, endFrame));
        long curFrames = endFrame - startFrame;
        if (curFrames <= 0) return -1L;

        java.util.List<AudioProcessor> offProcs = offlineProcessors();
        File curIn = raw;
        long curStart = startFrame;
        long curEnd = endFrame;
        File tempPrev = null;

        try {
            for (int i = 0; i < offProcs.size(); i++) {
                AudioProcessor proc = offProcs.get(i);
                float mix = proc.getWetDryMix();
                if (mix <= 0.001f) continue;
                boolean isLastOffline = (i == offProcs.size() - 1);
                File stepOut = isLastOffline
                        ? outRegionWav
                        : (outRegionWav.getParentFile() != null
                                ? File.createTempFile("takeone_fxstep_", ".wav",
                                        outRegionWav.getParentFile())
                                : File.createTempFile("takeone_fxstep_", ".wav"));
                long written = proc.processOfflineRangeToFile(
                        curIn, curStart, curEnd, stepOut, sr, ch);
                if (tempPrev != null && tempPrev.exists()) {
                    // noinspection ResultOfMethodCallIgnored
                    tempPrev.delete();
                    tempPrev = null;
                }
                if (written <= 0) {
                    if (stepOut != outRegionWav && stepOut.exists()) {
                        // noinspection ResultOfMethodCallIgnored
                        stepOut.delete();
                    }
                    return -1L;
                }
                curIn = stepOut;
                curStart = 0L;
                curEnd = written;
                curFrames = written;
                if (stepOut != outRegionWav) {
                    tempPrev = stepOut;
                }
            }

            if (curIn != outRegionWav) {
                // No audible offline processors ran; stream-copy [startFrame, endFrame) to outRegionWav
                long frameBytes = ch * 4L;
                long copyBytes = curFrames * frameBytes;
                byte[] copyBuf = new byte[65536];
                try (java.io.RandomAccessFile inRaf = new java.io.RandomAccessFile(raw, "r");
                     java.io.RandomAccessFile outRaf = new java.io.RandomAccessFile(outRegionWav, "rw")) {
                    outRaf.setLength(0);
                    outRaf.write(Dsp.wavFloatHeader(ch, sr, copyBytes));
                    inRaf.seek(info.dataStart + startFrame * frameBytes);
                    long left = copyBytes;
                    while (left > 0) {
                        int want = (int) Math.min((long) copyBuf.length, left);
                        int n = inRaf.read(copyBuf, 0, want);
                        if (n <= 0) break;
                        outRaf.write(copyBuf, 0, n);
                        left -= n;
                    }
                }
            }

            if (hasInPlaceProcessors() && curFrames > 0) {
                reset();
                prepareOffline(outRegionWav, 0L, curFrames, sr, ch);
                int lat = Math.max(0, getLatencyFrames());
                int chunk = AudioProcessor.DEFAULT_DSP_CHUNK_FRAMES;
                byte[] rawBuf = new byte[chunk * ch * 4];
                float[] block = new float[chunk * ch];
                java.nio.ByteBuffer bb = java.nio.ByteBuffer.wrap(rawBuf)
                        .order(java.nio.ByteOrder.LITTLE_ENDIAN);
                long frameBytes = ch * 4L;
                try (java.io.RandomAccessFile raf =
                             new java.io.RandomAccessFile(outRegionWav, "rw")) {
                    // Prime the chain for the full reported latency (zero-padding
                    // past curFrames when the region is shorter than lat) so its
                    // latency is consumed here instead of being written back as
                    // leading silence.
                    long primePos = 0L;
                    while (primePos < lat) {
                        int n = (int) Math.min((long) chunk, (long) lat - primePos);
                        int fromFile = (int) Math.max(0L,
                                Math.min((long) n, curFrames - primePos));
                        if (fromFile > 0) {
                            raf.seek(44L + primePos * frameBytes);
                            raf.readFully(rawBuf, 0, fromFile * ch * 4);
                            bb.clear();
                            bb.limit(fromFile * ch * 4);
                            bb.asFloatBuffer().get(block, 0, fromFile * ch);
                        }
                        if (fromFile < n) {
                            java.util.Arrays.fill(block, fromFile * ch, n * ch, 0f);
                        }
                        processInPlace(block, n);
                        primePos += n;
                    }

                    long off = 0L;
                    while (off < curFrames) {
                        int n = (int) Math.min((long) chunk, curFrames - off);
                        long inStart = off + lat;
                        int fromFile = (int) Math.max(0L,
                                Math.min((long) n, curFrames - inStart));
                        if (fromFile > 0) {
                            raf.seek(44L + inStart * frameBytes);
                            raf.readFully(rawBuf, 0, fromFile * ch * 4);
                            bb.clear();
                            bb.limit(fromFile * ch * 4);
                            bb.asFloatBuffer().get(block, 0, fromFile * ch);
                        }
                        java.util.Arrays.fill(block, fromFile * ch,
                                n * ch, 0f);
                        processInPlace(block, n);
                        bb.clear();
                        bb.asFloatBuffer().put(block, 0, n * ch);
                        raf.seek(44L + off * frameBytes);
                        raf.write(rawBuf, 0, n * ch * 4);
                        off += n;
                    }
                }
            }
            return curFrames;
        } finally {
            if (tempPrev != null && tempPrev.exists()) {
                // noinspection ResultOfMethodCallIgnored
                tempPrev.delete();
            }
        }
    }

    public float[] renderRegionOfflineAndInPlace(File raw, long startFrame,
                                                 long endFrame, int sampleRate)
            throws Exception {
        if (raw == null || !raw.exists()) return null;
        if (sampleRate > 0) setSampleRate(sampleRate);
        if (endFrame - startFrame > AudioProcessor.MAX_IN_MEMORY_OFFLINE_FRAMES) {
            File tmp = raw.getParentFile() != null
                    ? File.createTempFile("takeone_offline_region_", ".wav",
                            raw.getParentFile())
                    : File.createTempFile("takeone_offline_region_", ".wav");
            try {
                long outFrames = renderRegionToFile(
                        raw, startFrame, endFrame, sampleRate, tmp);
                if (outFrames <= 0) return new float[0];
                long capFrames = Math.min(outFrames,
                        AudioProcessor.MAX_IN_MEMORY_OFFLINE_FRAMES * 4L);
                return EditEngine.readFloatSelection(tmp, 0L, capFrames);
            } finally {
                if (tmp.exists()) {
                    // noinspection ResultOfMethodCallIgnored
                    tmp.delete();
                }
            }
        }
        float[] buf = EditEngine.readFloatSelection(raw, startFrame, endFrame);
        if (buf == null || buf.length == 0) return buf;
        int curFrames = buf.length / Math.max(1, channels);
        for (AudioProcessor proc : offlineProcessors()) {
            float mix = proc.getWetDryMix();
            if (mix <= 0.001f) continue;
            proc.prepare(sampleRate, channels);
            float[] next = proc.processOfflineRegion(buf, curFrames, channels);
            if (next != null && next.length > 0) {
                if (mix < 0.999f) {
                    float dryWeight = 1f - mix;
                    int common = Math.min(buf.length, next.length);
                    for (int i = 0; i < common; i++) {
                        next[i] = buf[i] * dryWeight + next[i] * mix;
                    }
                    for (int i = common; i < next.length; i++) {
                        next[i] *= mix;
                    }
                }
                buf = next;
                curFrames = buf.length / Math.max(1, channels);
            }
        }
        if (hasInPlaceProcessors() && curFrames > 0) {
            reset();
            // Do not pre-scan the raw file if an offline processor (such as
            // Audio Generator or Fade) already replaced the in-memory buffer;
            // level tools will measure the actual in-memory buffer on first pass.
            if (offlineProcessors().isEmpty()) {
                prepareOffline(raw, startFrame, endFrame, sampleRate, channels);
            }
            int ch = Math.max(1, channels);
            int lat = Math.max(0, getLatencyFrames());
            int chunk = 4096;
            float[] block = new float[chunk * ch];
            if (lat > 0) {
                int primePos = 0;
                while (primePos < lat) {
                    int n = Math.min(chunk, lat - primePos);
                    int fromBuf = Math.max(0, Math.min(n, curFrames - primePos));
                    if (fromBuf > 0) {
                        System.arraycopy(buf, primePos * ch, block, 0, fromBuf * ch);
                    }
                    if (fromBuf < n) {
                        java.util.Arrays.fill(block, fromBuf * ch, n * ch, 0f);
                    }
                    processInPlace(block, n);
                    primePos += n;
                }
                int off = 0;
                while (off < curFrames) {
                    int n = Math.min(chunk, curFrames - off);
                    int inStart = off + lat;
                    int fromBuf = Math.max(0, Math.min(n, curFrames - inStart));
                    if (fromBuf > 0) {
                        System.arraycopy(buf, inStart * ch, block, 0, fromBuf * ch);
                    }
                    if (fromBuf < n) {
                        java.util.Arrays.fill(block, fromBuf * ch, n * ch, 0f);
                    }
                    processInPlace(block, n);
                    System.arraycopy(block, 0, buf, off * ch, n * ch);
                    off += n;
                }
            } else {
                for (int off = 0; off < curFrames; off += chunk) {
                    int n = Math.min(chunk, curFrames - off);
                    System.arraycopy(buf, off * ch, block, 0, n * ch);
                    processInPlace(block, n);
                    System.arraycopy(block, 0, buf, off * ch, n * ch);
                }
            }
        }
        return buf;
    }

    public static float fastLinToDb(float x) {
        if (x <= 1e-7f) return -140.0f;
        int bits = Float.floatToRawIntBits(x);
        int exp = ((bits >>> 23) & 0xFF) - 127;
        float m = Float.intBitsToFloat((bits & 0x007FFFFF) | 0x3F800000);
        float log2m = -0.34484843f * m * m + 2.02466578f * m - 1.67487759f;
        return (exp + log2m) * 6.0205999f;
    }

    public static float fastDbToLin(float db) {
        if (db <= -140.0f) return 0.0f;
        if (db > 36.0f) db = 36.0f;
        float p = db * 0.16609640f;
        int exp = (int) Math.floor(p);
        float f = p - exp;
        float mant = 0.33971f * f * f + 0.66029f * f + 1.0f;
        int bits = Float.floatToRawIntBits(mant);
        bits += (exp << 23);
        return Float.intBitsToFloat(bits);
    }
}
