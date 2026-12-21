package io.github.tsutsu3.pi_hole_client.widget.bypass

import android.content.Context
import android.util.Log
import io.github.tsutsu3.pi_hole_client.widget.WidgetDebugConfig
import io.github.tsutsu3.pi_hole_client.widget.common.ApiResponse
import io.github.tsutsu3.pi_hole_client.widget.common.PiHoleApiClient
import io.github.tsutsu3.pi_hole_client.widget.common.piholeUrl
import io.github.tsutsu3.pi_hole_client.widget.data.ActiveBypass
import io.github.tsutsu3.pi_hole_client.widget.data.BypassEntry
import io.github.tsutsu3.pi_hole_client.widget.data.DeviceBypassPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.WidgetPrefs
import java.net.URLEncoder
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

/** Outcome of a per-device disable or restore. */
enum class BypassResult {
    OK,

    /** The session is not valid: the app has to log in again. */
    AUTH,

    /** Pi-hole could not be reached. */
    UNREACHABLE,

    /** Pi-hole answered with an error, or nothing to do (no devices). */
    FAILED,
}

/**
 * Takes the chosen devices off blocking, and puts them back.
 *
 * Pi-hole can only disable blocking for everyone, so a device is taken off
 * blocking by moving its client entry to the group [GROUP_NAME], which has no
 * block lists. Each device's previous groups are saved first, so [restore]
 * can put it back (or delete the entry if it was created here).
 */
