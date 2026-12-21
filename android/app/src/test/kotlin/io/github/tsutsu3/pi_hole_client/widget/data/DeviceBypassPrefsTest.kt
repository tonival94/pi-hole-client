package io.github.tsutsu3.pi_hole_client.widget.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.tsutsu3.pi_hole_client.widget.common.WidgetStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class DeviceBypassPrefsTest {

    private lateinit var context: Context
    private lateinit var prefs: DeviceBypassPrefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("device_bypass_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = DeviceBypassPrefs.getInstance(context)
    }

    @Test
    fun devicesAreStoredPerServerWithoutBlanksOrDuplicates() {
        prefs.setDevices(
            "a",
            listOf(BypassDevice("aa:bb", "Phone"), BypassDevice("aa:bb", "Again"), BypassDevice(" ", "Blank")),
        )

        assertEquals(listOf(BypassDevice("aa:bb", "Phone")), prefs.getDevices("a"))
        assertEquals(emptyList<BypassDevice>(), prefs.getDevices("b"))
    }

    @Test
    fun emptyDeviceListClearsTheChoice() {
        prefs.setDevices("a", listOf(BypassDevice("aa:bb", "Phone")))
        prefs.setDevices("a", emptyList())

        assertEquals(emptyList<BypassDevice>(), prefs.getDevices("a"))
    }

    @Test
    fun badStoredDevicesReadAsNone() {
        context.getSharedPreferences("device_bypass_prefs", Context.MODE_PRIVATE)
            .edit().putString("devices_a", "not json").commit()

        assertEquals(emptyList<BypassDevice>(), prefs.getDevices("a"))
    }

    @Test
    fun activeBypassRoundTrips() {
        val active = ActiveBypass(
            expiresAtMs = 1_000L,
            entries = listOf(
                BypassEntry("aa:bb", existed = true, groups = listOf(0, 3), comment = "phone"),
                BypassEntry("10.0.0.2", existed = false, groups = emptyList(), comment = null),
            ),
        )

        prefs.setActive("a", active)

        assertEquals(active, prefs.getActive("a"))
        assertTrue(prefs.isActive("a"))
        assertEquals(listOf("a"), prefs.activeServerIds())

        prefs.setActive("a", null)
        assertNull(prefs.getActive("a"))
        assertFalse(prefs.isActive("a"))
        assertEquals(emptyList<String>(), prefs.activeServerIds())
    }

    @Test
    fun activeWithoutEntriesIsCleared() {
        prefs.setActive("a", ActiveBypass(1L, emptyList()))

        assertFalse(prefs.isActive("a"))
    }

    @Test
    fun badStoredStateReadsAsNotActive() {
        context.getSharedPreferences("device_bypass_prefs", Context.MODE_PRIVATE)
            .edit().putString("active_a", "{}").commit()

        assertNull(prefs.getActive("a"))
    }

    @Test
    fun overdueOnlyWithAnEndTimeInThePast() {
        assertTrue(ActiveBypass(1_000L, emptyList()).isOverdue(nowMs = 2_000L))
        assertFalse(ActiveBypass(3_000L, emptyList()).isOverdue(nowMs = 2_000L))
        assertFalse(ActiveBypass(0L, emptyList()).isOverdue(nowMs = 2_000L))
    }

    @Test
    fun devicesOffBlockingShowAsDisabled() {
        assertEquals(WidgetStatus.BLOCKING_ON, prefs.effectiveStatus("a", WidgetStatus.BLOCKING_ON))

        prefs.setActive("a", ActiveBypass(0L, listOf(BypassEntry("aa:bb", true, listOf(0), null))))

        assertEquals(WidgetStatus.BLOCKING_OFF, prefs.effectiveStatus("a", WidgetStatus.BLOCKING_ON))
        assertEquals(WidgetStatus.ERROR, prefs.effectiveStatus("a", WidgetStatus.ERROR))
        assertEquals(WidgetStatus.BLOCKING_ON, prefs.effectiveStatus("b", WidgetStatus.BLOCKING_ON))
    }
}
