package io.github.tsutsu3.pi_hole_client.widget.bypass

import android.content.Context
import io.flutter.plugin.common.MethodCall
import io.flutter.plugin.common.MethodChannel
import io.github.tsutsu3.pi_hole_client.widget.WidgetUpdateHelper
import io.github.tsutsu3.pi_hole_client.widget.data.BypassDevice
import io.github.tsutsu3.pi_hole_client.widget.data.DeviceBypassPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.WidgetPrefs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * `pihole/widget` MethodChannel calls for "disable only for some devices",
 * so the app and the widgets share one implementation:
 *
 * - `getBypassDevices` / `setBypassDevices`: the devices chosen in Disable timers
 * - `getDeviceBypass`: whether a per-device disable is running, and until when
 * - `disableDevices` / `restoreDevices`: take the devices off blocking / put them back
 *
 * `disableDevices` and `restoreDevices` answer "ok", "auth", "unreachable" or "failed".
 */
class DeviceBypassChannel(
    private val context: Context,
    private val scope: CoroutineScope,
) {

    /** Handles [call]; returns false when it is not one of these methods. */
    fun handle(call: MethodCall, result: MethodChannel.Result): Boolean {
        val method = call.method
        if (method !in METHODS) return false
        val serverId = call.argument<String>("serverId")
        if (serverId.isNullOrEmpty()) {
            result.error("invalid_args", "serverId is required", null)
            return true
        }
        val prefs = DeviceBypassPrefs.getInstance(context)
        when (method) {
            "getBypassDevices" -> result.success(
                prefs.getDevices(serverId).map { mapOf("id" to it.id, "label" to it.label) },
            )

            "setBypassDevices" -> {
                val raw = call.argument<List<Map<String, Any?>>>("devices") ?: emptyList()
                prefs.setDevices(
                    serverId,
                    raw.mapNotNull { item ->
                        val id = item["id"] as? String ?: return@mapNotNull null
                        BypassDevice(id, item["label"] as? String ?: id)
                    },
                )
                result.success(null)
            }

            "getDeviceBypass" -> {
                val active = prefs.getActive(serverId)
                result.success(
                    mapOf(
                        "active" to (active != null),
                        "expiresAtMs" to (active?.expiresAtMs ?: 0L),
                    ),
                )
            }

            "disableDevices" -> {
                val seconds = (call.argument<Number>("seconds") ?: 0).toLong()
                run(result, serverId) { bypass ->
                    val outcome = bypass.disable(seconds)
                    if (outcome == BypassResult.OK) {
                        val expiresAtMs = prefs.getActive(serverId)?.expiresAtMs ?: 0L
                        DeviceRestore.schedule(context, serverId, expiresAtMs)
                    }
                    outcome
                }
            }

            "restoreDevices" -> run(result, serverId) { bypass ->
                val outcome = bypass.restore()
                if (outcome == BypassResult.OK) DeviceRestore.cancel(context, serverId)
                outcome
            }
        }
        return true
    }

    private fun run(
        result: MethodChannel.Result,
        serverId: String,
        action: (DeviceBypass) -> BypassResult,
    ) {
        scope.launch {
            val outcome = withContext(Dispatchers.IO) {
                val bypass = DeviceBypass.forServer(context, serverId) ?: return@withContext BypassResult.AUTH
                val outcome = action(bypass)
                if (outcome == BypassResult.AUTH) {
                    WidgetPrefs.getInstance(context).invalidateSidIfCurrent(serverId, bypass.usedSid)
                }
                outcome
            }
            if (outcome == BypassResult.OK) WidgetUpdateHelper.refreshWidgetsForServer(context, serverId)
            result.success(outcome.name.lowercase())
        }
    }

    companion object {
        private val METHODS = setOf(
            "getBypassDevices",
            "setBypassDevices",
            "getDeviceBypass",
            "disableDevices",
            "restoreDevices",
        )
    }
}
