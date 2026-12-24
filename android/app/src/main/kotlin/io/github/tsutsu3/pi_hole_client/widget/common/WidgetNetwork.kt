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
        // A VPN (e.g. always-on WireGuard) stays "connected" even when the phone
        // has no Wi-Fi or mobile data under it, so look at the real networks.
        // allNetworks is deprecated, but it is the simple way to list them
        // without registering a callback.
        @Suppress("DEPRECATION")
        val networks = manager.allNetworks
        return networks.any { network ->
            val capabilities = manager.getNetworkCapabilities(network) ?: return@any false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                !capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
        }
    }

    /**
     * Status for a request that got no answer from Pi-hole: no network on
     * the phone, or Pi-hole not answering.
     */
    fun noAnswerStatus(context: Context): WidgetStatus =
        if (isPhoneOnline(context)) WidgetStatus.UNREACHABLE else WidgetStatus.NO_NETWORK
}
