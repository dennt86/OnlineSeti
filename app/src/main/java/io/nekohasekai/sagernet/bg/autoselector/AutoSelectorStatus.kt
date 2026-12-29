package app.qthrone.mobile.bg.autoselector

import app.qthrone.mobile.outbound.json.JsonArray
import app.qthrone.mobile.outbound.json.JsonInput
import app.qthrone.mobile.outbound.json.JsonObject
import app.qthrone.mobile.outbound.json.jsonObjectOf

/**
 * What the service reports about the auto-selector it runs (AutoSelectorView, AutoSelectorMonitor.hpp), carried as JSON
 * by ISagerNetService.autoSelectorStatus and cbAutoSelectorUpdate. [members] is the core's member table in rank order;
 * only a status asked for with its members carries it, so the callbacks stay small.
 */
data class AutoSelectorStatus(
    val phase: String = PHASE_IDLE,
    val selectorId: Long = -1,
    val selectorName: String = "",
    /** Profiles URL-tested before a (re)build ([PHASE_MEASURING]). */
    val measuring: Int = 0,
    /** While running: starting | probing | ready | suspended ("starting" until the core first reports). */
    val corePhase: String = "",
    val selectedId: Long = -1,
    val selectedName: String = "",
    /** The member the core holds as pinned, -1 = automatic. */
    val pinnedId: Long = -1,
    /** Unix ms of the core's last switch, 0 = none. */
    val lastSwitchMs: Long = 0,
    val lastSwitchReason: String = "",
    /** Members in the running build. */
    val membersTotal: Int = 0,
    val suspended: Boolean = false,
    val membersProbed: Int = 0,
    val membersAlive: Int = 0,
    val membersQualified: Int = 0,
    val membersCooldown: Int = 0,
    val probesInFlight: Int = 0,
    val roundsCompleted: Int = 0,
    val lastRoundMs: Long = 0,
    val nextRoundMs: Long = 0,
    val balance: Boolean = false,
    val exhaustedSinceMs: Long = 0,
    val members: List<Member> = emptyList(),
    /** The runtime's last notice (a refused pin, a rebuild), "" = none. */
    val notice: String = "",
    val noticeAtMs: Long = 0,
    val selectedAverageMs: Int = 0,
    val switchHistory: List<String> = emptyList(),
    val mobileReport: String = "",
    val latencyHistory: List<Int> = emptyList(),
) {

    /** AutoSelectorMemberView. */
    data class Member(
        val id: Long,
        val tag: String,
        val name: String = "",
        val selected: Boolean = false,
        val selectedUdp: Boolean = false,
        /** ok | degraded | untested | dead | cooldown. */
        val state: String = "",
        val rank: Int = 0,
        val qualified: Boolean = false,
        val active: Boolean = false,
        val averageMs: Int = 0,
        val deviationMs: Int = 0,
        val minMs: Int = 0,
        val maxMs: Int = 0,
        val samples: Int = 0,
        val failures: Int = 0,
        val probes: Int = 0,
        val dialTotal: Int = 0,
        val dialFail: Int = 0,
        val lastOkMs: Long = 0,
        val lastProbeMs: Long = 0,
        val cooldownUntilMs: Long = 0,
        val lastError: String = "",
    ) {
        // Preserve the actual measurement time across polling, shutdown and restart.
        val successfulProbeSeconds: Long?
            get() = if (isUsable && averageMs > 0 && probes > 0 && lastError.isBlank() &&
                lastProbeMs >= 1000 && lastOkMs >= lastProbeMs
            ) lastProbeMs / 1000 else null

        fun mobileLine(protocol: String): String {
            val label = when {
                state == STATE_UNTESTED || probes == 0 -> "ожидает проверки"
                lastError.contains("timeout", ignoreCase = true) -> "тайм-аут"
                state == STATE_COOLDOWN -> "пауза"
                state == STATE_DEAD -> "недоступен"
                state == STATE_DEGRADED -> "нестабильно"
                state == STATE_OK -> "доступен"
                else -> "нет данных"
            }
            val latency = if (isUsable && averageMs > 0 && lastError.isBlank()) " · $averageMs мс" else ""
            val role = if (selected) "выбран" else "резерв"
            return buildString {
                append("$protocol ($role) · $label$latency")
                // failures and samples refer to the same rolling window, unlike lifetime probes.
                if (samples > 0) append(" · сбоев $failures из $samples")
                if (dialFail > 0) append(" · ошибок подключения подряд $dialFail")
            }
        }

        val isDead: Boolean get() = state == STATE_DEAD
        val isUsable: Boolean get() = state == STATE_OK || state == STATE_DEGRADED
        val hasProblem: Boolean get() = state == STATE_DEAD || state == STATE_COOLDOWN || state == STATE_DEGRADED

        internal fun toJson(): JsonObject = jsonObjectOf(
            "id" to id,
            "tag" to tag,
            "name" to name,
            "selected" to selected,
            "selected_udp" to selectedUdp,
            "state" to state,
            "rank" to rank,
            "qualified" to qualified,
            "active" to active,
            "average_ms" to averageMs,
            "deviation_ms" to deviationMs,
            "min_ms" to minMs,
            "max_ms" to maxMs,
            "samples" to samples,
            "failures" to failures,
            "probes" to probes,
            "dial_total" to dialTotal,
            "dial_fail" to dialFail,
            "last_ok_ms" to lastOkMs,
            "last_probe_ms" to lastProbeMs,
            "cooldown_until_ms" to cooldownUntilMs,
            "last_error" to lastError,
        )

        internal companion object {
            fun fromJson(obj: JsonObject) = Member(
                id = obj.integer("id"),
                tag = obj.string("tag"),
                name = obj.string("name"),
                selected = obj.bool("selected"),
                selectedUdp = obj.bool("selected_udp"),
                state = obj.string("state"),
                rank = obj.int("rank"),
                qualified = obj.bool("qualified"),
                active = obj.bool("active"),
                averageMs = obj.int("average_ms"),
                deviationMs = obj.int("deviation_ms"),
                minMs = obj.int("min_ms"),
                maxMs = obj.int("max_ms"),
                samples = obj.int("samples"),
                failures = obj.int("failures"),
                probes = obj.int("probes"),
                dialTotal = obj.int("dial_total"),
                dialFail = obj.int("dial_fail"),
                lastOkMs = obj.integer("last_ok_ms"),
                lastProbeMs = obj.integer("last_probe_ms"),
                cooldownUntilMs = obj.integer("cooldown_until_ms"),
                lastError = obj.string("last_error"),
            )
        }
    }

    /** A selector is being measured or run. */
    val active: Boolean get() = phase != PHASE_IDLE

    /** Snapshot facts only. Never infer a native timer or pin from a single UI ping. */
    fun comparisonSummary(now: Long): String? {
        if (suspended || balance || pinnedId > 0) return null
        val current = member(selectedId) ?: return null
        if (!current.qualified || !current.isUsable || current.averageMs <= 0) return null
        val other = members.filter { it.id != selectedId && it.isUsable && it.averageMs in 1 until current.averageMs }
            .minByOrNull { it.averageMs } ?: return null
        val detail = when {
            !other.qualified -> "узел пока не прошёл отбор"
            listOf(current, other).any { it.successfulProbeSeconds == null || now - it.lastProbeMs !in 0L..75_000L } ->
                "нет двух свежих успешных замеров"
            kotlin.math.abs(current.lastProbeMs - other.lastProbeMs) > 35_000L -> "замеры сделаны в разное время"
            minOf(current.samples - current.failures, other.samples - other.failures) < 3 -> "мало успешных замеров"
            other.failures.toLong() * current.samples > current.failures.toLong() * other.samples -> "выше доля ошибок"
            other.deviationMs > current.deviationMs + 5 -> "больше разброс задержки"
            else -> "автовыбор учитывает устойчивость связи"
        }
        return "Текущий узел — ${current.averageMs} мс. Другой узел — ${other.averageMs} мс ($detail)."
    }

    fun member(id: Long): Member? = members.firstOrNull { it.id == id }

    fun toJson(): String {
        val obj = jsonObjectOf(
            "phase" to phase,
            "selector_id" to selectorId,
            "selector_name" to selectorName,
            "measuring" to measuring,
            "core_phase" to corePhase,
            "selected_id" to selectedId,
            "selected_name" to selectedName,
            "mobile_report" to mobileReport,
            "selected_average_ms" to selectedAverageMs,
            "pinned_id" to pinnedId,
            "last_switch_ms" to lastSwitchMs,
            "last_switch_reason" to lastSwitchReason,
            "members_total" to membersTotal,
            "suspended" to suspended,
            "members_probed" to membersProbed,
            "members_alive" to membersAlive,
            "members_qualified" to membersQualified,
            "members_cooldown" to membersCooldown,
            "probes_in_flight" to probesInFlight,
            "rounds_completed" to roundsCompleted,
            "last_round_ms" to lastRoundMs,
            "next_round_ms" to nextRoundMs,
            "balance" to balance,
            "exhausted_since_ms" to exhaustedSinceMs,
            "notice" to notice,
            "notice_at_ms" to noticeAtMs,
        )
        obj["latency_history"] = JsonArray().also { a -> latencyHistory.takeLast(24).forEach { a.add(it) } }
        obj["switch_history"] = JsonArray().also { a -> switchHistory.takeLast(5).forEach { a.add(it) } }
        obj["members"] = JsonArray().also { array -> members.forEach { array.add(it.toJson()) } }
        return obj.toCompact()
    }

    companion object {
        fun switchExplanation(reason: String): String = when (reason) {
            "initial" -> "начальный выбор"
            "stable Wi-Fi latency" -> "на Wi-Fi стабильно ниже задержка"
            "mobile latency policy" -> "автовыбор мобильного протокола"
            "pinned by user" -> "закреплённый узел"
            "failover succeeded" -> "резерв после ошибки подключения"
            "cellular reserve priority" -> "приоритет мобильного резерва"
            "best available" -> "лучший доступный узел"
            "fallback: no qualified member" -> "нет узлов, прошедших отбор"
            "fallback: every member is cooling down" -> "все узлы на паузе"
            "balance rotation" -> "распределение нагрузки"
            else -> "причина не указана"
        }

        const val PHASE_IDLE = "idle"

        /** Candidates are URL-tested before the selector (re)starts. */
        const val PHASE_MEASURING = "measuring"

        /** The core runs the selector ([corePhase] tells how far it got). */
        const val PHASE_RUNNING = "running"

        const val STATE_OK = "ok"
        const val STATE_DEGRADED = "degraded"
        const val STATE_UNTESTED = "untested"
        const val STATE_DEAD = "dead"
        const val STATE_COOLDOWN = "cooldown"

        @JvmField
        val IDLE = AutoSelectorStatus()

        /** Anything unreadable is [IDLE]. */
        @JvmStatic
        fun parse(json: String?): AutoSelectorStatus {
            if (json.isNullOrBlank()) return IDLE
            val obj = JsonInput.parseObjectOrNull(json) ?: return IDLE
            return AutoSelectorStatus(
                phase = obj.string("phase").ifEmpty { PHASE_IDLE },
                selectorId = if (obj.contains("selector_id")) obj.integer("selector_id") else -1,
                selectorName = obj.string("selector_name"),
                measuring = obj.int("measuring"),
                corePhase = obj.string("core_phase"),
                selectedId = if (obj.contains("selected_id")) obj.integer("selected_id") else -1,
                selectedName = obj.string("selected_name"),
                mobileReport = obj.string("mobile_report"),
                latencyHistory = obj.array("latency_history").mapNotNull {
                    (it as? Number)?.toInt()?.takeIf { ms -> ms >= 0 }
                }.takeLast(24),
                selectedAverageMs = obj.int("selected_average_ms"),
                pinnedId = if (obj.contains("pinned_id")) obj.integer("pinned_id") else -1,
                lastSwitchMs = obj.integer("last_switch_ms"),
                lastSwitchReason = obj.string("last_switch_reason"),
                switchHistory = obj.array("switch_history").strings().takeLast(5),
                membersTotal = obj.int("members_total"),
                suspended = obj.bool("suspended"),
                membersProbed = obj.int("members_probed"),
                membersAlive = obj.int("members_alive"),
                membersQualified = obj.int("members_qualified"),
                membersCooldown = obj.int("members_cooldown"),
                probesInFlight = obj.int("probes_in_flight"),
                roundsCompleted = obj.int("rounds_completed"),
                lastRoundMs = obj.integer("last_round_ms"),
                nextRoundMs = obj.integer("next_round_ms"),
                balance = obj.bool("balance"),
                exhaustedSinceMs = obj.integer("exhausted_since_ms"),
                members = obj.array("members").mapNotNull { (it as? JsonObject)?.let(Member::fromJson) },
                notice = obj.string("notice"),
                noticeAtMs = obj.integer("notice_at_ms"),
            )
        }
    }
}

// Scoped to one selector run. Zero denotes a failed probe, never a zero RTT.
internal class RouteLatencyHistory(private val startedMs: Long) {
    private val values = ArrayDeque<Int>()
    private var tag = ""
    private var lastProbe = startedMs
    fun observe(selected: String, member: AutoSelectorStatus.Member?, suspended: Boolean) {
        if (selected != tag || suspended) {
            values.clear()
            lastProbe = maxOf(startedMs, member?.lastProbeMs ?: 0L)
            tag = selected
            return
        }
        if (member == null || member.tag != selected || member.probes == 0 || member.lastProbeMs <= lastProbe) return
        lastProbe = member.lastProbeMs
        val point = when {
            member.lastOkMs < lastProbe -> 0
            member.averageMs > 0 && member.lastError.isBlank() -> member.averageMs
            else -> return
        }
        if (values.size == 24) values.removeFirst()
        values.addLast(point)
    }

    fun snapshot() = values.toList()
}
