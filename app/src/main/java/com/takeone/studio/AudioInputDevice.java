package com.takeone.studio;

import android.media.MediaRecorder;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.Arrays;
import java.util.Objects;

/**
 * Immutable model of a selectable audio input endpoint for TakeOne Phase 2
 * hardware microphone switching and Pro input routing.
 */
public final class AudioInputDevice {

    public enum Category {
        AUTO_DEFAULT,       // System default routing (Free v1.3.0 parity)
        BUILTIN_PRIMARY,    // Distinct TYPE_BUILTIN_MIC endpoint (AudioSource.MIC / UNPROCESSED)
        BUILTIN_SECONDARY,  // Distinct HAL-exposed TYPE_BUILTIN_MIC or CAMCORDER profile
        WIRED_HEADSET,      // TYPE_WIRED_HEADSET, TYPE_LINE_ANALOG, TYPE_AUX_LINE
        USB_INTERFACE,      // TYPE_USB_DEVICE, TYPE_USB_HEADSET, TYPE_USB_ACCESSORY
        BLUETOOTH_BLE,      // TYPE_BLE_HEADSET (API 31+)
        BLUETOOTH_SCO       // TYPE_BLUETOOTH_SCO (API 24+)
    }

    public enum InputChannelMode {
        AUTO_STEREO,        // Match preset / hardware stereo
        MONO_MIX,           // (L + R) * 0.5f
        MONO_CH1,           // Left / XLR Input 1 only (unity gain)
        MONO_CH2            // Right / XLR Input 2 only (unity gain)
    }

    public static final int AUTO_DEVICE_ID = -1;
    public static final int AUTO_DEVICE_TYPE = -1;
    public static final String DEFAULT_AUTO_DISPLAY_NAME = "System Default";

    public final int deviceId;                 // Ephemeral AudioDeviceInfo.getId() (-1 for AUTO_DEFAULT)
    public final int androidDeviceType;        // AudioDeviceInfo.getType() (-1 for AUTO_DEFAULT)
    public final String deviceAddress;         // AudioDeviceInfo.getAddress() (API 28+, else "")
    public final String inputDeviceKey;        // Stable persisted key: category|type|address|productName (null for AUTO_DEFAULT)
    public final Category category;
    public final int preferredAudioSource;     // MIC / UNPROCESSED / CAMCORDER
    public final String displayName;           // Sanitized product name or localized fallback
    public final int[] supportedSampleRates;   // Empty array => arbitrary / probe via getMinBufferSize
    public final int[] supportedChannelCounts; // e.g., [1], [2], [1, 2]
    public final boolean supportsMicDirection; // Optimistic on API 29+ TYPE_BUILTIN_MIC via SharedPreferences cache (default true; never HAL-probed during enumeration)
    public final boolean requiresBluetoothPermission;

    public AudioInputDevice(int deviceId,
                            int androidDeviceType,
                            @Nullable String deviceAddress,
                            @Nullable String inputDeviceKey,
                            @NonNull Category category,
                            int preferredAudioSource,
                            @NonNull String displayName,
                            @Nullable int[] supportedSampleRates,
                            @Nullable int[] supportedChannelCounts,
                            boolean supportsMicDirection,
                            boolean requiresBluetoothPermission) {
        this.deviceId = deviceId;
        this.androidDeviceType = androidDeviceType;
        this.deviceAddress = deviceAddress != null ? deviceAddress : "";
        this.inputDeviceKey = inputDeviceKey;
        this.category = Objects.requireNonNull(category, "category");
        this.preferredAudioSource = preferredAudioSource;
        this.displayName = displayName != null && !displayName.isEmpty()
                ? displayName : DEFAULT_AUTO_DISPLAY_NAME;
        this.supportedSampleRates = supportedSampleRates != null
                ? Arrays.copyOf(supportedSampleRates, supportedSampleRates.length)
                : new int[0];
        this.supportedChannelCounts = supportedChannelCounts != null
                ? Arrays.copyOf(supportedChannelCounts, supportedChannelCounts.length)
                : new int[0];
        this.supportsMicDirection = supportsMicDirection;
        this.requiresBluetoothPermission = requiresBluetoothPermission;
    }

