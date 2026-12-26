package app.qthrone.mobile.bg.test

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.coroutineContext
import kotlin.coroutines.resume

internal class ProbeDeadlineExceeded : IllegalStateException("HTTP test timed out")

// Allow a request and its response to straddle two HTTP probe intervals.
internal class MrttTrafficWindow {
    private val samples = java.util.ArrayDeque<Pair<Long, Pair<Long, Long>>>()
    fun reset() = samples.clear()

    fun sample(totals: Pair<Long, Long>?, now: Long): Boolean {
        if (totals == null) {
            reset()
            return false
        }
        samples.peekLast()?.let { (time, last) ->
            if (now < time || totals.first < last.first || totals.second < last.second) reset()
        }
        while (samples.isNotEmpty() && now - samples.first.first > 15_000L) samples.removeFirst()
        val baseline = samples.peekFirst()?.second
        // A quiet tunnel can carry several small exchanges without a 32 KiB burst.
        // Require independent bidirectional deltas, including a fresh final tick.
        val received = mrttPayloadReceived(baseline, totals) ||
            (baseline != null && samples.peekLast().second.first < totals.first &&
                samples.any { (time, middle) ->
                    now - time >= 2000L &&
                        middle.first - baseline.first >= 4096L && middle.second - baseline.second >= 512L &&
                        totals.first - middle.first >= 4096L && totals.second - middle.second >= 512L
                })
        samples.addLast(now to totals)
        return received
    }
}

// Require payload well beyond a handshake or a DNS reply.
internal fun mrttPayloadReceived(before: Pair<Long, Long>?, after: Pair<Long, Long>?): Boolean =
    before != null && after != null &&
        after.first - before.first >= 32768L && after.second - before.second >= 512L

// Only extend the deadline. Partial traffic cannot by itself mark the VPN connected.
internal suspend fun confirmMrttHandover(
    uplink: StateFlow<Long>,
    totals: suspend () -> Pair<Long, Long>?,
    timeoutMs: Long = 21_000L,
    check: suspend () -> Unit,
): Boolean = coroutineScope {
    val generation = uplink.value
    val before = totals()
    val pending = async { check() }
    try {
        if (withTimeoutOrNull(timeoutMs) { pending.await() } != null) return@coroutineScope true
        val after = totals()
        if (before == null || after == null || generation != uplink.value ||
            after.first - before.first < 4096L || after.second - before.second < 512L
        ) return@coroutineScope false
        withTimeoutOrNull(timeoutMs) { pending.await() } != null
    } finally {
        pending.cancel()
    }
}

// Keep sampling during a slow HTTP request and during its backoff. Each child
// owns its own state. Losing probes are cancelled before the service continues.
internal suspend fun awaitMrttRoute(
    uplink: StateFlow<Long>,
    totals: suspend () -> Pair<Long, Long>?,
    now: () -> Long,
    http: suspend () -> Unit,
): Boolean = coroutineScope {
    val traffic = async {
        val window = MrttTrafficWindow()
        var generation = uplink.value
        while (true) {
            val before = uplink.value
            if (generation != before) window.reset()
            generation = before
            val sample = totals()
            if (before == uplink.value && window.sample(sample, now())) break
            delay(1000L)
        }
    }
    val request = async { http() }
    try {
        select<Boolean> {
            traffic.onAwait { true }
            request.onAwait { false }
        }
    } finally {
        traffic.cancel()
        request.cancel()
    }
}

// Cancel only the stale request, even when its native callback never arrives.
private suspend fun probeOnUplink(uplink: StateFlow<Long>, expected: Long, probe: suspend () -> Boolean) =
    coroutineScope {
        if (uplink.value != expected) return@coroutineScope false
        val pending = async(start = CoroutineStart.UNDISPATCHED) { probe() }
        if (pending.isCompleted) return@coroutineScope pending.await()
        val changed = async { uplink.first { it != expected } }
        try {
            select<Boolean> {
                changed.onAwait { false }
                pending.onAwait { it }
            }
        } finally {
            pending.cancel()
            changed.cancel()
        }
    }

internal fun mrttProbeCategory(result: ProbeResult): String {
    val error = result.error.lowercase()
    return when {
        result.connectOnly -> "connect_only"
        !result.measured -> "unmeasured"
        error.isEmpty() && result.latency >= 0 -> "ok"
        "no such host" in error || "lookup " in error -> "dns"
        "deadline" in error || "timeout" in error -> "timeout"
        "certificate" in error || "tls" in error -> "tls"
        "reset" in error -> "reset"
        "refused" in error -> "refused"
        "canceled" in error || "cancelled" in error -> "cancelled"
        else -> "other"
    }
}

