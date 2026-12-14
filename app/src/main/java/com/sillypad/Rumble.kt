package com.sillypad

import android.content.Context
import android.os.Build
import android.os.CombinedVibration
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.InputDevice

/**
 * Rumble goes to the controller connected to the phone, the phone itself, or both.
 * Many Bluetooth controllers don't let Android use their motors; then only the phone can vibrate.
 */
object Rumble {
    private const val HOLD_MS = 5000L   // motors run until the next update or stop

    /** Where rumble goes (AppState.rumbleTarget). */
    const val BOTH = 0; const val CONTROLLER = 1; const val PHONE = 2
    val TARGET_NAMES = listOf("Controller + phone", "Controller only (phone if it can't)", "Phone only")

    private fun amp(v: Float) = (v.coerceIn(0f, 1f) * 255).toInt().coerceIn(1, 255)

    /** Does Android let us drive this controller's motors? */
    fun controllerCanRumble(dev: InputDevice): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) dev.vibratorManager.vibratorIds.isNotEmpty()
        else @Suppress("DEPRECATION") dev.vibrator.hasVibrator()
    }.getOrDefault(false)

    /** Rumble the given controllers. Returns how many actually have usable motors. */
    fun controllers(devices: List<InputDevice>, big: Float, small: Float): Int {
        val stop = big <= 0.01f && small <= 0.01f
        var used = 0
        for (dev in devices) runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = dev.vibratorManager
                val ids = vm.vibratorIds
                if (ids.isEmpty()) return@runCatching
                used++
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
                used++
                if (stop) v.cancel() else v.vibrate(VibrationEffect.createOneShot(HOLD_MS, amp(maxOf(big, small))))
            }
        }
        return used
    }

    private fun phoneVibrator(ctx: Context): Vibrator? = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
        else @Suppress("DEPRECATION") (ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
    }.getOrNull()

    /** Vibrate the phone itself (one motor: strength = the stronger of the two). Returns false if it can't. */
    fun phone(ctx: Context, big: Float, small: Float): Boolean {
        val v = phoneVibrator(ctx) ?: return false
        if (!v.hasVibrator()) return false
        runCatching {
            val level = maxOf(big, small)
            if (level <= 0.01f) v.cancel()
            else v.vibrate(VibrationEffect.createOneShot(HOLD_MS,
                if (v.hasAmplitudeControl()) amp(level) else VibrationEffect.DEFAULT_AMPLITUDE))
        }
        return true
    }

    /** Apply rumble according to [target]. Returns a short description of what vibrated. */
    fun apply(ctx: Context, target: Int, devices: List<InputDevice>, big: Float, small: Float): String {
        val padCount = if (target == PHONE) 0 else controllers(devices, big, small)
        val usePhone = target == PHONE || target == BOTH || (target == CONTROLLER && padCount == 0)
        val phoneOk = usePhone && phone(ctx, big, small)
        return when {
            padCount > 0 && phoneOk -> "controller and phone"
            padCount > 0 -> "controller"
            phoneOk -> "phone"
            else -> "nothing"
        }
    }

    /** A short buzz (bass hits): [ms] long at [strength] 0..1, on the controller, the phone or both. */
    fun pulse(ctx: Context, target: Int, devices: List<InputDevice>, strength: Float, ms: Long = 70) {
        val amp = amp(strength)
        if (target != PHONE) for (dev in devices) runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = dev.vibratorManager
                if (vm.vibratorIds.isNotEmpty())
                    vm.vibrate(CombinedVibration.createParallel(VibrationEffect.createOneShot(ms, amp)))
            } else @Suppress("DEPRECATION") dev.vibrator.takeIf { it.hasVibrator() }?.vibrate(VibrationEffect.createOneShot(ms, amp))
        }
        if (target != CONTROLLER || devices.none { controllerCanRumble(it) }) runCatching {
            phoneVibrator(ctx)?.takeIf { it.hasVibrator() }?.vibrate(VibrationEffect.createOneShot(ms,
                if (phoneVibrator(ctx)?.hasAmplitudeControl() == true) amp else VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    fun stopAll(ctx: Context, devices: List<InputDevice>) {
        controllers(devices, 0f, 0f)
        phone(ctx, 0f, 0f)
    }
}
