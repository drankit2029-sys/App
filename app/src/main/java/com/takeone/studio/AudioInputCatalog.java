package com.takeone.studio;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MicrophoneDirection;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Thread-safe application-scoped singleton managing audio input device
 * enumeration, hot-plug {@link AudioDeviceCallback} observation, persisted
 * routing preferences, and lapsed-Pro fallback.
 *
 * <p>Holds a single {@link AudioDeviceCallback} registered on the application
 * context's {@link AudioManager} with a main-looper {@link Handler}.
 */
public final class AudioInputCatalog {

    public static final String PREFS_NAME = "takeone_input_routing";
    public static final String PREF_INPUT_DEVICE_KEY = "pref_input_device_key";
    public static final String PREF_SESSION_SAMPLE_RATE = "pref_session_sample_rate";
    public static final String PREF_INPUT_CHANNEL_MODE = "pref_input_channel_mode";
    public static final String PREF_INPUT_GAIN_DB = "pref_input_gain_db";
    public static final String PREF_SOFT_CLIP_GUARD = "pref_soft_clip_guard";
    public static final String PREF_MIC_DIRECTION = "pref_mic_direction";
    public static final String PREF_MIC_FIELD_DIM = "pref_mic_field_dim";
    public static final String PREF_MIC_DIRECTION_SUPPORTED = "pref_mic_direction_supported";
    public static final String PREF_SEAMLESS_UNPLUG_FALLBACK = "pref_seamless_unplug_fallback";
    public static final String PREF_LIVE_MONITOR_ENABLED = "pref_live_monitor_enabled";

    public static final float MIN_GAIN_DB = -18.0f;
    public static final float MAX_GAIN_DB = 24.0f;
    public static final float DEFAULT_GAIN_DB = 0.0f;

    /** Listener notified when the connected input device list or resolved selection changes. */
    public interface Listener {
        void onDevicesChanged(@NonNull List<AudioInputDevice> devices,
                              @NonNull AudioInputDevice resolvedSelected);

        default void onExternalDeviceConnected(@NonNull AudioInputDevice device) {}

        default void onActiveDeviceDisconnected(@NonNull AudioInputDevice device,
                                                boolean seamlessSwitched,
                                                long pausedAtMs) {}

        default void onMonitorKilled(boolean unsafeOutput) {}
    }

    /** Listener notified when a mid-recording active input device disconnects. */
    public interface DisconnectListener {
        void onActiveDeviceDisconnected(@NonNull String deviceName,
                                        boolean seamlessFallbackApplied,
                                        long pausedDurationMs);
    }

    private static volatile AudioInputCatalog instance;

    private final Context appContext;
    @Nullable
    private final AudioManager audioManager;
    private final SharedPreferences prefs;
    private final Handler mainHandler;
    private final Object stateLock = new Object();

    private final CopyOnWriteArrayList<Listener> listeners = new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<DisconnectListener> disconnectListeners =
            new CopyOnWriteArrayList<>();
    private final CopyOnWriteArrayList<InputMonitorEngine.MonitorKillListener> monitorKillListeners =
            new CopyOnWriteArrayList<>();

    private List<AudioInputDevice> devices = Collections.singletonList(AudioInputDevice.autoDefault());
    private AudioInputDevice resolvedSelected = AudioInputDevice.autoDefault();
    /** Temporary session override (e.g. AUTO_DEFAULT after mid-recording unplug) without erasing saved key. */
    private volatile boolean tempFallbackToAuto = false;
    /** Lapsed-Pro session override to AUTO_DEFAULT without erasing saved key; auto-clears on Pro re-upgrade. */
    private volatile boolean lapsedProFallback = false;

    @Nullable
    private AudioDeviceCallback deviceCallback;

    private AudioInputCatalog(@NonNull Context ctx, @Nullable AudioManager am, boolean registerCallback) {
        this.appContext = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
        this.audioManager = am != null ? am
                : (AudioManager) this.appContext.getSystemService(Context.AUDIO_SERVICE);
        this.prefs = this.appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        this.mainHandler = new Handler(Looper.getMainLooper());
        refreshInternal(false);
        if (registerCallback) {
            registerAudioDeviceCallback();
        }
    }

