package com.takeone.studio;

import android.content.Context;
import android.text.format.DateUtils;

import java.text.DateFormat;
import java.util.Date;
import java.util.Locale;

/** A single recorded take. filePath is null for built-in demo takes. */
public class Take {
    public final long id;
    public String title;
    public long durationMs;
    public long timestamp;
    public String dateLabel;
    public String sizeLabel;
    public String format;
    public boolean favorite;
    public String filePath;
    /** Where the take came from: recorded | imported | edited | demo | recovered. */
    public String origin;
    /** Last playback position, so long takes resume where they stopped. */
    public long lastPositionMs;
    /** Phase-2 marker payload (JSON), reserved so the schema never migrates. */
    public String markersJson;
    /**
     * Transient background-conversion state. Never persisted: converting
     * takes live only in the library list while their job runs.
     */
    public boolean converting;
    /** 0..100 conversion progress for {@link #converting} takes. */
    public int convProgress;
    /** Target container label (e.g. "M4A") for converting takes. */
    public String convFormat = "";
    /** Conversion job id for converting takes. */
    public String convJobId = "";
    /** Raw 32-bit float source kept until conversion finishes. */
    public String convRawPath = "";

    public Take(long id, String title, long durationMs, long timestamp,
                String sizeLabel, String format, boolean favorite, String filePath) {
        this.id = id;
        this.title = title;
        this.durationMs = durationMs;
        this.timestamp = timestamp;
        this.dateLabel = formatDate(timestamp);
        this.sizeLabel = sizeLabel;
        this.format = format;
        this.favorite = favorite;
        this.filePath = filePath;
        this.origin = "recorded";
        this.lastPositionMs = 0;
        this.markersJson = null;
    }

    public boolean hasFile() {
        return filePath != null && new java.io.File(filePath).exists();
    }

    public static String formatDuration(long ms) {
        long totalSec = ms / 1000;
        long m = totalSec / 60;
        long s = totalSec % 60;
        return String.format(Locale.getDefault(), "%02d:%02d", m, s);
    }

    public static String formatDate(long timestamp) {
        try {
            return DateFormat.getDateTimeInstance(
                    DateFormat.MEDIUM, DateFormat.SHORT, Locale.getDefault())
                    .format(new Date(timestamp));
        } catch (Exception e) {
            return "";
        }
    }

    public static String formatDate(Context ctx, long timestamp) {
        if (ctx == null) {
            return formatDate(timestamp);
        }
        try {
            return DateUtils.formatDateTime(ctx, timestamp,
                    DateUtils.FORMAT_SHOW_DATE
                            | DateUtils.FORMAT_ABBREV_MONTH
                            | DateUtils.FORMAT_SHOW_TIME);
        } catch (Exception e) {
            return formatDate(timestamp);
        }
    }
}
