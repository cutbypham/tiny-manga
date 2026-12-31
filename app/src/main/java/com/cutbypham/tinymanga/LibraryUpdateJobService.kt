package com.cutbypham.tinymanga

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * Periodic 24-hour background library updater (zero extra dependencies, uses Android JobScheduler).
 */
class LibraryUpdateJobService : JobService() {

    companion object {
        const val JOB_ID = 2401

        fun schedule(context: Context) {
            if (!LibraryUpdater.isAutoUpdateEnabled(context)) {
                cancel(context)
                return
            }
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            val existing = scheduler.getPendingJob(JOB_ID)
            if (existing != null) return

            val job = JobInfo.Builder(
                JOB_ID,
                ComponentName(context, LibraryUpdateJobService::class.java)
            )
                .setPeriodic(LibraryUpdater.AUTO_UPDATE_INTERVAL_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(false)
                .build()
            runCatching { scheduler.schedule(job) }
                .onFailure { Log.w("TinyMangaPerf", "Failed to schedule 24h auto-update", it) }
        }

        fun cancel(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            scheduler.cancel(JOB_ID)
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        if (!LibraryUpdater.isAutoUpdateEnabled(appCtx)) {
            jobFinished(params, false)
            return false
        }
        val elapsed = System.currentTimeMillis() - LibraryUpdater.getLastAutoUpdateMs(appCtx)
        // Allow ~2h flex tolerance so a job that fires slightly early doesn't skip a full 24h cycle.
        if (elapsed < LibraryUpdater.AUTO_UPDATE_INTERVAL_MS - 2L * 60L * 60L * 1000L) {
            jobFinished(params, false)
            return false
        }
        Thread {
            try {
                val summary = LibraryUpdater.updateAllBlocking(appCtx)
                Log.i(
                    "TinyMangaPerf",
                    "AutoUpdate24h done: checked=${summary.checked}, new=${summary.foundNew}, missing=${summary.missingSources}"
                )
            } finally {
                jobFinished(params, false)
            }
        }.apply {
            isDaemon = true
            name = "tiny-manga-auto-update"
            start()
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        LibraryUpdater.cancelUpdate()
        return true // reschedule on preemption
    }
}
