package com.phonepad

import android.os.Build
import android.os.CombinedVibration
import android.os.VibrationEffect
import android.view.InputDevice

/** Drives the rumble motors in the controller(s) connected to the phone (GameSir, Xbox, etc.). */
object Rumble {
    private const val HOLD_MS = 5000L   // motors run until the next update or stop

    private fun amp(v: Float) = (v.coerceIn(0f, 1f) * 255).toInt().coerceIn(1, 255)

    fun apply(devices: List<InputDevice>, big: Float, small: Float) {
        val stop = big <= 0.01f && small <= 0.01f
        for (dev in devices) runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = dev.vibratorManager
                val ids = vm.vibratorIds
                if (ids.isEmpty()) return@runCatching
                if (stop) { vm.cancel(); return@runCatching }
                val combo = CombinedVibration.startParallel()
                ids.forEachIndexed { i, id ->
                    // Usually vibrator 0 = big/left motor, 1 = small/right motor.
                    val level = if (ids.size == 1) maxOf(big, small) else if (i == 0) big else small
                    if (level > 0.01f) combo.addVibrator(id, VibrationEffect.createOneShot(HOLD_MS, amp(level)))
                }
                vm.vibrate(combo.combine())
            } else {
                @Suppress("DEPRECATION")
                val v = dev.vibrator
                if (!v.hasVibrator()) return@runCatching
                if (stop) v.cancel() else v.vibrate(VibrationEffect.createOneShot(HOLD_MS, amp(maxOf(big, small))))
            }
        }
    }
}
