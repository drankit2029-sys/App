package com.takeone.studio;

import android.content.Context;

import androidx.annotation.StringRes;

import java.text.DecimalFormatSymbols;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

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

    private static final Map<String, Integer> NAME_RES_MAP = new HashMap<>();
    private static final Map<String, Integer> ENUM_LABEL_RES_MAP = new HashMap<>();
    private static final Map<String, Integer> UNIT_RES_MAP = new HashMap<>();

    static {
        NAME_RES_MAP.put("Action", R.string.fx_param_action);
        NAME_RES_MAP.put("Allow Clipping", R.string.fx_param_allow_clipping);
        NAME_RES_MAP.put("Amplification", R.string.fx_param_amplification);
        NAME_RES_MAP.put("Amplitude", R.string.fx_param_amplitude);
        NAME_RES_MAP.put("Asymmetry / DC", R.string.fx_param_asymmetry_dc);
        NAME_RES_MAP.put("Attack", R.string.fx_param_attack);
        NAME_RES_MAP.put("Auto Make-Up", R.string.fx_param_auto_make_up);
        NAME_RES_MAP.put("Auto-Wah Env", R.string.fx_param_auto_wah_env);
        NAME_RES_MAP.put("BPM From", R.string.fx_param_bpm_from);
        NAME_RES_MAP.put("BPM To", R.string.fx_param_bpm_to);
        NAME_RES_MAP.put("Band 2 Freq", R.string.fx_param_band_2_freq);
        NAME_RES_MAP.put("Band 2 Gain", R.string.fx_param_band_2_gain);
        NAME_RES_MAP.put("Band 2 Q", R.string.fx_param_band_2_q);
        NAME_RES_MAP.put("Band 2 Type", R.string.fx_param_band_2_type);
        NAME_RES_MAP.put("Band 3 Freq", R.string.fx_param_band_3_freq);
        NAME_RES_MAP.put("Band 3 Gain", R.string.fx_param_band_3_gain);
        NAME_RES_MAP.put("Band 3 Q", R.string.fx_param_band_3_q);
        NAME_RES_MAP.put("Band 4 Freq", R.string.fx_param_band_4_freq);
        NAME_RES_MAP.put("Band 4 Gain", R.string.fx_param_band_4_gain);
        NAME_RES_MAP.put("Band 4 Q", R.string.fx_param_band_4_q);
        NAME_RES_MAP.put("Band 5 Freq", R.string.fx_param_band_5_freq);
        NAME_RES_MAP.put("Band 5 Gain", R.string.fx_param_band_5_gain);
        NAME_RES_MAP.put("Band 5 Q", R.string.fx_param_band_5_q);
        NAME_RES_MAP.put("Band 5 Type", R.string.fx_param_band_5_type);
        NAME_RES_MAP.put("Bandwidth", R.string.fx_param_bandwidth);
        NAME_RES_MAP.put("Bandwidth Q", R.string.fx_param_bandwidth_q);
        NAME_RES_MAP.put("Base Delay", R.string.fx_param_base_delay);
        NAME_RES_MAP.put("Base Frequency", R.string.fx_param_base_frequency);
        NAME_RES_MAP.put("Bass (250 Hz)", R.string.fx_param_bass_250_hz);
        NAME_RES_MAP.put("Breath Attenuation", R.string.fx_param_breath_attenuation);
        NAME_RES_MAP.put("Carrier Pitch", R.string.fx_param_carrier_pitch);
        NAME_RES_MAP.put("Carrier Type", R.string.fx_param_carrier_type);
        NAME_RES_MAP.put("Ceiling", R.string.fx_param_ceiling);
        NAME_RES_MAP.put("Center Freq", R.string.fx_param_center_freq);
        NAME_RES_MAP.put("Cents", R.string.fx_param_cents);
        NAME_RES_MAP.put("Channel Mode", R.string.fx_param_channel_mode);
        NAME_RES_MAP.put("Clipping Level", R.string.fx_param_clipping_level);
        NAME_RES_MAP.put("Clipping Threshold", R.string.fx_param_clipping_threshold);
        NAME_RES_MAP.put("Compress To", R.string.fx_param_compress_to);
        NAME_RES_MAP.put("Compression", R.string.fx_param_compression);
        NAME_RES_MAP.put("Corner Freq", R.string.fx_param_corner_freq);
        NAME_RES_MAP.put("Curve Parameter", R.string.fx_param_curve_parameter);
        NAME_RES_MAP.put("Curve Shape", R.string.fx_param_curve_shape);
        NAME_RES_MAP.put("Curve Type", R.string.fx_param_curve_type);
        NAME_RES_MAP.put("Cutoff", R.string.fx_param_cutoff);
        NAME_RES_MAP.put("DTMF Sequence", R.string.fx_param_dtmf_sequence);
        NAME_RES_MAP.put("Decay Factor", R.string.fx_param_decay_factor);
        NAME_RES_MAP.put("Delay Time", R.string.fx_param_delay_time);
        NAME_RES_MAP.put("Delay Type", R.string.fx_param_delay_type);
        NAME_RES_MAP.put("Depth", R.string.fx_param_depth);
        NAME_RES_MAP.put("Detector", R.string.fx_param_detector);
        NAME_RES_MAP.put("Drive", R.string.fx_param_drive);
        NAME_RES_MAP.put("Dry Gain", R.string.fx_param_dry_gain);
        NAME_RES_MAP.put("Dry/Wet", R.string.fx_param_dry_wet);
        NAME_RES_MAP.put("Dual Mono", R.string.fx_param_dual_mono);
        NAME_RES_MAP.put("Duck Amount", R.string.fx_param_duck_amount);
        NAME_RES_MAP.put("Duration", R.string.fx_param_duration);
        NAME_RES_MAP.put("Echo Count", R.string.fx_param_echo_count);
        NAME_RES_MAP.put("End Frequency", R.string.fx_param_end_frequency);
        NAME_RES_MAP.put("End Gain", R.string.fx_param_end_gain);
        NAME_RES_MAP.put("Envelope Speed", R.string.fx_param_envelope_speed);
        NAME_RES_MAP.put("Fade Down", R.string.fx_param_fade_down);
        NAME_RES_MAP.put("Fade Up", R.string.fx_param_fade_up);
        NAME_RES_MAP.put("Feedback", R.string.fx_param_feedback);
        NAME_RES_MAP.put("Final Pitch Shift", R.string.fx_param_final_pitch_shift);
        NAME_RES_MAP.put("Final Tempo Change", R.string.fx_param_final_tempo_change);
        NAME_RES_MAP.put("Freq Offset", R.string.fx_param_freq_offset);
        NAME_RES_MAP.put("Freq Smoothing", R.string.fx_param_freq_smoothing);
        NAME_RES_MAP.put("Frequency", R.string.fx_param_frequency);
        NAME_RES_MAP.put("Gain", R.string.fx_param_gain);
        NAME_RES_MAP.put("Generator", R.string.fx_param_generator);
        NAME_RES_MAP.put("HF Damping", R.string.fx_param_hf_damping);
        NAME_RES_MAP.put("Harmonics", R.string.fx_param_harmonics);
        NAME_RES_MAP.put("High Crossover", R.string.fx_param_high_crossover);
        NAME_RES_MAP.put("High Frequency", R.string.fx_param_high_frequency);
        NAME_RES_MAP.put("High Ratio", R.string.fx_param_high_ratio);
        NAME_RES_MAP.put("High Threshold", R.string.fx_param_high_threshold);
        NAME_RES_MAP.put("High-Cut Freq", R.string.fx_param_high_cut_freq);
        NAME_RES_MAP.put("High-Cut Slope", R.string.fx_param_high_cut_slope);
        NAME_RES_MAP.put("High-Quality Speech Mode", R.string.fx_param_high_quality_speech_mode);
        NAME_RES_MAP.put("Hold", R.string.fx_param_hold);
        NAME_RES_MAP.put("Hysteresis", R.string.fx_param_hysteresis);
        NAME_RES_MAP.put("Initial Pitch Shift", R.string.fx_param_initial_pitch_shift);
        NAME_RES_MAP.put("Initial Tempo Change", R.string.fx_param_initial_tempo_change);
        NAME_RES_MAP.put("Input Gain", R.string.fx_param_input_gain);
        NAME_RES_MAP.put("Intensity", R.string.fx_param_intensity);
        NAME_RES_MAP.put("Knee", R.string.fx_param_knee);
        NAME_RES_MAP.put("Knee Width", R.string.fx_param_knee_width);
        NAME_RES_MAP.put("LFO Rate", R.string.fx_param_lfo_rate);
        NAME_RES_MAP.put("Layout", R.string.fx_param_layout);
        NAME_RES_MAP.put("Length", R.string.fx_param_length);
        NAME_RES_MAP.put("Level / Echo", R.string.fx_param_level_echo);
        NAME_RES_MAP.put("Link Bass & Treble", R.string.fx_param_link_bass_and_treble);
        NAME_RES_MAP.put("Low Crossover", R.string.fx_param_low_crossover);
        NAME_RES_MAP.put("Low Frequency", R.string.fx_param_low_frequency);
        NAME_RES_MAP.put("Low Ratio", R.string.fx_param_low_ratio);
        NAME_RES_MAP.put("Low Threshold", R.string.fx_param_low_threshold);
        NAME_RES_MAP.put("Low-Cut Freq", R.string.fx_param_low_cut_freq);
        NAME_RES_MAP.put("Low-Cut Slope", R.string.fx_param_low_cut_slope);
        NAME_RES_MAP.put("Make-Up Gain", R.string.fx_param_make_up_gain);
        NAME_RES_MAP.put("Max Pause", R.string.fx_param_max_pause);
        NAME_RES_MAP.put("Max Reduction", R.string.fx_param_max_reduction);
        NAME_RES_MAP.put("Max Repair Length", R.string.fx_param_max_repair_length);
        NAME_RES_MAP.put("Max Spike Width", R.string.fx_param_max_spike_width);
        NAME_RES_MAP.put("Mid Ratio", R.string.fx_param_mid_ratio);
        NAME_RES_MAP.put("Mid Threshold", R.string.fx_param_mid_threshold);
        NAME_RES_MAP.put("Mid-Fade Boost", R.string.fx_param_mid_fade_boost);
        NAME_RES_MAP.put("Minimum Silence", R.string.fx_param_minimum_silence);
        NAME_RES_MAP.put("Mod Depth", R.string.fx_param_mod_depth);
        NAME_RES_MAP.put("Mode", R.string.fx_param_mode);
        NAME_RES_MAP.put("New Peak Amplitude", R.string.fx_param_new_peak_amplitude);
        NAME_RES_MAP.put("Noise Floor", R.string.fx_param_noise_floor);
        NAME_RES_MAP.put("Noise Mix", R.string.fx_param_noise_mix);
        NAME_RES_MAP.put("Noise Reduction", R.string.fx_param_noise_reduction);
        NAME_RES_MAP.put("Normalize Peak Amplitude", R.string.fx_param_normalize_peak_amplitude);
        NAME_RES_MAP.put("Normalize Stereo Channels Independently", R.string.fx_param_normalize_stereo_channels_independently);
        NAME_RES_MAP.put("Normalize to RMS instead of Peak", R.string.fx_param_normalize_to_rms_instead_of_peak);
        NAME_RES_MAP.put("Notch Q", R.string.fx_param_notch_q);
        NAME_RES_MAP.put("Number of Repeats", R.string.fx_param_number_of_repeats);
        NAME_RES_MAP.put("Order", R.string.fx_param_order);
        NAME_RES_MAP.put("Output", R.string.fx_param_output);
        NAME_RES_MAP.put("Output Gain", R.string.fx_param_output_gain);
        NAME_RES_MAP.put("Overall Amount", R.string.fx_param_overall_amount);
        NAME_RES_MAP.put("Oversampling", R.string.fx_param_oversampling);
        NAME_RES_MAP.put("Pan (L ↔ R)", R.string.fx_param_pan_l_lr_r);
        NAME_RES_MAP.put("Passband", R.string.fx_param_passband);
        NAME_RES_MAP.put("Percent Change", R.string.fx_param_percent_change);
        NAME_RES_MAP.put("Plosive Corner", R.string.fx_param_plosive_corner);
        NAME_RES_MAP.put("Plosive Cut Sensitivity", R.string.fx_param_plosive_cut_sensitivity);
        NAME_RES_MAP.put("Points", R.string.fx_param_points);
        NAME_RES_MAP.put("Post Tone LP", R.string.fx_param_post_tone_lp);
        NAME_RES_MAP.put("Pre-Delay", R.string.fx_param_pre_delay);
        NAME_RES_MAP.put("Precision", R.string.fx_param_precision);
        NAME_RES_MAP.put("Prediction Order", R.string.fx_param_prediction_order);
        NAME_RES_MAP.put("Presence", R.string.fx_param_presence);
        NAME_RES_MAP.put("Presence Corner", R.string.fx_param_presence_corner);
        NAME_RES_MAP.put("Preserve Formants", R.string.fx_param_preserve_formants);
        NAME_RES_MAP.put("Prototype", R.string.fx_param_prototype);
        NAME_RES_MAP.put("Q", R.string.fx_param_q);
        NAME_RES_MAP.put("Quick Pick", R.string.fx_param_quick_pick);
        NAME_RES_MAP.put("Range", R.string.fx_param_range);
        NAME_RES_MAP.put("Range / Floor", R.string.fx_param_range_floor);
        NAME_RES_MAP.put("Rate", R.string.fx_param_rate);
        NAME_RES_MAP.put("Ratio", R.string.fx_param_ratio);
        NAME_RES_MAP.put("Reduction", R.string.fx_param_reduction);
        NAME_RES_MAP.put("Release", R.string.fx_param_release);
        NAME_RES_MAP.put("Remove DC Offset", R.string.fx_param_remove_dc_offset);
        NAME_RES_MAP.put("Resonance (Q)", R.string.fx_param_resonance_q);
        NAME_RES_MAP.put("Restore Headroom", R.string.fx_param_restore_headroom);
        NAME_RES_MAP.put("Reverberance", R.string.fx_param_reverberance);
        NAME_RES_MAP.put("Ripple", R.string.fx_param_ripple);
        NAME_RES_MAP.put("Roll-Off", R.string.fx_param_roll_off);
        NAME_RES_MAP.put("Room Size", R.string.fx_param_room_size);
        NAME_RES_MAP.put("Semitones", R.string.fx_param_semitones);
        NAME_RES_MAP.put("Sensitivity", R.string.fx_param_sensitivity);
        NAME_RES_MAP.put("Shelf Gain", R.string.fx_param_shelf_gain);
        NAME_RES_MAP.put("Shelf Type", R.string.fx_param_shelf_type);
        NAME_RES_MAP.put("Sidechain HPF", R.string.fx_param_sidechain_hpf);
        NAME_RES_MAP.put("Slope", R.string.fx_param_slope);
        NAME_RES_MAP.put("Slope S", R.string.fx_param_slope_s);
        NAME_RES_MAP.put("Smoothing", R.string.fx_param_smoothing);
        NAME_RES_MAP.put("Soft-Clip Knee", R.string.fx_param_soft_clip_knee);
        NAME_RES_MAP.put("Speed Multiplier", R.string.fx_param_speed_multiplier);
        NAME_RES_MAP.put("Stages", R.string.fx_param_stages);
        NAME_RES_MAP.put("Start Frequency", R.string.fx_param_start_frequency);
        NAME_RES_MAP.put("Start Gain", R.string.fx_param_start_gain);
        NAME_RES_MAP.put("Starting / Stereo Phase", R.string.fx_param_starting_stereo_phase);
        NAME_RES_MAP.put("Stereo Phase", R.string.fx_param_stereo_phase);
        NAME_RES_MAP.put("Stereo Width", R.string.fx_param_stereo_width);
        NAME_RES_MAP.put("Stretch Factor", R.string.fx_param_stretch_factor);
        NAME_RES_MAP.put("Target Loudness", R.string.fx_param_target_loudness);
        NAME_RES_MAP.put("Target Peak", R.string.fx_param_target_peak);
        NAME_RES_MAP.put("Tempo", R.string.fx_param_tempo);
        NAME_RES_MAP.put("Threshold", R.string.fx_param_threshold);
        NAME_RES_MAP.put("Time Change / Echo", R.string.fx_param_time_change_echo);
        NAME_RES_MAP.put("Time Resolution", R.string.fx_param_time_resolution);
        NAME_RES_MAP.put("Tone High", R.string.fx_param_tone_high);
        NAME_RES_MAP.put("Tone Low", R.string.fx_param_tone_low);
        NAME_RES_MAP.put("Treble (3.5 kHz)", R.string.fx_param_treble_3_5_khz);
        NAME_RES_MAP.put("True-Peak Ceiling", R.string.fx_param_true_peak_ceiling);
        NAME_RES_MAP.put("Truncate To", R.string.fx_param_truncate_to);
        NAME_RES_MAP.put("Type", R.string.fx_param_type);
        NAME_RES_MAP.put("Upward Compression", R.string.fx_param_upward_compression);
        NAME_RES_MAP.put("Vocoder Bands", R.string.fx_param_vocoder_bands);
        NAME_RES_MAP.put("Volume", R.string.fx_param_volume);
        NAME_RES_MAP.put("Warmth", R.string.fx_param_warmth);
        NAME_RES_MAP.put("Warmth Corner", R.string.fx_param_warmth_corner);
        NAME_RES_MAP.put("Waveform", R.string.fx_param_waveform);
        NAME_RES_MAP.put("Wet Gain", R.string.fx_param_wet_gain);
        NAME_RES_MAP.put("Wet Only", R.string.fx_param_wet_only);
        NAME_RES_MAP.put("Wet/Dry Mix", R.string.fx_param_wet_dry_mix);
        ENUM_LABEL_RES_MAP.put("10 bands (ISO)", R.string.fx_enum_n_10_bands_iso);
        ENUM_LABEL_RES_MAP.put("1024", R.string.fx_enum_n_1024);
        ENUM_LABEL_RES_MAP.put("12 dB/oct", R.string.fx_enum_n_12_db_oct);
        ENUM_LABEL_RES_MAP.put("18 dB/oct", R.string.fx_enum_n_18_db_oct);
        ENUM_LABEL_RES_MAP.put("1x (Off)", R.string.fx_enum_n_1x_off);
        ENUM_LABEL_RES_MAP.put("2048", R.string.fx_enum_n_2048);
        ENUM_LABEL_RES_MAP.put("24 dB/oct", R.string.fx_enum_n_24_db_oct);
        ENUM_LABEL_RES_MAP.put("2x", R.string.fx_enum_n_2x);
        ENUM_LABEL_RES_MAP.put("31 bands (1/3 oct)", R.string.fx_enum_n_31_bands_1_3_oct);
        ENUM_LABEL_RES_MAP.put("36 dB/oct", R.string.fx_enum_n_36_db_oct);
        ENUM_LABEL_RES_MAP.put("4096", R.string.fx_enum_n_4096);
        ENUM_LABEL_RES_MAP.put("48 dB/oct", R.string.fx_enum_n_48_db_oct);
        ENUM_LABEL_RES_MAP.put("4x", R.string.fx_enum_n_4x);
        ENUM_LABEL_RES_MAP.put("50 Hz hum", R.string.fx_enum_n_50_hz_hum);
        ENUM_LABEL_RES_MAP.put("6 dB/oct", R.string.fx_enum_n_6_db_oct);
        ENUM_LABEL_RES_MAP.put("60 Hz hum", R.string.fx_enum_n_60_hz_hum);
        ENUM_LABEL_RES_MAP.put("Adjustable Fade", R.string.fx_enum_adjustable_fade);
        ENUM_LABEL_RES_MAP.put("Bell", R.string.fx_enum_bell);
        ENUM_LABEL_RES_MAP.put("Bessel", R.string.fx_enum_bessel);
        ENUM_LABEL_RES_MAP.put("Bouncing Ball", R.string.fx_enum_bouncing_ball);
        ENUM_LABEL_RES_MAP.put("Broadband", R.string.fx_enum_broadband);
        ENUM_LABEL_RES_MAP.put("Butterworth", R.string.fx_enum_butterworth);
        ENUM_LABEL_RES_MAP.put("Chebyshev I", R.string.fx_enum_chebyshev_i);
        ENUM_LABEL_RES_MAP.put("Chebyshev II", R.string.fx_enum_chebyshev_ii);
        ENUM_LABEL_RES_MAP.put("Chorus", R.string.fx_enum_chorus);
        ENUM_LABEL_RES_MAP.put("Compress Excess Silence", R.string.fx_enum_compress_excess_silence);
        ENUM_LABEL_RES_MAP.put("Cosine", R.string.fx_enum_cosine);
        ENUM_LABEL_RES_MAP.put("Cubic Waveshaper", R.string.fx_enum_cubic_waveshaper);
        ENUM_LABEL_RES_MAP.put("Custom", R.string.fx_enum_custom);
        ENUM_LABEL_RES_MAP.put("DTMF", R.string.fx_enum_dtmf);
        ENUM_LABEL_RES_MAP.put("Doubler (ADT)", R.string.fx_enum_doubler_adt);
        ENUM_LABEL_RES_MAP.put("Even Harmonics (Tube)", R.string.fx_enum_even_harmonics_tube);
        ENUM_LABEL_RES_MAP.put("Expand & Compress", R.string.fx_enum_expand_and_compress);
        ENUM_LABEL_RES_MAP.put("Expander", R.string.fx_enum_expander);
        ENUM_LABEL_RES_MAP.put("Exponential", R.string.fx_enum_exponential);
        ENUM_LABEL_RES_MAP.put("Fade In", R.string.fx_enum_fade_in);
        ENUM_LABEL_RES_MAP.put("Fade Out", R.string.fx_enum_fade_out);
        ENUM_LABEL_RES_MAP.put("Flanger", R.string.fx_enum_flanger);
        ENUM_LABEL_RES_MAP.put("Gate", R.string.fx_enum_gate);
        ENUM_LABEL_RES_MAP.put("Hard Clipping", R.string.fx_enum_hard_clipping);
        ENUM_LABEL_RES_MAP.put("Hard Limiter", R.string.fx_enum_hard_limiter);
        ENUM_LABEL_RES_MAP.put("Hard Overdrive", R.string.fx_enum_hard_overdrive);
        ENUM_LABEL_RES_MAP.put("High Shelf", R.string.fx_enum_high_shelf);
        ENUM_LABEL_RES_MAP.put("High-Pass", R.string.fx_enum_high_pass);
        ENUM_LABEL_RES_MAP.put("Inverse Sawtooth", R.string.fx_enum_inverse_sawtooth);
        ENUM_LABEL_RES_MAP.put("Invert", R.string.fx_enum_invert);
        ENUM_LABEL_RES_MAP.put("Invert Both (180°)", R.string.fx_enum_invert_both_180deg);
        ENUM_LABEL_RES_MAP.put("Invert Left Only", R.string.fx_enum_invert_left_only);
        ENUM_LABEL_RES_MAP.put("Invert Right Only", R.string.fx_enum_invert_right_only);
        ENUM_LABEL_RES_MAP.put("Isolate Noise", R.string.fx_enum_isolate_noise);
        ENUM_LABEL_RES_MAP.put("Leveller", R.string.fx_enum_leveller);
        ENUM_LABEL_RES_MAP.put("Linear", R.string.fx_enum_linear);
        ENUM_LABEL_RES_MAP.put("Logarithmic", R.string.fx_enum_logarithmic);
        ENUM_LABEL_RES_MAP.put("Low Shelf", R.string.fx_enum_low_shelf);
        ENUM_LABEL_RES_MAP.put("Low-Pass", R.string.fx_enum_low_pass);
        ENUM_LABEL_RES_MAP.put("Medium Overdrive", R.string.fx_enum_medium_overdrive);
        ENUM_LABEL_RES_MAP.put("No-Alias / Velvet", R.string.fx_enum_no_alias_velvet);
        ENUM_LABEL_RES_MAP.put("Noise", R.string.fx_enum_noise);
        ENUM_LABEL_RES_MAP.put("Normal", R.string.fx_enum_normal);
        ENUM_LABEL_RES_MAP.put("Original + Synth", R.string.fx_enum_original_plus_synth);
        ENUM_LABEL_RES_MAP.put("Peak", R.string.fx_enum_peak);
        ENUM_LABEL_RES_MAP.put("RMS", R.string.fx_enum_rms);
        ENUM_LABEL_RES_MAP.put("Rectifier", R.string.fx_enum_rectifier);
        ENUM_LABEL_RES_MAP.put("Reduce Noise", R.string.fx_enum_reduce_noise);
        ENUM_LABEL_RES_MAP.put("Regular", R.string.fx_enum_regular);
        ENUM_LABEL_RES_MAP.put("Repeat", R.string.fx_enum_repeat);
        ENUM_LABEL_RES_MAP.put("Reverse", R.string.fx_enum_reverse);
        ENUM_LABEL_RES_MAP.put("Reverse Echo", R.string.fx_enum_reverse_echo);
        ENUM_LABEL_RES_MAP.put("Rhythm Track", R.string.fx_enum_rhythm_track);
        ENUM_LABEL_RES_MAP.put("S-Curve", R.string.fx_enum_s_curve);
        ENUM_LABEL_RES_MAP.put("Sawtooth", R.string.fx_enum_sawtooth);
        ENUM_LABEL_RES_MAP.put("Sawtooth / Brown", R.string.fx_enum_sawtooth_brown);
        ENUM_LABEL_RES_MAP.put("Sawtooth Synth", R.string.fx_enum_sawtooth_synth);
        ENUM_LABEL_RES_MAP.put("Silence", R.string.fx_enum_silence);
        ENUM_LABEL_RES_MAP.put("Sine", R.string.fx_enum_sine);
        ENUM_LABEL_RES_MAP.put("Sine / White", R.string.fx_enum_sine_white);
        ENUM_LABEL_RES_MAP.put("Soft Clipping (Tanh)", R.string.fx_enum_soft_clipping_tanh);
        ENUM_LABEL_RES_MAP.put("Soft Overdrive", R.string.fx_enum_soft_overdrive);
        ENUM_LABEL_RES_MAP.put("Spectral Delete / Notch", R.string.fx_enum_spectral_delete_notch);
        ENUM_LABEL_RES_MAP.put("Spectral Parametric EQ", R.string.fx_enum_spectral_parametric_eq);
        ENUM_LABEL_RES_MAP.put("Spectral Shelf", R.string.fx_enum_spectral_shelf);
        ENUM_LABEL_RES_MAP.put("Split-Band", R.string.fx_enum_split_band);
        ENUM_LABEL_RES_MAP.put("Split-band", R.string.fx_enum_split_band_2);
        ENUM_LABEL_RES_MAP.put("Square", R.string.fx_enum_square);
        ENUM_LABEL_RES_MAP.put("Square / Pink", R.string.fx_enum_square_pink);
        ENUM_LABEL_RES_MAP.put("Stereo to Mono", R.string.fx_enum_stereo_to_mono);
        ENUM_LABEL_RES_MAP.put("Studio Fade Out", R.string.fx_enum_studio_fade_out);
        ENUM_LABEL_RES_MAP.put("Swap L ↔ R", R.string.fx_enum_swap_l_lr_r);
        ENUM_LABEL_RES_MAP.put("Tone & Chirp", R.string.fx_enum_tone_and_chirp);
        ENUM_LABEL_RES_MAP.put("Triangle", R.string.fx_enum_triangle);
        ENUM_LABEL_RES_MAP.put("Triangle / Blue", R.string.fx_enum_triangle_blue);
        ENUM_LABEL_RES_MAP.put("Truncate Detected Silence", R.string.fx_enum_truncate_detected_silence);
        ENUM_LABEL_RES_MAP.put("White Noise", R.string.fx_enum_white_noise);
        UNIT_RES_MAP.put(" samples", R.string.fx_unit_samples);
        UNIT_RES_MAP.put(" bins", R.string.fx_unit_bins);
        UNIT_RES_MAP.put(" st", R.string.fx_unit_semitones);
        UNIT_RES_MAP.put(" Hz", R.string.fx_unit_hz);
        UNIT_RES_MAP.put(" ms", R.string.fx_unit_ms);
        UNIT_RES_MAP.put(" dB", R.string.fx_unit_db);
        UNIT_RES_MAP.put(" dBFS", R.string.fx_unit_dbfs);
        UNIT_RES_MAP.put(" BPM", R.string.fx_unit_bpm);
        UNIT_RES_MAP.put(" s", R.string.fx_unit_seconds);
        UNIT_RES_MAP.put(":1", R.string.fx_unit_ratio);
        UNIT_RES_MAP.put("x", R.string.fx_unit_multiplier);
        UNIT_RES_MAP.put("%", R.string.fx_unit_percent);
        UNIT_RES_MAP.put("°", R.string.fx_unit_degrees);
    }

    @StringRes
    private static int resolveNameRes(String name) {
        if (name == null) return 0;
        Integer res = NAME_RES_MAP.get(name);
        return res != null ? res : 0;
    }

    private static int[] resolveEnumLabelRes(String[] labels) {
        if (labels == null) return null;
        int[] out = new int[labels.length];
        for (int i = 0; i < labels.length; i++) {
            Integer res = labels[i] != null ? ENUM_LABEL_RES_MAP.get(labels[i]) : null;
            out[i] = res != null ? res : 0;
        }
        return out;
    }

    @StringRes
    private static int resolveUnitRes(String unit) {
        if (unit == null || unit.isEmpty()) return 0;
        Integer res = UNIT_RES_MAP.get(unit);
        return res != null ? res : 0;
    }
    public final String id;
    public final String name;
    @StringRes public final int nameRes;
    public final String unit;
    @StringRes public final int unitResId;
    public final Type type;
    public final Scale scale;
    public final int minRaw;
    public final int maxRaw;
    public final int stepRaw;
    public final int defaultRaw;
    public final int scaleDivisor;
    public final String[] enumLabels;
    public final int[] enumLabelRes;

    private volatile int currentRaw;
    private volatile ValueFormatter formatter;

    private FxParameter(String id, String name, String unit, Type type,
                        Scale scale, int minRaw, int maxRaw, int stepRaw,
                        int defaultRaw, int scaleDivisor, String[] enumLabels) {
        this(id, name, unit, resolveUnitRes(unit), type, scale, minRaw, maxRaw,
                stepRaw, defaultRaw, scaleDivisor, enumLabels);
    }

    private FxParameter(String id, String name, String unit, @StringRes int unitResId,
                        Type type, Scale scale, int minRaw, int maxRaw, int stepRaw,
                        int defaultRaw, int scaleDivisor, String[] enumLabels) {
        this.id = id;
        this.name = name;
        this.nameRes = resolveNameRes(name);
        this.unit = unit == null ? "" : unit;
        this.unitResId = unitResId != 0 ? unitResId : resolveUnitRes(this.unit);
        this.type = type;
        this.scale = scale;
        this.minRaw = minRaw;
        this.maxRaw = maxRaw;
        this.stepRaw = Math.max(1, stepRaw);
        this.scaleDivisor = Math.max(1, scaleDivisor);
        this.enumLabels = enumLabels;
        this.enumLabelRes = resolveEnumLabelRes(enumLabels);
        this.defaultRaw = Math.max(minRaw, Math.min(maxRaw, defaultRaw));
        this.currentRaw = clampRaw(defaultRaw);
    }

    /** Integer parameter in {@code unit} (e.g. " Hz", "%"). */
    public static FxParameter intParam(String id, String name, String unit,
                                       int min, int max, int step, int def) {
        return new FxParameter(id, name, unit, Type.INT, Scale.LINEAR,
                min, max, step, def, 1, null);
    }

    /** Integer parameter with an explicit localized unit string resource. */
    public static FxParameter intParam(String id, String name, String unit,
                                       @StringRes int unitResId,
                                       int min, int max, int step, int def) {
        return new FxParameter(id, name, unit, unitResId, Type.INT, Scale.LINEAR,
                min, max, step, def, 1, null);
    }

    /** Fractional parameter stored scaled by 100 (two decimal places). */
    public static FxParameter floatParam(String id, String name, String unit,
                                         float min, float max, float def) {
        return new FxParameter(id, name, unit, Type.FLOAT, Scale.LINEAR,
                Math.round(min * 100f), Math.round(max * 100f), 1,
                Math.round(def * 100f), 100, null);
    }

    /** Fractional parameter with an explicit localized unit string resource. */
    public static FxParameter floatParam(String id, String name, String unit,
                                         @StringRes int unitResId,
                                         float min, float max, float def) {
        return new FxParameter(id, name, unit, unitResId, Type.FLOAT, Scale.LINEAR,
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

    public String localizedName(Context ctx) {
        if (ctx != null) {
            if (nameRes != 0) {
                try {
                    return ctx.getString(nameRes);
                } catch (Exception ignored) {}
            }
            if (name != null && name.length() >= 2) {
                char prefix = name.charAt(0);
                if (prefix == 'F' || prefix == 'G') {
                    boolean allDigits = true;
                    for (int i = 1; i < name.length(); i++) {
                        char c = name.charAt(i);
                        if (c < '0' || c > '9') {
                            allDigits = false;
                            break;
                        }
                    }
                    if (allDigits) {
                        try {
                            int band = Integer.parseInt(name.substring(1));
                            int resId = prefix == 'F'
                                    ? R.string.fx_param_eq_freq_band
                                    : R.string.fx_param_eq_gain_band;
                            return ctx.getString(resId, band);
                        } catch (Exception ignored) {}
                    }
                }
            }
        }
        return name;
    }

    public String localizedUnit(Context ctx) {
        if (ctx != null) {
            int res = unitResId != 0 ? unitResId : resolveUnitRes(unit);
            if (res != 0) {
                try {
                    return ctx.getString(res);
                } catch (Exception ignored) {}
            }
        }
        return unit;
    }

    public static String localizeUnitString(Context ctx, String unit) {
        if (unit == null || unit.isEmpty()) return "";
        if (ctx != null) {
            int res = resolveUnitRes(unit);
            if (res != 0) {
                try {
                    return ctx.getString(res);
                } catch (Exception ignored) {}
            }
        }
        return unit;
    }

    public String localizedEnumLabel(Context ctx, int index) {
        if (ctx != null && enumLabelRes != null
                && index >= 0 && index < enumLabelRes.length) {
            int res = enumLabelRes[index];
            if (res != 0) {
                try {
                    return ctx.getString(res);
                } catch (Exception ignored) {}
            }
        }
        return getEnumLabel(index);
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
            return localizedEnumLabel(ctx, raw);
        }
        if (type == Type.ACTION) {
            return localizedName(ctx);
        }
        Locale loc = ctx != null ? Locale.getDefault() : Locale.US;
        String displayUnit = localizedUnit(ctx);
        if (scaleDivisor <= 1) {
            String intNum = String.format(loc, "%d", raw);
            return displayUnit.isEmpty() ? intNum : intNum + displayUnit;
        }
        double d = raw / (double) scaleDivisor;
        String num;
        if (scale == Scale.DECIBEL) {
            if (scaleDivisor >= 100 && (Math.abs(raw) % 10) != 0) {
                num = String.format(loc, "%+.2f", d);
            } else {
                num = String.format(loc, "%+.1f", d);
            }
        } else if (Math.abs(d) >= 10 || raw % scaleDivisor == 0) {
            DecimalFormatSymbols dfs = DecimalFormatSymbols.getInstance(loc);
            num = trimTrailingZeros(String.format(loc, "%.1f", d),
                    dfs.getDecimalSeparator(), dfs.getZeroDigit());
        } else {
            DecimalFormatSymbols dfs = DecimalFormatSymbols.getInstance(loc);
            num = trimTrailingZeros(String.format(loc, "%.2f", d),
                    dfs.getDecimalSeparator(), dfs.getZeroDigit());
        }
        return displayUnit.isEmpty() ? num : num + displayUnit;
    }

    private static String trimTrailingZeros(String s, char decSep, char zeroDigit) {
        String sep = String.valueOf(decSep);
        String zero = String.valueOf(zeroDigit);
        if (!s.contains(sep)) return s;
        while (s.endsWith(zero) || s.endsWith("0")) s = s.substring(0, s.length() - 1);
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