    @NonNull
    public static AudioInputCatalog get(@NonNull Context ctx) {
        AudioInputCatalog inst = instance;
        if (inst == null) {
            synchronized (AudioInputCatalog.class) {
                inst = instance;
                if (inst == null) {
                    inst = new AudioInputCatalog(ctx, null, true);
                    instance = inst;
                }
            }
        }
        return inst;
    }

    /** Package-private test factory allowing custom AudioManager injection. */
    @NonNull
    static AudioInputCatalog createForTesting(@NonNull Context ctx, @Nullable AudioManager am) {
        AudioInputCatalog catalog = new AudioInputCatalog(ctx, am, true);
        synchronized (AudioInputCatalog.class) {
            instance = catalog;
        }
        return catalog;
    }

    /** Package-private reset hook for unit tests. */
    static void resetForTesting() {
        AudioInputCatalog old;
        synchronized (AudioInputCatalog.class) {
            old = instance;
            instance = null;
        }
        if (old != null) {
            old.unregisterAudioDeviceCallback();
        }
    }

    @SuppressLint("NewApi")
    private void registerAudioDeviceCallback() {
        if (audioManager == null || HardwareApiManager.sdkInt() < Build.VERSION_CODES.M) return;
        AudioDeviceCallback cb = new AudioDeviceCallback() {
            @Override
            public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                handleDevicesAdded(addedDevices);
            }

            @Override
            public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                handleDevicesRemoved(removedDevices);
            }
        };
        try {
            audioManager.registerAudioDeviceCallback(cb, mainHandler);
            deviceCallback = cb;
        } catch (Throwable ignored) {}
    }

    @SuppressLint("NewApi")
    private void unregisterAudioDeviceCallback() {
        AudioDeviceCallback cb = deviceCallback;
        deviceCallback = null;
        if (cb != null && audioManager != null && HardwareApiManager.sdkInt() >= Build.VERSION_CODES.M) {
            try {
                audioManager.unregisterAudioDeviceCallback(cb);
            } catch (Throwable ignored) {}
        }
    }

    /** Package-private hook for tests and AudioDeviceCallback. */
    void handleDevicesAdded(@Nullable AudioDeviceInfo[] addedDevices) {
        RecordingEngine.get().invalidateOpenCache();
        List<AudioInputDevice> prevDevices = getDevices();
        Set<Integer> prevIds = new HashSet<>();
        for (AudioInputDevice d : prevDevices) {
            if (!d.isAutoDefault()) {
                prevIds.add(d.deviceId);
            }
        }
        if (isProSafe()) {
            lapsedProFallback = false;
        }
        // Enumerate once, clearing tempFallbackToAuto before resolving selection and notifying once.
        refreshInternal(true, true, addedDevices == null);

        List<AudioInputDevice> currentDevices = getDevices();
        for (AudioInputDevice device : currentDevices) {
            if (!isExternalCategory(device.category)) continue;
            if (!prevIds.contains(device.deviceId)) {
                for (Listener l : listeners) {
                    mainHandler.post(() -> {
                        try {
                            l.onExternalDeviceConnected(device);
                        } catch (Throwable ignored) {}
                    });
                }
            }
        }
    }

    private static boolean isExternalCategory(@NonNull AudioInputDevice.Category category) {
        return category == AudioInputDevice.Category.USB_INTERFACE
                || category == AudioInputDevice.Category.WIRED_HEADSET
                || category == AudioInputDevice.Category.BLUETOOTH_BLE
                || category == AudioInputDevice.Category.BLUETOOTH_SCO;
    }

    @SuppressLint("InlinedApi")
    @NonNull
    static AudioInputDevice.Category categoryForAndroidType(int androidDeviceType) {
        switch (androidDeviceType) {
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_LINE_ANALOG:
            case AudioDeviceInfo.TYPE_AUX_LINE:
                return AudioInputDevice.Category.WIRED_HEADSET;
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                return AudioInputDevice.Category.USB_INTERFACE;
            case AudioDeviceInfo.TYPE_BLE_HEADSET:
                return AudioInputDevice.Category.BLUETOOTH_BLE;
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                return AudioInputDevice.Category.BLUETOOTH_SCO;
            case AudioDeviceInfo.TYPE_BUILTIN_MIC:
                return AudioInputDevice.Category.BUILTIN_PRIMARY;
            default:
                return AudioInputDevice.Category.USB_INTERFACE;
        }
    }

    /** Package-private hook for tests and AudioDeviceCallback. */
    void handleDevicesRemoved(@Nullable AudioDeviceInfo[] removedDevices) {
        RecordingEngine.get().invalidateOpenCache();

        // Unconditionally persist pref_live_monitor_enabled = false if no safe monitoring
        // output remains, decoupled from StudioFragment's view lifecycle.
        if (audioManager != null
                && HardwareApiManager.get().findBestSafeMonitoringOutput(audioManager) == null) {
            if (isLiveMonitorEnabled()) {
                setLiveMonitorEnabled(false);
                notifyMonitorKilled("Headphones disconnected");
            }
        }

        // Snapshot previous devices before refresh so we have display names for removed IDs.
        List<AudioInputDevice> prevDevices = getDevices();
        refreshInternal(true);

        if (removedDevices != null && removedDevices.length > 0) {
            RecordingEngine engine = RecordingEngine.get();
            if (engine.isStartingOrRecording()) {
                for (AudioDeviceInfo removed : removedDevices) {
                    if (removed == null) continue;
                    AudioInputDevice removedModel = resolveRemovedDevice(removed, prevDevices);
                    boolean handled = engine.onActiveInputDeviceRemoved(appContext, removedModel);
                    if (handled) {
                        break;
                    }
                }
            }
        }
    }

    @NonNull
    private static AudioInputDevice resolveRemovedDevice(@NonNull AudioDeviceInfo removed,
                                                         @NonNull List<AudioInputDevice> prevDevices) {
        int id = removed.getId();
        for (AudioInputDevice d : prevDevices) {
            if (d.deviceId == id) return d;
        }
        int type = removed.getType();
        return new AudioInputDevice.Builder()
                .setDeviceId(id)
                .setAndroidDeviceType(type)
                .setCategory(categoryForAndroidType(type))
                .setDisplayName(resolveRemovedName(removed, prevDevices))
                .build();
    }

    @NonNull
    private static String resolveRemovedName(@NonNull AudioDeviceInfo removed,
                                             @NonNull List<AudioInputDevice> prevDevices) {
        int id = removed.getId();
        for (AudioInputDevice d : prevDevices) {
            if (d.deviceId == id) return d.displayName;
        }
        CharSequence prod = null;
        try {
            prod = removed.getProductName();
        } catch (Throwable ignored) {}
        if (prod != null && !prod.toString().trim().isEmpty()) {
            return prod.toString().trim();
        }
        return "Audio input";
    }

    /**
     * Re-enumerates connected hardware input devices immediately (e.g., on
     * {@code MainActivity.onResume()} or after {@code BLUETOOTH_CONNECT} grant)
     * and dispatches updated snapshots to listeners.
     */
    public void refresh() {
        refreshInternal(true);
    }

    private void refreshInternal(boolean notify) {
        refreshInternal(notify, false, false);
    }

    private void refreshInternal(boolean notify, boolean checkClearTempFallback, boolean forceClearTempFallback) {
        List<AudioInputDevice> enumerated = HardwareApiManager.get()
                .enumerateInputDevices(appContext, audioManager);
        List<AudioInputDevice> immutable = Collections.unmodifiableList(new ArrayList<>(enumerated));
        boolean isPro = isProSafe();
        if (isPro && lapsedProFallback) {
            lapsedProFallback = false;
        }
        String savedKey = getSavedInputDeviceKey();
        if (checkClearTempFallback && isPro && tempFallbackToAuto) {
            if (forceClearTempFallback || savedKey == null || savedKey.isEmpty()
                    || !resolveBySavedKey(immutable, savedKey).isAutoDefault()) {
                tempFallbackToAuto = false;
            }
        }
        AudioInputDevice resolved = (!isPro || tempFallbackToAuto || lapsedProFallback)
                ? immutable.get(0)
                : resolveBySavedKey(immutable, savedKey);

        synchronized (stateLock) {
            this.devices = immutable;
            this.resolvedSelected = resolved;
        }
        if (notify) {
            dispatchDevicesChanged(immutable, resolved);
        }
    }

    @NonNull
    private static AudioInputDevice resolveBySavedKey(@NonNull List<AudioInputDevice> list,
                                                      @Nullable String savedKey) {
        if (list.isEmpty()) return AudioInputDevice.autoDefault();
        if (savedKey == null || savedKey.isEmpty()) {
            return list.get(0);
        }
        // 1. Exact inputDeviceKey match
        for (AudioInputDevice d : list) {
            if (savedKey.equals(d.inputDeviceKey)) {
                return d;
            }
        }
        // 2. Fallback to (category, androidDeviceType, productName) if address changed across reboot
        String[] parts = savedKey.split("\\|", -1);
        if (parts.length >= 4) {
            String catName = parts[0];
            int type = -1;
            try {
                type = Integer.parseInt(parts[1]);
            } catch (NumberFormatException ignored) {}
            String prodName = parts[3];
            for (AudioInputDevice d : list) {
                if (d.isAutoDefault()) continue;
                String candProd = d.displayName;
                if (d.inputDeviceKey != null) {
                    String[] candParts = d.inputDeviceKey.split("\\|", -1);
                    if (candParts.length >= 4 && !candParts[3].isEmpty()) {
                        candProd = candParts[3];
                    }
                }
                if (d.category.name().equals(catName)
                        && d.androidDeviceType == type
                        && (prodName.isEmpty()
                                || prodName.equalsIgnoreCase(candProd)
                                || prodName.equalsIgnoreCase(d.displayName))) {
                    return d;
                }
            }
        }
        // 3. Graceful fallback to AUTO_DEFAULT without erasing saved key
        return list.get(0);
    }

    private void dispatchDevicesChanged(@NonNull List<AudioInputDevice> snapshot,
                                        @NonNull AudioInputDevice selected) {
        Runnable task = () -> {
            for (Listener l : listeners) {
                try {
                    l.onDevicesChanged(snapshot, selected);
                } catch (Throwable ignored) {}
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) {
            task.run();
        } else {
            mainHandler.post(task);
        }
    }

    void notifyActiveDeviceDisconnected(@NonNull String deviceName,
                                        boolean seamlessFallbackApplied,
                                        long pausedDurationMs) {
        AudioInputDevice fallbackModel = new AudioInputDevice.Builder()
                .setCategory(AudioInputDevice.Category.USB_INTERFACE)
                .setDisplayName(deviceName)
                .build();
        notifyActiveDeviceDisconnected(fallbackModel, seamlessFallbackApplied, pausedDurationMs);
    }

    void notifyActiveDeviceDisconnected(@NonNull AudioInputDevice disconnectedDevice,
                                        boolean seamlessFallbackApplied,
                                        long pausedDurationMs) {
        if (!seamlessFallbackApplied) {
            // Switch active routing selection for next Resume to AUTO_DEFAULT
            // while preserving the user's saved pref_input_device_key.
            tempFallbackToAuto = true;
            synchronized (stateLock) {
                if (!devices.isEmpty()) {
                    resolvedSelected = devices.get(0);
                }
            }
            dispatchDevicesChanged(getDevices(), getSelectedDevice());
        }
        final String deviceName = disconnectedDevice.displayName;
        for (DisconnectListener l : disconnectListeners) {
            mainHandler.post(() -> {
                try {
                    l.onActiveDeviceDisconnected(
                            deviceName, seamlessFallbackApplied, pausedDurationMs);
                } catch (Throwable ignored) {}
            });
        }
        for (Listener l : listeners) {
            mainHandler.post(() -> {
                try {
                    l.onActiveDeviceDisconnected(
                            disconnectedDevice, seamlessFallbackApplied, pausedDurationMs);
                } catch (Throwable ignored) {}
            });
        }
    }

    void notifyMonitorKilled(@Nullable String reason) {
        for (InputMonitorEngine.MonitorKillListener l : monitorKillListeners) {
            mainHandler.post(() -> {
                try {
                    l.onMonitoringKilled(reason);
                } catch (Throwable ignored) {}
            });
        }
        for (Listener l : listeners) {
            mainHandler.post(() -> {
                try {
                    l.onMonitorKilled(true);
                } catch (Throwable ignored) {}
            });
        }
    }

    // ---- Listeners ----

    public void addListener(@NonNull Listener listener) {
        listeners.addIfAbsent(listener);
    }

    public void removeListener(@NonNull Listener listener) {
        listeners.remove(listener);
    }

    public void addDisconnectListener(@NonNull DisconnectListener listener) {
        disconnectListeners.addIfAbsent(listener);
    }

    public void removeDisconnectListener(@NonNull DisconnectListener listener) {
        disconnectListeners.remove(listener);
    }

    public void addMonitorKillListener(@NonNull InputMonitorEngine.MonitorKillListener listener) {
        monitorKillListeners.addIfAbsent(listener);
    }

    public void removeMonitorKillListener(@NonNull InputMonitorEngine.MonitorKillListener listener) {
        monitorKillListeners.remove(listener);
    }

    // ---- Queries & Selection ----

    @NonNull
    public List<AudioInputDevice> getDevices() {
        synchronized (stateLock) {
            return devices;
        }
    }

    @NonNull
    public AudioInputDevice getSelectedDevice() {
        synchronized (stateLock) {
            return resolvedSelected;
        }
    }

    /**
     * Returns the effective {@link AudioInputDevice} for capture, enforcing Free
     * tier fallback to {@code AUTO_DEFAULT} when {@code !isPro}.
     */
    @NonNull
    public AudioInputDevice getSelectedDeviceForCapture(boolean isPro) {
        if (!isPro) {
            return AudioInputDevice.autoDefault();
        }
        return getSelectedDevice();
    }

    @NonNull
    public String getSavedInputDeviceKey() {
        return prefs.getString(PREF_INPUT_DEVICE_KEY, "");
    }

    /**
     * Selects an input device and persists its stable {@code inputDeviceKey}.
     * Enforces Free vs Pro gating: non-AUTO_DEFAULT selections require {@code isPro == true}.
     *
     * @return {@code true} if selection succeeded, {@code false} if blocked by Free tier.
     */
    public boolean selectDevice(@NonNull AudioInputDevice device, boolean isPro) {
        if (!device.isAutoDefault() && !isPro) {
            return false;
        }
        tempFallbackToAuto = false;
        lapsedProFallback = false;
        String key = device.isAutoDefault() || device.inputDeviceKey == null
                ? "" : device.inputDeviceKey;
        prefs.edit().putString(PREF_INPUT_DEVICE_KEY, key).apply();
        synchronized (stateLock) {
            this.resolvedSelected = device;
        }
        RecordingEngine.get().invalidateOpenCache();
        dispatchDevicesChanged(getDevices(), device);
        return true;
    }

    private boolean isProSafe() {
        return isProSafe(appContext);
    }

    private boolean isProSafe(@Nullable Context ctx) {
        if (ctx == null) return false;
        try {
            return ProEntitlementManager.get(ctx).isPro();
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Convenience overload checking {@link ProEntitlementManager#isPro()}. */
    public boolean selectDevice(@NonNull AudioInputDevice device) {
        return selectDevice(device, isProSafe());
    }

    /**
     * Returns true ONLY when the user should be prompted for {@code BLUETOOTH_CONNECT}:
     * never prompts when an explicit non-BT mic (Built-in / Wired / USB-C) is selected.
     */
    public boolean shouldPromptBluetoothForSelection(@Nullable Context ctx,
                                                     @Nullable AudioManager am) {
        return shouldPromptBluetoothForSelection(ctx, am, isProSafe(ctx));
    }

    /**
     * Testable overload allowing explicit {@code isPro} tier injection.
     * Returns true ONLY when the user should be prompted for {@code BLUETOOTH_CONNECT}:
     * never prompts when an explicit non-BT mic (Built-in / Wired / USB-C) is selected.
     */
    public boolean shouldPromptBluetoothForSelection(@Nullable Context ctx,
                                                     @Nullable AudioManager am,
                                                     boolean isPro) {
        if (ctx == null || am == null || HardwareApiManager.sdkInt() < Build.VERSION_CODES.S) {
            return false;
        }
        if (PermissionsHelper.hasBluetoothConnectPermission(ctx)) {
            return false;
        }
        AudioInputDevice selected = getSelectedDeviceForCapture(isPro);
        if (!selected.isAutoDefault() && !selected.isBluetooth()) {
            return false;
        }
        return HardwareApiManager.get().findBluetoothInputDevice(am) != null;
    }

    /**
     * Applies lapsed-Pro fallback without erasing the user's persisted
     * {@code pref_input_device_key} so re-upgrading restores their saved hardware choice.
     */
    public void applyLapsedProFallback() {
        setLiveMonitorEnabled(false);
        lapsedProFallback = true;
        synchronized (stateLock) {
            if (!devices.isEmpty()) {
                resolvedSelected = devices.get(0);
            }
        }
        RecordingEngine.get().invalidateOpenCache();
        dispatchDevicesChanged(getDevices(), getSelectedDevice());
    }

    /**
     * Clears lapsed-Pro fallback (e.g., when a lapsed-Pro user re-upgrades in-session)
     * and triggers a refresh so {@code resolvedSelected} immediately restores from
     * {@code pref_input_device_key}.
     */
    public void clearLapsedProFallback() {
        lapsedProFallback = false;
        RecordingEngine.get().invalidateOpenCache();
        refresh();
    }

    // ---- Persisted Pro & Routing Preferences ----

    public int getSelectedSampleRate() {
        return getSessionSampleRate();
    }

    public boolean setSelectedSampleRate(int sampleRate) {
        return setSessionSampleRate(sampleRate);
    }

    public boolean hasSafeMonitoringOutput() {
        return HardwareApiManager.get().findBestSafeMonitoringOutput(audioManager) != null;
    }

    @SuppressLint("InlinedApi")
    public boolean isSafeMonitoringOutputUsb() {
        AudioDeviceInfo dev = HardwareApiManager.get().findBestSafeMonitoringOutput(audioManager);
        if (dev == null) return false;
        int type = dev.getType();
        return type == AudioDeviceInfo.TYPE_USB_DEVICE
                || (HardwareApiManager.sdkInt() >= Build.VERSION_CODES.O
                && type == AudioDeviceInfo.TYPE_USB_HEADSET);
    }

    public int getSessionSampleRate() {
        int sr = prefs.getInt(PREF_SESSION_SAMPLE_RATE, RecordingEngine.DEFAULT_SAMPLE_RATE);
        return RecordingEngine.isSupportedSessionRate(sr) ? sr : RecordingEngine.DEFAULT_SAMPLE_RATE;
    }

    public int getEffectiveSessionSampleRate(boolean isPro) {
        if (!isPro) return RecordingEngine.DEFAULT_SAMPLE_RATE;
        return getSessionSampleRate();
    }

    public boolean setSessionSampleRate(int sampleRate, boolean isPro) {
        if (!RecordingEngine.isSupportedSessionRate(sampleRate)) return false;
        if (sampleRate != RecordingEngine.DEFAULT_SAMPLE_RATE && !isPro) return false;
        prefs.edit().putInt(PREF_SESSION_SAMPLE_RATE, sampleRate).apply();
        return true;
    }

    public boolean setSessionSampleRate(int sampleRate) {
        return setSessionSampleRate(sampleRate, isProSafe());
    }

    @NonNull
    public AudioInputDevice.InputChannelMode getInputChannelMode() {
        String raw = prefs.getString(PREF_INPUT_CHANNEL_MODE,
                AudioInputDevice.InputChannelMode.AUTO_STEREO.name());
        return AudioInputDevice.parseChannelMode(raw);
    }

    @NonNull
    public AudioInputDevice.InputChannelMode getEffectiveInputChannelMode(boolean isPro) {
        AudioInputDevice.InputChannelMode mode = getInputChannelMode();
        if (!isPro && (mode == AudioInputDevice.InputChannelMode.MONO_CH1
                || mode == AudioInputDevice.InputChannelMode.MONO_CH2)) {
            return AudioInputDevice.InputChannelMode.AUTO_STEREO;
        }
        return mode;
    }

    public boolean setInputChannelMode(@NonNull AudioInputDevice.InputChannelMode mode) {
        return setInputChannelMode(mode, isProSafe());
    }

    public boolean setInputChannelMode(@NonNull AudioInputDevice.InputChannelMode mode,
                                       boolean isPro) {
        if (!isPro && (mode == AudioInputDevice.InputChannelMode.MONO_CH1
                || mode == AudioInputDevice.InputChannelMode.MONO_CH2)) {
            return false;
        }
        prefs.edit().putString(PREF_INPUT_CHANNEL_MODE, mode.name()).apply();
        RecordingEngine.get().invalidateOpenCache();
        return true;
    }

    public float getInputGainDb() {
        float val = prefs.getFloat(PREF_INPUT_GAIN_DB, DEFAULT_GAIN_DB);
        float safe = Float.isFinite(val) ? val : DEFAULT_GAIN_DB;
        return Math.max(MIN_GAIN_DB, Math.min(MAX_GAIN_DB, safe));
    }

    public float getEffectiveInputGainDb(boolean isPro) {
        return isPro ? getInputGainDb() : 0.0f;
    }

    public boolean setInputGainDb(float gainDb) {
        return setInputGainDb(gainDb, isProSafe());
    }

    public boolean setInputGainDb(float gainDb, boolean isPro) {
        if (!isPro) return false;
        float safe = Float.isFinite(gainDb) ? gainDb : DEFAULT_GAIN_DB;
        float clamped = Math.max(MIN_GAIN_DB, Math.min(MAX_GAIN_DB, safe));
        prefs.edit().putFloat(PREF_INPUT_GAIN_DB, clamped).apply();
        RecordingEngine.get().setLiveInputGainDb(clamped);
        return true;
    }

    public boolean isSoftClipGuardEnabled() {
        return prefs.getBoolean(PREF_SOFT_CLIP_GUARD, true);
    }

    public boolean isEffectiveSoftClipGuardEnabled(boolean isPro) {
        return isPro && isSoftClipGuardEnabled();
    }

    public boolean setSoftClipGuardEnabled(boolean enabled) {
        return setSoftClipGuardEnabled(enabled, isProSafe());
    }

    public boolean setSoftClipGuardEnabled(boolean enabled, boolean isPro) {
        if (!isPro) return false;
        prefs.edit().putBoolean(PREF_SOFT_CLIP_GUARD, enabled).apply();
        RecordingEngine.get().setLiveSoftClipGuard(enabled);
        return true;
    }

    @SuppressLint("InlinedApi")
    public int getMicDirection() {
        return prefs.getInt(PREF_MIC_DIRECTION, MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED);
    }

    @SuppressLint("InlinedApi")
    public int getEffectiveMicDirection(boolean isPro) {
        return isPro ? getMicDirection() : MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED;
    }

    public boolean setMicDirection(int direction) {
        return setMicDirection(direction, isProSafe());
    }

    public boolean setMicDirection(int direction, boolean isPro) {
        if (!isPro) return false;
        prefs.edit().putInt(PREF_MIC_DIRECTION, direction).apply();
        return true;
    }

    public float getMicFieldDimension() {
        float val = prefs.getFloat(PREF_MIC_FIELD_DIM, 0.0f);
        float safe = Float.isFinite(val) ? val : 0.0f;
        return Math.max(-1.0f, Math.min(1.0f, safe));
    }

    public boolean setMicFieldDimension(float dim, boolean isPro) {
        if (!isPro) return false;
        float safe = Float.isFinite(dim) ? dim : 0.0f;
        float clamped = Math.max(-1.0f, Math.min(1.0f, safe));
        prefs.edit().putFloat(PREF_MIC_FIELD_DIM, clamped).apply();
        return true;
    }

    public boolean isMicDirectionSupported() {
        return prefs.getBoolean(PREF_MIC_DIRECTION_SUPPORTED, true);
    }

    public void setMicDirectionSupported(boolean supported) {
        prefs.edit().putBoolean(PREF_MIC_DIRECTION_SUPPORTED, supported).apply();
    }

    public boolean isSeamlessUnplugFallbackEnabled() {
        return prefs.getBoolean(PREF_SEAMLESS_UNPLUG_FALLBACK, false);
    }

    public boolean isEffectiveSeamlessUnplugFallbackEnabled(boolean isPro) {
        return isPro && isSeamlessUnplugFallbackEnabled();
    }

    public boolean setSeamlessUnplugFallbackEnabled(boolean enabled) {
        return setSeamlessUnplugFallbackEnabled(enabled, isProSafe());
    }

    public boolean setSeamlessUnplugFallbackEnabled(boolean enabled, boolean isPro) {
        if (!isPro) return false;
        prefs.edit().putBoolean(PREF_SEAMLESS_UNPLUG_FALLBACK, enabled).apply();
        return true;
    }

    public boolean isLiveMonitorEnabled() {
        return prefs.getBoolean(PREF_LIVE_MONITOR_ENABLED, false);
    }

    public boolean isEffectiveLiveMonitorEnabled(boolean isPro) {
        return isPro && isLiveMonitorEnabled();
    }

    public void setLiveMonitorEnabled(boolean enabled) {
        if (!enabled) {
            setLiveMonitorEnabled(false, false);
            return;
        }
        setLiveMonitorEnabled(true, isProSafe());
    }

    public boolean setLiveMonitorEnabled(boolean enabled, boolean isPro) {
        if (enabled && !isPro) return false;
        prefs.edit().putBoolean(PREF_LIVE_MONITOR_ENABLED, enabled).apply();
        return true;
    }
}
