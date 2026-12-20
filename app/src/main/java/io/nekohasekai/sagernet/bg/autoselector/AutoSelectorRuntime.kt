package app.qthrone.mobile.bg.autoselector

import app.qthrone.mobile.database.SagerDatabase
import androidx.annotation.StringRes
import app.qthrone.mobile.R
import app.qthrone.mobile.SagerNet
import app.qthrone.mobile.bg.BaseService
import app.qthrone.mobile.bg.ServiceNotification
import app.qthrone.mobile.bg.proto.ProxyInstance
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.database.ProfileManager
import app.qthrone.mobile.group.SubscriptionQueue
import app.qthrone.mobile.ktx.Logs
import app.qthrone.mobile.ktx.app
import app.qthrone.mobile.ktx.readableMessage
import app.qthrone.mobile.utils.WdttPlusNetworkPolicy
import app.qthrone.mobile.outbound.config.AutoSelectorBuild
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.coroutineContext

/**
 * The :bg side of a started auto-selector: ranking before a start or a rebuild (profile_start,
 * mainwindow_profile_lifecycle.cpp:206-221; mainwindow_autoselector.cpp), the bookkeeping after a start (:305-327),
 * the monitor of the core's status (AutoSelectorMonitor: the status the UI shows, PersistHealth, the exhausted-pool
 * rebuild), pin / automatic / recheck applied to the running core, and the rebuild after a subscription refresh
 * touched the running members (on_subscription_group_changed). The running instance keeps serving while anything is
 * measured.
 */
object AutoSelectorRuntime {

