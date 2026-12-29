package app.qthrone.mobile.bg.carrier

import org.junit.Assert.*
import org.junit.Test

class NativeSessionPolicyTest {
    @Test fun teamsDiagnosticsOnlyExposeKnownRequestSteps() {
        val attempts = TeamsStartupAttempts()
        for (step in TeamsRequestStep.entries) {
            attempts.observe("[STREAM 1] [VK Teams] Не вышло: VK Teams ${step.marker}: Post private-data: context deadline exceeded")
            assertEquals(step, attempts.timeoutStep)
            val failure = CarrierStartupTimeout(CarrierKind.MRTT, teamsTimeout = true, teamsStep = attempts.timeoutStep)
            assertTrue(failure.message!!.contains(step.description))
            assertFalse(failure.message!!.contains("private-data"))
        }
        attempts.observe("[STREAM 1] [VK Teams] Не вышло: VK Teams guestUnknown: context deadline exceeded")
        assertNull(attempts.timeoutStep)
        attempts.observe("[STREAM 1] [VK Teams] Не вышло: VK Teams guest: context deadline exceeded")
        attempts.observe("[STREAM 1] [VK Teams] Креды получены")
        assertNull(attempts.timeoutStep)
    }

    @Test fun teamsHandoverRetriesOnceUnlessTwoRealRequestsTimedOut() {
        val attempts = TeamsStartupAttempts()
        val start = "[STREAM 1] [VK Teams] Регистрирую гостя и создаю звонок"
        val timeout = "[STREAM 1] [VK Teams] Не вышло: VK Teams guest: context deadline exceeded"
        fun retry() = NativeSessionPolicy.retryHandover(true, CarrierStartupTimeout(
            CarrierKind.MRTT, teamsTimeout = attempts.timedOut, repeatedTeamsTimeout = attempts.repeatedTimeout))
        attempts.observe(start)
        attempts.observe(timeout)
        attempts.observe(timeout)
        assertTrue(attempts.timedOut)
        assertTrue(retry())
        attempts.observe(start)
        attempts.observe("[ДИАГ] $timeout")
        assertTrue(retry())
        attempts.observe(timeout)
        assertFalse(retry())
        attempts.observe("[STREAM 1] [VK Teams] Креды получены из кэша")
        assertFalse(attempts.timedOut)
        assertTrue(retry())
    }

    @Test fun teamsTimeoutIsDistinctFromAccountAndDnsFailures() {
        assertTrue(NativeSessionPolicy.teamsRequestTimedOut("[STREAM 1] [VK Teams] Post: context deadline exceeded"))
        assertFalse(NativeSessionPolicy.teamsRequestTimedOut("[DNS] context deadline exceeded"))
        assertFalse(NativeSessionPolicy.teamsRequestTimedOut("[VK Teams] registering"))
        for (kind in listOf(CarrierKind.MRTT, CarrierKind.WDTTPLUS)) {
            assertTrue(CarrierStartupTimeout(kind, teamsTimeout = true).message!!.contains("VK Teams"))
        }
    }

    @Test fun repeatedVkNetworkResetsDoNotStartAnotherFullMinute() {
        val attempts = VkStartupAttempts()
        val reset = "Calls messages.getCallToken: request failed [reset]"
        repeat(5) { attempts.observe("[ДИАГ] $reset") }
        val failure = "[ГРУППА #1] Ошибка кредов: $reset"
        repeat(2) { attempts.observe(failure) }
        assertFalse(attempts.repeatedReset)
        attempts.observe(failure)
        assertTrue(attempts.repeatedReset)
        assertFalse(NativeSessionPolicy.retryHandover(true,
            CarrierStartupTimeout(CarrierKind.MRTT, true, true, attempts.repeatedReset)))
        attempts.observe("[ГРУППА #1] Креды OK, TURN: test")
        assertFalse(attempts.repeatedReset)
        repeat(3) { attempts.observe(failure) }
        attempts.observe("[ГРУППА #1] Ошибка кредов: Calls messages.getCallToken: request failed [dns]")
        assertFalse(attempts.repeatedReset)
    }
    @Test fun vkConnectionFailureIsSpecificToMrtt() {
        val failed = CarrierStartupTimeout(CarrierKind.MRTT, true)
        assertTrue(failed.message!!.contains("VK"))
        assertTrue(NativeSessionPolicy.retryHandover(true, failed))
        assertFalse(CarrierStartupTimeout(CarrierKind.MRTT).message!!.contains("VK"))
        assertFalse(CarrierStartupTimeout(CarrierKind.WDTTPLUS, true).message!!.contains("VK"))
    }

