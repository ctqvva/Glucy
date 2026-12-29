package tk.glucodata.warmup

import tk.glucodata.Notify

/** Exclusions use the sensor timestamp. The native store has second precision, so release
 * the same second in Room and native history even when the callback carries milliseconds. */
internal data class WarmupWindow(
    val session: WarmupSession,
    val mode: WarmupMode,
    val until: Long,
    val delayed: List<LongRange>,
    val finished: Boolean = false,
    val last: Long = 0L,
) {
    val start get() = session.startMs / 1000 * 1000
    val delaying get() = !finished && delayed.lastOrNull()?.last == until - 1

    fun hides(timeMs: Long, exchange: Boolean = false): Boolean =
        if (exchange) delayed.any { timeMs in it } else timeMs in start until until

    fun finish(now: Long): WarmupWindow {
        if (finished) return this
        // At Skip or timeout only promote a genuinely fresh sample. A gap isn't a reading.
        val first = if (last > 0 && now - last in 0..Notify.glucosetimeout) last / 1000 * 1000 else ceilSecond(now)
        val cutoff = minOf(until, first).coerceAtLeast(start)
        return copy(until = cutoff, delayed = delayed.mapNotNull {
            (it.first until minOf(it.last + 1, cutoff)).takeUnless(LongRange::isEmpty)
        }, finished = true)
    }

    fun change(settings: WarmupSettings, now: Long): WarmupWindow {
        if (finished) return this
        val deadline = session.startMs + session.durationMs(settings.mode)
        if (!settings.enabled || now >= minOf(until, deadline)) return finish(now)
        // Keep every completed interval. Enabling immediate sharing affects only future samples.
        val ranges = delayed.toMutableList()
        val boundary = ceilSecond(now)
        val from = if (delaying) ranges.removeAt(ranges.lastIndex).first else boundary
        val end = if (settings.delayOutputs) deadline else boundary
        if (from < end) ranges.add(from until end)
        return copy(mode = settings.mode, until = deadline, delayed = ranges)
    }

    companion object {
        private fun ceilSecond(ms: Long) = (ms + 999) / 1000 * 1000

        fun begin(session: WarmupSession, settings: WarmupSettings): WarmupWindow {
            val deadline = session.startMs + session.durationMs(settings.mode)
            val start = session.startMs / 1000 * 1000
            val ranges = if (settings.delayOutputs) listOf(start until deadline) else emptyList()
            return WarmupWindow(session, settings.mode, deadline, ranges)
        }
    }
}
