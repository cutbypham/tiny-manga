package com.cutbypham.tinymanga

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log

/**
 * Periodic 24-hour background `.tachibk` auto-backup job (zero extra dependencies).
 */
class AutoBackupJobService : JobService() {

    companion object {
        const val JOB_ID = 2402

        fun schedule(context: Context) {
            if (!BackupManager.isAutoBackupEnabled(context)) {
                cancel(context)
                return
            }
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return

            val job = JobInfo.Builder(
                JOB_ID,
                ComponentName(context, AutoBackupJobService::class.java)
            )
                .setPeriodic(BackupManager.AUTO_BACKUP_INTERVAL_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                .setPersisted(false)
                .build()
            runCatching { scheduler.schedule(job) }
                .onFailure { Log.w("TinyMangaBackup", "Failed to schedule auto-backup job", it) }
        }

        fun cancel(context: Context) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            scheduler.cancel(JOB_ID)
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        Thread {
            try {
                BackupManager.runAutoBackupBlocking(applicationContext, force = false)
            } finally {
                jobFinished(params, false)
            }
        }.apply {
            isDaemon = true
            name = "tiny-manga-auto-backup-job"
            start()
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
