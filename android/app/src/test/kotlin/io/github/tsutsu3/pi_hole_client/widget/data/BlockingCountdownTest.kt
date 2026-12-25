package io.github.tsutsu3.pi_hole_client.widget.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class BlockingCountdownTest {

    private lateinit var context: Context
    private lateinit var countdown: BlockingCountdown

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        context.getSharedPreferences("blocking_countdown_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences("device_bypass_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        countdown = BlockingCountdown.getInstance(context)
    }

    @Test
    fun endFromReadsPiholeTimer() {
        val now = 1_000_000L
        assertEquals(now + 2_535_000L, BlockingCountdown.endFrom(JSONObject("""{"blocking":"disabled","timer":2535}"""), now))
        assertEquals(now + 1_500L, BlockingCountdown.endFrom(JSONObject("""{"blocking":"disabled","timer":1.5}"""), now))
        assertEquals(0L, BlockingCountdown.endFrom(JSONObject("""{"blocking":"disabled","timer":null}"""), now))
        assertEquals(0L, BlockingCountdown.endFrom(JSONObject("""{"blocking":"disabled"}"""), now))
        assertEquals(0L, BlockingCountdown.endFrom(JSONObject("""{"blocking":"disabled","timer":0}"""), now))
        assertNull(BlockingCountdown.endFrom(JSONObject("""{"blocking":"enabled","timer":null}"""), now))
        assertNull(BlockingCountdown.endFrom(JSONObject("""{}"""), now))
    }

    @Test
    fun countdownFollowsWhatWasSaved() {
        val now = 1_000_000L
        assertNull(countdown.countdownFor("pi", now))

        countdown.setPiholeEnd("pi", now + 60_000L)
        assertEquals(Countdown.Until(now + 60_000L), countdown.countdownFor("pi", now))

        countdown.setPiholeEnd("pi", 0L)
        assertEquals(Countdown.Indefinite, countdown.countdownFor("pi", now))

        countdown.setPiholeEnd("pi", null)
        assertNull(countdown.countdownFor("pi", now))
    }

    @Test
    fun anEndInThePastShowsNothing() {
        countdown.setPiholeEnd("pi", 500L)

        assertNull(countdown.countdownFor("pi", 1_000L))
    }

    @Test
    fun aRunningDeviceDisableComesFirst() {
        countdown.setPiholeEnd("pi", 0L)
        val bypass = DeviceBypassPrefs.getInstance(context)
        bypass.setActive("pi", ActiveBypass(90_000L, listOf(BypassEntry("aa:bb", true, listOf(0), null))))

        assertEquals(Countdown.Until(90_000L), countdown.countdownFor("pi", 1_000L))

        bypass.setActive("pi", ActiveBypass(0L, listOf(BypassEntry("aa:bb", true, listOf(0), null))))
        assertEquals(Countdown.Indefinite, countdown.countdownFor("pi", 1_000L))
    }
}
