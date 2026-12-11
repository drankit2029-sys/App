package com.takeone.studio;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;

import androidx.core.content.FileProvider;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Last-resort diagnostics. The default uncaught-exception handler writes the
 * stack trace to {@code takeone-crash.txt} before delegating to the system
 * handler, and {@link #breadcrumb} appends lifecycle markers to
 * {@code takeone-breadcrumbs.txt} so a launch loop leaves a trail even when
 * the killer is native code (which no try/catch can observe).
 */
public final class CrashLog {

    private static final String CRASH_FILE = "takeone-crash.txt";
    private static final String CRUMB_FILE = "takeone-breadcrumbs.txt";
    private static final String CRASH_DIR = "crash";
    private static final String REDACTED_FILE = "takeone-crash-redacted.txt";
    private static final long MAX_CRUMB_BYTES = 64 * 1024;
    static final long DEFAULT_MAX_AGE_MS = 7L * 24L * 3600_000L;

    private static final Object CRUMB_LOCK = new Object();
    private static final ExecutorService CLEAR_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "takeone-crash-clear");
        t.setDaemon(true);
        return t;
    });
    private static final ExecutorService CRUMB_EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "takeone-crash-crumb");
        t.setDaemon(true);
        return t;
    });
    private static volatile boolean installed;

    /**
     * Invoked by the system share chooser when the user actually chooses a
     * share target for the crash report, clearing the stored crash log
     * off the main thread.
     */
    public static final class ShareChosenReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (context == null) return;
            final Context appCtx = context.getApplicationContext();
            final PendingResult pendingResult = goAsync();
            CLEAR_EXECUTOR.execute(() -> {
                try {
                    CrashLog.clearCrash(appCtx);
                } catch (Throwable ignored) {
                } finally {
                    if (pendingResult != null) {
                        try {
                            pendingResult.finish();
                        } catch (Throwable ignored) {}
                    }
                }
            });
        }
    }

    private CrashLog() {}

    /** Idempotent. Call first in every process entry point. */
    public static synchronized void install(Context ctx) {
        if (installed) return;
        if (ctx == null) return;
        final Context app;
        try {
            app = ctx.getApplicationContext();
        } catch (Exception e) {
            return;
        }
        if (app == null) return;
        installed = true;
        expireOldCrash(app, DEFAULT_MAX_AGE_MS);
        breadcrumb(app, "process start");
        final Thread.UncaughtExceptionHandler prev =
                Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, err) -> {
            try {
                writeBreadcrumbLine(app, stamp() + " CRASH on " + thread.getName() + ": " + err + "\n");
                File f = new File(app.getFilesDir(), CRASH_FILE);
                FileWriter w = new FileWriter(f, false);
                try {
                    w.write(stamp() + " thread=" + thread.getName() + "\n");
                    StringWriter sw = new StringWriter();
                    PrintWriter pw = new PrintWriter(sw);
                    try {
                        err.printStackTrace(pw);
                    } finally {
                        pw.close();
                    }
                    w.write(sw.toString());
                    w.write("\n--- breadcrumbs ---\n");
                    File crumbs = new File(app.getFilesDir(), CRUMB_FILE);
                    byte[] crumbBytes = null;
                    synchronized (CRUMB_LOCK) {
                        if (crumbs.exists()) {
                            java.io.FileInputStream in =
                                    new java.io.FileInputStream(crumbs);
                            try {
                                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                                byte[] buf = new byte[8192];
                                int n;
                                while ((n = in.read(buf)) != -1) {
                                    baos.write(buf, 0, n);
                                }
                                crumbBytes = baos.toByteArray();
                            } finally {
                                try {
                                    in.close();
                                } catch (Exception ignored) {}
                            }
                        }
                    }
                    if (crumbBytes != null && crumbBytes.length > 0) {
                        w.write(new String(crumbBytes, StandardCharsets.UTF_8));
                    }
                    // Flushed to the OS: process death doesn't lose it
                    // (only power loss would, and nothing can help that).
                    w.flush();
                } finally {
                    try {
                        w.close();
                    } catch (Exception ignored) {}
                }
            } catch (Throwable ignored) {
            } finally {
                if (prev != null) {
                    try {
                        prev.uncaughtException(thread, err);
                    } catch (Throwable ignored) {}
                }
            }
        });
    }

    /**
     * Synchronously append one marker line to disk on the caller's thread
     * (for background threads around native codec boundaries) so a native
     * crash always leaves a durable breadcrumb on disk.
     */
    static void breadcrumbSync(Context ctx, String msg) {
        if (ctx == null || msg == null) return;
        try {
            Context app = ctx.getApplicationContext();
            if (app == null) return;
            writeBreadcrumbLine(app, stamp() + " " + msg + "\n");
        } catch (Throwable ignored) {}
    }

    /** Append one marker line off the main thread in FIFO order. */
    public static void breadcrumb(Context ctx, String mark) {
        if (ctx == null || mark == null) return;
        final Context app;
        try {
            app = ctx.getApplicationContext();
        } catch (Exception e) {
            return;
        }
        if (app == null) return;
        final String line = stamp() + " " + mark + "\n";
        try {
            CRUMB_EXEC.execute(() -> writeBreadcrumbLine(app, line));
        } catch (Exception ignored) {}
    }

    /**
     * Dispatch a breadcrumb append asynchronously onto the daemon breadcrumb
     * executor so formatting and file I/O stay completely off the main thread.
     */
    public static void breadcrumbAsync(Context ctx, String mark) {
        if (ctx == null || mark == null) return;
        final Context app;
        try {
            app = ctx.getApplicationContext();
        } catch (Exception e) {
            return;
        }
        if (app == null) return;
        try {
            CRUMB_EXEC.execute(() -> writeBreadcrumbLine(app, stamp() + " " + mark + "\n"));
        } catch (Exception ignored) {}
    }

    private static void writeBreadcrumbLine(Context app, String line) {
        synchronized (CRUMB_LOCK) {
            try {
                File f = new File(app.getFilesDir(), CRUMB_FILE);
                if (f.exists() && f.length() > MAX_CRUMB_BYTES) {
                    // noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
                FileWriter w = new FileWriter(f, true);
                try {
                    w.write(line);
                    w.flush();
                } finally {
                    try {
                        w.close();
                    } catch (Exception ignored) {}
                }
            } catch (Exception ignored) {}
        }
    }

    /**
     * Deletes crash, redacted crash, and breadcrumb files older than
     * {@code maxAgeMs} (e.g. 7 days) so on-device diagnostics never linger
     * past their documented retention window.
     */
    public static void expireOldCrash(Context ctx, long maxAgeMs) {
        if (ctx == null || maxAgeMs <= 0L) return;
        try {
            File dir = ctx.getApplicationContext().getFilesDir();
            long now = System.currentTimeMillis();
            File[] files = {
                    new File(dir, CRASH_FILE),
                    new File(dir, REDACTED_FILE),
                    new File(new File(dir, CRASH_DIR), REDACTED_FILE)
            };
            for (File f : files) {
                if (f.exists() && now - f.lastModified() > maxAgeMs) {
                    // noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
            pruneOldBreadcrumbs(new File(dir, CRUMB_FILE), now, maxAgeMs);
        } catch (Exception ignored) {}
    }

    /**
     * Prunes individual breadcrumb lines older than {@code now - maxAgeMs} so
     * daily launches never keep stale entries alive past the retention window.
     */
    private static void pruneOldBreadcrumbs(File crumbFile, long now, long maxAgeMs) {
        synchronized (CRUMB_LOCK) {
            pruneOldBreadcrumbsLocked(crumbFile, now, maxAgeMs);
        }
    }

    private static void pruneOldBreadcrumbsLocked(File crumbFile, long now, long maxAgeMs) {
        if (crumbFile == null || !crumbFile.exists()) return;
        if (now - crumbFile.lastModified() > maxAgeMs) {
            // noinspection ResultOfMethodCallIgnored
            crumbFile.delete();
            return;
        }
        long cutoff = now - maxAgeMs;
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(now);
        int curYear = cal.get(Calendar.YEAR);
        SimpleDateFormat withYear = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US);
        withYear.setLenient(false);

        List<String> kept = new ArrayList<>();
        boolean pruned = false;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(new FileInputStream(crumbFile), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) {
                long ts = parseBreadcrumbTimestamp(line, withYear, curYear, now);
                if (ts > 0L && ts >= cutoff) {
                    kept.add(line);
                } else {
                    pruned = true;
                }
            }
        } catch (Exception ignored) {
            return;
        }
        if (!pruned) return;
        if (kept.isEmpty()) {
            // noinspection ResultOfMethodCallIgnored
            crumbFile.delete();
            return;
        }
        try {
            FileWriter w = new FileWriter(crumbFile, false);
            try {
                for (String l : kept) {
                    w.write(l);
                    w.write('\n');
                }
                w.flush();
            } finally {
                try {
                    w.close();
                } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    private static long parseBreadcrumbTimestamp(String line, SimpleDateFormat withYear,
                                                 int curYear, long now) {
        if (line == null || line.length() < 18) return -1L;
        // Format written by stamp(): "MM-dd HH:mm:ss.SSS" (18 chars)
        // Also tolerate optional leading "yyyy-" (23 chars).
        if (line.length() >= 23 && line.charAt(4) == '-' && line.charAt(7) == '-') {
            try {
                Date d = withYear.parse(line.substring(0, 23));
                return d != null ? d.getTime() : -1L;
            } catch (Exception ignored) {}
        }
        String prefix = line.substring(0, 18);
        try {
            Date d = withYear.parse(curYear + "-" + prefix);
            if (d != null) {
                long t = d.getTime();
                // Handle New Year rollover (e.g. Dec entry read in Jan).
                if (t > now + 24L * 3600_000L) {
                    Date prev = withYear.parse((curYear - 1) + "-" + prefix);
                    return prev != null ? prev.getTime() : -1L;
                }
                return t;
            }
        } catch (Exception ignored) {
            // e.g. Feb 29 from previous leap year
            try {
                Date prev = withYear.parse((curYear - 1) + "-" + prefix);
                return prev != null ? prev.getTime() : -1L;
            } catch (Exception ignored2) {}
        }
        return -1L;
    }

    /** Crash report from a previous run, or null. */
    public static File recentCrash(Context ctx) {
        try {
            expireOldCrash(ctx, DEFAULT_MAX_AGE_MS);
            File filesDir = ctx.getApplicationContext().getFilesDir();
            long now = System.currentTimeMillis();
            File[] staleRedactedFiles = {
                    new File(new File(filesDir, CRASH_DIR), REDACTED_FILE),
                    new File(filesDir, REDACTED_FILE)
            };
            for (File staleRedacted : staleRedactedFiles) {
                if (staleRedacted.exists()
                        && now - staleRedacted.lastModified() > 3600_000L) {
                    // noinspection ResultOfMethodCallIgnored
                    staleRedacted.delete();
                }
            }
            File f = new File(ctx.getApplicationContext().getFilesDir(), CRASH_FILE);
            return f.exists() && f.length() > 0 ? f : null;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Last convert/finalize stage that started but never reported back.
     * A native encoder death leaves "convert start opus" as the tail with no
     * matching end — the one trace a segfault cannot erase.
     *
     * @return e.g. "convert opus", "finalize", or null when everything closed.
     */
    public static String unterminatedStage(Context ctx) {
        try {
            try {
                CRUMB_EXEC.submit(() -> {}).get(2000L, java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {}
            String tail;
            synchronized (CRUMB_LOCK) {
                File f = new File(ctx.getApplicationContext().getFilesDir(), CRUMB_FILE);
                if (!f.exists()) return null;
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                try {
                    long len = f.length();
                    long skip = Math.max(0, len - 8192);
                    while (skip > 0) {
                        long skipped = in.skip(skip);
                        if (skipped <= 0) break;
                        skip -= skipped;
                    }
                    byte[] buf = new byte[(int) Math.min(len, 8192) + 1];
                    int n = in.read(buf);
                    tail = n > 0 ? new String(buf, 0, n, "UTF-8") : "";
                } finally {
                    try {
                        in.close();
                    } catch (Exception ignored) {}
                }
            }
            String pending = null;
            for (String line : tail.split("\n")) {
                int s = line.indexOf("convert start ");
                if (s >= 0) {
                    pending = "convert "
                            + line.substring(s + "convert start ".length()).trim();
                    continue;
                }
                if (line.contains("convert end")) {
                    pending = null;
                    continue;
                }
                if (pending != null && pending.startsWith("convert ")) {
                    // Switch lines carry the bare format id ("auto-switch
                    // flac->m4a") while pending holds the stage ("convert
                    // flac").
                    String fmt = pending.substring("convert ".length());
                    if (!fmt.isEmpty() && line.contains("auto-switch " + fmt)) {
                        pending = null;
                        continue;
                    }
                }
                if (line.contains("finalize start")) {
                    pending = "finalize";
                    continue;
                }
                if (line.contains("finalize end")) {
                    pending = null;
                }
            }
            return pending;
        } catch (Exception e) {
            return null;
        }
    }

    public static void clearCrash(Context ctx) {
        try {
            File dir = ctx.getApplicationContext().getFilesDir();
            // noinspection ResultOfMethodCallIgnored
            new File(dir, CRASH_FILE).delete();
            // Keep REDACTED_FILE intact: MainActivity calls share() right before
            // clearCrash() while the share target still needs to read it.
            // recentCrash() and expireOldCrash() clean up stale redacted copies.
            synchronized (CRUMB_LOCK) {
                // noinspection ResultOfMethodCallIgnored
                new File(dir, CRUMB_FILE).delete();
            }
        } catch (Exception ignored) {}
    }

    /**
     * The share sheet leaks paths embedded in exception messages (take names
     * can live in absolute paths); strip them, keeping classes and lines.
     * Fails closed and returns {@code null} if the redacted copy cannot be
     * written.
     */
    private static File redactForShare(Context ctx, File crash) {
        try {
            byte[] bytes = new byte[(int) Math.min(crash.length(), 256 * 1024)];
            int n = 0;
            try (java.io.FileInputStream in = new java.io.FileInputStream(crash)) {
                int read;
                while (n < bytes.length
                        && (read = in.read(bytes, n, bytes.length - n)) > 0) {
                    n += read;
                }
            }
            String txt = new String(bytes, 0, n, "UTF-8");
            // First redact content:// and file:// URIs before filesystem path
            // regexes so embedded document/media URIs never leak take names.
            String redacted = txt.replaceAll(
                    "content://[^\\r\\n\"'>\\]]+?\\.(?:wav|m4a|flac|opus|ogg|mp3|aac|amr|3gp|3ga|pcm|raw|peaks|part|pending|job|json|undo|redo|txt)\\b",
                    "<redacted-uri>");
            redacted = redacted.replaceAll(
                    "content://[^\\s\\r\\n\"'>\\]]+/(?:document|tree|external_files|storage|sdcard|data|mnt|emulated)/[^\\r\\n\"'>\\]]+?(?=(?::(?:\\d+|\\s))|[\\r\\n\"'>\\]]|$)",
                    "<redacted-uri>");
            redacted = redacted.replaceAll(
                    "content://[^\\s\\r\\n\"'>\\]]+",
                    "<redacted-uri>");
            redacted = redacted.replaceAll(
                    "file:///(?:storage|sdcard|data|mnt|emulated)/[^\\r\\n\"'>\\]]+?(?=(?::(?:\\d+|\\s))|[\\r\\n\"'>\\]]|$)",
                    "<redacted-uri>");
            redacted = redacted.replaceAll(
                    "file://[^\\r\\n\"'>\\]]+?\\.(?:wav|m4a|flac|opus|ogg|mp3|aac|amr|3gp|3ga|pcm|raw|peaks|part|pending|job|json|undo|redo|txt)\\b",
                    "<redacted-uri>");
            redacted = redacted.replaceAll(
                    "file://[^\\s\\r\\n\"'>\\]]+",
                    "<redacted-uri>");
            // Next redact absolute Android storage/data paths that may contain
            // spaces, parentheses, or hyphens in user take filenames.
            java.util.regex.Matcher pm = java.util.regex.Pattern.compile(
                    "(/(?:storage|sdcard|data|mnt|emulated)/[^\\r\\n\"'>]+?)(?=(?::(?:\\d+|\\s))|[\\r\\n\"'>]|$)")
                    .matcher(redacted);
            StringBuffer sb = new StringBuffer(redacted.length());
            while (pm.find()) {
                String match = pm.group(1);
                int openParens = 0;
                int closeParens = 0;
                for (int i = 0; i < match.length(); i++) {
                    char c = match.charAt(i);
                    if (c == '(') openParens++;
                    else if (c == ')') closeParens++;
                }
                int trailing = 0;
                while (closeParens > openParens
                        && trailing < match.length()
                        && match.charAt(match.length() - 1 - trailing) == ')') {
                    trailing++;
                    closeParens--;
                }
                String suffix = trailing > 0
                        ? match.substring(match.length() - trailing)
                        : "";
                pm.appendReplacement(sb,
                        java.util.regex.Matcher.quoteReplacement("<path>" + suffix));
            }
            pm.appendTail(sb);
            redacted = sb.toString();
            redacted = redacted.replaceAll(
                    "(/[^\\s\\[]{1,160}/[^\\s\\]]{1,160})",
                    "<path>");
            File crashDir = new File(ctx.getFilesDir(), CRASH_DIR);
            if (!crashDir.exists()) {
                // noinspection ResultOfMethodCallIgnored
                crashDir.mkdirs();
            }
            File out = new File(crashDir, REDACTED_FILE);
            java.io.FileWriter w = new java.io.FileWriter(out, false);
            try {
                w.write(redacted);
            } finally {
                w.close();
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /** Builds a share chooser {@link Intent} for the redacted crash report, or null on failure. */
    public static Intent buildShareChooserIntent(Context ctx, File crash) {
        try {
            File toSend = redactForShare(ctx, crash);
            if (toSend == null) return null;
            Context appCtx = ctx != null ? ctx.getApplicationContext() : null;
            if (appCtx == null) return null;
            Uri uri = FileProvider.getUriForFile(appCtx,
                    appCtx.getPackageName() + ".fileprovider", toSend);
            String subject = appCtx.getString(R.string.crash_report_subject);
            String shareTitle = appCtx.getString(R.string.crash_report_share_title);
            Intent i = new Intent(Intent.ACTION_SEND);
            i.setType("text/plain");
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.putExtra(Intent.EXTRA_SUBJECT, subject);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            Intent callbackIntent = new Intent(appCtx, ShareChosenReceiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getBroadcast(appCtx, 0, callbackIntent, flags);
            if (pi != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                return Intent.createChooser(i, shareTitle, pi.getIntentSender());
            }
            return Intent.createChooser(i, shareTitle);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** Share intent for the crash report (email, chat, …). Returns true on success. */
    public static boolean share(Context ctx, File crash) {
        try {
            Intent chooser = buildShareChooserIntent(ctx, crash);
            if (chooser == null) return false;
            ctx.startActivity(chooser);
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String stamp() {
        try {
            return new SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
                    .format(new Date());
        } catch (Exception e) {
            return "?";
        }
    }
}
