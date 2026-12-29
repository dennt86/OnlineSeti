package app.qthrone.mobile.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

// Both screens sample on the main thread, including when returning from the background.
internal object MobileProbeNetwork {
    private val epoch = ProbeNetworkEpoch()
    fun sample(context: Context): Long {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        val kind = when {
            caps == null -> -1
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 1
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 2
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
            else -> 0
        }
        return epoch.observe(kind, System.currentTimeMillis())
    }
}
