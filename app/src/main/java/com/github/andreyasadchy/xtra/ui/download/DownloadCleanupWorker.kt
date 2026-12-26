package com.github.andreyasadchy.xtra.ui.download

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.github.andreyasadchy.xtra.XtraApp
import com.github.andreyasadchy.xtra.util.C
import com.github.andreyasadchy.xtra.util.PassiveFeatures
import com.github.andreyasadchy.xtra.util.prefs
import java.util.concurrent.TimeUnit

class DownloadCleanupWorker(
    private val context: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(context, parameters) {

    override suspend fun doWork(): Result {
        cleanupExpiredDownloads(context.applicationContext)
        return Result.success()
    }

    companion object {
        private const val WORK_NAME = "download_cleanup"

        suspend fun cleanupExpiredDownloads(context: Context) {
            val maxDays = context.prefs().getString(C.DOWNLOAD_AUTO_DELETE_DAYS, "0")?.toIntOrNull() ?: 0
            if (maxDays <= 0) return
            val repo = (context.applicationContext as XtraApp).xtraModule.offlineVideosRepository
            val now = System.currentTimeMillis()
            repo.getDownloadedList().forEach { video ->
                if (PassiveFeatures.isDownloadExpired(video.downloadDate, maxDays, now)) {
                    PassiveFeatures.deleteOfflineVideo(context.applicationContext, repo, video, keepFiles = false)
                }
            }
        }

        fun schedule(context: Context, daysOverride: Int? = null) {
            val maxDays = daysOverride ?: (context.prefs().getString(C.DOWNLOAD_AUTO_DELETE_DAYS, "0")?.toIntOrNull() ?: 0)
            val workManager = WorkManager.getInstance(context.applicationContext)
            if (maxDays > 0) {
                workManager.enqueueUniquePeriodicWork(
                    WORK_NAME,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    PeriodicWorkRequestBuilder<DownloadCleanupWorker>(24, TimeUnit.HOURS).build()
                )
            } else {
                workManager.cancelUniqueWork(WORK_NAME)
            }
        }
    }
}
