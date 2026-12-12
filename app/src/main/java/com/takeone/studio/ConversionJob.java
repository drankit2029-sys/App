package com.takeone.studio;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.Map;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;

/**
 * One background conversion: a finalized raw take plus the format it must
 * become. Persisted as a JSON sidecar next to the raw file so a killed
 * process can resume on the next launch instead of losing the take.
 *
 * <p>States: {@code QUEUED} (waiting for the worker), {@code RUNNING},
 * {@code DONE}, {@code FAILED}, {@code CANCELLED}. Only QUEUED/RUNNING
 * sidecars are resurrected by {@link ConversionJobs#sweep}.
 */
public final class ConversionJob {

    public static final String QUEUED = "QUEUED";
    public static final String RUNNING = "RUNNING";
    public static final String DONE = "DONE";
    public static final String FAILED = "FAILED";
    public static final String CANCELLED = "CANCELLED";

    public final String jobId;
    /**
     * Library title. Not final: renaming a take while it converts updates
     * this so the finished file lands under the name the user chose. Read
     * from the worker thread, hence volatile.
     */
    public volatile String title;
    public final String rawPath;
    public final String partPath;
    public final String presetId;
    public final String formatId;
    public final int channels;
    public final int sampleRate;
    public final int bitrate;
    public final long durationMs;
    public final long framesTotal;

    public volatile String state;
    public volatile int progress;
    public volatile long framesDone;
    public volatile long updatedAt;
    public volatile boolean cancelled;
    /** Transient UI status while capture is active; never persisted. */
    public volatile boolean paused;
    public volatile String error;
    /**
     * Unique immutable recording ID assigned when the recording is saved (or
     * inherited from the original recording when replacing). Links both the
     * converted library-visible take and its persistent 32-bit float master
     * {@code takes/.float32/rec_<recordingId>.f32.wav}.
     */
    public volatile long recordingId = -1;
    /**
     * Edit-replace lineage (BUG-02): when an edit punch-in is saved to the
     * background worker, the user's replace-vs-new choice travels with the
     * job so completion replaces the original take instead of duplicating.
     * {@code -1} = plain save (no lineage).
     */
    public volatile long replaceTakeId = -1;
    /** Original title to restore when replacing (null = keep job title). */
    public volatile String replaceTitle = null;
    /** Consecutive crash-runs seen at sweep time; 3 strikes stop the loop. */
    public volatile int attempts = 0;
    /**
     * True when the job yielded cleanly to a system foreground-service timeout
     * or WorkManager stop so the next sweep resumes it without burning a
     * native-crash attempt strike.
     */
    public volatile boolean pausedForBudget = false;
    /** Path of the final file produced by a completed-but-not-yet-marked rename. */
    public volatile String adoptedPath = null;
    /**
     * True when this conversion job was superseded by an Edit -> Replace save,
     * so the worker aborts it silently and deletes its raw file.
     */
    public volatile boolean superseded;
    /**
     * True when an enabled FX rack still needs to be baked into {@code rawPath}
     * inside {@link ConversionService} before format encoding begins.
     */
    public volatile boolean needsFxBake = false;
    /**
     * Per-job JSON snapshot of {@link DspChain.Config} captured when enqueuing
     * a deferred FX bake so subsequent FX rack changes never alter this job.
     */
    public volatile String fxConfigJson = null;
    /**
     * Cached byte length of {@code rawPath} populated off the main thread so
     * UI code can display file size without blocking on filesystem I/O.
     */
    public volatile long rawBytes = 0L;

    public ConversionJob(String jobId, String title, String rawPath,
                         String partPath, String presetId, String formatId,
                         int channels, int bitrate, long durationMs,
                         long framesTotal) {
        this(jobId, title, rawPath, partPath, presetId, formatId,
                channels, RecordingEngine.DEFAULT_SAMPLE_RATE, bitrate,
                durationMs, framesTotal);
    }

