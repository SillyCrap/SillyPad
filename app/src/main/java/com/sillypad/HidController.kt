package com.sillypad

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHidDevice
import android.bluetooth.BluetoothHidDeviceAppQosSettings
import android.bluetooth.BluetoothHidDeviceAppSdpSettings
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import java.util.concurrent.Executors

/**
 * Registers the phone as a Bluetooth HID keyboard+mouse+gamepad and sends reports.
 * All report sending happens on one background thread so the UI never stalls.
 */
@SuppressLint("MissingPermission") // permissions are requested in MainActivity before use
class HidController(private val context: Context) {

    interface Listener {
        fun onStatus(text: String, connected: Boolean)
        /** A PC connected; remember it so we can reconnect to it automatically. */
        fun onHostConnected(address: String) {}
        /** A connection the user asked for never came up (the PC likely sees the phone as a phone). */
        fun onConnectFailed(pcName: String) {}
        /** Rumble from the PC, 0..1 per motor (big/left, small/right). Called on the main thread. */
        fun onRumble(big: Float, small: Float) {}
    }

    var listener: Listener? = null

    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private var hid: BluetoothHidDevice? = null
    private var registered = false
    @Volatile var host: BluetoothDevice? = null
        private set

    private val thread = HandlerThread("hid-send").apply { start() }
    private val sender = Handler(thread.looper).apply {
        // Ask for a high priority so input never waits behind UI work. Some phones refuse
        // very high priorities, so step down instead of crashing.
        post {
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY) }
                .recoverCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_DISPLAY) }
        }
    }
    private val main = Handler(context.mainLooper)

    // ---------------- lifecycle ----------------

    private val NOT_SUPPORTED = "This phone doesn't allow Bluetooth keyboard/mouse mode (HID Device). " +
        "Some OnePlus/Oppo/Realme models block it."

    fun start() {
        try {
            val a = adapter ?: return status("This phone has no Bluetooth", false)
            if (!a.isEnabled) return status("Turn Bluetooth on, then reopen SillyPad", false)
            val ok = a.getProfileProxy(context, object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    val h = proxy as? BluetoothHidDevice ?: return status(NOT_SUPPORTED, false)
                    hid = h
                    register()
                }
                override fun onServiceDisconnected(profile: Int) {
                    hid = null; registered = false; host = null
                    status("Bluetooth HID service stopped", false)
                }
            }, BluetoothProfile.HID_DEVICE)
            if (!ok) status(NOT_SUPPORTED, false)
        } catch (t: Throwable) {
            // Some phones throw instead of saying "not supported" - report it, don't crash.
            Log.e("SillyPad", "HID start failed", t)
            status("$NOT_SUPPORTED (${t.javaClass.simpleName})", false)
        }
    }

    fun stop() {
        main.removeCallbacks(autoReconnect)
        runCatching { releaseAll() }
        runCatching {
            hid?.let {
                host?.let { d -> it.disconnect(d) }
                if (registered) it.unregisterApp()
                adapter?.closeProfileProxy(BluetoothProfile.HID_DEVICE, it)
            }
        }
        hid = null; registered = false; host = null
        thread.quitSafely()
    }

    private fun register() {
        val h = hid ?: return
        val sdp = BluetoothHidDeviceAppSdpSettings(
            "SillyPad", "Phone keyboard, mouse and gamepad", "SillyPad",
            BluetoothHidDevice.SUBCLASS1_COMBO, HidDescriptor.DESCRIPTOR
        )
        // Low-latency QoS hint (values in microseconds / bytes).
        val qos = BluetoothHidDeviceAppQosSettings(
            BluetoothHidDeviceAppQosSettings.SERVICE_GUARANTEED, 800, 9, 0, 11250, 11250
        )
        val exec = Executors.newSingleThreadExecutor()
        val ok = try {
            // Some Bluetooth stacks reject custom QoS: fall back to the phone's defaults.
            h.registerApp(sdp, null, qos, exec, callback) || h.registerApp(sdp, null, null, exec, callback)
        } catch (t: Throwable) {
            Log.e("SillyPad", "registerApp failed", t)
            false
        }
        if (!ok) return status(NOT_SUPPORTED, false)
        status("Starting Bluetooth keyboard/mouse mode…", false)
        // If the phone accepts the call but never answers, say so instead of waiting forever.
        main.postDelayed({
            if (!registered && hid != null) status("$NOT_SUPPORTED (no response from Bluetooth)", false)
        }, 6000)
    }

    /** Runs a Bluetooth call, turning OEM-specific exceptions into a status message. */
    private inline fun bt(what: String, block: () -> Unit) {
        try { block() } catch (t: Throwable) {
            Log.e("SillyPad", "$what failed", t)
            status("Bluetooth error during $what (${t.javaClass.simpleName})", false)
        }
    }

    private val callback = object : BluetoothHidDevice.Callback() {
        override fun onAppStatusChanged(pluggedDevice: BluetoothDevice?, reg: Boolean) {
            registered = reg
            if (!reg) { host = null; status("Not registered", false); return }
            if (pluggedDevice != null) {
                runCatching { hid?.connect(pluggedDevice) }
                status("Reconnecting to ${name(pluggedDevice)}…", false)
            } else {
                status(if (autoHost != null) "Waiting for your PC…" else "Ready - pick your PC from the menu", false)
            }
            main.removeCallbacks(autoReconnect); main.postDelayed(autoReconnect, 1500)
        }

        override fun onConnectionStateChanged(device: BluetoothDevice, state: Int) {
            when (state) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (trying == device.address) trying = null
                    host = device; status("Connected to ${name(device)}", true)
                    main.post { listener?.onHostConnected(device.address) }
                }
                BluetoothProfile.STATE_CONNECTING -> status("Connecting to ${name(device)}…", false)
                BluetoothProfile.STATE_DISCONNECTED -> {
                    if (host == device) host = null
                    if (trying == device.address) connectFailed(device)
                    status(if (autoHost != null) "Waiting for your PC…" else "Disconnected", false)
                }
            }
        }

        // Host asks for a report (rare on Windows) - reply with current state.
        override fun onGetReport(device: BluetoothDevice, type: Byte, id: Byte, bufferSize: Int) {
            val data = when (id.toInt()) {
                HidDescriptor.ID_KEYBOARD -> keyboardReport()
                HidDescriptor.ID_MOUSE -> ByteArray(5).also { it[0] = mouseButtons.toByte() }
                HidDescriptor.ID_GAMEPAD -> lastPad ?: GamepadState().toReport()
                else -> null
            }
            runCatching {
                if (data != null) hid?.replyReport(device, type, id, data)
                else hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_UNSUPPORTED_REQ)
            }
        }

        override fun onSetReport(device: BluetoothDevice, type: Byte, id: Byte, data: ByteArray?) {
            if (id.toInt() == HidDescriptor.ID_RUMBLE) rumbleReport(data)
            // Anything else (e.g. Caps Lock LED) is acknowledged and ignored.
            runCatching { hid?.reportError(device, BluetoothHidDevice.ERROR_RSP_SUCCESS) }
        }

        // Output reports usually arrive on the interrupt channel.
        override fun onInterruptData(device: BluetoothDevice, reportId: Byte, data: ByteArray?) {
            if (reportId.toInt() == HidDescriptor.ID_RUMBLE) rumbleReport(data)
        }
    }

    private fun rumbleReport(data: ByteArray?) {
        if (data == null || data.size < 2) return
        val big = (data[0].toInt() and 0xFF) / 255f
        val small = (data[1].toInt() and 0xFF) / 255f
        main.post { listener?.onRumble(big, small) }
    }

    // ---------------- waiting / auto-reconnect ----------------

    /** Bluetooth address of the PC to keep reconnecting to while not connected (null = none yet). */
    @Volatile var autoHost: String? = null

    /** While not connected, quietly try the last PC every few seconds. The app just waits; it never closes. */
    private val autoReconnect = object : Runnable {
        override fun run() {
            val h = hid; val addr = autoHost
            if (h != null && registered && host == null && addr != null) {
                runCatching {
                    val dev = adapter?.getRemoteDevice(addr)
                    val state = dev?.let { h.getConnectionState(it) }
                    if (dev != null && state == BluetoothProfile.STATE_DISCONNECTED) h.connect(dev)
                }
            }
            if (hid != null) main.postDelayed(this, 5000)
        }
    }

    fun bondedDevices(): List<BluetoothDevice> = runCatching { adapter?.bondedDevices?.toList() }.getOrNull().orEmpty()

    /** Address of a connection the user asked for that hasn't come up yet. */
    @Volatile private var trying: String? = null

    private fun connectFailed(device: BluetoothDevice) {
        trying = null
        val n = name(device)
        status("Couldn't connect to $n as a keyboard/mouse/controller", false)
        main.post { listener?.onConnectFailed(n) }
    }

    fun connect(device: BluetoothDevice) {
        val h = hid ?: return status("Bluetooth keyboard/mouse mode isn't ready (see message above)", false)
        if (!registered) return status("Still starting Bluetooth keyboard/mouse mode, try again in a moment", false)
        bt("connect") {
            host?.let { if (it != device) h.disconnect(it) }
            trying = device.address
            if (!h.connect(device)) { connectFailed(device); return@bt }
            status("Connecting to ${name(device)}…", false)
            // If the PC neither accepts nor refuses within 12 s, treat it as failed.
            main.postDelayed({ if (trying == device.address && host == null) connectFailed(device) }, 12000)
        }
    }

    fun disconnect() = bt("disconnect") { host?.let { hid?.disconnect(it) } }

    fun name(d: BluetoothDevice): String = runCatching { d.name }.getOrNull() ?: d.address

    // ---------------- diagnostics ----------------

    /** Recent status messages, newest last (for the Connection diagnostics screen). */
    val history = java.util.ArrayDeque<String>()
    val bluetoothOn: Boolean get() = runCatching { adapter?.isEnabled == true }.getOrDefault(false)
    val hasBluetooth: Boolean get() = adapter != null
    val serviceReady: Boolean get() = hid != null
    val isRegistered: Boolean get() = registered

    private fun status(s: String, connected: Boolean) {
        Log.i("SillyPad", s)
        synchronized(history) {
            history.addLast(java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date()) + "  " + s)
            while (history.size > 12) history.removeFirst()
        }
        main.post { listener?.onStatus(s, connected) }
    }

    // ======================================================================
    //  Low-latency sending
    //
    //  The Bluetooth link carries a limited number of reports per second
    //  (roughly one per 7.5–11 ms). If we queued one report per touch/stick
    //  event, reports would pile up and input would lag further and further
    //  behind. So:
    //   - DISCRETE events (keys, mouse buttons, gamepad buttons) are sent in
    //     order and never merged or dropped.
    //   - MOTION (mouse movement, scroll, stick/trigger positions) is coalesced:
    //     pending mouse movement is summed, and only the newest stick position
    //     is sent. One flush is queued at a time, so the queue can never grow.
    //   Each discrete event flushes pending motion first, so order is kept
    //   (e.g. "move then click" never turns into "click then move").
    // ======================================================================

    private val motionLock = Any()
    private var pendDx = 0; private var pendDy = 0; private var pendWheel = 0; private var pendPan = 0
    private var pendPad: ByteArray? = null
    private var flushQueued = false
    private var senderButtons = 0            // mouse buttons as last sent (sender thread only)
    @Volatile private var lastSendAt = 0L

    /** Re-sends the current state when idle so the Bluetooth link doesn't drop into
     *  power-saving "sniff" mode, which adds delay to the next input. */
    @Volatile var keepAwake = true

    /** Wi-Fi mode link; when connected, reports go there instead of Bluetooth. */
    @Volatile var net: NetLink? = null

    private fun raw(id: Int, data: ByteArray) {   // sender thread only
        val n = net
        if (n != null && n.connected) {
            n.send(id, data); lastSendAt = android.os.SystemClock.uptimeMillis(); return
        }
        val h = hid; val d = host
        if (h != null && d != null) {
            runCatching { h.sendReport(d, id, data) }   // a dropped report must never crash input
            lastSendAt = android.os.SystemClock.uptimeMillis()
        }
    }

    private fun queueFlush() {   // call with motionLock held
        if (!flushQueued) { flushQueued = true; sender.post(flushMotion) }
    }

    private val flushMotion = Runnable { synchronized(motionLock) { flushQueued = false }; sendMotion() }

    /** Sender thread: send everything pending, as few reports as possible. */
    private fun sendMotion() {
        val pad = synchronized(motionLock) { pendPad.also { pendPad = null } }
        if (pad != null) raw(HidDescriptor.ID_GAMEPAD, pad)
        while (true) {
            val r = synchronized(motionLock) {
                if (pendDx == 0 && pendDy == 0 && pendWheel == 0 && pendPan == 0) return
                val x = pendDx.coerceIn(-127, 127); val y = pendDy.coerceIn(-127, 127)
                val w = pendWheel.coerceIn(-127, 127); val p = pendPan.coerceIn(-127, 127)
                pendDx -= x; pendDy -= y; pendWheel -= w; pendPan -= p
                byteArrayOf(senderButtons.toByte(), x.toByte(), y.toByte(), w.toByte(), p.toByte())
            }
            raw(HidDescriptor.ID_MOUSE, r)
        }
    }

    /** An ordered event: flush motion first, then send it. */
    private fun discrete(block: () -> Unit) = sender.post { sendMotion(); block() }

    private fun send(id: Int, data: ByteArray) = discrete { raw(id, data) }

    private val keepAliveTick = object : Runnable {
        override fun run() {
            val idle = android.os.SystemClock.uptimeMillis() - lastSendAt
            if (keepAwake && host != null && idle >= 250) {
                // Re-send the last gamepad state: harmless to the PC, keeps the radio awake.
                raw(HidDescriptor.ID_GAMEPAD, lastPad ?: GamepadState().toReport())
            }
            sender.postDelayed(this, 250)
        }
    }

    init { sender.post(keepAliveTick) }

    // ---------------- keyboard ----------------

    private var modifiers = 0
    private val pressed = LinkedHashSet<Int>()

    private fun keyboardReport(): ByteArray {
        val r = ByteArray(8)
        r[0] = modifiers.toByte()
        pressed.take(6).forEachIndexed { i, k -> r[2 + i] = k.toByte() }
        return r
    }

    @Synchronized fun keyDown(usage: Int) {
        if (usage in 0xE0..0xE7) modifiers = modifiers or (1 shl (usage - 0xE0))
        else pressed.add(usage)
        send(HidDescriptor.ID_KEYBOARD, keyboardReport())
    }

    @Synchronized fun keyUp(usage: Int) {
        if (usage in 0xE0..0xE7) modifiers = modifiers and (1 shl (usage - 0xE0)).inv()
        else pressed.remove(usage)
        send(HidDescriptor.ID_KEYBOARD, keyboardReport())
    }

    /** Press and release one key, with extra modifier bits held only for this key. */
    @Synchronized fun tap(usage: Int, extraMods: Int = 0) {
        val saved = modifiers
        modifiers = modifiers or extraMods
        pressed.add(usage)
        send(HidDescriptor.ID_KEYBOARD, keyboardReport())
        pressed.remove(usage)
        send(HidDescriptor.ID_KEYBOARD, keyboardReport())
        modifiers = saved
        if (extraMods != 0) send(HidDescriptor.ID_KEYBOARD, keyboardReport())
    }

    // ---------------- mouse ----------------

    @Volatile private var mouseButtons = 0

    /** Coalesced: any number of calls between two Bluetooth slots become one report. */
    fun mouseMove(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        synchronized(motionLock) { pendDx += dx; pendDy += dy; queueFlush() }
    }

    fun scroll(vertical: Int, horizontal: Int) {
        if (vertical == 0 && horizontal == 0) return
        synchronized(motionLock) { pendWheel += vertical; pendPan += horizontal; queueFlush() }
    }

    /** button: 0=left, 1=right, 2=middle, 3=back, 4=forward. Never coalesced. */
    @Synchronized fun mouseButton(button: Int, down: Boolean) {
        mouseButtons = if (down) mouseButtons or (1 shl button) else mouseButtons and (1 shl button).inv()
        val b = mouseButtons
        discrete { senderButtons = b; raw(HidDescriptor.ID_MOUSE, byteArrayOf(b.toByte(), 0, 0, 0, 0)) }
    }

    /** A complete click, held for 15 ms like a real mouse button. A zero-length click
     *  (press and release in the same instant) is missed by games and some programs. */
    fun click(button: Int) {
        val bit = 1 shl button
        val downB: Int; val upB: Int
        synchronized(this) { downB = mouseButtons or bit; upB = mouseButtons and bit.inv(); mouseButtons = upB }
        discrete {
            senderButtons = downB; raw(HidDescriptor.ID_MOUSE, byteArrayOf(downB.toByte(), 0, 0, 0, 0))
            Thread.sleep(15)
            senderButtons = upB; raw(HidDescriptor.ID_MOUSE, byteArrayOf(upB.toByte(), 0, 0, 0, 0))
        }
    }

    // ---------------- gamepad ----------------

    @Volatile private var lastPad: ByteArray? = null

    fun gamepad(state: GamepadState) {
        val r = state.toReport()
        val prev = lastPad
        if (prev != null && prev.contentEquals(r)) return  // only send changes
        lastPad = r
        // Button/d-pad change: send in order so a quick tap is never lost.
        // Stick/trigger-only change: coalesce, only the newest position matters.
        val buttonsChanged = prev == null || prev[0] != r[0] || prev[1] != r[1] || prev[2] != r[2]
        if (buttonsChanged) {
            synchronized(motionLock) { pendPad = null }
            send(HidDescriptor.ID_GAMEPAD, r)
        } else synchronized(motionLock) { pendPad = r; queueFlush() }
    }

    /** Release everything so nothing sticks if the app loses focus. */
    @Synchronized fun releaseAll() {
        modifiers = 0; pressed.clear()
        send(HidDescriptor.ID_KEYBOARD, keyboardReport())
        synchronized(motionLock) { pendDx = 0; pendDy = 0; pendWheel = 0; pendPan = 0 }
        mouseButtons = 0
        discrete { senderButtons = 0; raw(HidDescriptor.ID_MOUSE, ByteArray(5)) }
        lastPad = null
        gamepad(GamepadState())
    }
}
