package app.qthrone.mobile.bg.carrier

import org.junit.Assert.*
import org.junit.Test

class NativeTransportHealthTest {
    @Test fun wdttWarmupUsesDispatcherTotalBeforeNextStats() {
        val health = NativeTransportHealth()
        health.accept("Активных: 3")
        repeat(9) { health.accept("[ДИСП] Воркер #18 зарегистрирован (всего: 8)") }
        assertFalse(health.hasAtLeastWorkers(9))
        health.accept("16:10:17 [ДИСП] Воркер #3 зарегистрирован (всего: 9)")
        assertTrue(health.hasAtLeastWorkers(9))
        health.accept("[ДИСП] Воркер #3 отключён (осталось: 8)")
        assertFalse(health.hasAtLeastWorkers(9))
        health.accept("Активных: 10")
        assertTrue(health.hasAtLeastWorkers(9))
        health.accept("[ДИСП] Воркер #1 отключён (осталось: 0)")
        assertFalse(health.hasAtLeastWorkers(1))
    }

    @Test fun wdttWarmupRejectsUnrelatedAndMalformedEvents() {
        val health = NativeTransportHealth()
        health.accept("[ГРУППА #1] Новое подключение зарегистрировано")
        health.accept("[ДИСП] Воркер #9 зарегистрирован (всего: 9) extra")
        health.accept("[ДИСП] Воркер #9 зарегистрирован (всего: 9999999999999)")
        assertFalse(health.hasAtLeastWorkers(9))
        health.accept("[ДИСП] Воркер #9 зарегистрирован (всего: 9)")
        health.accept("Активных: 0")
        assertFalse(health.hasAtLeastWorkers(9))
    }

    @Test fun vkResetIsNotAnAccountErrorAndClearsOnRecovery() {
        val health = NativeTransportHealth()
        assertNotEquals(NativeConnectionStage.VK_RESET, health.accept("Calls messages.getCallToken: request failed [dns]"))
        assertEquals(NativeConnectionStage.VK_RESET, health.accept("Calls messages.getCallToken: request failed [reset]"))
        assertEquals(NativeConnectionStage.VK_RESET, health.accept("Запрос кредов"))
        assertEquals(NativeConnectionStage.CONNECTED, health.accept("[MRTT diagnostic] READY"))
    }

    @Test fun onlyStalledInitialHandshakeNeedsRenewal() {
        var now = 0L
        val health = NativeTransportHealth { now }
        health.accept("WRAP_AUTH_TIMEOUT")
        assertFalse(health.stalledFirstHandshake())
        now = 9_000L
        assertTrue(health.stalledFirstHandshake())
        health.accept("[READY]")
        assertFalse(health.stalledFirstHandshake())
    }

    @Test fun interruptedMobileStartupIsDistinctFromAccountFailure() {
        val health = NativeTransportHealth()
        health.accept("VK Calls login: invalid token")
        health.accept("VK confirmation required")
        assertFalse(health.routeInterrupted)
        assertTrue(NativeTransportHealth.isRouteError("VK Calls login: dial tcp: connect: software caused connection abort"))
        health.accept("dial udp: network is unreachable")
        health.accept("workers stopped")
        assertTrue(health.routeInterrupted)
    }

    @Test fun serviceWatchdogCoversWdttPlusButNotUninstrumentedCarriers() {
        assertTrue(CarrierKind.QWDTT.supportsServiceWatchdog)
        assertTrue(CarrierKind.WDTTPLUS.supportsServiceWatchdog)
        assertFalse(CarrierKind.CSQTT.supportsServiceWatchdog)
        assertFalse(CarrierKind.DNSTT.supportsServiceWatchdog)
    }

    @Test fun wdttWarmupWaitsForACompleteWorkerGroupRatherThanTheFirstReadyMarker() {
        val health=NativeTransportHealth { 0L }
        health.accept("[ВОРКЕР #1] [READY] Туннель готов к работе")
        assertFalse(health.hasAtLeastWorkers(9))
        health.accept("[СТАТИСТИКА] Активных: 8 | ↓0.00 МБ / ↑0.00 МБ")
        assertFalse(health.hasAtLeastWorkers(9))
        health.accept("[СТАТИСТИКА] Активных: 9 | ↓0.00 МБ / ↑0.00 МБ")
        assertTrue(health.hasAtLeastWorkers(9))
    }

