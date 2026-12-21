package io.github.tsutsu3.pi_hole_client.widget.bypass

import android.app.AlarmManager
import android.content.Context
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.TestListenableWorkerBuilder
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import io.github.tsutsu3.pi_hole_client.widget.WidgetConstants
import io.github.tsutsu3.pi_hole_client.widget.WidgetUpdateHelper
import io.github.tsutsu3.pi_hole_client.widget.data.ActiveBypass
import io.github.tsutsu3.pi_hole_client.widget.data.BypassEntry
import io.github.tsutsu3.pi_hole_client.widget.data.DeviceBypassPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.WidgetPrefs
import io.github.tsutsu3.pi_hole_client.widget.data.WidgetServer
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class DeviceRestoreTest {

    private lateinit var context: Context
    private lateinit var server: MockWebServer
    private lateinit var pihole: FakePihole
    private lateinit var serverId: String
    private lateinit var bypassPrefs: DeviceBypassPrefs

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        pihole = FakePihole()
        server = MockWebServer()
        server.dispatcher = pihole
        server.start()
        serverId = server.url("/").toString().trimEnd('/')

        WidgetPrefs.clearInstanceForTest()
        WidgetPrefs.getInstance(context).saveServers(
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
        WidgetPrefs.getInstance(context).updateSession(serverId, "sid")
        context.getSharedPreferences("device_bypass_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        bypassPrefs = DeviceBypassPrefs.getInstance(context)

        mockkObject(WidgetUpdateHelper)
        every { WidgetUpdateHelper.refreshWidgetsForServer(any(), any(), any(), any(), any()) } returns Unit
    }

    @After
    fun tearDown() {
        server.shutdown()
        unmockkAll()
        WidgetPrefs.clearInstanceForTest()
    }

    private fun startBypass(expiresAtMs: Long) {
        pihole.clients["aa:bb"] = FakePihole.Client(listOf(4), null)
        bypassPrefs.setActive(
            serverId,
            ActiveBypass(expiresAtMs, listOf(BypassEntry("aa:bb", existed = true, groups = listOf(0), comment = null))),
        )
    }

    private fun restoreWork(): List<WorkInfo> =
        WorkManager.getInstance(context).getWorkInfosForUniqueWork("device_restore_$serverId").get()

    @Test
    fun scheduleSetsAnAlarmAndABackupJob() {
        val at = System.currentTimeMillis() + 60_000L

        DeviceRestore.schedule(context, serverId, at)

        val alarms = shadowOf(context.getSystemService(AlarmManager::class.java))
        assertEquals(at, alarms.nextScheduledAlarm!!.triggerAtTime)
        assertEquals(1, restoreWork().size)

        DeviceRestore.cancel(context, serverId)

        assertNull(alarms.nextScheduledAlarm)
        assertEquals(WorkInfo.State.CANCELLED, restoreWork().single().state)
    }

    @Test
    fun noEndTimeSchedulesNothing() {
        DeviceRestore.schedule(context, serverId, 0L)

        assertNull(shadowOf(context.getSystemService(AlarmManager::class.java)).nextScheduledAlarm)
        assertTrue(restoreWork().isEmpty())
    }

    @Test
    fun restoreIfDuePutsBackAnOverdueDisable() {
        startBypass(expiresAtMs = 1L)

        assertEquals(BypassResult.OK, DeviceRestore.restoreIfDue(context, serverId))

        assertEquals(listOf(0), pihole.clients["aa:bb"]!!.groups)
        assertFalse(bypassPrefs.isActive(serverId))
    }

    @Test
    fun restoreIfDueLeavesARunningDisable() {
        startBypass(expiresAtMs = System.currentTimeMillis() + 60_000L)

        assertNull(DeviceRestore.restoreIfDue(context, serverId))
        assertTrue(bypassPrefs.isActive(serverId))
        assertNull(DeviceRestore.restoreIfDue(context, "other"))
    }

    @Test
    fun restoreIfDueWithoutSessionWaits() {
        startBypass(expiresAtMs = 1L)
        WidgetPrefs.getInstance(context).setSidValid(serverId, false)

        assertEquals(BypassResult.AUTH, DeviceRestore.restoreIfDue(context, serverId))
        assertTrue(bypassPrefs.isActive(serverId))
    }

    @Test
    fun authFailureDuringRestoreInvalidatesTheSession() {
        startBypass(expiresAtMs = 1L)
        pihole.failures["PUT /api/clients/"] = 401

        assertEquals(BypassResult.AUTH, DeviceRestore.restoreIfDue(context, serverId))
        assertFalse(WidgetPrefs.getInstance(context).hasUsableSession(serverId))
    }

    @Test
    fun restoreOverdueQueuesOnlyOverdueServers() {
        startBypass(expiresAtMs = 1L)
        bypassPrefs.setActive(
            "later",
            ActiveBypass(System.currentTimeMillis() + 60_000L, listOf(BypassEntry("x", false, emptyList(), null))),
        )

        DeviceRestore.restoreOverdue(context)

        assertEquals(1, restoreWork().size)
        assertTrue(
            WorkManager.getInstance(context).getWorkInfosForUniqueWork("device_restore_later").get().isEmpty(),
        )
    }

    @Test
    fun workerRestoresAndRetriesWhenItCannot() = runBlocking {
        startBypass(expiresAtMs = 1L)
        pihole.failures["PUT /api/clients/"] = 500

        val worker = TestListenableWorkerBuilder<DeviceRestoreWorker>(context)
            .setInputData(workDataOf(WidgetConstants.EXTRA_SERVER_ID to serverId))
            .build()
        assertEquals(ListenableWorker.Result.retry(), worker.doWork())

        pihole.failures.clear()
        assertEquals(ListenableWorker.Result.success(), worker.doWork())
        assertFalse(bypassPrefs.isActive(serverId))
    }

    @Test
    fun workerWithoutServerFails() = runBlocking {
        val worker = TestListenableWorkerBuilder<DeviceRestoreWorker>(context).build()
        assertEquals(ListenableWorker.Result.failure(), worker.doWork())
    }

    @Test
    fun alarmRestoresRightAway() {
        startBypass(expiresAtMs = 1L)
        val done = java.util.concurrent.CountDownLatch(1)

        DeviceRestore.runWithTimeout(context, serverId) { result ->
            assertEquals(BypassResult.OK, result)
            done.countDown()
        }

        assertTrue(done.await(5, java.util.concurrent.TimeUnit.SECONDS))
        assertFalse(bypassPrefs.isActive(serverId))
    }

    @Test
    fun receiverIgnoresAnAlarmWithoutServer() {
        // No server id: nothing to restore, and no crash.
        DeviceRestoreReceiver().onReceive(context, Intent())
        assertNotNull(context)
    }
}
