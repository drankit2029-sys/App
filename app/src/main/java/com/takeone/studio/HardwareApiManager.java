package com.takeone.studio;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaMuxer;
import android.media.MediaRecorder;
import android.media.MicrophoneDirection;
import android.media.MicrophoneInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.work.ForegroundInfo;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/**
 * Dedicated Android version-aware API and multi-core DSP manager.
 *
 * <p>Responsibilities:
 * <ol>
 *   <li><b>Multi-Core Vector DSP</b>: Executes chunked audio effect passes on a
 *       bounded worker pool with deterministic, sample-accurate output on every
 *       device.</li>
 *   <li><b>Android OS Version API Routing ({@link Build.VERSION#SDK_INT})</b>:
 *       Centralizes version-dependent platform calls across API 24 (Nougat) through
 *       API 36: {@link AudioTrack.Builder} low-latency tracks (API 26+),
 *       {@link AudioFocusRequest} (API 26+), {@link Context#startForegroundService}
 *       (API 26+), typed {@link Service#startForeground} with microphone (API 29+)
 *       and mediaProcessing / shortService (API 35+ / 34) service types,
 *       {@link MicrophoneInfo} enumeration (API 28+), Opus muxer selection,
 *       hardware input enumeration &amp; feedback-safe output allowlisting,
 *       serialized Bluetooth SCO/BLE routing &amp; OEM {@code MODE_IN_COMMUNICATION}
 *       escalation, API 29+ microphone direction/zoom wrappers, and API 33+
 *       {@code RECEIVER_NOT_EXPORTED} broadcast registration.</li>
 * </ol>
 */
public final class HardwareApiManager {

    /** Maximum frames per a single DSP chunk, bounding memory use. */
    public static final int MAX_DSP_CHUNK_FRAMES = 4096;

    static final String INPUT_ROUTING_PREFS = "takeone_input_routing";
    static final String PREF_MIC_DIRECTION_SUPPORTED = "pref_mic_direction_supported";

    private static final HardwareApiManager INSTANCE = new HardwareApiManager();

    private final Object networkCallbackLock = new Object();
    private ConnectivityManager.NetworkCallback registeredNetworkCallback;

    /** Serializes all AudioManager Bluetooth/communication routing mutations. */
    private final Object routingLock = new Object();
    private long routingToken = 0L;
    private final AtomicReference<CountDownLatch> activeHandshakeLatch =
            new AtomicReference<>(null);
    private volatile boolean takeOneSetCommunicationDevice = false;
    private volatile boolean takeOneStartedBluetoothSco = false;
    private volatile boolean takeOneOwnedCommunicationMode = false;
    private int priorAudioMode = AudioManager.MODE_NORMAL;

    /** Optional SDK_INT override for unit testing version-dependent branches. */
    private static volatile int testSdkIntOverride = -1;

    /** Immutable token representing a successful Bluetooth capture route handshake. */
    public static final class BtRouteSession {
        @Nullable
        public final AudioDeviceInfo inputDevice;
        @Nullable
        public final AudioDeviceInfo commSinkDevice;
        public final long routingToken;
        public final boolean callActiveAborted;

        public BtRouteSession(@NonNull AudioDeviceInfo inputDevice,
                              @Nullable AudioDeviceInfo commSinkDevice,
                              long routingToken) {
            this.inputDevice = inputDevice;
            this.commSinkDevice = commSinkDevice;
            this.routingToken = routingToken;
            this.callActiveAborted = false;
        }

        private BtRouteSession(boolean callActiveAborted) {
            this.inputDevice = null;
            this.commSinkDevice = null;
            this.routingToken = -1L;
            this.callActiveAborted = callActiveAborted;
        }

        @NonNull
        public static BtRouteSession callActiveAbort() {
            return new BtRouteSession(true);
        }
    }

    /** Outcome of Step 5 OEM {@code MODE_IN_COMMUNICATION} escalation. */
    public enum EscalationResult {
        SUCCESS,
        FALLBACK_TO_BUILTIN,
        ABORT_CALL_ACTIVE
    }

    private HardwareApiManager() {}

    public static HardwareApiManager get() {
        return INSTANCE;
    }

    /** Returns the active Android SDK version (or test override when set). */
    public static int sdkInt() {
        int over = testSdkIntOverride;
        return over > 0 ? over : Build.VERSION.SDK_INT;
    }

    /** Package-private hook for unit tests to verify version-specific routing. */
    static void setTestSdkIntOverride(int sdk) {
        testSdkIntOverride = sdk;
    }

    /** Package-private reset hook for unit tests. */
    void resetBluetoothRoutingStateForTesting() {
        synchronized (routingLock) {
            routingToken++;
            takeOneSetCommunicationDevice = false;
            takeOneStartedBluetoothSco = false;
            takeOneOwnedCommunicationMode = false;
            priorAudioMode = AudioManager.MODE_NORMAL;
            CountDownLatch l = activeHandshakeLatch.getAndSet(null);
            if (l != null) l.countDown();
        }
    }

    // =========================================================================
    // 1. Multi-Core Vector Audio DSP Operations (Always Chunked)
    // =========================================================================

    /**
     * Applies gain, optional ceiling clamp, dry/wet mix blend, and NaN/Inf
     * sanitization in bounded chunks.
     */
    public void processGainClipMixChunked(final float[] wetBuf, final float[] dryBuf,
                                          int totalSamples, final float gain,
                                          final float ceiling, final float mix) {
        if (wetBuf == null || totalSamples <= 0) return;
        final int n = Math.min(wetBuf.length, totalSamples);
        final boolean hasDry = dryBuf != null && dryBuf.length >= n && mix < 0.9999f;
        final int maxChunk = MAX_DSP_CHUNK_FRAMES * 2;
        final float dryWeight = 1.0f - mix;
        for (int off = 0; off < n; off += maxChunk) {
            int end = Math.min(n, off + maxChunk);
            for (int i = off; i < end; i++) {
                float v = wetBuf[i] * gain;
                if (ceiling > 0f) {
                    if (v > ceiling) v = ceiling;
                    else if (v < -ceiling) v = -ceiling;
                }
                if (hasDry) {
                    v = dryBuf[i] * dryWeight + v * mix;
                }
                if (!Float.isFinite(v)) v = 0f;
                wetBuf[i] = v;
            }
        }
    }

    /**
     * Multiplies two complex FFT spectra in place: {@code x = x * h}.
     * Used by {@link FilterCurveEqProcessor} partitioned FIR convolution.
     */
    public void complexMultiplyInPlace(float[] xRe, float[] xIm,
                                       float[] hRe, float[] hIm, int size) {
        if (xRe == null || xIm == null || hRe == null || hIm == null || size <= 0) return;
        int n = Math.min(size, Math.min(xRe.length, hRe.length));
        for (int k = 0; k < n; k++) {
            float rr = xRe[k] * hRe[k] - xIm[k] * hIm[k];
            float ii = xRe[k] * hIm[k] + xIm[k] * hRe[k];
            xRe[k] = rr;
            xIm[k] = ii;
        }
    }

