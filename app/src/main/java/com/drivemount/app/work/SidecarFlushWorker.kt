package com.drivemount.app.work

import android.content.Context
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.drivemount.app.DriveMountApp
import java.util.concurrent.TimeUnit

/**
 * বাকি প্রিভিউ/seek-sheet/মেটা আপলোডের "গ্যারান্টি" কর্মী: নেট থাকলেই চলে (অ্যাপ বন্ধ, ফোন রিস্টার্ট, force stop-এর পরও),
 * কিছু বাকি থাকলে নিজে আবার সময় নিয়ে চেষ্টা করে। ফাইল ডিস্কে আছে বলে কিছু হারায় না।
 */
class SidecarFlushWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val sc = (applicationContext as DriveMountApp).sidecar
        runCatching { sc.retryFailed() }
        runCatching { sc.flushPending() }
        val left = runCatching { sc.backlog().total }.getOrDefault(1)
        return if (left > 0) Result.retry() else Result.success()
    }

    companion object {
        private const val NAME = "sidecar_flush"
        fun schedule(ctx: Context) {
            val req = OneTimeWorkRequestBuilder<SidecarFlushWorker>()
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .setBackoffCriteria(BackoffPolicy.LINEAR, 60, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(ctx).enqueueUniqueWork(NAME, ExistingWorkPolicy.KEEP, req)
        }
    }
}
