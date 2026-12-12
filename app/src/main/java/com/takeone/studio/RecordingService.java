package com.takeone.studio;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import androidx.core.content.ContextCompat;

import java.io.File;

/**
 * Foreground host for an ongoing take: keeps capture alive when the app is
 * backgrounded, owns audio-focus interruption handling (pause, never
 * auto-resume) and exposes one clean persistent notification — name, preset,
 * live timer plus pause/resume, Save and Cancel actions that work without
 * opening the app.
 */
public class RecordingService extends Service {

    public static final String ACTION_START =
            "com.takeone.studio.REC_START";
    public static final String ACTION_TOGGLE =
            "com.takeone.studio.REC_TOGGLE";
    public static final String ACTION_SAVE =
            "com.takeone.studio.REC_SAVE";
    public static final String ACTION_CANCEL =
            "com.takeone.studio.REC_CANCEL";
    public static final String ACTION_RESTORE_NOTIF =
            "com.takeone.studio.action.RESTORE_NOTIF";

    public static final String EXTRA_FORMAT = "format";

    /** Broadcast when a background save/cancel finishes. */
    public static final String BROADCAST_DONE =
            "com.takeone.studio.REC_DONE";
    public static final String EXTRA_OK = "ok";
    public static final String EXTRA_MESSAGE = "message";
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_KIND = "kind"; // "save" or "cancel"

    private static final String CHANNEL = "takeone_recording";
    private static final int NOTIF_ID = 41;
    /** Focus losses inside this window after a (re)start are spurious (covers worst-case BT handshake + Step 5 settle). */
    private static final long FOCUS_GRACE_MS = 2000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean ticking;
    private boolean busy; // a save/cancel is running
    private volatile int convertingPct = -1;
    private long lastToggleAt;
    private volatile long lastPctPush;
    private long captureStartedAt;
    private volatile boolean inFlightServiceStart;
    private volatile boolean pendingServiceStartCancelled;
    private volatile long serviceStartToken = 0L;

    private static volatile RecordingService activeInstance;
    private volatile boolean destroyed;

    private PendingIntent cachedContentIntent;
    private PendingIntent cachedToggleIntent;
    private PendingIntent cachedSaveIntent;
    private PendingIntent cachedCancelIntent;
    private PendingIntent cachedRestoreIntent;

    private String lastNotifTitle = "";
    private String lastNotifText = "";
    private Boolean lastNotifPaused = null;
    private int lastNotifPct = -2;
    private long lastChronoBaseMs = 0L;

    private AudioManager audioManager;
    private android.os.PowerManager.WakeLock wakeLock;

