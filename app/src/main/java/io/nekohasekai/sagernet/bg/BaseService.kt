package app.qthrone.mobile.bg

import app.qthrone.mobile.BuildConfig

import app.qthrone.mobile.appwidget.WidgetActionReceiver
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.*
import android.widget.Toast
import androidx.core.content.ContextCompat
import app.qthrone.mobile.Action
import app.qthrone.mobile.BootReceiver
import app.qthrone.mobile.Key
import app.qthrone.mobile.R
import app.qthrone.mobile.SagerNet
import app.qthrone.mobile.aidl.ISagerNetService
import app.qthrone.mobile.aidl.ISagerNetServiceCallback
import app.qthrone.mobile.appwidget.Widgets
import app.qthrone.mobile.bg.autoselector.AutoSelectorRuntime
import app.qthrone.mobile.bg.autoselector.AutoSelectorProfiles
import app.qthrone.mobile.bg.carrier.CarrierPool
import app.qthrone.mobile.bg.carrier.NativeSessionPolicy
import app.qthrone.mobile.bg.carrier.CarrierPlan
import app.qthrone.mobile.bg.carrier.VkAutoJsPolicy
import app.qthrone.mobile.bg.carrier.VkRelayAccount
import app.qthrone.mobile.bg.proto.DeferredRuleSets
import app.qthrone.mobile.bg.proto.LocalDnsFailedException
import app.qthrone.mobile.bg.proto.ProxyInstance
import app.qthrone.mobile.bg.proto.RuleSetDownloadFailedException
import app.qthrone.mobile.bg.proto.exitsThroughVpn
import app.qthrone.mobile.bg.proto.urlTestCurrent
import app.qthrone.mobile.bg.test.TestEngine
import app.qthrone.mobile.bg.test.UrlTestRunner
import app.qthrone.mobile.bg.test.awaitMrttTraffic
import app.qthrone.mobile.bg.test.confirmMrttHandover
import app.qthrone.mobile.bg.test.measureMrttTraffic
import app.qthrone.mobile.bg.test.mrttCheckUrl
import app.qthrone.mobile.bg.test.mrttProbeCategory
import app.qthrone.mobile.bg.test.awaitMrttRoute
import app.qthrone.mobile.bg.test.MrttReadinessProbe
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.database.ProfileOrder
import app.qthrone.mobile.database.ProfileManager
import app.qthrone.mobile.database.GroupRepo
import app.qthrone.mobile.database.ProxyEntity
import app.qthrone.mobile.database.SagerDatabase
import app.qthrone.mobile.ktx.*
import app.qthrone.mobile.outbound.json.jsonObjectOf
import app.qthrone.mobile.outbound.types.AutoSelector
import app.qthrone.mobile.utils.DefaultNetworkListener
import android.net.NetworkCapabilities
import app.qthrone.mobile.utils.NetworkRecoveryPolicy
import app.qthrone.mobile.utils.PlatformNotifications
import app.qthrone.mobile.utils.WifiStateAccess
import app.qthrone.mobile.utils.WdttPlusNetworkPolicy
import app.qthrone.core.mobile.Instance
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import moe.matsuri.nb4a.Protocols
import moe.matsuri.nb4a.utils.Util
import java.net.UnknownHostException

private fun safeLifecycleError(error: Throwable): String {
    val message = error.message.orEmpty()
    return when {
        message.contains("use of closed network connection", ignoreCase = true) -> "already_closed"
        message.contains("connection reset", ignoreCase = true) -> "connection_reset"
        message.contains("timeout", ignoreCase = true) || message.contains("deadline exceeded", ignoreCase = true) -> "timeout"
        message.contains("network is unreachable", ignoreCase = true) -> "network_unreachable"
        message.contains("connection refused", ignoreCase = true) -> "connection_refused"
        message.contains("EOF", ignoreCase = true) -> "eof"
        message.contains("canceled", ignoreCase = true) || message.contains("cancelled", ignoreCase = true) -> "cancelled"
        else -> "other"
    }
}
class BaseService {

    enum class State(
        val canStop: Boolean = false,
        val started: Boolean = false,
        val connected: Boolean = false,
    ) {
        /**
         * Idle state is only used by UI and will never be returned by BaseService.
         */
        Idle, Connecting(true, true, false), Connected(true, true, true), Stopping, Stopped,
    }

    interface ExpectedException

    class Data internal constructor(private val service: Interface) {
        var state = State.Stopped
        var proxy: ProxyInstance? = null
        var notification: ServiceNotification? = null
        var wifiMonitor: WifiStateAccess.Monitor? = null

        // Device-idle callbacks and network resets run off the main thread and in order.
        private val idleLock = Mutex()

        @Volatile
        private var deviceIdleBox: Instance? = null

        /** Device idle must not be mistaken for a dead auto-selector pool. */
        fun isDeviceIdle(box: Instance): Boolean = deviceIdleBox === box

        val receiver = broadcastReceiver { ctx, intent ->
            when (intent.action) {
                Intent.ACTION_SHUTDOWN -> service.persistStats()
                Action.RELOAD -> service.reload()
                Action.CLOSE -> service.stopRunner()
                Action.SWITCH_NEXT -> service.switchRelative(1)
                Action.SWITCH_PREVIOUS -> service.switchRelative(-1)
                Action.SWITCH_PROFILE -> service.switchProfile(intent.getLongExtra(Action.EXTRA_PROFILE_ID, 0L))
                Action.REFRESH_WIFI_STATE -> refreshWifiState(ctx)
                Action.AUTO_SELECTOR_AUTOMATIC -> AutoSelectorRuntime.releasePin(intent.getLongExtra(Action.EXTRA_PROFILE_ID, 0L))
                PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> applyIdleMode()

                Action.RESET_UPSTREAM_CONNECTIONS -> runOnDefaultDispatcher {
                    proxy?.boxOrNull?.resetNetwork()
                    runOnMainDispatcher {
                        Util.collapseStatusBar(ctx)
                        Toast.makeText(ctx, "Reset upstream connections done", Toast.LENGTH_SHORT)
                            .show()
                    }
                }
            }
        }
        var closeReceiverRegistered = false

        val binder = Binder(this)
        var connectingJob: Job? = null
        var networkChangeJob: Job? = null
        var mrttTestTimer: Job? = null
        var mrttTestReturn: (() -> Boolean)? = null
        var mrttHandoverProfile: Long? = null
        val mrttUplink = kotlinx.coroutines.flow.MutableStateFlow(0L)
        var wdttAutoJsAuthJob: Job? = null