class DeviceBypass(
    private val serverId: String,
    private val address: String,
    private val sid: String?,
    private val client: PiHoleApiClient,
    private val prefs: DeviceBypassPrefs,
) {

    companion object {
        private const val TAG = "DeviceBypass"
        const val GROUP_NAME = "pihole_av bypass"
        private const val GROUP_COMMENT = "Devices taken off blocking by pihole_av. Keep it without block lists."
        private const val CLIENT_COMMENT = "Added by pihole_av"

        /**
         * Builds a [DeviceBypass] with the server and session the app pushed to
         * the widgets, or null when there is no usable session or connection.
         */
        fun forServer(context: Context, serverId: String): DeviceBypass? {
            val widgetPrefs = WidgetPrefs.getInstance(context)
            val server = widgetPrefs.getServerInfo(serverId) ?: return null
            if (server.apiVersion != "v6" || !widgetPrefs.hasUsableSession(serverId)) return null
            val client = PiHoleApiClient(
                allowUntrustedCert = server.allowUntrustedCert,
                ignoreCertificateErrors = server.ignoreCertificateErrors,
                pinnedCertificateSha256 = server.pinnedCertificateSha256,
            )
            if (!client.canConnect(server.address)) return null
            return DeviceBypass(
                serverId,
                server.address,
                widgetPrefs.getSid(serverId),
                client,
                DeviceBypassPrefs.getInstance(context),
            )
        }
    }

    /** The SID this instance sends, to invalidate it on an auth failure. */
    val usedSid: String? get() = sid

    /**
     * Moves the chosen devices to the bypass group for [seconds] (0 = until
     * enabled by hand). On a failure halfway, the devices already moved are
     * put back.
     */
    fun disable(seconds: Long, nowMs: Long = System.currentTimeMillis()): BypassResult {
        val devices = prefs.getDevices(serverId)
        if (devices.isEmpty()) return BypassResult.FAILED

        val groupId = when (val group = bypassGroupId()) {
            is Lookup.Found -> group.value
            is Lookup.Failed -> return group.result
        }

        val expiresAtMs = if (seconds > 0L) nowMs + seconds * 1000L else 0L
        val entries = prefs.getActive(serverId)?.entries?.toMutableList() ?: mutableListOf()

        for (device in devices) {
            if (entries.any { it.client == device.id }) continue

            val previous = when (val found = findClient(device.id)) {
                is Lookup.Found -> found.value
                is Lookup.Failed -> return rollBack(found.result)
            }
            val entry = previous ?: BypassEntry(device.id, existed = false, groups = emptyList(), comment = null)
            // Saved before the change, so a crash or failure can still be undone.
            entries += entry
            prefs.setActive(serverId, ActiveBypass(expiresAtMs, entries))

            val resp = if (entry.existed) {
                client.put(clientUrl(device.id), sid, clientBody(entry.comment, listOf(groupId)).toString())
            } else {
                val body = clientBody(CLIENT_COMMENT, listOf(groupId)).put("client", device.id)
                client.post(piholeUrl(address, "/api/clients"), sid, body.toString())
            }
            val result = resultOf(resp)
            if (result != BypassResult.OK) return rollBack(result)
        }

        prefs.setActive(serverId, ActiveBypass(expiresAtMs, entries))
        return BypassResult.OK
    }

    /**
     * Puts every device back in its previous groups. Devices that could not
     * be restored stay saved, to be tried again.
     */
    fun restore(): BypassResult {
        val active = prefs.getActive(serverId) ?: return BypassResult.OK
        val remaining = active.entries.toMutableList()
        var result = BypassResult.OK

        for (entry in active.entries) {
            val resp = if (entry.existed) {
                client.put(clientUrl(entry.client), sid, clientBody(entry.comment, entry.groups).toString())
            } else {
                client.delete(clientUrl(entry.client), sid)
            }
            // Deleting an entry that is already gone is fine.
            val entryResult = if (!entry.existed && resp.statusCode == 404) BypassResult.OK else resultOf(resp)
            if (entryResult == BypassResult.OK) {
                remaining.remove(entry)
            } else {
                result = entryResult
                if (entryResult != BypassResult.FAILED) break
            }
        }

        prefs.setActive(serverId, if (remaining.isEmpty()) null else active.copy(entries = remaining))
        if (WidgetDebugConfig.DEBUG && result != BypassResult.OK) Log.w(TAG, "Restore incomplete: $result")
        return result
    }

    private fun rollBack(result: BypassResult): BypassResult {
        restore()
        return result
    }

    private sealed interface Lookup<out T> {
        data class Found<T>(val value: T) : Lookup<T>
        data class Failed(val result: BypassResult) : Lookup<Nothing>
    }

    /** Id of the bypass group, created when missing. */
    private fun bypassGroupId(): Lookup<Int> {
        val list = client.get(piholeUrl(address, "/api/groups"), sid)
        val listResult = resultOf(list)
        if (listResult != BypassResult.OK) return Lookup.Failed(listResult)
        groupIdIn(list.body)?.let { return Lookup.Found(it) }

        val body = JSONObject()
            .put("name", GROUP_NAME)
            .put("comment", GROUP_COMMENT)
            .put("enabled", true)
        val created = client.post(piholeUrl(address, "/api/groups"), sid, body.toString())
        val createdResult = resultOf(created)
        if (createdResult != BypassResult.OK) return Lookup.Failed(createdResult)
        groupIdIn(created.body)?.let { return Lookup.Found(it) }

        // Some versions don't return the new group: read the list again.
        val again = client.get(piholeUrl(address, "/api/groups"), sid)
        val againResult = resultOf(again)
        if (againResult != BypassResult.OK) return Lookup.Failed(againResult)
        return groupIdIn(again.body)?.let { Lookup.Found(it) } ?: Lookup.Failed(BypassResult.FAILED)
    }

    private fun groupIdIn(body: String): Int? = try {
        val groups = JSONObject(body).optJSONArray("groups") ?: JSONArray()
        (0 until groups.length())
            .map { groups.getJSONObject(it) }
            .firstOrNull { it.optString("name") == GROUP_NAME && it.has("id") }
            ?.getInt("id")
    } catch (e: JSONException) {
        null
    }

    /** The client entry as it is now, or null when Pi-hole has none. */
    private fun findClient(id: String): Lookup<BypassEntry?> {
        val resp = client.get(clientUrl(id), sid)
        if (resp.statusCode == 404) return Lookup.Found(null)
        val result = resultOf(resp)
        if (result != BypassResult.OK) return Lookup.Failed(result)
        return try {
            val clients = JSONObject(resp.body).optJSONArray("clients") ?: JSONArray()
            val item = (0 until clients.length())
                .map { clients.getJSONObject(it) }
                .firstOrNull { it.optString("client").equals(id, ignoreCase = true) }
                ?: return Lookup.Found(null)
            val groupsJson = item.optJSONArray("groups") ?: JSONArray()
            Lookup.Found(
                BypassEntry(
                    client = item.optString("client", id),
                    existed = true,
                    groups = (0 until groupsJson.length()).map { groupsJson.getInt(it) },
                    comment = if (item.isNull("comment")) null else item.optString("comment"),
                ),
            )
        } catch (e: JSONException) {
            Lookup.Failed(BypassResult.FAILED)
        }
    }

    private fun clientUrl(id: String): String =
        piholeUrl(address, "/api/clients/" + URLEncoder.encode(id, "UTF-8"))

    private fun clientBody(comment: String?, groups: List<Int>): JSONObject =
        JSONObject()
            .put("comment", comment ?: JSONObject.NULL)
            .put("groups", JSONArray(groups))

    private fun resultOf(resp: ApiResponse): BypassResult = when {
        PiHoleApiClient.isAuthFailure(resp.statusCode) -> BypassResult.AUTH
        resp.statusCode < 0 -> BypassResult.UNREACHABLE
        resp.statusCode in 200..299 -> BypassResult.OK
        else -> {
            if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Request failed: status=${resp.statusCode}")
            BypassResult.FAILED
        }
    }
}
