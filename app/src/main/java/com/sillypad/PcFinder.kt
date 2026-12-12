package com.sillypad

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build

/**
 * Finds nearby computers from the phone and pairs with the one you pick, then connects
 * SillyPad to it. (The other way, pairing from the PC's Bluetooth settings, also works.)
 */
@SuppressLint("MissingPermission")   // permissions are requested before start()
class PcFinder(
    private val ctx: Context,
    private val hid: HidController,
    private val onUpdate: () -> Unit,
    private val onMessage: (String) -> Unit,
) {
    private val adapter: BluetoothAdapter? =
        (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter

    val found = LinkedHashMap<String, BluetoothDevice>()
    var scanning = false
        private set
    private var pairing: String? = null
    private var registered = false

    companion object {
        fun isComputer(d: BluetoothDevice): Boolean = runCatching {
            d.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.COMPUTER
        }.getOrDefault(false)
    }

    private fun deviceFrom(i: Intent): BluetoothDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
        else @Suppress("DEPRECATION") i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                BluetoothDevice.ACTION_FOUND -> deviceFrom(i)?.let { d ->
                    // Computers first; skip unnamed gadgets (headphones, watches) that aren't computers.
                    if (isComputer(d) || runCatching { d.name }.getOrNull() != null) { found[d.address] = d; onUpdate() }
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> { scanning = false; onUpdate() }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val d = deviceFrom(i) ?: return
                    if (d.address != pairing) return
                    when (i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)) {
                        BluetoothDevice.BOND_BONDED -> {
                            pairing = null
                            onMessage("Paired with ${hid.name(d)}. Connecting…")
                            hid.connect(d)
                        }
                        BluetoothDevice.BOND_NONE -> {
                            pairing = null
                            onMessage("Pairing with ${hid.name(d)} didn't complete. Accept the code on both the phone and the PC.")
                        }
                    }
                }
            }
        }
    }

    fun start() {
        val a = adapter ?: return onMessage("This phone has no Bluetooth")
        if (!registered) {
            val f = IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            }
            // These broadcasts come from the Bluetooth app, so the receiver must accept them from outside.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) ctx.registerReceiver(receiver, f, Context.RECEIVER_EXPORTED)
            else ctx.registerReceiver(receiver, f)
            registered = true
        }
        runCatching {
            a.cancelDiscovery()
            scanning = a.startDiscovery()
            if (!scanning) onMessage("The phone couldn't start searching. Is Location turned on? (Android needs it to search for Bluetooth devices.)")
        }.onFailure { onMessage("Couldn't search for PCs (${it.javaClass.simpleName})") }
        onUpdate()
    }

    fun pair(d: BluetoothDevice) {
        runCatching { adapter?.cancelDiscovery() }
        scanning = false
        if (d.bondState == BluetoothDevice.BOND_BONDED) { hid.connect(d); return }
        pairing = d.address
        val ok = runCatching { d.createBond() }.getOrDefault(false)
        if (ok) onMessage("Pairing with ${hid.name(d)}: confirm the code on the phone and on the PC.")
        else { pairing = null; onMessage("Couldn't start pairing with ${hid.name(d)}.") }
    }

    fun stop() {
        runCatching { adapter?.cancelDiscovery() }
        scanning = false
        // Keep listening for a pairing that is still in progress; unregister only when idle.
        if (registered && pairing == null) { runCatching { ctx.unregisterReceiver(receiver) }; registered = false }
    }
}
