package io.github.tsutsu3.pi_hole_client.widget.worker

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.util.Log
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.state.updateAppWidgetState
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import io.github.tsutsu3.pi_hole_client.widget.WidgetConstants
import io.github.tsutsu3.pi_hole_client.widget.WidgetDebugConfig
import io.github.tsutsu3.pi_hole_client.widget.WidgetUpdateHelper
import io.github.tsutsu3.pi_hole_client.widget.common.PiHoleApiClient
import io.github.tsutsu3.pi_hole_client.widget.common.piholeUrl
import io.github.tsutsu3.pi_hole_client.widget.common.ToggleWidgetState
import io.github.tsutsu3.pi_hole_client.widget.common.WidgetNetwork
import io.github.tsutsu3.pi_hole_client.widget.common.WidgetStatus
import io.github.tsutsu3.pi_hole_client.widget.common.parseBlockingStatus
import io.github.tsutsu3.pi_hole_client.widget.bypass.BypassResult
import io.github.tsutsu3.pi_hole_client.widget.bypass.DeviceBypass
import io.github.tsutsu3.pi_hole_client.widget.bypass.DeviceRestore
import io.github.tsutsu3.pi_hole_client.widget.data.AccessTimerPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.BlockingCountdown
import io.github.tsutsu3.pi_hole_client.widget.data.DeviceBypassPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.showCooldownToast
import io.github.tsutsu3.pi_hole_client.widget.data.showNoNetworkToast
import io.github.tsutsu3.pi_hole_client.widget.data.showUnreachableToast
import io.github.tsutsu3.pi_hole_client.widget.data.WidgetPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.updateFromToggle
import io.github.tsutsu3.pi_hole_client.widget.data.updateStatusFrom
import io.github.tsutsu3.pi_hole_client.widget.ui.compact.CompactGlanceWidget
import io.github.tsutsu3.pi_hole_client.widget.ui.compact.CompactWidgetProvider
import io.github.tsutsu3.pi_hole_client.widget.ui.stats.PiHoleGlanceWidget
import io.github.tsutsu3.pi_hole_client.widget.ui.stats.PiHoleWidgetProvider
import io.github.tsutsu3.pi_hole_client.widget.ui.toggle.ToggleGlanceWidget
import io.github.tsutsu3.pi_hole_client.widget.ui.toggle.ToggleWidgetProvider
import org.json.JSONException
import org.json.JSONObject

/**
 * Per-server worker that toggles Pi-hole blocking for [serverId] and updates all
 * Toggle widget instances bound to that server.
 *
 * After a successful toggle it also enqueues [ServerPaddWorker] so the Stats and
 * Compact widgets reflect the new blocking state without an additional user action.
 *
 * Uses [ExistingWorkPolicy.KEEP] so a rapid double-tap cannot cancel an in-flight
 * toggle and leave Pi-hole in an inconsistent state.
 */
class ServerToggleWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "ServerToggleWorker"
    }

    override suspend fun doWork(): Result {
        val serverId = inputData.getString(WidgetConstants.EXTRA_SERVER_ID)
            ?: return Result.failure()

        val prefs = WidgetPrefs.getInstance(applicationContext)
        val server = prefs.getServerInfo(serverId)
        if (server == null) {
            if (WidgetDebugConfig.DEBUG) Log.w(TAG, "No server info for $serverId")
            // The server was removed; let the refresh workers reset its widgets.
            WidgetUpdateHelper.refreshWidgetsForServer(applicationContext, serverId)
            return Result.success()
        }

        if (server.apiVersion != "v6") {
            if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Unsupported API version: ${server.apiVersion}")
            broadcast(serverId, prefs, errorState(serverId, server.alias))
            return Result.success()
        }

        if (!prefs.hasUsableSession(serverId)) {
            broadcast(serverId, prefs, ToggleWidgetState(serverId, server.alias, WidgetStatus.AUTH_REQUIRED, false))
            return Result.success()
        }

        val sid = prefs.getSid(serverId)

        val client = PiHoleApiClient(
            allowUntrustedCert = server.allowUntrustedCert,
            ignoreCertificateErrors = server.ignoreCertificateErrors,
            pinnedCertificateSha256 = server.pinnedCertificateSha256,
        )
        if (!client.canConnect(server.address)) {
            if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Certificate pin required for widget")
            broadcast(serverId, prefs, errorState(serverId, server.alias))
            return Result.success()
        }

        val statusResp = client.getWithRetry(piholeUrl(server.address, "/api/dns/blocking"), sid)

        if (PiHoleApiClient.isAuthFailure(statusResp.statusCode)) {
            if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Auth failure: ${statusResp.statusCode}")
            if (!prefs.invalidateSidIfCurrent(serverId, sid)) {
                // The stored SID changed meanwhile; whoever changed it already queued a refresh.
                return Result.success()
            }
            broadcast(serverId, prefs, ToggleWidgetState(serverId, server.alias, WidgetStatus.AUTH_REQUIRED, false))
            return Result.success()
        }
        if (statusResp.statusCode !in 200..299) {
            if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Get status failed: status=${statusResp.statusCode}")
            if (statusResp.statusCode < 0) {
                // Pi-hole unreachable (no network, timeout, TLS...): tell the user.
                // During the cooldown a disable would be refused anyway, so say that
                // unless Pi-hole was known to be disabled (the tap meant "enable").
                val timer = AccessTimerPrefs.getInstance(applicationContext)
                val remainingMs = timer.cooldownRemainingMs()
                val status = WidgetNetwork.noAnswerStatus(applicationContext)
                if (remainingMs > 0L && timer.lastKnownBlockingEnabled(serverId) != false) {
                    showCooldownToast(applicationContext, remainingMs)
                } else if (status == WidgetStatus.NO_NETWORK) {
                    showNoNetworkToast(applicationContext)
                } else {
                    showUnreachableToast(applicationContext)
                }
                broadcast(serverId, prefs, ToggleWidgetState(serverId, server.alias, status, false))
                return Result.success()
            }
            broadcast(serverId, prefs, errorState(serverId, server.alias))
            return Result.success()
        }

        try {
            val currentBlocking = JSONObject(statusResp.body).optString("blocking")
            val bypassPrefs = DeviceBypassPrefs.getInstance(applicationContext)
            val bypass = DeviceBypass(serverId, server.address, sid, client, bypassPrefs)

            // Some devices are off blocking: the tap puts them back on.
            if (bypassPrefs.isActive(serverId)) {
                return enableDevices(serverId, server.alias, server.address, prefs, client, bypass, sid, currentBlocking)
            }

            val nextBlocking = currentBlocking != "enabled"

            // Internet access timer: a disable lasts X hours and is allowed at
            // most once every Y hours. Re-enabling is always allowed.
            val accessTimer = AccessTimerPrefs.getInstance(applicationContext)
            if (!nextBlocking) {
                val remainingMs = accessTimer.cooldownRemainingMs()
                if (remainingMs > 0L) {
                    showCooldownToast(applicationContext, remainingMs)
                    broadcast(
                        serverId,
                        prefs,
                        ToggleWidgetState(serverId, server.alias, parseBlockingStatus(currentBlocking), true),
                    )
                    return Result.success()
                }
            }

            // Devices chosen in Disable timers: take only those off blocking.
            if (!nextBlocking && bypassPrefs.getDevices(serverId).isNotEmpty()) {
                return disableDevices(serverId, server.alias, prefs, bypass, sid, accessTimer)
            }

            val body = JSONObject()
            body.put("blocking", nextBlocking)
            // X = 0: disable indefinitely (no timer), as in the original app.
            val disableSeconds = if (nextBlocking) 0L else accessTimer.disableSeconds
            body.put("timer", if (disableSeconds > 0L) disableSeconds else JSONObject.NULL)
            val toggleResp = client.post(piholeUrl(server.address, "/api/dns/blocking"), sid, body.toString())

            if (PiHoleApiClient.isAuthFailure(toggleResp.statusCode)) {
                if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Auth failure in toggle: ${toggleResp.statusCode}")
                if (!prefs.invalidateSidIfCurrent(serverId, sid)) {
                    // The stored SID changed meanwhile; whoever changed it already queued a refresh.
                    return Result.success()
                }
                broadcast(serverId, prefs, ToggleWidgetState(serverId, server.alias, WidgetStatus.AUTH_REQUIRED, false))
                return Result.success()
            }

            val finalStatus = if (toggleResp.statusCode in 200..299) {
                if (nextBlocking) WidgetStatus.BLOCKING_ON else WidgetStatus.BLOCKING_OFF
            } else {
                if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Toggle POST failed: status=${toggleResp.statusCode}")
                parseBlockingStatus(currentBlocking)
            }

            if (toggleResp.statusCode in 200..299) {
                // When Pi-hole turns back on, for the countdown on the widgets.
                val endsAtMs = try {
                    BlockingCountdown.endFrom(JSONObject(toggleResp.body))
                } catch (e: JSONException) {
                    if (nextBlocking) null else if (disableSeconds > 0L) System.currentTimeMillis() + disableSeconds * 1000L else 0L
                }
                BlockingCountdown.getInstance(applicationContext).setPiholeEnd(serverId, endsAtMs)
            }

            broadcast(serverId, prefs, ToggleWidgetState(serverId, server.alias, finalStatus, true))

            if (toggleResp.statusCode in 200..299) {
                if (!nextBlocking) {
                    accessTimer.recordDisable()
                    // Refresh widgets when Pi-hole re-enables itself after X hours.
                    if (disableSeconds > 0L) {
                        WidgetUpdateHelper.scheduleDelayedRefresh(
                            applicationContext,
                            serverId,
                            disableSeconds,
                        )
                    }
                }
                // Immediately reflect the new blocking state in Stats and Compact widgets
                // so they update in sync with the Toggle widget without waiting for PADD.
                broadcastStatusToStatsWidgets(serverId, prefs, finalStatus)
                // Pi-hole resets TLS connections for up to ~1-2 s after a blocking toggle.
                // Full PADD refresh (stats counts, uptime, etc.) runs after stabilization.
                WidgetUpdateHelper.enqueueServerPadd(applicationContext, serverId, 1000L)
            }
        } catch (e: JSONException) {
            if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Invalid JSON response: ${e.message}")
            broadcast(serverId, prefs, errorState(serverId, server.alias))
        }

        return Result.success()
    }

    /**
     * Takes the devices chosen in Disable timers off blocking for X hours
     * (Pi-hole stays enabled for everyone else).
     */
    private suspend fun disableDevices(
        serverId: String,
        alias: String,
        prefs: WidgetPrefs,
        bypass: DeviceBypass,
        sid: String?,
        accessTimer: AccessTimerPrefs,
    ): Result {
        when (bypass.disable(accessTimer.disableSeconds)) {
            BypassResult.AUTH -> return authFailed(serverId, alias, prefs, sid)
            BypassResult.OK -> {
                accessTimer.recordDisable()
                val expiresAtMs = DeviceBypassPrefs.getInstance(applicationContext).getActive(serverId)?.expiresAtMs ?: 0L
                DeviceRestore.schedule(applicationContext, serverId, expiresAtMs)
            }
            BypassResult.UNREACHABLE -> showUnreachableToast(applicationContext)
            BypassResult.FAILED -> if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Device disable failed")
        }
        // Pi-hole is still enabled; the devices being off shows as "disabled".
        finishDeviceChange(serverId, alias, prefs, WidgetStatus.BLOCKING_ON)
        return Result.success()
    }

    /** Puts the devices back on blocking, and enables Pi-hole if it is off too. */
    private suspend fun enableDevices(
        serverId: String,
        alias: String,
        address: String,
        prefs: WidgetPrefs,
        client: PiHoleApiClient,
        bypass: DeviceBypass,
        sid: String?,
        currentBlocking: String,
    ): Result {
        var status = parseBlockingStatus(currentBlocking)
        when (bypass.restore()) {
            BypassResult.AUTH -> return authFailed(serverId, alias, prefs, sid)
            BypassResult.OK -> {
                DeviceRestore.cancel(applicationContext, serverId)
                if (currentBlocking != "enabled") {
                    val body = JSONObject().put("blocking", true).put("timer", JSONObject.NULL)
                    val resp = client.post(piholeUrl(address, "/api/dns/blocking"), sid, body.toString())
                    if (PiHoleApiClient.isAuthFailure(resp.statusCode)) return authFailed(serverId, alias, prefs, sid)
                    if (resp.statusCode in 200..299) status = WidgetStatus.BLOCKING_ON
                }
            }
            BypassResult.UNREACHABLE -> showUnreachableToast(applicationContext)
            BypassResult.FAILED -> if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Device restore failed")
        }
        finishDeviceChange(serverId, alias, prefs, status)
        return Result.success()
    }

    private suspend fun finishDeviceChange(serverId: String, alias: String, prefs: WidgetPrefs, status: WidgetStatus) {
        broadcast(serverId, prefs, ToggleWidgetState(serverId, alias, status, true))
        broadcastStatusToStatsWidgets(serverId, prefs, status)
        WidgetUpdateHelper.enqueueServerPadd(applicationContext, serverId, 1000L)
    }

    private suspend fun authFailed(serverId: String, alias: String, prefs: WidgetPrefs, sid: String?): Result {
        if (!prefs.invalidateSidIfCurrent(serverId, sid)) {
            // The stored SID changed meanwhile; whoever changed it already queued a refresh.
            return Result.success()
        }
        broadcast(serverId, prefs, ToggleWidgetState(serverId, alias, WidgetStatus.AUTH_REQUIRED, false))
        return Result.success()
    }

    private suspend fun broadcast(serverId: String, prefs: WidgetPrefs, toggleState: ToggleWidgetState) {
        val state = toggleState.copy(
            status = DeviceBypassPrefs.getInstance(applicationContext).effectiveStatus(serverId, toggleState.status),
        )
        AccessTimerPrefs.getInstance(applicationContext).rememberStatus(serverId, state.status)
        val manager = AppWidgetManager.getInstance(applicationContext)
        val glanceManager = GlanceAppWidgetManager(applicationContext)
        val toggleIds = prefs.getWidgetIdsForServer(
            manager.getAppWidgetIds(ComponentName(applicationContext, ToggleWidgetProvider::class.java)),
            serverId,
        )
        for (widgetId in toggleIds) {
            val glanceId = runCatching { glanceManager.getGlanceIdBy(widgetId) }.getOrNull() ?: continue
            updateAppWidgetState(applicationContext, glanceId) { it.updateFromToggle(state) }
            ToggleGlanceWidget().update(applicationContext, glanceId)
        }
    }

    private suspend fun broadcastStatusToStatsWidgets(
        serverId: String,
        prefs: WidgetPrefs,
        globalStatus: WidgetStatus,
    ) {
        val status = DeviceBypassPrefs.getInstance(applicationContext).effectiveStatus(serverId, globalStatus)
        val manager = AppWidgetManager.getInstance(applicationContext)
        val glanceManager = GlanceAppWidgetManager(applicationContext)
        val statsIds = prefs.getWidgetIdsForServer(
            manager.getAppWidgetIds(ComponentName(applicationContext, PiHoleWidgetProvider::class.java)),
            serverId,
        )
        val compactIds = prefs.getWidgetIdsForServer(
            manager.getAppWidgetIds(ComponentName(applicationContext, CompactWidgetProvider::class.java)),
            serverId,
        )
        for (widgetId in statsIds) {
            val glanceId = runCatching { glanceManager.getGlanceIdBy(widgetId) }.getOrNull() ?: continue
            updateAppWidgetState(applicationContext, glanceId) { it.updateStatusFrom(status) }
            PiHoleGlanceWidget().update(applicationContext, glanceId)
        }
        for (widgetId in compactIds) {
            val glanceId = runCatching { glanceManager.getGlanceIdBy(widgetId) }.getOrNull() ?: continue
            updateAppWidgetState(applicationContext, glanceId) { it.updateStatusFrom(status) }
            CompactGlanceWidget().update(applicationContext, glanceId)
        }
    }

    private fun errorState(serverId: String, serverName: String) =
        ToggleWidgetState(serverId, serverName, WidgetStatus.ERROR, false)
}
