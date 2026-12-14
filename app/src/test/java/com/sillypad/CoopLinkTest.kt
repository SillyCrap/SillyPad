package com.sillypad

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Split-screen co-op against the real Python bridge (bridge/pad_e2e_server.py): one phone with its own
 * controller plus two extra controllers must become players 1, 2 and 3 on the PC, each getting its own
 * buttons, and each controller's rumble must come back to that controller.
 * Opt-in: ./gradlew testDebugUnitTest -PbridgeE2E   (needs python3)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CoopLinkTest {
    @Test fun threePlayersOnOnePhone() {
        assumeTrue(System.getProperty("bridgeE2E") != null)
        val script = File("../bridge/pad_e2e_server.py").absoluteFile
        val proc = ProcessBuilder("python3", script.path, "20").redirectErrorStream(true).start()
        val out = proc.inputStream.bufferedReader()
        val pcLines = ConcurrentLinkedQueue<String>()
        try {
            val port = out.readLine().removePrefix("PORT ").trim().toInt()
            Thread { runCatching { while (true) pcLines.add(out.readLine() ?: break) } }.apply { isDaemon = true }.start()
            var player = -1; var connected = false
            val rumbles = ConcurrentLinkedQueue<Triple<Int, Float, Float>>()       // sub (0 = the phone's own pad), big, small
            val link = NetLink(RuntimeEnvironment.getApplication(), "phoneCoop", object : NetLink.Listener {
                override fun onNetStatus(text: String, connected0: Boolean) { connected = connected0 }
                override fun onNetRumble(big: Float, small: Float) { rumbles.add(Triple(0, big, small)) }
                override fun onBridgeConnected(bridge: NetLink.Bridge) {}
                override fun onNetPlayer(p: Int) { player = p }
                override fun onNetExtraRumble(sub: Int, big: Float, small: Float) { rumbles.add(Triple(sub, big, small)) }
            })
            link.connectTo(NetLink.Bridge("127.0.0.1", port, "x", "CoopPC"))
            fun pump(ms: Long, until: () -> Boolean = { false }) {
                val end = System.currentTimeMillis() + ms
                while (System.currentTimeMillis() < end && !until()) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(10) }
            }
            pump(5000) { connected && player == 1 }
            assertTrue("connects", connected)
            assertEquals("this phone is player 1", 1, player)

            // three controllers, each pressing something different: A on the phone's own, B on extra 1, X on extra 2
            fun press(bit: Int) = GamepadState().apply { buttons = 1 shl bit }.toReport()
            link.send(HidDescriptor.ID_GAMEPAD, press(0))
            link.sendExtraPad(1, press(1))
            link.sendExtraPad(2, press(2))
            pump(4000) { pcLines.count { it.startsWith("PAD") } >= 3 && rumbles.size >= 3 }

            val pads = pcLines.filter { it.startsWith("PAD") }.associate { it.split(" ").let { p -> p[1].toInt() to p[2] } }
            assertEquals("players 1, 2 and 3 on the PC: $pcLines", setOf(1, 2, 3), pads.keys)
            assertEquals(press(0).toHex(), pads[1]); assertEquals(press(1).toHex(), pads[2]); assertEquals(press(2).toHex(), pads[3])

            // the PC rumbled player p with big = 10p, small = 20p: each must reach its own controller
            val bySub = rumbles.associate { it.first to it.second }
            assertEquals("rumble came back for each controller: $rumbles", setOf(0, 1, 2), bySub.keys)
            assertTrue("player 1 (the phone's own)", kotlin.math.abs(bySub[0]!! - 10 / 255f) < 0.01f)
            assertTrue("player 2 (extra 1)", kotlin.math.abs(bySub[1]!! - 20 / 255f) < 0.01f)
            assertTrue("player 3 (extra 2)", kotlin.math.abs(bySub[2]!! - 30 / 255f) < 0.01f)

            // an extra controller unplugged: the app lets go of its buttons (a neutral report)
            link.sendExtraPad(1, GamepadState().toReport())
            pump(2000) { pcLines.any { it == "PAD 2 " + GamepadState().toReport().toHex() } }
            assertTrue("player 2 let go", pcLines.any { it == "PAD 2 " + GamepadState().toReport().toHex() })
            // the phone's Wi-Fi drops: all three of its players let go on the PC
            link.stop()
            pump(3000) { listOf(1, 2, 3).all { p -> pcLines.contains("GONE $p") } }
            assertTrue("every player on that phone let go: $pcLines", listOf(1, 2, 3).all { p -> pcLines.contains("GONE $p") })
        } finally {
            proc.destroy()
        }
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}
