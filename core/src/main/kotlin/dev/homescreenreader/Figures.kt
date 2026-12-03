package dev.homescreenreader

/**
 * How a percent and a length of time are written, the same on the phone, the server and the web client (which carries a copy
 * of both rules in app.js).
 */
object Figures {
    /** A percent of `total` that `done` makes: rounded down, 0 when `total` is 0 or less, within 0 to 100 so that 100 only ever means finished. */
    fun percent(done: Double, total: Double): Int =
        if (total <= 0.0 || done.isNaN()) 0 else Math.floor(done * 100.0 / total).toInt().coerceIn(0, 100)

    fun percent(done: Long, total: Long): Int = percent(done.toDouble(), total.toDouble())
    fun percent(done: Int, total: Int): Int = percent(done.toDouble(), total.toDouble())

    /** A length of time given in minutes: rounded to whole minutes first, then "N min" under an hour and "H h MM min" from an hour. */
    fun duration(minutes: Double): String {
        val m = Math.round(minutes.coerceAtLeast(0.0))
        return if (m < 60) "$m min" else "${m / 60} h ${"%02d".format(m % 60)} min"
    }
}