    @Test fun onlyMrttHandoverTimeoutCanRetryStartup() {
        val timeout = CarrierStartupTimeout(CarrierKind.MRTT)
        assertTrue(NativeSessionPolicy.retryHandover(true, timeout))
        assertFalse(NativeSessionPolicy.retryHandover(false, timeout))
        assertFalse(NativeSessionPolicy.retryHandover(true, CarrierStartupTimeout(CarrierKind.WDTTPLUS)))
        assertFalse(NativeSessionPolicy.retryHandover(true, IllegalStateException("VK confirmation cancelled")))
        assertFalse(NativeSessionPolicy.retryHandover(true, java.util.concurrent.CancellationException()))
    }

    @Test fun wdttPlusStartupFailureIsOptionalOnlyInsideAnAutoSelector() {
        assertTrue(NativeSessionPolicy.isOptionalAutoSelectorCarrier(true,CarrierKind.WDTTPLUS))
        assertFalse(NativeSessionPolicy.isOptionalAutoSelectorCarrier(false,CarrierKind.WDTTPLUS))
        assertFalse(NativeSessionPolicy.isOptionalAutoSelectorCarrier(true,CarrierKind.QWDTT))
        assertFalse(NativeSessionPolicy.isOptionalAutoSelectorCarrier(true,CarrierKind.OPENFLUX))
    }

    @Test fun nineWorkerProbeNeverChangesTheProfileOrAnInteractiveConnection() {
        val source="""{"peer":"192.0.2.1:56003","device_id":"phone","workers":108,"mode":"raw","hashes":["one","two","three"]}"""
        val probe=app.qthrone.mobile.outbound.json.JsonInput.parseObject(NativeSessionPolicy.probeConfig(CarrierKind.QWDTT,source,false))
        assertEquals(9,probe.int("workers"))
        assertEquals("raw",probe.string("mode"))
        assertTrue(probe.bool("probe_only"))
        assertTrue(probe.bool("interactive_captcha"))
        assertEquals(source,NativeSessionPolicy.probeConfig(CarrierKind.QWDTT,source,true))
        val speed=app.qthrone.mobile.outbound.json.JsonInput.parseObject(NativeSessionPolicy.probeConfig(CarrierKind.QWDTT,source,false,latencyProbe=false))
        assertEquals(108,speed.int("workers"))
        assertTrue(speed.bool("probe_only"))
    }

    @Test fun vkPreparationKeepsQwdttRecoveryBudgetAndBoundsWdttPlusStartup() {
        assertEquals(300_000L,NativeSessionPolicy.startupTimeoutMs(CarrierKind.QWDTT,60_000))
        assertEquals(400_000L,NativeSessionPolicy.startupTimeoutMs(CarrierKind.QWDTT,400_000))
        assertEquals(30_000L,NativeSessionPolicy.startupTimeoutMs(CarrierKind.WDTTPLUS,60_000))
        assertEquals(30_000L,NativeSessionPolicy.startupTimeoutMs(CarrierKind.WDTTPLUS,400_000))
        assertEquals(60_000L,NativeSessionPolicy.startupTimeoutMs(CarrierKind.OPENFLUX,60_000))
    }
    @Test fun unavailableFirstCallCanTryEveryHashWithoutChangingTheStoredConfig() {
        val source="""{"peer":"192.0.2.1:56003","device_id":"phone","hashes":["closed","second","third"],"password":"fixture"}"""
        assertTrue(NativeSessionPolicy.unavailableCall("step2: Call not found (error_code=951)"))
        assertTrue(NativeSessionPolicy.unavailableCall("VK returns error: invalid join link (error_code=954)"))
        assertTrue(NativeSessionPolicy.unavailableCall("VK error_code=9001"))
        assertFalse(NativeSessionPolicy.unavailableCall("VK error_code=29"))
        assertFalse(NativeSessionPolicy.unavailableCall("VK error_code=14 captcha"))
        assertFalse(NativeSessionPolicy.unavailableCall("network timeout"))
        assertFalse(NativeSessionPolicy.unavailableCall("FATAL_AUTH: wrong password"))
        for(attempt in 0..2) {
            val candidate=app.qthrone.mobile.outbound.json.JsonInput.parseObject(NativeSessionPolicy.rotatedHashes(source,attempt))
            assertEquals(listOf("closed","second","third")[attempt],candidate.array("hashes").strings().first())
            assertEquals(setOf("closed","second","third"),candidate.array("hashes").strings().toSet())
            assertEquals("fixture",candidate.string("password"))
            assertEquals("phone",candidate.string("device_id"))
        }
        assertEquals(source,NativeSessionPolicy.rotatedHashes(source,0))
    }