        fun changeState(s: State, msg: String? = null) {
            if (state == s && msg == null) return
            moe.matsuri.nb4a.utils.CoreLog.write("[Info] VPN service: $state -> $s; profile=${proxy?.profile?.id ?: 0}; protocol=${proxy?.profile?.type ?: "none"}")
            if (!msg.isNullOrBlank()) moe.matsuri.nb4a.utils.CoreLog.write("[Error] VPN service: $msg")
            if (s == State.Connected) {
                DataStore.mobileConnectedAt = SystemClock.elapsedRealtime()
                DataStore.connectedProcessId = android.os.Process.myPid().toLong()
            } else if (s == State.Stopping || s == State.Stopped) {
                DataStore.connectedProcessId = 0L
                DataStore.mobileConnectedAt = 0L
                if (s == State.Stopping) DataStore.resumeAfterUpdate = 0L
            }
            if (s == State.Connected || s == State.Stopped) DataStore.waitingForPhysicalNetwork = false
            state = s
            DataStore.serviceState = s
            binder.stateChanged(s, msg)
            Widgets.push(service as Context)
        }

        /** Reads the idle mode when the job runs, so the last of several quick events always wins. */
        private fun applyIdleMode() = runOnDefaultDispatcher {
            idleLock.withLock {
                val box = proxy?.boxOrNull ?: return@withLock
                if (SagerNet.power.isDeviceIdleMode) {
                    deviceIdleBox = box
                } else if (deviceIdleBox === box) {
                    deviceIdleBox = null
                    if (DataStore.configurationStore.getBoolean(Key.WAKE_RESET_CONNECTIONS, true)) {
                        box.resetNetwork()
                    }
                }
            }
        }

        private fun refreshWifiState(ctx: Context) = runOnDefaultDispatcher {
            val box = proxy?.boxOrNull ?: return@runOnDefaultDispatcher
            if (!box.needWIFIState()) return@runOnDefaultDispatcher
            box.updateWIFIState()
            if (WifiStateAccess.status(ctx) == WifiStateAccess.Status.OK) {
                PlatformNotifications.cancelWifiRulesInactive(ctx)
            }
        }
    }

    class Binder(private var data: Data? = null) : ISagerNetService.Stub(), CoroutineScope,
        AutoCloseable {
        private val callbacks = object : RemoteCallbackList<ISagerNetServiceCallback>() {
            override fun onCallbackDied(callback: ISagerNetServiceCallback?, cookie: Any?) {
                super.onCallbackDied(callback, cookie)
            }
        }

        val callbackIdMap = mutableMapOf<ISagerNetServiceCallback, Int>()

        override val coroutineContext = Dispatchers.Main.immediate + Job()

        override fun getState(): Int = (data?.state ?: State.Idle).ordinal
        override fun getProfileName(): String = data?.proxy?.displayProfileName ?: "Idle"

        override fun openConnectAuth(): String {
            val core = CoreRuntime.running ?: return ""
            val request = core.instance.openConnectAuth()
            if (request.isNullOrEmpty()) return ""
            return org.json.JSONObject(request).put("Session", core.authSession).toString()
        }

        override fun replyOpenConnectAuth(session: String, tag: String, challengeId: String, valuesJson: String, cancel: Boolean): String {
            val core = CoreRuntime.running ?: return "OpenConnect session has ended"
            if (core.authSession != session) return "OpenConnect session has changed"
            return try {
                core.instance.replyOpenConnectAuth(tag, challengeId, valuesJson, cancel)
                ""
            } catch (e: Exception) { e.readableMessage }
        }

        override fun registerCallback(cb: ISagerNetServiceCallback, id: Int) {
            if (id == SagerConnection.CONNECTION_ID_RESTART_BG) {
                Runtime.getRuntime().exit(0)
                return
            }
            if (!callbackIdMap.contains(cb)) {
                callbacks.register(cb)
            }
            callbackIdMap[cb] = id
        }

        private val broadcastMutex = Mutex()

        suspend fun broadcast(work: (ISagerNetServiceCallback) -> Unit) {
            broadcastMutex.withLock {
                val count = callbacks.beginBroadcast()
                try {
                    repeat(count) {
                        try {
                            work(callbacks.getBroadcastItem(it))
                        } catch (_: RemoteException) {
                        } catch (_: Exception) {
                        }
                    }
                } finally {
                    callbacks.finishBroadcast()
                }
            }
        }

        override fun unregisterCallback(cb: ISagerNetServiceCallback) {
            callbackIdMap.remove(cb)
            callbacks.unregister(cb)
        }

        override fun resetTraffic(profileIds: LongArray) {
            launch(Dispatchers.Default) {
                data?.proxy?.looper?.resetTraffic(profileIds)
            }
        }

        override fun urlTest(): Int {
            val proxy = data?.proxy?.takeIf { it.isInitialized() } ?: error("core not started")
            try {
                return runBlocking {
                    if (proxy.profile.type == "mrtt") {
                        val network = SagerNet.underlyingNetwork
                        fun verifyCurrent() {
                            check(data?.proxy === proxy && data?.state == State.Connected &&
                                network == SagerNet.underlyingNetwork) { "Network changed" }
                        }
                        val target = DataStore.testUrl
                        return@runBlocking measureMrttTraffic { retry ->
                            verifyCurrent()
                            UrlTestRunner.probeMrtt(proxy.box, mrttCheckUrl(target, retry)).also { verifyCurrent() }
                        }
                    }
                    urlTestCurrent(
                        proxy.box, proxy.core, DataStore.testUrl, DataStore.urlTestTimeoutMs,
                        exitsThroughVpn(proxy.profile),
                    )
                }
            } catch (e: Exception) {
                error(Protocols.genFriendlyMsg(e.readableMessage))
            }
        }

        /**
         * Instance.updateRuleSets (core/internal/rulesets UpdateAll): every remote rule-set of the running instance,
         * at most 5 at a time within 60 s. Arrives on a binder thread, so blocking that long is fine.
         */
        override fun updateRuleSets(): String = try {
            val box = data?.takeIf { it.state.connected }?.proxy?.boxOrNull
            if (box == null) {
                ruleSetUpdateJson(0, "not running")
            } else {
                val update = box.updateRuleSets()
                ruleSetUpdateJson(update.updated, update.error ?: "")
            }
        } catch (e: Throwable) {
            ruleSetUpdateJson(0, e.readableMessage)
        }

        private fun ruleSetUpdateJson(updated: Int, error: String): String =
            jsonObjectOf("updated" to updated, "error" to error).toCompact()

        override fun autoSelectorStatus(withMembers: Boolean): String = AutoSelectorRuntime.statusJson(withMembers)

        override fun autoSelectorRecheck() = AutoSelectorRuntime.recheck()

        override fun autoSelectorSelect(memberProfileId: Long) = AutoSelectorRuntime.select(memberProfileId)

        fun stateChanged(s: State, msg: String?) = launch {
            val profileName = profileName
            broadcast { it.stateChanged(s.ordinal, profileName, msg) }
        }

        override fun close() {
            callbacks.kill()
            cancel()
            data = null
        }
    }

    interface Interface {
        val data: Data
        val tag: String
        fun createNotification(profileName: String): ServiceNotification