    /**
     * Evaluates WSOLA normalized cross-correlation across {@code [searchStart, searchEnd]},
     * returning the best matching frame offset.
     */
    public int findBestWsolaCandidate(final float[] input, final int frames,
                                      final int channels, final int searchStart,
                                      final int searchEnd, final int refPos,
                                      final int corrLen, final int stride,
                                      final int defaultBest) {
        if (input == null || searchEnd < searchStart) return defaultBest;
        final int candidateCount = searchEnd - searchStart + 1;
        if (candidateCount <= 1) return searchStart;

        final int step = Math.max(1, stride);
        if (refPos + corrLen > frames) return defaultBest;
        double denB = 0.0;
        for (int i = 0; i < corrLen; i += step) {
            int baseB = (refPos + i) * channels;
            for (int c = 0; c < channels; c++) {
                float b = input[baseB + c];
                denB += (double) b * b;
            }
        }
        if (denB <= 1e-12) return defaultBest;

        int best = defaultBest;
        double bestScore = -1e30;
        for (int candidate = searchStart; candidate <= searchEnd; candidate++) {
            if (candidate + corrLen > frames) continue;
            double num = 0.0;
            double denA = 0.0;
            for (int i = 0; i < corrLen; i += step) {
                int baseA = (candidate + i) * channels;
                int baseB = (refPos + i) * channels;
                for (int c = 0; c < channels; c++) {
                    float a = input[baseA + c];
                    float b = input[baseB + c];
                    num += (double) a * b;
                    denA += (double) a * a;
                }
            }
            double den = Math.sqrt(denA * denB);
            double score = den > 1e-12 ? num / den : 0.0;
            if (score > bestScore) {
                bestScore = score;
                best = candidate;
            }
        }
        return best;
    }

    /**
     * Computes peak amplitude of a chunk in `[0, length)` using 4-way loop unrolling.
     */
    public float computeChunkPeak(float[] buf, int length) {
        if (buf == null || length <= 0) return 0f;
        int n = Math.min(buf.length, length);
        float p0 = 0f, p1 = 0f, p2 = 0f, p3 = 0f;
        int i = 0;
        int limit = n - 3;
        for (; i < limit; i += 4) {
            float a0 = Math.abs(buf[i]);
            float a1 = Math.abs(buf[i + 1]);
            float a2 = Math.abs(buf[i + 2]);
            float a3 = Math.abs(buf[i + 3]);
            if (a0 > p0) p0 = a0;
            if (a1 > p1) p1 = a1;
            if (a2 > p2) p2 = a2;
            if (a3 > p3) p3 = a3;
        }
        float peak = Math.max(Math.max(p0, p1), Math.max(p2, p3));
        for (; i < n; i++) {
            float a = Math.abs(buf[i]);
            if (a > peak) peak = a;
        }
        return peak;
    }

    // =========================================================================
    // 2. Android Version-Dependent Platform APIs (API 24 to API 36)
    // =========================================================================

    /**
     * Creates a low-latency {@link AudioTrack} using {@link AudioTrack.Builder}
     * with {@code PERFORMANCE_MODE_LOW_LATENCY} on API 26+ and the legacy
     * constructor on API 24–25. Buffer cap scales with sample rate and channels
     * ({@code sampleRate * channels * 4 / 10} = 100 ms float PCM).
     */
    @SuppressLint("NewApi")
    public AudioTrack createLowLatencyAudioTrack(int sampleRate, int channels,
                                                 int desiredBytes) {
        int sr = sampleRate > 0 ? sampleRate : RecordingEngine.DEFAULT_SAMPLE_RATE;
        int ch = channels == 2 ? 2 : 1;
        int mask = ch == 2 ? AudioFormat.CHANNEL_OUT_STEREO
                : AudioFormat.CHANNEL_OUT_MONO;
        int minBytes = AudioTrack.getMinBufferSize(
                sr, mask, AudioFormat.ENCODING_PCM_FLOAT);
        if (minBytes <= 0) minBytes = 8192;
        int capBytes = Math.max(minBytes, sr * ch * 4 / 10);
        int bufBytes = Math.max(minBytes, Math.min(desiredBytes, capBytes));
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioFormat af = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(sr)
                .setChannelMask(mask)
                .build();
        if (sdkInt() >= Build.VERSION_CODES.O) {
            try {
                return new AudioTrack.Builder()
                        .setAudioAttributes(attrs)
                        .setAudioFormat(af)
                        .setBufferSizeInBytes(bufBytes)
                        .setTransferMode(AudioTrack.MODE_STREAM)
                        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        .build();
            } catch (Throwable ignored) {}
        }
        return new AudioTrack(attrs, af, bufBytes, AudioTrack.MODE_STREAM, 0);
    }

