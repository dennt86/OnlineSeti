package app.qthrone.mobile.bg.proto

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

internal suspend fun warmUpWithReserves(warmUp: suspend () -> Unit, startOthers: suspend () -> Unit) {
    coroutineScope {
        launch { warmUp() }
        startOthers()
    }
}