        fun onBind(intent: Intent): IBinder? =
            if (intent.action == Action.SERVICE) data.binder else null

        fun reload() {
            if (DataStore.selectedProxy == 0L) {
                stopRunner(false, (this as Context).getString(R.string.profile_empty), "reload_without_profile")
                return
            }
            val s = data.state
            when {
                s == State.Stopped -> startRunner()
                s.canStop -> AutoSelectorRuntime.restart(this) { stopRunner(true, reason = "reload_requested") }
                else -> Logs.w("Illegal state $s when invoking use")
            }
        }

        private fun wdttWifiFallback(profile: ProxyEntity): ProxyEntity? {
            val candidates = buildList {
                addAll(ProfileManager.members(profile.groupId))
                GroupRepo.all().asSequence().filter { it.id != profile.groupId }.forEach { group ->
                    addAll(ProfileManager.members(group.id))
                }
            }.distinctBy { it.id }
            val candidate = WdttPlusNetworkPolicy.wifiFallback(
                profile.id,
                candidates.map { member ->
                    WdttPlusNetworkPolicy.FallbackCandidate(
                        member.id, member.type, usable = !member.outbound.invalid, latencyMs = member.latency,
                    )
                },
            ) ?: return null
            return SagerDatabase.proxyDao.getById(candidate.id)
        }

        /** Runs [id] instead of the current profile, staying in the foreground; the running profile is left alone. */
        fun switchProfile(id: Long) {
            if (id <= 0L) return
            // An explicit user choice supersedes an automatic cellular/Wi-Fi fallback pair.
            DataStore.clearWdttNetworkFallback()
            DataStore.selectedProxy = id
            val s = data.state
            if (s.canStop && data.proxy?.profile?.id == id) return
            runOnDefaultDispatcher {
                data.binder.broadcast { it.cbSelectorUpdate(id) }
            }
            // While stopping, a restart in flight starts whatever is selected once the old core is gone.
            if (s.canStop) AutoSelectorRuntime.restart(this) { stopRunner(true, reason = "profile_switch") } else Widgets.push(this as Context)
        }

        /** The neighbour [step] away in the group of the selected profile, wrapping around. */
        fun switchRelative(step: Int) {
            val current = DataStore.selectedProxy.takeIf { it > 0L } ?: data.proxy?.profile?.id ?: return
            val target = ProfileOrder.neighbour(current, step) ?: return
            switchProfile(target.id)
        }

        suspend fun startProcesses() {
            data.proxy!!.launch()
        }

        fun startRunner() {
            this as Context
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(Intent(this, javaClass))
            else startService(Intent(this, javaClass))
        }

        suspend fun killProcesses(): Throwable? {
            val proxy = data.proxy
            val serviceId = Integer.toHexString(System.identityHashCode(data))
            val proxyId = proxy?.let { Integer.toHexString(System.identityHashCode(it)) } ?: "none"
            var cleanupError: Throwable? = null
            fun recordCleanupFailure(stage: String, error: Throwable) {
                if (cleanupError == null) {
                    cleanupError = error
                } else if (cleanupError !== error) {
                    cleanupError?.addSuppressed(error)
                }
                Logs.w(
                    "ServiceLifecycleTrace serviceId=$serviceId proxyId=$proxyId " +
                    "profileId=${proxy?.profile?.id ?: -1L} stage=$stage failed " +
                        "category=${safeLifecycleError(error)}"
                )
            }
            Logs.i(
                "ServiceLifecycleTrace serviceId=$serviceId proxyId=$proxyId " +
                    "profileId=${proxy?.profile?.id ?: -1L} stage=kill begin"
            )
            try {
                data.wifiMonitor?.stop()
            } catch (error: Throwable) {
                recordCleanupFailure("wifi-monitor-stop", error)
            } finally {
                data.wifiMonitor = null
            }

            try {
                proxy?.close()
                Logs.i(
                    "ServiceLifecycleTrace serviceId=$serviceId proxyId=$proxyId " +
                        "profileId=${proxy?.profile?.id ?: -1L} stage=proxy-close success"
                )
            } catch (error: Throwable) {
                recordCleanupFailure("proxy-close", error)
            }

            try {
                DefaultNetworkListener.stop(this)
            } catch (error: Throwable) {
                recordCleanupFailure("network-listener-stop", error)
            }

            Logs.i(
                "ServiceLifecycleTrace serviceId=$serviceId proxyId=$proxyId " +
                    "profileId=${proxy?.profile?.id ?: -1L} stage=kill done " +
                    "hasCleanupError=${cleanupError != null}"
            )
            return cleanupError
        }

