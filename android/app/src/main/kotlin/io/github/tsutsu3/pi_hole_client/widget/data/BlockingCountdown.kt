package io.github.tsutsu3.pi_hole_client.widget.data

import android.content.Context
import org.json.JSONObject

/** How long Pi-hole (or the chosen devices) stays disabled. */
sealed interface Countdown {
    /** Disabled with no end: shown as ∞. */
    data object Indefinite : Countdown

    /** Disabled until [endsAtMs] (wall clock). */
    data class Until(val endsAtMs: Long) : Countdown
}

/**
 * Remembers when a disable of Pi-hole ends, so the widgets can show the time
 * left. Pi-hole reports it as "timer" (seconds left, or null for no end) in
 * /api/dns/blocking; a per-device disable has its own end time.
 */
class BlockingCountdown private constructor(context: Context) {

    companion object {
        private const val PREFS_NAME = "blocking_countdown_prefs"
        private const val KEY_PREFIX = "ends_at_"

        fun getInstance(context: Context): BlockingCountdown =
            BlockingCountdown(context.applicationContext)

        /**
         * End time from a /api/dns/blocking answer: null when blocking is on
         * (or unknown), 0 for no end, otherwise the wall-clock end time.
         */
        fun endFrom(json: JSONObject, nowMs: Long = System.currentTimeMillis()): Long? {
            if (json.optString("blocking") != "disabled") return null
            if (json.isNull("timer") || !json.has("timer")) return 0L
            val seconds = json.optDouble("timer", 0.0)
            return if (seconds > 0.0) nowMs + (seconds * 1000).toLong() else 0L
        }
    }

    private val appContext = context
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /** Saves the end of Pi-hole's own disable (null = enabled, 0 = no end). */
    fun setPiholeEnd(serverId: String, endsAtMs: Long?) {
        val editor = prefs.edit()
        if (endsAtMs == null) editor.remove(KEY_PREFIX + serverId) else editor.putLong(KEY_PREFIX + serverId, endsAtMs)
        editor.apply()
    }

    /**
     * What to show for [serverId] while it shows as disabled: the per-device
     * disable if one is running, otherwise Pi-hole's own; null if unknown.
     */
    fun countdownFor(serverId: String, nowMs: Long = System.currentTimeMillis()): Countdown? {
        val active = DeviceBypassPrefs.getInstance(appContext).getActive(serverId)
        val endsAtMs = active?.expiresAtMs
            ?: if (prefs.contains(KEY_PREFIX + serverId)) prefs.getLong(KEY_PREFIX + serverId, 0L) else return null
        return when {
            endsAtMs == 0L -> Countdown.Indefinite
            endsAtMs > nowMs -> Countdown.Until(endsAtMs)
            // Over: Pi-hole is about to turn back on, the next refresh shows it.
            else -> null
        }
    }
}
