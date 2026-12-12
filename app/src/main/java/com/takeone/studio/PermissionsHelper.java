package com.takeone.studio;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.provider.Settings;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;

import java.util.Arrays;
import java.util.List;

/**
 * Runtime permission state machine, persistence helper, and modal config
 * factory for TakeOne.
 *
 * <p>All SDK-level checks route through {@link HardwareApiManager#sdkInt()} so
 * unit tests can exercise Android 11/12/13+ branches deterministically without
 * reading raw {@code Build.VERSION.SDK_INT}.
 */
public final class PermissionsHelper {

    public static final String PREFS_NAME = "takeone_permissions";
    private static final long FAST_SYSTEM_DENIAL_MS = 300L;

    private static final String KEY_ASKED_PREFIX = "asked_";
    private static final String KEY_DENIED_PREFIX = "permanently_denied_";
    private static final String KEY_DECLINED_NOTIF = "declined_notif";
    private static final String KEY_DECLINED_BT = "declined_bt";
    private static final String KEY_DECLINED_PREFIX = "declined_";

    private PermissionsHelper() {}

    @Nullable
    private static SharedPreferences prefs(@Nullable Context ctx) {
        if (ctx == null) return null;
        return ctx.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    // ---- Permission Checks ----

    public static boolean hasMicPermission(@Nullable Context ctx) {
        if (ctx == null) return false;
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("InlinedApi")
    public static boolean hasNotificationPermission(@Nullable Context ctx) {
        if (ctx == null) return false;
        if (HardwareApiManager.sdkInt() < 33) {
            return true;
        }
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS)
                == PackageManager.PERMISSION_GRANTED;
    }

    @SuppressLint("InlinedApi")
    public static boolean hasBluetoothConnectPermission(@Nullable Context ctx) {
        if (ctx == null) return false;
        if (HardwareApiManager.sdkInt() < 31) {
            return true;
        }
        return ContextCompat.checkSelfPermission(ctx, Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    // ---- Permanent Denial State Machine ----

    public static boolean isMicPermanentlyDenied(@Nullable Context ctx) {
        if (ctx == null) return false;
        if (hasMicPermission(ctx)) {
            onPermissionGranted(ctx, Manifest.permission.RECORD_AUDIO);
            return false;
        }
        return isPermanentlyDenied(ctx, Manifest.permission.RECORD_AUDIO);
    }

    @SuppressLint("InlinedApi")
    public static boolean isBluetoothPermanentlyDenied(@Nullable Context ctx) {
        if (ctx == null) return false;
        if (hasBluetoothConnectPermission(ctx)) {
            onPermissionGranted(ctx, Manifest.permission.BLUETOOTH_CONNECT);
            return false;
        }
        return isPermanentlyDenied(ctx, Manifest.permission.BLUETOOTH_CONNECT);
    }

    public static boolean isPermanentlyDenied(@Nullable Context ctx, @Nullable String perm) {
        SharedPreferences p = prefs(ctx);
        if (p == null || perm == null || perm.isEmpty()) return false;
        return p.getBoolean(KEY_DENIED_PREFIX + perm, false);
    }

    /**
     * Clears persisted {@code asked} and {@code permanently_denied} flags when a
     * permission is granted so Android 11+ "Only this time" grants never cause a
     * false permanent-denial lockout on expiry.
     */
    public static void onPermissionGranted(@Nullable Context ctx, @Nullable String perm) {
        SharedPreferences p = prefs(ctx);
        if (p == null || perm == null || perm.isEmpty()) return;
        SharedPreferences.Editor editor = p.edit()
                .remove(KEY_ASKED_PREFIX + perm)
                .remove(KEY_DENIED_PREFIX + perm);
        String declinedKey = optionalDeclinedKey(perm);
        if (declinedKey != null) {
            editor.remove(declinedKey);
        }
        editor.apply();
    }

    /**
     * Evaluates and persists whether a permission is permanently denied after a
     * system permission prompt completes.
     *
     * <p>Marks {@code permanently_denied = true} ONLY when:
     * {@code !granted && ((wasRationaleBeforeAsk && !isRationaleAfterAsk) || (!isRationaleAfterAsk && elapsedMs < 300L))}.
     *
     * @return {@code true} if the permission is now considered permanently denied.
     */
    public static boolean evaluatePermanentDenialAfterResult(@Nullable Context ctx,
                                                             @Nullable String perm,
                                                             boolean granted,
                                                             boolean wasRationaleBeforeAsk,
                                                             boolean isRationaleAfterAsk,
                                                             long elapsedMs) {
        if (granted) {
            onPermissionGranted(ctx, perm);
            return false;
        }
        boolean permanentlyDenied =
                (wasRationaleBeforeAsk && !isRationaleAfterAsk)
                        || (!isRationaleAfterAsk && elapsedMs < FAST_SYSTEM_DENIAL_MS);
        SharedPreferences p = prefs(ctx);
        if (p != null && perm != null && !perm.isEmpty()) {
            p.edit()
                    .putBoolean(KEY_ASKED_PREFIX + perm, true)
                    .putBoolean(KEY_DENIED_PREFIX + perm, permanentlyDenied)
                    .apply();
        }
        return permanentlyDenied;
    }

    // ---- Optional Permission Decline Persistence ----

    public static boolean isOptionalDeclined(@Nullable Context ctx, @Nullable String perm) {
        SharedPreferences p = prefs(ctx);
        String key = optionalDeclinedKey(perm);
        if (p == null || key == null) return false;
        return p.getBoolean(key, false);
    }

    public static void markOptionalDeclined(@Nullable Context ctx, @Nullable String perm) {
        SharedPreferences p = prefs(ctx);
        String key = optionalDeclinedKey(perm);
        if (p == null || key == null) return;
        p.edit().putBoolean(key, true).apply();
    }

    @Nullable
    @SuppressLint("InlinedApi")
    private static String optionalDeclinedKey(@Nullable String perm) {
        if (perm == null || perm.isEmpty()) return null;
        if (Manifest.permission.POST_NOTIFICATIONS.equals(perm)) {
            return KEY_DECLINED_NOTIF;
        }
        if (Manifest.permission.BLUETOOTH_CONNECT.equals(perm)) {
            return KEY_DECLINED_BT;
        }
        return KEY_DECLINED_PREFIX + perm;
    }

    // ---- App Settings Launcher ----

    /**
     * Opens TakeOne's Android App Details Settings page, always suppressing the
     * next App Open Ad so returning from Settings never interrupts the user.
     */
    public static boolean openAppSettings(@Nullable Context ctx) {
        if (ctx == null) return false;
        try {
            AdMobManager.get(ctx).suppressNextAppOpen();
        } catch (Exception ignored) {}
        try {
            Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
            intent.setData(Uri.fromParts("package", ctx.getPackageName(), null));
            if (!(ctx instanceof Activity)) {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            ctx.startActivity(intent);
            return true;
        } catch (Exception ignored) {
            try {
                AdMobManager.get(ctx).clearSuppressNextAppOpen();
            } catch (Exception ignoredAdMob) {}
            try {
                Toast.makeText(ctx, R.string.perm_settings_open_failed, Toast.LENGTH_SHORT).show();
            } catch (Exception ignoredToast) {}
            return false;
        }
    }

    // ---- PermissionConfig Factories ----

    @NonNull
    public static OptionsSheet.PermissionConfig buildMicConfig(
            @NonNull Context ctx,
            boolean permanentlyDenied,
            @Nullable Runnable onRequestSystemPermission,
            @Nullable Runnable onOpenSettings,
            @Nullable Runnable onSecondary) {
        List<String> steps = Arrays.asList(
                ctx.getString(R.string.perm_mic_step_1),
                ctx.getString(R.string.perm_mic_step_2),
                ctx.getString(R.string.perm_mic_step_3));
        Runnable settingsAction = onOpenSettings != null
                ? onOpenSettings
                : () -> openAppSettings(ctx);
        return new OptionsSheet.PermissionConfig.Builder(OptionsSheet.PermissionType.MICROPHONE)
                .iconRes(R.drawable.ic_mic)
                .title(ctx.getString(R.string.perm_mic_title))
                .body(ctx.getString(R.string.perm_mic_body))
                .callout(
                        ctx.getString(R.string.perm_mic_callout_header),
                        ctx.getString(R.string.perm_mic_callout_body))
                .primaryLabel(ctx.getString(R.string.perm_mic_cta))
                .secondaryLabel(ctx.getString(R.string.perm_mic_secondary))
                .startsPermanentlyDenied(permanentlyDenied)
                .deniedState(
                        ctx.getString(R.string.perm_mic_denied_title),
                        ctx.getString(R.string.perm_mic_denied_body),
                        ctx.getString(R.string.perm_mic_steps_header),
                        steps,
                        ctx.getString(R.string.perm_mic_denied_cta),
                        ctx.getString(R.string.perm_mic_denied_secondary),
                        ctx.getString(R.string.perm_mic_denied_announce))
                .dismissOnPrimary(false)
                .onRequestSystemPermission(onRequestSystemPermission)
                .onOpenSettings(settingsAction)
                .onSecondary(onSecondary)
                .build();
    }

    @NonNull
    @SuppressLint("InlinedApi")
    public static OptionsSheet.PermissionConfig buildNotificationsConfig(
            @NonNull Context ctx,
            @Nullable Runnable onRequestSystemPermission,
            @Nullable Runnable onSecondary) {
        return new OptionsSheet.PermissionConfig.Builder(OptionsSheet.PermissionType.NOTIFICATIONS)
                .iconRes(R.drawable.ic_notifications)
                .title(ctx.getString(R.string.perm_notif_title))
                .body(ctx.getString(R.string.perm_notif_body))
                .callout(
                        ctx.getString(R.string.perm_notif_callout_header),
                        ctx.getString(R.string.perm_notif_callout_body))
                .primaryLabel(ctx.getString(R.string.perm_notif_cta))
                .secondaryLabel(ctx.getString(R.string.perm_notif_secondary))
                .dismissOnPrimary(true)
                .onRequestSystemPermission(onRequestSystemPermission)
                .onSecondary(() -> {
                    markOptionalDeclined(ctx, Manifest.permission.POST_NOTIFICATIONS);
                    if (onSecondary != null) onSecondary.run();
                })
                .build();
    }

    @NonNull
    public static OptionsSheet.PermissionConfig buildBluetoothConfig(
            @NonNull Context ctx,
            @Nullable Runnable onRequestSystemPermission,
            @Nullable Runnable onSecondary) {
        return buildBluetoothConfig(ctx, false, onRequestSystemPermission, null, onSecondary);
    }

    @NonNull
    @SuppressLint("InlinedApi")
    public static OptionsSheet.PermissionConfig buildBluetoothConfig(
            @NonNull Context ctx,
            boolean permanentlyDenied,
            @Nullable Runnable onRequestSystemPermission,
            @Nullable Runnable onOpenSettings,
            @Nullable Runnable onSecondary) {
        return buildBluetoothConfig(
                ctx, permanentlyDenied, !permanentlyDenied,
                onRequestSystemPermission, onOpenSettings, onSecondary);
    }

    @NonNull
    @SuppressLint("InlinedApi")
    public static OptionsSheet.PermissionConfig buildBluetoothConfig(
            @NonNull Context ctx,
            boolean permanentlyDenied,
            boolean dismissOnPrimary,
            @Nullable Runnable onRequestSystemPermission,
            @Nullable Runnable onOpenSettings,
            @Nullable Runnable onSecondary) {
        List<String> steps = Arrays.asList(
                ctx.getString(R.string.perm_bt_step_1),
                ctx.getString(R.string.perm_bt_step_2),
                ctx.getString(R.string.perm_bt_step_3));
        Runnable settingsAction = onOpenSettings != null
                ? onOpenSettings
                : () -> openAppSettings(ctx);
        return new OptionsSheet.PermissionConfig.Builder(OptionsSheet.PermissionType.BLUETOOTH)
                .iconRes(R.drawable.ic_bluetooth)
                .title(ctx.getString(R.string.perm_bt_title))
                .body(ctx.getString(R.string.perm_bt_body))
                .callout(
                        ctx.getString(R.string.perm_bt_callout_header),
                        ctx.getString(R.string.perm_bt_callout_body))
                .primaryLabel(ctx.getString(R.string.perm_bt_cta))
                .secondaryLabel(ctx.getString(R.string.perm_bt_secondary))
                .startsPermanentlyDenied(permanentlyDenied)
                .deniedState(
                        ctx.getString(R.string.perm_bt_denied_title),
                        ctx.getString(R.string.perm_bt_denied_body),
                        ctx.getString(R.string.perm_mic_steps_header),
                        steps,
                        ctx.getString(R.string.perm_bt_denied_cta),
                        ctx.getString(R.string.perm_bt_denied_secondary),
                        ctx.getString(R.string.perm_bt_denied_announce))
                .dismissOnPrimary(dismissOnPrimary)
                .onRequestSystemPermission(onRequestSystemPermission)
                .onOpenSettings(settingsAction)
                .onSecondary(() -> {
                    markOptionalDeclined(ctx, Manifest.permission.BLUETOOTH_CONNECT);
                    if (onSecondary != null) onSecondary.run();
                })
                .build();
    }

    @NonNull
    public static OptionsSheet.PermissionConfig buildActiveCallRestrictionConfig(
            @NonNull Context ctx,
            @Nullable Runnable onDismiss) {
        return new OptionsSheet.PermissionConfig.Builder(OptionsSheet.PermissionType.RESTRICTION)
                .iconRes(R.drawable.ic_warning)
                .title(ctx.getString(R.string.perm_restrict_call_title))
                .body(ctx.getString(R.string.perm_restrict_call_body))
                .callout(
                        ctx.getString(R.string.perm_restrict_call_callout_header),
                        ctx.getString(R.string.perm_restrict_call_callout_body))
                .primaryLabel(ctx.getString(R.string.perm_restrict_cta))
                .dismissOnPrimary(true)
                .onSecondary(onDismiss)
                .build();
    }

    @NonNull
    public static OptionsSheet.PermissionConfig buildMicInUseRestrictionConfig(
            @NonNull Context ctx,
            @Nullable Runnable onDismiss) {
        return new OptionsSheet.PermissionConfig.Builder(OptionsSheet.PermissionType.RESTRICTION)
                .iconRes(R.drawable.ic_warning)
                .title(ctx.getString(R.string.perm_restrict_mic_busy_title))
                .body(ctx.getString(R.string.perm_restrict_mic_busy_body))
                .callout(
                        ctx.getString(R.string.perm_restrict_mic_busy_callout_header),
                        ctx.getString(R.string.perm_restrict_mic_busy_callout_body))
                .primaryLabel(ctx.getString(R.string.perm_restrict_cta))
                .dismissOnPrimary(true)
                .onSecondary(onDismiss)
                .build();
    }
}
