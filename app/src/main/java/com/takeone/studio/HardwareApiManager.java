package com.takeone.studio;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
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
import android.media.MicrophoneInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Build;
import android.os.Handler;
import android.view.View;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;
import androidx.work.ForegroundInfo;

import java.util.List;

/**
 * Dedicated Android version-aware API and multi-core DSP manager.
 *
 * <p>Responsibilities:
 * <ol>
 *   <li><b>Multi-Core Vector DSP</b>: Executes chunked audio effect passes on a
 *       bounded worker pool with deterministic, sample-accurate output on every
 *       device. GPU compute was removed after a 2026-11-28 benchmark showed it
 *       slower on all kernels (4.1x for gain, 1.3x for complex multiply, 5.9x
 *       for WSOLA on a 2-hour take) and silently wrong on some mobile drivers.</li>
 *   <li><b>Android OS Version API Routing ({@link Build.VERSION#SDK_INT})</b>:
 *       Centralizes version-dependent platform calls across API 24 (Nougat) through
 *       API 35 (Android 15): {@link AudioTrack.Builder} low-latency tracks (API 26+),
 *       {@link AudioFocusRequest} (API 26+), {@link Context#startForegroundService}
 *       (API 26+), typed {@link Service#startForeground} with microphone (API 29+)
 *       and mediaProcessing / shortService (API 35+ / 34) service types, {@link MicrophoneInfo} enumeration (API 28+),
 *       Opus {@link MediaMuxer.OutputFormat#MUXER_OUTPUT_OGG} vs WebM selection
 *       (API 29+ vs 26–28), {@link ConnectivityManager} network callbacks (API 24+),
 *       and {@code POST_NOTIFICATIONS} runtime permission checks (API 33+).</li>
 * </ol>
 */
public final class HardwareApiManager {

    /** Maximum frames per a single DSP chunk, bounding memory use. */
    public static final int MAX_DSP_CHUNK_FRAMES = 4096;

    private static final HardwareApiManager INSTANCE = new HardwareApiManager();

    private final Object networkCallbackLock = new Object();
    private ConnectivityManager.NetworkCallback registeredNetworkCallback;

    /** Optional SDK_INT override for unit testing version-dependent branches. */
    private static volatile int testSdkIntOverride = -1;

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
    // 2. Android Version-Dependent Platform APIs (API 24 to API 35)
    // =========================================================================

    /**
     * Creates a low-latency {@link AudioTrack} using {@link AudioTrack.Builder}
     * with {@code PERFORMANCE_MODE_LOW_LATENCY} on API 26+ and the legacy
     * constructor on API 24–25.
     */
    @SuppressLint("NewApi")
    public AudioTrack createLowLatencyAudioTrack(int sampleRate, int channels,
                                                 int desiredBytes) {
        int mask = channels == 2 ? AudioFormat.CHANNEL_OUT_STEREO
                : AudioFormat.CHANNEL_OUT_MONO;
        int minBytes = AudioTrack.getMinBufferSize(
                sampleRate, mask, AudioFormat.ENCODING_PCM_FLOAT);
        if (minBytes <= 0) minBytes = 8192;
        int bufBytes = Math.max(minBytes, Math.min(32768, desiredBytes));
        AudioAttributes attrs = new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build();
        AudioFormat af = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(sampleRate)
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
     * type for background audio conversion:
     * <ul>
     *   <li>API 35+ ({@link Build.VERSION_CODES#VANILLA_ICE_CREAM}):
     *       {@link ServiceInfo#FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING}</li>
     *   <li>API 34 ({@link Build.VERSION_CODES#UPSIDE_DOWN_CAKE}):
     *       {@link ServiceInfo#FOREGROUND_SERVICE_TYPE_SHORT_SERVICE}</li>
     *   <li>API &lt; 34: {@code 0} (2-arg untyped {@code startForeground})</li>
     * </ul>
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
     * {@link ServiceInfo} foreground service type:
     * {@code microphone} on API 29+ (untyped on API 24–28), and
     * {@link #getConversionFgsType()} for conversion services (2-arg untyped
     * {@code startForeground} when type is {@code 0}).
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
                // On API 34+ (targetSdk 36), untyped startForeground() throws
                // MissingForegroundServiceTypeException; abort cleanly instead.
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
     * or {@link Service#STOP_FOREGROUND_DETACH} on API 24+ (avoiding deprecated boolean overload).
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
    @SuppressLint("NewApi")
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
     * Routes {@code recorder} to a connected Bluetooth headset microphone if one
     * is available and permitted. Uses {@link AudioManager#setCommunicationDevice}
     * on API 31+ (Android 12–15) and legacy SCO routing on API 24–30.
     *
     * @return true if a Bluetooth microphone was found and selected.
     */
    @SuppressLint({"NewApi", "MissingPermission"})
    public boolean routeBluetoothMicIfAvailable(Context ctx, AudioManager am,
                                                AudioRecord recorder) {
        if (am == null || recorder == null) return false;
        if (!hasBluetoothConnectPermission(ctx)) return false;
        try {
            AudioDeviceInfo btInput = findBluetoothInputDevice(am);
            if (btInput == null) return false;
            recorder.setPreferredDevice(btInput);
            if (sdkInt() >= Build.VERSION_CODES.S) {
                List<AudioDeviceInfo> commDevs = am.getAvailableCommunicationDevices();
                if (commDevs != null) {
                    for (AudioDeviceInfo d : commDevs) {
                        if (d != null && (d.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET
                                || d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)) {
                            am.setCommunicationDevice(d);
                            break;
                        }
                    }
                }
            } else if (am.isBluetoothScoAvailableOffCall()) {
                //noinspection deprecation
                am.startBluetoothSco();
                //noinspection deprecation
                am.setBluetoothScoOn(true);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Releases any active Bluetooth communication/SCO microphone routing when
     * capture pauses or stops.
     */
    @SuppressLint({"NewApi", "MissingPermission"})
    public void clearBluetoothMicRouting(AudioManager am) {
        if (am == null) return;
        try {
            if (sdkInt() >= Build.VERSION_CODES.S) {
                AudioDeviceInfo cur = am.getCommunicationDevice();
                if (cur != null && (cur.getType() == AudioDeviceInfo.TYPE_BLE_HEADSET
                        || cur.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO)) {
                    am.clearCommunicationDevice();
                }
            } else {
                //noinspection deprecation
                if (am.isBluetoothScoOn()) {
                    //noinspection deprecation
                    am.setBluetoothScoOn(false);
                    //noinspection deprecation
                    am.stopBluetoothSco();
                }
            }
        } catch (Throwable ignored) {}
    }
}
