package io.github.tsutsu3.pi_hole_client.widget.bypass

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.tsutsu3.pi_hole_client.widget.common.PiHoleApiClient
import io.github.tsutsu3.pi_hole_client.widget.data.ActiveBypass
import io.github.tsutsu3.pi_hole_client.widget.data.BypassDevice
import io.github.tsutsu3.pi_hole_client.widget.data.BypassEntry
import io.github.tsutsu3.pi_hole_client.widget.data.DeviceBypassPrefs
import java.net.URLDecoder
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A small fake of Pi-hole's group and client API, enough to check what
 * [DeviceBypass] changes and that [DeviceBypass.restore] undoes it.
 */
class FakePihole : Dispatcher() {
    data class Client(val groups: List<Int>, val comment: String?)

    val groups = mutableMapOf("Default" to 0)
    val clients = mutableMapOf<String, Client>()
    val requests = mutableListOf<String>()

    /** Answers with this status to requests whose "METHOD path" starts with the key. */
    val failures = mutableMapOf<String, Int>()

    override fun dispatch(request: RecordedRequest): MockResponse {
        val path = URLDecoder.decode(request.path!!.substringBefore('?'), "UTF-8")
        val line = "${request.method} $path"
        requests += line
        failures.entries.firstOrNull { line.startsWith(it.key) }?.let {
            return MockResponse().setResponseCode(it.value)
        }
        val body = request.body.readUtf8().let { if (it.isEmpty()) JSONObject() else JSONObject(it) }
        return when {
            line == "GET /api/groups" -> ok(groupsJson())
            line == "POST /api/groups" -> {
                groups[body.getString("name")] = (groups.values.maxOrNull() ?: 0) + 1
                MockResponse().setResponseCode(201).setBody(groupsJson().toString())
            }
            line == "POST /api/clients" -> {
                clients[body.getString("client")] = Client(groups(body), comment(body))
                MockResponse().setResponseCode(201).setBody("{}")
            }
            line.startsWith("GET /api/clients/") -> {
                val id = path.removePrefix("/api/clients/")
                val array = JSONArray()
                clients[id]?.let {
                    array.put(
                        JSONObject().put("client", id).put("groups", JSONArray(it.groups))
                            .put("comment", it.comment ?: JSONObject.NULL),
                    )
                }
                ok(JSONObject().put("clients", array))
            }
            line.startsWith("PUT /api/clients/") -> {
                clients[path.removePrefix("/api/clients/")] = Client(groups(body), comment(body))
                ok(JSONObject())
            }
            line.startsWith("DELETE /api/clients/") -> {
                val removed = clients.remove(path.removePrefix("/api/clients/"))
                MockResponse().setResponseCode(if (removed == null) 404 else 204)
            }
            else -> MockResponse().setResponseCode(404)
        }
    }

    private fun groupsJson() = JSONObject().put(
        "groups",
        JSONArray(groups.map { (name, id) -> JSONObject().put("name", name).put("id", id) }),
    )

    private fun groups(body: JSONObject): List<Int> {
        val array = body.getJSONArray("groups")
        return (0 until array.length()).map { array.getInt(it) }
    }

    private fun comment(body: JSONObject): String? = if (body.isNull("comment")) null else body.getString("comment")

    private fun ok(json: JSONObject) = MockResponse().setResponseCode(200).setBody(json.toString())
}

@RunWith(RobolectricTestRunner::class)
class DeviceBypassTest {

    private lateinit var server: MockWebServer
    private lateinit var pihole: FakePihole
    private lateinit var prefs: DeviceBypassPrefs
    private lateinit var address: String
    private val serverId = "pi"