// Keep the TUN in place during an outage. Retry only the existing proxy, never the VK login.
internal suspend fun awaitMrttTraffic(
    pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    confirm: Boolean = false,
    handover: Boolean = false,
    payload: suspend () -> Boolean = { false },
    uplink: StateFlow<Long>? = null,
    reset: suspend () -> Unit = {},
    nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    probe: suspend () -> Boolean,
) {
    var backoff = 1000L
    var previousSuccess = false
    var generation = uplink?.value
    var recoveryStart = nowMs()
    while (true) {
        coroutineContext.ensureActive()
        val current = uplink?.value
        if (generation != current) {
            generation = current
            recoveryStart = nowMs()
            previousSuccess = false
            backoff = 1000L
            reset()
        }
        val started = nowMs()
        val ready = try {
            if (uplink == null || current == null) probe() else probeOnUplink(uplink, current, probe)
        } catch (_: ProbeDeadlineExceeded) { false }
        if (generation != uplink?.value) continue
        val received = payload()
        if (generation != uplink?.value) continue
        if (received) return
        if (ready && (!confirm || previousSuccess)) return
        previousSuccess = ready
        if (ready) backoff = 1000L
        // The retry interval includes time spent waiting for a slow response.
        // Leave fast failures on the existing schedule and space confirmations apart.
        val finished = nowMs()
        val elapsed = (finished - started).coerceAtLeast(0L)
        // A native worker may have reconnected while the HTTP request was stalled.
        // During initial recovery sample at least once per 8 s after slow failures.
        val interval = if (confirm && elapsed >= 1000L && finished - recoveryStart < 120_000L)
            backoff.coerceAtMost(8000L) else backoff
        val wait = when {
            ready -> 1500L
            // Do not sleep through the handover deadline after fast failures.
            handover && confirm && finished - recoveryStart < 21_000L ->
                (interval.coerceAtMost(4000L) - elapsed).coerceAtLeast(250L)
            elapsed < 250L -> backoff
            else -> (interval - elapsed).coerceAtLeast(250L)
        }
        if (uplink == null) pause(wait)
        else withTimeoutOrNull(wait) { uplink.first { it != generation } }
        if (!ready) backoff = (backoff * 2).coerceAtMost(30000L)
    }
}

internal fun mrttCheckUrl(target: String, retry: Boolean): String =
    if (retry && target == "http://www.google.com/generate_204") "https://www.google.com/generate_204" else target

// Confirm a working endpoint on the same protocol. Only failures warrant a switch.
internal class MrttReadinessProbe {
    private var attempt = 0
    private var firstRequest = true
    fun reset() {
        attempt = 0
        firstRequest = true
    }

    // On handover a stale HTTP path can block the first HTTPS retry for 5 s.
    // Keep the full budget for confirmation, subsequent attempts and custom targets.
    fun nextTimeoutMs(target: String, handover: Boolean): Int {
        val quick = handover && firstRequest && target == "http://www.google.com/generate_204"
        firstRequest = false
        return if (quick) 2000 else 5000
    }

    suspend fun check(target: String, probe: suspend (String) -> Boolean): Boolean {
        // Both HTTP and HTTPS on the default host can stall on the same route.
        // Never send a custom probe to a third party.
        val standard = target == "http://www.google.com/generate_204"
        val url = when {
            !standard -> target
            attempt == 2 -> "https://connectivitycheck.gstatic.com/generate_204"
            else -> mrttCheckUrl(target, attempt == 1)
        }
        val ok = try { probe(url) } catch (_: ProbeDeadlineExceeded) { false }
        if (!standard) reset() else if (!ok) attempt = (attempt + 1) % 3
        return ok
    }
}

internal suspend fun measureMrttTraffic(
    pause: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    probe: suspend (retry: Boolean) -> ProbeResult,
): Int {
    val started = nowMs()
    // MRTT 2.6 declares a silent stream dead after 15s. Allow its replacement
    // to register before the final request. Do not penalize a successful retry.
    repeat(3) { attempt ->
        if (attempt == 1) pause(1000L)
        if (attempt == 2) {
            val remaining = 17_000L - (nowMs() - started)
            if (remaining > 0) pause(remaining)
        }
        coroutineContext.ensureActive()
        val result = try { probe(attempt > 0) } catch (e: ProbeDeadlineExceeded) {
            if (attempt == 2) throw e
            null
        }
        if (result != null) {
            if (result.error.isEmpty() && result.latency >= 0 && !result.connectOnly && result.measured)
                return result.latency
            if (attempt == 2 || !result.measured) error(result.error.ifBlank { "No HTTP response" })
        }
    }
    error("No HTTP response")
}

/** A missing core callback cannot hold the sweep forever. Cancellation belongs to this probe only. */
internal suspend fun awaitScopedUrlProbe(timeoutMs: Long, start: (done: () -> Unit) -> AutoCloseable) {
    var task: AutoCloseable? = null
    try {
        withTimeout(timeoutMs) {
            suspendCancellableCoroutine<Unit> { continuation ->
                val done = AtomicBoolean()
                val handle = start {
                    if (done.compareAndSet(false, true) && continuation.isActive) continuation.resume(Unit)
                }
                val closed = AtomicBoolean()
                task = AutoCloseable { if (closed.compareAndSet(false, true)) handle.close() }
                continuation.invokeOnCancellation { task?.close() }
            }
        }
    } catch (error: TimeoutCancellationException) {
        coroutineContext.ensureActive()
        throw ProbeDeadlineExceeded()
    } finally {
        task?.close()
    }
}

internal fun urlProbeBudgetMs(profiles: Int, concurrency: Int, timeoutMs: Int): Long {
    val parallel = if (concurrency <= 0 || concurrency >= 500) 100 else concurrency
    val rounds = (profiles.coerceAtLeast(1).toLong() + parallel - 1) / parallel
    // Two HTTP requests plus tunnel handshake allowance; box setup/cleanup gets its own margin.
    return 30_000L + rounds * (2L * timeoutMs.coerceAtLeast(3_000) + 15_000L)
}
