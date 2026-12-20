package app.qthrone.mobile

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build

/** External installers cannot set the in-app updater's resume flag. */
internal object UpdateInterruption {
    fun interrupted(context: Context, pid: Int): Boolean {
        if (Build.VERSION.SDK_INT < 30 || pid == android.os.Process.myPid()) return false
        return runCatching {
            val pkg = context.packageName
            val update = context.packageManager.getPackageInfo(pkg, 0).lastUpdateTime
            val exit = context.getSystemService(ActivityManager::class.java)
                .getHistoricalProcessExitReasons(pkg, pid, 1).firstOrNull() ?: return false
            exit.processName == "$pkg:bg" && matches(Build.VERSION.SDK_INT, exit.reason, update, exit.timestamp)
        }.getOrDefault(false)
    }

    // Before Android 14 the update reason also covers force stops. Require a
    // matching active service PID and a death contemporaneous with replacement.
    fun matches(sdk: Int, reason: Int, updated: Long, exited: Long): Boolean {
        if (sdk < 30 || updated <= 0 || exited <= 0 || kotlin.math.abs(updated - exited) > 5000) return false
        return if (sdk >= 34) reason == ApplicationExitInfo.REASON_PACKAGE_UPDATED
        else reason == ApplicationExitInfo.REASON_USER_REQUESTED
    }
}
