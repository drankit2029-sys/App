package com.takeone.studio;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.Manifest;
import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.app.Notification;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.IBinder;
import android.os.Looper;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.test.core.app.ApplicationProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.Shadows;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowApplication;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowService;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Comprehensive Robolectric test suite for TakeOne's runtime permission
 * workflow across API 24–36 (manifest hygiene, permanent-denial state machine,
 * optional permission decline persistence, OptionsSheet permission modal
 * State A/B transitions and accessibility touch targets, restriction modals,
 * and RecordingService / HardwareApiManager foreground promotion guards).
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class PermissionsWorkflowTest {

    /**
     * Custom Robolectric shadow for {@link Service} because {@code Service.startForeground}
     * is final in the Android framework SDK and cannot be overridden in a subclass.
     */
    @Implements(Service.class)
    public static class FgsGuardShadow extends ShadowService {
        static boolean throwOnTypedStartForeground = false;
        static final AtomicInteger typedCalls = new AtomicInteger(0);
        static final AtomicInteger untypedCalls = new AtomicInteger(0);

        static void reset() {
            throwOnTypedStartForeground = false;
            typedCalls.set(0);
            untypedCalls.set(0);
        }

        @Implementation
        public void startForeground(int id, Notification notification, int foregroundServiceType) {
            typedCalls.incrementAndGet();
            if (throwOnTypedStartForeground) {
                throw new SecurityException("Missing RECORD_AUDIO for microphone FGS");
            }
            super.startForeground(id, notification);
        }

        @Implementation
        public void startForeground(int id, Notification notification) {
            untypedCalls.incrementAndGet();
            super.startForeground(id, notification);
        }
    }

    private Context appCtx;

    @Before
    public void setUp() {
        appCtx = ApplicationProvider.getApplicationContext();
        HardwareApiManager.setTestSdkIntOverride(-1);
        FgsGuardShadow.reset();
        SharedPreferences prefs = appCtx.getSharedPreferences(
                PermissionsHelper.PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
    }

    @After
    public void tearDown() {
        HardwareApiManager.setTestSdkIntOverride(-1);
        FgsGuardShadow.reset();
        SharedPreferences prefs = appCtx.getSharedPreferences(
                PermissionsHelper.PREFS_NAME, Context.MODE_PRIVATE);
        prefs.edit().clear().commit();
    }

    private static void idleMainLooper() {
        ShadowLooper shadow = Shadows.shadowOf(Looper.getMainLooper());
        shadow.idleFor(Duration.ofMillis(500));
        shadow.idle();
    }

    // ---- 1. Manifest Hygiene ----

    @Test
    public void manifestDoesNotDeclareWriteExternalStorage() throws Exception {
        PackageManager pm = appCtx.getPackageManager();
        PackageInfo info = pm.getPackageInfo(
                appCtx.getPackageName(), PackageManager.GET_PERMISSIONS);
        assertNotNull("PackageInfo should be available", info);
        if (info.requestedPermissions != null) {
            for (String perm : info.requestedPermissions) {
                assertFalse("Manifest must NOT request WRITE_EXTERNAL_STORAGE",
                        Manifest.permission.WRITE_EXTERNAL_STORAGE.equals(perm));
            }
        }
    }

    // ---- 2. Permanent-Denial State Machine ----

    @Test
    public void firstTimeRequestIsNotPermanentlyDenied() {
        assertFalse(PermissionsHelper.isMicPermanentlyDenied(appCtx));
        assertFalse(PermissionsHelper.isPermanentlyDenied(
                appCtx, Manifest.permission.RECORD_AUDIO));
    }

    @Test
    public void backDismissalOrSingleSlowDenialDoesNotMarkPermanentlyDenied() {
        boolean permDenied = PermissionsHelper.evaluatePermanentDenialAfterResult(
                appCtx,
                Manifest.permission.RECORD_AUDIO,
                false,
                false, // wasRationaleBeforeAsk
                false, // isRationaleAfterAsk (e.g., user pressed Back on first ask)
                800L); // elapsedMs >= 300ms
        assertFalse("Back-dismissal must NOT mark permanently denied", permDenied);
        assertFalse(PermissionsHelper.isPermanentlyDenied(
                appCtx, Manifest.permission.RECORD_AUDIO));
    }

    @Test
    public void secondDenialAfterRationaleMarksPermanentlyDenied() {
        boolean permDenied = PermissionsHelper.evaluatePermanentDenialAfterResult(
                appCtx,
                Manifest.permission.RECORD_AUDIO,
                false,
                true,  // wasRationaleBeforeAsk
                false, // isRationaleAfterAsk -> OS will not prompt again
                650L);
        assertTrue("2nd denial with rationale->no-rationale must mark permanently denied",
                permDenied);
        assertTrue(PermissionsHelper.isPermanentlyDenied(
                appCtx, Manifest.permission.RECORD_AUDIO));
    }

    @Test
    public void instantOsRejectMarksPermanentlyDenied() {
        boolean permDenied = PermissionsHelper.evaluatePermanentDenialAfterResult(
                appCtx,
                Manifest.permission.RECORD_AUDIO,
                false,
                false, // wasRationaleBeforeAsk
                false, // isRationaleAfterAsk
                50L);  // elapsedMs < 300ms -> OS rejected instantly without showing dialog
        assertTrue("Instant OS reject (<300ms, no rationale) must mark permanently denied",
                permDenied);
        assertTrue(PermissionsHelper.isPermanentlyDenied(
                appCtx, Manifest.permission.RECORD_AUDIO));
    }

    @Test
    public void android11OnlyThisTimeGrantClearsAskedAndPermanentlyDeniedFlags() {
        // First mark permanently denied.
        assertTrue(PermissionsHelper.evaluatePermanentDenialAfterResult(
                appCtx, Manifest.permission.RECORD_AUDIO, false, true, false, 500L));
        SharedPreferences prefs = appCtx.getSharedPreferences(
                PermissionsHelper.PREFS_NAME, Context.MODE_PRIVATE);
        assertTrue(prefs.getBoolean("asked_" + Manifest.permission.RECORD_AUDIO, false));
        assertTrue(prefs.getBoolean("permanently_denied_" + Manifest.permission.RECORD_AUDIO, false));

        // Grant ("Only this time" or normal grant) must clear both flags.
        PermissionsHelper.onPermissionGranted(appCtx, Manifest.permission.RECORD_AUDIO);
        assertFalse(prefs.contains("asked_" + Manifest.permission.RECORD_AUDIO));
        assertFalse(prefs.contains("permanently_denied_" + Manifest.permission.RECORD_AUDIO));
        assertFalse(PermissionsHelper.isPermanentlyDenied(
                appCtx, Manifest.permission.RECORD_AUDIO));
    }

    // ---- 3. Optional Permissions & API Cliffs (24..36) ----

    @Test
    public void optionalPermissionsRespectMinApiAndPersistDeclines() {
        // Below min API: never require/prompt for POST_NOTIFICATIONS or BLUETOOTH_CONNECT.
        for (int sdk : new int[]{24, 30}) {
            HardwareApiManager.setTestSdkIntOverride(sdk);
            assertTrue("API " + sdk + " should treat POST_NOTIFICATIONS as granted",
                    PermissionsHelper.hasNotificationPermission(appCtx));
            assertTrue("API " + sdk + " should treat BLUETOOTH_CONNECT as granted",
                    PermissionsHelper.hasBluetoothConnectPermission(appCtx));
            assertFalse(HardwareApiManager.get().requiresPostNotificationsPermission(appCtx));
        }

        // API 32: BLUETOOTH_CONNECT applies (>=31), POST_NOTIFICATIONS does not (<33).
        HardwareApiManager.setTestSdkIntOverride(32);
        assertTrue(PermissionsHelper.hasNotificationPermission(appCtx));
        assertFalse(PermissionsHelper.hasBluetoothConnectPermission(appCtx));

        // API 33, 35, 36: both POST_NOTIFICATIONS and BLUETOOTH_CONNECT apply.
        for (int sdk : new int[]{33, 35, 36}) {
            HardwareApiManager.setTestSdkIntOverride(sdk);
            assertFalse("API " + sdk + " should require POST_NOTIFICATIONS when ungranted",
                    PermissionsHelper.hasNotificationPermission(appCtx));
            assertFalse("API " + sdk + " should require BLUETOOTH_CONNECT when ungranted",
                    PermissionsHelper.hasBluetoothConnectPermission(appCtx));
        }

        // Persist declines across calls.
        assertFalse(PermissionsHelper.isOptionalDeclined(
                appCtx, Manifest.permission.POST_NOTIFICATIONS));
        assertFalse(PermissionsHelper.isOptionalDeclined(
                appCtx, Manifest.permission.BLUETOOTH_CONNECT));

        PermissionsHelper.markOptionalDeclined(appCtx, Manifest.permission.POST_NOTIFICATIONS);
        PermissionsHelper.markOptionalDeclined(appCtx, Manifest.permission.BLUETOOTH_CONNECT);

        assertTrue(PermissionsHelper.isOptionalDeclined(
                appCtx, Manifest.permission.POST_NOTIFICATIONS));
        assertTrue(PermissionsHelper.isOptionalDeclined(
                appCtx, Manifest.permission.BLUETOOTH_CONNECT));

        // Granting later clears the declined flag.
        PermissionsHelper.onPermissionGranted(appCtx, Manifest.permission.POST_NOTIFICATIONS);
        assertFalse(PermissionsHelper.isOptionalDeclined(
                appCtx, Manifest.permission.POST_NOTIFICATIONS));
    }

    // ---- 4. OptionsSheet Permission Modal (State A -> State B, Touch Targets, Cancel, Restrictions) ----

    @Test
    public void permissionSheetStateATransitionsToStateBAndMeetsAccessibilityRequirements() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        AtomicBoolean requestedSystem = new AtomicBoolean(false);
        AtomicBoolean openedSettings = new AtomicBoolean(false);
        AtomicBoolean secondaryFired = new AtomicBoolean(false);

        OptionsSheet.PermissionConfig cfg = PermissionsHelper.buildMicConfig(
                activity,
                false,
                () -> requestedSystem.set(true),
                () -> openedSettings.set(true),
                () -> secondaryFired.set(true));

        OptionsSheet.PermissionSheetHandle handle =
                OptionsSheet.showPermissionSheet(activity, cfg);
        assertNotNull(handle);
        Dialog dialog = handle.getDialog();
        assertNotNull(dialog);
        assertTrue(dialog.isShowing());

        View calloutCard = dialog.findViewById(R.id.permCalloutCard);
        View stepsCard = dialog.findViewById(R.id.permStepsCard);
        LinearLayout stepsContainer = dialog.findViewById(R.id.permStepsContainer);
        TextView primaryBtn = dialog.findViewById(R.id.permPrimaryBtn);
        TextView secondaryBtn = dialog.findViewById(R.id.permSecondaryBtn);

        // State A: callout visible, steps hidden.
        assertEquals(View.VISIBLE, calloutCard.getVisibility());
        assertEquals(View.GONE, stepsCard.getVisibility());

        // Both buttons must satisfy >= 48dp minimum touch target height.
        int min48Px = Math.round(48f * activity.getResources().getDisplayMetrics().density);
        assertTrue("Primary button minHeight must be >= 48dp",
                primaryBtn.getMinimumHeight() >= min48Px);
        assertTrue("Secondary button minHeight must be >= 48dp",
                secondaryBtn.getMinimumHeight() >= min48Px);

        // Transition in-place to State B (permanently denied).
        handle.transitionToPermanentlyDenied();
        idleMainLooper();

        assertEquals(View.GONE, calloutCard.getVisibility());
        assertEquals(View.VISIBLE, stepsCard.getVisibility());
        assertEquals("State B must display 3 numbered Settings steps",
                3, stepsContainer.getChildCount());
        assertFalse(requestedSystem.get());
        assertFalse(secondaryFired.get());

        // Tapping primary in State B dismisses the sheet and opens Settings (never system prompt).
        primaryBtn.performClick();
        idleMainLooper();
        assertFalse("Tapping Open Settings in State B must dismiss dialog", dialog.isShowing());
        assertTrue(openedSettings.get());
        assertFalse(requestedSystem.get());
        assertFalse(secondaryFired.get());
    }

    @Test
    public void permissionSheetCancelTriggersSecondaryAndNeverSystemPrompt() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        AtomicBoolean requestedSystem = new AtomicBoolean(false);
        AtomicBoolean secondaryFired = new AtomicBoolean(false);

        OptionsSheet.PermissionConfig cfg = PermissionsHelper.buildMicConfig(
                activity,
                false,
                () -> requestedSystem.set(true),
                null,
                () -> secondaryFired.set(true));

        OptionsSheet.PermissionSheetHandle handle =
                OptionsSheet.showPermissionSheet(activity, cfg);
        Dialog dialog = handle.getDialog();
        assertTrue(dialog.isShowing());

        dialog.cancel();
        idleMainLooper();

        assertTrue("dialog.cancel() must trigger onSecondary", secondaryFired.get());
        assertFalse("dialog.cancel() must NEVER trigger onRequestSystemPermission",
                requestedSystem.get());
    }

    @Test
    public void restrictionConfigsRenderAccessibleSingleCtaModal() {
        Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
        int min48Px = Math.round(48f * activity.getResources().getDisplayMetrics().density);

        OptionsSheet.PermissionConfig[] configs = new OptionsSheet.PermissionConfig[]{
                PermissionsHelper.buildActiveCallRestrictionConfig(activity, null),
                PermissionsHelper.buildMicInUseRestrictionConfig(activity, null)
        };

        for (OptionsSheet.PermissionConfig cfg : configs) {
            OptionsSheet.PermissionSheetHandle handle =
                    OptionsSheet.showPermissionSheet(activity, cfg);
            assertNotNull(handle);
            Dialog dialog = handle.getDialog();
            assertNotNull(dialog);
            assertTrue(dialog.isShowing());

            TextView primaryBtn = dialog.findViewById(R.id.permPrimaryBtn);
            TextView secondaryBtn = dialog.findViewById(R.id.permSecondaryBtn);
            assertEquals(View.VISIBLE, primaryBtn.getVisibility());
            assertEquals(View.GONE, secondaryBtn.getVisibility());
            assertTrue("Restriction CTA minHeight must be >= 48dp",
                    primaryBtn.getMinimumHeight() >= min48Px);

            primaryBtn.performClick();
            idleMainLooper();
            assertFalse("Tapping restriction CTA must dismiss dialog", dialog.isShowing());
        }
    }

    // ---- 5. RecordingService & Foreground Promotion Guards ----

    @Test
    public void recordingServiceStartWithoutMicPermissionDoesNotCrashOrStartService() {
        ShadowApplication shadowApp = Shadows.shadowOf((Application) appCtx);
        shadowApp.denyPermissions(Manifest.permission.RECORD_AUDIO);
        shadowApp.clearStartedServices();

        RecordingService.start(appCtx, RecordPreset.MEMO.id);

        Intent started = shadowApp.getNextStartedService();
        assertNull("RecordingService must NOT start when RECORD_AUDIO is denied", started);
    }

    @Test
    @Config(sdk = 34, shadows = {FgsGuardShadow.class})
    public void promoteServiceToForegroundReturnsFalseOnApi34And36WithoutUntypedFallback() {
        Notification notif = new Notification.Builder(appCtx, "test_ch").build();

        for (int sdk : new int[]{Build.VERSION_CODES.UPSIDE_DOWN_CAKE, 35, 36}) {
            FgsGuardShadow.reset();
            FgsGuardShadow.throwOnTypedStartForeground = true;
            HardwareApiManager.setTestSdkIntOverride(sdk);

            Service dummyService = new Service() {
                @Override
                public IBinder onBind(Intent intent) {
                    return null;
                }
            };

            boolean promoted = HardwareApiManager.get().promoteServiceToForeground(
                    dummyService, 41, notif, true);

            assertFalse("API " + sdk + " must return false when typed startForeground throws SecurityException",
                    promoted);
            assertEquals("Typed startForeground must be attempted once on API " + sdk,
                    1, FgsGuardShadow.typedCalls.get());
            assertEquals("Untyped startForeground fallback must NEVER run on API " + sdk,
                    0, FgsGuardShadow.untypedCalls.get());
        }
    }
}
