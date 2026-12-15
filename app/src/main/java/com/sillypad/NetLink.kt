package com.sillypad

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import java.io.BufferedInputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * Wi-Fi mode: sends SillyPad's input reports to SillyPad Bridge on a PC or Steam Deck over
 * the local network (home Wi-Fi, the phone's own hotspot, or USB tethering) and receives rumble.
 * Works on every phone, including ones that block Bluetooth keyboard/mouse mode.
 * Protocol: see bridge/sillypad_net.py.
 */
class NetLink(
    private val ctx: Context,
    private val phoneId: String,
    private val listener: Listener,
) {
    interface Listener {
        fun onNetStatus(text: String, connected: Boolean)
        fun onNetRumble(big: Float, small: Float)
        fun onBridgeConnected(bridge: Bridge)
        /** The PC asks for a layout because a game came to the front ("" = back to the previous one). */
        fun onNetSwitchLayout(layout: String, program: String) {}
        /** Bass level 0..1 of what the PC is playing (bass rumble). */
        fun onNetBass(level: Float) {}
        /** Which player this phone is on the PC (1-4; 0 = all controller slots taken). */
        fun onNetPlayer(player: Int) {}
        /** A game rumbled one of this phone's extra controllers (split-screen). */
        fun onNetExtraRumble(sub: Int, big: Float, small: Float) {}
    }

    data class Bridge(val host: String, val port: Int, val id: String, val name: String) {
        fun encode() = listOf(host, port.toString(), id, name).joinToString("|")
        companion object {
            fun decode(s: String): Bridge? = s.split("|", limit = 4).takeIf { it.size == 4 }?.let {
                Bridge(it[0], it[1].toIntOrNull() ?: PORT, it[2], it[3])
            }
        }
    }

    companion object {
        const val PORT = 47800
        /** Laser pointer for the bridge to draw: [x lo, x hi, y lo, y hi (0..65535 of the screen), on]. */
        const val ID_POINTER = 13
        const val ID_WANT_PLAYER = 14                // phone -> bridge: [controller (0 = this phone's own), wanted player]
        private const val DISCOVER = "SILLYPAD_DISCOVER 1"
        private const val IDLE_MS = 10_000L      // matches the bridge; short Wi-Fi hiccups don't disconnect
    }

    @Volatile var connected = false
        private set
    /** The connected bridge's version ("" = a bridge older than 1.6, which doesn't say). */
    @Volatile var bridgeVersion = ""
        private set
    /** This app's version, sent to the bridge. */
    val appVersion: String = runCatching {
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
    }.getOrNull() ?: ""
    /** The bridge to stay connected to (null = find one automatically). */
    @Volatile var target: Bridge? = null
        private set

    private val thread = HandlerThread("net").apply { start() }
    private val net = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var sock: Socket? = null
    @Volatile private var out: OutputStream? = null
    private val writeLock = Any()
    @Volatile private var lastRx = 0L
    @Volatile private var running = true
    private var failures = 0
    private var wifiLock: WifiManager.WifiLock? = null

    // ---------------------------------------------------------------- status

    val history = java.util.ArrayDeque<String>()
    private var lastStatusText = ""

    private fun status(text: String, isConnected: Boolean) {
        if (text == lastStatusText && isConnected == connected) return
        lastStatusText = text
        synchronized(history) {
            history.addLast(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + "  " + text)
            while (history.size > 12) history.removeFirst()
        }
        main.post { listener.onNetStatus(text, isConnected) }
    }

    // ---------------------------------------------------------------- lifecycle

    fun begin(remembered: Bridge?) {
        target = remembered
        net.post(loop)
    }

    /** True after the user taps Disconnect: no automatic reconnecting until they pick a PC again. */
    @Volatile private var userDisconnected = false

    fun connectTo(b: Bridge) {
        userDisconnected = false
        target = b; failures = 0
        sock?.let { drop(it, null) }
        net.post { if (!connected) attempt() }
    }

    fun disconnect() {
        userDisconnected = true
        target = null
        sock?.let { drop(it, "Disconnected") }
    }

    fun stop() {
        running = false
        sock?.let { drop(it, null) }
        thread.quitSafely()
    }

    /** Searches the networks for bridges in the background; [done] runs on the main thread. */
    fun discover(done: (List<Bridge>) -> Unit) {
        net.post { val found = discoverBlocking(1500); main.post { done(found) } }
    }

    // ---------------------------------------------------------------- main loop (net thread)

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            if (connected) {
                send(0, ByteArray(0))                                          // ping
                if (SystemClock.uptimeMillis() - lastRx > IDLE_MS) sock?.let { drop(it, "Lost the connection; reconnecting…") }
            } else attempt()
            net.postDelayed(this, if (connected) 1000 else 3000)
        }
    }

    private fun attempt() {
        if (connected || !running || userDisconnected) return
        val t = target
        if (t == null) {
            val found = discoverBlocking(1500)
            when (found.size) {
                0 -> status("Looking for SillyPad Bridge on your network…", false)
                1 -> { target = found[0]; connectBlocking(found[0]) }
                else -> status("Found ${found.size} computers: choose one from the menu", false)
            }
            return
        }
        if (connectBlocking(t)) { failures = 0; return }
        // The PC may have a new address (DHCP, hotspot): look for it again by its id.
        if (++failures % 2 == 0 && t.id.isNotEmpty()) {
            discoverBlocking(1500).firstOrNull { it.id == t.id }?.let { target = it }
        }
    }

    // ---------------------------------------------------------------- discovery

    private fun broadcastAddresses(): List<InetAddress> {
        // Every network the phone is on: Wi-Fi, its own hotspot, USB tethering.
        val list = mutableListOf<InetAddress>()
        runCatching {
            for (ni in NetworkInterface.getNetworkInterfaces()) {
                if (!ni.isUp || ni.isLoopback) continue
                for (ia in ni.interfaceAddresses) if (ia.address is Inet4Address) ia.broadcast?.let { list += it }
            }
        }
        runCatching { list += InetAddress.getByName("255.255.255.255") }
        return list.distinct()
    }

    private fun discoverBlocking(timeoutMs: Long): List<Bridge> {
        val found = LinkedHashMap<String, Bridge>()
        runCatching {
            DatagramSocket().use { s ->
                s.broadcast = true
                s.soTimeout = 200
                val msg = DISCOVER.toByteArray()
                for (addr in broadcastAddresses()) runCatching { s.send(DatagramPacket(msg, msg.size, addr, PORT)) }
                val buf = ByteArray(512)
                val end = SystemClock.uptimeMillis() + timeoutMs
                while (SystemClock.uptimeMillis() < end) {
                    val p = DatagramPacket(buf, buf.size)
                    try { s.receive(p) } catch (e: SocketTimeoutException) { continue }
                    val parts = String(p.data, 0, p.length).trim().split(" ", limit = 5)
                    if (parts.size >= 4 && parts[0] == "SILLYPAD_BRIDGE" && parts[1] == "1") {
                        val b = Bridge(p.address.hostAddress ?: continue, parts[2].toIntOrNull() ?: PORT,
                            parts[3], parts.getOrElse(4) { "PC" })
                        found[b.id] = b
                    }
                }
            }
        }
        return found.values.toList()
    }

    // ---------------------------------------------------------------- connection

    private fun readLine(input: InputStream): String {
        val sb = StringBuilder()
        while (sb.length < 256) {
            val c = input.read()
            if (c < 0) throw java.io.EOFException()
            if (c == '\n'.code) break
            sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun connectBlocking(b: Bridge): Boolean {
        val s = Socket()
        return try {
            s.tcpNoDelay = true                                   // send every report immediately
            s.connect(InetSocketAddress(b.host, b.port), 2500)
            s.soTimeout = 70_000                                  // time for the user to approve on the PC
            val o = s.getOutputStream()
            val v = if (appVersion.isNotEmpty()) "v=$appVersion " else ""
            o.write("HELLO 1 $phoneId $v${Build.MODEL.replace("\n", " ")}\n".toByteArray()); o.flush()
            val input = BufferedInputStream(s.getInputStream())
            var line = readLine(input)
            if (line == "WAIT") {
                status("Allow this phone on \"${b.name}\": click Yes on the PC " +
                    "(Steam Deck: connect within 10 minutes after it starts)", false)
                line = readLine(input)
            }
            if (!line.startsWith("OK")) {
                status(if (line.startsWith("DENIED")) "\"${b.name}\" didn't allow this phone. Tap to try again." else "Unexpected answer from \"${b.name}\"", false)
                if (line.startsWith("DENIED")) { target = null; failures = 0 }   // stop retrying until asked
                s.close(); return false
            }
            s.soTimeout = 0
            sock = s; out = o; lastRx = SystemClock.uptimeMillis(); connected = true
            acquireWifiLock()
            bridgeVersion = line.substringAfter("\tv=", "").trim()
            status("Connected to ${b.name} (Wi-Fi)", true)
            main.post { listener.onBridgeConnected(b) }
            Thread({ readLoop(s, input) }, "net-read").apply { priority = Thread.MAX_PRIORITY; start() }
            true
        } catch (e: Exception) {
            runCatching { s.close() }
            status("Can't reach \"${b.name}\" (${b.host}). Is SillyPad Bridge running? Retrying…", false)
            false
        }
    }

    private fun readLoop(s: Socket, input: InputStream) {
        try {
            while (true) {
                val n = input.read()
                if (n < 0) break
                val payload = ByteArray(n)
                var got = 0
                while (got < n) { val r = input.read(payload, got, n - got); if (r < 0) throw java.io.EOFException(); got += r }
                lastRx = SystemClock.uptimeMillis()
                if (n >= 3 && payload[0].toInt() == 4) {
                    val big = (payload[1].toInt() and 0xFF) / 255f
                    val small = (payload[2].toInt() and 0xFF) / 255f
                    main.post { listener.onNetRumble(big, small) }
                } else if (n >= 2 && payload[0].toInt() == 10) {
                    val player = payload[1].toInt() and 0xFF
                    main.post { listener.onNetPlayer(player) }
                } else if (n >= 4 && payload[0].toInt() == 12) {
                    val sub = payload[1].toInt() and 0xFF
                    val big = (payload[2].toInt() and 0xFF) / 255f; val small = (payload[3].toInt() and 0xFF) / 255f
                    main.post { listener.onNetExtraRumble(sub, big, small) }
                } else if (n >= 2 && payload[0].toInt() == 8) {
                    val level = (payload[1].toInt() and 0xFF) / 255f
                    main.post { listener.onNetBass(level) }
                } else if (n >= 1 && payload[0].toInt() == 5) {
                    val text = String(payload, 1, n - 1, Charsets.UTF_8)
                    val layout = text.substringBefore("\n"); val program = text.substringAfter("\n", "")
                    main.post { listener.onNetSwitchLayout(layout, program) }
                }
            }
        } catch (_: Exception) {}
        drop(s, "Lost the connection; reconnecting…")
    }

    private fun drop(s: Socket, message: String?) {
        if (sock !== s) { runCatching { s.close() }; return }
        sock = null; out = null; connected = false
        runCatching { s.close() }
        releaseWifiLock()
        main.post { listener.onNetRumble(0f, 0f) }                 // stop any rumble in progress
        if (message != null) status(message, false)
        if (running) net.postDelayed({ attempt() }, 400)           // reconnect right away, not in 3 s
    }

    /** Gamepad state of an extra controller on this phone (split-screen player). Any thread. */
    fun sendExtraPad(sub: Int, report: ByteArray) {
        if (!connected) return
        val data = ByteArray(1 + report.size); data[0] = sub.toByte()
        System.arraycopy(report, 0, data, 1, report.size)
        net.post { send(11, data) }
    }

    /** The presenter's laser dot (x, y 0..1 of the PC's screen). Any thread: it goes out on the network thread
     *  (Android forbids network on the main thread; the error used to drop the whole connection). */
    fun sendPointer(x: Float, y: Float, on: Boolean) {
        if (!connected) return
        val xi = (x.coerceIn(0f, 1f) * 65535).toInt(); val yi = (y.coerceIn(0f, 1f) * 65535).toInt()
        val data = byteArrayOf((xi and 0xFF).toByte(), (xi shr 8).toByte(), (yi and 0xFF).toByte(), (yi shr 8).toByte(), if (on) 1 else 0)
        net.post { if (connected) send(ID_POINTER, data) }
    }

    /** "Make me player [n]": the PC swaps this phone's controller with whoever has that number. Any thread. */
    fun requestPlayer(n: Int, sub: Int = 0) {
        net.post { if (connected) send(ID_WANT_PLAYER, byteArrayOf(sub.toByte(), n.toByte())) }
    }

    /** Ask the PC to start/stop measuring its bass (bass rumble). Safe to call from any thread. */
    fun sendBassWanted(on: Boolean) {
        net.post { if (connected) send(9, byteArrayOf(if (on) 1 else 0)) }
    }

    /** Tells the PC our layout names (for its game rules). Safe to call from any thread. */
    fun sendLayoutNames(names: List<String>) {
        net.post {
            if (!connected) return@post
            send(7, ByteArray(0))
            for (name in names) send(6, name.take(60).toByteArray(Charsets.UTF_8).let { if (it.size > 240) it.copyOf(240) else it })
        }
    }

    /** Sends one report (called from the HID sender thread). Returns false if not connected. */
    fun send(id: Int, data: ByteArray): Boolean {
        val o = out ?: return false
        val frame = ByteArray(2 + data.size)
        frame[0] = (1 + data.size).toByte(); frame[1] = id.toByte()
        System.arraycopy(data, 0, frame, 2, data.size)
        return try {
            synchronized(writeLock) { o.write(frame); o.flush() }
            true
        } catch (e: Exception) {
            sock?.let { drop(it, "Lost the connection; reconnecting…") }
            false
        }
    }

    // ---------------------------------------------------------------- Wi-Fi power saving off while connected

    private fun acquireWifiLock() {
        runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = (wifiLock ?: wm.createWifiLock(mode, "SillyPad").apply { setReferenceCounted(false) })
            wifiLock?.acquire()
        }
    }

    private fun releaseWifiLock() { runCatching { wifiLock?.takeIf { it.isHeld }?.release() } }

    /** This phone's addresses on each network, for diagnostics. */
    fun localAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }.flatMap { ni ->
            ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { "${ni.name}: ${it.hostAddress}" }
        }
    }.getOrDefault(emptyList())
}
