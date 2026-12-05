package app.qthrone.mobile.update

import android.content.Context
import androidx.work.Constraints
import androidx.work.Data
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequest
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkerParameters
import androidx.work.multiprocess.RemoteCoroutineWorker
import androidx.work.multiprocess.RemoteListenableWorker
import androidx.work.multiprocess.RemoteWorkManager
import androidx.work.multiprocess.RemoteWorkerService
import com.google.common.util.concurrent.ListenableFuture
import app.qthrone.mobile.BuildConfig
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.ktx.Logs
import app.qthrone.mobile.ktx.app
import app.qthrone.mobile.ktx.runOnDefaultDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** The Android-only daily update check (updateCheckAuto): a notification when a newer release exists. */
object UpdateScheduler {

    private const val WORK_NAME = "UpdateCheck"
    private const val CHECK_NOW_NAME = "UpdateCheckNow"
    private const val CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

    /**
     * (Re)schedules or cancels the daily check; [keepExisting] (app start) leaves a scheduled check alone. [enabled]
     * overrides updateCheckAuto from a change listener, which runs before the new value is stored.
     */
    fun schedule(keepExisting: Boolean = false, enabled: Boolean? = null) {
        runOnDefaultDispatcher {
            val workManager = RemoteWorkManager.getInstance(app)
            try {
                if (!BuildConfig.IN_APP_UPDATER || !(enabled ?: DataStore.updateCheckAuto)) {
                    workManager.cancelUniqueWork(WORK_NAME).await()
                    return@runOnDefaultDispatcher
                }
                val request = PeriodicWorkRequest.Builder(CheckTask::class.java, 1, TimeUnit.DAYS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInputData(workerData())
                    .build()
                val policy = if (keepExisting) ExistingPeriodicWorkPolicy.KEEP else ExistingPeriodicWorkPolicy.UPDATE
                workManager.enqueueUniquePeriodicWork(WORK_NAME, policy, request).await()
            } catch (e: Throwable) {
                Logs.w("UpdateScheduler: scheduling failed", e)
            }
        }
    }

    /** First check promptly after an app launch; the shared timestamp limits this to once per six hours. */
    fun checkNow() {
        if (!BuildConfig.IN_APP_UPDATER || !DataStore.updateCheckAuto) return
        runOnDefaultDispatcher {
            try {
                val request = OneTimeWorkRequest.Builder(CheckTask::class.java)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .setInputData(workerData())
                    .build()
                RemoteWorkManager.getInstance(app).enqueueUniqueWork(CHECK_NOW_NAME, ExistingWorkPolicy.KEEP, request).await()
            } catch (e: Throwable) {
                Logs.w("UpdateScheduler: immediate check scheduling failed", e)
            }
        }
    }

    private fun workerData() = Data.Builder()
        // Runs in the :bg process like the other workers.
        .putString(RemoteListenableWorker.ARGUMENT_PACKAGE_NAME, app.packageName)
        .putString(RemoteListenableWorker.ARGUMENT_CLASS_NAME, RemoteWorkerService::class.java.name)
        .build()

    private suspend fun <T> ListenableFuture<T>.await(): T = suspendCancellableCoroutine { cont ->
        addListener({
            try {
                cont.resume(get())
            } catch (e: Throwable) {
                cont.resumeWithException(e)
            }
        }, { it.run() })
    }

    class CheckTask(appContext: Context, params: WorkerParameters) : RemoteCoroutineWorker(appContext, params) {
        override suspend fun doRemoteWork(): Result {
            if (!BuildConfig.IN_APP_UPDATER || !DataStore.updateCheckAuto) return Result.success()
            val now = System.currentTimeMillis()
            if (DataStore.updateLastAutoCheckAt > 0 && now - DataStore.updateLastAutoCheckAt < CHECK_INTERVAL_MS) {
                return Result.success()
            }
            DataStore.updateLastAutoCheckAt = now
            val result = withContext(Dispatchers.IO) { UpdateChecker.check(applicationContext) }
            when (result) {
                is UpdateChecker.Result.Available -> {
                    val offer = result.offer
                    if (offer.versionCode == 0L || offer.versionCode != DataStore.updateSkippedVersionCode) {
                        UpdateAvailability.remember(offer)
                        UpdateNotifications.available(applicationContext, offer)
                    } else {
                        UpdateAvailability.clear()
                        UpdateNotifications.cancelAvailable(applicationContext)
                    }
                }
                UpdateChecker.Result.UpToDate -> {
                    UpdateAvailability.clear()
                    UpdateNotifications.cancelAvailable(applicationContext)
                }
                is UpdateChecker.Result.Failed -> Unit
            }
            return Result.success()
        }
    }
}