    @Test fun differentHashesMustNotCreateAnotherSessionForAnActiveDevice() {
        val active="""{"peer":"192.0.2.1:46000","device_id":"phone","hashes":["a"]}"""
        val changed="""{"peer":"192.0.2.1:46000","device_id":"phone","hashes":["b"],"workers":27}"""
        assertTrue(NativeSessionPolicy.sharesRemoteSession(CarrierKind.QWDTT,active,CarrierKind.QWDTT,changed))
        assertFalse(NativeSessionPolicy.sharesRemoteSession(CarrierKind.QWDTT,active,CarrierKind.QWDTT,changed.replace("192.0.2.1","192.0.2.2")))
        assertFalse(NativeSessionPolicy.sharesRemoteSession(CarrierKind.QWDTT,active,CarrierKind.QWDTT,changed.replace("phone","another")))
    }

    @Test fun openFluxExitServesOneClientSoSharedCarriersAreOneSession() {
        val active="""{"negotiate":true,"transports":[{"type":"vyandex","url":"https://docs.yandex.ru/d/A"},{"type":"direct","dial":"203.0.113.7:9443"}]}"""
        val sameNode="""{"negotiate":true,"transports":[{"type":"direct","dial":"203.0.113.7:9443"}]}"""
        val otherNode="""{"negotiate":true,"transports":[{"type":"vyandex","url":"https://docs.yandex.ru/d/B"}]}"""
        assertTrue(NativeSessionPolicy.sharesRemoteSession(CarrierKind.OPENFLUX,active,CarrierKind.OPENFLUX,sameNode))
        assertFalse(NativeSessionPolicy.sharesRemoteSession(CarrierKind.OPENFLUX,active,CarrierKind.OPENFLUX,otherNode))
        // olcRTC rooms carry a session per client.
        assertFalse(NativeSessionPolicy.sharesRemoteSession(CarrierKind.OLCRTC,"""{"room":"r"}""",CarrierKind.OLCRTC,"""{"room":"r"}"""))
    }
    @Test fun serverRejectionsAreReportedWithoutEchoingSecretsOrGuessingOneCause() {
        val message=NativeSessionPolicy.startupFailure("[worker] FATAL_AUTH: private-password private-device")!!
        assertFalse(message.contains("private"))
        assertTrue(message.contains("пароль"))
        assertTrue(message.contains("привязку"))
        assertNotNull(NativeSessionPolicy.startupFailure("FATAL_PROTOCOL: other version"))
        val anonymous=NativeSessionPolicy.startupFailure("Стартовые креды не получены: messages.getCallPreview: ANON_BLOCKED")
        assertEquals("VK отклонил запрос звонка для WDTT Plus (ANON_BLOCKED). Повторите позже; если ошибка сохраняется, проверьте VK-вход",anonymous)
        val missingToken=NativeSessionPolicy.startupFailure("VK account token is missing; relink the VK account")
        assertEquals("Нет подтверждённого VK-входа для WDTT Plus. Откройте Настройки → VK-релей и подтвердите вход",missingToken)
        assertEquals("Не удалось открыть звонок VK для WDTT Plus. Повторите позже; если ошибка сохраняется, проверьте VK-вход",
            NativeSessionPolicy.startupFailure("[VK JS] Не удалось создать звонок аккаунта: decode VK Calls auth.anonymLogin response"))
        assertNull(NativeSessionPolicy.startupFailure("[READY] worker is up"))
        for (service in listOf("VK","MAX")) {
            val reason = NativeSessionPolicy.startupFailure(
                "[ГРУППА #1] Ошибка кредов: на сервере к этому конфигу не привязан аккаунт $service: private-value"
            )!!
            assertTrue(reason.contains(service))
            assertFalse(reason.contains("private-value"))
        }
        assertNotNull(NativeSessionPolicy.startupFailure("MAX отклонил сессию привязки"))
        assertNull(NativeSessionPolicy.startupFailure("сервер привязки TURN недоступен или не прошёл проверку TLS"))
    }
}
