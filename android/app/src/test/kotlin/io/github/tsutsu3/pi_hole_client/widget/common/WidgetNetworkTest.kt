package io.github.tsutsu3.pi_hole_client.widget.common

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import io.github.tsutsu3.pi_hole_client.R
import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WidgetNetworkTest {

    private fun context(manager: ConnectivityManager?): Context = mockk {
        every { getSystemService(ConnectivityManager::class.java) } returns manager
    }

    private fun caps(internet: Boolean, vpn: Boolean = false): NetworkCapabilities = mockk {
        every { hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) } returns internet
        every { hasTransport(NetworkCapabilities.TRANSPORT_VPN) } returns vpn
    }

    /** A phone with these networks (null capabilities = network gone meanwhile). */
    @Suppress("DEPRECATION")
    private fun manager(vararg networks: NetworkCapabilities?): ConnectivityManager {
        val list = networks.map { mockk<Network>() to it }
        return mockk {
            every { allNetworks } returns list.map { it.first }.toTypedArray()
            list.forEach { (network, capabilities) ->
                every { getNetworkCapabilities(network) } returns capabilities
            }
        }
    }

    @Test
    fun noNetworkMeansNoNetwork() {
        val ctx = context(manager())

        assertFalse(WidgetNetwork.isPhoneOnline(ctx))
        assertEquals(WidgetStatus.NO_NETWORK, WidgetNetwork.noAnswerStatus(ctx))
    }

    @Test
    fun networkWithoutInternetMeansNoNetwork() {
        assertFalse(WidgetNetwork.isPhoneOnline(context(manager(caps(internet = false)))))
        assertFalse(WidgetNetwork.isPhoneOnline(context(manager(null))))
    }

    @Test
    fun aVpnAloneMeansNoNetwork() {
        // Always-on VPN with no Wi-Fi or mobile data under it.
        val ctx = context(manager(caps(internet = true, vpn = true)))

        assertFalse(WidgetNetwork.isPhoneOnline(ctx))
        assertEquals(WidgetStatus.NO_NETWORK, WidgetNetwork.noAnswerStatus(ctx))
    }

    @Test
    fun aVpnOverWifiIsOnline() {
        val ctx = context(manager(caps(internet = true, vpn = true), caps(internet = true)))

        assertTrue(WidgetNetwork.isPhoneOnline(ctx))
        assertEquals(WidgetStatus.UNREACHABLE, WidgetNetwork.noAnswerStatus(ctx))
    }

    @Test
    fun onlinePhoneMeansPiholeIsNotAnswering() {
        val ctx = context(manager(caps(internet = true)))

        assertTrue(WidgetNetwork.isPhoneOnline(ctx))
        assertEquals(WidgetStatus.UNREACHABLE, WidgetNetwork.noAnswerStatus(ctx))
    }

    @Test
    fun withoutConnectivityServiceThePhoneCountsAsOnline() {
        assertTrue(WidgetNetwork.isPhoneOnline(context(null)))
    }
}

class WidgetThemeIconTest {

    @Test
    fun eachReasonForNoStatusHasItsOwnIcon() {
        assertEquals(R.drawable.widget_icon_shield_no_network, WidgetTheme.toggleIcon(WidgetStatus.NO_NETWORK, false))
        assertEquals(R.drawable.widget_icon_shield_unreachable, WidgetTheme.toggleIcon(WidgetStatus.UNREACHABLE, false))
        assertEquals(R.drawable.widget_icon_shield_auth, WidgetTheme.toggleIcon(WidgetStatus.AUTH_REQUIRED, false))
        assertEquals(R.drawable.widget_icon_shield_disabled, WidgetTheme.toggleIcon(WidgetStatus.ERROR, false))
    }

    @Test
    fun blockingStatesKeepTheirIcons() {
        assertEquals(R.drawable.widget_icon_shield_on, WidgetTheme.toggleIcon(WidgetStatus.BLOCKING_ON, true))
        assertEquals(R.drawable.widget_icon_shield_off, WidgetTheme.toggleIcon(WidgetStatus.BLOCKING_OFF, true))
        assertEquals(R.drawable.widget_icon_shield_failure, WidgetTheme.toggleIcon(WidgetStatus.BLOCKING_FAILURE, true))
        assertEquals(R.drawable.widget_icon_shield_disabled, WidgetTheme.toggleIcon(WidgetStatus.BLOCKING_ON, false))
        assertEquals(R.drawable.widget_icon_shield_disabled, WidgetTheme.toggleIcon(WidgetStatus.ERROR, true))
    }

    @Test
    fun noStatusStatesUseTheGreyButton() {
        listOf(WidgetStatus.NO_NETWORK, WidgetStatus.UNREACHABLE, WidgetStatus.AUTH_REQUIRED, WidgetStatus.ERROR)
            .forEach { assertEquals(R.color.widget_action_button_disabled, WidgetTheme.toggleBackground(it, true)) }
    }
}