    public ConversionJob(String jobId, String title, String rawPath,
                         String partPath, String presetId, String formatId,
                         int channels, int sampleRate, int bitrate,
                         long durationMs, long framesTotal) {
        this.jobId = jobId;
        this.title = title;
        this.rawPath = rawPath;
        this.partPath = partPath;
        this.presetId = presetId;
        this.formatId = formatId;
        this.channels = channels;
        this.sampleRate = sampleRate > 0 ? sampleRate : RecordingEngine.DEFAULT_SAMPLE_RATE;
        this.bitrate = bitrate;
        this.durationMs = durationMs;
        this.framesTotal = framesTotal;
        this.state = QUEUED;
        this.progress = 0;
        this.framesDone = 0;
        this.updatedAt = System.currentTimeMillis();
    }

    /** Sidecar path for a raw file. */
    public static File sidecarFor(File raw) {
        return new File(raw.getAbsolutePath() + ".conv.json");
    }

    /** Partial-output path for a raw file. */
    public static File partFor(File raw) {
        return new File(raw.getAbsolutePath() + ".part");
    }

    public File sidecar() {
        return new File(rawPath + ".conv.json");
    }

    public File tempSidecar() {
        return new File(rawPath + ".conv.json.tmp");
    }

    /**
     * Atomically persists the conversion sidecar: writes to `.conv.json.tmp`,
     * flushes + fsyncs the descriptor, then renames over `.conv.json` so a
     * process kill mid-write can never truncate or corrupt the live sidecar.
     */
    public synchronized boolean write() {
        try {
            JSONObject o = new JSONObject();
            o.put("v", 1);
            o.put("jobId", jobId);
            o.put("title", title);
            o.put("rawPath", rawPath);
            o.put("partPath", partPath);
            o.put("presetId", presetId);
            o.put("formatId", formatId);
            o.put("channels", channels);
            o.put("sampleRate", sampleRate);
            o.put("bitrate", bitrate);
            o.put("durationMs", durationMs);
            o.put("framesTotal", framesTotal);
            o.put("state", state);
            o.put("progress", progress);
            o.put("framesDone", framesDone);
            o.put("updatedAt", updatedAt);
            o.put("attempts", attempts);
            if (pausedForBudget) o.put("pausedForBudget", true);
            if (adoptedPath != null) o.put("adoptedPath", adoptedPath);
            o.put("error", error != null ? error : "");
            o.put("recordingId", recordingId);
            o.put("replaceTakeId", replaceTakeId);
            o.put("replaceTitle", replaceTitle != null ? replaceTitle : "");
            if (needsFxBake) o.put("needsFxBake", true);
            if (fxConfigJson != null && !fxConfigJson.isEmpty()) {
                o.put("fxConfigJson", fxConfigJson);
            }
            if (rawBytes > 0L) o.put("rawBytes", rawBytes);

            byte[] payload = o.toString().getBytes("UTF-8");
            File target = sidecar();
            File tmp = tempSidecar();
            File parent = target.getParentFile();
            if (parent != null && !parent.exists()) {
                // noinspection ResultOfMethodCallIgnored
                parent.mkdirs();
            }
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(payload);
                out.flush();
                try {
                    out.getFD().sync();
                } catch (Exception ignored) {}
            }
            if (!tmp.renameTo(target)) {
                // Fallback for filesystems where renameTo over an existing
                // destination fails: write directly only after tmp is safely
                // on disk so read() can recover from tmp if interrupted.
                try (FileOutputStream direct = new FileOutputStream(target)) {
                    direct.write(payload);
                    direct.flush();
                    try {
                        direct.getFD().sync();
                    } catch (Exception ignored) {}
                }
                // noinspection ResultOfMethodCallIgnored
                tmp.delete();
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    public static ConversionJob read(File sidecar) {
        ConversionJob primary = readSingleFile(sidecar);
        if (primary != null) return primary;
        if (sidecar != null) {
            File tmp = new File(sidecar.getAbsolutePath() + ".tmp");
            if (tmp.exists()) {
                ConversionJob recovered = readSingleFile(tmp);
                if (recovered != null) {
                    // Promote the valid tmp file into place.
                    // noinspection ResultOfMethodCallIgnored
                    tmp.renameTo(sidecar);
                    return recovered;
                }
            }
        }
        return null;
    }

    private static ConversionJob readSingleFile(File file) {
        if (file == null || !file.exists()) return null;
        try {
            byte[] buf = new byte[(int) Math.min(file.length(), 524288)];
            int n = 0;
            try (FileInputStream in = new FileInputStream(file)) {
                int read;
                while (n < buf.length && (read = in.read(buf, n, buf.length - n)) > 0) {
                    n += read;
                }
            }
            if (n <= 0) return null;
            JSONObject o = new JSONObject(new String(buf, 0, n, "UTF-8"));
            ConversionJob j = new ConversionJob(
                    o.optString("jobId", ""),
                    o.optString("title", ""),
                    o.optString("rawPath", ""),
                    o.optString("partPath", ""),
                    o.optString("presetId", "memo"),
                    o.optString("formatId", "auto"),
                    o.optInt("channels", 2),
                    o.optInt("sampleRate", RecordingEngine.DEFAULT_SAMPLE_RATE),
                    o.optInt("bitrate", 128000),
                    o.optLong("durationMs", 0),
                    o.optLong("framesTotal", 0));
            if (j.jobId.isEmpty() || j.rawPath.isEmpty()) return null;
            j.state = o.optString("state", QUEUED);
            j.progress = o.optInt("progress", 0);
            j.framesDone = o.optLong("framesDone", 0);
            j.updatedAt = o.optLong("updatedAt", 0);
            String err = o.optString("error", "");
            j.error = err.isEmpty() ? null : err;
            j.recordingId = o.optLong("recordingId", -1);
            j.replaceTakeId = o.optLong("replaceTakeId", -1);
            String rt = o.optString("replaceTitle", "");
            j.replaceTitle = rt.isEmpty() ? null : rt;
            j.attempts = o.optInt("attempts", 0);
            j.pausedForBudget = o.optBoolean("pausedForBudget", false);
            String ap = o.optString("adoptedPath", "");
            j.adoptedPath = ap.isEmpty() ? null : ap;
            j.needsFxBake = o.optBoolean("needsFxBake", false);
            String fxJson = o.optString("fxConfigJson", "");
            j.fxConfigJson = fxJson.isEmpty() ? null : fxJson;
            j.rawBytes = o.optLong("rawBytes", 0L);
            return j;
        } catch (Exception e) {
            return null;
        }
    }

    public synchronized void deleteSidecar() {
        try {
            // noinspection ResultOfMethodCallIgnored
            sidecar().delete();
        } catch (Exception ignored) {}
        try {
            // noinspection ResultOfMethodCallIgnored
            tempSidecar().delete();
        } catch (Exception ignored) {}
    }

    /**
     * Serializes a {@link DspChain.Config} snapshot to JSON for per-job
     * persistence inside {@code .conv.json}. Returns {@code null} on failure.
     */
    public static String serializeFxConfig(DspChain.Config cfg) {
        if (cfg == null) return null;
        try {
            JSONObject root = new JSONObject();
            root.put("mode", cfg.mode);
            root.put("hpfEnabled", cfg.hpfEnabled);
            root.put("hpfCutoffHz", cfg.hpfCutoffHz);
            root.put("noisePct", cfg.noisePct);
            root.put("deEssPct", cfg.deEssPct);
            root.put("compPct", cfg.compPct);
            root.put("customHpf", cfg.customHpf);
            root.put("customNoisePct", cfg.customNoisePct);
            root.put("customDeEssPct", cfg.customDeEssPct);
            root.put("customCompPct", cfg.customCompPct);
            root.put("activePresetId", cfg.activePresetId != null
                    ? cfg.activePresetId : DspChain.Preset.CLEAR_ALL.id);
            JSONArray arr = new JSONArray();
            for (DspChain.EffectSlot s : cfg.slots) {
                if (s == null || s.type == null) continue;
                JSONObject o = new JSONObject();
                o.put("id", s.type.id);
                o.put("iid", s.instanceId);
                o.put("en", s.enabled);
                o.put("val", s.value);
                o.put("exp", s.expanded);
                o.put("mix", (double) s.wetDry);
                if (!s.extraParams.isEmpty()) {
                    JSONObject p = new JSONObject();
                    for (Map.Entry<String, Integer> e : s.extraParams.entrySet()) {
                        p.put(e.getKey(), e.getValue());
                    }
                    o.put("params", p);
                }
                if (s.noiseProfile != null && s.noiseProfile.length > 0) {
                    o.put("prof", NoiseSuppressionProcessor.profileToJson(s.noiseProfile));
                }
                arr.put(o);
            }
            root.put("slots", arr);
            return root.toString();
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Reconstructs a {@link DspChain.Config} from a JSON string produced by
     * {@link #serializeFxConfig(DspChain.Config)}. Returns {@code null} if
     * absent or invalid.
     */
    public static DspChain.Config deserializeFxConfig(String json) {
        if (json == null || json.isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(json);
            DspChain.Config c = new DspChain.Config();
            c.hpfEnabled = root.optBoolean("hpfEnabled", false);
            c.hpfCutoffHz = Math.max(40, Math.min(160, root.optInt("hpfCutoffHz", 80)));
            c.noisePct = Math.max(0, Math.min(100, root.optInt("noisePct", 0)));
            c.deEssPct = Math.max(0, Math.min(100, root.optInt("deEssPct", 0)));
            c.compPct = Math.max(0, Math.min(100, root.optInt("compPct", 0)));
            c.customHpf = root.optBoolean("customHpf", true);
            c.customNoisePct = Math.max(0, Math.min(100, root.optInt("customNoisePct", 35)));
            c.customDeEssPct = Math.max(0, Math.min(100, root.optInt("customDeEssPct", 30)));
            c.customCompPct = Math.max(0, Math.min(100, root.optInt("customCompPct", 30)));
            c.activePresetId = root.optString("activePresetId", DspChain.Preset.CLEAR_ALL.id);
            JSONArray arr = root.optJSONArray("slots");
            if (arr != null) {
                c.slots.clear();
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.getJSONObject(i);
                    DspChain.EffectType t = DspChain.EffectType.byId(o.optString("id", "noise"));
                    boolean en = o.optBoolean("en", true);
                    int val = o.optInt("val", t.defaultVal);
                    boolean exp = o.optBoolean("exp", false);
                    long iid = o.optLong("iid", 0L);
                    DspChain.EffectSlot slot = iid > 0
                            ? new DspChain.EffectSlot(t, en, val, exp, iid)
                            : new DspChain.EffectSlot(t, en, val, exp);
                    slot.wetDry = Math.max(0f, Math.min(1f, (float) o.optDouble("mix", 1.0)));
                    JSONObject pj = o.optJSONObject("params");
                    if (pj != null) {
                        java.util.Iterator<String> keys = pj.keys();
                        while (keys.hasNext()) {
                            String k = keys.next();
                            slot.extraParams.put(k, pj.optInt(k));
                        }
                    }
                    slot.noiseProfile = NoiseSuppressionProcessor.profileFromJson(
                            o.optJSONArray("prof"));
                    c.slots.add(slot);
                }
                c.syncLegacyFieldsFromSlots();
            }
            int savedMode = root.optInt("mode", -1);
            if (savedMode >= DspChain.Config.MODE_OFF
                    && savedMode <= DspChain.Config.MODE_CUSTOM) {
                c.mode = savedMode;
                if (!c.isActive()) c.mode = DspChain.Config.MODE_OFF;
            }
            return c;
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Stable negative row id for library cards (Room ids are positive). */
    public long takeId() {
        long h = jobId.hashCode();
        long id = -(h + (long) Integer.MAX_VALUE + 2L);
        return id == 0 ? Long.MIN_VALUE : id;
    }
}