    @Test fun transientAuthFailureWithoutWorkersRestartsAfterGraceAndCaptchaPausesWatchdog() {
        var now=0L
        val health=NativeTransportHealth { now }
        assertEquals(NativeConnectionStage.WAITING_VK,health.accept("error_code=9 Flood control"))
        health.accept("[ГРУППА #1] Ошибка кредов: captcha attempts exhausted")
        now=89_999;assertFalse(health.needsRestart(false,true))
        now=90_000;assertFalse(health.needsRestart(true,true))
        now=179_999;assertFalse(health.needsRestart(false,true))
        now=180_000;assertTrue(health.needsRestart(false,true))
    }
    @Test fun noTrafficDoesNotMeanNoWorkersAndCsqttZeroWorkersRecovers() {
        var now=0L
        val health=NativeTransportHealth { now }
        health.accept("[CSQTT diagnostic] active=9 up=0 down=0")
        // Statistics keep arriving every few seconds although no bytes move.
        while(now<600_000) { now+=3_000;health.accept("[CSQTT diagnostic] active=9 up=0 down=0") }
        assertFalse(health.needsRestart(false,false))
        assertEquals(NativeConnectionStage.RECONNECTING,health.accept("[CSQTT diagnostic] active=0 up=0 down=0"))
        now+=90_000;assertTrue(health.needsRestart(false,false))
        assertEquals(NativeConnectionStage.CONNECTED,health.accept("[ВОРКЕР #1] [READY]"))
        assertFalse(health.needsRestart(false,false))
    }
    @Test fun silentClientWithWorkersIsRestartedLikeTheOriginalWatchdog() {
        var now=0L
        val health=NativeTransportHealth { now }
        health.accept("[СТАТИСТИКА] Активных: 9 | Трафик: 0.00 МБ | ↓0.00 МБ / ↑0.00 МБ")
        now=100_000;assertFalse("grace after start",health.needsRestart(false,false))
        now=121_000;assertTrue("no statistics for over 90 s",health.needsRestart(false,false))
        assertFalse("never during startup",health.needsRestart(false,true))
    }
    @Test fun csqttEventsRestartAfterFourSeconds() {
        var now=1_000L
        val health=NativeTransportHealth { now }
        health.accept("[CSQTT diagnostic] active=18 up=0 down=0")
        health.accept("[CSQTT diagnostic] ACTIVE_ZERO")
        now=4_999;assertFalse(health.needsRestart(false,false))
        now=5_000;assertTrue(health.needsRestart(false,false))
        val recovered=NativeTransportHealth { now }
        recovered.accept("[CSQTT diagnostic] active=18 up=0 down=0")
        recovered.accept("[CSQTT diagnostic] ACTIVE_ZERO")
        recovered.accept("[CSQTT diagnostic] active=18 up=0 down=0")
        now+=10_000;assertFalse("streams came back",recovered.needsRestart(false,false))
        val panel=NativeTransportHealth { now }
        panel.accept("[CSQTT diagnostic] SERVER_RESTART")
        now+=4_000;assertTrue(panel.needsRestart(false,false))
    }
    @Test fun repeatedWrapTimeoutsWithoutWorkersMeanWrongPassword() {
        var now=0L
        val health=NativeTransportHealth { now }
        repeat(3) { health.accept("[ГРУППА #1] WRAP_AUTH_TIMEOUT: DTLS timeout, пароль/WRAP не подтверждён") }
        now=29_000;assertFalse(health.wrongPassword(false))
        now=31_000;assertTrue(health.wrongPassword(false))
        assertFalse("not while a VK check is open",health.wrongPassword(true))
        val working=NativeTransportHealth { now }
        working.accept("[СТАТИСТИКА] Активных: 9 | Трафик: 0.00 МБ")
        repeat(3) { working.accept("WRAP_AUTH_TIMEOUT") }
        now+=60_000;assertFalse("one failed worker of a working tunnel",working.wrongPassword(false))
    }
    @Test fun solvedCaptchaIsProgressAndOnlyAFailedSolveIsTransient() {
        val health=NativeTransportHealth { 0L }
        assertEquals(NativeConnectionStage.CAPTCHA,health.accept("[КАПЧА] Решаю VK Smart Captcha автоматически (v2, попыток=2)..."))
        assertEquals(NativeConnectionStage.AUTHORIZING,health.accept("[STREAM 1] [КАПЧА] AUTO: Go v2 решил капчу"))
        health.accept("[STREAM 1] [КАПЧА] WBV: auto solve succeeded")
        assertFalse(health.transientFailure)
        health.accept("[STREAM 2] [КАПЧА] AUTO: автоцепочка не прошла, открыт ручной WebView")
        assertTrue(health.transientFailure)
    }
}