    private void acquireWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) return;
        try {
            android.os.PowerManager pm = (android.os.PowerManager)
                    getSystemService(Context.POWER_SERVICE);
            if (pm == null) return;
            android.os.PowerManager.WakeLock wl = pm.newWakeLock(
                    android.os.PowerManager.PARTIAL_WAKE_LOCK,
                    "takeone:recording");
            wl.setReferenceCounted(false);
            wl.acquire(4L * 60L * 60L * 1000L);
            wakeLock = wl;
        } catch (Throwable ignored) {}
    }

    private void releaseWakeLock() {
        android.os.PowerManager.WakeLock wl = wakeLock;
        wakeLock = null;
        if (wl == null) return;
        try {
            if (wl.isHeld()) wl.release();
        } catch (Throwable ignored) {}
    }
    private AudioManager.OnAudioFocusChangeListener focusListener;

    public static void start(Context ctx, String presetId) {
        if (ctx == null) return;
        if (!PermissionsHelper.hasMicPermission(ctx)) return;
        Intent i = new Intent(ctx, RecordingService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_FORMAT, presetId);
        HardwareApiManager.get().startForegroundServiceCompat(ctx, i);
    }

    public static void stopService(Context ctx) {
        try {
            ctx.stopService(new Intent(ctx, RecordingService.class));
        } catch (Exception ignored) {}
    }

    /**
     * Called by RecordingEngine whenever capture starts, pauses, resumes,
     * finalizes, clears, aborts, or renames, so the notification updates
     * immediately without waiting for the next tick.
     */
    // Non-daemon single-thread executor with idle timeout so onDestroy()
    // teardown never abandons an in-flight pause crossfade/header-patch on a
    // daemon thread, while handleForegroundServiceTimeout() stays non-blocking.
    private static final java.util.concurrent.ExecutorService PAUSE_EXEC =
            createPauseExecutor();

    private static java.util.concurrent.ExecutorService createPauseExecutor() {
        java.util.concurrent.ThreadPoolExecutor exec =
                new java.util.concurrent.ThreadPoolExecutor(
                        1, 1, 5L, java.util.concurrent.TimeUnit.SECONDS,
                        new java.util.concurrent.LinkedBlockingQueue<>(),
                        r -> {
                            Thread t = new Thread(r, "takeone-rec-pause");
                            t.setDaemon(false);
                            return t;
                        });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }
    // Dedicated non-daemon single-thread executor for start/resume handshakes
    // so an in-flight BT/AudioRecord start never head-of-line blocks PAUSE_EXEC.
    private static final java.util.concurrent.ExecutorService START_EXEC =
            createStartExecutor();

    private static java.util.concurrent.ExecutorService createStartExecutor() {
        java.util.concurrent.ThreadPoolExecutor exec =
                new java.util.concurrent.ThreadPoolExecutor(
                        1, 1, 5L, java.util.concurrent.TimeUnit.SECONDS,
                        new java.util.concurrent.LinkedBlockingQueue<>(),
                        r -> {
                            Thread t = new Thread(r, "takeone-rec-start");
                            t.setDaemon(false);
                            return t;
                        });
        exec.allowCoreThreadTimeOut(true);
        return exec;
    }

    private static final java.util.concurrent.ExecutorService IO_EXEC =
            java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "takeone-rec-io");
                t.setDaemon(true);
                return t;
            });

    public static void onRecordingStateChanged() {
        RecordingService s = activeInstance;
        if (s != null) {
            s.handler.post(() -> {
                if (s.destroyed || activeInstance != s) return;
                RecordingEngine e = RecordingEngine.get();
                if (!e.isStartingOrRecording() && !s.inFlightServiceStart) {
                    s.releaseWakeLock();
                    s.abandonFocus();
                }
                s.refreshNotif(true);
            });
        }
    }

    public static boolean isRunning(Context ctx) {
        // Best-effort: true while the engine holds an active capture session.
        RecordingEngine e = RecordingEngine.get();
        return e.hasSession()
                && (e.isStartingOrRecording()
                || e.state == RecordingEngine.State.PAUSED);
    }

    @Override
    public void onCreate() {
        final Context crashAppCtx = getApplicationContext();
        IO_EXEC.execute(() -> CrashLog.install(crashAppCtx));
        super.onCreate();
        activeInstance = this;
        ensureChannel();
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        initPendingIntents();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null) {
            // System-restarted. START_NOT_STICKY means this should not happen,
            // but never re-enter startForeground() from here: a restart
            // racing the save could hit the Android 14+ rule that a
            // microphone FGS may not start from the background, and a
            // startForegroundService() that never promotes itself is fatal
            // to the process.
            stopSelf();
            return START_NOT_STICKY;
        }
        String a = intent.getAction();
        if (ACTION_RESTORE_NOTIF.equals(a)) {
            RecordingEngine e = RecordingEngine.get();
            if (e.hasSession() && (e.isStartingOrRecording()
                    || e.state == RecordingEngine.State.PAUSED)) {
                if (!startFg()) {
                    return START_NOT_STICKY;
                }
                refreshNotif(true);
            } else {
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(a)) {
            String preset = intent.getStringExtra(EXTRA_FORMAT);
            if (preset != null) RecordPreset.of(preset).save(this);
            captureStartedAt = SystemClock.elapsedRealtime();
            if (!startFg()) {
                return START_NOT_STICKY;
            }
            if (!registerFocus()) {
                final Context appCtx = getApplicationContext();
                PAUSE_EXEC.execute(() -> CrashLog.breadcrumb(
                        appCtx, "RecordingService ACTION_START audio focus denied"));
                toast(getString(isCallActive(this)
                        ? R.string.msg_call_active
                        : R.string.msg_speaker_engaged));
                RecordingEngine e = RecordingEngine.get();
                if (e.isStartingOrRecording() || inFlightServiceStart) {
                    pendingServiceStartCancelled = true;
                    e.cancelInFlightStartIfAny();
                    PAUSE_EXEC.execute(() -> {
                        try {
                            e.pauseCapture();
                        } catch (Throwable ignored) {}
                    });
                }
                releaseWakeLock();
                stopTick();
                HardwareApiManager.get().stopForegroundCompat(this, true);
                stopSelf();
                return START_NOT_STICKY;
            }
            startTick();
            acquireWakeLock();
        } else if (ACTION_TOGGLE.equals(a)) {
            doToggle();
        } else if (ACTION_SAVE.equals(a)) {
            doSave();
        } else if (ACTION_CANCEL.equals(a)) {
            doCancel();
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        destroyed = true;
        if (activeInstance == this) activeInstance = null;
        // The system may tear the FGS down mid-take (OEM process manager,
        // FGS timeout racing a trim): pause cleanly before leaving so the
        // WAV header and the .pending recovery marker stay consistent.
        RecordingEngine e = RecordingEngine.get();
        if (e.isStartingOrRecording() || inFlightServiceStart) {
            pendingServiceStartCancelled = true;
            e.cancelInFlightStartIfAny();
            PAUSE_EXEC.execute(() -> {
                try {
                    e.pauseCapture();
                } catch (Throwable ignored) {}
            });
        }
        releaseWakeLock();
        stopTick();
        handler.removeCallbacksAndMessages(null);
        try {
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(NOTIF_ID);
        } catch (Throwable ignored) {}
        abandonFocus();
        super.onDestroy();
    }

    /** Android 14 (API 34) foreground service timeout callback. */
    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    @Override
    public void onTimeout(int startId) {
        handleForegroundServiceTimeout();
        super.onTimeout(startId);
    }

    /**
     * Android 15 (API 35) foreground service timeout callback: pauses capture
     * cleanly so the WAV header and {@code .pending} recovery marker stay
     * intact on disk and stops the foreground service before the system
     * enforces {@code ForegroundServiceDidNotStopInTimeException}.
     */
    @androidx.annotation.RequiresApi(android.os.Build.VERSION_CODES.VANILLA_ICE_CREAM)
    @Override
    public void onTimeout(int startId, int fgsType) {
        handleForegroundServiceTimeout();
        super.onTimeout(startId, fgsType);
    }

    private void handleForegroundServiceTimeout() {
        RecordingEngine e = RecordingEngine.get();
        if (e.isStartingOrRecording() || inFlightServiceStart) {
            pendingServiceStartCancelled = true;
            e.cancelInFlightStartIfAny();
            PAUSE_EXEC.execute(() -> {
                try {
                    e.pauseCapture();
                } catch (Throwable ignored) {}
            });
        }
        releaseWakeLock();
        stopTick();
        abandonFocus();
        HardwareApiManager.get().stopForegroundCompat(this, true);
        stopSelf();
    }

    // ---- audio focus: interruptions pause, never auto-resume ----

    private android.media.AudioFocusRequest focusReq26;

    /**
     * True when a cellular or VoIP call (ringing, dialing, or in-call) is active.
     * Prevents resuming AudioRecord while Android's telephony policy mutes the mic.
     */
    public static boolean isCallActive(Context ctx) {
        if (ctx == null) return false;
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int mode = am.getMode();
                if (mode == AudioManager.MODE_IN_CALL
                        || mode == AudioManager.MODE_RINGTONE
                        || (mode == AudioManager.MODE_IN_COMMUNICATION
                                && !HardwareApiManager.get().isTakeOneOwnedCommunicationMode())) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /**
     * Requests audio focus and returns true only if granted.
     * If a call or exclusive speaker session rejects focus, returns false.
     */
    @android.annotation.SuppressLint("NewApi")
    private boolean registerFocus() {
        try {
            if (isCallActive(this)) return false;
            if (audioManager == null) {
                audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            }
            if (audioManager == null) return true;
            if (focusReq26 != null || focusListener != null) {
                abandonFocus();
            }
            if (focusListener == null) {
                focusListener = focus -> {
                    if (focus == AudioManager.AUDIOFOCUS_LOSS
                            || focus == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                            || focus == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) {
                        boolean isTransient = (focus == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
                                || focus == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK);
                        if (isTransient
                                && !isCallActive(RecordingService.this)
                                && SystemClock.elapsedRealtime() - captureStartedAt
                                        < FOCUS_GRACE_MS) {
                            return;
                        }
                        handler.post(() -> {
                            if (destroyed || activeInstance != this) return;
                            RecordingEngine e = RecordingEngine.get();
                            if (e.isStartingOrRecording() || inFlightServiceStart) {
                                pendingServiceStartCancelled = true;
                                e.cancelInFlightStartIfAny();
                                releaseWakeLock();
                                abandonFocus();
                                boolean call = isCallActive(RecordingService.this);
                                toast(getString(call
                                        ? R.string.msg_paused_call
                                        : R.string.msg_speaker_engaged));
                                PAUSE_EXEC.execute(() -> {
                                    try {
                                        e.pauseCapture();
                                    } catch (Throwable ignored) {}
                                    handler.post(() -> {
                                        if (destroyed || activeInstance != this) return;
                                        refreshNotif(true);
                                    });
                                });
                            }
                        });
                    }
                };
            }
            Object token = HardwareApiManager.get().requestAudioFocus(
                    audioManager, focusListener, handler,
                    AudioManager.AUDIOFOCUS_GAIN,
                    android.media.AudioAttributes.CONTENT_TYPE_SPEECH);
            if (HardwareApiManager.sdkInt()
                    >= android.os.Build.VERSION_CODES.O
                    && token instanceof android.media.AudioFocusRequest) {
                focusReq26 = (android.media.AudioFocusRequest) token;
            }
            return token != null && !Boolean.FALSE.equals(token);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void abandonFocus() {
        try {
            if (audioManager != null) {
                HardwareApiManager.get().abandonAudioFocus(
                        audioManager, focusReq26, focusListener);
                focusReq26 = null;
            }
        } catch (Exception ignored) {}
        focusListener = null;
    }

    // ---- actions (debounced: one tap, one transition) ----

    private void doToggle() {
        if (busy) return;
        long now = SystemClock.elapsedRealtime();
        if (now - lastToggleAt < 400) return;
        lastToggleAt = now;
        RecordingEngine e = RecordingEngine.get();
        try {
            if (e.isStartingOrRecording() || inFlightServiceStart) {
                pendingServiceStartCancelled = true;
                e.cancelInFlightStartIfAny();
                releaseWakeLock();
                abandonFocus();
                PAUSE_EXEC.execute(() -> {
                    try {
                        e.pauseCapture();
                    } catch (Throwable ignored) {}
                    handler.post(() -> {
                        if (destroyed || activeInstance != this) return;
                        refreshNotif(true);
                    });
                });
                return;
            } else if (e.state == RecordingEngine.State.PAUSED) {
                if (isCallActive(this)) {
                    toast(getString(R.string.msg_call_active));
                    refreshNotif(true);
                    return;
                }
                captureStartedAt = now;
                if (!registerFocus()) {
                    toast(getString(R.string.msg_speaker_engaged));
                    refreshNotif(true);
                    return;
                }
                final Context appCtx = getApplicationContext();
                final int audioSource = RecordPreset.load(this).audioSource;
                final long myStartToken = ++serviceStartToken;
                inFlightServiceStart = true;
                pendingServiceStartCancelled = false;
                START_EXEC.execute(() -> {
                    try {
                        if (destroyed || activeInstance != this
                                || pendingServiceStartCancelled
                                || myStartToken != serviceStartToken) {
                            handler.post(() -> {
                                if (destroyed || activeInstance != this) return;
                                if (myStartToken == serviceStartToken
                                        && !e.isStartingOrRecording()) {
                                    abandonFocus();
                                }
                                refreshNotif(true);
                            });
                            return;
                        }
                        final boolean isPro = ProEntitlementManager.get(appCtx).isPro();
                        AudioInputDevice selected = AudioInputCatalog.get(appCtx)
                                .getSelectedDeviceForCapture(isPro);
                        if (selected.isBluetooth()
                                && !PermissionsHelper.hasBluetoothConnectPermission(appCtx)) {
                            // Skip BT routing cleanly when BLUETOOTH_CONNECT is not granted;
                            // RecordingEngine also enforces this guard internally.
                            AudioInputCatalog.get(appCtx).refresh();
                        }
                        final long startedGen = e.resumeCapture(appCtx, audioSource);
                        handler.post(() -> {
                            if (destroyed || activeInstance != this) {
                                if (startedGen >= 0L && e.currentCaptureGen() == startedGen) {
                                    PAUSE_EXEC.execute(() -> e.pauseCaptureIfGen(startedGen));
                                }
                                return;
                            }
                            boolean wasCancelled = (myStartToken != serviceStartToken)
                                    || pendingServiceStartCancelled;
                            if (wasCancelled && startedGen >= 0L) {
                                if (e.currentCaptureGen() == startedGen) {
                                    e.cancelInFlightStartIfGen(startedGen);
                                    PAUSE_EXEC.execute(() -> e.pauseCaptureIfGen(startedGen));
                                    abandonFocus();
                                }
                                refreshNotif(true);
                                return;
                            }
                            if (wasCancelled || startedGen < 0L) {
                                if (myStartToken == serviceStartToken
                                        && !e.isStartingOrRecording()) {
                                    abandonFocus();
                                }
                                if (!wasCancelled && startedGen < 0L) {
                                    String err = e.consumeCaptureError(RecordingService.this);
                                    if (err != null) toast(err);
                                }
                                refreshNotif(true);
                                return;
                            }
                            captureStartedAt = SystemClock.elapsedRealtime();
                            acquireWakeLock();
                            refreshNotif(true);
                        });
                    } catch (SecurityException se) {
                        handler.post(() -> {
                            if (destroyed || activeInstance != this) return;
                            if (myStartToken == serviceStartToken
                                    && !e.isStartingOrRecording()) {
                                abandonFocus();
                            }
                            toast(getString(R.string.msg_need_mic));
                            refreshNotif(true);
                        });
                    } catch (Exception ex) {
                        handler.post(() -> {
                            if (destroyed || activeInstance != this) return;
                            if (myStartToken == serviceStartToken
                                    && !e.isStartingOrRecording()) {
                                abandonFocus();
                            }
                            toast(getString(R.string.couldnt_save));
                            refreshNotif(true);
                        });
                    } finally {
                        if (myStartToken == serviceStartToken) {
                            inFlightServiceStart = false;
                        }
                    }
                });
                return;
            } else {
                stopSelf();
                return;
            }
        } catch (SecurityException se) {
            abandonFocus();
            toast(getString(R.string.msg_need_mic));
            refreshNotif(true);
            return;
        } catch (Exception ex) {
            abandonFocus();
            toast(getString(R.string.couldnt_save));
            refreshNotif(true);
            return;
        }
    }

    private void doSave() {
        if (busy) return;
        RecordingEngine e = RecordingEngine.get();
        if (!e.hasSession()) {
            stopSelf();
            return;
        }
        if (!e.tryBeginSaving()) return;
        if (e.isStartingOrRecording() || inFlightServiceStart) {
            pendingServiceStartCancelled = true;
            e.cancelInFlightStartIfAny();
        }
        busy = true;
        RecordPreset curPreset = RecordPreset.load(this);
        SaveFormat curSave = SaveFormat.load(this);
        boolean immediateWav32 = curSave.effective(curPreset) == SaveFormat.WAV32
                && !e.isFxBakeRequired();
        convertingPct = immediateWav32 ? -1 : 0;
        lastPctPush = 0;
        refreshNotif();
        new Thread(() -> {
            boolean ok;
            String msg;
            String title = e.takeName != null ? e.takeName : "";
            try {
                Context appCtx = getApplicationContext();
                if (e.isInSubSession()) {
                    // The notification saved while a Select & Replace
                    // sub-session was open: splice first, then save the parent
                    // instead of exporting only the temporary snippet.
                    boolean commitSub = e.rawFile != null
                            && RecordingEngine.payloadBytesOf(e.rawFile) > 0;
                    e.exitSelectAndReplaceSubSession(commitSub, null);
                }
                RecordPreset preset = RecordPreset.load(this);
                SaveFormat save = SaveFormat.load(this);
                // NEW-06 fix: honour and clear stashed EditLink when saving
                // an edited take from the notification action.
                final File saveRaw = e.rawFile;
                String rawPath = saveRaw != null
                        ? saveRaw.getAbsolutePath() : null;
                long replaceId = -1;
                String replaceTitle = null;
                if (EditLink.matches(appCtx, rawPath)) {
                    replaceId = EditLink.id(appCtx);
                    replaceTitle = EditLink.title(appCtx);
                }
                ConversionJobs.SaveResult r = ConversionJobs.dispatchSave(
                        appCtx, preset, save, this::setPct,
                        replaceId, replaceTitle);
                EditLink.clear(appCtx);
                if (r.adopted) {
                    String rt = replaceTitle != null
                            && !replaceTitle.isEmpty()
                            ? replaceTitle : r.title;
                    if (replaceId != -1) {
                        TakesRepository.replaceRecording(
                                replaceId, r.file, r.durationMs,
                                rt, r.label);
                    } else {
                        TakesRepository.addRecordingWithId(
                                r.recordingId, r.file, r.durationMs,
                                rt, r.label);
                    }
                    if (saveRaw != null) {
                        RecordingEngine.deletePendingMarker(saveRaw);
                    }
                    if (r.file != null && !r.file.equals(saveRaw)) {
                        RecordingEngine.deletePendingMarker(r.file);
                    }
                    e.clearSession();
                    ok = true;
                    msg = getString(R.string.convert_done_msg, r.title,
                            r.label);
                } else {
                    // Handed to the conversion service; this service is done.
                    ConversionService.startJob(appCtx, r.job.jobId);
                    e.clearSession();
                    ok = true;
                    msg = getString(R.string.conv_bg_toast);
                }
            } catch (Throwable ex) {
                ok = false;
                msg = getString(R.string.convert_failed_msg, title);
            } finally {
                e.setSaving(false);
            }
            final boolean done = ok;
            final String text = msg;
            final String t = title;
            handler.post(() -> {
                if (destroyed || activeInstance != this) {
                    busy = false;
                    convertingPct = -1;
                    return;
                }
                try {
                    convertingPct = -1;
                    refreshNotif();
                    Intent b = new Intent(BROADCAST_DONE);
                    b.putExtra(EXTRA_OK, done);
                    b.putExtra(EXTRA_KIND, "save");
                    b.putExtra(EXTRA_MESSAGE, text);
                    b.putExtra(EXTRA_TITLE, t);
                    try {
                        // Explicit package: stays inside the app, satisfies
                        // UnsafeImplicitIntentLaunch, same delivery as before.
                        b.setPackage(getPackageName());
                        sendBroadcast(b);
                    } catch (Exception ignored) {}
                    busy = false;
                    convertingPct = -1;
                    abandonFocus();
                    try {
                        HardwareApiManager.get().stopForegroundCompat(this, true);
                    } catch (Exception ignored) {}
                    stopSelf();
                } catch (Exception ex) {
                    busy = false;
                    convertingPct = -1;
                    final Context appCtx = getApplicationContext();
                    final String errMsg = "service completion FAILED: " + ex;
                    PAUSE_EXEC.execute(() -> CrashLog.breadcrumb(appCtx, errMsg));
                    try {
                        stopSelf();
                    } catch (Exception ignored) {}
                }
            });
        }).start();
    }

    private void doCancel() {
        if (busy) return;
        RecordingEngine e = RecordingEngine.get();
        if (!e.tryBeginSaving()) return;
        if (e.isStartingOrRecording() || inFlightServiceStart) {
            pendingServiceStartCancelled = true;
            e.cancelInFlightStartIfAny();
        }
        busy = true;
        try {
            new Thread(() -> {
                String title = e.takeName != null ? e.takeName : "";
                boolean ok = false;
                try {
                    ok = e.abortAndDelete();
                    EditLink.clear(getApplicationContext());
                } finally {
                    e.setSaving(false);
                }
                final boolean doneOk = ok;
                final String text = doneOk
                        ? getString(R.string.delete_success_one, title)
                        : getString(R.string.delete_failed_msg);
                handler.post(() -> {
                    if (destroyed || activeInstance != this) {
                        busy = false;
                        return;
                    }
                    toast(text);
                    Intent b = new Intent(BROADCAST_DONE);
                    b.putExtra(EXTRA_OK, doneOk);
                    b.putExtra(EXTRA_KIND, "cancel");
                    b.putExtra(EXTRA_MESSAGE, text);
                    b.putExtra(EXTRA_TITLE, title);
                    try {
                        b.setPackage(getPackageName());
                        sendBroadcast(b);
                    } catch (Exception ignored) {}
                    busy = false;
                    abandonFocus();
                    try {
                        HardwareApiManager.get().stopForegroundCompat(this, true);
                    } catch (Exception ignored) {}
                    stopSelf();
                });
            }).start();
        } catch (Throwable t) {
            e.setSaving(false);
            busy = false;
            throw t;
        }
    }

    // ---- notification: one clean standard layout ----

    private void ensureChannel() {
        HardwareApiManager.get().ensureNotificationChannel(
                this, CHANNEL, getString(R.string.notif_channel),
                getString(R.string.notif_channel_desc),
                NotificationManager.IMPORTANCE_LOW);
    }

    private boolean startFg() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
            if (HardwareApiManager.sdkInt() < 34) {
                try {
                    startForeground(NOTIF_ID, buildNotif());
                } catch (Throwable ignored) {}
            }
            try {
                stopSelf();
            } catch (Throwable ignored) {}
            return false;
        }
        lastNotifTitle = "";
        lastNotifText = "";
        lastNotifPaused = null;
        lastNotifPct = -2;
        Notification n = buildNotif();
        try {
            if (!HardwareApiManager.get().promoteServiceToForeground(
                    this, NOTIF_ID, n, true)) {
                try {
                    stopSelf();
                } catch (Throwable ignored) {}
                return false;
            }
        } catch (Throwable ignored) {
            try {
                stopSelf();
            } catch (Throwable ignored2) {}
            return false;
        }
        return true;
    }

    private void refreshNotif() {
        refreshNotif(false);
    }

    private void refreshNotif(boolean force) {
        if (destroyed || activeInstance != this) return;
        try {
            RecordingEngine e = RecordingEngine.get();
            if (!e.hasSession() && !busy) return;
            String name = e.takeName != null ? e.takeName : getString(R.string.app_name);
            boolean paused = !e.isStartingOrRecording();
            RecordPreset preset = RecordPreset.load(this);
            String presetTitle = getString(preset.titleRes);
            long durMs = e.durationMs();
            String saveLabel = TakeSaver.labelFor(preset, SaveFormat.load(this));

            String arrow = android.text.TextUtils.getLayoutDirectionFromLocale(
                    java.util.Locale.getDefault()) == android.view.View.LAYOUT_DIRECTION_RTL
                    ? " \u2190 " : " \u2192 ";
            String title;
            String text;
            if (convertingPct >= 0) {
                title = getString(R.string.notif_converting, convertingPct);
                text = getString(R.string.converting_msg, saveLabel, convertingPct);
            } else if (paused) {
                title = getString(R.string.notif_paused, name);
                // Chronometer is hidden when paused, so show frozen MM:SS here.
                text = presetTitle + arrow + saveLabel + " • "
                        + Take.formatDuration(durMs);
            } else {
                title = getString(R.string.notif_recording, name);
                // Native Chronometer in header is the single live timer;
                // do not duplicate a second text timer in contentText.
                text = presetTitle + arrow + saveLabel;
            }

            long expectedBase = System.currentTimeMillis() - Math.max(0L, durMs);
            boolean baseDrifted = !paused && convertingPct < 0
                    && Math.abs(expectedBase - lastChronoBaseMs) > 250L;

            if (!force && !baseDrifted
                    && title.equals(lastNotifTitle)
                    && text.equals(lastNotifText)
                    && lastNotifPaused != null && lastNotifPaused == paused
                    && lastNotifPct == convertingPct) {
                return;
            }
            lastNotifTitle = title;
            lastNotifText = text;
            lastNotifPaused = paused;
            lastNotifPct = convertingPct;
            if (!paused && convertingPct < 0) {
                lastChronoBaseMs = expectedBase;
            }

            NotificationManager nm =
                    (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                nm.notify(NOTIF_ID, buildNotifWith(title, text, paused, durMs));
            }
        } catch (Exception ignored) {}
    }

    /**
     * A single standard notification: small mic icon, "Recording — name"
     * title, "preset • live timer" text and exactly three actions. Built
     * with NotificationCompat so it renders identically (and lint-clean)
     * from API 24 up, with no custom RemoteViews for the system to duplicate.
     */
    private Notification buildNotif() {
        RecordingEngine e = RecordingEngine.get();
        String name = e.takeName != null ? e.takeName : getString(R.string.app_name);
        boolean paused = !e.isStartingOrRecording();
        RecordPreset preset = RecordPreset.load(this);
        String presetTitle = getString(preset.titleRes);
        long durMs = e.durationMs();
        String saveLabel = TakeSaver.labelFor(preset, SaveFormat.load(this));

        String arrow = android.text.TextUtils.getLayoutDirectionFromLocale(
                java.util.Locale.getDefault()) == android.view.View.LAYOUT_DIRECTION_RTL
                ? " \u2190 " : " \u2192 ";
        String title;
        String text;
        if (convertingPct >= 0) {
            title = getString(R.string.notif_converting, convertingPct);
            text = getString(R.string.converting_msg, saveLabel, convertingPct);
        } else if (paused) {
            title = getString(R.string.notif_paused, name);
            text = presetTitle + arrow + saveLabel + " • "
                    + Take.formatDuration(durMs);
        } else {
            title = getString(R.string.notif_recording, name);
            text = presetTitle + arrow + saveLabel;
        }
        lastNotifTitle = title;
        lastNotifText = text;
        lastNotifPaused = paused;
        lastNotifPct = convertingPct;
        return buildNotifWith(title, text, paused, durMs);
    }

    private Notification buildNotifWith(String title, String text,
                                        boolean paused, long durMs) {
        if (cachedContentIntent == null && cachedToggleIntent == null) {
            initPendingIntents();
        }
        androidx.core.app.NotificationCompat.Builder b =
                new androidx.core.app.NotificationCompat.Builder(this, CHANNEL);
        b.setSmallIcon(R.drawable.ic_mic);
        // Match TakeOne brand colors: record red (#FF3B30) when active,
        // amber (#FF9F0A) when paused.
        // Tint only the icon badge and action buttons (never flood-fill the
        // card background with setColorized(true)).
        b.setColor(paused ? 0xFFFF9F0A : 0xFFFF3B30);
        b.setColorized(false);
        b.setContentTitle(title);
        b.setContentText(text);
        b.setCategory(androidx.core.app.NotificationCompat.CATEGORY_SERVICE);
        b.setVisibility(androidx.core.app.NotificationCompat.VISIBILITY_PUBLIC);
        b.setOngoing(true);
        b.setOnlyAlertOnce(true);
        b.setSilent(true);
        if (cachedRestoreIntent != null && HardwareApiManager.sdkInt() < 34) {
            b.setDeleteIntent(cachedRestoreIntent);
        }
        // Native SystemUI Chronometer ticks in real time on the system UI
        // thread without requiring sub-second Binder IPC updates.
        if (convertingPct < 0 && !paused) {
            long base = System.currentTimeMillis() - Math.max(0L, durMs);
            lastChronoBaseMs = base;
            b.setWhen(base);
            b.setShowWhen(true);
            b.setUsesChronometer(true);
        } else {
            b.setShowWhen(false);
            b.setUsesChronometer(false);
        }
        if (cachedContentIntent != null) {
            b.setContentIntent(cachedContentIntent);
        }
        if (convertingPct < 0) {
            if (cachedToggleIntent != null) {
                b.addAction(0,
                        paused ? getString(R.string.notif_resume)
                                : getString(R.string.notif_pause),
                        cachedToggleIntent);
            }
            if (cachedSaveIntent != null) {
                b.addAction(0, getString(R.string.notif_save),
                        cachedSaveIntent);
            }
            if (cachedCancelIntent != null) {
                b.addAction(0, getString(R.string.notif_cancel),
                        cachedCancelIntent);
            }
        } else {
            b.setProgress(100, Math.max(0, Math.min(100, convertingPct)), false);
        }
        try {
            return b.build();
        } catch (Exception ex) {
            return new Notification();
        }
    }

    private void initPendingIntents() {
        Intent open = new Intent(this, MainActivity.class);
        open.putExtra("open_studio", true);
        open.setAction("com.takeone.studio.OPEN_STUDIO");
        try {
            cachedContentIntent = PendingIntent.getActivity(this, 10, open,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);
        } catch (Exception ex) {
            cachedContentIntent = null;
        }
        cachedToggleIntent = action(ACTION_TOGGLE, 21);
        cachedSaveIntent = action(ACTION_SAVE, 22);
        cachedCancelIntent = action(ACTION_CANCEL, 23);
        cachedRestoreIntent = action(ACTION_RESTORE_NOTIF, 24);
    }

    private PendingIntent action(String what, int code) {
        Intent i = new Intent(this, RecordingService.class);
        i.setAction(what);
        try {
            return PendingIntent.getService(this, code, i,
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);
        } catch (Exception e) {
            return null;
        }
    }

    private void startTick() {
        if (ticking) return;
        ticking = true;
        handler.post(tick);
    }

    private void stopTick() {
        ticking = false;
        handler.removeCallbacks(tick);
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (!ticking) return;
            refreshNotif(false);
            // Align to the next whole-second boundary while recording so the
            // MM:SS readout steps in sync with the audio duration and never
            // exceeds 1 update/sec.
            RecordingEngine e = RecordingEngine.get();
            long delay = 1000L;
            if (e.isStartingOrRecording()) {
                long rem = 1000L - (e.durationMs() % 1000L);
                delay = Math.max(200L, Math.min(1000L, rem));
            }
            handler.postDelayed(this, delay);
        }
    };

    private void setPct(int pct) {
        if (destroyed || activeInstance != this) return;
        long now = SystemClock.elapsedRealtime();
        if (pct == convertingPct) return;
        if (pct < 100 && now - lastPctPush < 500) {
            convertingPct = pct;
            return;
        }
        convertingPct = pct;
        lastPctPush = now;
        handler.post(() -> {
            if (destroyed || activeInstance != this) return;
            refreshNotif();
        });
    }

    // ---- helpers ----

    private void toast(String text) {
        try {
            Toast.makeText(getApplicationContext(), text, Toast.LENGTH_LONG).show();
        } catch (Exception ignored) {}
    }
}