    /** Creates the canonical System Default (AUTO_DEFAULT) entry. */
    @NonNull
    public static AudioInputDevice autoDefault() {
        return autoDefault(DEFAULT_AUTO_DISPLAY_NAME);
    }

    /** Creates the System Default (AUTO_DEFAULT) entry with a localized display name. */
    @NonNull
    public static AudioInputDevice autoDefault(@Nullable String displayName) {
        String label = (displayName != null && !displayName.trim().isEmpty())
                ? displayName.trim() : DEFAULT_AUTO_DISPLAY_NAME;
        return new AudioInputDevice(
                AUTO_DEVICE_ID,
                AUTO_DEVICE_TYPE,
                "",
                null,
                Category.AUTO_DEFAULT,
                MediaRecorder.AudioSource.MIC,
                label,
                new int[0],
                new int[0],
                false,
                false);
    }

    /**
     * Builds the stable persisted key {@code category|type|address|productName}
     * used by {@link AudioInputCatalog} to re-resolve hardware endpoints across restarts.
     */
    @NonNull
    public static String buildInputDeviceKey(@NonNull Category category,
                                             int androidDeviceType,
                                             @Nullable String address,
                                             @Nullable String productName) {
        String safeAddr = address != null ? address.replace('|', '_') : "";
        String safeName = productName != null ? productName.trim().replace('|', '_') : "";
        return category.name() + "|" + androidDeviceType + "|" + safeAddr + "|" + safeName;
    }

    public boolean isAutoDefault() {
        return category == Category.AUTO_DEFAULT;
    }

    public boolean isBluetooth() {
        return category == Category.BLUETOOTH_BLE || category == Category.BLUETOOTH_SCO;
    }

    public boolean isBuiltIn() {
        return category == Category.BUILTIN_PRIMARY || category == Category.BUILTIN_SECONDARY;
    }

    public boolean isUsb() {
        return category == Category.USB_INTERFACE;
    }

    public boolean isWired() {
        return category == Category.WIRED_HEADSET;
    }

    /**
     * Returns true when this device explicitly advertises only mono capture
     * ({@code [1]}). Devices reporting an empty channel-count array return false.
     */
    public boolean isMonoOnly() {
        if (supportedChannelCounts.length == 0) return false;
        boolean hasMono = false;
        for (int ch : supportedChannelCounts) {
            if (ch > 1) return false;
            if (ch == 1) hasMono = true;
        }
        return hasMono;
    }

    /**
     * Returns true if {@code sampleRate} is supported by this device. When
     * {@link #supportedSampleRates} is empty, the HAL allows arbitrary rates
     * (probed via {@code AudioRecord.getMinBufferSize}), so this returns true.
     */
    public boolean supportsSampleRate(int sampleRate) {
        if (sampleRate <= 0) return false;
        if (supportedSampleRates.length == 0) return true;
        for (int sr : supportedSampleRates) {
            if (sr == sampleRate) return true;
        }
        return false;
    }

    /** Defensive copy of supported sample rates. */
    @NonNull
    public int[] getSupportedSampleRates() {
        return Arrays.copyOf(supportedSampleRates, supportedSampleRates.length);
    }

    /** Defensive copy of supported channel counts. */
    @NonNull
    public int[] getSupportedChannelCounts() {
        return Arrays.copyOf(supportedChannelCounts, supportedChannelCounts.length);
    }

    /** Parses an {@link InputChannelMode} safely, defaulting to {@link InputChannelMode#AUTO_STEREO}. */
    @NonNull
    public static InputChannelMode parseChannelMode(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return InputChannelMode.AUTO_STEREO;
        try {
            return InputChannelMode.valueOf(raw);
        } catch (IllegalArgumentException ignored) {
            return InputChannelMode.AUTO_STEREO;
        }
    }

    public static final class Builder {
        private int deviceId = AUTO_DEVICE_ID;
        private int androidDeviceType = AUTO_DEVICE_TYPE;
        private String deviceAddress = "";
        private String inputDeviceKey;
        private Category category = Category.AUTO_DEFAULT;
        private int preferredAudioSource = MediaRecorder.AudioSource.MIC;
        private String displayName = DEFAULT_AUTO_DISPLAY_NAME;
        private int[] supportedSampleRates = new int[0];
        private int[] supportedChannelCounts = new int[0];
        private boolean supportsMicDirection = false;
        private boolean requiresBluetoothPermission = false;

