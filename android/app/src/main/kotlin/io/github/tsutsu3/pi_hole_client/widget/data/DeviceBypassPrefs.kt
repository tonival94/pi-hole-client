package io.github.tsutsu3.pi_hole_client.widget.data

import android.content.Context
import android.content.SharedPreferences
import io.github.tsutsu3.pi_hole_client.widget.common.WidgetStatus
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** A device chosen in Disable timers: [id] is the Pi-hole client (MAC or IP). */
data class BypassDevice(val id: String, val label: String)

/**
 * How a Pi-hole client was before it was moved to the bypass group, so it can
 * be put back. [existed] = false means the client entry was created for the
 * bypass and is deleted on restore.
 */
data class BypassEntry(
    val client: String,
    val existed: Boolean,
    val groups: List<Int>,
    val comment: String?,
)

/**
 * A running per-device disable. [expiresAtMs] = 0 means no end time
 * (disabled until enabled by hand).
 */
data class ActiveBypass(val expiresAtMs: Long, val entries: List<BypassEntry>) {
    fun isOverdue(nowMs: Long = System.currentTimeMillis()): Boolean =
        expiresAtMs in 1..nowMs
}

/**
 * Per-server settings and state of "disable only for some devices".
 *
 * - the devices chosen in Disable timers: when there are any, the widget and
 *   the app's disable button take only these devices off blocking, by moving
 *   them to a Pi-hole group without block lists;
 * - the running disable, with each device's previous groups, so the phone can
 *   put them back when the time is up (Pi-hole has no timer for this).
 */
class DeviceBypassPrefs private constructor(context: Context) {

    companion object {
        private const val PREFS_NAME = "device_bypass_prefs"
        private const val KEY_DEVICES_PREFIX = "devices_"
        private const val KEY_ACTIVE_PREFIX = "active_"

        fun getInstance(context: Context): DeviceBypassPrefs =
            DeviceBypassPrefs(context.applicationContext)
    }

    private val prefs: SharedPreferences =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getDevices(serverId: String): List<BypassDevice> {
        val raw = prefs.getString(KEY_DEVICES_PREFIX + serverId, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { i ->
                val item = array.optJSONObject(i) ?: return@mapNotNull null
                val id = item.optString("id").trim()
                if (id.isEmpty()) null else BypassDevice(id, item.optString("label", id))
            }
        } catch (e: JSONException) {
            emptyList()
        }
    }

    fun setDevices(serverId: String, devices: List<BypassDevice>) {
        val clean = devices.filter { it.id.isNotBlank() }.distinctBy { it.id }
        if (clean.isEmpty()) {
            prefs.edit().remove(KEY_DEVICES_PREFIX + serverId).commit()
            return
        }
        val array = JSONArray()
        clean.forEach { array.put(JSONObject().put("id", it.id).put("label", it.label)) }
        prefs.edit().putString(KEY_DEVICES_PREFIX + serverId, array.toString()).commit()
    }

    fun getActive(serverId: String): ActiveBypass? {
        val raw = prefs.getString(KEY_ACTIVE_PREFIX + serverId, null) ?: return null
        return try {
            val json = JSONObject(raw)
            val array = json.getJSONArray("entries")
            val entries = (0 until array.length()).map { i ->
                val item = array.getJSONObject(i)
                val groupsJson = item.getJSONArray("groups")
                BypassEntry(
                    client = item.getString("client"),
                    existed = item.getBoolean("existed"),
                    groups = (0 until groupsJson.length()).map { groupsJson.getInt(it) },
                    comment = if (item.isNull("comment")) null else item.getString("comment"),
                )
            }
            ActiveBypass(json.optLong("expiresAtMs", 0L), entries)
        } catch (e: JSONException) {
            null
        }
    }

    fun setActive(serverId: String, active: ActiveBypass?) {
        if (active == null || active.entries.isEmpty()) {
            prefs.edit().remove(KEY_ACTIVE_PREFIX + serverId).commit()
            return
        }
        val entries = JSONArray()
        active.entries.forEach { entry ->
            entries.put(
                JSONObject()
                    .put("client", entry.client)
                    .put("existed", entry.existed)
                    .put("groups", JSONArray(entry.groups))
                    .put("comment", entry.comment ?: JSONObject.NULL),
            )
        }
        val json = JSONObject().put("expiresAtMs", active.expiresAtMs).put("entries", entries)
        prefs.edit().putString(KEY_ACTIVE_PREFIX + serverId, json.toString()).commit()
    }

    fun isActive(serverId: String): Boolean = getActive(serverId) != null

    /** Servers with a per-device disable running. */
    fun activeServerIds(): List<String> =
        prefs.all.keys.filter { it.startsWith(KEY_ACTIVE_PREFIX) }.map { it.removePrefix(KEY_ACTIVE_PREFIX) }

    /**
     * Status to show for [serverId]: while some devices are off blocking,
     * Pi-hole counts as disabled for this phone, so a tap enables it again.
     */
    fun effectiveStatus(serverId: String, status: WidgetStatus): WidgetStatus =
        if (status == WidgetStatus.BLOCKING_ON && isActive(serverId)) WidgetStatus.BLOCKING_OFF else status
}
