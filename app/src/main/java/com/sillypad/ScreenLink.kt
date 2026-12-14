package com.sillypad

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Second screen: a separate connection to SillyPad Bridge that brings a PC window to the phone as
 * JPEG frames, and sends touches back (see bridge/sillypad_screen.py for the protocol).
 * Separate from [NetLink] so big pictures never hold up controller and keyboard input.
 */
class ScreenLink(private val phoneId: String, private val listener: Listener) {

    interface Listener {
        fun onScreenFrame(bmp: Bitmap, done: () -> Unit)   // show it, then call done() (frees the buffer)
        fun onScreenStatus(text: String)
        fun onScreenList(windows: List<Pair<String, String>>)
    }

    companion object {
        const val TOUCH_DOWN = 0; const val TOUCH_MOVE = 1; const val TOUCH_UP = 2
        private const val S_PING = 0; private const val S_FRAME = 1; private const val S_STATUS = 2; private const val S_LIST = 3
        private const val P_TOUCH = 1; private const val P_ACK = 2; private const val P_LIST = 3; private const val P_SELECT = 4
        private const val P_PING = 0
    }

    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "screen-send").apply { isDaemon = true } }
    @Volatile private var socket: Socket? = null
    @Volatile private var out: OutputStream? = null
    @Volatile private var running = false
    @Volatile private var target: NetLink.Bridge? = null
    private var thread: Thread? = null

    // Two bitmaps, decoded into in turn, so 30+ frames a second don't make garbage.
    private var shown: Bitmap? = null
    private var spare: Bitmap? = null
    private val showing = AtomicBoolean(false)

    val active get() = running

    /** Keep a screen connection to [bridge] open (reconnecting as needed) until [stop]. */
    fun start(bridge: NetLink.Bridge) {
        if (running && target == bridge) return
        stop()
        target = bridge
        running = true
        thread = Thread({ loop() }, "screen-recv").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        runCatching { socket?.close() }
        socket = null; out = null
        thread = null
    }

    private fun loop() {
        while (running) {
            val b = target ?: return
            try {
                Socket().use { s ->
                    s.tcpNoDelay = true
                    s.receiveBufferSize = 1 shl 20
                    s.connect(InetSocketAddress(b.host, b.port), 3000)
                    s.soTimeout = 10_000
                    socket = s
                    val o = s.getOutputStream(); out = o
                    o.write("SCREEN 1 $phoneId\n".toByteArray()); o.flush()
                    val input = DataInputStream(s.getInputStream().buffered(1 shl 16))
                    val reply = readLine(input)
                    when {
                        reply.startsWith("OK") -> {}
                        reply.startsWith("NONE") -> { status(reply.removePrefix("NONE").trim()); running = false; return }
                        else -> { status("The PC didn't allow the second screen (${reply.trim()})"); running = false; return }
                    }
                    var lastPing = System.currentTimeMillis()
                    while (running) {
                        val len = input.readInt()
                        if (len <= 0 || len > 16 shl 20) throw java.io.IOException("bad frame")
                        val kind = input.readUnsignedByte()
                        val body = ByteArray(len - 1); input.readFully(body)
                        when (kind) {
                            S_FRAME -> frame(body)
                            S_STATUS -> status(String(body, Charsets.UTF_8))
                            S_LIST -> {
                                val list = String(body, Charsets.UTF_8).split("\n").filter { it.contains('\t') }
                                    .map { it.substringBefore('\t') to it.substringAfter('\t') }
                                main.post { listener.onScreenList(list) }
                            }
                            S_PING -> {}
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastPing > 1000) { send(P_PING, ByteArray(0)); lastPing = now }
                    }
                }
            } catch (e: Exception) {
                if (!running) return
                status("Reconnecting the second screen…")
                try { Thread.sleep(1500) } catch (_: InterruptedException) { return }
            } finally {
                out = null
            }
        }
    }

    private fun readLine(input: DataInputStream): String {
        val sb = StringBuilder()
        while (sb.length < 300) {
            val c = input.read()
            if (c < 0) throw java.io.IOException("closed")
            if (c == '\n'.code) break
            sb.append(c.toChar())
        }
        return sb.toString()
    }

    private fun frame(jpeg: ByteArray) {
        // Wait (briefly) until the previous frame is on screen, so its buffer is free to reuse.
        var waited = 0
        while (showing.get() && waited < 200 && running) { Thread.sleep(2); waited += 2 }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val reuse = spare?.takeIf { it.width == bounds.outWidth && it.height == bounds.outHeight && it.isMutable }
        val bmp = runCatching {
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply {
                inMutable = true; inBitmap = reuse
            })
        }.getOrNull() ?: runCatching { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }.getOrNull()
        if (bmp == null) { send(P_ACK, ByteArray(0)); return }
        showing.set(true)
        main.post {
            listener.onScreenFrame(bmp) {
                spare = shown.takeIf { it !== bmp }
                shown = bmp
                showing.set(false)
                send(P_ACK, ByteArray(0))
            }
        }
    }

    private fun status(text: String) { main.post { listener.onScreenStatus(text) } }

    private fun send(kind: Int, body: ByteArray) {
        writer.execute {
            val o = out ?: return@execute
            runCatching {
                val n = body.size + 1
                val msg = ByteArray(2 + n)
                msg[0] = (n shr 8).toByte(); msg[1] = n.toByte(); msg[2] = kind.toByte()
                System.arraycopy(body, 0, msg, 3, body.size)
                o.write(msg); o.flush()
            }
        }
    }

    /** A touch on the picture: [nx], [ny] from 0 to 1 across it. */
    fun touch(action: Int, nx: Float, ny: Float) {
        val x = Math.round(nx.coerceIn(0f, 1f) * 65535); val y = Math.round(ny.coerceIn(0f, 1f) * 65535)
        send(P_TOUCH, byteArrayOf(action.toByte(), (x shr 8).toByte(), x.toByte(), (y shr 8).toByte(), y.toByte()))
    }

    fun requestList() = send(P_LIST, ByteArray(0))

    /** Show window [id] (part: all / top / bottom / left / right; quality: sharp / balanced / fast). */
    fun select(id: String, part: String, quality: String, title: String) =
        send(P_SELECT, "$id\t$part\t$quality\t${title.replace('\t', ' ')}".toByteArray(Charsets.UTF_8))
}