        public Builder setDeviceId(int deviceId) {
            this.deviceId = deviceId;
            return this;
        }

        public Builder setAndroidDeviceType(int androidDeviceType) {
            this.androidDeviceType = androidDeviceType;
            return this;
        }

        public Builder setDeviceAddress(@Nullable String deviceAddress) {
            this.deviceAddress = deviceAddress != null ? deviceAddress : "";
            return this;
        }

        public Builder setInputDeviceKey(@Nullable String inputDeviceKey) {
            this.inputDeviceKey = inputDeviceKey;
            return this;
        }

        public Builder setCategory(@NonNull Category category) {
            this.category = Objects.requireNonNull(category, "category");
            return this;
        }

        public Builder setPreferredAudioSource(int preferredAudioSource) {
            this.preferredAudioSource = preferredAudioSource;
            return this;
        }

        public Builder setDisplayName(@NonNull String displayName) {
            this.displayName = displayName;
            return this;
        }

        public Builder setSupportedSampleRates(@Nullable int[] supportedSampleRates) {
            this.supportedSampleRates = supportedSampleRates != null
                    ? Arrays.copyOf(supportedSampleRates, supportedSampleRates.length)
                    : new int[0];
            return this;
        }

        public Builder setSupportedChannelCounts(@Nullable int[] supportedChannelCounts) {
            this.supportedChannelCounts = supportedChannelCounts != null
                    ? Arrays.copyOf(supportedChannelCounts, supportedChannelCounts.length)
                    : new int[0];
            return this;
        }

        public Builder setSupportsMicDirection(boolean supportsMicDirection) {
            this.supportsMicDirection = supportsMicDirection;
            return this;
        }

        public Builder setRequiresBluetoothPermission(boolean requiresBluetoothPermission) {
            this.requiresBluetoothPermission = requiresBluetoothPermission;
            return this;
        }

        @NonNull
        public AudioInputDevice build() {
            String key = inputDeviceKey;
            if (key == null && category != Category.AUTO_DEFAULT) {
                key = buildInputDeviceKey(category, androidDeviceType, deviceAddress, displayName);
            }
            return new AudioInputDevice(
                    deviceId,
                    androidDeviceType,
                    deviceAddress,
                    key,
                    category,
                    preferredAudioSource,
                    displayName,
                    supportedSampleRates,
                    supportedChannelCounts,
                    supportsMicDirection,
                    requiresBluetoothPermission);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof AudioInputDevice)) return false;
        AudioInputDevice that = (AudioInputDevice) o;
        return deviceId == that.deviceId
                && androidDeviceType == that.androidDeviceType
                && preferredAudioSource == that.preferredAudioSource
                && supportsMicDirection == that.supportsMicDirection
                && requiresBluetoothPermission == that.requiresBluetoothPermission
                && Objects.equals(deviceAddress, that.deviceAddress)
                && Objects.equals(inputDeviceKey, that.inputDeviceKey)
                && category == that.category
                && Objects.equals(displayName, that.displayName)
                && Arrays.equals(supportedSampleRates, that.supportedSampleRates)
                && Arrays.equals(supportedChannelCounts, that.supportedChannelCounts);
    }

    @Override
    public int hashCode() {
        int result = Objects.hash(deviceId, androidDeviceType, deviceAddress, inputDeviceKey,
                category, preferredAudioSource, displayName, supportsMicDirection,
                requiresBluetoothPermission);
        result = 31 * result + Arrays.hashCode(supportedSampleRates);
        result = 31 * result + Arrays.hashCode(supportedChannelCounts);
        return result;
    }

    @NonNull
    @Override
    public String toString() {
        return "AudioInputDevice{"
                + "id=" + deviceId
                + ", type=" + androidDeviceType
                + ", category=" + category
                + ", name='" + displayName + '\''
                + ", key='" + inputDeviceKey + '\''
                + '}';
    }
}
