package com.hamza.kemet.throttle;

import android.app.job.JobParameters;
import android.app.job.JobService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Layer 2 Auto-Wake Backup: JobScheduler service triggered whenever any network becomes available.
 */
public final class NetworkWakeJobService extends JobService {
    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor();

    @Override
    public boolean onStartJob(final JobParameters params) {
        final int jobId = params != null ? params.getJobId() : -1;
        EXEC.execute(() -> {
            try {
                RuleStore store = RuleStore.get(this);
                DiagLog.log(this, "WAKE_JOB", "Started jobId=" + jobId
                        + " sleeping=" + store.sleepingForNoNet
                        + " wanted=" + store.userWantedVpn
                        + " running=" + DataThrottleVpnService.isRunning
                        + " nets=" + NetworkStateHelper.describeNetworks(this));

                if (store.userWantedVpn && DataThrottleVpnService.isRunning) {
                    // Watchdog heartbeat: protection is alive, queue the next check.
                    WakeArmer.armWatchdog(this);
                } else if (store.userWantedVpn && !DataThrottleVpnService.isRunning) {
                    if (NetworkStateHelper.hasRealInternet(this)
                            || DataThrottleVpnService.liveTunTestMode) {
                        WakeArmer.attemptWakeFromBackground(this, "L2_Job#" + jobId, true);
                    }
                }
            } catch (Exception t) {
                DiagLog.log(this, "WAKE_JOB_ERR", t.getClass().getSimpleName() + ": " + t.getMessage());
            } finally {
                try { jobFinished(params, false); } catch (Exception ignored) {}
            }
        });
        return true;
    }

    @Override
    public boolean onStopJob(JobParameters params) {
        return false;
    }
}
