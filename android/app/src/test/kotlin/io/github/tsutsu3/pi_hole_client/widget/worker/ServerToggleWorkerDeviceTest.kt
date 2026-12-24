package io.github.tsutsu3.pi_hole_client.widget.worker

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.workDataOf
import io.github.tsutsu3.pi_hole_client.widget.WidgetConstants
import io.github.tsutsu3.pi_hole_client.widget.WidgetUpdateHelper
import io.github.tsutsu3.pi_hole_client.widget.common.WidgetNetwork
import io.github.tsutsu3.pi_hole_client.widget.bypass.DeviceBypass
import io.github.tsutsu3.pi_hole_client.widget.bypass.DeviceRestore
import io.github.tsutsu3.pi_hole_client.widget.bypass.FakePihole
import io.github.tsutsu3.pi_hole_client.widget.data.AccessTimerPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.ActiveBypass
import io.github.tsutsu3.pi_hole_client.widget.data.BypassDevice
import io.github.tsutsu3.pi_hole_client.widget.data.BypassEntry
import io.github.tsutsu3.pi_hole_client.widget.data.DeviceBypassPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.WidgetPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.WidgetServer
import io.github.tsutsu3.pi_hole_client.widget.data.showNoNetworkToast
import io.github.tsutsu3.pi_hole_client.widget.data.showUnreachableToast
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkAll
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Widget tap with devices chosen in Disable timers. */
@RunWith(RobolectricTestRunner::class)
class ServerToggleWorkerDeviceTest {