    @Before
    fun setUp() {
        pihole = FakePihole()
        server = MockWebServer()
        server.dispatcher = pihole
        server.start()
        address = server.url("/").toString().trimEnd('/')
        val context = ApplicationProvider.getApplicationContext<Context>()
        context.getSharedPreferences("device_bypass_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        prefs = DeviceBypassPrefs.getInstance(context)
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    private fun bypass() = DeviceBypass(serverId, address, "sid", PiHoleApiClient(false, false, null), prefs)

    private fun choose(vararg ids: String) =
        prefs.setDevices(serverId, ids.map { BypassDevice(it, it) })

    private val bypassGroupId get() = pihole.groups.getValue(DeviceBypass.GROUP_NAME)

    @Test
    fun disableMovesDevicesToANewGroupAndRestorePutsThemBack() {
        pihole.groups["Kids"] = 5
        pihole.clients["aa:bb"] = FakePihole.Client(listOf(0, 5), "phone")
        choose("aa:bb", "10.6.0.2")

        assertEquals(BypassResult.OK, bypass().disable(seconds = 3600, nowMs = 1_000L))

        assertEquals(FakePihole.Client(listOf(bypassGroupId), "phone"), pihole.clients["aa:bb"])
        assertEquals(listOf(bypassGroupId), pihole.clients["10.6.0.2"]!!.groups)
        assertEquals(
            ActiveBypass(
                expiresAtMs = 3_601_000L,
                entries = listOf(
                    BypassEntry("aa:bb", existed = true, groups = listOf(0, 5), comment = "phone"),
                    BypassEntry("10.6.0.2", existed = false, groups = emptyList(), comment = null),
                ),
            ),
            prefs.getActive(serverId),
        )

        assertEquals(BypassResult.OK, bypass().restore())

        assertEquals(FakePihole.Client(listOf(0, 5), "phone"), pihole.clients["aa:bb"])
        assertFalse(pihole.clients.containsKey("10.6.0.2"))
        assertNull(prefs.getActive(serverId))
    }

    @Test
    fun existingBypassGroupIsReused() {
        pihole.groups[DeviceBypass.GROUP_NAME] = 7
        choose("aa:bb")

        assertEquals(BypassResult.OK, bypass().disable(0))

        assertFalse(pihole.requests.contains("POST /api/groups"))
        assertEquals(listOf(7), pihole.clients["aa:bb"]!!.groups)
        assertEquals(0L, prefs.getActive(serverId)!!.expiresAtMs)
    }

    @Test
    fun noDevicesChosenDoesNothing() {
        assertEquals(BypassResult.FAILED, bypass().disable(60))
        assertTrue(pihole.requests.isEmpty())
    }

    @Test
    fun authFailureStopsBeforeAnyChange() {
        pihole.failures["GET /api/groups"] = 401
        choose("aa:bb")

        assertEquals(BypassResult.AUTH, bypass().disable(60))
        assertNull(prefs.getActive(serverId))
    }

    @Test
    fun failureHalfwayPutsBackTheDevicesAlreadyMoved() {
        pihole.clients["aa:bb"] = FakePihole.Client(listOf(0), null)
        pihole.failures["GET /api/clients/cc:dd"] = 500
        choose("aa:bb", "cc:dd")

        assertEquals(BypassResult.FAILED, bypass().disable(60))

        assertEquals(listOf(0), pihole.clients["aa:bb"]!!.groups)
        assertNull(prefs.getActive(serverId))
    }

    @Test
    fun failedChangeIsUndone() {
        pihole.failures["POST /api/clients"] = 400
        choose("aa:bb")

        assertEquals(BypassResult.FAILED, bypass().disable(60))
        assertNull(prefs.getActive(serverId))
    }

    @Test
    fun restoreKeepsWhatCouldNotBePutBack() {
        pihole.clients["aa:bb"] = FakePihole.Client(listOf(0), null)
        choose("aa:bb")
        bypass().disable(60)
        server.shutdown()

        assertEquals(BypassResult.UNREACHABLE, bypass().restore())
        assertTrue(prefs.isActive(serverId))
    }

    @Test
    fun restoreAfterTheEntryWasDeletedByHandIsFine() {
        choose("aa:bb")
        bypass().disable(60)
        pihole.clients.remove("aa:bb")

        assertEquals(BypassResult.OK, bypass().restore())
        assertNull(prefs.getActive(serverId))
    }

    @Test
    fun restoreWithNothingRunningIsOk() {
        assertEquals(BypassResult.OK, bypass().restore())
        assertTrue(pihole.requests.isEmpty())
    }

    @Test
    fun aSecondDisableKeepsTheFirstSavedGroups() {
        pihole.clients["aa:bb"] = FakePihole.Client(listOf(0), null)
        choose("aa:bb")
        bypass().disable(60)

        assertEquals(BypassResult.OK, bypass().disable(60))

        assertEquals(listOf(0), prefs.getActive(serverId)!!.entries.single().groups)
    }

    @Test
    fun groupMissingAfterCreateIsReadAgain() {
        // Pi-hole answers the create without the new group in the body.
        val dispatcher = object : Dispatcher() {
            var created = false
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "POST" && request.path == "/api/groups") {
                    created = true
                    pihole.groups[DeviceBypass.GROUP_NAME] = 9
                    return MockResponse().setResponseCode(201).setBody("{}")
                }
                return pihole.dispatch(request)
            }
        }
        server.dispatcher = dispatcher
        choose("aa:bb")

        assertEquals(BypassResult.OK, bypass().disable(60))
        assertTrue(dispatcher.created)
        assertEquals(listOf(9), pihole.clients["aa:bb"]!!.groups)
    }
}
