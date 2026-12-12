package com.takeone.studio;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.text.BidiFormatter;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.DrawableRes;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.widget.SwitchCompat;
import androidx.core.view.AccessibilityDelegateCompat;
import androidx.core.view.ViewCompat;
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * Centered TakeOne Hardware Microphone &amp; Pro Input Routing picker sheet.
 *
 * <p>Follows TakeOne's modal, accessibility, and Pro-gating contracts:
 * <ul>
 *   <li>Constructed with {@code R.style.TakeOneCenterDialog}, centered via
 *       {@link PaneModalHelper#centerOverPane(Dialog, View, boolean)}, and tracked
 *       with {@link AdMobManager#registerModalDialog(Dialog)} so ads never
 *       interrupt input configuration.</li>
 *   <li>Zero mid-recording paywalls or modal opens: blocked whenever capture or
 *       a Bluetooth handshake is active.</li>
 *   <li>Free users retain full {@code AUTO_DEFAULT} parity at 48&nbsp;kHz; Pro-only
 *       hardware selection, 44.1/96&nbsp;kHz, Ch1/Ch2 XLR split, gain trim,
 *       soft-clip guard, API 29+ mic direction, headphone-guarded live monitoring,
 *       and seamless unplug fallback display a {@code PRO} badge and open
 *       {@link ProUpgradeSheet} on tap.</li>
 * </ul>
 */
public final class InputPickerSheet {

    public static final String PREFS_INPUT_ROUTING = "takeone_input_routing";
    public static final String PREF_INPUT_DEVICE_KEY = "pref_input_device_key";
    public static final String PREF_SESSION_SAMPLE_RATE = "pref_session_sample_rate";
    public static final String PREF_INPUT_CHANNEL_MODE = "pref_input_channel_mode";
    public static final String PREF_INPUT_GAIN_DB = "pref_input_gain_db";
    public static final String PREF_SOFT_CLIP_GUARD = "pref_soft_clip_guard";
    public static final String PREF_MIC_DIRECTION = "pref_mic_direction";
    public static final String PREF_MIC_DIRECTION_SUPPORTED = "pref_mic_direction_supported";
    public static final String PREF_SEAMLESS_UNPLUG_FALLBACK = "pref_seamless_unplug_fallback";
    public static final String PREF_LIVE_MONITOR_ENABLED = "pref_live_monitor_enabled";
    private static final String PREF_USB_MONITOR_WARNED = "pref_usb_monitor_warned";

    private static final float GAIN_MIN_DB = -18.0f;
    private static final float GAIN_MAX_DB = 24.0f;
    private static final int GAIN_STEPS = 84; // 0.5 dB per step (-18.0 .. +24.0)
    private static final int FIELD_DIM_STEPS = 20; // 0.1 per step (-1.0 .. +1.0)

    private InputPickerSheet() {}

    /**
     * Immutable UI model for one selectable microphone row, mapped cleanly from
     * {@link AudioInputDevice} or constructed directly in UI unit tests.
     */
    public static final class DeviceOption {
        public final int deviceId;
        public final int androidDeviceType;
        @Nullable public final String inputDeviceKey;
        @NonNull public final AudioInputDevice.Category category;
        @NonNull public final String displayName;
        @NonNull public final int[] supportedSampleRates;
        @NonNull public final int[] supportedChannelCounts;
        public final boolean supportsMicDirection;
        public final boolean requiresBluetoothPermission;
        @Nullable public final AudioInputDevice sourceDevice;

        public DeviceOption(int deviceId,
                            int androidDeviceType,
                            @Nullable String inputDeviceKey,
                            @NonNull AudioInputDevice.Category category,
                            @NonNull String displayName,
                            @Nullable int[] supportedSampleRates,
                            @Nullable int[] supportedChannelCounts,
                            boolean supportsMicDirection,
                            boolean requiresBluetoothPermission,
                            @Nullable AudioInputDevice sourceDevice) {
            this.deviceId = deviceId;
            this.androidDeviceType = androidDeviceType;
            this.inputDeviceKey = inputDeviceKey;
            this.category = category;
            this.displayName = displayName;
            this.supportedSampleRates = supportedSampleRates != null
                    ? supportedSampleRates : new int[0];
            this.supportedChannelCounts = supportedChannelCounts != null
                    ? supportedChannelCounts : new int[0];
            this.supportsMicDirection = supportsMicDirection;
            this.requiresBluetoothPermission = requiresBluetoothPermission;
            this.sourceDevice = sourceDevice;
        }

        @NonNull
        public static DeviceOption from(@NonNull AudioInputDevice d) {
            return new DeviceOption(
                    d.deviceId,
                    d.androidDeviceType,
                    d.inputDeviceKey,
                    d.category,
                    d.displayName != null ? d.displayName : "",
                    d.supportedSampleRates,
                    d.supportedChannelCounts,
                    d.supportsMicDirection,
                    d.requiresBluetoothPermission,
                    d);
        }

        public boolean isAutoDefault() {
            return category == AudioInputDevice.Category.AUTO_DEFAULT;
        }

        public boolean isBluetooth() {
            return category == AudioInputDevice.Category.BLUETOOTH_BLE
                    || category == AudioInputDevice.Category.BLUETOOTH_SCO;
        }

        public boolean isMonoOnly() {
            if (supportedChannelCounts.length == 0) return false;
            for (int c : supportedChannelCounts) {
                if (c >= 2) return false;
            }
            return true;
        }

        public boolean matchesKey(@Nullable String otherKey, @NonNull AudioInputDevice.Category otherCat) {
            if (isAutoDefault() && otherCat == AudioInputDevice.Category.AUTO_DEFAULT) {
                return true;
            }
            if (inputDeviceKey != null && inputDeviceKey.equals(otherKey)) {
                return true;
            }
            return false;
        }
    }

    /** Snapshot of current routing state used to render and update the picker sheet. */
    public static final class PickerState {
        @NonNull public List<DeviceOption> devices = new ArrayList<>();
        @Nullable public String selectedDeviceKey;
        @NonNull public AudioInputDevice.Category selectedCategory =
                AudioInputDevice.Category.AUTO_DEFAULT;
        @Nullable public String activeRoutedName;
        @Nullable public String activeRoutedCategoryTag;
        public boolean hasLiveRoutedDevice = false;
        public int sampleRate = 48000;
        @NonNull public AudioInputDevice.InputChannelMode channelMode =
                AudioInputDevice.InputChannelMode.AUTO_STEREO;
        public float gainDb = 0.0f;
        public boolean softClipGuard = true;
        public int micDirection = 0; // MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED
        public float micFieldDim = 0.0f;
        public boolean micDirectionSupported = true;
        public boolean liveMonitorEnabled = false;
        public boolean hasSafeMonitoringOutput = false;
        public boolean monitoringOutputIsUsb = false;
        public boolean seamlessFallbackEnabled = false;
        public boolean sessionLocked = false; // engine.dataBytes > 0 || engine.isInSubSession()
    }

    /** Host callbacks invoked when the user changes routing or triggers Pro/BT flows. */
    public interface HostCallbacks {
        boolean isCaptureActive();
        @NonNull PickerState loadState();
        void onSelectDevice(@NonNull DeviceOption option);
        void onSelectSampleRate(int sampleRate);
        void onSelectChannelMode(@NonNull AudioInputDevice.InputChannelMode mode);
        void onGainChanged(float gainDb);
        void onSoftClipChanged(boolean enabled);
        void onMicDirectionChanged(int direction);
        void onMicFieldDimChanged(float dim);
        void onLiveMonitorChanged(boolean enabled);
        void onSeamlessFallbackChanged(boolean enabled);
        void onRequestBluetoothPermission(@NonNull DeviceOption option);
        @Nullable
        default Dialog onRequestProUpgrade(@NonNull Activity activity, @Nullable View anchorView) {
            return ProUpgradeSheet.show(activity, anchorView);
        }
        default void onDismissed() {}
    }

    /**
     * Shows the Input Picker sheet anchored to {@code anchorView}.
     *
     * @return the shown {@link Dialog}, or {@code null} if {@code activity} is finishing
     *         or capture is currently active (zero mid-recording modals/paywalls).
     */
    @Nullable
    public static Dialog show(@NonNull Activity activity,
                              @Nullable View anchorView,
                              @NonNull HostCallbacks callbacks) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return null;
        }
        if (callbacks.isCaptureActive()) {
            try {
                Toast.makeText(activity, R.string.input_locked_while_recording,
                        Toast.LENGTH_SHORT).show();
            } catch (Exception ignored) {}
            return null;
        }

        ProEntitlementManager proManager = ProEntitlementManager.get(activity);
        Dialog dialog = new Dialog(activity, R.style.TakeOneCenterDialog);
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
        View root = LayoutInflater.from(activity).inflate(R.layout.dialog_input_picker, null);
        dialog.setContentView(root);

        View titleView = root.findViewById(R.id.inputPickerTitle);
        if (titleView != null) {
            ViewCompat.setAccessibilityHeading(titleView, true);
        }
        View devicesHeading = root.findViewById(R.id.inputDevicesHeading);
        if (devicesHeading != null) {
            ViewCompat.setAccessibilityHeading(devicesHeading, true);
        }
        View proControlsHeading = root.findViewById(R.id.inputProControlsHeading);
        if (proControlsHeading != null) {
            ViewCompat.setAccessibilityHeading(proControlsHeading, true);
        }

        ScrollView scroll = root.findViewById(R.id.inputPickerScroll);
        OptionsSheet.attachScrollEdgeFades(
                scroll,
                root.findViewById(R.id.inputPickerFadeTop),
                root.findViewById(R.id.inputPickerFadeBottom));

        View closeBtn = root.findViewById(R.id.inputPickerClose);
        OptionsSheet.applyButtonRole(closeBtn);
        PressAnim.applySoftWithRipple(closeBtn, 0.92f, R.drawable.ripple_circle);
        closeBtn.setOnClickListener(v -> dialog.dismiss());

        TextView doneBtn = root.findViewById(R.id.inputPickerDoneBtn);
        OptionsSheet.applyButtonRole(doneBtn);
        PressAnim.applySoftWithRipple(doneBtn, 0.96f, R.drawable.ripple_rounded_16);
        doneBtn.setOnClickListener(v -> dialog.dismiss());

        TextView activeSummary = root.findViewById(R.id.inputPickerActiveSummary);
        LinearLayout deviceListContainer = root.findViewById(R.id.inputDeviceListContainer);
        TextView proSectionBadge = root.findViewById(R.id.inputProSectionBadge);

        View rateRow = root.findViewById(R.id.inputRatePillRow);
        TextView rate441 = root.findViewById(R.id.inputRate441);
        TextView rate480 = root.findViewById(R.id.inputRate480);
        TextView rate960 = root.findViewById(R.id.inputRate960);
        TextView rateLockedHint = root.findViewById(R.id.inputRateLockedHint);

        TextView chStereo = root.findViewById(R.id.inputChStereo);
        TextView chMonoMix = root.findViewById(R.id.inputChMonoMix);
        TextView chMono1 = root.findViewById(R.id.inputChMono1);
        TextView chMono2 = root.findViewById(R.id.inputChMono2);

        ViewGroup gainCard = root.findViewById(R.id.inputGainCard);
        TextView gainValue = root.findViewById(R.id.inputGainValue);
        TextView gainResetBtn = root.findViewById(R.id.inputGainResetBtn);
        SeekBar gainSlider = root.findViewById(R.id.inputGainSlider);
        View softClipRow = root.findViewById(R.id.inputSoftClipRow);
        SwitchCompat softClipSwitch = root.findViewById(R.id.inputSoftClipSwitch);

        ViewGroup micDirCard = root.findViewById(R.id.inputMicDirectionCard);
        TextView dirAuto = root.findViewById(R.id.inputDirAuto);
        TextView dirFront = root.findViewById(R.id.inputDirFront);
        TextView dirBack = root.findViewById(R.id.inputDirBack);
        TextView micFieldDimValue = root.findViewById(R.id.inputMicFieldDimValue);
        SeekBar micFieldDimSlider = root.findViewById(R.id.inputMicFieldDimSlider);

        View monitorRow = root.findViewById(R.id.inputMonitorRow);
        TextView monitorSub = root.findViewById(R.id.inputMonitorSub);
        SwitchCompat monitorSwitch = root.findViewById(R.id.inputMonitorSwitch);

        View seamlessRow = root.findViewById(R.id.inputSeamlessRow);
        SwitchCompat seamlessSwitch = root.findViewById(R.id.inputSeamlessSwitch);

        // Apply shape-consistent ripples and roles
        TextView[] pills = {
                rate441, rate480, rate960,
                chStereo, chMonoMix, chMono1, chMono2,
                dirAuto, dirFront, dirBack,
                gainResetBtn
        };
        for (TextView pill : pills) {
            if (pill != null) {
                OptionsSheet.applyButtonRole(pill);
                PressAnim.applySoftWithRipple(pill, 0.95f, R.drawable.ripple_rounded_16);
            }
        }
        PressAnim.applySoftWithRipple(softClipRow, 0.97f, R.drawable.ripple_rounded_16);
        PressAnim.applySoftWithRipple(monitorRow, 0.97f, R.drawable.ripple_pill_20);
        PressAnim.applySoftWithRipple(seamlessRow, 0.97f, R.drawable.ripple_pill_20);

        final boolean[] updatingUi = {false};
        final Runnable[] bindRef = new Runnable[1];
        final Dialog[] usbConfirmRef = {null};
        final Dialog[] proUpgradeRef = {null};
        final HostCallbacks trackedCallbacks = new HostCallbacks() {
            @Override public boolean isCaptureActive() { return callbacks.isCaptureActive(); }
            @NonNull @Override public PickerState loadState() { return callbacks.loadState(); }
            @Override public void onSelectDevice(@NonNull DeviceOption o) { callbacks.onSelectDevice(o); }
            @Override public void onSelectSampleRate(int sr) { callbacks.onSelectSampleRate(sr); }
            @Override public void onSelectChannelMode(@NonNull AudioInputDevice.InputChannelMode m) { callbacks.onSelectChannelMode(m); }
            @Override public void onGainChanged(float g) { callbacks.onGainChanged(g); }
            @Override public void onSoftClipChanged(boolean e) { callbacks.onSoftClipChanged(e); }
            @Override public void onMicDirectionChanged(int d) { callbacks.onMicDirectionChanged(d); }
            @Override public void onMicFieldDimChanged(float d) { callbacks.onMicFieldDimChanged(d); }
            @Override public void onLiveMonitorChanged(boolean e) { callbacks.onLiveMonitorChanged(e); }
            @Override public void onSeamlessFallbackChanged(boolean e) { callbacks.onSeamlessFallbackChanged(e); }
            @Override public void onRequestBluetoothPermission(@NonNull DeviceOption o) { callbacks.onRequestBluetoothPermission(o); }
            @Nullable @Override public Dialog onRequestProUpgrade(@NonNull Activity act, @Nullable View anchor) {
                if (proUpgradeRef[0] != null) {
                    try { if (proUpgradeRef[0].isShowing()) proUpgradeRef[0].dismiss(); } catch (Throwable ignored) {}
                    proUpgradeRef[0] = null;
                }
                Dialog d = callbacks.onRequestProUpgrade(act, anchor);
                proUpgradeRef[0] = d;
                return d;
            }
            @Override public void onDismissed() { callbacks.onDismissed(); }
        };
        final String[] pendingNudgeKey = new String[1];
        final boolean[] gainCardLockedStyled = {false};
        final boolean[] micDirCardLockedStyled = {false};

        bindRef[0] = () -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            updatingUi[0] = true;
            try {
                boolean isPro = proManager.isPro();
                PickerState st = callbacks.loadState();
                BidiFormatter bidi = BidiFormatter.getInstance();

                // Active routed summary (tier-gated)
                boolean locked = st.sessionLocked;
                int effectiveRate = (!isPro && !locked)
                        ? RecordingEngine.DEFAULT_SAMPLE_RATE : st.sampleRate;
                AudioInputDevice.InputChannelMode effectiveChannelMode =
                        (!isPro && !locked
                                && (st.channelMode == AudioInputDevice.InputChannelMode.MONO_CH1
                                || st.channelMode == AudioInputDevice.InputChannelMode.MONO_CH2))
                                ? AudioInputDevice.InputChannelMode.AUTO_STEREO
                                : st.channelMode;
                String routedName = (st.activeRoutedName != null && !st.activeRoutedName.isEmpty())
                        ? st.activeRoutedName
                        : activity.getString(R.string.input_default_name);
                String rateShort = formatSampleRateShort(effectiveRate);
                String catTag = (st.activeRoutedCategoryTag != null
                        && !st.activeRoutedCategoryTag.isEmpty())
                        ? st.activeRoutedCategoryTag
                        : categoryShortTag(activity, st.selectedCategory);
                boolean showProCatPrefix = isPro
                        && (st.hasLiveRoutedDevice
                                || (st.activeRoutedName != null && !st.activeRoutedName.isEmpty()))
                        && !catTag.equalsIgnoreCase(routedName)
                        && (st.hasLiveRoutedDevice
                                || st.selectedCategory != AudioInputDevice.Category.AUTO_DEFAULT);
                if (showProCatPrefix) {
                    activeSummary.setText(activity.getString(
                            R.string.input_active_badge_pro_fmt,
                            bidi.unicodeWrap(catTag),
                            bidi.unicodeWrap(routedName),
                            rateShort));
                } else {
                    activeSummary.setText(activity.getString(
                            R.string.input_active_badge_fmt,
                            bidi.unicodeWrap(routedName),
                            rateShort));
                }

                proSectionBadge.setVisibility(isPro ? View.GONE : View.VISIBLE);

                // 1. Bind device list (reusing existing rows in-place when keys match to preserve TalkBack focus)
                DeviceOption selectedOption = null;
                LayoutInflater inflater = LayoutInflater.from(activity);
                List<DeviceOption> devices = st.devices != null
                        ? st.devices : Collections.emptyList();
                boolean canReuseRows = deviceListContainer.getChildCount() == devices.size();
                if (canReuseRows) {
                    for (int idx = 0; idx < devices.size(); idx++) {
                        DeviceOption opt = devices.get(idx);
                        String expectedKey = opt.inputDeviceKey != null
                                ? opt.inputDeviceKey : opt.category.name();
                        Object existingTag = deviceListContainer.getChildAt(idx).getTag();
                        if (!expectedKey.equals(existingTag)) {
                            canReuseRows = false;
                            break;
                        }
                    }
                }
                if (!canReuseRows) {
                    deviceListContainer.removeAllViews();
                }
                for (int idx = 0; idx < devices.size(); idx++) {
                    DeviceOption opt = devices.get(idx);
                    final String rowKey = opt.inputDeviceKey != null
                            ? opt.inputDeviceKey
                            : opt.category.name();
                    View row;
                    if (canReuseRows) {
                        row = deviceListContainer.getChildAt(idx);
                    } else {
                        row = inflater.inflate(R.layout.item_input_device, deviceListContainer, false);
                        row.setTag(rowKey);
                        deviceListContainer.addView(row);
                    }
                    ImageView icon = row.findViewById(R.id.inputDeviceIcon);
                    TextView nameTv = row.findViewById(R.id.inputDeviceName);
                    TextView subTv = row.findViewById(R.id.inputDeviceSubtitle);
                    View proBadge = row.findViewById(R.id.inputDeviceProBadge);
                    ImageView checkIv = row.findViewById(R.id.inputDeviceCheck);

                    boolean proLocked = !isPro && !opt.isAutoDefault();
                    boolean isSelected = !proLocked && (opt.matchesKey(st.selectedDeviceKey, st.selectedCategory)
                            || (!isPro && opt.isAutoDefault()
                                    && st.selectedCategory != AudioInputDevice.Category.AUTO_DEFAULT));
                    if (isSelected) {
                        selectedOption = opt;
                    }

                    icon.setImageResource(iconForCategory(opt.category));
                    String label = resolveDeviceLabel(activity, opt);
                    nameTv.setText(bidi.unicodeWrap(label));

                    String sub = resolveDeviceSubtitle(activity, opt);
                    subTv.setText(sub);

                    row.setBackgroundResource(isSelected
                            ? R.drawable.bg_card_selected
                            : R.drawable.bg_card);
                    row.setSelected(!proLocked && isSelected);
                    proBadge.setVisibility(proLocked ? View.VISIBLE : View.GONE);
                    checkIv.setVisibility(isSelected && !proLocked ? View.VISIBLE : View.GONE);
                    row.setAlpha(proLocked ? 0.85f : 1.0f);

                    if (proLocked) {
                        OptionsSheet.applyButtonRole(row);
                    } else {
                        OptionsSheet.applyRadioRole(row);
                    }
                    if (!canReuseRows) {
                        PressAnim.applySoftWithRipple(row, 0.97f, R.drawable.ripple_pill_20);
                    }

                    String baseDesc = activity.getString(
                            R.string.a11y_input_device_row_desc, bidi.unicodeWrap(label), sub);
                    if (proLocked) {
                        row.setContentDescription(activity.getString(
                                R.string.a11y_pro_feature_suffix, baseDesc));
                        ViewCompat.setStateDescription(row,
                                activity.getString(R.string.a11y_state_locked));
                    } else {
                        row.setContentDescription(baseDesc);
                        ViewCompat.setStateDescription(row, isSelected
                                ? activity.getString(R.string.a11y_state_selected)
                                : null);
                    }

                    row.setOnClickListener(v -> {
                        if (callbacks.isCaptureActive()) {
                            Toast.makeText(activity, R.string.input_locked_while_recording,
                                    Toast.LENGTH_SHORT).show();
                            return;
                        }
                        if (proLocked) {
                            trackedCallbacks.onRequestProUpgrade(activity, anchorView);
                            return;
                        }
                        if (opt.isBluetooth() && opt.requiresBluetoothPermission) {
                            callbacks.onRequestBluetoothPermission(opt);
                            return;
                        }
                        pendingNudgeKey[0] = rowKey;
                        callbacks.onSelectDevice(opt);
                        bindRef[0].run();
                    });

                    if (pendingNudgeKey[0] != null && pendingNudgeKey[0].equals(rowKey)) {
                        pendingNudgeKey[0] = null;
                        if (PressAnim.areAnimatorsEnabled(activity)) {
                            final View nudgeTarget = row;
                            if (nudgeTarget.getWidth() > 0) {
                                PressAnim.nudge(nudgeTarget, 1.02f);
                            } else {
                                nudgeTarget.post(() -> PressAnim.nudge(nudgeTarget, 1.02f));
                            }
                        }
                    }
                }

                // 2. Sample Rate pills (44.1 / 48 / 96 kHz)
                rateLockedHint.setVisibility(locked ? View.VISIBLE : View.GONE);
                if (locked) {
                    ViewCompat.setStateDescription(rateRow, activity.getString(
                            R.string.a11y_rate_locked_fmt,
                            formatSampleRateLabel(activity, effectiveRate)));
                } else {
                    ViewCompat.setStateDescription(rateRow, null);
                }
                bindRatePill(activity, rate441, 44100, effectiveRate, isPro, locked,
                        anchorView, trackedCallbacks, bindRef[0]);
                bindRatePill(activity, rate480, 48000, effectiveRate, true, locked,
                        anchorView, trackedCallbacks, bindRef[0]);
                bindRatePill(activity, rate960, 96000, effectiveRate, isPro, locked,
                        anchorView, trackedCallbacks, bindRef[0]);

                // 3. Channel Routing pills (Stereo / Mono Mix / Ch 1 / Ch 2)
                boolean monoOnly = selectedOption != null && selectedOption.isMonoOnly();
                bindChannelPill(activity, chStereo, AudioInputDevice.InputChannelMode.AUTO_STEREO,
                        effectiveChannelMode, true, locked, false, anchorView, trackedCallbacks, bindRef[0]);
                bindChannelPill(activity, chMonoMix, AudioInputDevice.InputChannelMode.MONO_MIX,
                        effectiveChannelMode, true, locked, false, anchorView, trackedCallbacks, bindRef[0]);
                bindChannelPill(activity, chMono1, AudioInputDevice.InputChannelMode.MONO_CH1,
                        effectiveChannelMode, isPro, locked, false, anchorView, trackedCallbacks, bindRef[0]);
                bindChannelPill(activity, chMono2, AudioInputDevice.InputChannelMode.MONO_CH2,
                        effectiveChannelMode, isPro, locked, monoOnly, anchorView, trackedCallbacks, bindRef[0]);

                // 4. Digital Input Gain Trim (-18.0 .. +24.0 dB) & Soft-Clip Guard
                float effectiveGain = isPro ? clampGainDb(st.gainDb) : 0.0f;
                gainSlider.setMax(GAIN_STEPS);
                gainSlider.setProgress(gainDbToProgress(effectiveGain));
                gainSlider.setEnabled(isPro);
                gainSlider.setAlpha(isPro ? 1.0f : 0.45f);
                updateGainLabels(activity, gainValue, gainSlider, effectiveGain, isPro);
                if (gainCard != null) {
                    if (!isPro) {
                        gainCard.setOnClickListener(v -> {
                            if (callbacks.isCaptureActive()) {
                                Toast.makeText(activity, R.string.input_locked_while_recording,
                                        Toast.LENGTH_SHORT).show();
                                return;
                            }
                            trackedCallbacks.onRequestProUpgrade(activity, anchorView);
                        });
                        gainCard.setClickable(true);
                        gainCard.setFocusable(true);
                        if (!gainCardLockedStyled[0]) {
                            PressAnim.applySoftWithRipple(
                                    gainCard, 0.97f, R.drawable.ripple_pill_20);
                            OptionsSheet.applyButtonRole(gainCard);
                            gainCardLockedStyled[0] = true;
                        }
                        gainCard.setContentDescription(activity.getString(
                                R.string.a11y_pro_feature_suffix,
                                activity.getString(
                                        R.string.a11y_input_device_row_desc,
                                        activity.getString(R.string.input_gain_label),
                                        activity.getString(R.string.input_soft_clip_label))));
                        ViewCompat.setStateDescription(
                                gainCard, activity.getString(R.string.a11y_state_locked));
                        for (int ci = 0; ci < gainCard.getChildCount(); ci++) {
                            gainCard.getChildAt(ci).setImportantForAccessibility(
                                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                        }
                    } else {
                        gainCard.setOnClickListener(null);
                        gainCard.setClickable(false);
                        gainCard.setFocusable(false);
                        gainCard.setOnTouchListener(null);
                        gainCard.setForeground(null);
                        gainCard.setContentDescription(null);
                        ViewCompat.setAccessibilityDelegate(gainCard, null);
                        ViewCompat.setStateDescription(gainCard, null);
                        for (int ci = 0; ci < gainCard.getChildCount(); ci++) {
                            gainCard.getChildAt(ci).setImportantForAccessibility(
                                    View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
                        }
                        gainCardLockedStyled[0] = false;
                    }
                }

                gainResetBtn.setAlpha(isPro ? 1.0f : 0.80f);
                if (!isPro) {
                    gainResetBtn.setContentDescription(activity.getString(
                            R.string.a11y_pro_feature_suffix, gainResetBtn.getText()));
                    ViewCompat.setStateDescription(
                            gainResetBtn, activity.getString(R.string.a11y_state_locked));
                } else {
                    gainResetBtn.setContentDescription(gainResetBtn.getText());
                    ViewCompat.setStateDescription(gainResetBtn, null);
                }
                gainResetBtn.setOnClickListener(v -> {
                    if (callbacks.isCaptureActive()) {
                        Toast.makeText(activity, R.string.input_locked_while_recording,
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!proManager.isPro()) {
                        trackedCallbacks.onRequestProUpgrade(activity, anchorView);
                        return;
                    }
                    callbacks.onGainChanged(0.0f);
                    bindRef[0].run();
                });

                boolean softClipOn = isPro && st.softClipGuard;
                softClipSwitch.setChecked(softClipOn);
                softClipRow.setAlpha(isPro ? 1.0f : 0.85f);
                String softClipDesc = activity.getString(R.string.input_soft_clip_label);
                applySwitchRowA11y(
                        softClipRow,
                        isPro,
                        softClipOn,
                        activity.getString(R.string.a11y_pro_feature_suffix, softClipDesc),
                        activity.getString(R.string.a11y_state_locked));
                softClipRow.setOnClickListener(v -> {
                    if (callbacks.isCaptureActive()) {
                        Toast.makeText(activity, R.string.input_locked_while_recording,
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!proManager.isPro()) {
                        trackedCallbacks.onRequestProUpgrade(activity, anchorView);
                        return;
                    }
                    boolean next = !softClipSwitch.isChecked();
                    callbacks.onSoftClipChanged(next);
                    bindRef[0].run();
                });

                // 5. API 29+ Mic Direction (hidden if unsupported or non-built-in)
                boolean showMicDir = HardwareApiManager.sdkInt() >= 29
                        && st.micDirectionSupported
                        && (selectedOption == null
                        || selectedOption.isAutoDefault()
                        || selectedOption.category == AudioInputDevice.Category.BUILTIN_PRIMARY
                        || selectedOption.category == AudioInputDevice.Category.BUILTIN_SECONDARY);
                micDirCard.setVisibility(showMicDir ? View.VISIBLE : View.GONE);
                if (showMicDir) {
                    if (!isPro) {
                        micDirCard.setOnClickListener(v -> {
                            if (callbacks.isCaptureActive()) {
                                Toast.makeText(activity, R.string.input_locked_while_recording,
                                        Toast.LENGTH_SHORT).show();
                                return;
                            }
                            trackedCallbacks.onRequestProUpgrade(activity, anchorView);
                        });
                        micDirCard.setClickable(true);
                        micDirCard.setFocusable(true);
                        if (!micDirCardLockedStyled[0]) {
                            PressAnim.applySoftWithRipple(
                                    micDirCard, 0.97f, R.drawable.ripple_pill_20);
                            OptionsSheet.applyButtonRole(micDirCard);
                            micDirCardLockedStyled[0] = true;
                        }
                        micDirCard.setContentDescription(activity.getString(
                                R.string.a11y_pro_feature_suffix,
                                activity.getString(
                                        R.string.a11y_input_device_row_desc,
                                        activity.getString(R.string.input_mic_dir_label),
                                        activity.getString(R.string.input_mic_field_dim_label))));
                        ViewCompat.setStateDescription(
                                micDirCard, activity.getString(R.string.a11y_state_locked));
                        for (int ci = 0; ci < micDirCard.getChildCount(); ci++) {
                            micDirCard.getChildAt(ci).setImportantForAccessibility(
                                    View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
                        }
                    } else {
                        micDirCard.setOnClickListener(null);
                        micDirCard.setClickable(false);
                        micDirCard.setFocusable(false);
                        micDirCard.setOnTouchListener(null);
                        micDirCard.setForeground(null);
                        micDirCard.setContentDescription(null);
                        ViewCompat.setAccessibilityDelegate(micDirCard, null);
                        ViewCompat.setStateDescription(micDirCard, null);
                        for (int ci = 0; ci < micDirCard.getChildCount(); ci++) {
                            micDirCard.getChildAt(ci).setImportantForAccessibility(
                                    View.IMPORTANT_FOR_ACCESSIBILITY_AUTO);
                        }
                        micDirCardLockedStyled[0] = false;
                    }
                    bindDirectionPill(activity, dirAuto, 0, st.micDirection, isPro,
                            anchorView, trackedCallbacks, bindRef[0]);
                    bindDirectionPill(activity, dirFront, 1, st.micDirection, isPro,
                            anchorView, trackedCallbacks, bindRef[0]);
                    bindDirectionPill(activity, dirBack, 2, st.micDirection, isPro,
                            anchorView, trackedCallbacks, bindRef[0]);
                    if (micFieldDimSlider != null && micFieldDimValue != null) {
                        float effectiveDim = isPro ? clampMicFieldDim(st.micFieldDim) : 0.0f;
                        micFieldDimSlider.setMax(FIELD_DIM_STEPS);
                        micFieldDimSlider.setProgress(micFieldDimToProgress(effectiveDim));
                        micFieldDimSlider.setEnabled(isPro);
                        micFieldDimSlider.setAlpha(isPro ? 1.0f : 0.45f);
                        updateMicFieldDimLabels(activity, micFieldDimValue, micFieldDimSlider,
                                effectiveDim, isPro);
                    }
                }

                // 6. Headphone-Guarded Live Input Monitoring
                boolean monitorOn = isPro && st.liveMonitorEnabled && st.hasSafeMonitoringOutput;
                monitorSwitch.setChecked(monitorOn);
                monitorSub.setText(st.hasSafeMonitoringOutput
                        ? R.string.input_live_monitor_sub
                        : R.string.input_live_monitor_no_headphones);
                monitorRow.setAlpha(isPro && st.hasSafeMonitoringOutput ? 1.0f : 0.85f);
                String monLabel = activity.getString(R.string.input_live_monitor_label);
                if (isPro && !st.hasSafeMonitoringOutput) {
                    OptionsSheet.applyButtonRole(monitorRow);
                    monitorRow.setContentDescription(null);
                    ViewCompat.setStateDescription(
                            monitorRow, activity.getString(R.string.a11y_state_unavailable));
                } else {
                    applySwitchRowA11y(
                            monitorRow,
                            isPro,
                            monitorOn,
                            activity.getString(R.string.a11y_pro_feature_suffix, monLabel),
                            activity.getString(R.string.a11y_state_locked));
                }
                monitorRow.setOnClickListener(v -> {
                    if (callbacks.isCaptureActive()) {
                        Toast.makeText(activity, R.string.input_locked_while_recording,
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!proManager.isPro()) {
                        trackedCallbacks.onRequestProUpgrade(activity, anchorView);
                        return;
                    }
                    PickerState cur = callbacks.loadState();
                    if (!cur.hasSafeMonitoringOutput) {
                        Toast.makeText(activity, R.string.input_live_monitor_no_headphones,
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    boolean wantEnable = !monitorSwitch.isChecked();
                    if (wantEnable && cur.monitoringOutputIsUsb && !isUsbMonitorWarned(activity)) {
                        if (usbConfirmRef[0] != null) {
                            try { usbConfirmRef[0].dismiss(); } catch (Throwable ignored) {}
                            usbConfirmRef[0] = null;
                        }
                        OptionsSheet.setAnchorView(anchorView);
                        Dialog confirmDlg = OptionsSheet.showConfirm(
                                activity,
                                activity.getString(R.string.input_live_monitor_usb_warn_title),
                                activity.getString(R.string.input_live_monitor_usb_warn_msg),
                                activity.getString(R.string.input_live_monitor_usb_warn_confirm),
                                R.drawable.ic_headphones,
                                false,
                                () -> {
                                    usbConfirmRef[0] = null;
                                    if (!dialog.isShowing()
                                            || callbacks.isCaptureActive()
                                            || !proManager.isPro()) {
                                        return;
                                    }
                                    PickerState latest = callbacks.loadState();
                                    if (!latest.hasSafeMonitoringOutput) {
                                        bindRef[0].run();
                                        return;
                                    }
                                    markUsbMonitorWarned(activity);
                                    callbacks.onLiveMonitorChanged(true);
                                    bindRef[0].run();
                                });
                        usbConfirmRef[0] = confirmDlg;
                        if (confirmDlg != null) {
                            confirmDlg.setOnDismissListener(cd -> {
                                if (usbConfirmRef[0] == cd) usbConfirmRef[0] = null;
                            });
                        }
                        return;
                    }
                    callbacks.onLiveMonitorChanged(wantEnable);
                    bindRef[0].run();
                });

                // 7. Seamless Fallback on Unplug
                boolean seamlessOn = isPro && st.seamlessFallbackEnabled;
                seamlessSwitch.setChecked(seamlessOn);
                seamlessRow.setAlpha(isPro ? 1.0f : 0.85f);
                String seamlessLabel = activity.getString(R.string.input_seamless_fallback_label);
                applySwitchRowA11y(
                        seamlessRow,
                        isPro,
                        seamlessOn,
                        activity.getString(R.string.a11y_pro_feature_suffix, seamlessLabel),
                        activity.getString(R.string.a11y_state_locked));
                seamlessRow.setOnClickListener(v -> {
                    if (callbacks.isCaptureActive()) {
                        Toast.makeText(activity, R.string.input_locked_while_recording,
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (!proManager.isPro()) {
                        trackedCallbacks.onRequestProUpgrade(activity, anchorView);
                        return;
                    }
                    boolean next = !seamlessSwitch.isChecked();
                    callbacks.onSeamlessFallbackChanged(next);
                    bindRef[0].run();
                });

                if (dialog.isShowing()) {
                    PaneModalHelper.reclampHeight(dialog);
                }
            } finally {
                updatingUi[0] = false;
            }
        };

        gainSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (!proManager.isPro()) return;
                if (updatingUi[0] || !fromUser) return;
                if (callbacks.isCaptureActive()) {
                    Toast.makeText(activity, R.string.input_locked_while_recording,
                            Toast.LENGTH_SHORT).show();
                    bindRef[0].run();
                    return;
                }
                float db = progressToGainDb(progress);
                updateGainLabels(activity, gainValue, gainSlider, db, true);
                callbacks.onGainChanged(db);
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {}
        });

        if (micFieldDimSlider != null && micFieldDimValue != null) {
            micFieldDimSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (!proManager.isPro()) return;
                    if (updatingUi[0] || !fromUser) return;
                    if (callbacks.isCaptureActive()) {
                        Toast.makeText(activity, R.string.input_locked_while_recording,
                                Toast.LENGTH_SHORT).show();
                        bindRef[0].run();
                        return;
                    }
                    float dim = progressToMicFieldDim(progress);
                    updateMicFieldDimLabels(activity, micFieldDimValue, micFieldDimSlider, dim, true);
                    callbacks.onMicFieldDimChanged(dim);
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {}

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {}
            });
        }

        ProEntitlementManager.EntitlementListener entListener =
                new ProEntitlementManager.EntitlementListener() {
                    @Override
                    public void onEntitlementChanged(
                            @NonNull ProEntitlementManager.EntitlementSnapshot snapshot) {
                        if (dialog.isShowing()) {
                            bindRef[0].run();
                        }
                    }
                };

        AudioInputCatalog inputCatalog = AudioInputCatalog.get(activity);
        AudioInputCatalog.Listener catalogListener = new AudioInputCatalog.Listener() {
            @Override
            public void onDevicesChanged(@NonNull List<AudioInputDevice> devices,
                                         @NonNull AudioInputDevice resolvedSelected) {
                if (dialog.isShowing()) {
                    bindRef[0].run();
                }
            }
        };

        bindRef[0].run();

        dialog.setOnDismissListener(d -> {
            if (usbConfirmRef[0] != null) {
                try { usbConfirmRef[0].dismiss(); } catch (Throwable ignored) {}
                usbConfirmRef[0] = null;
            }
            if (proUpgradeRef[0] != null) {
                try { if (proUpgradeRef[0].isShowing()) proUpgradeRef[0].dismiss(); } catch (Throwable ignored) {}
                proUpgradeRef[0] = null;
            }
            AdMobManager.unregisterModalDialog(dialog);
            proManager.removeListener(entListener);
            inputCatalog.removeListener(catalogListener);
            callbacks.onDismissed();
        });

        PaneModalHelper.centerOverPane(dialog, anchorView, true);
        try {
            dialog.show();
        } catch (RuntimeException e) {
            AdMobManager.unregisterModalDialog(dialog);
            throw e;
        }
        proManager.addListener(entListener);
        inputCatalog.addListener(catalogListener);
        return dialog;
    }

    private static void applySwitchRowA11y(@NonNull View row,
                                           boolean isPro,
                                           boolean isChecked,
                                           @NonNull String lockedDesc,
                                           @NonNull String lockedState) {
        if (isPro) {
            row.setContentDescription(null);
            ViewCompat.setStateDescription(row, null);
            ViewCompat.setAccessibilityDelegate(row, new AccessibilityDelegateCompat() {
                @Override
                public void onInitializeAccessibilityNodeInfo(
                        @NonNull View host,
                        @NonNull AccessibilityNodeInfoCompat info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(Switch.class.getName());
                    info.setCheckable(true);
                    info.setChecked(isChecked);
                }
            });
        } else {
            row.setContentDescription(lockedDesc);
            ViewCompat.setStateDescription(row, lockedState);
            OptionsSheet.applyButtonRole(row);
        }
    }

    private static void bindRatePill(@NonNull Activity activity,
                                     @NonNull TextView pill,
                                     int rate,
                                     int activeRate,
                                     boolean allowedForTier,
                                     boolean sessionLocked,
                                     @Nullable View anchorView,
                                     @NonNull HostCallbacks callbacks,
                                     @NonNull Runnable rebind) {
        boolean proLocked = !allowedForTier;
        boolean selected = (sessionLocked || !proLocked) && (rate == activeRate);
        pill.setSelected(!proLocked && !sessionLocked && selected);
        if (proLocked || sessionLocked) {
            OptionsSheet.applyButtonRole(pill);
        } else {
            OptionsSheet.applyRadioRole(pill);
        }
        pill.setBackgroundResource(selected
                ? R.drawable.bg_pill_option_selected
                : R.drawable.bg_pill_option);
        pill.setAlpha(sessionLocked ? 0.55f : (proLocked ? 0.80f : 1.0f));

        String rateText = formatSampleRateLabel(activity, rate);
        if (sessionLocked) {
            pill.setContentDescription(rateText);
            ViewCompat.setStateDescription(pill, activity.getString(
                    R.string.a11y_rate_locked_fmt, formatSampleRateLabel(activity, activeRate)));
        } else if (proLocked) {
            pill.setContentDescription(activity.getString(
                    R.string.a11y_pro_feature_suffix, rateText));
            ViewCompat.setStateDescription(pill, activity.getString(R.string.a11y_state_locked));
        } else {
            pill.setContentDescription(rateText);
            ViewCompat.setStateDescription(pill, selected
                    ? activity.getString(R.string.a11y_state_selected)
                    : null);
        }

        pill.setOnClickListener(v -> {
            if (callbacks.isCaptureActive()) {
                Toast.makeText(activity, R.string.input_locked_while_recording,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (sessionLocked) {
                Toast.makeText(activity, R.string.input_rate_locked_hint, Toast.LENGTH_SHORT).show();
                return;
            }
            if (proLocked) {
                callbacks.onRequestProUpgrade(activity, anchorView);
                return;
            }
            callbacks.onSelectSampleRate(rate);
            rebind.run();
        });
    }

    private static void bindChannelPill(@NonNull Activity activity,
                                        @NonNull TextView pill,
                                        @NonNull AudioInputDevice.InputChannelMode mode,
                                        @NonNull AudioInputDevice.InputChannelMode activeMode,
                                        boolean allowedForTier,
                                        boolean sessionLocked,
                                        boolean unavailableForMono,
                                        @Nullable View anchorView,
                                        @NonNull HostCallbacks callbacks,
                                        @NonNull Runnable rebind) {
        boolean proLocked = !allowedForTier;
        boolean selected = (sessionLocked || !proLocked) && (mode == activeMode);
        pill.setSelected(!proLocked && !sessionLocked && !unavailableForMono && selected);
        if (proLocked || sessionLocked || unavailableForMono) {
            OptionsSheet.applyButtonRole(pill);
        } else {
            OptionsSheet.applyRadioRole(pill);
        }
        boolean showSelectedBg = selected && (!unavailableForMono || sessionLocked);
        pill.setBackgroundResource(showSelectedBg
                ? R.drawable.bg_pill_option_selected
                : R.drawable.bg_pill_option);
        pill.setAlpha((sessionLocked || unavailableForMono) ? 0.55f : (proLocked ? 0.80f : 1.0f));

        CharSequence baseLabel = pill.getText();
        if (sessionLocked) {
            pill.setContentDescription(baseLabel);
            ViewCompat.setStateDescription(pill, activity.getString(R.string.a11y_state_locked));
        } else if (unavailableForMono) {
            pill.setContentDescription(baseLabel);
            ViewCompat.setStateDescription(pill,
                    activity.getString(R.string.input_ch_mono_ch2_unavailable));
        } else if (proLocked) {
            pill.setContentDescription(activity.getString(
                    R.string.a11y_pro_feature_suffix, baseLabel));
            ViewCompat.setStateDescription(pill, activity.getString(R.string.a11y_state_locked));
        } else {
            pill.setContentDescription(baseLabel);
            ViewCompat.setStateDescription(pill, selected
                    ? activity.getString(R.string.a11y_state_selected)
                    : null);
        }

        pill.setOnClickListener(v -> {
            if (callbacks.isCaptureActive()) {
                Toast.makeText(activity, R.string.input_locked_while_recording,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (sessionLocked) {
                Toast.makeText(activity, R.string.input_channel_locked_hint, Toast.LENGTH_SHORT).show();
                return;
            }
            if (unavailableForMono) {
                Toast.makeText(activity, R.string.input_ch_mono_ch2_unavailable,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (proLocked) {
                callbacks.onRequestProUpgrade(activity, anchorView);
                return;
            }
            callbacks.onSelectChannelMode(mode);
            rebind.run();
        });
    }

    private static void bindDirectionPill(@NonNull Activity activity,
                                          @NonNull TextView pill,
                                          int directionValue,
                                          int activeDirection,
                                          boolean isPro,
                                          @Nullable View anchorView,
                                          @NonNull HostCallbacks callbacks,
                                          @NonNull Runnable rebind) {
        boolean selected = (directionValue == activeDirection) && isPro;
        pill.setSelected(isPro && selected);
        if (!isPro) {
            OptionsSheet.applyButtonRole(pill);
        } else {
            OptionsSheet.applyRadioRole(pill);
        }
        pill.setBackgroundResource(selected
                ? R.drawable.bg_pill_option_selected
                : R.drawable.bg_pill_option);
        pill.setAlpha(isPro ? 1.0f : 0.70f);
        CharSequence label = pill.getText();
        if (!isPro) {
            pill.setContentDescription(activity.getString(R.string.a11y_pro_feature_suffix, label));
            ViewCompat.setStateDescription(pill, activity.getString(R.string.a11y_state_locked));
        } else {
            pill.setContentDescription(label);
            ViewCompat.setStateDescription(pill, selected
                    ? activity.getString(R.string.a11y_state_selected)
                    : null);
        }
        pill.setOnClickListener(v -> {
            if (callbacks.isCaptureActive()) {
                Toast.makeText(activity, R.string.input_locked_while_recording,
                        Toast.LENGTH_SHORT).show();
                return;
            }
            if (!isPro) {
                callbacks.onRequestProUpgrade(activity, anchorView);
                return;
            }
            callbacks.onMicDirectionChanged(directionValue);
            rebind.run();
        });
    }

    private static void updateGainLabels(@NonNull Context ctx,
                                         @NonNull TextView gainValue,
                                         @NonNull SeekBar gainSlider,
                                         float gainDb,
                                         boolean isPro) {
        if (Math.abs(gainDb) < 0.05f) {
            gainValue.setText(R.string.input_gain_unity);
            ViewCompat.setStateDescription(gainSlider, isPro
                    ? ctx.getString(R.string.a11y_gain_unity)
                    : ctx.getString(R.string.a11y_state_locked));
        } else {
            String signed = String.format(Locale.getDefault(), "%+.1f", gainDb);
            gainValue.setText(ctx.getString(R.string.input_gain_value_fmt, signed));
            ViewCompat.setStateDescription(gainSlider, isPro
                    ? ctx.getString(R.string.a11y_gain_db_fmt, signed)
                    : ctx.getString(R.string.a11y_state_locked));
        }
    }

    @DrawableRes
    public static int iconForCategory(@NonNull AudioInputDevice.Category category) {
        switch (category) {
            case USB_INTERFACE:
                return R.drawable.ic_usb_mic;
            case WIRED_HEADSET:
                return R.drawable.ic_headphones;
            case BLUETOOTH_BLE:
            case BLUETOOTH_SCO:
                return R.drawable.ic_bluetooth;
            default:
                return R.drawable.ic_mic;
        }
    }

    @NonNull
    public static String resolveDeviceLabel(@NonNull Context ctx, @NonNull DeviceOption opt) {
        if (opt.isAutoDefault()) {
            return ctx.getString(R.string.input_default_name);
        }
        if (opt.displayName != null && !opt.displayName.trim().isEmpty()) {
            return opt.displayName.trim();
        }
        if (opt.category == AudioInputDevice.Category.BLUETOOTH_BLE) {
            return ctx.getString(R.string.input_bt_redacted_ble);
        }
        if (opt.category == AudioInputDevice.Category.BLUETOOTH_SCO) {
            return ctx.getString(R.string.input_bt_redacted_sco);
        }
        return categorySubtitle(ctx, opt.category);
    }

    @NonNull
    private static String resolveDeviceSubtitle(@NonNull Context ctx, @NonNull DeviceOption opt) {
        if (opt.isBluetooth() && opt.requiresBluetoothPermission) {
            return ctx.getString(R.string.input_bt_perm_needed);
        }
        return categorySubtitle(ctx, opt.category);
    }

    @NonNull
    public static String categorySubtitle(@NonNull Context ctx,
                                          @NonNull AudioInputDevice.Category category) {
        switch (category) {
            case AUTO_DEFAULT:
                return ctx.getString(R.string.input_default_sub);
            case BUILTIN_PRIMARY:
                return ctx.getString(R.string.input_cat_builtin_primary);
            case BUILTIN_SECONDARY:
                return ctx.getString(R.string.input_cat_builtin_secondary);
            case WIRED_HEADSET:
                return ctx.getString(R.string.input_cat_wired);
            case USB_INTERFACE:
                return ctx.getString(R.string.input_cat_usb);
            case BLUETOOTH_BLE:
                return ctx.getString(R.string.input_cat_bt_ble);
            case BLUETOOTH_SCO:
                return ctx.getString(R.string.input_cat_bt_sco);
            default:
                return ctx.getString(R.string.input_cat_builtin_primary);
        }
    }

    @NonNull
    public static String formatSampleRateShort(int sampleRate) {
        if (sampleRate == 44100) {
            return String.format(Locale.getDefault(), "%.1f", 44.1f);
        }
        return String.format(Locale.getDefault(), "%d", sampleRate / 1000);
    }

    @NonNull
    public static String formatSampleRateLabel(@NonNull Context ctx, int sampleRate) {
        if (sampleRate == 44100) return ctx.getString(R.string.input_rate_44100);
        if (sampleRate == 96000) return ctx.getString(R.string.input_rate_96000);
        return ctx.getString(R.string.input_rate_48000);
    }

    public static float clampGainDb(float db) {
        return Math.max(GAIN_MIN_DB, Math.min(GAIN_MAX_DB, db));
    }

    public static int gainDbToProgress(float db) {
        return Math.max(0, Math.min(GAIN_STEPS, Math.round((clampGainDb(db) - GAIN_MIN_DB) * 2.0f)));
    }

    public static float progressToGainDb(int progress) {
        int clamped = Math.max(0, Math.min(GAIN_STEPS, progress));
        return GAIN_MIN_DB + (clamped * 0.5f);
    }

    public static float clampMicFieldDim(float dim) {
        return Math.max(-1.0f, Math.min(1.0f, dim));
    }

    public static int micFieldDimToProgress(float dim) {
        return Math.max(0, Math.min(FIELD_DIM_STEPS,
                Math.round((clampMicFieldDim(dim) + 1.0f) * 10.0f)));
    }

    public static float progressToMicFieldDim(int progress) {
        int clamped = Math.max(0, Math.min(FIELD_DIM_STEPS, progress));
        return (clamped - 10) / 10.0f;
    }

    private static void updateMicFieldDimLabels(@NonNull Context ctx,
                                                @NonNull TextView valueTv,
                                                @NonNull SeekBar slider,
                                                float dim,
                                                boolean isPro) {
        float clamped = clampMicFieldDim(dim);
        if (Math.abs(clamped) < 0.05f) {
            valueTv.setText(R.string.input_mic_field_dim_neutral);
            ViewCompat.setStateDescription(slider, isPro
                    ? ctx.getString(R.string.a11y_mic_field_dim_neutral)
                    : ctx.getString(R.string.a11y_state_locked));
        } else if (clamped < 0f) {
            int pct = Math.round(Math.abs(clamped) * 100f);
            valueTv.setText(ctx.getString(R.string.input_mic_field_dim_wide_fmt, pct));
            ViewCompat.setStateDescription(slider, isPro
                    ? ctx.getString(R.string.a11y_mic_field_dim_wide_fmt, pct)
                    : ctx.getString(R.string.a11y_state_locked));
        } else {
            int pct = Math.round(clamped * 100f);
            valueTv.setText(ctx.getString(R.string.input_mic_field_dim_narrow_fmt, pct));
            ViewCompat.setStateDescription(slider, isPro
                    ? ctx.getString(R.string.a11y_mic_field_dim_narrow_fmt, pct)
                    : ctx.getString(R.string.a11y_state_locked));
        }
    }

    @NonNull
    public static String categoryShortTag(@NonNull Context ctx,
                                          @NonNull AudioInputDevice.Category category) {
        switch (category) {
            case USB_INTERFACE:
                return ctx.getString(R.string.input_cat_short_usb);
            case BLUETOOTH_BLE:
                return ctx.getString(R.string.input_cat_short_ble);
            case BLUETOOTH_SCO:
                return ctx.getString(R.string.input_cat_short_bt);
            case WIRED_HEADSET:
                return ctx.getString(R.string.input_cat_short_wired);
            case BUILTIN_PRIMARY:
            case BUILTIN_SECONDARY:
                return ctx.getString(R.string.input_cat_builtin_primary);
            default:
                return ctx.getString(R.string.input_default_name);
        }
    }

    private static boolean isUsbMonitorWarned(@NonNull Context ctx) {
        SharedPreferences prefs = ctx.getApplicationContext()
                .getSharedPreferences(PREFS_INPUT_ROUTING, Context.MODE_PRIVATE);
        return prefs.getBoolean(PREF_USB_MONITOR_WARNED, false);
    }

    private static void markUsbMonitorWarned(@NonNull Context ctx) {
        SharedPreferences prefs = ctx.getApplicationContext()
                .getSharedPreferences(PREFS_INPUT_ROUTING, Context.MODE_PRIVATE);
        prefs.edit().putBoolean(PREF_USB_MONITOR_WARNED, true).apply();
    }
}