    private lateinit var server: MockWebServer
    private lateinit var pihole: FakePihole
    private lateinit var context: Context
    private lateinit var serverId: String
    private lateinit var bypassPrefs: DeviceBypassPrefs
    private var blocking = "enabled"
    private val blockingPosts = mutableListOf<JSONObject>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        pihole = FakePihole()
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/dns/blocking") {
                    if (request.method == "POST") {
                        val body = JSONObject(request.body.readUtf8())
                        blockingPosts += body
                        blocking = if (body.getBoolean("blocking")) "enabled" else "disabled"
                    }
                    return MockResponse().setResponseCode(200).setBody("""{"blocking":"$blocking"}""")
                }
                return pihole.dispatch(request)
            }
        }
        server.start()
        serverId = server.url("/").toString().trimEnd('/')

        WidgetPrefs.clearInstanceForTest()
        val prefs = WidgetPrefs.getInstance(context)
        prefs.saveServers(
            listOf(
                WidgetServer(
                    serverId = serverId,
                    alias = "test",
                    address = serverId,
                    apiVersion = "v6",
                    allowUntrustedCert = false,
                    ignoreCertificateErrors = false,
                    pinnedCertificateSha256 = null,
                ),
            ),
        )
        prefs.updateSession(serverId, "sid")

        context.getSharedPreferences("device_bypass_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("access_timer_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        bypassPrefs = DeviceBypassPrefs.getInstance(context)

        mockkObject(WidgetUpdateHelper)
        every { WidgetUpdateHelper.enqueueServerPadd(any(), any(), any()) } returns Unit
        every { WidgetUpdateHelper.refreshWidgetsForServer(any(), any(), any(), any(), any()) } returns Unit
        every { WidgetUpdateHelper.scheduleDelayedRefresh(any(), any(), any()) } returns Unit
        mockkObject(DeviceRestore)
        every { DeviceRestore.schedule(any(), any(), any()) } returns Unit
        every { DeviceRestore.cancel(any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        server.shutdown()
        unmockkAll()
        WidgetPrefs.clearInstanceForTest()
    }

    private fun runWorker() = runBlocking {
        TestListenableWorkerBuilder<ServerToggleWorker>(context)
            .setInputData(workDataOf(WidgetConstants.EXTRA_SERVER_ID to serverId))
            .build()
            .doWork()
    }

    @Test
    fun tapTakesOnlyTheChosenDevicesOffBlocking() {
        bypassPrefs.setDevices(serverId, listOf(BypassDevice("aa:bb", "Phone")))

        runWorker()

        // Pi-hole stays enabled for everyone else.
        assertTrue(blockingPosts.isEmpty())
        val groupId = pihole.groups.getValue(DeviceBypass.GROUP_NAME)
        assertEquals(listOf(groupId), pihole.clients["aa:bb"]!!.groups)
        assertTrue(bypassPrefs.isActive(serverId))
        // The disable counts for the limit, and the restore is scheduled at X hours.
        assertTrue(AccessTimerPrefs.getInstance(context).lastDisableAtMs > 0L)
        verify { DeviceRestore.schedule(any(), serverId, match { it > System.currentTimeMillis() }) }
        // Shown as disabled, so the next tap enables.
        assertEquals(false, AccessTimerPrefs.getInstance(context).lastKnownBlockingEnabled(serverId))
    }

    @Test
    fun tapWhileDevicesAreOffPutsThemBack() {
        pihole.clients["aa:bb"] = FakePihole.Client(listOf(4), null)
        bypassPrefs.setActive(
            serverId,
            ActiveBypass(0L, listOf(BypassEntry("aa:bb", existed = true, groups = listOf(0), comment = null))),
        )

        runWorker()

        assertEquals(listOf(0), pihole.clients["aa:bb"]!!.groups)
        assertFalse(bypassPrefs.isActive(serverId))
        assertTrue(blockingPosts.isEmpty())
        verify { DeviceRestore.cancel(any(), serverId) }
        assertEquals(true, AccessTimerPrefs.getInstance(context).lastKnownBlockingEnabled(serverId))
    }

    @Test
    fun tapWhileDevicesAreOffAlsoEnablesAPiholeThatIsOff() {
        blocking = "disabled"
        bypassPrefs.setActive(
            serverId,
            ActiveBypass(0L, listOf(BypassEntry("aa:bb", existed = false, groups = emptyList(), comment = null))),
        )

        runWorker()

        assertFalse(bypassPrefs.isActive(serverId))
        assertEquals(true, blockingPosts.single().getBoolean("blocking"))
        assertEquals(true, AccessTimerPrefs.getInstance(context).lastKnownBlockingEnabled(serverId))
    }

    @Test
    fun withPiholeAlreadyOffTheTapEnablesItAsUsual() {
        blocking = "disabled"
        bypassPrefs.setDevices(serverId, listOf(BypassDevice("aa:bb", "Phone")))

        runWorker()

        assertEquals(true, blockingPosts.single().getBoolean("blocking"))
        assertFalse(bypassPrefs.isActive(serverId))
    }

    @Test
    fun authFailureWhileTakingDevicesOffAsksToLogIn() {
        pihole.failures["GET /api/groups"] = 401
        bypassPrefs.setDevices(serverId, listOf(BypassDevice("aa:bb", "Phone")))

        runWorker()

        assertFalse(WidgetPrefs.getInstance(context).hasUsableSession(serverId))
        assertFalse(bypassPrefs.isActive(serverId))
    }

    @Test
    fun authFailureWhilePuttingDevicesBackAsksToLogIn() {
        pihole.failures["PUT /api/clients/"] = 401
        bypassPrefs.setActive(
            serverId,
            ActiveBypass(0L, listOf(BypassEntry("aa:bb", existed = true, groups = listOf(0), comment = null))),
        )

        runWorker()

        assertFalse(WidgetPrefs.getInstance(context).hasUsableSession(serverId))
        assertTrue(bypassPrefs.isActive(serverId))
    }

    @Test
    fun failedDisableLeavesPiholeOn() {
        pihole.failures["POST /api/clients"] = 500
        bypassPrefs.setDevices(serverId, listOf(BypassDevice("aa:bb", "Phone")))

        runWorker()

        assertFalse(bypassPrefs.isActive(serverId))
        assertEquals(0L, AccessTimerPrefs.getInstance(context).lastDisableAtMs)
        assertEquals(true, AccessTimerPrefs.getInstance(context).lastKnownBlockingEnabled(serverId))
    }

    @Test
    fun tapWithThePhoneOfflineSaysThereIsNoNetwork() {
        mockToasts()
        mockkObject(WidgetNetwork)
        every { WidgetNetwork.isPhoneOnline(any()) } returns false
        server.shutdown()

        runWorker()

        verify { showNoNetworkToast(any()) }
        verify(exactly = 0) { showUnreachableToast(any()) }
    }

    @Test
    fun tapWithPiholeDownSaysItIsUnreachable() {
        mockToasts()
        mockkObject(WidgetNetwork)
        every { WidgetNetwork.isPhoneOnline(any()) } returns true
        server.shutdown()

        runWorker()

        verify { showUnreachableToast(any()) }
        verify(exactly = 0) { showNoNetworkToast(any()) }
    }

    // Robolectric can't load the toast strings: only check which one is shown.
    private fun mockToasts() {
        mockkStatic("io.github.tsutsu3.pi_hole_client.widget.data.AccessTimerPrefsKt")
        every { showNoNetworkToast(any()) } returns Unit
        every { showUnreachableToast(any()) } returns Unit
    }
}