    private const val POLL_MS = 2000L
    private const val POLL_SCREEN_OFF_MS = 10_000L
    private const val HEALTH_PERSIST_MS = 60_000L
    private const val EXHAUSTED_GRACE_MS = 20_000L
    private const val EXHAUSTED_RECHECK_MS = 5_000L
    private const val REBUILD_BACKOFF_MIN_S = 60
    private const val REBUILD_BACKOFF_MAX_S = 600

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Logs.w(e) })
    private val lock = Any()

    private class Run(
        val service: BaseService.Interface,
        val proxy: ProxyInstance,
        val build: AutoSelectorBuild,
        val core: AutoSelectorCore,
        val selectorName: String,
        /** Member profile id -> display name. */
        val names: Map<Long, String>,
        /** WDTT Plus is pinned only when this build was made for a cellular default network. */
        val preferredWdttTag: String?,
    ) {
        val cellular = WdttPlusNetworkPolicy.isCellularDefault()
        var monitor: Job? = null

        /** Polls at once: an action was applied or the screen came on. */
        val kick = Channel<Unit>(Channel.CONFLATED)
        val switches = ArrayDeque<String>()
        var sample: AutoSelectorCore.Sample? = null
        var exhaustedSinceMs = 0L
        var exhaustionRecheckInFlight = false
        var lastHealthPersistMs = System.currentTimeMillis()
        var lastObservedSelectedTag: String? = null
        var lastObservedSwitchMs = 0L
        /** Last emitted per-member probe signature, to log health changes without repeating every poll. */
        val lastProbeDiagnostics = mutableMapOf<String, String>()
        var preferredSelectInFlight = false
        var lastPreferredSelectMs = 0L
        val wdttRecovery = WdttPlusNetworkPolicy.RecoveryConfirmation()
    }

    private class Measuring(val selectorId: Long, val selectorName: String, val count: Int)

    private var service: BaseService.Interface? = null
    private var startedProxy: ProxyInstance? = null
    private var run: Run? = null
    private var measuring: Measuring? = null
    private var pending: Job? = null
    private var notice = ""
    private var noticeAtMs = 0L

    // Kept across builds like the desktop monitor's, so a pool that stays dead backs off 60 s -> 600 s.
    private var lastRebuildRequestMs = 0L
    private var rebuildBackoffS = 0

    private var sentJson = AutoSelectorStatus.IDLE.toJson()
    private val updates = Channel<Pair<BaseService.Binder, String>>(Channel.CONFLATED)

    init {
        scope.launch {
            for ((binder, json) in updates) binder.broadcast { it.cbAutoSelectorUpdate(json) }
        }
    }

    /** The :bg process start: subscription refreshes prune the selectors that track the refreshed group. */
    fun install() {
        SubscriptionQueue.addGroupChangedListener { gid, disturbed -> onGroupChanged(gid, disturbed) }
    }

    /** The status as the callbacks carry it, or with [withMembers] with the member table. */
    fun statusJson(withMembers: Boolean): String = synchronized(lock) { compose(withMembers) }.toJson()

    // ------------------------------------------------------------------------------------------------ start path

    /** ProxyInstance.init, before the config is built: ranks the selector when its plan asks for measurements. */
    suspend fun beforeStart(proxy: ProxyInstance) {
        val service = proxy.service ?: return
        val profile = proxy.profile
        synchronized(lock) { this.service = service }
        if (profile.type != AutoSelectorProfiles.TYPE) {
            publish()
            return
        }
        if (!withContext(Dispatchers.IO) { runCatching { AutoSelectorProfiles.needsRanking(profile.id) }.getOrDefault(false) }) {
            return
        }
        measure(service, profile.id, emptyList())
        val title = withContext(Dispatchers.IO) { ServiceNotification.genTitle(profile) }
        service.data.notification?.postNotificationTitle(title)
    }

    /** ProxyInstance.launch, the box started: last_built, last_built_at and the history (:305-327), then the monitor. */
    fun onStarted(proxy: ProxyInstance) {
        val service = proxy.service ?: return
        val build = proxy.config.autoSelector
        synchronized(lock) {
            this.service = service
            startedProxy = proxy
        }
        if (build == null) {
            publish()
            return
        }
        val box = proxy.boxOrNull ?: return
        scope.launch(Dispatchers.IO) {
            val diagnosticProfileIds = (build.memberIds + build.rejected.keys).distinct()
            val profiles = ProfileManager.getProfiles(diagnosticProfileIds).associateBy { it.id }
            val names = build.memberIds.associateWith { id -> profiles[id]?.outbound?.displayName().orEmpty() }
            val selector = AutoSelectorProfiles.load(build.selectorId)
            val selectorName = selector?.displayName().orEmpty().ifEmpty { proxy.profile.displayName() }
            val coreManagesCellularTiers = WdttPlusNetworkPolicy.isCellularDefault() &&
                build.memberIds.any { profiles[it]?.outbound?.type == "mrtt" }
            val preferredWdttTag = build.members.entries.firstOrNull { (_, id) ->
                !coreManagesCellularTiers && WdttPlusNetworkPolicy.isCellularDefault() &&
                profiles[id]?.outbound?.type == "wdttplus"
            }?.key
            val started = Run(
                service, proxy, build, AutoSelectorCore(box, build.groupTag), selectorName, names, preferredWdttTag,
            )
            val attached = synchronized(lock) {
                if (startedProxy !== proxy) return@synchronized false
                run?.monitor?.cancel()
                run = started
                true
            }
            if (!attached) return@launch
            if (selector != null) {
                val now = System.currentTimeMillis() / 1000
                selector.lastBuilt = build.memberIds.toMutableList()
                selector.lastBuiltAt = now
                selector.recordHistory(build.memberIds, names, now)
                AutoSelectorProfiles.save(build.selectorId, selector)
                Logs.i(
                    "[Auto selector] Running ${build.memberIds.size} of ${selector.pool.size} ranked profiles " +
                        "(configured build limit=${selector.buildLimit}).",
                )
                if (build.rejected.isNotEmpty()) {
                    val rejected = build.rejected.entries.joinToString("; ") { (id, reason) ->
                        val name = profiles[id]?.outbound?.displayName().orEmpty().ifEmpty { "profile $id" }
                        val safeReason = reason.replace('\n', ' ').replace('\r', ' ').take(180)
                        "$name: $safeReason"
                    }
                    Logs.w("[Auto selector] Members omitted from the running config: $rejected")
                }
            }
            preferredWdttTag?.let { tag ->
                Logs.i("[Auto selector] Cellular WDTT Plus candidate: ${AutoSelectorDiagnostics.memberLabel(tag)}.")
            }
            publish()
            startMonitor(started)
        }
    }

    /** ProxyInstance.close: the monitor stops, the health is kept (AutoSelectorMonitor::Clear), a pending rebuild is dropped. */
    fun onClosed(proxy: ProxyInstance) {
        cancelPending()
        val closed = synchronized(lock) {
            if (startedProxy === proxy) startedProxy = null
            run?.takeIf { it.proxy === proxy }?.also { run = null }
        }
        if (closed != null) {
            closed.monitor?.cancel()
            persistHealth(closed)
        }
        publish()
    }

    /**
     * BaseService reload / switch of a running service: when the profile about to start is an auto-selector whose plan
     * wants measurements, the running instance keeps serving while they run, then [proceed] restarts (profile_start
     * ranks before it stops the running profile). Anything else proceeds at once.
     */
    fun restart(service: BaseService.Interface, proceed: () -> Unit) {
        cancelPending()
        val target = DataStore.selectedProxy
        val selector = service.data.state == BaseService.State.Connected &&
            runCatching { ProfileManager.getProfile(target)?.type == AutoSelectorProfiles.TYPE }.getOrDefault(false)
        if (!selector) {
            proceed()
            return
        }
        launchPending {
            val needed = withContext(Dispatchers.IO) {
                runCatching { AutoSelectorProfiles.needsRanking(target) }.getOrDefault(false)
            }
            if (needed) measure(service, target, emptyList())
            if (claim() && service.data.state.canStop) proceed()
        }
    }

    /** Rebuild a running selector after the default network changes between Wi-Fi and cellular. */
    fun networkChanged(service: BaseService.Interface, memberProfileIds: Collection<Long>) {
        if (memberProfileIds.isEmpty()) return
        val target = DataStore.selectedProxy
        if (!runCatching { ProfileManager.getProfile(target)?.type == AutoSelectorProfiles.TYPE }.getOrDefault(false)) return
        val proxy = service.data.proxy ?: return
        val network = SagerNet.underlyingNetwork ?: return
        launchPending {
            // A second transition can arrive before the first selector has finished launching.
            // Keep only the latest transition, and never restart a replacement or stopped proxy.
            delay(600L)
            fun stillCurrent() = service.data.proxy === proxy && DataStore.selectedProxy == target &&
                SagerNet.underlyingNetwork == network && service.data.state.canStop
            if (!stillCurrent()) return@launchPending
            service.data.connectingJob?.join()
            if (!stillCurrent() || service.data.state != BaseService.State.Connected ||
                proxy.config.autoSelector?.selectorId != target) return@launchPending
            val cellular = WdttPlusNetworkPolicy.isCellularDefault()
            // Starting test transports here used to block real traffic and open the same
            // mobile session twice. The new core probes its own members immediately.
            withContext(Dispatchers.IO) {
                val history = app.getSharedPreferences("recent_routes_$cellular", 0)
                val now = System.currentTimeMillis() / 1000
                AutoSelectorProfiles.clearNetworkDependentResults(memberProfileIds)
                for (id in memberProfileIds) {
                    val at = history.getLong("time$id", 0L)
                    val ms = history.getInt("ms$id", 0)
                    if (now - at in 0L..600L && ms > 0) SagerDatabase.proxyDao.updateLatency(id, ms, at, null)
                }
                AutoSelectorProfiles.rerankFromCache(target)
            }
            if (claim() && stillCurrent() && service.data.state == BaseService.State.Connected &&
                !DataStore.waitingForPhysicalNetwork
            ) {
                Logs.i("[Auto selector] Uplink changed; rebuilding the selector for the new network policy.")
                service.stopRunner(true, reason = "auto_selector_uplink_changed")
            }
        }
    }

    // ------------------------------------------------------------------------------------------------ actions

    /**
     * AutoSelectorMonitor::RequestSelect; [memberProfileId] < 0 goes back to automatic. The choice is stored first, so
     * the next build carries it even when the running core cannot take it any more.
     */
    fun select(memberProfileId: Long) {
        val run = current() ?: return post(R.string.autosel_notice_not_running)
        val memberId = if (memberProfileId < 0) -1L else memberProfileId
        val tag = if (memberId < 0) "" else run.build.tagOf(memberId) ?: return post(R.string.autosel_notice_not_in_pool)
        scope.launch(Dispatchers.IO) {
            // Stored as a profile id, not a tag: tags are positional within one build.
            val selector = AutoSelectorProfiles.load(run.build.selectorId)
            if (selector != null && selector.pinnedID != memberId) {
                selector.pinnedID = memberId
                AutoSelectorProfiles.save(run.build.selectorId, selector)
            }
            try {
                run.core.select(tag)
            } catch (e: Exception) {
                Logs.w(e)
                return@launch post(app.getString(R.string.autosel_notice_select_failed, e.readableMessage))
            }
            post(if (memberId < 0) R.string.autosel_notice_automatic else R.string.autosel_notice_pinned)
            run.kick.trySend(Unit)
        }
    }

    /** The editor's "Use automatic" (edit_autoselector.cpp:35-49): a running core holds its own copy of the pin. */
    fun releasePin(selectorId: Long) {
        if (current()?.build?.selectorId == selectorId) select(-1)
    }

    /** AutoSelectorMonitor::RequestRecheck: the core re-probes every member now. */
    fun recheck() {
        val run = current() ?: return post(R.string.autosel_notice_not_running)
        scope.launch(Dispatchers.IO) {
            try {
                run.core.recheck()
            } catch (e: Exception) {
                Logs.w(e)
                return@launch post(app.getString(R.string.autosel_notice_recheck_failed, e.readableMessage))
            }
            post(R.string.autosel_notice_rechecking)
            run.kick.trySend(Unit)
        }
    }

    // ------------------------------------------------------------------------------------------------ rebuilds

    /**
     * Measures while [run] keeps serving, then restarts it: with [stale] the unmeasured candidates plus [stale]
     * (on_auto_selector_exhausted), without it only when the plan wants measurements (profile_start).
     */
    private fun rebuild(run: Run, stale: Collection<Long>?) {
        val id = run.build.selectorId
        launchPending {
            if (stale != null) {
                measure(run.service, id, stale)
            } else if (withContext(Dispatchers.IO) { runCatching { AutoSelectorProfiles.needsRanking(id) }.getOrDefault(false) }) {
                measure(run.service, id, emptyList())
            }
            if (claim() && current() === run && run.service.data.state.canStop) {
                run.service.stopRunner(
                    true,
                    reason = if (stale != null) "auto_selector_pool_exhausted" else "auto_selector_rebuild",
                )
            }
        }
    }

    /** on_subscription_group_changed (mainwindow_autoselector.cpp:33-65). */
    private fun onGroupChanged(gid: Long, disturbed: List<Long>) {
        if (gid < 0) return
        scope.launch(Dispatchers.IO) {
            val disturbedSet = disturbed.toHashSet()
            val running = current()
            var restart = false
            for (id in AutoSelectorProfiles.ids()) {
                val selector = AutoSelectorProfiles.load(id) ?: continue
                if (selector.gid != gid) continue
                val alive = AutoSelectorProfiles.existing(selector.pool + selector.lastBuilt)
                val prunedPool = selector.pool.removeAll { it !in alive }
                val prunedBuilt = selector.lastBuilt.removeAll { it !in alive }
                if (prunedPool || prunedBuilt) AutoSelectorProfiles.save(id, selector)
                if (running == null || running.build.selectorId != id) continue
                // A replaced member keeps its id, so only the disturbed set spots it.
                if (prunedBuilt || selector.lastBuilt.any { it in disturbedSet }) restart = true
            }
            if (!restart || running == null) return@launch
            Logs.i("[Auto selector] The subscription replaced profiles it was running on — rebuilding.")
            post(R.string.autosel_notice_subscription)
            withContext(Dispatchers.Main) { if (current() === running) rebuild(running, null) }
        }
    }

    /** on_auto_selector_exhausted (mainwindow_autoselector.cpp:67-82) behind the monitor's network check. */
    private fun onExhausted(run: Run) {
        if (SagerNet.underlyingNetwork == null) {
            synchronized(lock) {
                if (this.run === run) run.exhaustionRecheckInFlight = false
            }
            Logs.w("[Auto selector] Every profile is failing, but this device has no network connection — keeping the current pool.")
            return
        }
        // This is only a provisional result: a live recheck below can recover a member without interrupting VPN.
        Logs.i("[Auto selector] Probe cycle marked every running profile unavailable; rechecking the current pool before rebuilding.")
        scope.launch(Dispatchers.IO) {
            try {
                if (current() !== run) return@launch
                // Watch failures can coincide with short uplink or remote-SOCKS resets. Ask the live core to
                // probe again first; if it has recovered, keep the TUN and existing connections in place.
                run.core.recheck()
                val deadline = System.currentTimeMillis() + EXHAUSTED_RECHECK_MS
                while (System.currentTimeMillis() < deadline) {
                    delay(1_000L)
                    if (current() !== run) return@launch
                    val sample = runCatching { run.core.sample() }.getOrNull() ?: continue
                    val usable = sample.members.any {
                        it.isUsable || it.state == AutoSelectorStatus.STATE_UNTESTED
                    }
                    if (usable && !sample.suspended && sample.phase != "starting") {
                        synchronized(lock) {
                            if (this@AutoSelectorRuntime.run === run) {
                                run.exhaustedSinceMs = 0L
                                run.exhaustionRecheckInFlight = false
                            }
                        }
                        Logs.i("[Auto selector] A member recovered during the recheck; keeping the VPN running.")
                        run.kick.trySend(Unit)
                        return@launch
                    }
                }
                if (current() !== run) return@launch
                Logs.w("[Auto selector] Recheck found no healthy member; rebuilding from the next best candidates.")
                post(R.string.autosel_notice_exhausted)
                val stale = AutoSelectorProfiles.load(run.build.selectorId)?.lastBuilt ?: run.build.memberIds
                withContext(Dispatchers.Main) { if (current() === run) rebuild(run, stale) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Logs.w(
                    "[Auto selector] Recheck before recovery failed: " +
                        AutoSelectorDiagnostics.errorCategory(e.readableMessage),
                )
                if (current() === run) {
                    val stale = AutoSelectorProfiles.load(run.build.selectorId)?.lastBuilt ?: run.build.memberIds
                    withContext(Dispatchers.Main) { if (current() === run) rebuild(run, stale) }
                }
            } finally {
                synchronized(lock) {
                    if (this@AutoSelectorRuntime.run === run) run.exhaustionRecheckInFlight = false
                }
            }
        }
    }

    /** rank_auto_selector with the "Measuring N profiles" state in the status and the service notification. */
    private suspend fun measure(service: BaseService.Interface, selectorId: Long, stale: Collection<Long>) {
        val name = withContext(Dispatchers.IO) { AutoSelectorProfiles.load(selectorId)?.displayName().orEmpty() }
            .ifEmpty { app.getString(R.string.autosel_title) }
        try {
            AutoSelectorProfiles.rank(selectorId, stale) { count ->
                synchronized(lock) { measuring = Measuring(selectorId, name, count) }
                publish()
                service.data.notification?.postNotificationTitle(
                    app.getString(R.string.autosel_notification_measuring, name, count)
                )
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Logs.w(e)
        } finally {
            val cleared = synchronized(lock) { measuring?.takeIf { it.selectorId == selectorId }?.also { measuring = null } }
            if (cleared != null) publish()
        }
    }

    private fun launchPending(block: suspend CoroutineScope.() -> Unit) {
        val job = scope.launch(Dispatchers.Main.immediate, CoroutineStart.LAZY, block)
        synchronized(lock) {
            pending?.cancel()
            pending = job
        }
        job.start()
    }

    /** The pending job takes itself out before it restarts, so the close it causes does not cancel it. */
    private suspend fun claim(): Boolean {
        val job = coroutineContext.job
        return synchronized(lock) { (pending === job).also { if (it) pending = null } }
    }

    private fun cancelPending() {
        synchronized(lock) {
            pending?.cancel()
            pending = null
        }
    }

    // ------------------------------------------------------------------------------------------------ monitor

    /** AutoSelectorMonitor::Loop: every 2 s, every 10 s while the screen is off. */
    private fun startMonitor(run: Run) {
        val job = scope.launch(Dispatchers.IO) {
            val screenOn = run.service.data.notification?.screenOn
            if (screenOn != null) launch { screenOn.drop(1).collect { if (it) run.kick.trySend(Unit) } }
            while (isActive) {
                val sample = try {
                    run.core.sample()
                } catch (e: Exception) {
                    Logs.w(e)
                    null
                }
                if (sample != null) onSample(run, sample)
                withTimeoutOrNull(if (screenOn?.value == false) POLL_SCREEN_OFF_MS else POLL_MS) { run.kick.receive() }
            }
        }
        val attached = synchronized(lock) {
            (this.run === run).also { if (it) run.monitor = job }
        }
        if (!attached) job.cancel()
    }

    /** AutoSelectorMonitor::poll after the read: the exhausted-pool rule and the PersistHealth schedule. */
    private fun onSample(run: Run, sample: AutoSelectorCore.Sample) {
        val now = System.currentTimeMillis()
        val idle = run.service.data.isDeviceIdle(run.core.box)
        var exhausted = false
        var persist = false
        var initialObservation = false
        var selectionChanged: Pair<String, String>? = null
        val probeDiagnostics = mutableListOf<AutoSelectorStatus.Member>()
        synchronized(lock) {
            if (this.run !== run) return
            val previousTag = run.lastObservedSelectedTag
            val previousSwitchMs = run.lastObservedSwitchMs
            initialObservation = previousTag == null
            if (previousTag != null && (previousTag != sample.selectedTag || previousSwitchMs != sample.lastSwitchMs)) {
                selectionChanged = previousTag to sample.selectedTag
                val next = sample.selectedTag
                if (previousTag.isNotBlank() && next.isNotBlank() && previousTag != next) {
                    fun label(tag: String) = run.names[run.build.members[tag]]?.takeIf { it.isNotBlank() }
                        ?.replace('\n', ' ')?.take(36) ?: tag.take(36)
                    val at = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.ROOT)
                        .format(java.util.Date(sample.lastSwitchMs.takeIf { it > 0 } ?: now))
                    val reason = when (sample.lastSwitchReason) {
                        "mobile latency policy" -> "качество мобильной связи"
                        "failover succeeded" -> "резерв после сбоя"
                        "cellular reserve priority" -> "приоритет резерва"
                        "best available" -> "лучший доступный узел"
                        "fallback: no qualified member" -> "нет проверенных узлов"
                        else -> "смена узла"
                    }
                    if (run.switches.size >= 5) run.switches.removeFirst()
                    run.switches.addLast("$at  ${label(previousTag)} → ${label(next)} · $reason")
                }
            }
            run.lastObservedSelectedTag = sample.selectedTag
            run.lastObservedSwitchMs = sample.lastSwitchMs
            if (!sample.suspended && run.cellular == WdttPlusNetworkPolicy.isCellularDefault()) {
                val history = app.getSharedPreferences("recent_routes_${run.cellular}", 0).edit()
                for (member in sample.members) {
                    val id = run.build.members[member.tag] ?: continue
                    val measuredAt = member.successfulProbeSeconds
                    if (member.isDead) history.remove("time$id").remove("ms$id")
                    else if (measuredAt != null &&
                        run.sample?.members?.firstOrNull { it.tag == member.tag }?.lastProbeMs != member.lastProbeMs) {
                        history.putLong("time$id", measuredAt).putInt("ms$id", member.averageMs)
                    }
                }
                history.apply()
            }
            run.sample = sample
            for (member in sample.members) {
                val signature = listOf(
                    member.state, member.selected, member.qualified, member.probes, member.failures,
                    member.dialFail, member.dialTotal, member.lastProbeMs, member.lastError,
                ).joinToString("|")
                if (run.lastProbeDiagnostics.put(member.tag, signature) != signature) {
                    probeDiagnostics += member
                }
            }
            // "untested" counts as usable: it has not failed, only not been reached.
            val usable = sample.members.count { it.isUsable || it.state == AutoSelectorStatus.STATE_UNTESTED }
            // A suspended core (dropped Wi-Fi) or device-idle sample must never count as an exhausted pool.
            val everythingDead = usable == 0 && sample.membersProbed > 0 && !sample.suspended && !idle &&
                sample.phase != "starting"
            if (!everythingDead) {
                run.exhaustedSinceMs = 0
            } else if (run.exhaustedSinceMs == 0L) {
                run.exhaustedSinceMs = now
            }
            if (!run.exhaustionRecheckInFlight && run.exhaustedSinceMs != 0L && now - run.exhaustedSinceMs >= EXHAUSTED_GRACE_MS) {
                if (lastRebuildRequestMs == 0L || now - lastRebuildRequestMs >= rebuildBackoffS * 1000L) {
                    lastRebuildRequestMs = now
                    rebuildBackoffS = if (rebuildBackoffS == 0) REBUILD_BACKOFF_MIN_S
                    else minOf(rebuildBackoffS * 2, REBUILD_BACKOFF_MAX_S)
                    run.exhaustedSinceMs = 0
                    run.exhaustionRecheckInFlight = true
                    exhausted = true
                }
            }
            if (usable > 0) rebuildBackoffS = 0
            persist = now - run.lastHealthPersistMs >= HEALTH_PERSIST_MS
        }
        selectionChanged?.let { (previous, selected) ->
            Logs.i(
                "[Auto selector] Selection changed: ${AutoSelectorDiagnostics.memberLabel(previous)} -> " +
                    "${AutoSelectorDiagnostics.memberLabel(selected)}; " +
                    "reason=${sample.lastSwitchReason.ifEmpty { "unspecified" }}",
            )
        }
        if (initialObservation) {
            Logs.i(
                "[Auto selector] Initial route state: phase=${sample.phase}, " +
                    "selected=${sample.selectedTag.takeIf(String::isNotBlank)?.let(AutoSelectorDiagnostics::memberLabel) ?: "none"}, " +
                    "pinned=${sample.pinnedTag.takeIf(String::isNotBlank)?.let(AutoSelectorDiagnostics::memberLabel) ?: "automatic"}, " +
                    "reason=${sample.lastSwitchReason.ifEmpty { "none" }}.",
            )
        }
        for (member in probeDiagnostics) {
            val error = member.lastError.takeIf { it.isNotBlank() }
                ?.let(AutoSelectorDiagnostics::errorCategory) ?: "none"
            Logs.i(
                "[Auto selector] Probe: ${AutoSelectorDiagnostics.memberLabel(member.tag)}; " +
                    "state=${member.state}, selected=${member.selected}, " +
                    "qualified=${member.qualified}, probes=${member.probes}, failures=${member.failures}, " +
                    "dial=${member.dialFail}/${member.dialTotal}, avg=${member.averageMs}ms, " +
                    "error=$error",
            )
        }
        stabilizeCellularPin(run, sample, initialObservation, selectionChanged != null)
        // Nothing shows it while the screen is off, and a frozen UI process would only pile the callbacks up; the
        // screen coming on polls and publishes at once.
        if (run.service.data.notification?.screenOn?.value != false) publish()
        if (persist) persistHealth(run)
        if (exhausted) onExhausted(run)
    }

    /** Anchor a confirmed cellular failover, then restore WDTT after its health is confirmed again. */
    private fun stabilizeCellularPin(
        run: Run,
        sample: AutoSelectorCore.Sample,
        initialObservation: Boolean,
        selectionChanged: Boolean,
    ) {
        val wdttTag = run.preferredWdttTag ?: return
        val wdtt = sample.members.firstOrNull { it.tag == wdttTag } ?: return
        val recovered = run.wdttRecovery.observe(
            wdtt.lastProbeMs, wdtt.lastOkMs, sample.lastSwitchMs, wdtt.state, sample.suspended,
        )
        if (sample.suspended) return
        val pinned = sample.members.firstOrNull { it.tag == sample.pinnedTag }
        val selected = sample.members.firstOrNull { it.tag == sample.selectedTag }
        val target = WdttPlusNetworkPolicy.cellularPinTarget(
            phase = sample.phase,
            selectedTag = sample.selectedTag,
            pinnedTag = sample.pinnedTag,
            wdttTag = wdttTag,
            wdttState = wdtt.state,
            pinnedState = pinned?.state.orEmpty(),
            selectedState = selected?.state.orEmpty(),
            selectedQualified = selected?.qualified == true,
            wdttRecoveryConfirmed = recovered,
            allowInitialWdttPin = initialObservation && sample.lastSwitchReason != "failover succeeded",
            // lastSwitchReason is the core's *last* reason and remains set after the event.
            // Only treat it as a fresh failover when this sample observed a new selection event;
            // otherwise an unrelated "best available" choice can be pinned as a failover target.
            stabilizeSelectedAfterFailover = selectionChanged && sample.lastSwitchReason == "failover succeeded",
        ) ?: return
        val now = System.currentTimeMillis()
        val shouldSelect = synchronized(lock) {
            if (this.run !== run || run.preferredSelectInFlight || now - run.lastPreferredSelectMs < 5_000L) {
                false
            } else {
                run.preferredSelectInFlight = true
                run.lastPreferredSelectMs = now
                true
            }
        }
        if (!shouldSelect) return
        scope.launch(Dispatchers.IO) {
            try {
                // Keep all normal members: the selector can still fail over from this anchor if it dies.
                run.core.select(target)
                val reason = if (target == wdttTag) "WDTT cellular preference" else "cellular failover stabilized"
                Logs.i("[Auto selector] Pinned ${AutoSelectorDiagnostics.memberLabel(target)} ($reason).")
            } catch (e: Exception) {
                Logs.w(
                    "[Auto selector] Could not stabilize cellular route on " +
                        "${AutoSelectorDiagnostics.memberLabel(target)}: ${AutoSelectorDiagnostics.errorCategory(e.readableMessage)}",
                )
            } finally {
                synchronized(lock) { run.preferredSelectInFlight = false }
                run.kick.trySend(Unit)
            }
        }
    }

    /** AutoSelectorMonitor::PersistHealth of the last sample. */
    private fun persistHealth(run: Run) {
        val members = synchronized(lock) {
            val sample = run.sample ?: return
            // A suspended core believes the local network is down, so nothing it reports describes the servers.
            if (sample.suspended) return
            run.lastHealthPersistMs = System.currentTimeMillis()
            sample.members
        }
        scope.launch(Dispatchers.IO) { AutoSelectorProfiles.saveHealth(run.build.members, members) }
    }

    // ------------------------------------------------------------------------------------------------ status

    private fun current(): Run? = synchronized(lock) { run }

    private fun post(@StringRes text: Int) = post(app.getString(text))

    private fun post(text: String) {
        synchronized(lock) {
            notice = text
            noticeAtMs = System.currentTimeMillis()
        }
        publish()
    }

    /** Sends the status without its member table to every callback when it changed. */
    private fun publish() {
        val update = synchronized(lock) {
            val json = compose(false).toJson()
            if (json == sentJson) return
            sentJson = json
            val binder = service?.data?.binder ?: return
            binder to json
        }
        updates.trySend(update)
    }

    /** AutoSelectorView of the running build (the member table only [withMembers]), or of the selector being measured. */
    private fun compose(withMembers: Boolean): AutoSelectorStatus {
        val run = run
        val measuring = measuring
        var status = AutoSelectorStatus(notice = notice, noticeAtMs = noticeAtMs)
        if (run != null) {
            val sample = run.sample
            val ids = run.build.members
            val selectedId = sample?.selectedTag?.let(ids::get) ?: -1L
            status = status.copy(
                phase = AutoSelectorStatus.PHASE_RUNNING,
                selectorId = run.build.selectorId,
                selectorName = run.selectorName,
                // AutoSelectorMonitor::SetBuild: "starting" until the first poll.
                corePhase = sample?.phase ?: "starting",
                selectedId = selectedId,
                selectedAverageMs = sample?.members?.firstOrNull {
                    it.tag == sample.selectedTag && it.isUsable && it.lastError.isBlank()
                }?.averageMs ?: 0,
                selectedName = run.names[selectedId].orEmpty().ifEmpty { sample?.selectedTag.orEmpty() },
                pinnedId = sample?.pinnedTag?.let(ids::get) ?: -1L,
                lastSwitchMs = sample?.lastSwitchMs ?: 0,
                switchHistory = run.switches.toList(),
                mobileReport = if (run.cellular && sample != null && run.build.cellularPrimaryId != null) {
                    val primary = run.build.cellularPrimaryId
                    val reserves = run.build.cellularReserveIds
                    sample.members.filter { ids[it.tag] == primary || ids[it.tag] in reserves }
                        .sortedByDescending { it.selected }.take(3).joinToString("\n") {
                            it.mobileLine(if (ids[it.tag] == primary) "WDTT Plus" else "MRTT")
                        }
                } else "",
                lastSwitchReason = sample?.lastSwitchReason.orEmpty(),
                membersTotal = ids.size,
                suspended = sample?.suspended == true,
                membersProbed = sample?.membersProbed ?: 0,
                membersAlive = sample?.membersAlive ?: 0,
                membersQualified = sample?.membersQualified ?: 0,
                membersCooldown = sample?.membersCooldown ?: 0,
                probesInFlight = sample?.probesInFlight ?: 0,
                roundsCompleted = sample?.roundsCompleted ?: 0,
                lastRoundMs = sample?.lastRoundMs ?: 0,
                nextRoundMs = sample?.nextRoundMs ?: 0,
                balance = sample?.balance == true,
                exhaustedSinceMs = run.exhaustedSinceMs,
                members = if (withMembers && sample != null) {
                    sample.members.mapNotNull { member ->
                        ids[member.tag]?.let { id -> member.copy(id = id, name = run.names[id].orEmpty()) }
                    }
                } else {
                    emptyList()
                },
            )
        }
        if (measuring != null) {
            if (run == null || run.build.selectorId != measuring.selectorId) {
                status = AutoSelectorStatus(
                    selectorId = measuring.selectorId,
                    selectorName = measuring.selectorName,
                    notice = notice,
                    noticeAtMs = noticeAtMs,
                )
            }
            status = status.copy(phase = AutoSelectorStatus.PHASE_MEASURING, measuring = measuring.count)
        }
        return status
    }
}
