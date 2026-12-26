package app.qthrone.mobile.bg.test

import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class ScopedUrlProbeTest {
    @Test fun graceKeepsTheSameProbeButNeverConfirmsPartialTraffic(): Unit = runBlocking {
        val uplink = kotlinx.coroutines.flow.MutableStateFlow(0L)
        suspend fun run(rx: Long, tx: Long, changed: Boolean = false, finish: Boolean = true): Boolean {
            var samples = 0
            var starts = 0
            val signal = CompletableDeferred<Unit>()
            val ok = confirmMrttHandover(uplink, totals = {
                if (++samples == 1) 0L to 0L else {
                    if (changed) uplink.value++
                    if (finish) signal.complete(Unit)
                    rx to tx
                }
            }, timeoutMs = 100L) { starts++; signal.await() }
            assertEquals(1, starts)
            return ok
        }
        assertTrue(run(8192L, 1024L))
        assertFalse(run(8192L, 0L))
        assertFalse(run(0L, 1024L))
        assertFalse(run(8192L, 1024L, changed = true))
        assertFalse(run(8192L, 1024L, finish = false))
    }

    @Test fun livePayloadCancelsHungHttpAndDiscardsOldNetworkBytes(): Unit = runBlocking {
        val uplink = kotlinx.coroutines.flow.MutableStateFlow(0L)
        var samples = 0
        var cancelled = false
        val payload = withTimeout(5000L) {
            awaitMrttRoute(uplink, totals = {
                ++samples * 40000L to samples * 1024L
            }, now = { samples * 1000L }) {
                uplink.value++
                try { awaitCancellation() } finally { cancelled = true }
            }
        }
        assertTrue(payload)
        assertTrue(cancelled)
        assertEquals(3, samples)
    }

    @Test fun httpCanFinishWithTrafficAccountingUnavailable(): Unit = runBlocking {
        val uplink = kotlinx.coroutines.flow.MutableStateFlow(0L)
        assertFalse(withTimeout(2000L) {
            awaitMrttRoute(uplink, totals = { null }, now = { 0L }) {}
        })
    }

    @Test fun quietRouteNeedsTwoIndependentExchangesWithinOneWindow() {
        val window = MrttTrafficWindow()
        assertFalse(window.sample(0L to 0L, 0L))
        assertFalse(window.sample(12000L to 2000L, 1000L))
        assertFalse(window.sample(12000L to 2000L, 4000L))
        assertFalse(window.sample(18000L to 2000L, 5000L))
        assertTrue(window.sample(19000L to 3000L, 6000L))
        window.reset()
        assertFalse(window.sample(19000L to 3000L, 7000L))
        assertFalse(window.sample(25000L to 4000L, 8000L))
        assertFalse(window.sample(31000L to 5000L, 9000L))
        assertFalse(window.sample(37000L to 6000L, 25000L))
    }

    @Test fun splitRequestAndResponseMustBelongToOneFreshWindow() {
        val window = MrttTrafficWindow()
        assertFalse(window.sample(0L to 0L, 0L))
        assertFalse(window.sample(100L to 1024L, 5000L))
        assertTrue(window.sample(40000L to 1024L, 11000L))
        // The first sample expires, but the last two are only five seconds apart.
        assertTrue(window.sample(80000L to 2048L, 16000L))
        assertFalse(window.sample(0L to 0L, 17000L))
        assertFalse(window.sample(10L to 1024L, 18000L))
        assertFalse(window.sample(null, 19000L))
        assertFalse(window.sample(50000L to 1024L, 20000L))
        assertFalse(window.sample(100000L to 2048L, 35001L))
        window.reset()
        assertFalse(window.sample(150000L to 4096L, 36000L))
    }

    @Test fun onlyFirstDefaultProbeOnNewUplinkUsesShortBudget() {
        val probe = MrttReadinessProbe()
        val target = "http://www.google.com/generate_204"
        assertEquals(5000, probe.nextTimeoutMs(target, false))
        probe.reset()
        assertEquals(5000, probe.nextTimeoutMs("https://check.invalid/", true))
        probe.reset()
        assertEquals(2000, probe.nextTimeoutMs(target, true))
        repeat(4) { assertEquals(5000, probe.nextTimeoutMs(target, true)) }
        probe.reset()
        assertEquals(2000, probe.nextTimeoutMs(target, true))
    }

    @Test fun failoverConfirmsSameHostAndRespectsCustomUrl(): Unit = runBlocking {
        val probe = MrttReadinessProbe()
        val target = "http://www.google.com/generate_204"
        val backup = "https://connectivitycheck.gstatic.com/generate_204"
        val urls = mutableListOf<String>()
        repeat(4) { probe.check(target) { urls.add(it); it == backup } }
        assertEquals(listOf(target, mrttCheckUrl(target, true), backup, backup), urls)
        probe.reset()
        assertFalse(probe.check(target) { assertEquals(target, it); false })
        val custom = "https://example.invalid/check"
        repeat(4) { assertFalse(probe.check(custom) { assertEquals(custom, it); false }) }
    }

    @Test fun confirmOnWorkingProtocolEvenWhenOtherProtocolFails(): Unit = runBlocking {
        val target = "http://www.google.com/generate_204"
        for (httpsOnly in listOf(false, true)) {
            val readiness = MrttReadinessProbe()
            val attempts = mutableListOf<Boolean>()
            awaitMrttTraffic(pause = {}, confirm = true) {
                readiness.check(target) {
                    val https = it.startsWith("https:")
                    attempts.add(https)
                    check(attempts.size <= 3)
                    if (httpsOnly && !https) throw ProbeDeadlineExceeded()
                    https == httpsOnly
                }
            }
            assertEquals(if (httpsOnly) listOf(false, true, true) else listOf(false, false), attempts)
            readiness.reset()
            assertFalse(readiness.check(target) { assertEquals(target, it); false })
            assertTrue(readiness.check(target) { it.startsWith("https:") })
        }
    }

    @Test fun restoredUplinkWakesRetryAndRequiresFreshEvidence(): Unit = runBlocking {
        val uplink = kotlinx.coroutines.flow.MutableStateFlow(0L)
        var probes = 0
        var resets = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitMrttTraffic(confirm = true, uplink = uplink, reset = { resets++ },
                payload = { probes == 3 }) {
                probes++
                true
            }
        }
        assertEquals(1, probes)
        uplink.value++
        yield()
        assertEquals(2, probes)
        assertTrue(job.isActive)
        uplink.value++
        withTimeout(900L) { job.join() }
        assertEquals(2, resets)
        assertEquals(3, probes)
    }

    @Test fun responseFromOldNetworkDoesNotConfirmNewNetwork(): Unit = runBlocking {
        val uplink = kotlinx.coroutines.flow.MutableStateFlow(0L)
        var probes = 0
        var samples = 0
        awaitMrttTraffic(uplink = uplink, payload = { samples++; true }) {
            if (++probes == 1) uplink.value++
            true
        }
        assertEquals(2, probes)
        assertEquals(1, samples)
    }

    @Test fun onlyFreshBidirectionalPayloadConfirmsTheProxy(): Unit = runBlocking {
        val before = 100000L to 5000L
        assertFalse(mrttPayloadReceived(null, before))
        assertFalse(mrttPayloadReceived(before, before))
        assertFalse(mrttPayloadReceived(before, 200000L to 5000L))
        assertFalse(mrttPayloadReceived(before, 100300L to 9000L))
        assertFalse(mrttPayloadReceived(before, 0L to 0L))
        awaitMrttTraffic(pause = { fail("Active proxy should not be restarted") },
            confirm = true, payload = { mrttPayloadReceived(before, 140000L to 6000L) }) {
            throw ProbeDeadlineExceeded()
        }
    }

    @Test fun onlyDefaultProbeCanChangeProtocol() {
        val default = "http://www.google.com/generate_204"
        assertEquals(default, mrttCheckUrl(default, false))
        assertEquals("https://www.google.com/generate_204", mrttCheckUrl(default, true))
        val custom = "http://check.invalid/status"
        assertEquals(custom, mrttCheckUrl(custom, true))
    }

    @Test fun handoverNeedsTwoConsecutiveResponses(): Unit = runBlocking {
        val results = listOf(true, false, true, true).iterator()
        awaitMrttTraffic({}, confirm = true) { results.next() }
        assertFalse(results.hasNext())
    }

    @Test fun diagnosticWaitsForSilentStreamReplacement(): Unit = runBlocking {
        var clock = 0L
        val starts = mutableListOf<Long>()
        val latency = measureMrttTraffic({ clock += it }, { clock }) {
            starts.add(clock)
            if (clock < 15000) {
                clock += 5000
                throw ProbeDeadlineExceeded()
            }
            ProbeResult(0, latency = 331)
        }
        assertEquals(listOf(0L, 6000L, 17000L), starts)
        assertEquals(331, latency)
    }

    @Test fun diagnosticAbortsOnNetworkChange(): Unit = runBlocking {
        var calls = 0
        val failure = runCatching {
            measureMrttTraffic({}) { calls++; error("Network changed") }
        }.exceptionOrNull()
        assertEquals("Network changed", failure?.message)
        assertEquals(1, calls)
    }

    @Test fun diagnosticStopsOnSuccessAndReportsRealLatency(): Unit = runBlocking {
        var calls = 0
        val latency = measureMrttTraffic({}) { retry ->
            assertEquals(calls > 0, retry)
            if (++calls == 1) ProbeResult(0, error = "code=5") else ProbeResult(0, latency = 192)
        }
        assertEquals(192, latency)
        assertEquals(2, calls)
        calls = 0
        val failure = runCatching {
            measureMrttTraffic({}) { calls++; ProbeResult(0, error = "code=5") }
        }.exceptionOrNull()
        assertEquals("code=5", failure?.message)
        assertEquals(3, calls)
    }

    @Test fun fastHandoverFailuresCannotSleepThroughRecovery(): Unit = runBlocking {
        var clock = 0L
        val starts = mutableListOf<Long>()
        awaitMrttTraffic(pause = { clock += it }, confirm = true, handover = true, nowMs = { clock }) {
            starts.add(clock)
            clock >= 16_000L
        }
        assertEquals(listOf(0L, 1000L, 3000L, 7000L, 11000L, 15000L, 19000L, 20500L), starts)
    }

    @Test fun handoverReturnsToOrdinaryBackoffAfterDeadline(): Unit = runBlocking {
        var clock = 0L
        val waits = mutableListOf<Long>()
        awaitMrttTraffic(pause = { waits.add(it); clock += it }, confirm = true, handover = true, nowMs = { clock }) {
            clock >= 24000L
        }
        assertEquals(listOf(1000L, 2000L, 4000L, 4000L, 4000L, 4000L, 4000L, 30000L, 1500L), waits)
    }

    @Test fun slowRecoveryChecksStayFrequentOnlyDuringTheFirstTwoMinutes(): Unit = runBlocking {
        var clock = 0L
        val waits = mutableListOf<Long>()
        var attempts = 0
        awaitMrttTraffic(pause = {
            waits.add(it)
            clock = if (attempts == 7) 120_000L else clock + it
        }, confirm = true, nowMs = { clock }) {
            clock += 5000L
            ++attempts > 8
        }
        assertEquals(listOf(250L, 250L, 250L, 3000L, 3000L, 3000L, 3000L, 25000L, 1500L), waits)
    }

    @Test fun slowFailuresConsumeRetryBudgetButConfirmationsStaySpaced(): Unit = runBlocking {
        var clock = 0L
        var attempts = 0
        val waits = mutableListOf<Long>()
        awaitMrttTraffic(pause = { waits.add(it) }, confirm = true, nowMs = { clock }) {
            clock += 5000L
            ++attempts > 4
        }
        assertEquals(listOf(250L, 250L, 250L, 3000L, 1500L), waits)
    }

    @Test fun networkChangeCancelsOutstandingNativeRequest(): Unit = runBlocking {
        val network = kotlinx.coroutines.flow.MutableStateFlow(1L)
        var cancelled = false
        var attempts = 0
        withTimeout(2000L) {
            awaitMrttTraffic(uplink = network) {
                if (++attempts == 1) {
                    network.value++
                    try { awaitCancellation() } finally { cancelled = true }
                }
                true
            }
        }
        assertTrue(cancelled)
        assertEquals(2, attempts)
    }

    @Test fun readinessCategoriesNeverIncludeRawErrors() {
        assertEquals("timeout", mrttProbeCategory(ProbeResult(1, error = "i/o timeout for private.invalid")))
        assertEquals("other", mrttProbeCategory(ProbeResult(1, error = "private.invalid")))
        assertEquals("connect_only", mrttProbeCategory(ProbeResult(1, connectOnly = true)))
        assertEquals("ok", mrttProbeCategory(ProbeResult(1, latency = 123)))
    }

    @Test fun mrttWaitsForTrafficAndCapsBackoff(): Unit = runBlocking {
        val waits = mutableListOf<Long>()
        var attempts = 0
        awaitMrttTraffic({ waits.add(it) }) {
            if (++attempts == 1) throw ProbeDeadlineExceeded()
            attempts == 8
        }
        assertEquals(listOf(1000L,2000L,4000L,8000L,16000L,30000L,30000L), waits)
        assertTrue("mrtt" in UrlTestRunner.NATIVE_TYPES)
    }

    @Test fun mrttStopCancelsRetries(): Unit = runBlocking {
        var count = 0
        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            awaitMrttTraffic { count++; false }
        }
        job.cancelAndJoin()
        assertEquals(1, count)
    }

    @Test fun missingCallbackTimesOutOnlyItsOwnProbeAndAllowsRepeats(): Unit = runBlocking {
        var closed = 0
        val neighbour = CompletableDeferred<Unit>()
        val job = launch { neighbour.await() }
        val failure = runCatching {
            awaitScopedUrlProbe(100) { AutoCloseable { closed++ } }
        }.exceptionOrNull()
        assertTrue(failure is ProbeDeadlineExceeded)
        assertTrue(job.isActive)
        assertTrue(currentCoroutineContext().isActive)
        assertTrue(closed > 0)
        repeat(50) {
            awaitScopedUrlProbe(1000) { done -> done(); AutoCloseable {} }
        }
        neighbour.complete(Unit); job.join()
    }

    @Test fun userCancellationIsPreservedAndClosesTheTask(): Unit = runBlocking {
        val started = CompletableDeferred<Unit>()
        var closed = false
        val job = launch {
            awaitScopedUrlProbe(5000) { started.complete(Unit); AutoCloseable { closed = true } }
            fail("Cancelled test continued")
        }
        started.await(); job.cancelAndJoin()
        assertTrue(closed)
        assertTrue(job.isCancelled)
    }

    @Test fun allNativeSlotsWaitingForCaptchaDoNotBlockOrdinaryProfiles(): Unit = runBlocking {
        val lanes = ProbeLanes(3)
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var count = 0
        val jobs = (1..3).map { launch {
            lanes.run(true) { if (++count == 3) started.complete(Unit); release.await() }
        } }
        started.await()
        assertEquals(123, withTimeout(1000) { lanes.run(false) { 123 } })
        assertTrue(jobs.all { it.isActive })
        release.complete(Unit); jobs.forEach { it.join() }
    }

    @Test fun sameDeviceVariantsQueueWithoutTakingUnrelatedDeviceSlots(): Unit = runBlocking {
        val first = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val unrelated = CompletableDeferred<Unit>()
        var overlapping = false
        var firstActive = false
        val sweep = launch {
            runIndependentProbes(listOf(1,2,3), 2, { false }, { if (it < 3) "device-a" else "device-b" }) { id ->
                when (id) {
                    1 -> { firstActive = true; first.complete(Unit); release.await(); firstActive = false }
                    2 -> { if (firstActive) overlapping = true }
                    3 -> unrelated.complete(Unit)
                }
            }
        }
        first.await(); withTimeout(1000) { unrelated.await() }
        assertFalse(overlapping)
        release.complete(Unit); sweep.join()
        assertFalse(overlapping)
    }

    @Test fun watchdogIncludesBothRequestsAndConcurrencyRounds() {
        assertEquals(75000L, urlProbeBudgetMs(1, 3, 15000))
        assertEquals(120000L, urlProbeBudgetMs(4, 3, 15000))
        assertEquals(51000L, urlProbeBudgetMs(100, 0, 3000))
    }
}