        /**
         * A restart keeps the service, its notification and the receiver: the new core starts in place, so a switch
         * from the notification or a widget never needs another foreground-service start from the background.
         */
        fun stopRunner(restart: Boolean = false, msg: String? = null, reason: String = "unspecified") {
            if (BuildConfig.DEBUG && data.mrttTestReturn != null) {
                data.mrttTestTimer?.cancel()
                data.mrttTestTimer = null
                data.mrttTestReturn = null
                if (!restart || DataStore.selectedProxy != data.proxy?.profile?.id) {
                    (this as Context).filesDir.resolve("mrtt-test-return").delete()
                }
            }
            if (!restart) data.mrttHandoverProfile = null
            DataStore.baseService = null
            DataStore.vpnService = null

            val serviceId = Integer.toHexString(System.identityHashCode(data))
            val proxy = data.proxy
            val proxyId = proxy?.let { Integer.toHexString(System.identityHashCode(it)) } ?: "none"
            val caller = Thread.currentThread().stackTrace.firstOrNull { frame ->
                frame.className != Thread::class.java.name && frame.methodName != "stopRunner"
            }?.let { frame -> "${frame.className}.${frame.methodName}:${frame.lineNumber}" }
                ?: "unknown"
            Logs.i(
                "ServiceStopTrace serviceId=$serviceId proxyId=$proxyId restart=$restart reason=$reason " +
                    "state=${data.state} profileId=${proxy?.profile?.id ?: -1L} " +
                    "hasMessage=${msg != null} caller=$caller"
            )
            if (data.state == State.Stopping) {
                Logs.i(
                    "ServiceStopTrace serviceId=$serviceId proxyId=$proxyId " +
                        "stage=ignored-already-stopping"
                )
                return
            }
            this as Service

            data.changeState(State.Stopping)
            val originalMessage = msg

            runOnMainDispatcher {
                var cleanupError: Throwable? = null
                fun recordCleanupFailure(stage: String, error: Throwable) {
                    if (cleanupError == null) {
                        cleanupError = error
                    } else if (cleanupError !== error) {
                        cleanupError?.addSuppressed(error)
                    }
                    Logs.w(
                        "ServiceStopTrace serviceId=$serviceId proxyId=$proxyId " +
                            "stage=$stage failed category=${safeLifecycleError(error)}"
                    )
                }

                try {
                    val connectingJob = data.connectingJob
                    connectingJob?.cancel()
                    data.wdttAutoJsAuthJob?.cancel()
                    data.wdttAutoJsAuthJob = null
                    data.networkChangeJob?.cancel()
                    data.networkChangeJob = null
                    if (connectingJob != null && !connectingJob.isCompleted) {
                        // Proxy initialization may be waiting in a non-cooperative native call. Never
                        // leave the service in Stopping forever: request cancellation, give it a short
                        // grace period, then close the proxy below to release any pending native work.
                        val joined = withTimeoutOrNull(2_000L) { connectingJob.join(); true } ?: false
                        if (!joined) {
                            Logs.w(
                                "ServiceStopTrace serviceId=$serviceId proxyId=$proxyId " +
                                    "stage=connecting-job-cancel timedOut=true; continuing cleanup"
                            )
                        }
                    }
                } catch (error: Throwable) {
                    recordCleanupFailure("connecting-job-cancel", error)
                } finally {
                    data.connectingJob = null
                }

                val keepNotification = restart && data.notification != null
                if (keepNotification) {
                    try {
                        data.notification?.postNotificationTitle(getString(R.string.notification_switching))
                    } catch (error: Throwable) {
                        recordCleanupFailure("notification-title", error)
                    }
                } else {
                    try {
                        data.notification?.destroy()
                    } catch (error: Throwable) {
                        recordCleanupFailure("notification-destroy", error)
                    } finally {
                        data.notification = null
                    }
                }

                try {
                    killProcesses()?.let { recordCleanupFailure("process-cleanup", it) }
                } catch (error: Throwable) {
                    recordCleanupFailure("process-cleanup-boundary", error)
                }

                if (!keepNotification) {
                    try {
                        if (data.closeReceiverRegistered) {
                            unregisterReceiver(data.receiver)
                        }
                    } catch (error: Throwable) {
                        recordCleanupFailure("receiver-unregister", error)
                    } finally {
                        data.closeReceiverRegistered = false
                    }
                    PlatformNotifications.cancelWifiRulesInactive(this@Interface)
                }
                data.proxy = null

                cleanupError?.let { error ->
                    Logs.w(
                        "ServiceStopTrace serviceId=$serviceId proxyId=$proxyId " +
                            "stage=cleanup failed type=${error.javaClass.name} " +
                        "category=${safeLifecycleError(error)} suppressed=${error.suppressed.size} " +
                            "originalMessagePreserved=${originalMessage != null}"
                    )
                }

                try {
                    data.changeState(State.Stopped, originalMessage)
                } catch (error: Throwable) {
                    recordCleanupFailure("state-stopped", error)
                }
                Logs.i(
                    "ServiceStopTrace serviceId=$serviceId proxyId=$proxyId " +
                        "stage=stopped restart=$restart hasCleanupError=${cleanupError != null}"
                )
                if (!restart) DeferredRuleSets.serviceStopped()

                try {
                    when {
                        keepNotification -> startProxy()
                        restart -> startRunner()
                        else -> stopSelf() // stop the service if nothing has bound to it
                    }
                } catch (error: Throwable) {
                    recordCleanupFailure("service-finish", error)
                    if (keepNotification) {
                        failRunner("${getString(R.string.service_failed)} ${error.readableMessage}")
                    }
                }
            }
        }

        /**
         * A start that failed: MainActivity keeps showing [message] until the next start, also on a later visit, and
         * offers the DNS settings with it when [dnsSettings], the Xray geo asset settings when [geoSettings], a start
         * without the rule-sets when [ruleSets].
         */
        fun failRunner(message: String, dnsSettings: Boolean = false, geoSettings: Boolean = false, ruleSets: Boolean = false) {
            if (BuildConfig.DEBUG && data.mrttTestReturn?.invoke() == true) return
            if (data.state != State.Stopping) {
                DataStore.serviceError = message
                DataStore.serviceErrorDns = dnsSettings
                DataStore.serviceErrorGeo = geoSettings
                DataStore.serviceErrorRuleSets = ruleSets
            }
            stopRunner(false, message, "service_failure")
        }

        fun persistStats() {
            // TODO NEW save app stats?
        }

        // networks
        var upstreamInterfaceName: String?

