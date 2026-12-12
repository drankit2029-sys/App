package com.takeone.studio;

import android.content.Context;
import android.media.AudioManager;
import android.media.AudioRecord;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;

import java.util.function.BooleanSupplier;

/**
 * Capability check for true stereo capture and Bluetooth headset microphone
 * routing. Counts physical microphones via {@link AudioManager#getMicrophones()}
 * (API 28+) and routes Bluetooth Classic SCO / BLE Audio headset microphones
 * across API 24–36 via {@link HardwareApiManager}.
 */
public final class MicSupport {

    private MicSupport() {}

    /**
     * @return number of physical microphones, or -1 when the platform cannot
     * tell (below API 28 or query failed). Callers treat -1 as "try stereo,
     * fall back silently if the hardware refuses".
     */
    public static int physicalMicCount(AudioManager am) {
        return HardwareApiManager.get().getPhysicalMicrophoneCount(am);
    }

    public static boolean stereoLikely(AudioManager am) {
        int n = physicalMicCount(am);
        return n < 0 || n >= 2;
    }

    /** True only when we positively know dual mics are absent. */
    public static boolean dualAbsent(AudioManager am) {
        return physicalMicCount(am) == 1;
    }

    /** True when a Bluetooth SCO or BLE Audio headset microphone is connected. */
    public static boolean isBluetoothMicConnected(AudioManager am) {
        return HardwareApiManager.get().findBluetoothInputDevice(am) != null;
    }

    /**
     * Routes {@code recorder} to a connected Bluetooth headset microphone if one
     * is available and permitted (legacy helper retained for Phase 1 compatibility).
     */
    public static boolean routeBluetoothMicIfAvailable(Context ctx,
                                                       AudioManager am,
                                                       AudioRecord recorder) {
        return HardwareApiManager.get().routeBluetoothMicIfAvailable(ctx, am, recorder);
    }

    /**
     * Executes the bounded outside-lock Bluetooth capture handshake returning an
     * immutable {@link HardwareApiManager.BtRouteSession} on success or {@code null}.
     */
    @Nullable
    public static HardwareApiManager.BtRouteSession routeBluetoothForCapture(
            @Nullable Context ctx,
            @Nullable AudioManager am,
            @Nullable AudioInputDevice selectedDevice,
            long timeoutMs,
            @Nullable BooleanSupplier isStillValid) {
        return HardwareApiManager.get().routeBluetoothForCapture(
                ctx, am, selectedDevice, timeoutMs, isStillValid);
    }

    /**
     * Delegates Step 5 OEM {@code MODE_IN_COMMUNICATION} escalation and active-call
     * safety verification to {@link HardwareApiManager}.
     */
    @NonNull
    public static HardwareApiManager.EscalationResult escalateBluetoothToCommunicationMode(
            @Nullable Context ctx,
            @Nullable AudioManager am,
            @Nullable HardwareApiManager.BtRouteSession session,
            long timeoutMs,
            @Nullable BooleanSupplier isStillValid) {
        return HardwareApiManager.get().escalateBluetoothToCommunicationMode(
                ctx, am, session, timeoutMs, isStillValid);
    }

    /** Wakes any blocked Bluetooth handshake / OEM fallback latch immediately. */
    public static void cancelActiveHandshakeLatch() {
        HardwareApiManager.get().cancelActiveHandshakeLatch();
    }

    /** True while TakeOne itself owns {@link AudioManager#MODE_IN_COMMUNICATION}. */
    public static boolean isTakeOneOwnedCommunicationMode() {
        return HardwareApiManager.get().isTakeOneOwnedCommunicationMode();
    }

    /** Releases any active Bluetooth microphone communication/SCO routing. */
    public static void clearBluetoothMicRouting(AudioManager am) {
        HardwareApiManager.get().clearBluetoothMicRouting(am);
    }
}
