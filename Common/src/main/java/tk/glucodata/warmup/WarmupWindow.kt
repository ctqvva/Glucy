package tk.glucodata.warmup

import tk.glucodata.Notify

/** Exclusions use the sensor timestamp. The native store has second precision, so release
 * the same second in Room and native history even when the callback carries milliseconds. */
internal data class OutputHold(val first: Long, val until: Long, val mask: Int)

internal data class WarmupWindow(
    val session: WarmupSession,
    val mode: WarmupMode,
    val until: Long,
    val delayed: List<OutputHold>,
    val finished: Boolean = false,
    val last: Long = 0L,
    // Only the sensor owner knows which sample is newest when the deadline expires.
    val awaitingOwner: Boolean = false,
    val skipRequested: Boolean = false,
) {
    val start get() = session.startMs / 1000 * 1000
    private fun maskAt(time: Long) = delayed.firstOrNull { time in it.first until it.until }?.mask ?: 0

    fun delayedMask(time: Long) = maskAt(time) and WarmupOutput.ALL

    fun delaying(output: WarmupOutput) = !finished && output.inMask(delayedMask(until - 1))

    fun hides(timeMs: Long, exchange: Boolean = false): Boolean =
        if (exchange) delayedMask(timeMs) == WarmupOutput.ALL else maskAt(timeMs) and WarmupOutput.LOCAL != 0

    fun finish(now: Long): WarmupWindow {
        if (finished) return this
        // At Skip or timeout only promote a genuinely fresh sample. A gap isn't a reading.
        val first = if (last > 0 && now - last in 0..Notify.glucosetimeout) last / 1000 * 1000 else ceilSecond(now)
        val cutoff = minOf(until, first).coerceAtLeast(start)
        return copy(until = cutoff, delayed = delayed.mapNotNull {
            if (it.first < cutoff) it.copy(until = minOf(it.until, cutoff)) else null
        }, finished = true, awaitingOwner = false, skipRequested = false)
    }

    fun change(settings: WarmupSettings, now: Long): WarmupWindow {
        if (finished) return this
        val deadline = session.startMs + session.durationMs(settings.mode)
        if (!settings.enabled || now >= minOf(until, deadline)) return finish(now)
        // Keep every completed interval. Enabling immediate sharing affects only future samples.
        val ranges = delayed.toMutableList()
        val open = ranges.removeAt(ranges.lastIndex)
        val boundary = ceilSecond(now).coerceIn(open.first, deadline)
        if (open.mask == settings.delayedMask || boundary == deadline) {
            ranges.add(open.copy(until = deadline))
        } else {
            if (open.first < boundary) ranges.add(open.copy(until = boundary))
            ranges.add(OutputHold(boundary, deadline, settings.delayedMask))
        }
        return copy(mode = settings.mode, until = deadline, delayed = ranges)
    }

    companion object {
        private fun ceilSecond(ms: Long) = (ms + 999) / 1000 * 1000

        fun begin(session: WarmupSession, settings: WarmupSettings): WarmupWindow {
            val deadline = session.startMs + session.durationMs(settings.mode)
            val start = session.startMs / 1000 * 1000
            val ranges = listOf(OutputHold(start, deadline, settings.delayedMask))
            return WarmupWindow(session, settings.mode, deadline, ranges)
        }
    }
}
