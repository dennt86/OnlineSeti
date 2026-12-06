package app.qthrone.mobile.appwidget

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.database.ProfileOrder
import app.qthrone.mobile.ktx.runOnDefaultDispatcher

/**
 * Previous/next from the status widget, non-exported in :bg: a running service switches in place, a stopped one only
 * moves the selection.
 */
class WidgetActionReceiver : BroadcastReceiver() {

    companion object {
        private fun alarm(c: Context) = android.app.PendingIntent.getBroadcast(c, 504,
            Intent(c, WidgetActionReceiver::class.java).setAction("resumeVPN"),
            android.app.PendingIntent.FLAG_IMMUTABLE)
        fun cancel(c: Context) {
            (c.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager).cancel(alarm(c))
        }
        fun pause(c: Context, minutes: Int) {
            val manager = c.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            manager.setAndAllowWhileIdle(android.app.AlarmManager.ELAPSED_REALTIME_WAKEUP,
                android.os.SystemClock.elapsedRealtime() + minutes * 60000L, alarm(c))
            app.qthrone.mobile.SagerNet.stopService()
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == "resumeVPN") {
            if (DataStore.baseService?.data?.state?.canStop != true)
                runCatching { app.qthrone.mobile.SagerNet.startService() }
                    .onFailure { android.util.Log.w("VPN", "Resume failed", it) }
            return
        }
        val step = when (intent.action) {
            Widgets.ACTION_NEXT -> 1
            Widgets.ACTION_PREVIOUS -> -1
            else -> return
        }
        val service = DataStore.baseService
        if (service != null && service.data.state.canStop) {
            service.switchRelative(step)
            return
        }
        val pending = goAsync()
        val app = context.applicationContext
        runOnDefaultDispatcher {
            try {
                ProfileOrder.neighbour(DataStore.selectedProxy, step)?.let { DataStore.selectedProxy = it.id }
                Widgets.render(app)
            } finally {
                pending.finish()
            }
        }
    }
}
