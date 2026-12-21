package app.qthrone.mobile.bg

// Private debug marker: tested profile, previous selector, absolute deadline in epoch ms.
// Reopening a transport must never renew a test or rearm an old marker.
internal data class MrttTestReturn(val selector: Long, val delayMs: Long) {
    companion object {
        fun parse(marker: String, active: Long, now: Long): MrttTestReturn? {
            val fields = marker.trim().split(':')
            if (fields.size != 3 || active <= 0L || fields[0].toLongOrNull() != active) return null
            val selector = fields[1].toLongOrNull() ?: return null
            val deadline = fields[2].toLongOrNull() ?: return null
            if (selector <= 0L || selector == active || deadline !in (now - 60_000L)..(now + 900_000L)) return null
            return MrttTestReturn(selector, (deadline - now).coerceAtLeast(0L))
        }
    }
}