    /**
     * Requests audio focus using {@link AudioFocusRequest} on API 26+ or legacy
     * {@link AudioManager#requestAudioFocus} on API 24–25.
     *
     * @return an opaque focus handle (non-null when granted), or null when denied.
     */
    @SuppressLint("NewApi")
    public Object requestAudioFocus(AudioManager am,
                                    AudioManager.OnAudioFocusChangeListener listener,
                                    Handler handler,
                                    int focusGain,
                                    int contentType) {
        if (am == null || listener == null) return null;
        try {
            if (sdkInt() >= Build.VERSION_CODES.O) {
                AudioFocusRequest req = new AudioFocusRequest.Builder(focusGain)
                        .setAudioAttributes(new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(contentType)
                                .build())
                        .setOnAudioFocusChangeListener(listener, handler)
                        .build();
                int res = am.requestAudioFocus(req);
                return res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ? req : null;
            } else {
                //noinspection deprecation
                int res = am.requestAudioFocus(listener,
                        AudioManager.STREAM_MUSIC, focusGain);
                return res == AudioManager.AUDIOFOCUS_REQUEST_GRANTED ? Boolean.TRUE : null;
            }
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Abandons audio focus previously acquired via {@link #requestAudioFocus}.
     */
    @SuppressLint("NewApi")
    public void abandonAudioFocus(AudioManager am, Object focusToken,
                                  AudioManager.OnAudioFocusChangeListener listener) {
        if (am == null) return;
        try {
            if (sdkInt() >= Build.VERSION_CODES.O && focusToken instanceof AudioFocusRequest) {
                am.abandonAudioFocusRequest((AudioFocusRequest) focusToken);
            } else if (listener != null) {
                //noinspection deprecation
                am.abandonAudioFocus(listener);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Starts a foreground service using {@link Context#startForegroundService}
     * on API 26+ with fallback to {@link Context#startService} on API 24–25.
     */
    @SuppressLint("NewApi")
    public boolean startForegroundServiceCompat(Context ctx, Intent intent) {
        if (ctx == null || intent == null) return false;
        try {
            if (sdkInt() >= Build.VERSION_CODES.O) {
                ctx.startForegroundService(intent);
            } else {
                ctx.startService(intent);
            }
            return true;
        } catch (Throwable first) {
            try {
                ctx.startService(intent);
                return true;
            } catch (Throwable second) {
                CrashLog.breadcrumbAsync(ctx, "startForegroundServiceCompat failed: "
                        + first + " / " + second);
                return false;
            }
        }
    }

    /**
     * Returns the Google Play–compliant {@link ServiceInfo} foreground service
     * type for background audio conversion.
     */
    @SuppressLint("InlinedApi")
    public int getConversionFgsType() {
        int sdk = sdkInt();
        if (sdk >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            return ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING;
        }
        if (sdk >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE;
        }
        return 0;
    }

    /**
     * Promotes a {@link Service} to the foreground with the appropriate
     * {@link ServiceInfo} foreground service type.
     */
    @SuppressLint("NewApi")
    public boolean promoteServiceToForeground(Service service, int notifId,
                                              Notification notif,
                                              boolean isMicrophone) {
        if (service == null || notif == null) return false;
        try {
            int type;
            if (isMicrophone) {
                type = sdkInt() >= Build.VERSION_CODES.Q
                        ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                        : 0;
            } else {
                type = getConversionFgsType();
            }
            if (type != 0) {
                service.startForeground(notifId, notif, type);
            } else {
                service.startForeground(notifId, notif);
            }
            return true;
        } catch (Throwable typed) {
            CrashLog.breadcrumbAsync(service, "typed startForeground failed: " + typed);
            if (sdkInt() >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                return false;
            }
            try {
                service.startForeground(notifId, notif);
                return true;
            } catch (Throwable untyped) {
                CrashLog.breadcrumbAsync(service, "startForeground failed: " + untyped);
                return false;
            }
        }
    }

    /**
     * Builds a WorkManager {@link ForegroundInfo} using {@code microphone} on
     * API 29+ or {@link #getConversionFgsType()} for conversions (untyped when 0).
     */
    @SuppressLint("InlinedApi")
    public ForegroundInfo createForegroundInfo(int notifId, Notification notif,
                                               boolean isMicrophone) {
        int type;
        if (isMicrophone) {
            type = sdkInt() >= Build.VERSION_CODES.Q
                    ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                    : 0;
        } else {
            type = getConversionFgsType();
        }
        if (type != 0) {
            return new ForegroundInfo(notifId, notif, type);
        }
        return new ForegroundInfo(notifId, notif);
    }

    /**
     * Creates a {@link NotificationChannel} on API 26+ (no-op on API 24–25).
     */
    @SuppressLint("NewApi")
    public void ensureNotificationChannel(Context ctx, String channelId,
                                          String name, String description,
                                          int importance) {
        if (ctx == null || sdkInt() < Build.VERSION_CODES.O) return;
        try {
            NotificationManager nm = (NotificationManager)
                    ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            NotificationChannel ch = new NotificationChannel(
                    channelId, name, importance);
            if (description != null) ch.setDescription(description);
            nm.createNotificationChannel(ch);
        } catch (Throwable ignored) {}
    }

    /**
     * Returns true on API 33+ (Android 13+) when {@code POST_NOTIFICATIONS}
     * permission has not yet been granted.
     */
    @SuppressLint("InlinedApi")
    public boolean requiresPostNotificationsPermission(Context ctx) {
        if (ctx == null || sdkInt() < 33) return false;
        try {
            return ContextCompat.checkSelfPermission(ctx,
                    Manifest.permission.POST_NOTIFICATIONS)
                    != PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** True when the platform MediaMuxer supports Opus muxing (API 26+). */
    public boolean isOpusMuxerSupported() {
        return sdkInt() >= Build.VERSION_CODES.O;
    }

    /**
     * Returns {@link MediaMuxer.OutputFormat#MUXER_OUTPUT_OGG} on API 29+
     * and {@link MediaMuxer.OutputFormat#MUXER_OUTPUT_WEBM} on API 24–28.
     */
    @SuppressLint("InlinedApi")
    public int getOpusMuxerOutputFormat() {
        return sdkInt() >= Build.VERSION_CODES.Q
                ? MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG
                : MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM;
    }

    /** Returns {@code "opus"} on API 29+ and {@code "webm"} on API 24–28. */
    public String getOpusFileExtension() {
        return sdkInt() >= Build.VERSION_CODES.Q ? "opus" : "webm";
    }

    /**
     * Counts physical microphones on API 28+ via {@link AudioManager#getMicrophones()},
     * returning -1 on API 24–27 or when unavailable.
     */
    @SuppressLint("NewApi")
    public int getPhysicalMicrophoneCount(AudioManager am) {
        if (am == null || sdkInt() < Build.VERSION_CODES.P) return -1;
        try {
            List<MicrophoneInfo> mics = am.getMicrophones();
            return mics == null ? -1 : mics.size();
        } catch (Throwable e) {
            return -1;
        }
    }

    /**
     * Checks active internet capability via {@link NetworkCapabilities} on API 23+
     * with legacy fallback.
     */
    public boolean isNetworkAvailable(Context ctx) {
        if (ctx == null) return false;
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    ctx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            if (sdkInt() >= Build.VERSION_CODES.M) {
                Network nw = cm.getActiveNetwork();
                if (nw == null) return false;
                NetworkCapabilities caps = cm.getNetworkCapabilities(nw);
                return caps != null && caps.hasCapability(
                        NetworkCapabilities.NET_CAPABILITY_INTERNET);
            } else {
                //noinspection deprecation
                android.net.NetworkInfo info = cm.getActiveNetworkInfo();
                //noinspection deprecation
                return info != null && info.isConnected();
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Registers a default network callback on API 24+ (Nougat+), unregistering
     * any previously registered callback held by this manager first.
     */
    public boolean registerDefaultNetworkCallback(Context ctx, final Runnable onAvailable) {
        if (ctx == null || onAvailable == null || sdkInt() < Build.VERSION_CODES.N) {
            return false;
        }
        try {
            Context appCtx = ctx.getApplicationContext() != null
                    ? ctx.getApplicationContext() : ctx;
            ConnectivityManager cm = (ConnectivityManager)
                    appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(@NonNull Network network) {
                    onAvailable.run();
                }
            };
            synchronized (networkCallbackLock) {
                if (registeredNetworkCallback != null) {
                    try {
                        cm.unregisterNetworkCallback(registeredNetworkCallback);
                    } catch (Throwable ignored) {}
                    registeredNetworkCallback = null;
                }
                cm.registerDefaultNetworkCallback(cb);
                registeredNetworkCallback = cb;
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Unregisters the currently managed default network callback, if any.
     */
    public void unregisterDefaultNetworkCallback(Context ctx) {
        if (ctx == null || sdkInt() < Build.VERSION_CODES.N) {
            return;
        }
        ConnectivityManager.NetworkCallback cb;
        synchronized (networkCallbackLock) {
            cb = registeredNetworkCallback;
            registeredNetworkCallback = null;
        }
        if (cb != null) {
            try {
                Context appCtx = ctx.getApplicationContext() != null
                        ? ctx.getApplicationContext() : ctx;
                ConnectivityManager cm = (ConnectivityManager)
                        appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    cm.unregisterNetworkCallback(cb);
                }
            } catch (Throwable ignored) {}
        }
    }

    /** Applies view elevation on API 21+. */
    public void setElevationCompat(View view, float elevationPx) {
        if (view != null && sdkInt() >= Build.VERSION_CODES.LOLLIPOP) {
            view.setElevation(elevationPx);
        }
    }

    /** True when running on Android 15 (API 35 / VANILLA_ICE_CREAM) or newer. */
    public boolean isAndroid15OrAbove() {
        return sdkInt() >= 35;
    }

    /**
     * Stops foreground state on a {@link Service} using {@link Service#STOP_FOREGROUND_REMOVE}
     * or {@link Service#STOP_FOREGROUND_DETACH} on API 24+.
     */
    @SuppressLint("NewApi")
    public void stopForegroundCompat(Service service, boolean removeNotification) {
        if (service == null) return;
        try {
            if (sdkInt() >= Build.VERSION_CODES.N) {
                service.stopForeground(removeNotification
                        ? Service.STOP_FOREGROUND_REMOVE
                        : Service.STOP_FOREGROUND_DETACH);
            } else {
                //noinspection deprecation
                service.stopForeground(removeNotification);
            }
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // 3. Phase 2 Hardware Input Enumeration, Safe Monitoring & BT Routing
    // =========================================================================

    /**
     * Returns {@link AudioDeviceInfo#getAddress()} on API 28+ or {@code ""} on
     * API 24–27 (never throwing on older SDKs or null values).
     */
    @SuppressLint({"NewApi", "InlinedApi"})
    @NonNull
    public String safeAddress(@Nullable AudioDeviceInfo dev) {
        if (dev == null || sdkInt() < Build.VERSION_CODES.P) return "";
        try {
            String addr = dev.getAddress();
            return addr != null ? addr : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Enumerates selectable audio input devices using a strict 9-type allowlist
     * keyed by {@code (getId(), safeAddress(dev))}. Never constructs an
     * {@link AudioRecord} during enumeration.
     */
    @SuppressLint({"NewApi", "InlinedApi"})
    @NonNull
    public List<AudioInputDevice> enumerateInputDevices(@Nullable Context ctx,
                                                        @Nullable AudioManager am) {
        List<AudioInputDevice> out = new ArrayList<>();
        out.add(AudioInputDevice.autoDefault());
        if (am == null || sdkInt() < Build.VERSION_CODES.M) {
            return out;
        }
        AudioDeviceInfo[] inputs;
        try {
            inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
        } catch (Throwable ignored) {
            return out;
        }
        if (inputs == null || inputs.length == 0) {
            return out;
        }

        final boolean btPermGranted = PermissionsHelper.hasBluetoothConnectPermission(ctx);
        final boolean micDirCached = readCachedMicDirectionSupport(ctx);
        final Set<String> seen = new HashSet<>();
        int builtInCount = 0;

        for (AudioDeviceInfo dev : inputs) {
            if (dev == null) continue;
            final int id = dev.getId();
            final String addr = safeAddress(dev);
            final String dedupKey = id + "|" + addr;
            if (!seen.add(dedupKey)) {
                continue;
            }

            final int type = dev.getType();
            final AudioInputDevice.Category category;
            final int preferredSource;
            final boolean isBluetooth;

            switch (type) {
                case AudioDeviceInfo.TYPE_BUILTIN_MIC:
                    builtInCount++;
                    if (builtInCount == 1) {
                        category = AudioInputDevice.Category.BUILTIN_PRIMARY;
                        preferredSource = MediaRecorder.AudioSource.MIC;
                    } else {
                        category = AudioInputDevice.Category.BUILTIN_SECONDARY;
                        preferredSource = MediaRecorder.AudioSource.CAMCORDER;
                    }
                    isBluetooth = false;
                    break;
                case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                case AudioDeviceInfo.TYPE_LINE_ANALOG:
                case AudioDeviceInfo.TYPE_AUX_LINE:
                    category = AudioInputDevice.Category.WIRED_HEADSET;
                    preferredSource = MediaRecorder.AudioSource.MIC;
                    isBluetooth = false;
                    break;
                case AudioDeviceInfo.TYPE_USB_DEVICE:
                case AudioDeviceInfo.TYPE_USB_HEADSET:
                case AudioDeviceInfo.TYPE_USB_ACCESSORY:
                    category = AudioInputDevice.Category.USB_INTERFACE;
                    preferredSource = MediaRecorder.AudioSource.UNPROCESSED;
                    isBluetooth = false;
                    break;
                case AudioDeviceInfo.TYPE_BLE_HEADSET:
                    if (sdkInt() < Build.VERSION_CODES.S) continue;
                    category = AudioInputDevice.Category.BLUETOOTH_BLE;
                    preferredSource = MediaRecorder.AudioSource.MIC;
                    isBluetooth = true;
                    break;
                case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                    category = AudioInputDevice.Category.BLUETOOTH_SCO;
                    preferredSource = MediaRecorder.AudioSource.MIC;
                    isBluetooth = true;
                    break;
                default:
                    // Drop TYPE_HDMI, TYPE_LINE_DIGITAL, TYPE_DOCK, TYPE_ECHO_REFERENCE,
                    // TYPE_TELEPHONY, TYPE_FM_TUNER, TYPE_REMOTE_SUBMIX, TYPE_IP,
                    // TYPE_BUS, TYPE_TV_TUNER, TYPE_UNKNOWN, and any virtual/future types.
                    continue;
            }

            final boolean requiresBtPerm = isBluetooth
                    && sdkInt() >= Build.VERSION_CODES.S
                    && !btPermGranted;

            CharSequence rawProduct = null;
            try {
                rawProduct = dev.getProductName();
            } catch (Throwable ignored) {}
            String productName = rawProduct != null ? rawProduct.toString().trim() : "";

            String displayName;
            if (isBluetooth) {
                if (requiresBtPerm || productName.isEmpty()
                        || isGenericBluetoothName(productName)) {
                    displayName = (category == AudioInputDevice.Category.BLUETOOTH_BLE)
                            ? "Bluetooth Mic (BLE Audio)"
                            : "Bluetooth Mic (SCO)";
                } else {
                    displayName = productName;
                }
            } else if (!productName.isEmpty()) {
                displayName = productName;
            } else {
                displayName = fallbackDisplayName(category, builtInCount);
            }

            int[] sampleRates = new int[0];
            try {
                int[] sr = dev.getSampleRates();
                if (sr != null) sampleRates = sr;
            } catch (Throwable ignored) {}

            int[] channelCounts = new int[0];
            try {
                int[] ch = dev.getChannelCounts();
                if (ch != null) channelCounts = ch;
            } catch (Throwable ignored) {}

            boolean supportsMicDir = (type == AudioDeviceInfo.TYPE_BUILTIN_MIC)
                    && sdkInt() >= Build.VERSION_CODES.Q
                    && micDirCached;

            String keyName = !productName.isEmpty() ? productName : displayName;
            String stableKey = AudioInputDevice.buildInputDeviceKey(
                    category, type, addr, keyName);

            out.add(new AudioInputDevice(
                    id,
                    type,
                    addr,
                    stableKey,
                    category,
                    preferredSource,
                    displayName,
                    sampleRates,
                    channelCounts,
                    supportsMicDir,
                    requiresBtPerm));
        }
        return out;
    }

    private static boolean isGenericBluetoothName(@NonNull String name) {
        String lower = name.toLowerCase(java.util.Locale.ROOT);
        return lower.equals("bluetooth") || lower.equals("bt")
                || lower.equals("headset") || lower.equals("unknown");
    }

    @NonNull
    private static String fallbackDisplayName(@NonNull AudioInputDevice.Category category,
                                              int builtInIndex) {
        switch (category) {
            case BUILTIN_PRIMARY:
                return "Built-in Mic";
            case BUILTIN_SECONDARY:
                return builtInIndex > 1 ? "Built-in Mic (Secondary)" : "Built-in Mic (Rear)";
            case WIRED_HEADSET:
                return "Wired Headset Mic";
            case USB_INTERFACE:
                return "USB Audio Interface";
            case BLUETOOTH_BLE:
                return "Bluetooth Mic (BLE Audio)";
            case BLUETOOTH_SCO:
                return "Bluetooth Mic (SCO)";
            default:
                return AudioInputDevice.DEFAULT_AUTO_DISPLAY_NAME;
        }
    }

    private static boolean readCachedMicDirectionSupport(@Nullable Context ctx) {
        if (ctx == null) return true;
        try {
            Context appCtx = ctx.getApplicationContext() != null
                    ? ctx.getApplicationContext() : ctx;
            SharedPreferences prefs = appCtx.getSharedPreferences(
                    INPUT_ROUTING_PREFS, Context.MODE_PRIVATE);
            return prefs.getBoolean(PREF_MIC_DIRECTION_SUPPORTED, true);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * Strict 4-type output allowlist for feedback-safe live input monitoring.
     * Permits ONLY wired headphones, wired headsets, USB headsets, and USB audio devices.
     * Automatically rejects built-in speakers, earpiece, Bluetooth A2DP, and HDMI.
     */
    @SuppressLint({"NewApi", "InlinedApi"})
    public boolean isSafeMonitoringOutput(@Nullable AudioDeviceInfo dev) {
        if (dev == null) return false;
        switch (dev.getType()) {
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_DEVICE:
                return true;
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER:
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE:
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE:
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_HDMI:
            default:
                return false;
        }
    }

    /**
     * Deterministically selects the best safe monitoring output device in strict
     * priority order: {@code TYPE_USB_HEADSET > TYPE_USB_DEVICE > TYPE_WIRED_HEADSET
     * > TYPE_WIRED_HEADPHONES}, or returns {@code null} if none is connected.
     */
    @SuppressLint({"NewApi", "InlinedApi"})
    @Nullable
    public AudioDeviceInfo findBestSafeMonitoringOutput(@Nullable AudioManager am) {
        if (am == null || sdkInt() < Build.VERSION_CODES.M) return null;
        AudioDeviceInfo[] outputs;
        try {
            outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        } catch (Throwable ignored) {
            return null;
        }
        if (outputs == null || outputs.length == 0) return null;
        AudioDeviceInfo best = null;
        int bestRank = Integer.MAX_VALUE;
        for (AudioDeviceInfo dev : outputs) {
            if (dev == null || !isSafeMonitoringOutput(dev)) continue;
            int rank;
            switch (dev.getType()) {
                case AudioDeviceInfo.TYPE_USB_HEADSET:
                    rank = 0;
                    break;
                case AudioDeviceInfo.TYPE_USB_DEVICE:
                    rank = 1;
                    break;
                case AudioDeviceInfo.TYPE_WIRED_HEADSET:
                    rank = 2;
                    break;
                case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                    rank = 3;
                    break;
                default:
                    continue;
            }
            if (rank < bestRank) {
                bestRank = rank;
                best = dev;
                if (rank == 0) break;
            }
        }
        return best;
    }

    /**
     * Registers {@code ACTION_AUDIO_BECOMING_NOISY} off the main thread on
     * {@code monitorCallbackHandler}, using {@link Context#RECEIVER_NOT_EXPORTED}
     * on API 33+ and the 4-arg handler overload on API 24–32.
     */
    @SuppressLint({"NewApi", "InlinedApi", "UnspecifiedRegisterReceiverFlag"})
    public void registerNoisyReceiver(@Nullable Context ctx,
                                      @Nullable BroadcastReceiver noisyRx,
                                      @Nullable IntentFilter filter,
                                      @Nullable Handler monitorCallbackHandler) {
        if (ctx == null || noisyRx == null || filter == null) return;
        if (sdkInt() >= 33) {
            ctx.registerReceiver(noisyRx, filter, null, monitorCallbackHandler,
                    Context.RECEIVER_NOT_EXPORTED);
        } else {
            ctx.registerReceiver(noisyRx, filter, null, monitorCallbackHandler);
        }
    }

    /**
     * Applies API 29+ microphone direction and optional field dimension to an
     * initialized {@link AudioRecord} (before {@code startRecording()}).
     *
     * @return {@code true} if the platform accepted the preference (or API &lt; 29 /
     *         direction is unspecified), {@code false} if the HAL explicitly rejected it.
     */
    @SuppressLint({"NewApi", "InlinedApi"})
    public boolean applyPreferredMicDirection(@Nullable AudioRecord ar,
                                              int direction,
                                              float fieldDim) {
        if (ar == null || sdkInt() < Build.VERSION_CODES.Q) return true;
        try {
            boolean ok = ar.setPreferredMicrophoneDirection(direction);
            if (!ok) return false;
            if (direction != MicrophoneDirection.MIC_DIRECTION_UNSPECIFIED) {
                float clamped = Math.max(-1.0f, Math.min(1.0f, fieldDim));
                ar.setPreferredMicrophoneFieldDimension(clamped);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns true while TakeOne itself owns {@link AudioManager#MODE_IN_COMMUNICATION}
     * for an active Bluetooth OEM fallback capture session.
     */
    public boolean isTakeOneOwnedCommunicationMode() {
        return takeOneOwnedCommunicationMode;
    }

    /**
     * Immediately wakes any in-flight Bluetooth handshake or OEM fallback latch
     * so preemption never stalls for 400–800 ms.
     */
    public void cancelActiveHandshakeLatch() {
        CountDownLatch latch = activeHandshakeLatch.get();
        if (latch != null) {
            latch.countDown();
        }
    }

    /**
     * Returns true on API 24–30, or on API 31+ (Android 12+) when
     * {@link Manifest.permission#BLUETOOTH_CONNECT} has been granted.
     */
    @SuppressLint("InlinedApi")
    public boolean hasBluetoothConnectPermission(Context ctx) {
        if (sdkInt() < Build.VERSION_CODES.S) return true;
        if (ctx == null) return false;
        try {
            return ContextCompat.checkSelfPermission(ctx,
                    Manifest.permission.BLUETOOTH_CONNECT)
                    == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns true on API 31+ when a Bluetooth audio input device is connected
     * and {@link Manifest.permission#BLUETOOTH_CONNECT} has not yet been granted.
     */
    public boolean shouldRequestBluetoothConnectPermission(Context ctx, AudioManager am) {
        if (ctx == null || am == null || sdkInt() < Build.VERSION_CODES.S) {
            return false;
        }
        if (hasBluetoothConnectPermission(ctx)) {
            return false;
        }
        return findBluetoothInputDevice(am) != null;
    }

    /**
     * Finds a connected Bluetooth microphone input device ({@code TYPE_BLE_HEADSET}
     * on API 31+ or {@code TYPE_BLUETOOTH_SCO} on API 24+), or returns null if
     * no Bluetooth headset mic is connected.
     */
    @SuppressLint({"NewApi", "InlinedApi"})
    public AudioDeviceInfo findBluetoothInputDevice(AudioManager am) {
        if (am == null || sdkInt() < Build.VERSION_CODES.M) return null;
        try {
            AudioDeviceInfo[] inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
            if (inputs == null) return null;
            AudioDeviceInfo scoMatch = null;
            for (AudioDeviceInfo dev : inputs) {
                if (dev == null) continue;
                int type = dev.getType();
                if (sdkInt() >= Build.VERSION_CODES.S
                        && type == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                    return dev;
                }
                if (type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO && scoMatch == null) {
                    scoMatch = dev;
                }
            }
            return scoMatch;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Resolves a live {@link AudioDeviceInfo} input matching {@code selectedDevice}
     * by {@code (deviceId, deviceAddress)} or type/address fallback.
     */
    @SuppressLint({"NewApi", "InlinedApi"})
    @Nullable
    public AudioDeviceInfo findLiveInputDevice(@Nullable AudioManager am,
                                               @Nullable AudioInputDevice selectedDevice) {
        if (am == null || selectedDevice == null || selectedDevice.isAutoDefault()) {
            return null;
        }
        AudioDeviceInfo[] inputs;
        try {
            inputs = am.getDevices(AudioManager.GET_DEVICES_INPUTS);
        } catch (Throwable ignored) {
            return null;
        }
        if (inputs == null) return null;
        AudioDeviceInfo typeAndAddrMatch = null;
        AudioDeviceInfo typeOnlyMatch = null;
        for (AudioDeviceInfo dev : inputs) {
            if (dev == null) continue;
            String addr = safeAddress(dev);
            if (dev.getId() == selectedDevice.deviceId
                    && addr.equals(selectedDevice.deviceAddress)) {
                return dev;
            }
            if (dev.getType() == selectedDevice.androidDeviceType) {
                if (!selectedDevice.deviceAddress.isEmpty()
                        && selectedDevice.deviceAddress.equals(addr)) {
                    typeAndAddrMatch = dev;
                } else if (typeOnlyMatch == null) {
                    typeOnlyMatch = dev;
                }
            }
        }
        return typeAndAddrMatch != null ? typeAndAddrMatch : typeOnlyMatch;
    }

    @SuppressLint({"NewApi", "InlinedApi"})
    @Nullable
    private AudioDeviceInfo findMatchingCommSink(@NonNull AudioManager am,
                                                 @Nullable AudioInputDevice selectedDevice,
                                                 @NonNull AudioDeviceInfo btInput) {
        List<AudioDeviceInfo> commDevs;
        try {
            commDevs = am.getAvailableCommunicationDevices();
        } catch (Throwable ignored) {
            return null;
        }
        if (commDevs == null || commDevs.isEmpty()) return null;

        boolean explicitSelection = selectedDevice != null && !selectedDevice.isAutoDefault();
        String targetAddr = explicitSelection && !selectedDevice.deviceAddress.isEmpty()
                ? selectedDevice.deviceAddress
                : safeAddress(btInput);

        if (explicitSelection) {
            int targetType = selectedDevice.androidDeviceType;
            AudioDeviceInfo typeOnly = null;
            for (AudioDeviceInfo d : commDevs) {
                if (d == null || d.getType() != targetType) continue;
                if (!targetAddr.isEmpty() && targetAddr.equals(safeAddress(d))) {
                    return d;
                }
                if (typeOnly == null) typeOnly = d;
            }
            return typeOnly;
        }

        // AUTO_DEFAULT: prioritize TYPE_BLE_HEADSET > TYPE_BLUETOOTH_SCO
        AudioDeviceInfo bleAddr = null;
        AudioDeviceInfo bleAny = null;
        AudioDeviceInfo scoAddr = null;
        AudioDeviceInfo scoAny = null;
        for (AudioDeviceInfo d : commDevs) {
            if (d == null) continue;
            int t = d.getType();
            String a = safeAddress(d);
            if (t == AudioDeviceInfo.TYPE_BLE_HEADSET) {
                if (!targetAddr.isEmpty() && targetAddr.equals(a) && bleAddr == null) {
                    bleAddr = d;
                }
                if (bleAny == null) bleAny = d;
            } else if (t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                if (!targetAddr.isEmpty() && targetAddr.equals(a) && scoAddr == null) {
                    scoAddr = d;
                }
                if (scoAny == null) scoAny = d;
            }
        }
        if (bleAddr != null) return bleAddr;
        if (bleAny != null) return bleAny;
        if (scoAddr != null) return scoAddr;
        return scoAny;
    }

    @SuppressLint({"NewApi", "InlinedApi"})
    private boolean commDeviceMatches(@Nullable AudioDeviceInfo current,
                                      @NonNull AudioDeviceInfo expected) {
        if (current == null) return false;
        if (current.getType() != expected.getType()) return false;
        String expAddr = safeAddress(expected);
        String curAddr = safeAddress(current);
        if (!expAddr.isEmpty() && !curAddr.isEmpty()) {
            return expAddr.equals(curAddr);
        }
        return current.getId() == expected.getId();
    }

    /**
     * Executes the bounded outside-lock Bluetooth capture handshake for both
     * {@code AUTO_DEFAULT} and explicit Bluetooth selections across API 24–30
     * (SCO broadcast handshake) and API 31–36 ({@code setCommunicationDevice}).
     *
     * @return immutable {@link BtRouteSession} on success, or {@code null} on
     *         unavailable/denied/timeout/preemption.
     */
    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission"})
    @Nullable
    public BtRouteSession routeBluetoothForCapture(@Nullable Context ctx,
                                                   @Nullable AudioManager am,
                                                   @Nullable AudioInputDevice selectedDevice,
                                                   long timeoutMs,
                                                   @Nullable BooleanSupplier isStillValid) {
        if (ctx == null || am == null) return null;
        if (selectedDevice != null && !selectedDevice.isAutoDefault()
                && !selectedDevice.isBluetooth()) {
            return null;
        }
        if (!hasBluetoothConnectPermission(ctx)) {
            return null;
        }
        AudioDeviceInfo btInput = (selectedDevice != null && !selectedDevice.isAutoDefault())
                ? findLiveInputDevice(am, selectedDevice)
                : findBluetoothInputDevice(am);
        if (btInput == null) {
            return null;
        }
        long waitMs = timeoutMs > 0L ? timeoutMs : 800L;
        BooleanSupplier valid = isStillValid != null ? isStillValid : () -> true;

        if (sdkInt() >= Build.VERSION_CODES.S) {
            return routeBluetoothApi31Plus(am, selectedDevice, btInput, waitMs, valid);
        } else {
            return routeBluetoothApi24To30(ctx, am, btInput, waitMs, valid);
        }
    }

    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission"})
    @Nullable
    private BtRouteSession routeBluetoothApi31Plus(@NonNull AudioManager am,
                                                   @Nullable AudioInputDevice selectedDevice,
                                                   @NonNull AudioDeviceInfo btInput,
                                                   long timeoutMs,
                                                   @NonNull BooleanSupplier isStillValid) {
        final AudioDeviceInfo commDev = findMatchingCommSink(am, selectedDevice, btInput);
        if (commDev == null) return null;

        final long myRoutingToken;
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean matched = new AtomicBoolean(false);
        AudioManager.OnCommunicationDeviceChangedListener listener = dev -> {
            if (commDeviceMatches(dev, commDev)) {
                matched.set(true);
                latch.countDown();
            }
        };

        boolean listenerRegistered = false;
        boolean needAwait = false;
        try {
            synchronized (routingLock) {
                if (!isStillValid.getAsBoolean()) {
                    return null;
                }
                if (isExternalCallActiveLocked(am)) {
                    return BtRouteSession.callActiveAbort();
                }
                myRoutingToken = ++routingToken;
                try {
                    am.addOnCommunicationDeviceChangedListener(Runnable::run, listener);
                    listenerRegistered = true;
                } catch (Throwable ignored) {
                    return null;
                }
                boolean ok;
                try {
                    ok = am.setCommunicationDevice(commDev);
                } catch (IllegalArgumentException | SecurityException e) {
                    ok = false;
                }
                if (!ok) {
                    return null;
                }
                takeOneSetCommunicationDevice = true;
                AudioDeviceInfo current = null;
                try {
                    current = am.getCommunicationDevice();
                } catch (Throwable ignored) {}
                if (commDeviceMatches(current, commDev) || matched.get()) {
                    return new BtRouteSession(btInput, commDev, myRoutingToken);
                }
                activeHandshakeLatch.set(latch);
                if (myRoutingToken != routingToken || !isStillValid.getAsBoolean()) {
                    activeHandshakeLatch.compareAndSet(latch, null);
                    if (myRoutingToken == routingToken) {
                        clearBluetoothMicRoutingLocked(am, false);
                    }
                    return null;
                }
                needAwait = true;
            }

            if (needAwait) {
                try {
                    latch.await(timeoutMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    synchronized (routingLock) {
                        activeHandshakeLatch.compareAndSet(latch, null);
                    }
                }
            }

            synchronized (routingLock) {
                if (isExternalCallActiveLocked(am)) {
                    if (myRoutingToken == routingToken) {
                        releaseOwnedRouteOnlyLocked(am);
                    }
                    return BtRouteSession.callActiveAbort();
                }
                AudioDeviceInfo current = null;
                try {
                    current = am.getCommunicationDevice();
                } catch (Throwable ignored) {}
                boolean okNow = matched.get() || commDeviceMatches(current, commDev);
                if (okNow && myRoutingToken == routingToken && isStillValid.getAsBoolean()) {
                    return new BtRouteSession(btInput, commDev, myRoutingToken);
                }
                if (myRoutingToken == routingToken) {
                    clearBluetoothMicRoutingLocked(am, false);
                }
                return null;
            }
        } finally {
            if (listenerRegistered) {
                try {
                    am.removeOnCommunicationDeviceChangedListener(listener);
                } catch (Throwable ignored) {}
            }
        }
    }

    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission", "UnspecifiedRegisterReceiverFlag"})
    @Nullable
    private BtRouteSession routeBluetoothApi24To30(@NonNull Context ctx,
                                                   @NonNull AudioManager am,
                                                   @NonNull AudioDeviceInfo btInput,
                                                   long timeoutMs,
                                                   @NonNull BooleanSupplier isStillValid) {
        try {
            if (!am.isBluetoothScoAvailableOffCall()) {
                return null;
            }
        } catch (Throwable ignored) {
            return null;
        }

        final Context appCtx = ctx.getApplicationContext() != null
                ? ctx.getApplicationContext() : ctx;
        final HandlerThread scoThread = new HandlerThread("takeone-bt-sco");
        scoThread.start();
        final Handler scoHandler = new Handler(scoThread.getLooper());
        final CountDownLatch latch = new CountDownLatch(1);
        final AtomicBoolean handshakeActive = new AtomicBoolean(true);
        final AtomicBoolean connected = new AtomicBoolean(false);
        final AtomicBoolean scoDropped = new AtomicBoolean(false);

        final long myRoutingToken;
        final boolean wasScoAlreadyOn;

        final Runnable[] verifyHolder = new Runnable[1];
        final BroadcastReceiver[] rxHolder = new BroadcastReceiver[1];

        synchronized (routingLock) {
            if (!isStillValid.getAsBoolean()) {
                scoThread.quitSafely();
                return null;
            }
            if (isExternalCallActiveLocked(am)) {
                scoThread.quitSafely();
                return BtRouteSession.callActiveAbort();
            }
            myRoutingToken = ++routingToken;
            //noinspection deprecation
            wasScoAlreadyOn = am.isBluetoothScoOn();

            verifyHolder[0] = () -> {
                if (scoDropped.get()) return;
                synchronized (routingLock) {
                    if (handshakeActive.compareAndSet(true, false)
                            && myRoutingToken == routingToken
                            && isStillValid.getAsBoolean()) {
                        if (!isExternalCallActiveLocked(am)) {
                            try {
                                //noinspection deprecation
                                am.setBluetoothScoOn(true);
                                connected.set(true);
                            } catch (Throwable ignored) {}
                        }
                        latch.countDown();
                    }
                }
            };

            rxHolder[0] = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent intent) {
                    if (intent == null) return;
                    int state = intent.getIntExtra(
                            AudioManager.EXTRA_SCO_AUDIO_STATE,
                            AudioManager.SCO_AUDIO_STATE_ERROR);
                    if (state == AudioManager.SCO_AUDIO_STATE_DISCONNECTED
                            || state == AudioManager.SCO_AUDIO_STATE_ERROR) {
                        scoDropped.set(true);
                        scoHandler.removeCallbacks(verifyHolder[0]);
                        return;
                    }
                    if (state == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                        if (isInitialStickyBroadcast()) {
                            if (!wasScoAlreadyOn) {
                                // Ignore stale sticky CONNECTED when SCO wasn't already on.
                                return;
                            }
                            // Async stability re-check (~75 ms) on scoHandler without blocking onReceive().
                            scoDropped.set(false);
                            scoHandler.removeCallbacks(verifyHolder[0]);
                            scoHandler.postDelayed(verifyHolder[0], 75L);
                            return;
                        }
                        synchronized (routingLock) {
                            if (handshakeActive.compareAndSet(true, false)
                                    && myRoutingToken == routingToken
                                    && isStillValid.getAsBoolean()) {
                                if (!isExternalCallActiveLocked(am)) {
                                    try {
                                        //noinspection deprecation
                                        am.setBluetoothScoOn(true);
                                        connected.set(true);
                                    } catch (Throwable ignored) {}
                                }
                                latch.countDown();
                            }
                        }
                    }
                }
            };
        }

        boolean receiverRegistered = false;
        boolean succeeded = false;
        try {
            IntentFilter filter = new IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED);
            appCtx.registerReceiver(rxHolder[0], filter, null, scoHandler);
            receiverRegistered = true;

            boolean needAwait = false;
            synchronized (routingLock) {
                if (myRoutingToken != routingToken || !isStillValid.getAsBoolean()) {
                    return null;
                }
                if (isExternalCallActiveLocked(am)) {
                    return BtRouteSession.callActiveAbort();
                }
                takeOneStartedBluetoothSco = true;
                try {
                    //noinspection deprecation
                    am.startBluetoothSco();
                } catch (Throwable ignored) {
                    clearBluetoothMicRoutingLocked(am, false);
                    return null;
                }
                activeHandshakeLatch.set(latch);
                if (myRoutingToken != routingToken || !isStillValid.getAsBoolean()) {
                    activeHandshakeLatch.compareAndSet(latch, null);
                    if (myRoutingToken == routingToken) {
                        clearBluetoothMicRoutingLocked(am, false);
                    }
                    return null;
                }
                needAwait = true;
            }

            if (needAwait) {
                try {
                    latch.await(timeoutMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    synchronized (routingLock) {
                        activeHandshakeLatch.compareAndSet(latch, null);
                    }
                }
            }

            synchronized (routingLock) {
                if (isExternalCallActiveLocked(am)) {
                    takeOneStartedBluetoothSco = false;
                    return BtRouteSession.callActiveAbort();
                }
                if (connected.get() && myRoutingToken == routingToken && isStillValid.getAsBoolean()) {
                    succeeded = true;
                    return new BtRouteSession(btInput, null, myRoutingToken);
                }
                return null;
            }
        } finally {
            synchronized (routingLock) {
                handshakeActive.set(false);
                scoHandler.removeCallbacks(verifyHolder[0]);
                if (!succeeded && myRoutingToken == routingToken) {
                    clearBluetoothMicRoutingLocked(am, false);
                }
            }
            if (receiverRegistered) {
                try {
                    appCtx.unregisterReceiver(rxHolder[0]);
                } catch (Throwable ignored) {}
            }
            scoThread.quitSafely();
        }
    }

    /**
     * Encapsulates Step 5 OEM {@code MODE_IN_COMMUNICATION} escalation when the
     * 250 ms post-start route-settle check did not settle on Bluetooth.
     *
     * <p>Checks {@link AudioManager#getMode()} strictly inside {@code routingLock}
     * to guarantee active cellular/VoIP calls are never hijacked (returning
     * {@link EscalationResult#ABORT_CALL_ACTIVE} after releasing any TakeOne-owned
     * BT route without touching {@code AudioManager.setMode}).
     */
    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission"})
    @NonNull
    public EscalationResult escalateBluetoothToCommunicationMode(@Nullable Context ctx,
                                                                 @Nullable AudioManager am,
                                                                 @Nullable BtRouteSession session,
                                                                 long timeoutMs,
                                                                 @Nullable BooleanSupplier isStillValid) {
        if (am == null || session == null) return EscalationResult.FALLBACK_TO_BUILTIN;
        BooleanSupplier valid = isStillValid != null ? isStillValid : () -> true;
        long waitMs = timeoutMs > 0L ? timeoutMs : 400L;

        AudioManager.OnCommunicationDeviceChangedListener listener = null;
        boolean listenerRegistered = false;
        CountDownLatch latch = null;
        AtomicBoolean matched = new AtomicBoolean(false);
        boolean needAwait = false;

        try {
            synchronized (routingLock) {
                if (session.routingToken != routingToken || !valid.getAsBoolean()) {
                    return EscalationResult.FALLBACK_TO_BUILTIN;
                }
                int curMode = am.getMode();
                if (curMode == AudioManager.MODE_IN_CALL
                        || curMode == AudioManager.MODE_RINGTONE
                        || (curMode == AudioManager.MODE_IN_COMMUNICATION
                        && !takeOneOwnedCommunicationMode)) {
                    // Active call detected: release any TakeOne-owned comm device / SCO
                    // WITHOUT calling am.setMode(...) or setting takeOneOwnedCommunicationMode.
                    releaseOwnedRouteOnlyLocked(am);
                    return EscalationResult.ABORT_CALL_ACTIVE;
                }

                if (!takeOneOwnedCommunicationMode) {
                    priorAudioMode = curMode;
                }
                try {
                    am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                    takeOneOwnedCommunicationMode = true;
                } catch (Throwable ignored) {
                    clearBluetoothMicRoutingLocked(am, false);
                    return EscalationResult.FALLBACK_TO_BUILTIN;
                }

                if (sdkInt() < Build.VERSION_CODES.S) {
                    // API 24–30: skip API 31+ setCommunicationDevice re-bind.
                    return EscalationResult.SUCCESS;
                }

                final AudioDeviceInfo commSink = session.commSinkDevice;
                if (commSink == null) {
                    clearBluetoothMicRoutingLocked(am, false);
                    return EscalationResult.FALLBACK_TO_BUILTIN;
                }

                AudioDeviceInfo curComm = null;
                try {
                    curComm = am.getCommunicationDevice();
                } catch (Throwable ignored) {}
                if (commDeviceMatches(curComm, commSink)) {
                    return EscalationResult.SUCCESS;
                }

                final CountDownLatch waitLatch = new CountDownLatch(1);
                latch = waitLatch;
                listener = dev -> {
                    if (commDeviceMatches(dev, commSink)) {
                        matched.set(true);
                        waitLatch.countDown();
                    }
                };
                try {
                    am.addOnCommunicationDeviceChangedListener(Runnable::run, listener);
                    listenerRegistered = true;
                } catch (Throwable ignored) {
                    clearBluetoothMicRoutingLocked(am, false);
                    return EscalationResult.FALLBACK_TO_BUILTIN;
                }

                boolean ok;
                try {
                    ok = am.setCommunicationDevice(commSink);
                } catch (IllegalArgumentException | SecurityException e) {
                    ok = false;
                }
                if (!ok) {
                    if (session.routingToken == routingToken) {
                        clearBluetoothMicRoutingLocked(am, false);
                    }
                    return EscalationResult.FALLBACK_TO_BUILTIN;
                }
                takeOneSetCommunicationDevice = true;

                try {
                    curComm = am.getCommunicationDevice();
                } catch (Throwable ignored) {}
                if (commDeviceMatches(curComm, commSink) || matched.get()) {
                    return EscalationResult.SUCCESS;
                }

                activeHandshakeLatch.set(waitLatch);
                if (session.routingToken != routingToken || !valid.getAsBoolean()) {
                    activeHandshakeLatch.compareAndSet(waitLatch, null);
                    if (session.routingToken == routingToken) {
                        clearBluetoothMicRoutingLocked(am, false);
                    }
                    return EscalationResult.FALLBACK_TO_BUILTIN;
                }
                needAwait = true;
            }

            if (needAwait && latch != null) {
                try {
                    latch.await(waitMs, TimeUnit.MILLISECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                } finally {
                    synchronized (routingLock) {
                        activeHandshakeLatch.compareAndSet(latch, null);
                    }
                }
            }

            synchronized (routingLock) {
                if (isExternalCallActiveLocked(am)) {
                    if (session.routingToken == routingToken) {
                        releaseOwnedRouteOnlyLocked(am);
                        takeOneOwnedCommunicationMode = false;
                        priorAudioMode = AudioManager.MODE_NORMAL;
                    }
                    return EscalationResult.ABORT_CALL_ACTIVE;
                }
                AudioDeviceInfo curComm = null;
                try {
                    curComm = am.getCommunicationDevice();
                } catch (Throwable ignored) {}
                boolean okNow = matched.get()
                        || (session.commSinkDevice != null
                        && commDeviceMatches(curComm, session.commSinkDevice));
                if (okNow && session.routingToken == routingToken && valid.getAsBoolean()) {
                    return EscalationResult.SUCCESS;
                }
                if (session.routingToken == routingToken) {
                    clearBluetoothMicRoutingLocked(am, false);
                }
                return EscalationResult.FALLBACK_TO_BUILTIN;
            }
        } finally {
            if (listenerRegistered && listener != null) {
                try {
                    am.removeOnCommunicationDeviceChangedListener(listener);
                } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * Releases any TakeOne-owned communication device or SCO link without
     * altering {@code AudioManager.setMode}. Caller must hold {@code routingLock}.
     */
    private boolean isExternalCallActiveLocked(@NonNull AudioManager am) {
        int curMode = am.getMode();
        return (curMode == AudioManager.MODE_IN_CALL)
                || (curMode == AudioManager.MODE_RINGTONE)
                || (curMode == AudioManager.MODE_IN_COMMUNICATION
                        && !takeOneOwnedCommunicationMode);
    }

    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission"})
    private void releaseOwnedRouteOnlyLocked(@NonNull AudioManager am) {
        try {
            if (sdkInt() >= Build.VERSION_CODES.S) {
                if (takeOneSetCommunicationDevice) {
                    takeOneSetCommunicationDevice = false;
                    am.clearCommunicationDevice();
                }
            } else {
                boolean externalCall = (am.getMode() == AudioManager.MODE_IN_CALL)
                        || (am.getMode() == AudioManager.MODE_RINGTONE)
                        || (am.getMode() == AudioManager.MODE_IN_COMMUNICATION
                                && !takeOneOwnedCommunicationMode);
                if (takeOneStartedBluetoothSco) {
                    takeOneStartedBluetoothSco = false;
                    if (!externalCall) {
                        //noinspection deprecation
                        am.setBluetoothScoOn(false);
                        //noinspection deprecation
                        am.stopBluetoothSco();
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * Legacy compatibility helper retained for existing Phase 1 unit tests.
     * Routes {@code recorder} to a connected Bluetooth headset microphone if one
     * is available and permitted.
     */
    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission"})
    public boolean routeBluetoothMicIfAvailable(Context ctx, AudioManager am,
                                                AudioRecord recorder) {
        if (am == null || recorder == null) return false;
        if (!hasBluetoothConnectPermission(ctx)) return false;
        try {
            AudioDeviceInfo btInput = findBluetoothInputDevice(am);
            if (btInput == null) return false;
            synchronized (routingLock) {
                if (isExternalCallActiveLocked(am)) {
                    return false;
                }
                recorder.setPreferredDevice(btInput);
                ++routingToken;
                if (sdkInt() >= Build.VERSION_CODES.S) {
                    AudioDeviceInfo commDev = findMatchingCommSink(am, null, btInput);
                    if (commDev != null) {
                        boolean ok = am.setCommunicationDevice(commDev);
                        if (ok) {
                            takeOneSetCommunicationDevice = true;
                        }
                    }
                } else if (am.isBluetoothScoAvailableOffCall()) {
                    takeOneStartedBluetoothSco = true;
                    //noinspection deprecation
                    am.startBluetoothSco();
                    //noinspection deprecation
                    am.setBluetoothScoOn(true);
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Releases any active Bluetooth communication/SCO microphone routing and
     * restores {@code priorAudioMode} when TakeOne owned {@code MODE_IN_COMMUNICATION}.
     */
    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission"})
    public void clearBluetoothMicRouting(AudioManager am) {
        if (am == null) return;
        synchronized (routingLock) {
            clearBluetoothMicRoutingLocked(am, true);
        }
    }

    @SuppressLint({"NewApi", "InlinedApi", "MissingPermission"})
    private void clearBluetoothMicRoutingLocked(@NonNull AudioManager am,
                                                boolean bumpToken) {
        if (bumpToken) {
            ++routingToken;
        }
        try {
            if (sdkInt() >= Build.VERSION_CODES.S) {
                if (takeOneSetCommunicationDevice) {
                    takeOneSetCommunicationDevice = false;
                    am.clearCommunicationDevice();
                }
            } else {
                boolean externalCall = (am.getMode() == AudioManager.MODE_IN_CALL)
                        || (am.getMode() == AudioManager.MODE_RINGTONE)
                        || (am.getMode() == AudioManager.MODE_IN_COMMUNICATION
                                && !takeOneOwnedCommunicationMode);
                boolean hadOwnedSco = takeOneStartedBluetoothSco;
                takeOneStartedBluetoothSco = false;
                //noinspection deprecation
                if (!externalCall && (hadOwnedSco || am.isBluetoothScoOn())) {
                    //noinspection deprecation
                    am.setBluetoothScoOn(false);
                    //noinspection deprecation
                    am.stopBluetoothSco();
                }
            }
        } catch (Throwable ignored) {}

        boolean ownedMode = takeOneOwnedCommunicationMode;
        int restoreMode = priorAudioMode;
        takeOneOwnedCommunicationMode = false;
        priorAudioMode = AudioManager.MODE_NORMAL;
        if (ownedMode) {
            try {
                if (am.getMode() == AudioManager.MODE_IN_COMMUNICATION) {
                    am.setMode(restoreMode);
                }
            } catch (Throwable ignored) {}
        }
    }
}
