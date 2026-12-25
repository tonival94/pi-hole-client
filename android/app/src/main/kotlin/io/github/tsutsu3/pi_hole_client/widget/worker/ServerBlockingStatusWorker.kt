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
import io.github.tsutsu3.pi_hole_client.widget.data.AccessTimerPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.BlockingCountdown
import io.github.tsutsu3.pi_hole_client.widget.data.DeviceBypassPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.WidgetPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.updateFromToggle
import io.github.tsutsu3.pi_hole_client.widget.ui.toggle.ToggleGlanceWidget
import io.github.tsutsu3.pi_hole_client.widget.ui.toggle.ToggleWidgetProvider
import org.json.JSONException
import org.json.JSONObject

/**
 * Per-server worker that reads `/api/dns/blocking` once and updates all Toggle widget
 * instances bound to [serverId].
 *
 * Replaces the old per-widget [ToggleWidgetWorker] refresh path. A single API call
 * serves every Toggle widget regardless of how many instances share the same server.
 */
class ServerBlockingStatusWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    companion object {
        private const val TAG = "ServerBlockingStatusWorker"
    }

    override suspend fun doWork(): Result {
        val serverId = inputData.getString(WidgetConstants.EXTRA_SERVER_ID)
            ?: return Result.failure()

        val prefs = WidgetPrefs.getInstance(applicationContext)
        val server = prefs.getServerInfo(serverId)
        if (server == null) {
            if (WidgetDebugConfig.DEBUG) Log.w(TAG, "No server info for $serverId")
            resetRemovedServerWidgets(serverId, prefs)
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

        val resp = client.getWithRetry(piholeUrl(server.address, "/api/dns/blocking"), sid)

        if (PiHoleApiClient.isAuthFailure(resp.statusCode) &&
            !prefs.invalidateSidIfCurrent(serverId, sid)
        ) {
            // The stored SID changed meanwhile; whoever changed it already queued a refresh.
            return Result.success()
        }

        val state = when {
            PiHoleApiClient.isAuthFailure(resp.statusCode) -> {
                if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Auth failure: ${resp.statusCode}")
                ToggleWidgetState(serverId, server.alias, WidgetStatus.AUTH_REQUIRED, false)
            }
            resp.statusCode < 0 -> {
                if (WidgetDebugConfig.DEBUG) Log.w(TAG, "No answer from Pi-hole")
                ToggleWidgetState(serverId, server.alias, WidgetNetwork.noAnswerStatus(applicationContext), false)
            }
            resp.statusCode !in 200..299 -> {
                if (WidgetDebugConfig.DEBUG) Log.w(TAG, "API request failed: status=${resp.statusCode}")
                errorState(serverId, server.alias)
            }
            else -> {
                try {
                    val json = JSONObject(resp.body)
                    rememberEnd(serverId, BlockingCountdown.endFrom(json))
                    ToggleWidgetState(serverId, server.alias, parseBlockingStatus(json.optString("blocking")), true)
                } catch (e: JSONException) {
                    if (WidgetDebugConfig.DEBUG) Log.w(TAG, "Invalid JSON response: ${e.message}")
                    errorState(serverId, server.alias)
                }
            }
        }

        broadcast(serverId, prefs, state)
        return Result.success()
    }

    /** Saves when Pi-hole turns back on, and refreshes the widgets then. */
    private fun rememberEnd(serverId: String, endsAtMs: Long?) {
        BlockingCountdown.getInstance(applicationContext).setPiholeEnd(serverId, endsAtMs)
        if (endsAtMs != null && endsAtMs > 0L) {
            val delaySeconds = (endsAtMs - System.currentTimeMillis()) / 1000L + 2L
            if (delaySeconds > 0L) {
                WidgetUpdateHelper.scheduleDelayedRefresh(applicationContext, serverId, delaySeconds)
            }
        }
    }

    private suspend fun broadcast(serverId: String, prefs: WidgetPrefs, toggleState: ToggleWidgetState) {
        val state = toggleState.copy(
            status = DeviceBypassPrefs.getInstance(applicationContext).effectiveStatus(serverId, toggleState.status),
        )
        AccessTimerPrefs.getInstance(applicationContext).rememberStatus(serverId, state.status)
        val glanceManager = GlanceAppWidgetManager(applicationContext)
        for (widgetId in boundToggleIds(serverId, prefs)) {
            val glanceId = runCatching { glanceManager.getGlanceIdBy(widgetId) }.getOrNull() ?: continue
            updateAppWidgetState(applicationContext, glanceId) { it.updateFromToggle(state) }
            ToggleGlanceWidget().update(applicationContext, glanceId)
        }
    }

    /**
     * Unbinds and blanks widgets whose server was removed in the app, so they
     * show the unconfigured state and can be set up again.
     */
    private suspend fun resetRemovedServerWidgets(serverId: String, prefs: WidgetPrefs) {
        val glanceManager = GlanceAppWidgetManager(applicationContext)
        for (widgetId in boundToggleIds(serverId, prefs)) {
            prefs.clearWidget(widgetId)
            val glanceId = runCatching { glanceManager.getGlanceIdBy(widgetId) }.getOrNull() ?: continue
            updateAppWidgetState(applicationContext, glanceId) { it.clear() }
            ToggleGlanceWidget().update(applicationContext, glanceId)
        }
    }

    private fun boundToggleIds(serverId: String, prefs: WidgetPrefs): IntArray {
        val manager = AppWidgetManager.getInstance(applicationContext)
        return prefs.getWidgetIdsForServer(
            manager.getAppWidgetIds(ComponentName(applicationContext, ToggleWidgetProvider::class.java)),
            serverId,
        )
    }

    private fun errorState(serverId: String, serverName: String) =
        ToggleWidgetState(serverId, serverName, WidgetStatus.ERROR, false)
}
