package io.github.tsutsu3.pi_hole_client.widget.common

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Whether the phone itself has a network connection. */
object WidgetNetwork {

    /**
     * True when the phone has a network that can carry traffic. Pi-hole may
     * still be unreachable: then the problem is on the server side.
     */
    fun isPhoneOnline(context: Context): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return true
        val network = manager.activeNetwork ?: return false
        val capabilities = manager.getNetworkCapabilities(network) ?: return false
        return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /**
     * Status for a request that got no answer from Pi-hole: no network on
     * the phone, or Pi-hole not answering.
     */
    fun noAnswerStatus(context: Context): WidgetStatus =
        if (isPhoneOnline(context)) WidgetStatus.UNREACHABLE else WidgetStatus.NO_NETWORK
}
