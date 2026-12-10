package com.tapdesk

/** height 0: the PC monitor's native resolution. */
data class Level(val nameId: Int, val bitrate: Int, val fps: Int, val height: Int) {
    fun message(c: android.content.Context) = c.getString(
        R.string.level_desc, c.getString(nameId), bitrate,
        if (height == 0) c.getString(R.string.native_res) else "${height}p", fps,
    )
}

/** Quality steps from low to high. In the preferences "quality" = -1 is automatic, otherwise the step index. */
val LEVELS = listOf(
    Level(R.string.level_low, 2, 30, 720),
    Level(R.string.level_medium, 4, 30, 720),
    Level(R.string.level_good, 6, 60, 720),
    Level(R.string.level_high, 10, 60, 0),
    Level(R.string.level_highest, 20, 60, 0),
)

/**
 * Automatic quality: called once a second with measurements; returns the new step when it should change.
 * Bad signs: the PC dropping frames, ping rising 80 ms above its floor, or the ping reply arriving
 * more than 1.5 s late (the ping goes through the video queue, so it also shows queue build-up).
 * Two bad seconds in a row drop one step; a long good stretch raises one step. If it has to drop again
 * after rising, the wait before the next try doubles.
 */
/** `cap`: the highest step automatic quality may reach. */
class QualityController(var step: Int, private val cap: Int = LEVELS.lastIndex) {
    private val rttHistory = ArrayDeque<Double>()
    private var bad = 0
    private var good = 0
    private var sinceChange = 0
    private var upWait = 8

    fun evaluate(rttMs: Double, newDropped: Long, pongAgeMs: Long): Int? {
        sinceChange++
        if (rttMs >= 0) {
            rttHistory.addLast(rttMs)
            if (rttHistory.size > 30) rttHistory.removeFirst()
        }
        // The first seconds after a change (the encoder is restarting) are not evaluated.
        if (sinceChange < 4) return null
        val floor = rttHistory.minOrNull() ?: rttMs
        val troubled = newDropped > 0 || pongAgeMs > 1500 || (rttMs >= 0 && rttMs > floor + 80)
        if (troubled) { bad++; good = 0 } else { good++; bad = 0 }
        return when {
            bad >= 2 && step > 0 -> {
                upWait = (upWait * 2).coerceAtMost(64)
                change(step - 1)
            }
            good >= upWait && step < cap -> change(step + 1)
            else -> null
        }
    }

    private fun change(next: Int): Int {
        step = next
        bad = 0
        good = 0
        sinceChange = 0
        return next
    }
}