        suspend fun preInit() {
            // Tracks the underlying network for VpnService.setUnderlyingNetworks only; the
            // "reset on network change" switch is applied by NativeInterface's monitor callback.
            var observedNetwork=SagerNet.underlyingNetwork
            var observedReady: Boolean? = null
            var sawReadyNetwork = false
            var uplinkLostAt: Long? = null
            // Seed from Android's current physical default network. This value is recreated on
            // every service restart; leaving it null makes the first callback request another
            // selector rebuild on every restart, creating a startup/rebuild loop.
            var observedCellular: Boolean? = WdttPlusNetworkPolicy.isCellularDefault()
            DefaultNetworkListener.start(this) { network ->
                if (network == null) {
                    observedReady = false
                    val hadNetwork = observedNetwork != null
                    observedNetwork=null
                    SagerNet.underlyingNetwork=null
                    DataStore.vpnService?.updateUnderlyingNetwork()
                    if (hadNetwork) {
                        uplinkLostAt = android.os.SystemClock.elapsedRealtime()
                        Logs.w("Physical uplink lost; pausing VPN connected state until Android provides a validated replacement network")
                        DataStore.waitingForPhysicalNetwork = true
                        if (data.state == State.Connected) data.changeState(State.Connecting)
                    }
                    // Wait for a validated replacement before choosing a Wi-Fi fallback.
                    return@start
                }
                val caps = SagerNet.connectivity.getNetworkCapabilities(network)
                val linkProperties = SagerNet.connectivity.getLinkProperties(network)
                val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                val ready = validated || (caps != null && NetworkRecoveryPolicy.canProbeMobile(
                    cellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) &&
                        !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN),
                    internet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
                    suspended = Build.VERSION.SDK_INT >= 28 && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_SUSPENDED),
                    captive = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL),
                    defaultRoute = linkProperties?.routes?.any { it.isDefaultRoute } == true,
                    directMrtt = data.proxy?.profile?.type == "mrtt",
                ))
                val uplinkRecovered = NetworkRecoveryPolicy.shouldResetConnections(observedReady, ready)
                observedReady = ready
                if (!ready) {
                    SagerNet.underlyingNetwork = network
                    DataStore.vpnService?.updateUnderlyingNetwork()
                    if (DataStore.waitingForPhysicalNetwork) {
                        Logs.i("Physical network available but not validated; keeping VPN in waiting state")
                    }
                    // A candidate network may disappear again before Android validates it.
                    return@start
                }
                if (DataStore.waitingForPhysicalNetwork) {
                    Logs.i("Physical route available (validated=$validated); resuming protocol checks")
                    DataStore.waitingForPhysicalNetwork = false
                    // MRTT still needs a fresh stream on the replacement network.
                    if (data.state == State.Connecting && data.connectingJob == null &&
                        data.proxy?.profile?.type != "mrtt") data.changeState(State.Connected)
                }
                if (uplinkRecovered && data.state == State.Connected) {
                    val activeProxy = data.proxy
                    Logs.w("Physical uplink ready again; resetting stale proxy connections")
                    CoroutineScope(Dispatchers.IO).launch {
                        if (data.proxy === activeProxy) activeProxy?.boxOrNull?.resetNetwork()
                    }
                }
                linkProperties?.also { link ->
                    val hadReadyNetwork = sawReadyNetwork
                    sawReadyNetwork = true
                    val previousNetwork=observedNetwork
                    observedNetwork=network
                    SagerNet.underlyingNetwork = network
                    if (uplinkRecovered || previousNetwork != network) {
                        data.mrttUplink.value++
                    }
                    DataStore.vpnService?.updateUnderlyingNetwork()
                    val cellularDefault = WdttPlusNetworkPolicy.isCellularDefault()
                    if (cellularDefault && (uplinkRecovered || (previousNetwork != null && previousNetwork != network))) {
                        data.binder.launch(Dispatchers.IO) { CarrierPool.networkRecovered() }
                    }
                    if (previousNetwork != network) {
                        Logs.i("Physical uplink available; network changed=${previousNetwork != null} cellular=$cellularDefault interface=${link.interfaceName ?: "unknown"}")
                    }
                    // Recheck on the first observed network as well: the selector may have been
                    // built before Android exposed the physical default network to the service.
                    val networkNeedsRecheck = WdttPlusNetworkPolicy.needsAutoSelectorRecheck(
                        observedCellular,
                        cellularDefault,
                        defaultNetworkChanged = previousNetwork != network,
                    )
                    val briefCellularRecovery = WdttPlusNetworkPolicy.keepSelectionAfterCellularOutage(
                        observedCellular, cellularDefault,
                        uplinkLostAt?.let { android.os.SystemClock.elapsedRealtime() - it },
                    )
                    uplinkLostAt = null
                    if (observedCellular != cellularDefault) {
                        Logs.i("Default uplink changed: network=$network cellular=$cellularDefault previousCellular=$observedCellular")
                    }
                    observedCellular = cellularDefault
                    val fallbackOriginId = DataStore.wdttNetworkFallbackOrigin
                    val fallbackProfileId = DataStore.wdttNetworkFallbackProfile
                    val wdttAutoJsReady = VkRelayAccount.cachedAccessTokenForAutoJs() != null ||
                        DataStore.wdttNetworkFallbackOrigin.takeIf { it > 0L }?.let { id ->
                            SagerDatabase.proxyDao.getById(id)?.let { it.type == "wdttplus" && !CarrierPlan.requiresAutoJsToken(it.outbound) }
                        } == true
                    if (WdttPlusNetworkPolicy.shouldRestoreCellularWdtt(
                            cellularDefault, DataStore.selectedProxy, fallbackOriginId, fallbackProfileId,
                            wdttAvailable = wdttAutoJsReady,
                        )
                    ) {
                        val originalWdtt = SagerDatabase.proxyDao.getById(fallbackOriginId)
                        if (originalWdtt?.type == "wdttplus") {
                            DataStore.selectedProxy = originalWdtt.id
                            DataStore.clearWdttNetworkFallback()
                            Logs.i("Cellular uplink restored; returning to the saved WDTT Plus profile")
                            if (data.state.canStop) AutoSelectorRuntime.restart(this) { stopRunner(true, reason = "cellular_wdtt_restored") }
                            return@start
                        }
                        DataStore.clearWdttNetworkFallback()
                    } else if (cellularDefault && fallbackOriginId > 0L &&
                        DataStore.selectedProxy == fallbackProfileId && !wdttAutoJsReady
                    ) {
                        Logs.w("VK Auto JS token is unavailable; keeping the configured fallback instead of restoring WDTT Plus")
                    } else if (fallbackOriginId > 0L && DataStore.selectedProxy != fallbackProfileId) {
                        // A different profile was selected while the automatic fallback was active.
                        DataStore.clearWdttNetworkFallback()
                    }
                    val current = data.proxy?.profile
                    if (current?.type == "wdttplus" && !WdttPlusNetworkPolicy.isCellularDefault()) {
                        val fallback = wdttWifiFallback(current)
                        if (fallback != null) {
                            DataStore.wdttNetworkFallbackOrigin = current.id
                            DataStore.wdttNetworkFallbackProfile = fallback.id
                            DataStore.selectedProxy = fallback.id
                            Logs.w("Wi-Fi detected while WDTT Plus is active; switching to the configured Wi-Fi fallback")
                            if (data.state.canStop) AutoSelectorRuntime.restart(this) { stopRunner(true, reason = "wifi_wdtt_fallback") }
                            return@start
                        }
                    }
                    if (current?.type == "autoselector") {
                        val selector = current.outbound as? app.qthrone.mobile.outbound.types.AutoSelector
                        if (selector != null) {
                            val members = ProfileManager.members(selector.gid)
                            val activeIds = if (briefCellularRecovery)
                                data.proxy?.takeIf { it.boxOrNull != null }?.config?.autoSelector?.memberIds else null
                            if (activeIds != null && members.any {
                                    it.id in activeIds && WdttPlusNetworkPolicy.requiresCellularForAutoSelection(it.type)
                                }
                            ) {
                                Logs.i("Brief cellular outage resolved. Keeping active mobile selector")
                                // The socket reset and carrier recovery above keep the running selector intact.
                                upstreamInterfaceName = link.interfaceName
                                return@start
                            }
                            val wdttPlusIds = members.filter { it.type == "wdttplus" }.map { it.id }
                            // A previous manual WDTT choice is persisted as an auto-selector pin. On a
                            // cellular startup there may be no network-type transition callback, so clear
                            // it before proxy.init() builds the selector from saved settings.
                            AutoSelectorProfiles.load(current.id)?.takeIf { settings ->
                                WdttPlusNetworkPolicy.shouldClearCellularWdttPin(
                                    cellularDefault, settings.pinnedID, wdttPlusIds,
                                )
                            }?.let { settings ->
                                settings.pinnedID = -1L
                                AutoSelectorProfiles.save(current.id, settings)
                                Logs.i("Cleared persisted WDTT pin; automatic selection is enabled on cellular")
                            }
                            if (networkNeedsRecheck && members.isNotEmpty()) {
                                Logs.i("Wi-Fi/cellular state changed; refreshing saved health for all auto-selector members")
                                // The selector owns this transition, including repeated callbacks
                                // for the same interface while its new transports are starting.
                                upstreamInterfaceName = link.interfaceName
                                data.networkChangeJob?.cancel()
                                AutoSelectorRuntime.networkChanged(this, members.map { it.id })
                                return@start
                            }
                        }
                    }
                    val oldName = upstreamInterfaceName
                    if (oldName != link.interfaceName || previousNetwork!=network) {
                        Logs.d("Network changed: $oldName -> ${link.interfaceName}")
                        upstreamInterfaceName = link.interfaceName
                        if(oldName!=null) {
                            val owner = data.proxy ?: return@start
                            data.networkChangeJob?.cancel()
                            data.networkChangeJob=CoroutineScope(Dispatchers.Main).launch {
                                delay(600)
                                // TURN can still be waiting for credentials on the previous network.
                                // A new listener's initial callback must not restart its own startup.
                                fun current() = data.proxy === owner && DataStore.selectedProxy == owner.profile.id &&
                                    SagerNet.underlyingNetwork == network && observedReady == true &&
                                    !DataStore.waitingForPhysicalNetwork &&
                                    (data.state == State.Connected ||
                                        (hadReadyNetwork && data.state == State.Connecting &&
                                            owner.profile.type == "mrtt"))
                                if (!current() || !owner.hasNativeCarriers()) return@launch
                                TestEngine.stopAndJoin()
                                if (!current()) return@launch
                                Logs.i("Underlying network changed; reconnecting native transport state=${data.state}")
                                data.mrttHandoverProfile = owner.profile.id.takeIf { owner.profile.type == "mrtt" }
                                reload()
                            }
                        }
                    }
                }
            }
        }

        suspend fun lateInit() {
            data.notification?.postConnected()
        }

        /** Wi-Fi rules (route, DNS or rule-set ones) need location access and a fresh Wi-Fi state on roaming. */
        fun watchWifiRules(proxy: ProxyInstance) {
            this as Context
            val box = proxy.boxOrNull ?: return
            if (!box.needWIFIState()) {
                PlatformNotifications.cancelWifiRulesInactive(this)
                return
            }
            data.wifiMonitor = WifiStateAccess.Monitor(this) { box.updateWIFIState() }.also { it.start() }
            if (WifiStateAccess.status(this) == WifiStateAccess.Status.OK) {
                PlatformNotifications.cancelWifiRulesInactive(this)
            } else {
                PlatformNotifications.wifiRulesInactive(this)
            }
        }

        /** Always-on VPN starts the service by itself; without a profile it can only explain why nothing connects. */
        fun onNoProfile() {}

        fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
            WidgetActionReceiver.cancel(this as android.content.Context)
            DataStore.baseService = this

            if (data.state != State.Stopped) return Service.START_NOT_STICKY
            startProxy()
            return Service.START_NOT_STICKY
        }

        /** Starts the selected profile; the notification and the receiver of a restart are reused. */
        fun startProxy() {
            DataStore.baseService = this
            val data = data
            this as Context
            val cellularDefault = WdttPlusNetworkPolicy.isCellularDefault()
            val wdttAutoJsReady = VkRelayAccount.cachedAccessTokenForAutoJs() != null ||
                        DataStore.wdttNetworkFallbackOrigin.takeIf { it > 0L }?.let { id ->
                            SagerDatabase.proxyDao.getById(id)?.let { it.type == "wdttplus" && !CarrierPlan.requiresAutoJsToken(it.outbound) }
                        } == true
            if (WdttPlusNetworkPolicy.shouldRestoreCellularWdtt(
                    cellularDefault, DataStore.selectedProxy,
                    DataStore.wdttNetworkFallbackOrigin, DataStore.wdttNetworkFallbackProfile,
                    wdttAvailable = wdttAutoJsReady,
                )
            ) {
                val origin = SagerDatabase.proxyDao.getById(DataStore.wdttNetworkFallbackOrigin)
                if (origin?.type == "wdttplus") {
                    DataStore.selectedProxy = origin.id
                    DataStore.clearWdttNetworkFallback()
                    moe.matsuri.nb4a.utils.CoreLog.write(
                        "[Info] Cellular uplink restored; returning to WDTT Plus ${origin.displayName()}",
                    )
                } else {
                    DataStore.clearWdttNetworkFallback()
                }
            } else if (cellularDefault && DataStore.wdttNetworkFallbackOrigin > 0L &&
                DataStore.selectedProxy == DataStore.wdttNetworkFallbackProfile && !wdttAutoJsReady
            ) {
                moe.matsuri.nb4a.utils.CoreLog.write(
                    "[Warning] VK Auto JS token is unavailable; keeping the configured fallback instead of restoring WDTT Plus",
                )
            }
            val profile = SagerDatabase.proxyDao.getById(DataStore.selectedProxy)
            if (profile == null) { // gracefully shutdown: https://stackoverflow.com/q/47337857/2245107
                if (data.notification == null) data.notification = createNotification("")
                onNoProfile()
                stopRunner(false, getString(R.string.profile_empty), "start_without_profile")
                return
            }
            if (profile.type == "wdttplus" && !WdttPlusNetworkPolicy.isCellularDefault()) {
                val fallbackProfile = wdttWifiFallback(profile)
                if (fallbackProfile != null) {
                    DataStore.wdttNetworkFallbackOrigin = profile.id
                    DataStore.wdttNetworkFallbackProfile = fallbackProfile.id
                    DataStore.selectedProxy = fallbackProfile.id
                    moe.matsuri.nb4a.utils.CoreLog.write(
                        "[Info] WDTT Plus is cellular-only; Wi-Fi detected, automatically selecting ${fallbackProfile.displayName()} from the same group",
                    )
                        startProxy()
                        return
                }
            }
            PlatformNotifications.cancelAlwaysOnNoProfile(this)

            val proxy = ProxyInstance(profile, this)
            proxy.deferRuleSets = DeferredRuleSets.consume()
            data.proxy = proxy
            BootReceiver.enabled = DataStore.rememberEnable
            if (!data.closeReceiverRegistered) {
                val filter = IntentFilter().apply {
                    addAction(Action.RELOAD)
                    addAction(Intent.ACTION_SHUTDOWN)
                    addAction(Action.CLOSE)
                    addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    addAction(Action.RESET_UPSTREAM_CONNECTIONS)
                    addAction(Action.SWITCH_NEXT)
                    addAction(Action.SWITCH_PREVIOUS)
                    addAction(Action.SWITCH_PROFILE)
                    addAction(Action.REFRESH_WIFI_STATE)
                    addAction(Action.AUTO_SELECTOR_AUTOMATIC)
                }
                ContextCompat.registerReceiver(
                    this,
                    data.receiver,
                    filter,
                    "$packageName.SERVICE",
                    null,
                    ContextCompat.RECEIVER_EXPORTED,
                )
                data.closeReceiverRegistered = true
            }

            if (DataStore.serviceError.isNotEmpty()) {
                DataStore.serviceError = ""
                DataStore.serviceErrorDns = false
                DataStore.serviceErrorGeo = false
                DataStore.serviceErrorRuleSets = false
            }
            data.changeState(State.Connecting)
            // startForeground before anything can stop the service (see the link above).
            val title = ServiceNotification.genTitle(profile)
            val notification = data.notification
            if (notification == null) {
                data.notification = createNotification(title)
            } else {
                runOnMainDispatcher { notification.refresh(title) }
            }
            if (BuildConfig.DEBUG && profile.type == "mrtt") {
                val marker = filesDir.resolve("mrtt-test-return")
                val plan = if (marker.isFile) runCatching {
                    MrttTestReturn.parse(marker.readText(), profile.id, System.currentTimeMillis())
                }.getOrNull() else null
                if (plan != null) {
                    val restore = {
                        val target = SagerDatabase.proxyDao.getById(plan.selector)
                        if (data.proxy !== proxy || !data.state.canStop || DataStore.selectedProxy != profile.id ||
                            target == null || target.type != AutoSelectorProfiles.TYPE || target.outbound.invalid
                        ) false else {
                            marker.delete()
                            Logs.i("MRTT debug test finished; restoring automatic selection")
                            switchProfile(target.id)
                            true
                        }
                    }
                    data.mrttTestReturn = restore
                    data.mrttTestTimer = CoroutineScope(Dispatchers.Main).launch {
                        Logs.i("MRTT debug return armed")
                        delay(plan.delayMs)
                        restore()
                    }
                }
            }
            data.connectingJob = CoroutineScope(Dispatchers.Main).launch {
                fun supersededStart(): Boolean {
                    if (data.proxy === proxy && DataStore.selectedProxy == profile.id) return false
                    Logs.w("Ignoring failure from superseded profile start: profile=${profile.id}, active=${data.proxy?.profile?.id ?: 0L}")
                    return true
                }
                try {
                    withContext(Dispatchers.IO) { TestEngine.stopAndJoin() }
                    preInit()
                    if (profile.type == "wdttplus" && !WdttPlusNetworkPolicy.isCellularDefault()) {
                        failRunner(getString(R.string.wdttplus_mobile_network_required))
                        return@launch
                    }
                    prepareWdttPlusAccount(profile)
                    moe.matsuri.nb4a.utils.CoreLog.write("[Info] Preparing profile ${profile.id}; protocol=${profile.type}; mode=${DataStore.serviceMode}")
                    val mrttHandover = data.mrttHandoverProfile == profile.id
                    data.mrttHandoverProfile = null
                    try {
                        // BoxInstance acquires the native carrier while loading its config.
                        proxy.init()
                    } catch (failure: Exception) {
                        if (!NativeSessionPolicy.retryHandover(mrttHandover, failure)) throw failure
                        ensureActive()
                        if (supersededStart() || data.state != State.Connecting) return@launch
                        // The handover flag was consumed before launch. A second timeout
                        // on the same network follows the normal startup failure path.
                        stopRunner(true, reason = "mrtt_handover_start_timeout")
                        return@launch
                    }
                    moe.matsuri.nb4a.utils.CoreLog.write("[Info] Profile ${profile.id} configuration and assets ready; starting core")
                    DataStore.currentProfile = profile.id
                    DataStore.runningProfiles = proxy.config.involvedProfileIds.map { it.toString() }
                    startProcesses()
                    if (profile.type == "mrtt") {
                        suspend fun checkHttp() {
                            var lastNetwork = SagerNet.underlyingNetwork
                            val readiness = MrttReadinessProbe()
                            awaitMrttTraffic(confirm = true, handover = mrttHandover, uplink = data.mrttUplink, reset = {
                                lastNetwork = SagerNet.underlyingNetwork
                                readiness.reset()
                            }) {
                                val network = SagerNet.underlyingNetwork
                                val changed = lastNetwork != network
                                lastNetwork = network
                                if (changed || DataStore.waitingForPhysicalNetwork) {
                                    readiness.reset()
                                    return@awaitMrttTraffic false
                                }
                                val started = android.os.SystemClock.elapsedRealtime()
                                var category = "deadline"
                                val ok = readiness.check(DataStore.testUrl) { target ->
                                    val budget = readiness.nextTimeoutMs(target, mrttHandover)
                                    category = mrttProbeCategory(UrlTestRunner.probeMrtt(proxy.box, target, budget))
                                    category == "ok"
                                }
                                val elapsed = android.os.SystemClock.elapsedRealtime() - started
                                if (!ok) Logs.w("MRTT HTTP readiness failed reason=$category elapsedMs=$elapsed")
                                else Logs.d("MRTT HTTP readiness passed elapsedMs=$elapsed")
                                ok && network == SagerNet.underlyingNetwork && !DataStore.waitingForPhysicalNetwork
                            }
                        }
                        suspend fun checkTraffic() = withContext(Dispatchers.IO) {
                            val payload = awaitMrttRoute(data.mrttUplink, totals = {
                                val network = SagerNet.underlyingNetwork
                                if (network == null || DataStore.waitingForPhysicalNetwork) null
                                else proxy.looper?.proxyTotals(proxy)?.takeIf {
                                    network == SagerNet.underlyingNetwork && !DataStore.waitingForPhysicalNetwork
                                }
                            }, now = android.os.SystemClock::elapsedRealtime, http = { checkHttp() })
                            if (payload) Logs.i("MRTT ready: confirmed bidirectional proxy traffic")
                        }
                        // One fresh start on a stalled handover. The retry consumes no new
                        // handover flag, so a failed test URL cannot cause a restart loop.
                        // Allow the native 15 s liveness check and another 5 s HTTP probe.
                        val stalled = mrttHandover && !confirmMrttHandover(data.mrttUplink, totals = {
                            if (DataStore.waitingForPhysicalNetwork) null else proxy.looper?.proxyTotals(proxy)
                        }) { checkTraffic() }
                        if (stalled) {
                            ensureActive()
                            if (supersededStart() || data.state != State.Connecting) return@launch
                            if (!DataStore.waitingForPhysicalNetwork && data.networkChangeJob?.isActive != true) {
                                stopRunner(true, reason = "mrtt_handover_no_traffic")
                                return@launch
                            }
                            checkTraffic()
                        } else if (!mrttHandover) checkTraffic()
                        ensureActive()
                        if (supersededStart() || data.state != State.Connecting) return@launch
                    }
                    data.changeState(State.Connected)
                    runCatching { watchWifiRules(proxy) }.onFailure { Logs.w(it) }

                    lateInit()
                } catch (_: CancellationException) { // if the job was cancelled, it is canceller's responsibility to call stopRunner
                } catch (_: UnknownHostException) {
                    if (supersededStart()) return@launch
                    failRunner(getString(R.string.invalid_server))
                } catch (exc: LocalDnsFailedException) {
                    if (supersededStart()) return@launch
                    failRunner(
                        if (exc.servers.isEmpty()) getString(R.string.local_dns_failed_system)
                        else getString(R.string.local_dns_failed, exc.servers),
                        dnsSettings = true,
                    )
                } catch (exc: RuleSetDownloadFailedException) {
                    if (supersededStart()) return@launch
                    failRunner(
                        getString(R.string.rule_set_deferred_failed, DeferredRuleSets.describe(exc.readableMessage)),
                        ruleSets = true,
                    )
                } catch (exc: XrayGeoAssets.DownloadException) {
                    if (supersededStart()) return@launch
                    failRunner(
                        if (exc.fetchable) getString(R.string.xray_geo_start_download_failed, exc.readableMessage)
                        else exc.readableMessage,
                        geoSettings = true,
                    )
                } catch (exc: Throwable) {
                    if (supersededStart()) return@launch
                    if (profile.type == "wdttplus" && data.state == State.Connecting) {
                        val backup = withContext(Dispatchers.IO) {
                            ProfileManager.members(profile.groupId).firstOrNull {
                                it.type == AutoSelectorProfiles.TYPE && !it.outbound.invalid
                            }
                        }
                        if (supersededStart() || data.state != State.Connecting) return@launch
                        if (backup != null) {
                            DataStore.clearWdttNetworkFallback()
                            DataStore.selectedProxy = backup.id
                            Logs.w("WDTT startup failed, switching to AutoSelector")
                            android.widget.Toast.makeText(this@Interface as android.content.Context,
                                "WDTT не запустился. Включаем автовыбор.", android.widget.Toast.LENGTH_LONG).show()
                            stopRunner(true, reason = "wdtt_start_fallback")
                            return@launch
                        }
                    }
                    // gomobile surfaces Go errors as go.Universe$proxyerror: message only, no stack worth logging
                    if (exc.javaClass.name.endsWith("proxyerror")) {
                        Logs.w(exc.readableMessage)
                    } else {
                        Logs.w(exc)
                    }
                    val geoFailure = XrayGeoAssets.describeFailure(exc.readableMessage, profile.displayName())
                    if (geoFailure != null) {
                        failRunner(geoFailure, geoSettings = true)
                    } else {
                        failRunner("${getString(R.string.service_failed)} ${exc.readableMessage}")
                    }
                } finally {
                    if (data.proxy === proxy) data.connectingJob = null
                }
            }
        }
        /**
         * Auto JS needs an account token before the native process asks VK for TURN credentials.
         * Resolve it only during an explicit VPN start, never while building latency-test configs.
         */
        private suspend fun prepareWdttPlusAccount(profile: ProxyEntity) {
            if (!WdttPlusNetworkPolicy.isCellularDefault()) return
            if (profile.type == "autoselector") {
                val selector = profile.outbound as? AutoSelector ?: return
                val hasWdttPlus = withContext(Dispatchers.IO) {
                    ProfileManager.members(selector.gid).any { member ->
                        member.type == "wdttplus" && CarrierPlan.requiresAutoJsToken(member.outbound)
                    }
                }
                if (!hasWdttPlus || VkRelayAccount.cachedAccessTokenForAutoJs() != null) return

                // Refresh an expired token from the saved VK session before the planner filters
                // WDTT out. This path is deliberately silent and best-effort: a VK consent/login
                // requirement must leave the ordinary AutoSelector members available and must
                // never fail the VPN service.
                val tokenReady = try {
                    withTimeoutOrNull(17_000L) {
                        runInterruptible(Dispatchers.IO) { VkRelayAccount.refreshAutoJsTokenSilently() }
                    } == true
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (tokenReady) {
                    moe.matsuri.nb4a.utils.CoreLog.write("[Info] WDTT Plus VK account token refreshed for cellular AutoSelector")
                } else {
                    // Never hold VPN startup on a foreground-only VK WebView. Start the regular
                    // selector immediately, then rebuild it after the user completes the one-time
                    // VK consent. This keeps the VPN usable while the consent UI is open.
                    moe.matsuri.nb4a.utils.CoreLog.write(
                        "[Info] WDTT Plus VK needs confirmation on cellular; starting AutoSelector and requesting VK login in background",
                    )
                    requestWdttPlusAutoJsToken(profile)
                }
                return
            }
            val wdttProfile = profile.takeIf { it.type == "wdttplus" } ?: return
            if (!CarrierPlan.requiresAutoJsToken(wdttProfile.outbound)) return
            val vkAccount = VkRelayAccount.uiInfo()
            if (!VkAutoJsPolicy.available(
                    GroupRepo.get(wdttProfile.groupId), vkAccount.linked, vkAccount.needsRelink,
                )) {
                throw IllegalStateException(
                    "WDTT Plus Auto JS требует активную подписку и подтверждённый VK-вход. Откройте Настройки → VK-релей",
                )
            }
            if (VkRelayAccount.cachedAccessTokenForAutoJs() != null) return
            val refreshed = withTimeoutOrNull(17_000L) {
                runInterruptible(Dispatchers.IO) { VkRelayAccount.refreshAutoJsTokenSilently() }
            } == true
            if (refreshed) {
                moe.matsuri.nb4a.utils.CoreLog.write("[Info] WDTT Plus VK account token refreshed for direct startup")
                return
            }
            // A direct WDTT selection is an explicit user action. Silent refresh may fail because
            // VK requires consent; ask through the existing in-app OAuth flow instead of silently
            // replacing the selected profile with AutoSelector. This blocks only the explicit
            // start and runs off the main thread while the user confirms VK in the app.
            moe.matsuri.nb4a.utils.CoreLog.write("[Info] WDTT Plus needs VK confirmation; opening the interactive Auto JS login")
            runInterruptible(Dispatchers.IO) { VkRelayAccount.accessTokenForAutoJs() }
            moe.matsuri.nb4a.utils.CoreLog.write("[Info] WDTT Plus VK account token is ready")
        }

        private fun requestWdttPlusAutoJsToken(profile: ProxyEntity) {
            synchronized(data) {
                if (data.wdttAutoJsAuthJob?.isActive == true) return
                data.wdttAutoJsAuthJob = data.binder.launch(Dispatchers.IO) {
                    val tokenReady = try {
                        runInterruptible(Dispatchers.IO) {
                            VkRelayAccount.accessTokenForAutoJs(skipSilentRefresh = true)
                        }.isNotBlank()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        moe.matsuri.nb4a.utils.CoreLog.write(
                            "[Warning] WDTT Plus VK confirmation failed: ${error.message}",
                        )
                        false
                    }
                    if (!tokenReady) return@launch
                    moe.matsuri.nb4a.utils.CoreLog.write(
                        "[Info] WDTT Plus VK account token is ready; rebuilding cellular AutoSelector",
                    )
                    withContext(Dispatchers.Main.immediate) {
                        if (data.state == State.Connected && data.proxy?.profile?.id == profile.id &&
                            DataStore.selectedProxy == profile.id && WdttPlusNetworkPolicy.isCellularDefault()
                        ) {
                            AutoSelectorRuntime.restart(this@Interface) {
                                stopRunner(true, reason = "wdtt_vk_token_ready")
                            }
                        }
                    }
                }
            }
        }

    }

}
