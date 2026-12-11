package com.takeone.studio;

import android.content.Context;

import androidx.annotation.NonNull;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import java.util.List;

/**
 * Recovery pass for conversions whose service was killed in the background.
 * Sweeps sidecars and executes stalled jobs directly on WorkManager's
 * background thread without starting a foreground service, then re-arms
 * itself if any job remains pending.
 */
public class ConversionWatchdogWorker extends Worker {

    public ConversionWatchdogWorker(@NonNull Context context,
                                    @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        Context ctx = getApplicationContext();
        List<ConversionJob> pending;
        try {
            pending = ConversionJobs.sweep(ctx);
        } catch (Throwable t) {
            CrashLog.breadcrumb(ctx, "conv watchdog sweep failed: " + t);
            return Result.retry();
        }
        if (pending.isEmpty()) {
            ConversionWatchdog.cancel(ctx);
            return Result.success();
        }
        // The live service is already doing the work; check back later.
        if (ConversionService.isRunning()) {
            ConversionWatchdog.retry(ctx);
            return Result.success();
        }
        boolean drained = ConversionService.runPendingJobsInBackground(
                ctx, this::isStopped);
        if (isStopped() && !ConversionService.isRunning()) {
            ConversionJobs.markRunningPausedForBudget();
        }
        boolean stillPending = !drained || isStopped();
        if (!stillPending) {
            try {
                stillPending = !ConversionJobs.sweep(ctx).isEmpty();
            } catch (Throwable ignored) {
                stillPending = true;
            }
        }
        if (stillPending) {
            // Re-arm if the worker was stopped mid-pass or new/paused jobs
            // remain pending. Return success so WorkManager's own backoff
            // does not race this explicit schedule.
            ConversionWatchdog.retry(ctx);
        } else {
            ConversionWatchdog.cancel(ctx);
        }
        return Result.success();
    }

    @Override
    public void onStopped() {
        super.onStopped();
        if (!ConversionService.isRunning()) {
            ConversionJobs.markRunningPausedForBudget();
        }
    }
}
