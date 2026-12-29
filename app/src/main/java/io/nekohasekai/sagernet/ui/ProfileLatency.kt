package app.qthrone.mobile.ui

import app.qthrone.mobile.bg.autoselector.AutoSelectorStatus
import app.qthrone.mobile.database.ProxyEntity
import app.qthrone.mobile.ui.test.*

/** One display policy for the dashboard, server labels and row colours. */
internal class ProfileLatency(
    private val connected: Boolean,
    private val selector: AutoSelectorStatus,
    private val tests: TestUiState,
    private val changedAt: Long = 0,
    private val now: Long = System.currentTimeMillis(),
) {
    fun forProfile(id: Long, saved: Int): Int = display(id, saved).ms

    fun display(id: Long, saved: Int): ProbeDisplay {
        if (connected && selector.active && id > 0 && id == selector.selectedId) {
            if (selector.suspended) return ProbeDisplay(0)
            val member = selector.member(id)
            if (changedAt > 0 && (member == null || member.lastProbeMs <= changedAt)) return ProbeDisplay(0)
            if (member != null) {
                if (member.lastProbeMs > 0 && now - member.lastProbeMs !in 0L..75_000L) return ProbeDisplay(0)
                if (member.probes == 0) return ProbeDisplay(0)
                if (member.lastError.isNotBlank()) return ProbeDisplay.error(member.lastError)
                if (member.isDead) return ProbeDisplay(-1)
                // A new attempt alone does not date a cached successful average.
                if (changedAt > 0 && (member.lastOkMs < member.lastProbeMs ||
                        !member.isUsable || member.averageMs <= 0 ||
                        member.averageMs != selector.selectedAverageMs)) return ProbeDisplay(0)
            }
            if (selector.membersQualified == 0 ||
                (selector.membersTotal > 0 && selector.membersProbed >= selector.membersTotal && selector.membersAlive == 0)
            ) return ProbeDisplay(0)
            return ProbeDisplay(selector.selectedAverageMs.coerceAtLeast(0))
        }
        // Persisted values have no network identity. Never promote them after handover.
        if (changedAt > 0 && (tests.startedAt <= changedAt || tests.testCurrent || id !in tests.rows))
            return ProbeDisplay(0)
        val row = tests.rows[id]?.takeUnless { tests.testCurrent } ?: return ProbeDisplay(saved)
        return ProbeDisplay.row(row, tests.cancelled) ?: ProbeDisplay(if (changedAt > 0) 0 else saved)
    }
}

internal data class ProbeDisplay(val ms: Int, val issue: ProbeIssue? = null) {
    val label: String get() = when {
        issue != null -> issue.badge
        ms > 0 -> "$ms мс"
        ms == ProxyEntity.LATENCY_CONNECT_ONLY -> "Связь"
        ms < 0 -> "Сбой"
        else -> "—"
    }
    val detail: String get() = issue?.explanation ?: when {
        ms > 0 -> label
        ms == ProxyEntity.LATENCY_CONNECT_ONLY -> "Соединение установлено без замера задержки"
        ms < 0 -> "Проверка не прошла"
        else -> "Нет замера задержки"
    }

    companion object {
        fun error(message: String): ProbeDisplay = when {
            ProxyEntity.isTestAborted(message) || message.equals("cancelled", true) ->
                ProbeDisplay(0, ProbeIssue.CANCELLED)
            else -> ProbeDisplay(-1, ProbeIssue.from(message))
        }

        fun row(row: RowState, cancelled: Boolean): ProbeDisplay? = when {
            row.ok && ProxyEntity.isWorking(row.latency) -> ProbeDisplay(row.latency)
            row.error.isNotBlank() || row.failed -> error(row.error)
            cancelled -> ProbeDisplay(0, ProbeIssue.CANCELLED)
            row.phase == RowPhase.DONE -> ProbeDisplay(0)
            else -> null
        }

        fun current(state: TestUiState, changedAt: Long = 0): ProbeDisplay {
            if (changedAt > 0 && state.startedAt <= changedAt) return ProbeDisplay(0)
            if (state.failure != TestFailure.NONE) return ProbeDisplay(-1)
            if (state.cancelled) return ProbeDisplay(0, ProbeIssue.CANCELLED)
            val result = state.rows.values.firstOrNull { it.ok } ?: state.rows.values.firstOrNull()
            return result?.let { row(it, false) } ?: ProbeDisplay(0)
        }
    }
}

/** Only fixed messages may reach this dialog. A raw probe error can contain a private URL. */
internal enum class ProbeIssue(val badge: String, val explanation: String) {
    CANCELLED("Отмена", "Проверка отменена"),
    AUTH("Отказ", "Авторизация отклонена. Проверьте режим входа и доступ профиля."),
    TIMEOUT("Тайм-аут", "Время проверки истекло"),
    VK("VK", "Для выбранного режима нужен действующий вход в VK. Подтвердите вход в настройках или выберите «VK Teams без аккаунта» в профиле. Проверка остановилась до запуска туннеля."),
    GROUP("VK", "WDTT Plus Auto JS требует действующую подписку и привязанный аккаунт VK. Проверьте оба условия или выберите «VK Teams без аккаунта» в профиле."),
    CALL("VK", "Не удалось связаться с сервисом звонков VK. Повторите проверку в другой сети."),
    DNS("DNS", "Не удалось определить адрес сервера. Проверьте DNS и доступность сети."),
    HTTP("Тайм-аут", "Тестовый сайт не ответил вовремя. Эта проверка не определяет, работает ли остальной трафик.");

    companion object {
        fun from(error: String): ProbeIssue? = when {
            error.contains("WDTT Plus Auto JS требует профиль из действующей подписки") -> GROUP
            error.contains("MRTT: войдите в VK в настройках") ||
                error.contains("Привяжите VK-аккаунт заново для Auto JS") ||
                error.contains("Нет подтверждённого VK-входа для WDTT Plus") -> VK
            error.contains("Не удалось связаться с VK Звонками") ||
                error.contains("Не удалось открыть звонок VK для WDTT Plus") -> CALL
            error.contains("no such host", true) || error.contains("dns: lookup failed", true) -> DNS
            error == "HTTP test timed out" -> HTTP
            listOf("auth rejected", "authentication failed", "authentication rejected", "authorization rejected",
                "авторизация отклонена").any { error.contains(it, true) } -> AUTH
            error.equals("timeout", true) || error.contains("i/o timeout", true) ||
                error.contains("timed out", true) || error.contains("deadline exceeded", true) -> TIMEOUT
            else -> null
        }
    }
}

/** Shared by the two screens. No network identifiers are persisted. */
internal class ProbeNetworkEpoch {
    private var previous: Int? = null
    var changedAt = 0L
        private set
    fun observe(kind: Int, now: Long): Long {
        if (previous != null && previous != kind) changedAt = now
        previous = kind
        return changedAt
    }
}

internal fun receivingTraffic(active: Boolean, bytesPerSecond: Long) = active && bytesPerSecond > 0
