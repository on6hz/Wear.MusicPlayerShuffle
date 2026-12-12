package com.on6hz.wearshuffleplayer;

import android.app.job.JobParameters;
import android.app.job.JobService;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Periodic library refresh job that only runs while the watch is on the charger.
 * Cancels immediately if power is disconnected.
 */
public final class MusicScanJobService extends JobService {
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    @Override
    public boolean onStartJob(JobParameters params) {
        cancelled.set(false);
        executor.execute(() -> {
            try {
                TrackLibrary.scanAndSave(getApplicationContext(), cancelled);
            } finally {
                jobFinished(params, false);
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        cancelled.set(true);
        return false;
    }

    @Override
    public void onDestroy() {
        cancelled.set(true);
        executor.shutdownNow();
        super.onDestroy();
    }
}
