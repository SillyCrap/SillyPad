package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.os.SystemClock
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt

/** How long after drifting off before the head pops up asking for help (ms). */
private const val PEEK_DELAY = 1800L

// Papercraft 3D look: a slight three-quarter view, with cardboard this thick (character pixels) in this many layers.
private const val BASE_YAW = 16f
private const val BASE_PITCH = -8f
private const val THICKNESS = 16f
private const val LAYERS = 4
private const val PIN = 7f

/**
 * Papercraft projection: a flat piece at depth [z] (screen pixels, + = away), turned [yawDeg] about the
 * vertical axis and tipped [pitchDeg] about the horizontal one, seen in perspective from [dist] pixels away.
 * Written out by hand (instead of android.graphics.Camera) so it behaves the same everywhere and can be tested.
 */
internal fun papercraftMatrix(out: Matrix, yawDeg: Float, pitchDeg: Float, z: Float, dist: Float) {
    val a = Math.toRadians(yawDeg.toDouble()); val b = Math.toRadians(pitchDeg.toDouble())
    val ca = cos(a).toFloat(); val sa = sin(a).toFloat(); val cb = cos(b).toFloat(); val sb = sin(b).toFloat()
    // (x, y, 0) -> moved back by z -> turned (yaw) -> tipped (pitch) -> projected
    out.setValues(floatArrayOf(
        ca, 0f, z * sa,
        sa * sb, cb, -z * ca * sb,
        -sa * cb / dist, sb / dist, 1f + z * ca * cb / dist,
    ))
}

/** One cardboard piece: where it sits in the character (in the character's own pixels) and its pin. */
class Piece(val name: String, val res: Int, val left: Int, val top: Int, val px: Int, val py: Int, val w: Int, val h: Int,
            val parent: String = "body", val stiffness: Float = 70f, val damping: Float = 5f,
            /** How far behind (+) or in front of (-) the body this piece sits, in character pixels (papercraft depth). */
            val depth: Float = 0f)

/** A cardboard puppet: the pieces in drawing order. Made by store/make_buddies.py from the character art. */
class Puppet(val w: Int, val h: Int, val pieces: List<Piece>, val mouthX: Float, val mouthY: Float)

object Puppets {
    val STIFFLES = Puppet(380, 369, listOf(
        Piece("legs_back", R.drawable.stiffles_legs_back, -12, 241, 92, 276, 153, 140, stiffness = 55f, depth = 14f),
        Piece("tail", R.drawable.stiffles_tail, 26, 156, 72, 215, 72, 87, stiffness = 35f, damping = 2.5f, depth = 18f),
        Piece("body", R.drawable.stiffles_body, 37, 126, 149, 218, 264, 190),
        Piece("legs_front", R.drawable.stiffles_legs_front, 189, 233, 261, 261, 110, 120, stiffness = 55f, depth = -12f),
        Piece("head", R.drawable.stiffles_head, 103, -12, 244, 189, 289, 323, stiffness = 90f, damping = 6f, depth = -20f),
        Piece("bell", R.drawable.stiffles_bell, 119, 61, 172, 75, 80, 81, parent = "head", stiffness = 14f, damping = 1.2f, depth = -28f),
    ), mouthX = 304f, mouthY = 242f)
    val LARRY = Puppet(380, 368, listOf(
        Piece("legs_back", R.drawable.larry_legs_back, 177, 258, 200, 312, 85, 103, stiffness = 55f, depth = 14f),
        Piece("tail", R.drawable.larry_tail, -6, 280, 55, 318, 82, 85, stiffness = 35f, damping = 2.5f, depth = 18f),
        Piece("scarf", R.drawable.larry_scarf, -12, 125, 159, 160, 202, 95, stiffness = 18f, damping = 1.6f, depth = 10f),
        Piece("body", R.drawable.larry_body, -12, 96, 154, 239, 294, 283),
        Piece("legs_front", R.drawable.larry_legs_front, 208, 89, 248, 191, 184, 185, stiffness = 55f, depth = -12f),
        Piece("head", R.drawable.larry_head, 110, -12, 222, 130, 220, 168, stiffness = 80f, damping = 5f, depth = -20f),
    ), mouthX = 257f, mouthY = 107f)
    fun of(who: Int) = if (who == BUDDY_LARRY) LARRY else STIFFLES
    val NAMES = listOf("Nobody", "Stiffles the Goat", "Larry the Llama")
}

/**
 * Stiffles / Larry: a cardboard rag-doll pet that lives on top of the screen.
 * Falls the way the phone is tilted, bounces off the edges and the other pet, and reacts (with noises)
 * to taps, pets, rumble, bass, shaking, the controller, toys and the PC connecting.
 * A [BuddyBrain] decides what they get up to on their own.
 * Normally touches pass straight through to the touchpad and keys underneath; in the pet playground
 * ([PetWorld.playground]) you can also hold a pet to pick it up and throw it.
 */
@SuppressLint("ViewConstructor")
class BuddyView(ctx: Context, val who: Int, private val voice: BuddyVoice?, affection: Float, private val world: PetWorld) : View(ctx) {

    private enum class Mood {
        IDLE, HAPPY, STARTLED, LAUGH, DIZZY, SLEEP, SAD, CHEER, LICK, CHARGE, LOOK, ENJOY, FART, SULK, DANCE,
        SCRATCH, ZOOMIES, ROLL, SNIFF, STRETCH, YAWN, EAT, HELD,
        SIT, SHAKEOFF, SNEEZE, REAR, GROOM, TAILCHASE, WAVE, PLAYBOW, SPIT, PREEN, SCOOT, FROLIC, POWERING,
        BOXING, PUNCH,
        POOP, POUNCE, SQUISHED, FLY,
    }

    // How far each gait carries them, in body heights per second at normal playback (measured from the 3D rig,
    // store/rig_pets.py). They move at a pace their legs can keep up with, so hooves don't skate.
    private val walkHps = if (who == BUDDY_LARRY) 0.385f else 0.335f
    private val runHps = if (who == BUDDY_LARRY) 1.674f else 1.165f
    private val scootHps = 0.491f
    private val walkSpeed get() = walkHps * heightPx * (if (who == BUDDY_LARRY) 1.9f else 1.4f) * (if (power == PowerUp.SPEED) 1.8f else 1f)   // Larry strides out; Stiffles ambles
    private val runSpeed get() = runHps * heightPx * 2.0f * (if (power == PowerUp.SPEED) 2.2f else if (power == PowerUp.TINY) 1.4f else 1f)

    // ---- power-ups: eat one, an anime cut-scene plays, then the power
    /** The power they have right now (null: none). */
    var power: PowerUp? = null; private set
    private var powerUntil = 0L
    private var powerScale = 1f; private var powerScaleVel = 0f
    private var lastStomp = 0L; private var lastPowerFx = 0L; private var lastRam = 0L
    /** For the cut-scene: their face, and which way they're looking. */
    val portraitRes get() = puppet.pieces.firstOrNull { it.name == "head" }?.res ?: 0
    val facingRight get() = facing > 0
    val petName get() = if (who == BUDDY_LARRY) "Larry" else "Stiffles"
    private val gravMul get() = if (power == PowerUp.MOON) 0.22f else 1f

    private fun ate(p: PowerUp) {
        activity(); goalX = Float.NaN; brain.on(BuddyEvent.FED)
        setMood(Mood.POWERING, PowerCutsceneView.LENGTH + 400L)
        say(BuddySound.POWERUP, force = true)
        val (hx, hy) = onScreen(puppet.mouthX, puppet.mouthY)
        impact(hx, hy, null, 1f)
        val cb = world.onPowerUp
        if (cb == null) startPower(p) else cb(this, p) { startPower(p) }
    }

    fun startPower(p: PowerUp) {
        val now = SystemClock.uptimeMillis()
        power = p; powerUntil = now + p.seconds * 1000L
        setMood(Mood.HAPPY, 700); squash = 0.3f; kickAll(14f); activity()
        val (fx0, fy0) = feet()
        impact(px, py - radius * 0.3f, null, 1.4f)
        fx(FxKind.WORD, px, py - radius * 1.6f, 0f, -dp(50f), 1000L, dp(22f), (rnd() - 0.5f) * 14f, p.title.removeSuffix("!!") + "!", p.color2)
        dust(6, 0f, 2f, 1.3f)
        if (p == PowerUp.GIANT) say(BuddySound.CHARGE, force = true) else say(BuddySound.CHEER, force = true)
        nextThink = 0L
        if (p == PowerUp.BOXING) {                                       // a boxing match: the other one gloves up too
            hitsTaken = 0; nextPunch = now + 900
            friend()?.takeIf { it.power == null && it.mood != Mood.SLEEP }?.let { f -> f.postDelayed({ f.joinFight() }, 500) }
        }
    }

    // ---- boxing (the STRENGTH power-up): up on the hind legs, gloves on, three clean hits and it's a K.O.
    private var hitsTaken = 0
    private var nextPunch = 0L
    private var punchLeft = true
    /** The 3D view shows the boxing gloves while this is true. */
    val gloves get() = power == PowerUp.BOXING

    private fun joinFight() {
        val now = SystemClock.uptimeMillis()
        power = PowerUp.BOXING; powerUntil = now + PowerUp.BOXING.seconds * 1000L
        hitsTaken = 0; nextPunch = now + 1200
        setMood(Mood.BOXING, 800); activity()
        fx(FxKind.WORD, px, py - radius * 1.6f, 0f, -dp(50f), 1000L, dp(24f), (rnd() - 0.5f) * 12f, "FIGHT!", Color.rgb(255, 200, 40))
        say(BuddySound.CHARGE, force = true)
    }

    private fun throwPunch(f: BuddyView?, now: Long) {
        punchLeft = !punchLeft
        setMood(Mood.PUNCH, 380)
        say(BuddySound.HMPH)
        if (f != null) facing = if (f.px > px) 1f else -1f
        val dir = facing
        postDelayed({
            if (power != PowerUp.BOXING || f == null || !f.shown) return@postDelayed
            val reach = (radius + f.radius) * 1.15f
            if (abs(f.px - px) > reach || abs(f.py - py) > radius * 1.5f) return@postDelayed   // whiffed: too far
            if (f.mood == Mood.PUNCH && Math.random() < 0.4 || Math.random() < 0.18) {            // ducked it
                f.hop(dp(200f)); f.vx += dir * dp(220f)
                fx(FxKind.WORD, f.px, f.py - f.radius * 1.4f, 0f, -dp(40f), 600L, dp(15f), 0f, "miss!", Color.WHITE)
                return@postDelayed
            }
            f.punched(dir, this)
        }, 160)
    }

    private fun punched(dir: Float, by: BuddyView) {
        hitsTaken++
        activity(); brain.on(BuddyEvent.BONK)
        val (hx, hy) = onScreen(puppet.mouthX, puppet.mouthY)
        if (hitsTaken >= 3) {                                                 // K.O.!
            knocked(dir)
            setMood(Mood.DIZZY, 3500)
            fx(FxKind.WORD, px, py - radius * 2f, 0f, -dp(30f), 1600L, dp(40f), (rnd() - 0.5f) * 10f, "K.O.!", Color.rgb(255, 60, 60))
            impact(hx, hy, null, 1.6f)
            voice?.play(who, BuddySound.BELL)
            by.postDelayed({ by.setMood(Mood.CHEER, 1600); by.say(BuddySound.CHEER, force = true); by.hop(by.dp(420f)) }, 350)
            val now = SystemClock.uptimeMillis()                              // match over: gloves off soon
            powerUntil = now + 1800; by.powerUntil = now + 1800
            return
        }
        vx += dir * dp(300f); hop(dp(160f)); kickAll(10f); squash = 0.2f
        impact(hx, hy, listOf("POW!", "BAM!", "WHACK!", "BIFF!").random(), 1f)
        setMood(Mood.STARTLED, 350); say(BuddySound.STARTLED)
    }

    private fun endPower() {
        power = null
        say(BuddySound.POWERDOWN, force = true)
        dust(7, 0f, 2.2f, 1.4f)
        val (hx, hy) = onScreen(puppet.mouthX, puppet.mouthY)
        fx(FxKind.WORD, hx, hy - radius, 0f, -dp(30f), 900L, dp(15f), 0f, "aww…", Color.rgb(220, 220, 240))
        setMood(Mood.SAD, 900)
    }

    private fun stepPower(now: Long, dt: Float) {
        val p = power
        if (p != null && now > powerUntil && mood != Mood.POWERING) endPower()
        // grow and shrink on a spring: a cartoon "boing" into the new size
        val target = when (power) { PowerUp.GIANT -> 2.2f; PowerUp.TINY -> 0.45f; else -> 1f }
        powerScaleVel += ((target - powerScale) * 90f - powerScaleVel * 9f) * dt
        powerScale = (powerScale + powerScaleVel * dt).coerceIn(0.3f, 2.6f)
        if (p == null || mood == Mood.POWERING || !placed || away) return
        val idle = mood == Mood.IDLE && goalX.isNaN() && !grabbed
        val f = friend()
        when (p) {
            PowerUp.SPEED -> {
                if (idle && onGround) act(BuddyAct.ZOOMIES, now)
                if (abs(vx) > walkSpeed && now - lastPowerFx > 35) {              // a fire trail
                    lastPowerFx = now; val (fx0, fy0) = feet()
                    fx(FxKind.PUFF, fx0 - sign(vx) * radius * 0.4f, fy0 - radius * rnd() * 0.8f, -sign(vx) * dp(80f), -dp(60f), 380L,
                        dp(10f + rnd() * 6f) * sizeScale, color = if (rnd() < 0.5f) Color.rgb(255, 150, 40) else Color.rgb(255, 220, 70))
                }
            }
            PowerUp.GIANT -> {
                if (idle) { if (f != null && Math.random() < 0.6) { goalAct = BuddyAct.PLAY_FRIEND; goalX = f.px; goalY = f.py; goalUntil = now + 4000 } else act(BuddyAct.WANDER, now) }
                if (onGround && abs(vx) > walkSpeed * 0.3f && now - lastStomp > 520) {   // STOMP... STOMP...
                    lastStomp = now; dust(4, 0f, 1.8f, 1.5f); squash = 0.12f
                    if (Math.random() < 0.35) { val (fx0, fy0) = feet(); fx(FxKind.WORD, fx0, fy0 - radius * 0.4f, 0f, -dp(30f), 600L, dp(18f), (rnd() - 0.5f) * 16f, "STOMP!", Color.rgb(255, 120, 80)) }
                    say(BuddySound.BONK)
                    for (o in world.pets) if (o !== this && o.onGround && o.shown) { o.hop(dp(180f)); o.kickAll(6f) }      // the ground shakes
                    for (t in world.toys) if (t.kind != Toy.POWER && !t.held) t.vy -= dp(260f)
                    performHapticFeedback(android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                }
            }
            PowerUp.TINY -> {
                if (idle) act(if (Math.random() < 0.5) BuddyAct.WANDER else BuddyAct.FROLIC, now)
                if (Math.random() < 0.9 * dt) { say(BuddySound.TAP, force = true); val (hx, hy) = onScreen(puppet.mouthX, puppet.mouthY)
                    fx(FxKind.WORD, hx, hy - radius, 0f, -dp(40f), 500L, dp(11f), 0f, "squeak!", Color.WHITE) }
            }
            PowerUp.MOON -> {
                if (idle && onGround) act(BuddyAct.FROLIC, now)
                if (!onGround && now - lastPowerFx > 80) { lastPowerFx = now
                    fx(FxKind.SPARKLE, px + (rnd() - 0.5f) * radius * 2f, py + radius * 0.6f, 0f, dp(20f), 700L, dp(6f + rnd() * 5f) * sizeScale) }
            }
            PowerUp.BOXING -> {
                if (mood == Mood.IDLE && !grabbed) setMood(Mood.BOXING, 600)       // the stance, between punches
                if (mood == Mood.BOXING && onGround && !grabbed) {
                    val target = f?.takeIf { it.shown }
                    if (target != null) {
                        val dx = target.px - px
                        facing = if (dx > 0) 1f else -1f
                        val reach = (radius + target.radius) * 1.05f
                        if (abs(dx) > reach) { vx += (sign(dx) * max(walkSpeed * 1.5f, runSpeed * 0.45f) - vx) * min(1f, 6f * dt); driving = true }   // shuffle in
                        else if (now > nextPunch) { nextPunch = now + 450 + (Math.random() * 500).toLong(); throwPunch(target, now) }
                    } else if (now > nextPunch) { nextPunch = now + 700; throwPunch(null, now) }              // shadowboxing
                }
            }
            PowerUp.RAINBOW -> {
                if (idle && f != null) { goalAct = BuddyAct.PLAY_TAG; tagWith = f; goalX = f.px; goalY = f.py; goalUntil = now + 4000 }
                if (abs(vx) > walkSpeed * 0.5f && now - lastPowerFx > 40) { lastPowerFx = now; val (fx0, fy0) = feet()
                    fx(FxKind.PUFF, fx0 - sign(vx) * radius * 0.3f, fy0 - radius * rnd(), 0f, -dp(20f), 500L, dp(9f) * sizeScale,
                        color = Color.HSVToColor(floatArrayOf((now / 4 % 360).toFloat(), 0.7f, 1f))) }
            }
        }
    }

    /** Giant or rainbow-powered, running into the other one sends it flying. */
    private fun ram(o: BuddyView, dirX: Float, now: Long): Boolean {
        val p = power ?: return false
        if (p != PowerUp.GIANT && p != PowerUp.RAINBOW) return false
        if (now - lastRam < 900 || o.power == PowerUp.RAINBOW) return false
        lastRam = now
        o.knocked(dirX)
        impact((px + o.px) / 2, (py + o.py) / 2, if (p == PowerUp.RAINBOW) "POW!" else "WHAM!", 1.3f)
        say(BuddySound.LAUGH, force = true)
        return true
    }
    /** Pushing themselves along this frame (walking, running, scooting): no braking friction then. */
    private var driving = false

    // ---- cartoon effects (anime / Looney Tunes): dust, speed lines, impact bursts, stars, comic words, sweat...
    private enum class FxKind { PUFF, STAR, BURST, WORD, SWEAT, SPARKLE, VEIN }
    private class Fx(val kind: FxKind, var x: Float, var y: Float, var vx: Float, var vy: Float, val born: Long, val life: Long,
                     val size: Float, val angle: Float = 0f, val text: String = "", val color: Int = Color.WHITE)
    private val fx = ArrayList<Fx>()
    private val fxPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fxLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private var lastDust = 0L
    private fun rnd() = Math.random().toFloat()
    private fun fx(kind: FxKind, x: Float, y: Float, vx: Float, vy: Float, life: Long, size: Float, angle: Float = 0f, text: String = "", color: Int = Color.WHITE) {
        if (fx.size < 90) fx.add(Fx(kind, x, y, vx, vy, SystemClock.uptimeMillis(), life, size, angle, text, color))
    }
    /** Where the hooves meet the floor (down from the middle, whichever way down is). */
    private fun feet(): Pair<Float, Float> {
        val g = hypot(dgx, dgy); val ux = if (g > 2f) dgx / g else 0f; val uy = if (g > 2f) dgy / g else 1f
        val r = heightPx * 0.42f
        return (px + ux * r) to (py + uy * r)
    }
    /** A puff of dust at the hooves, kicked [dir] (-1 back... whichever way along the floor), [n] clouds. */
    private fun dust(n: Int, dir: Float, spread: Float = 1f, big: Float = 1f) {
        val (fxx, fyy) = feet()
        for (k in 0 until n) fx(FxKind.PUFF, fxx + (rnd() - 0.5f) * radius * spread, fyy - rnd() * dp(4f),
            dir * dp(60f + rnd() * 120f), -dp(30f + rnd() * 60f), 450L + (rnd() * 250).toLong(), dp(9f + rnd() * 8f) * sizeScale * big)
    }
    /** An impact: radial burst lines, stars flying off, and a comic word. */
    private fun impact(x: Float, y: Float, word: String?, big: Float = 1f) {
        fx(FxKind.BURST, x, y, 0f, 0f, 260L, dp(46f) * sizeScale * big, rnd() * 360f)
        for (k in 0 until (4 * big).toInt().coerceAtLeast(2)) {
            val a = rnd() * 6.283f
            fx(FxKind.STAR, x, y, cos(a) * dp(260f + rnd() * 200f), sin(a) * dp(260f + rnd() * 200f) - dp(120f), 650L, dp(9f + rnd() * 5f) * sizeScale, rnd() * 360f,
                color = if (k % 2 == 0) Color.rgb(255, 225, 70) else Color.WHITE)
        }
        if (word != null) postDelayed({ voice?.play(who, BuddySound.POW) }, 30)
        if (word != null) fx(FxKind.WORD, x, y - dp(30f) * sizeScale, 0f, -dp(40f), 900L, dp(24f) * big, (rnd() - 0.5f) * 24f, word,
            listOf(Color.rgb(255, 210, 40), Color.rgb(255, 110, 70), Color.rgb(120, 220, 255)).random())
    }
    private fun bonkWord() = listOf("BONK!", "POW!", "WHAM!", "THUD!", "BOINK!").random()

    private fun stepFx(now: Long, dt: Float) {
        val it = fx.iterator()
        while (it.hasNext()) {
            val f = it.next()
            if (now - f.born > f.life) { it.remove(); continue }
            when (f.kind) {
                FxKind.STAR -> { f.vy += dp(900f) * dt; f.vx *= exp(-1.5f * dt) }
                FxKind.PUFF -> { f.vx *= exp(-3f * dt); f.vy *= exp(-2f * dt) }
                FxKind.SWEAT -> f.vy += dp(500f) * dt
                else -> {}
            }
            f.x += f.vx * dt; f.y += f.vy * dt
        }
        if (!placed || away) return
        val fastNow = abs(vx) > runSpeed * 0.7f
        // a trail of dust off the back hooves at speed
        if (onGround && fastNow && now - lastDust > 70) { lastDust = now; dust(1, -sign(vx), 0.5f, 0.8f) }
        // braking hard: a skid, dust thrown forward
        if (onGround && !driving && abs(vx) > walkSpeed * 1.4f && now - lastDust > 50) { lastDust = now; dust(1, sign(vx) * 0.6f, 0.4f, 0.9f) }
        // sweat when held up and cross about it, sparkles when happy, a throbbing vein when sulking
        if (grabbed && brain.grumpy && Math.random() < 2.5 * dt) {
            val (hx, hy) = onScreen(puppet.mouthX, puppet.mouthY)
            fx(FxKind.SWEAT, hx + dp(10f) * facing, hy - radius * 0.8f, facing * dp(60f), -dp(80f), 700L, dp(6f) * sizeScale)
        }
        if ((mood == Mood.HAPPY || mood == Mood.ENJOY || mood == Mood.CHEER || mood == Mood.FROLIC) && Math.random() < 6 * dt)
            fx(FxKind.SPARKLE, px + (rnd() - 0.5f) * radius * 2.4f, py - rnd() * radius * 1.6f, 0f, -dp(20f), 600L, dp(7f + rnd() * 5f) * sizeScale)
        if (mood == Mood.SULK && fx.none { it.kind == FxKind.VEIN }) {
            val (hx, hy) = onScreen(puppet.mouthX, puppet.mouthY)
            fx(FxKind.VEIN, hx - dp(6f) * facing, hy - radius * 0.9f, 0f, 0f, 1600L, dp(11f) * sizeScale)
        }
    }

    private val glovePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun drawGloves2D(c: Canvas, now: Long) {
        if (!gloves || render3d || !placed || away) return
        val (mx, my) = onScreen(puppet.mouthX, puppet.mouthY)
        val t = (now - moodStart) / 1000f
        val ext = if (mood == Mood.PUNCH) sin(PI.toFloat() * min(1f, t / 0.38f)) else 0f
        val r = radius * 0.32f
        for (k in 0..1) {
            val lead = (k == 0) == punchLeft
            val out = if (lead) ext else 0f
            val bob = sin(now / 120f + k * 2f) * r * 0.2f
            val gx = mx + facing * (radius * (0.15f + 0.25f * k) + out * radius * 0.9f)
            val gy = my + radius * (0.55f + 0.15f * k) + bob - out * radius * 0.2f
            glovePaint.color = Color.rgb(200, 20, 20); c.drawCircle(gx, gy, r, glovePaint)
            glovePaint.color = Color.argb(150, 255, 255, 255); c.drawCircle(gx - r * 0.3f, gy - r * 0.35f, r * 0.3f, glovePaint)
            glovePaint.color = Color.rgb(240, 240, 230); c.drawRect(gx - facing * r * 1.1f - r * 0.25f, gy - r * 0.45f, gx - facing * r * 1.1f + r * 0.25f, gy + r * 0.45f, glovePaint)
        }
    }

    private fun drawFx(c: Canvas, now: Long) {
        drawGloves2D(c, now)
        val pw = power
        if ((pw != null || mood == Mood.POWERING) && placed && !away) {          // a glowing aura while powered up
            val left = if (pw != null) (powerUntil - now) / 1000f else 9f
            val blink = if (left < 2.5f && (now / 120) % 2 == 0L) 0.3f else 1f      // flickers as it wears off
            val base = pw?.color ?: Color.rgb(255, 240, 150)
            for (k in 3 downTo 1) {
                val col = if (pw == PowerUp.RAINBOW) Color.HSVToColor(floatArrayOf(((now / 3 + k * 60) % 360).toFloat(), 0.75f, 1f)) else base
                fxPaint.color = (col and 0x00FFFFFF) or (((36 * blink / k).toInt()) shl 24)
                c.drawCircle(px, py, radius * (1.05f + k * 0.22f + 0.05f * sin(now / 90f)), fxPaint)
            }
        }
        // anime speed lines streaming off the back at a gallop (or a fling)
        val sp = hypot(vx, vy)
        if (placed && !away && sp > runSpeed * 0.75f) {
            val a = ((sp - runSpeed * 0.75f) / runSpeed).coerceIn(0f, 1f)
            val ux = vx / sp; val uy = vy / sp
            fxLine.strokeWidth = dp(2f); fxLine.color = Color.argb((150 * a).toInt(), 255, 255, 255)
            for (k in 0 until 6) {
                val seed = ((now / 60) + k * 7919) % 97 / 97f
                val off = (k / 5f - 0.5f) * radius * 1.8f + (seed - 0.5f) * dp(8f)
                val back = radius * (0.9f + seed * 0.6f)
                val len = dp(30f + 40f * a) * (0.6f + seed)
                val sx = px - ux * back - uy * off; val sy = py - uy * back + ux * off
                c.drawLine(sx, sy, sx - ux * len, sy - uy * len, fxLine)
            }
        }
        for (f in fx) {
            val t = ((now - f.born).toFloat() / f.life).coerceIn(0f, 1f)
            when (f.kind) {
                FxKind.PUFF -> {
                    fxPaint.color = if (f.color == Color.WHITE) Color.argb((150 * (1 - t)).toInt(), 235, 225, 205)
                        else (f.color and 0x00FFFFFF) or (((200 * (1 - t)).toInt()) shl 24)
                    c.drawCircle(f.x, f.y, f.size * (0.5f + t), fxPaint)
                    fxPaint.color = Color.argb((90 * (1 - t)).toInt(), 255, 255, 255)
                    c.drawCircle(f.x - f.size * 0.25f, f.y - f.size * 0.25f, f.size * (0.25f + 0.5f * t), fxPaint)
                }
                FxKind.STAR -> {
                    fxPaint.color = f.color; fxPaint.alpha = (255 * (1 - t * t)).toInt()
                    c.save(); c.translate(f.x, f.y); c.rotate(f.angle + t * 540f)
                    c.drawPath(starPath(f.size), fxPaint); c.restore()
                }
                FxKind.BURST -> {                                                    // the impact frame: lines flying out
                    fxLine.color = Color.argb((230 * (1 - t)).toInt(), 255, 245, 200); fxLine.strokeWidth = dp(3f) * (1 - t * 0.6f)
                    for (k in 0 until 12) {
                        val a = Math.toRadians((f.angle + k * 30f + (k % 3) * 7f).toDouble())
                        val r0 = f.size * (0.35f + t * 0.6f); val r1 = f.size * (0.7f + t * 0.9f) * (if (k % 2 == 0) 1f else 0.75f)
                        c.drawLine(f.x + (cos(a) * r0).toFloat(), f.y + (sin(a) * r0).toFloat(), f.x + (cos(a) * r1).toFloat(), f.y + (sin(a) * r1).toFloat(), fxLine)
                    }
                }
                FxKind.WORD -> {                                                     // POW! pops in big, settles, fades
                    val pop = if (t < 0.15f) 0.4f + t / 0.15f * 0.9f else 1.3f - 0.3f * min(1f, (t - 0.15f) / 0.2f)
                    val alpha = if (t > 0.7f) (1 - t) / 0.3f else 1f
                    c.save(); c.translate(f.x, f.y); c.rotate(f.angle)
                    textPaint.textSize = f.size * pop; strokePaint.textSize = f.size * pop; strokePaint.strokeWidth = f.size * pop * 0.16f
                    strokePaint.alpha = (255 * alpha).toInt(); textPaint.color = f.color; textPaint.alpha = (255 * alpha).toInt()
                    c.drawText(f.text, 0f, 0f, strokePaint); c.drawText(f.text, 0f, 0f, textPaint)
                    c.restore(); strokePaint.alpha = 200
                }
                FxKind.SWEAT -> {
                    fxPaint.color = Color.argb((220 * (1 - t)).toInt(), 140, 200, 255)
                    c.drawCircle(f.x, f.y, f.size, fxPaint)
                    val path = android.graphics.Path().apply { moveTo(f.x - f.size, f.y); lineTo(f.x, f.y - f.size * 2.2f); lineTo(f.x + f.size, f.y); close() }
                    c.drawPath(path, fxPaint)
                }
                FxKind.SPARKLE -> {
                    fxPaint.color = Color.argb((255 * sin(PI.toFloat() * t)).toInt(), 255, 250, 200)
                    c.save(); c.translate(f.x, f.y); c.rotate(45f * t)
                    c.drawPath(starPath(f.size * sin(PI.toFloat() * t), 4, 0.25f), fxPaint); c.restore()
                }
                FxKind.VEIN -> {                                                     // the anime anger mark, throbbing
                    val beat = 1f + 0.18f * sin(t * 40f)
                    fxLine.color = Color.argb((255 * (1 - t * t)).toInt(), 235, 50, 50); fxLine.strokeWidth = dp(2.6f)
                    val r = f.size * beat
                    for (k in 0 until 4) {
                        c.save(); c.translate(f.x, f.y); c.rotate(k * 90f)
                        c.drawArc(r * 0.15f, r * 0.15f, r * 1.1f, r * 1.1f, 180f, 90f, false, fxLine)
                        c.restore()
                    }
                }
            }
        }
    }

    private val starPaths = HashMap<Int, android.graphics.Path>()
    private fun starPath(r: Float, points: Int = 5, inner: Float = 0.45f): android.graphics.Path {
        val path = android.graphics.Path()
        for (i in 0 until points * 2) {
            val rr = if (i % 2 == 0) r else r * inner
            val a = PI * i / points - PI / 2
            val x = (cos(a) * rr).toFloat(); val y = (sin(a) * rr).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close(); return path
    }

    /** Looney Tunes: legs spinning on the spot before they take off. */
    private var windupUntil = 0L
    val windingUp get() = SystemClock.uptimeMillis() < windupUntil
    /** Stretched along the way they're flying (0 standing); for the 3D squash and stretch. */
    val toonStretch get() = if (onGround || grabbed) 0f else (hypot(vx, vy) / dp(2600f)).coerceIn(0f, 0.28f)

    /** A glob of llama spit in flight (screen px, px/s), aimed at [target]. */
    private class Glob(var x: Float, var y: Float, var vx: Float, var vy: Float, val target: BuddyView?, val born: Long)
    private val globs = ArrayList<Glob>()

    // Tag: who they're playing with, and how many times "it" has swapped.
    private var tagWith: BuddyView? = null
    private var tagRounds = 0
    /** Shake it off once this mood's over (after a bonk, a spit, a fart in the face). */
    private var shakeNext = false
    /** A word shouted over the head for a moment: "tag!", "ACHOO!", "ew!". */
    private var shout = ""; private var shoutUntil = 0L
    private fun shout(s: String, ms: Long = 900) {
        shout = s; shoutUntil = SystemClock.uptimeMillis() + ms
        when (s.lowercase()) {                                        // every word gets its own noise
            "tag!" -> say(BuddySound.TAG, force = true)
            "hi!" -> say(BuddySound.HELLO, force = true)
            "ew!" -> say(BuddySound.EW, force = true)
            "hey!" -> say(BuddySound.HEY, force = true)
            "wheee!", "boing!" -> say(BuddySound.YIPPEE, force = true)
            "whoa!" -> say(BuddySound.WHOA, force = true)
        }
    }

    /** Something left on the glass: slobber from a lick, a crack from a head-butt, or a cloud. */
    private class Mark(val x: Float, val y: Float, val crack: Boolean, val born: Long, val angle: Float, val len: Float, val cloud: Boolean = false)
    private val marks = ArrayList<Mark>()
    private var chargeSide = 0f

    /** Needs and decisions: see [BuddyBrain]. */
    val brain = BuddyBrain(who, affection)
    private var nextThink = 0L
    // Where they're heading on their own (wandering, following a finger, a toy, the other pet).
    private var goalX = Float.NaN; private var goalY = Float.NaN
    private var goalUntil = 0L
    private var goalAct = BuddyAct.REST
    private var nextStep = 0L
    private var zoomDir = 1f
    private var lastTouchX = 0f; private var lastTouchY = 0f; private var lastTouchAt = 0L

    private val puppet = Puppets.of(who)
    private val bitmaps: List<Bitmap?> = puppet.pieces.map { p ->
        runCatching { BitmapFactory.decodeResource(resources, p.res, BitmapFactory.Options().apply { inScaled = false }) }.getOrNull()
    }
    private val n = puppet.pieces.size
    private val ang = FloatArray(n)                     // each piece's swing (radians), relative to its parent
    private val angVel = FloatArray(n)
    private val headIdx = puppet.pieces.indexOfFirst { it.name == "head" }

    /** Size multiplier from settings. */
    var sizeScale = 1f
        set(v) { field = v; invalidate() }

    private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)
    private val unit get() = dp(96f) * sizeScale * powerScale / puppet.h   // screen px per character px
    /** Rough size of the body, for bumping into things. */
    val radius get() = puppet.h * unit * 0.42f

    // Body physics (screen pixels, centre of the character)
    var px = 0f; private set
    var py = 0f; private set
    /** Has been put on screen yet (px can go negative on purpose: drifting off the left edge). */
    private var placed = false
    private var vx = 0f; private var vy = 0f
    private var prevVx = 0f; private var prevVy = 0f
    private var tilt = 0f                    // body angle, follows "down"
    private var spin = 0f; private var spinVel = 0f     // extra tumbling on top of that
    private var facing = 1f                  // 1 = facing right (as drawn), -1 = left
    // Papercraft 3D: they turn round (yaw) and tip toward / away from you (pitch), in degrees.
    private var yaw = BASE_YAW; private var yawVel = 0f
    private var pitch = BASE_PITCH; private var pitchVel = 0f
    private var onGround = false
    private val gx get() = world.gx            // the pull (weak when floaty)
    private val gy get() = world.gy
    private val dgx get() = world.downX        // which way is down, at full strength (for standing, tilting, hopping)
    private val dgy get() = world.downY

    private var mood = Mood.IDLE
    private var moodUntil = 0L
    private var moodStart = 0L
    private var lastActivity = SystemClock.uptimeMillis()
    private var lastSound = 0L
    private var lastBonk = 0L
    private var lastTaps = ArrayDeque<Long>()
    private var squash = 0f                  // impact squash, decays
    private var bassLevel = 0f
    private var lastBassHop = 0L
    private var rumbleSince = 0L
    private var laughedThisRumble = false
    private var lastRumble = 0f
    val charging get() = mood == Mood.CHARGE && SystemClock.uptimeMillis() - moodStart in 300..1300

    private var lastFrame = 0L
    private var nextSnore = 0L
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; style = Paint.Style.STROKE; color = Color.argb(200, 40, 25, 10)
    }
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val brass = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(214, 172, 66) }
    private val brassEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(110, 80, 25); style = Paint.Style.STROKE }
    private val brassShine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(200, 255, 240, 190) }

    init {
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    // ------------------------------------------------------------------ fingers: tap, pet (head = happy, butt = fart)

    private class Finger(val downAt: Long, val sx: Float, val sy: Float, var lx: Float, var ly: Float,
                         var travel: Float = 0f, val onBuddy: Boolean, var headPet: Float = 0f, var buttPet: Float = 0f)
    private val fingers = HashMap<Int, Finger>()
    private var lastPetSound = 0L
    private var lastFart = 0L
    private val held get() = grabbed || fingers.values.any { it.onBuddy }

    private fun bodyMatrix(): Matrix = Matrix().apply {
        postTranslate(-puppet.w / 2f, -puppet.h / 2f)
        postScale(unit * facing, unit)
        postRotate(Math.toDegrees((tilt + spin).toDouble()).toFloat())
        postTranslate(px, py)
    }

    private fun onScreen(lx: Float, ly: Float): Pair<Float, Float> {
        val pt = floatArrayOf(lx, ly); bodyMatrix().mapPoints(pt); return pt[0] to pt[1]
    }

    /** Which part of the character is under the screen point: "head", "butt", "body" or null. */
    fun zoneAt(tx: Float, ty: Float): String? {
        if (render3d) {
            // The 3D pet is drawn taller than the cardboard one (Pet3DView: 1.15x the height, its middle at 40% up
            // from the feet), head forward and up: taps go by where it really is on screen, or a tap on its head
            // would miss.
            val h3 = heightPx * 1.15f
            val ahead = if (turnDeg < 90f) 1f else -1f
            val fx = (tx - px) * ahead; val cy = py - 0.1f * h3
            val ex = fx / (h3 * 0.62f); val ey = (ty - cy) / (h3 * 0.55f)
            if (ex * ex + ey * ey > 1f) return null
            return when {
                fx > 0.12f * h3 && ty < py + 0.05f * h3 -> "head"
                fx < -0.22f * h3 -> "butt"
                else -> "body"
            }
        }
        val inv = Matrix(); if (!bodyMatrix().invert(inv)) return null
        val pt = floatArrayOf(tx, ty); inv.mapPoints(pt)
        val lx = pt[0]; val ly = pt[1]
        val slack = 20f
        if (lx < -slack || ly < -slack || lx > puppet.w + slack || ly > puppet.h + slack) return null
        val head = puppet.pieces.getOrNull(headIdx)
        if (head != null && lx in head.left + head.w * 0.25f..(head.left + head.w).toFloat() && ly in head.top.toFloat()..head.top + head.h * 0.75f) return "head"
        val tail = puppet.pieces.firstOrNull { it.name == "tail" }
        if (lx < puppet.w * 0.3f && ly > puppet.h * 0.35f ||
            tail != null && lx in tail.left - slack..tail.left + tail.w + slack && ly in tail.top - slack..tail.top + tail.h + slack) return "butt"
        return "body"
    }

    /** Every finger on the screen ([action] is the MotionEvent action), in this view's coordinates. */
    fun finger(action: Int, id: Int, tx: Float, ty: Float) {
        val now = SystemClock.uptimeMillis()
        when (action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val wasAsleep = mood == Mood.SLEEP
                activity()
                val on = zoneAt(tx, ty) != null
                fingers[id] = Finger(now, tx, ty, tx, ty, onBuddy = on)
                lastTouchX = tx; lastTouchY = ty; lastTouchAt = now
                if (!on) brain.on(BuddyEvent.INPUT)
                if (!on && wasAsleep) { setMood(Mood.STARTLED, 700); hop(dp(200f)); say(BuddySound.STARTLED) }
            }
            MotionEvent.ACTION_MOVE -> {
                val f = fingers[id] ?: return
                val d = hypot(tx - f.lx, ty - f.ly)
                f.travel += d; f.lx = tx; f.ly = ty
                lastTouchX = tx; lastTouchY = ty; lastTouchAt = now
                if (goalAct == BuddyAct.FOLLOW) { goalX = tx; goalY = ty }
                if (grabbed) return
                when (zoneAt(tx, ty)) {
                    "head" -> f.headPet += d
                    "butt" -> f.buttPet += d
                }
                if (f.headPet > dp(70f)) {                  // a good head scratch
                    f.headPet = 0f; activity()
                    if (mood != Mood.ENJOY && !brain.acceptsPet()) {          // still cross with you: turns away
                        brain.on(BuddyEvent.HEAD_PET)                          // ...but it still helps a little
                        if (mood != Mood.SULK) sulk()
                    } else {
                        brain.on(BuddyEvent.HEAD_PET)
                        if (mood != Mood.ENJOY) setMood(Mood.ENJOY, 1600) else moodUntil = now + 1600
                        if (now - lastPetSound > 2200) { lastPetSound = now; say(BuddySound.PURR, force = true) }
                    }
                }
                if (f.buttPet > dp(60f) && now - lastFart > 2500) {
                    f.buttPet = 0f; lastFart = now; activity(); brain.on(BuddyEvent.BUTT_POKE)
                    fart(now)
                    postDelayed({ vx += facing * dp(500f); hop(dp(180f)) }, 350)       // scoot away, embarrassed
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_CANCEL -> {
                val f = fingers.remove(id) ?: return
                if (action != MotionEvent.ACTION_CANCEL && f.onBuddy && !wasGrabbed && f.travel < dp(14f) && now - f.downAt < 350) tapped(zoneAt(tx, ty))
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) { fingers.clear(); wasGrabbed = false }
            }
        }
    }

    private fun fart(now: Long) {
        setMood(Mood.FART, 1500); say(BuddySound.FART, force = true)
        val (bx, by) = buttOnScreen()
        for (k in 0 until 5) marks.add(Mark(bx + (Math.random().toFloat() - 0.5f) * dp(24f), by + (Math.random().toFloat() - 0.5f) * dp(16f),
            false, now + k * 70L, (Math.random() * 360).toFloat(), dp(14f + k * 3f) * sizeScale, cloud = true))
        // anyone standing behind gets a face full
        for (o in world.pets) if (o !== this && hypot(o.px - bx, o.py - by) < o.radius * 2.2f) o.postDelayed({ o.smelled() }, 300)
        // Larry: sometimes it's a big one, and off he goes, superhero style
        if (who == BUDDY_LARRY && world.playground && onGround && !grabbed && power == null && Math.random() < flyChance)
            postDelayed({ if (!grabbed && shown && onGround) superFly() }, 380)
    }

    // ------------------------------------------------------------------ poop, sniffing it, pouncing, flying

    /** Some time after a meal (Pet World only), they need to go. */
    private var poopDue = 0L
    private var sniffing: Toy? = null
    private var pounceOn: BuddyView? = null
    private var squishUntil = 0L
    private var flyBase = 0f; private var lastTrail = 0L
    /** How likely Larry's fart turns into a flight (tests turn it up or off). */
    internal var flyChance = 0.4
    /** How likely they go and sniff what the other one left (tests: 1). */
    internal var noticeChance = 0.75
    /** How likely they turn round to look at their own (tests: 0). */
    internal var admireChance = 0.3
    /** 3D: nose up a touch while flying, Superman style (degrees). */
    var flyTilt3d = 0f; private set

    private fun poop(now: Long) {
        poopDue = 0L; activity()
        setMood(Mood.POOP, 1900); say(BuddySound.GROAN, force = true)
        postDelayed({
            if (mood != Mood.POOP || grabbed) return@postDelayed
            val (bx, by) = buttOnScreen()
            val t = Toy(Toy.POOP, bx - facing * dp(6f), by, dp(14f) * sizeScale.coerceIn(0.7f, 1.4f), "💩")
            world.toys.add(t); world.sound(PetSound.PLOP)
            fx(FxKind.WORD, bx - facing * radius * 0.4f, by - radius * 0.5f, -facing * dp(30f), -dp(40f), 700L, dp(15f), (rnd() - 0.5f) * 20f, "plop!", Color.rgb(200, 150, 90))
            friend()?.let { f -> f.postDelayed({ f.noticePoop(t) }, 1400L + (Math.random() * 2200).toLong()) }
        }, 1150)
    }

    /** The other one just went: come and have a look. */
    private fun noticePoop(t: Toy) {
        if (!t.alive || !shown || grabbed || power != null || !goalX.isNaN()) return
        if (mood != Mood.IDLE && mood != Mood.LOOK && mood != Mood.SIT) return
        if (Math.random() > noticeChance) return
        if (mood == Mood.SIT) mood = Mood.IDLE
        facing = if (t.x > px) 1f else -1f
        shout(if (Math.random() < 0.5) "?" else "sniff?", 700)
        goSniff(t, SystemClock.uptimeMillis())
    }

    private val goingToSniff get() = goalAct == BuddyAct.SNIFF_POOP && !goalX.isNaN()

    private fun goSniff(t: Toy, now: Long) {
        sniffing = t; goalAct = BuddyAct.SNIFF_POOP; goalX = t.x; goalY = t.y; goalUntil = now + 8000
    }

    /** Nose to it... then a verdict: ew, a shrug, or kick some dirt over it. */
    private fun sniffedPoop(t: Toy) {
        facing = if (t.x > px) 1f else -1f
        setMood(Mood.SNIFF, 1500); world.sound(PetSound.SNUFFLE)
        postDelayed({
            if (mood != Mood.SNIFF || grabbed) return@postDelayed
            val r = Math.random()
            when {
                r < 0.45 -> {                                                 // EW
                    setMood(Mood.STARTLED, 900); say(BuddySound.EW, force = true); shout("EW!")
                    vx = -facing * dp(320f); hop(dp(280f)); shakeNext = true; brain.on(BuddyEvent.BULLIED)
                }
                r < 0.7 -> { setMood(Mood.LOOK, 1200); shout(if (who == BUDDY_LARRY) "hmm…" else "...not bad", 1100) }
                else -> {                                                     // bury it: turn round and kick dirt back over it
                    facing = -facing; setMood(Mood.SCRATCH, 1100); world.sound(PetSound.SCRITCH); shout("kick kick", 900)
                    postDelayed({
                        if (!t.alive) return@postDelayed
                        repeat(3) { dust(2, -facing, 1.2f, 1f) }
                        t.alive = false
                    }, 650)
                }
            }
        }, 1100)
    }

    /** Stiffles: a running leap onto Larry's back. Aimed: up, over and down onto him. */
    private fun pounce(f: BuddyView, now: Long): Boolean {
        val ax = world.gx * pxPerG * gravMul; val ay = world.gy * pxPerG * gravMul
        val a = hypot(ax, ay); if (a < dp(600f)) return false              // floaty: no aiming in that
        val ux = ax / a; val uy = ay / a
        val tx = f.px - ux * f.radius * 0.7f; val ty = f.py - uy * f.radius * 0.7f   // the top of his back
        val dx = tx - px; val dy = ty - py
        val drop = dx * ux + dy * uy                                        // + below us, - above
        val lx = dx - ux * drop; val ly = dy - uy * drop                    // along the floor
        val apex = max(-drop, 0f) + radius * 1.1f + dp(24f)
        val v0 = sqrt(2f * a * apex)
        val tFlight = v0 / a + sqrt(2f * (apex + drop).coerceAtLeast(0f) / a)
        if (tFlight <= 0.05f) return false
        vx = lx / tFlight - ux * v0; vy = ly / tFlight - uy * v0
        facing = if (f.px > px) 1f else -1f
        pounceOn = f; squash = 0.25f; dust(3, -facing, 1f, 1f); kickAll(8f)
        setMood(Mood.POUNCE, (tFlight * 1000).toLong() + 900)
        say(BuddySound.CHARGE, force = true); shout("hup!", 600)
        return true
    }

    /** Landed on Larry: he squishes, Stiffles boings off (a backflip in 3D). */
    private fun landedOn(f: BuddyView, ux: Float, uy: Float) {
        pounceOn = null
        f.squishedBy(this)
        vx = -ux * dp(560f) + -uy * facing * dp(160f); vy = -uy * dp(560f) + ux * facing * dp(160f)
        setMood(Mood.CHEER, 1100)
        if (render3d) flipping = true else spinVel += 15f * facing
        say(BuddySound.BOING, force = true); kickAll(10f)
        fx(FxKind.WORD, px, py, 0f, -dp(60f), 800L, dp(22f), (rnd() - 0.5f) * 16f, "BOING!", Color.rgb(255, 230, 120))
    }

    /** Sat on: flattened for a moment, then he's after you (or shakes it off). */
    fun squishedBy(by: BuddyView) {
        val now = SystemClock.uptimeMillis()
        activity(); goalX = Float.NaN; brain.on(BuddyEvent.BULLIED)
        squishUntil = now + 550; squash = 0.6f
        setMood(Mood.SQUISHED, 950); say(BuddySound.GROAN, force = true); shout("oof!", 800)
        dust(4, 0f, 1.6f, 1.2f); kickAll(14f); squishes++
        postDelayed({
            if (mood != Mood.IDLE || grabbed || !by.shown) return@postDelayed
            if (Math.random() < 0.5) act(BuddyAct.PLAY_TAG, SystemClock.uptimeMillis()) else shakeOff()
        }, 1000)
    }
    internal var squishes = 0; private set

    /** Larry's fart-powered flight: up, out flat like a superhero, across the meadow, then down. */
    private fun superFly() {
        val w = width.toFloat()
        val ahead = if (facing > 0) w - px else px
        if (ahead < w * 0.35f) facing = -facing                            // the long way: more sky to fly in
        flyBase = py
        setMood(Mood.FLY, 1800); goalX = Float.NaN
        val (gx0, gy0) = dgx to dgy; val g = hypot(gx0, gy0).coerceAtLeast(0.1f)
        vx = -gx0 / g * dp(760f); vy = -gy0 / g * dp(760f)
        say(BuddySound.WHOOSH, force = true); kickAll(12f); squash = 0.3f
        val (bx, by) = buttOnScreen()
        for (k in 0 until 6) marks.add(Mark(bx + (rnd() - 0.5f) * dp(30f), by + (rnd() - 0.5f) * dp(20f), false,
            SystemClock.uptimeMillis() + k * 40L, rnd() * 360f, dp(18f + k * 4f) * sizeScale, cloud = true))
        fx(FxKind.WORD, bx - facing * radius * 0.6f, by, -facing * dp(70f), -dp(20f), 800L, dp(22f), -facing * 10f, "FWOOSH!", Color.rgb(170, 220, 110))
        flights++
    }
    internal var flights = 0; private set
    /** In the air under his own (gas) power. */
    private val flying get() = mood == Mood.FLY && !grabbed

    private fun stepFly(now: Long, dt: Float) {
        val t = (now - moodStart) / 1000f
        val g = hypot(dgx, dgy).coerceAtLeast(0.1f); val ux = dgx / g; val uy = dgy / g
        val tx = uy * facing; val ty = -ux * facing                         // forward, along the floor
        val alt = radius * 2.3f + sin(t * 6f) * dp(8f)                       // cruise height, bobbing
        val height = (flyBase - py) * uy                                     // how far up he's got (gravity mostly down the screen)
        val up = ((alt - height) * 5f).coerceIn(-dp(500f), dp(700f))
        val cruise = runSpeed * 1.5f
        val vf = vx * tx + vy * ty
        val dv = (cruise * min(1f, t * 3f) - vf) * min(1f, 5f * dt)
        vx += tx * dv; vy += ty * dv
        val vu = -(vx * ux + vy * uy)
        val du = (up - vu) * min(1f, 6f * dt)
        vx -= ux * du; vy -= uy * du
        flyTilt3d += (12f - flyTilt3d) * min(1f, 6f * dt)
        if (now - lastTrail > 70 && marks.size < 40) {                      // a trail of green clouds
            lastTrail = now
            val (bx, by) = buttOnScreen()
            marks.add(Mark(bx, by, false, now, rnd() * 360f, dp(12f + rnd() * 10f) * sizeScale, cloud = true))
        }
        val w = width.toFloat()
        val ahead = if (facing > 0) w - px else px
        if (ahead < radius * 1.6f) {                                         // out of sky: down he comes
            moodUntil = now; shout("whoa!", 600)
        }
    }

    /** The other pet farted right next to them. */
    fun smelled() {
        activity(); brain.on(BuddyEvent.BULLIED)
        setMood(Mood.STARTLED, 900); hop(dp(300f)); vx += -facing * dp(300f); say(BuddySound.STARTLED, force = true)
        shout("ew!"); shakeNext = true
    }

    private fun buttOnScreen(): Pair<Float, Float> {
        val tail = puppet.pieces.firstOrNull { it.name == "tail" }
        return onScreen((tail?.px ?: 40).toFloat(), (tail?.py ?: puppet.h / 2).toFloat())
    }

    /** A quick tap on them. A tap on the butt sometimes counts as a (very short) pet there. */
    private fun tapped(zone: String?) {
        val wasAsleep = mood == Mood.SLEEP
        activity()
        brain.on(if (zone == "butt") BuddyEvent.BUTT_POKE else BuddyEvent.TAP)
        if (!wasAsleep && brain.furious) { mashed(if (lastTouchX < px) -1 else 1); return }   // had enough: head-butts at you
        if (!wasAsleep && brain.grumpy) { sulk(); return }
        val now = SystemClock.uptimeMillis()
        if (zone == "butt" && !wasAsleep && Math.random() < 0.35 && now - lastFart > 2500) { lastFart = now; fart(now); return }
        lastTaps.addLast(now); while (lastTaps.isNotEmpty() && now - lastTaps.first() > 1500) lastTaps.removeFirst()
        jump(dp(380f)); kickAll(6f)
        when {
            lastTaps.size >= 3 -> { setMood(Mood.LAUGH, 1400); say(BuddySound.LAUGH, force = true); lastTaps.clear() }
            wasAsleep -> { setMood(Mood.STARTLED, 900); say(BuddySound.STARTLED, force = true) }
            else -> { setMood(Mood.HAPPY, 700); say(BuddySound.TAP) }
        }
    }

    // ------------------------------------------------------------------ pick up and throw (pet playground)

    private var grabbed = false
    private var wasGrabbed = false
    private var grabCandidate = false
    private var grabX = 0f; private var grabY = 0f            // where the finger is
    private var grabOffX = 0f; private var grabOffY = 0f
    private val startGrab = Runnable { if (grabCandidate && !grabbed) beginGrab() }

    private fun beginGrab() {
        grabbed = true; wasGrabbed = true
        grabOffX = px - grabX; grabOffY = py - grabY
        goalX = Float.NaN
        setMood(Mood.HELD, Long.MAX_VALUE / 4)
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        say(if (brain.grumpy) BuddySound.HMPH else if (Math.random() < 0.5) BuddySound.STARTLED else BuddySound.TAP, force = true)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (away) {
            if (e.actionMasked == MotionEvent.ACTION_DOWN && onPeek(e.x, e.y)) { comeBack(); return true }
            return false
        }
        if (!world.playground) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (zoneAt(e.x, e.y) == null) return false
                grabCandidate = true; grabX = e.x; grabY = e.y
                postDelayed(startGrab, 260)                          // hold to pick up; quick touches are taps and pets
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                // moving before the hold completes is a stroke (a pet), not a pick-up
                if (!grabbed && grabCandidate && hypot(e.x - grabX, e.y - grabY) > dp(10f)) { grabCandidate = false; removeCallbacks(startGrab) }
                if (grabbed || grabCandidate) { grabX = e.x; grabY = e.y }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(startGrab)
                grabCandidate = false
                if (grabbed) {
                    grabbed = false
                    val speed = hypot(vx, vy)
                    val cap = dp(4500f); if (speed > cap) { vx *= cap / speed; vy *= cap / speed }
                    spinVel += vx / dp(300f)
                    if (speed > dp(900f) && !render3d) yawVel += (if (Math.random() < 0.5) -1 else 1) * (500f + speed / dp(4f))   // twirls like a tossed card
                    if (speed > dp(700f)) flung = true
                    if (speed > dp(1300f)) { setMood(Mood.CHEER, 1200); say(BuddySound.CHEER, force = true); brain.on(BuddyEvent.THROWN) }
                    else setMood(Mood.IDLE, 0)
                }
            }
        }
        return true
    }

    // ---- the controller: they bounce along with your presses, lean with the sticks, brace on triggers

    private val prevPressed = BooleanArray(Pad.COUNT)
    private var stickX = 0f; private var stickY = 0f
    private var lookX = 0f; private var lookY = 0f
    private var trigger = 0f

    fun controller(p: PhysState) {
        if (away) return                                          // off screen: can't see or hear it
        var pressed = false
        for (i in 0 until Pad.COUNT) {
            val on = p.pressed.getOrElse(i) { false }
            if (on && !prevPressed[i] && i != Pad.LT && i != Pad.RT) pressed = true
            prevPressed[i] = on
        }
        stickX = if (abs(p.lx) > 0.2f) p.lx else 0f; stickY = if (abs(p.ly) > 0.2f) p.ly else 0f
        lookX = if (abs(p.rx) > 0.2f) p.rx else 0f; lookY = if (abs(p.ry) > 0.2f) p.ry else 0f
        trigger = max(p.lt, p.rt)
        if (pressed) {
            activity(); brain.on(BuddyEvent.INPUT)
            if (headIdx >= 0) angVel[headIdx] += (Math.random().toFloat() - 0.5f) * 7f
            if (onGround && Math.random() < 0.3 && mood == Mood.IDLE) hop(dp(140f))
            if (p.pressed[Pad.LEFT]) facing = -1f else if (p.pressed[Pad.RIGHT]) facing = 1f
        }
        if (stickX != 0f || stickY != 0f || lookX != 0f || lookY != 0f || trigger > 0.1f) activity()
    }

    /** A controller was turned on / plugged in (true), or went away (false). */
    fun controllerConnected(on: Boolean) {
        if (away) return                                          // off screen: can't see or hear it
        activity()
        if (on) { brain.on(BuddyEvent.CONTROLLER); setMood(Mood.CHEER, 1300); hop(dp(360f)); kickAll(6f); say(BuddySound.CHEER, force = true) }
        else { setMood(Mood.SAD, 2000); say(BuddySound.SAD, force = true) }
    }

    /** Something happened (typing, controller input): keeps them awake. */
    fun activity() {
        lastActivity = SystemClock.uptimeMillis()
        if (mood == Mood.SLEEP) setMood(Mood.IDLE, 0)
    }

    /** The game rumbled: a sudden jolt startles them; a long, strong rumble makes them laugh. */
    /**
     * A game rumbled. They shiver along with it (harder the stronger it is), big pulses bounce them off the
     * ground with a "BZZT!", and they react in character: Stiffles (jumpy) screams and leaps, then cracks up if it
     * keeps going; Larry (cool) gives a grumpy "hmph" and stands his ground, and on a long rumble rides it like a dance.
     */
    fun rumble(big: Float, small: Float) {
        if (away) return                                          // off screen: can't see or hear it
        val level = max(big, small)
        val now = SystemClock.uptimeMillis()
        rumbleLevel = level; rumbleAt = now
        if (level > 0.15f && lastRumble <= 0.12f) { rumbleSince = now; laughedThisRumble = false; rodeThisRumble = false }
        if (level > 0.35f && lastRumble <= 0.15f) {
            activity(); brain.on(BuddyEvent.RUMBLE)
            if (!brain.startles(level)) {                                          // Larry: not impressed
                kickAll(4f * level)
                if (mood == Mood.IDLE || mood == Mood.LOOK) { setMood(Mood.SULK, 900); say(BuddySound.HMPH, force = true) }
            } else {
                setMood(Mood.STARTLED, 800); hop(dp(260f) * level); kickAll(10f * level)
                say(BuddySound.STARTLED)
            }
        } else if (level > 0.35f && now - rumbleSince > 900 && !laughedThisRumble && brain.startles(level)) {
            laughedThisRumble = true                                               // Stiffles: ...it tickles
            setMood(Mood.LAUGH, 1500); say(BuddySound.LAUGH, force = true)
        } else if (level > 0.3f && now - rumbleSince > 2000 && !rodeThisRumble && !brain.startles(level) && onGround) {
            rodeThisRumble = true                                                  // Larry: rides it
            setMood(Mood.DANCE, 2200); say(BuddySound.HAPPY); danceTune()
        }
        // big pulses bounce them off the ground
        if (level > 0.6f && onGround && !grabbed && now - lastRumbleBounce > 420 && mood != Mood.SLEEP) {
            lastRumbleBounce = now
            hop(dp(170f) * level * (if (brain.startles(level)) 1.2f else 0.7f)); squash = 0.15f; dust(2, 0f, 1.3f, 0.8f)
            if (Math.random() < 0.3) { val (fx0, fy0) = feet(); fx(FxKind.WORD, fx0, fy0 - radius * 1.2f, 0f, -dp(40f), 600L, dp(15f), (rnd() - 0.5f) * 20f, "BZZT!", Color.rgb(255, 230, 90)); world.sound(PetSound.BZZT) }
        }
        if (level > 0.2f) kickAll(3f * level)
        lastRumble = level
    }
    private var rumbleLevel = 0f; private var lastRumbleBounce = 0L; private var rodeThisRumble = false
    private var rumbleAt = 0L
    private fun lastRumbleAt() = rumbleAt
    /** The rumble shiver, in px (2D draws it; 3D moves the model by it). */
    var shakeX = 0f; private set
    var shakeY = 0f; private set

    /** Bass from the PC: they bob along, and hop on big hits. */
    fun bass(level: Float) {
        if (away) return                                          // off screen: can't see or hear it
        val now = SystemClock.uptimeMillis()
        if (level > 0.6f && bassLevel <= 0.6f && now - lastBassHop > 350 && onGround && mood != Mood.SLEEP && !grabbed) {
            lastBassHop = now; jump(dp(160f) * level)
            if (headIdx >= 0) angVel[headIdx] += 5f * level
        }
        bassLevel = level
    }

    fun connectedChanged(connected: Boolean) {
        if (away) return                                          // off screen: can't see or hear it
        activity()
        if (connected) { brain.on(BuddyEvent.CONNECTED); setMood(Mood.CHEER, 1500); hop(dp(420f)); kickAll(8f); say(BuddySound.CHEER, force = true) }
        else { setMood(Mood.SAD, 2500); say(BuddySound.SAD, force = true) }
    }

    /** The phone was shaken. */
    fun shaken() {
        if (away) return                                          // off screen: can't see or hear it
        if (mood == Mood.DIZZY || grabbed) return
        activity(); brain.on(BuddyEvent.SHAKE); setMood(Mood.DIZZY, 2600); spinVel += 18f * (if (Math.random() < 0.5) 1 else -1); kickAll(14f)
        say(BuddySound.DIZZY, force = true)
    }

    /**
     * Someone is mashing a button on the [side] of the screen (-1 left, 1 right): they get fed up,
     * charge at that side and head-butt it.
     */
    fun mashed(side: Int) {
        if (away) return                                          // off screen: can't see or hear it
        if (mood == Mood.CHARGE || grabbed) return
        activity(); brain.on(BuddyEvent.MASH)
        charge(if (side < 0) -1f else 1f)
    }

    private fun charge(side: Float) {
        chargeSide = side
        facing = chargeSide
        setMood(Mood.CHARGE, 1800)
        say(BuddySound.CHARGE, force = true)
        if (headIdx >= 0) angVel[headIdx] += 6f
    }

    /** Settings preview: show off a little. */
    fun showOff() { activity(); setMood(Mood.HAPPY, 900); hop(dp(380f)); kickAll(8f); say(BuddySound.HAPPY, force = true) }

    private fun sulk() {
        setMood(Mood.SULK, 3500)
        facing = if (lastTouchX < px) 1f else -1f                 // turn their back on you
        goalX = Float.NaN
        say(BuddySound.HMPH, force = true)
    }

    /** Knocked flying by the other pet's head-butt. */
    fun knocked(dirX: Float) {
        activity(); brain.on(BuddyEvent.BULLIED); brain.on(BuddyEvent.BONK)
        vx = dirX * dp(1400f); hop(dp(500f)); spinVel += 12f * dirX; kickAll(18f); squash = 0.3f
        impact(px - dirX * radius * 0.6f, py - radius * 0.2f, "WHAM!", 1.2f)
        if (!render3d) yawVel += 700f * dirX
        flung = true
        setMood(Mood.DIZZY, 2000); shakeNext = true
        say(BuddySound.BONK, force = true)
        postDelayed({ say(BuddySound.DIZZY, force = true) }, 500)
    }

    /** A friendly nuzzle with the other pet. */
    fun nuzzled() { activity(); brain.on(BuddyEvent.PLAYED); setMood(Mood.ENJOY, 1500); say(BuddySound.PURR); goalX = Float.NaN }

    /** The other pet is grooming them: lovely. */
    private fun groomed(by: BuddyView) {
        if (mood == Mood.SLEEP) return
        activity(); brain.on(BuddyEvent.PLAYED); brain.on(BuddyEvent.HEAD_PET)
        facing = if (by.px > px) -1f else 1f                        // turns the itchy side to them
        setMood(Mood.ENJOY, 2400); goalX = Float.NaN; say(BuddySound.PURR, force = true)
    }

    /** Spat on. */
    private fun spatOn(dirX: Float) {
        activity(); brain.on(BuddyEvent.BULLIED)
        setMood(Mood.STARTLED, 800); vx += dirX * dp(350f); hop(dp(220f)); kickAll(8f)
        say(BuddySound.STARTLED, force = true); shout("EW!"); shakeNext = true; goalX = Float.NaN
    }

    /** Asked to play tag: game on (unless asleep, cross, or being held). Then they run for it. */
    private fun invitedToTag(by: BuddyView): Boolean {
        if (mood == Mood.SLEEP || grabbed || away || brain.grumpy || brain.energy < 0.2f) return false
        activity(); facing = if (by.px > px) 1f else -1f
        setMood(Mood.PLAYBOW, 700); say(BuddySound.HAPPY, force = true)
        tagWith = by; tagRounds = by.tagRounds
        goalAct = BuddyAct.FLEE; goalX = px; goalY = py; goalUntil = SystemClock.uptimeMillis() + 8000
        return true
    }

    /** "it" now: a quick crouch, then after them. */
    private fun becomeIt(other: BuddyView, now: Long) {
        tagWith = other
        setMood(Mood.PLAYBOW, 550)
        goalAct = BuddyAct.PLAY_TAG; goalX = other.px; goalY = other.py; goalUntil = now + 550 + 6000
    }

    private fun endTag() { tagWith = null; tagRounds = 0; if (goalAct == BuddyAct.PLAY_TAG || goalAct == BuddyAct.FLEE) goalX = Float.NaN }

    /** Caught them: "tag!" Now they're it, and this one runs. */
    private fun tagged(other: BuddyView, now: Long) {
        tagRounds++; other.tagRounds = tagRounds
        shout("tag!"); say(BuddySound.LAUGH, force = true)
        other.hop(dp(260f)); other.kickAll(8f); other.activity(); other.brain.on(BuddyEvent.PLAYED); brain.on(BuddyEvent.PLAYED)
        if (tagRounds >= 4 || other.mood == Mood.SLEEP || other.grabbed) {   // enough: both fall about laughing
            endTag(); other.endTag()
            setMood(Mood.LAUGH, 1500); other.setMood(Mood.LAUGH, 1500); other.say(BuddySound.LAUGH, force = true)
            return
        }
        other.becomeIt(this, now)
        goalAct = BuddyAct.FLEE; goalX = px; goalY = py; goalUntil = now + 7000
        vx += (if (other.px > px) -1f else 1f) * dp(500f); hop(dp(200f))
    }

    /** Where to run to, away from whoever's it: along the floor, as far as there's room. */
    private fun fleeFrom(o: BuddyView) {
        val away = if (o.px > px) -1f else 1f
        var gx = px + away * width * 0.5f
        if (gx < width * 0.08f || gx > width * 0.92f) gx = if (away < 0) width * 0.9f else width * 0.1f   // cornered: dodge round
        goalX = gx.coerceIn(width * 0.08f, width * 0.92f); goalY = py
    }

    /** Spit: a wind-up, then the glob flies at them. */
    private fun spitAt(f: BuddyView, now: Long) {
        facing = if (f.px > px) 1f else -1f
        setMood(Mood.SPIT, 1300); say(BuddySound.SPIT, force = true)
        postDelayed({
            if (mood != Mood.SPIT || !isAttachedToWindow) return@postDelayed
            val (mx, my) = onScreen(puppet.mouthX, puppet.mouthY)
            if (hypot(f.px - mx, f.py - my) < f.radius * 1.6f && f.shown) {     // point-blank: straight in the face
                f.spatOn(facing); shout("ptoo!", 700)
                postDelayed({ if (mood == Mood.IDLE || mood == Mood.SPIT) { setMood(Mood.LAUGH, 1300); say(BuddySound.LAUGH, force = true) } }, 250)
                return@postDelayed
            }
            val t = 0.45f                                                    // time of flight
            val dx = f.px - mx; val dy = f.py - my
            val g = world.gy * pxPerG                       // the same pull the glob will feel
            val gxp = world.gx * pxPerG
            globs.add(Glob(mx, my, dx / t - 0.5f * gxp * t, dy / t - 0.5f * g * t, f, SystemClock.uptimeMillis()))
            shout("ptoo!", 700)
            vx -= facing * dp(120f)
        }, 450)
    }

    private fun stepGlobs(now: Long, dt: Float) {
        if (globs.isEmpty()) return
        val k = pxPerG
        val it = globs.iterator()
        while (it.hasNext()) {
            val gl = it.next()
            gl.vx += world.gx * k * dt; gl.vy += world.gy * k * dt
            gl.x += gl.vx * dt; gl.y += gl.vy * dt
            val tgt = gl.target
            if (tgt != null && tgt.placed && !tgt.away && hypot(gl.x - tgt.px, gl.y - tgt.py) < tgt.radius * 0.9f) {
                tgt.spatOn(if (gl.vx > 0) 1f else -1f)
                for (k2 in 0 until 3) marks.add(Mark(gl.x + (Math.random().toFloat() - 0.5f) * dp(20f), gl.y + (Math.random().toFloat() - 0.5f) * dp(14f),
                    false, now + k2 * 40L, (Math.random() * 360).toFloat(), dp(8f + k2 * 4f) * sizeScale))
                it.remove()
                postDelayed({ if (mood == Mood.IDLE || mood == Mood.SPIT) { setMood(Mood.LAUGH, 1300); say(BuddySound.LAUGH, force = true) } }, 250)
                continue
            }
            if (gl.x < -dp(40f) || gl.x > width + dp(40f) || gl.y < -dp(40f) || gl.y > height + dp(40f) || now - gl.born > 2500) { it.remove(); continue }
            if (gl.y > height - world.floorInset - dp(4f) && gl.vy > 0) {          // splat on the floor (or the glass)
                marks.add(Mark(gl.x, gl.y, false, now, (Math.random() * 360).toFloat(), dp(14f) * sizeScale)); it.remove()
            }
        }
    }

    /** Screen px/s² per m/s² of the pull. */
    private val pxPerG get() = dp(230f)

    private val globPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private fun drawGlobs(c: Canvas) {
        for (gl in globs) {
            val sp = hypot(gl.vx, gl.vy).coerceAtLeast(1f)
            for (k in 1..4) {                                                     // a spray trail
                globPaint.color = Color.argb(70 - k * 12, 220, 240, 255)
                c.drawCircle(gl.x - gl.vx / sp * dp(7f) * k, gl.y - gl.vy / sp * dp(7f) * k, dp(5f - k * 0.7f) * sizeScale, globPaint)
            }
            globPaint.color = Color.argb(210, 225, 245, 255)
            c.drawCircle(gl.x, gl.y, dp(6f) * sizeScale, globPaint)
            globPaint.color = Color.argb(230, 255, 255, 255)
            c.drawCircle(gl.x - dp(1.8f), gl.y - dp(1.8f), dp(2f) * sizeScale, globPaint)
        }
    }

    /** A big sneeze: a jolt back and a spray in front. */
    private fun sneeze() {
        setMood(Mood.SNEEZE, 1200); say(BuddySound.SNEEZE, force = true)
        postDelayed({
            if (mood != Mood.SNEEZE || !isAttachedToWindow) return@postDelayed
            val now = SystemClock.uptimeMillis()
            shout("ACHOO!", 800); kickAll(12f); vx -= facing * dp(260f); squash = 0.2f
            val (mx, my) = onScreen(puppet.mouthX, puppet.mouthY)
            for (k in 0 until 5) marks.add(Mark(mx + facing * dp(16f + k * 9f), my + (Math.random().toFloat() - 0.5f) * dp(22f),
                false, now + k * 25L, (Math.random() * 360).toFloat(), dp(4f + Math.random().toFloat() * 6f) * sizeScale))
            // sneezed on: the other pet isn't impressed
            friend()?.let { f -> if (hypot(f.px - (mx + facing * dp(40f)), f.py - my) < f.radius * 1.6f && f.mood != Mood.SLEEP) f.postDelayed({ f.spatOn(facing) }, 120) }
        }, 520)
    }

    /** What they're feeling, in words (shown in the settings). */
    fun describe(): String {
        val b = brain
        val feeling = when {
            mood == Mood.SLEEP -> "Asleep"
            b.furious -> "Furious"
            b.grumpy -> "Grumpy"
            b.sleepy -> "Sleepy"
            b.boredom > 0.6f -> "Bored"
            b.excitement > 0.5f -> "Excited"
            b.affection > 0.7f -> "Adores you"
            else -> "Content"
        }
        return "$feeling · energy ${(b.energy * 100).toInt()}% · likes you ${(b.affection * 100).toInt()}%"
    }

    /** For tests and previews: do [a] now. */
    internal fun perform(a: BuddyAct) = act(a, SystemClock.uptimeMillis())

    private fun friend(): BuddyView? = world.pets.firstOrNull { it !== this && it.isAttachedToWindow && it.placed && !it.away }

    /** Act on the brain's decision. */
    private fun act(a: BuddyAct, now: Long) {
        goalAct = a; goalX = Float.NaN
        when (a) {
            BuddyAct.REST -> {}
            BuddyAct.WANDER -> { goalX = (0.1f + 0.8f * Math.random().toFloat()) * width; goalY = (0.1f + 0.8f * Math.random().toFloat()) * height; goalUntil = now + 6000 }
            BuddyAct.FOLLOW -> { goalX = lastTouchX; goalY = lastTouchY; goalUntil = now + 5000 }
            BuddyAct.INVESTIGATE -> { goalX = lastTouchX; goalY = lastTouchY; goalUntil = now + 5000 }
            BuddyAct.CHASE_BALL -> world.ball()?.let { goalX = it.x; goalY = it.y; goalUntil = now + 7000 }
            BuddyAct.EAT -> world.treats().minByOrNull { hypot(it.x - px, it.y - py) }?.let {
                goalX = it.x; goalY = it.y; goalUntil = now + 8000
                if (who == BUDDY_LARRY && Math.random() < 0.6) { shout(if (Math.random() < 0.5) "FOOD!!" else "MINE!", 800); dust(3, -facing, 1f, 1.1f) }   // Larry: flat out
            }
            BuddyAct.GET_POWER -> world.powerUps().firstOrNull()?.let { goalX = it.x; goalY = it.y; goalUntil = now + 9000; shout("!!", 600) }
            BuddyAct.PLAY_FRIEND -> friend()?.let { f ->
                // Stiffles, the jumper: sometimes straight up and onto Larry's back
                if (who == BUDDY_STIFFLES && onGround && f.onGround && !f.grabbed && Math.random() < 0.4 &&
                    hypot(f.px - px, f.py - py) < radius * 9f && pounce(f, now)) return
                goalX = f.px; goalY = f.py; goalUntil = now + 6000
            }
            BuddyAct.LICK -> { setMood(Mood.LICK, 1700); say(BuddySound.SLURP, force = true) }
            BuddyAct.LOOK -> setMood(Mood.LOOK, 2200)
            BuddyAct.NAP -> if (now - lastActivity > 8000) setMood(Mood.SLEEP, Long.MAX_VALUE / 4)
            BuddyAct.SULK -> sulk()
            BuddyAct.DANCE -> { setMood(Mood.DANCE, 4000); danceTune() }
            BuddyAct.SHOW_OFF -> if (onGround) {                                  // a backflip!
                setMood(Mood.CHEER, 1200); hop(dp(560f)); kickAll(10f)
                if (render3d) flipping = true else spinVel += 15f * facing         // 3D: head up and over (see flipDeg3d)
                say(BuddySound.CHEER)
            }
            BuddyAct.SCRATCH -> { setMood(Mood.SCRATCH, 1700); world.sound(PetSound.SCRITCH) }
            BuddyAct.ZOOMIES -> {
                setMood(Mood.ZOOMIES, 3800); zoomDir = if (px < width / 2f) 1f else -1f; say(BuddySound.LAUGH)
                windupUntil = now + 420                                   // legs a blur on the spot... then ZOOM
                postDelayed({ if (mood == Mood.ZOOMIES) { dust(5, -zoomDir, 1f, 1.3f); val (fx0, fy0) = feet()
                    fx(FxKind.WORD, fx0 - zoomDir * radius, fy0 - radius * 1.2f, -zoomDir * dp(60f), -dp(30f), 700L, dp(20f), -zoomDir * 8f, "ZOOM!", Color.rgb(120, 220, 255))
                    say(BuddySound.WHOOSH, force = true) } }, 420)
            }
            BuddyAct.ROLL -> if (onGround) {
                setMood(Mood.ROLL, 1300); hop(dp(150f))
                if (render3d) rollStart = now else spinVel = 7f * facing           // 3D: over onto the back and round
            }
            BuddyAct.FROLIC -> if (onGround) {
                setMood(Mood.FROLIC, 3200 + (Math.random() * 1600).toLong()); nextLeap = now
                if (Math.random() < 0.6) shout("wheee!") else say(BuddySound.YIPPEE, force = true)
            }
            BuddyAct.SNIFF -> { setMood(Mood.SNIFF, 2300); postDelayed({ if (mood == Mood.SNIFF) world.sound(PetSound.SNUFFLE) }, 500) }
            BuddyAct.STRETCH -> { setMood(Mood.STRETCH, 1900); say(BuddySound.GROAN, force = true) }
            BuddyAct.YAWN -> { setMood(Mood.YAWN, 1600); say(BuddySound.YAWN, force = true) }
            BuddyAct.SIT -> if (onGround) setMood(Mood.SIT, 3000 + (Math.random() * 3000).toLong())
            BuddyAct.SNEEZE -> sneeze()
            BuddyAct.REAR -> if (onGround) { setMood(Mood.REAR, 1500); say(if (who == BUDDY_LARRY) BuddySound.CHEER else BuddySound.CHARGE, force = true); kickAll(6f) }
            BuddyAct.GROOM -> { setMood(Mood.GROOM, 2400); say(BuddySound.SLURP, force = true) }
            BuddyAct.TAIL_CHASE -> if (onGround) { setMood(Mood.TAILCHASE, 2200 + (Math.random() * 1200).toLong()); say(BuddySound.LAUGH) }
            BuddyAct.WAVE -> { facing = if (lastTouchX > px) 1f else -1f; setMood(Mood.WAVE, 1500); say(BuddySound.TAP, force = true); shout("hi!") }
            BuddyAct.SHAKE_OFF -> shakeOff()
            BuddyAct.SCOOT -> if (onGround) { setMood(Mood.SCOOT, 2500 + (Math.random() * 1800).toLong()); say(BuddySound.PURR) }
            BuddyAct.PLAY_TAG -> friend()?.let { f ->
                facing = if (f.px > px) 1f else -1f
                setMood(Mood.PLAYBOW, 900); say(BuddySound.HAPPY, force = true)
                tagRounds = 0
                if (f.invitedToTag(this)) { tagWith = f; goalX = f.px; goalY = f.py; goalUntil = now + 900 + 6500 }
                else postDelayed({ if (mood == Mood.IDLE) { setMood(Mood.SAD, 1200); say(BuddySound.SAD) } }, 950)   // no takers
            }
            BuddyAct.SPIT_AT -> friend()?.let { f -> spitAt(f, now) }
            BuddyAct.GROOM_FRIEND, BuddyAct.NAP_TOGETHER -> friend()?.let { goalX = it.px; goalY = it.py; goalUntil = now + 7000 }
            BuddyAct.SNIFF_FRIEND -> friend()?.let { val (bx, by) = it.buttOnScreen(); goalX = bx; goalY = by; goalUntil = now + 7000 }
            BuddyAct.FLEE -> {}
            BuddyAct.SNIFF_POOP -> world.poops().minByOrNull { hypot(it.x - px, it.y - py) }?.let { goSniff(it, now) }
        }
    }

    private fun shakeOff() {
        setMood(Mood.SHAKEOFF, 1000); say(BuddySound.SHAKE, force = true); kickAll(14f)
        // a few drops fly off
        val now = SystemClock.uptimeMillis()
        if (marks.size < 40) for (k in 0 until 4) marks.add(Mark(px + (Math.random().toFloat() - 0.5f) * radius * 2.6f, py + (Math.random().toFloat() - 0.7f) * radius,
            false, now + k * 60L, (Math.random() * 360).toFloat(), dp(4f) * sizeScale))
    }

    /** Walk towards the goal: Stiffles hops along, Larry scoots. Lying flat, they just drift over. */
    private fun walk(now: Long, dt: Float) {
        // moving targets
        when (goalAct) {
            BuddyAct.CHASE_BALL -> world.ball()?.let { goalX = it.x; goalY = it.y } ?: run { goalX = Float.NaN }
            BuddyAct.EAT -> if (!goalX.isNaN()) {
                val t = world.treats().minByOrNull { hypot(it.x - px, it.y - py) }
                if (t == null) goalX = Float.NaN else { goalX = t.x; goalY = t.y }
            }
            BuddyAct.GET_POWER -> if (!goalX.isNaN()) world.powerUps().firstOrNull()?.let { goalX = it.x; goalY = it.y } ?: run { goalX = Float.NaN }
            BuddyAct.PLAY_FRIEND, BuddyAct.GROOM_FRIEND, BuddyAct.NAP_TOGETHER ->
                if (!goalX.isNaN()) friend()?.let { goalX = it.px; goalY = it.py } ?: run { goalX = Float.NaN }
            BuddyAct.SNIFF_FRIEND -> if (!goalX.isNaN()) friend()?.let { val (bx, by) = it.buttOnScreen(); goalX = bx; goalY = by } ?: run { goalX = Float.NaN }
            BuddyAct.PLAY_TAG -> if (!goalX.isNaN()) tagWith?.takeIf { it.shown }?.let { goalX = it.px; goalY = it.py } ?: run { endTag() }
            BuddyAct.FLEE -> if (!goalX.isNaN()) tagWith?.takeIf { it.shown && it.tagWith === this }?.let { fleeFrom(it) } ?: run { endTag() }
            BuddyAct.SNIFF_POOP -> if (!goalX.isNaN()) sniffing?.takeIf { it.alive }?.let { goalX = it.x; goalY = it.y } ?: run { goalX = Float.NaN }
            else -> {}
        }
        if (goalX.isNaN()) { travel = null; return }
        if (mood == Mood.PLAYBOW && (goalAct == BuddyAct.PLAY_TAG || goalAct == BuddyAct.FLEE) && now < goalUntil) return   // "ready..."
        if (now > goalUntil || (mood != Mood.IDLE && mood != Mood.LOOK) || held) {
            if (goalAct == BuddyAct.PLAY_TAG || goalAct == BuddyAct.FLEE) { tagWith?.endTag(); endTag() }
            goalX = Float.NaN; return
        }
        val g = hypot(dgx, dgy)
        val dx = goalX - px; val dy = goalY - py
        val fast = (when (goalAct) {
            BuddyAct.CHASE_BALL, BuddyAct.EAT, BuddyAct.GET_POWER -> 1.5f
            BuddyAct.PLAY_TAG, BuddyAct.FLEE -> 1.7f
            BuddyAct.GROOM_FRIEND, BuddyAct.NAP_TOGETHER, BuddyAct.SNIFF_FRIEND, BuddyAct.SNIFF_POOP -> 0.8f
            else -> 1f
        }) * brain.personality.speed
        val near = when (goalAct) {
            BuddyAct.PLAY_FRIEND, BuddyAct.GROOM_FRIEND -> radius * 1.8f
            BuddyAct.PLAY_TAG -> (radius + (tagWith?.radius ?: radius)) * 1.05f      // touching counts
            BuddyAct.NAP_TOGETHER -> radius * 1.5f
            BuddyAct.SNIFF_FRIEND -> radius * 0.5f
            BuddyAct.SNIFF_POOP -> radius * 0.9f                                   // nose over it, not standing in it
            else -> dp(26f)
        }
        if (g < 3f) {                                                     // floating: swim straight there
            val d = hypot(dx, dy)
            if (d < near) { arrived(now); return }
            vx += dx / d * dp(400f) * fast * dt; vy += dy / d * dp(400f) * fast * dt
            if (abs(dx) > dp(10f)) facing = if (dx > 0) 1f else -1f
            return
        }
        val tx = dgy / g; val ty = -dgx / g                                // along the floor
        val along = dx * tx + dy * ty
        if (abs(along) < near) { travel = null; arrived(now); return }
        val dir = if (along > 0) 1f else -1f
        if (abs(tx) > 0.3f) facing = if (dir * tx > 0) 1f else -1f
        if (travel == null) travel = chooseTravel(abs(along), now)
        if (!onGround) { if (travel == Travel.BOUND) driving = true; return }
        driving = true
        if (travel == Travel.SCOOT) {                                     // Larry: there on his bum, in no hurry
            val pace = scootHps * heightPx * 1.3f
            val va = vx * tx + vy * ty
            val dv = (dir * pace - va) * min(1f, 6f * dt)
            vx += tx * dv; vy += ty * dv
            return
        }
        if (travel == Travel.BOUND) {                                     // Stiffles: boing, boing, there
            if (now >= nextStep) {
                nextStep = now + (330 / fast).toLong()
                val reach = min(abs(along), radius * 3.2f)                 // don't sail past it
                vx = tx * dir * max(walkSpeed, reach * 1.6f) * fast; vy = ty * dir * max(walkSpeed, reach * 1.6f) * fast
                jump(dp(if (render3d) 430f else 380f)); kickAll(4f); squash = 0.2f; dust(2, -dir, 0.6f, 0.8f)
            }
            return
        }
        if (brain.personality.hops && !render3d) {                        // cardboard Stiffles hops along
            if (now > nextStep) {
                nextStep = now + (420 / fast).toLong()
                vx += tx * dir * dp(240f) * fast; vy += ty * dir * dp(240f) * fast; hop(dp(200f)); kickAll(3f)
            }
        } else {
            // walk (or run, after a toy or in a game) at the gait's own pace, picking up speed quickly
            val pace = when (goalAct) {
                BuddyAct.EAT -> if (who == BUDDY_LARRY) runSpeed * 1.4f else runSpeed      // Larry sprints for food
                BuddyAct.CHASE_BALL, BuddyAct.PLAY_TAG, BuddyAct.FLEE, BuddyAct.GET_POWER -> runSpeed
                BuddyAct.GROOM_FRIEND, BuddyAct.NAP_TOGETHER, BuddyAct.SNIFF_FRIEND, BuddyAct.SNIFF_POOP -> walkSpeed * 0.8f
                else -> walkSpeed
            }
            val va = vx * tx + vy * ty
            val dv = (dir * pace - va) * min(1f, 8f * dt)
            vx += tx * dv; vy += ty * dv
            if (goalAct == BuddyAct.EAT && who == BUDDY_LARRY && now - lastDust > 80) { lastDust = now; dust(1, -dir, 0.5f, 0.9f) }   // dust flying
        }
    }

    /** How they get there this time. Not every trip: Larry scoots about a third of his unhurried trips,
     *  Stiffles bounds to roughly a third of his; short hops and games of tag stay a walk or a run. */
    private enum class Travel { WALK, SCOOT, BOUND }
    private var travel: Travel? = null
    private fun chooseTravel(distance: Float, now: Long): Travel {
        val far = distance > radius * 2f                               // a couple of body lengths or more
        val hurry = goalAct == BuddyAct.PLAY_TAG || goalAct == BuddyAct.FLEE || goalAct == BuddyAct.CHASE_BALL ||
            (goalAct == BuddyAct.EAT && who == BUDDY_LARRY)                 // no bum-scooting to dinner
        val r = Math.random()
        return when {
            !far || power != null -> Travel.WALK
            who == BUDDY_LARRY && !hurry && r < 0.35 -> { goalUntil = max(goalUntil, now + 9000); Travel.SCOOT }
            who != BUDDY_LARRY && goalAct != BuddyAct.PLAY_TAG && goalAct != BuddyAct.FLEE && r < 0.33 -> Travel.BOUND
            else -> Travel.WALK
        }
    }
    internal val travelling get() = travel?.name ?: ""
    /** Tests: how a trip of [distance] px would go (WALK, SCOOT or BOUND), drawn the way a real trip draws it. */
    internal fun travelChoiceForTest(distance: Float, hurry: Boolean = false, food: Boolean = false): String {
        goalAct = if (food) BuddyAct.EAT else if (hurry) BuddyAct.CHASE_BALL else BuddyAct.WANDER
        return chooseTravel(distance, SystemClock.uptimeMillis()).name
    }

    private fun arrived(now: Long) {
        val what = goalAct
        goalX = Float.NaN
        when (what) {
            BuddyAct.INVESTIGATE -> if (brain.affection > 0.35f && Math.random() < 0.5) act(BuddyAct.LICK, now) else setMood(Mood.LOOK, 1500)
            BuddyAct.FOLLOW -> if (Math.random() < 0.3) { setMood(Mood.HAPPY, 700); say(BuddySound.TAP) }
            BuddyAct.PLAY_FRIEND -> {
                val f = friend() ?: return
                if (brain.grumpy || Math.random() < 0.25) {                  // a cheeky head-butt
                    charge(if (f.px > px) 1f else -1f)
                } else { nuzzled(); f.nuzzled() }
            }
            BuddyAct.GROOM_FRIEND -> friend()?.let { f ->
                facing = if (f.px > px) 1f else -1f
                setMood(Mood.PREEN, 2400); say(BuddySound.SLURP, force = true); f.groomed(this)
            }
            BuddyAct.SNIFF_FRIEND -> friend()?.let { f ->
                facing = if (f.px > px) 1f else -1f
                setMood(Mood.SNIFF, 1500)
                postDelayed({
                    if (!f.shown || f.mood == Mood.SLEEP || f.grabbed) return@postDelayed
                    if (Math.random() < 0.4 && SystemClock.uptimeMillis() - f.lastFart > 2500) { f.lastFart = SystemClock.uptimeMillis(); f.fart(f.lastFart) }   // answered
                    else { f.facing = if (px > f.px) 1f else -1f; f.shout("hey!"); f.say(BuddySound.HMPH, force = true); f.brain.on(BuddyEvent.BUTT_POKE) }
                }, 900)
            }
            BuddyAct.NAP_TOGETHER -> friend()?.let { f ->
                if (f.mood == Mood.SLEEP) { facing = if (f.px > px) 1f else -1f; setMood(Mood.SLEEP, Long.MAX_VALUE / 4); say(BuddySound.YAWN, force = true) }
            }
            BuddyAct.PLAY_TAG -> tagWith?.let { tagged(it, now) }
            BuddyAct.GET_POWER -> world.powerUps().firstOrNull()?.let { t ->      // right under it: jump and grab it
                if (onGround) { jump(dp(560f) * (if (power == null) 1f else 0.6f)); vx += (t.x - px) * 3f; squash = 0.2f; dust(2, 0f) }
            }
            BuddyAct.FLEE -> { setMood(Mood.HAPPY, 500); say(BuddySound.TAP); goalAct = BuddyAct.FLEE }   // a cheeky taunt, then off again
            BuddyAct.SNIFF_POOP -> sniffing?.takeIf { it.alive }?.let { sniffedPoop(it) }
            else -> {}
        }
    }

    private fun setMood(m: Mood, ms: Long) {
        val now = SystemClock.uptimeMillis()
        mood = m; moodStart = now; moodUntil = now + ms
    }

    private fun say(s: BuddySound, force: Boolean = false) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastSound < 450) return
        lastSound = now
        voice?.play(who, s)
        talkStart = now
        talkUntil = now + when (s) {                     // roughly how long each noise lasts: the mouth moves meanwhile
            BuddySound.SNORE -> 1400L; BuddySound.LAUGH, BuddySound.SLURP -> 900L; BuddySound.MUNCH -> 800L
            BuddySound.TAP, BuddySound.HMPH -> 300L; else -> 600L
        }
    }
    private var talkStart = 0L
    private var talkUntil = 0L

    /** How open the mouth should be right now (0..1), while making a noise. For the 3D jaw. */
    val mouthOpen: Float get() {
        val now = SystemClock.uptimeMillis()
        if (now >= talkUntil) return 0f
        val t = (now - talkStart) / 1000f
        val fade = min(1f, (talkUntil - now) / 120f)
        return (0.12f + 0.88f * abs(sin(t * 15f))) * fade                  // snapping open and shut, syllable by syllable
    }

    /** Jump away from "down". */
    private fun hop(speed: Float) {
        val g = hypot(dgx, dgy)
        val ux = if (g > 2f) dgx / g else 0f; val uy = if (g > 2f) dgy / g else 1f
        vx -= ux * speed + (Math.random().toFloat() - 0.5f) * speed * 0.4f
        vy -= uy * speed
        spinVel += (Math.random().toFloat() - 0.5f) * 4f
    }

    private fun kickAll(amount: Float) {
        for (i in 0 until n) if (puppet.pieces[i].name != "body") angVel[i] += (Math.random().toFloat() - 0.5f) * 2 * amount
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        world.attach()
        if (this !in world.pets) world.pets.add(this)
        lastFrame = 0L
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        world.pets.remove(this)
        world.detach()
        removeCallbacks(startGrab)
        super.onDetachedFromWindow()
    }

    // ------------------------------------------------------------------ simulation

    private fun wrap(a: Float): Float {
        var r = a
        while (r > PI) r -= (2 * PI).toFloat()
        while (r < -PI) r += (2 * PI).toFloat()
        return r
    }

    private fun step(dt: Float) {
        val now = SystemClock.uptimeMillis()
        if (away) {                                                   // off screen: just the head peeks in
            if (!canDrift) comeBack()                                 // floaty turned off: straight back
            return
        }
        if (mood != Mood.IDLE && mood != Mood.SLEEP && mood != Mood.HELD && now > moodUntil) {
            val ended = mood
            mood = Mood.IDLE
            when {
                ended == Mood.YAWN && brain.sleepy -> setMood(Mood.SLEEP, Long.MAX_VALUE / 4)
                shakeNext && onGround && !grabbed && (ended == Mood.DIZZY || ended == Mood.STARTLED) -> { shakeNext = false; shakeOff() }
                ended == Mood.SNIFF && Math.random() < 0.2 -> sneeze()                  // dust up the nose
                ended == Mood.TAILCHASE && Math.random() < 0.45 -> { setMood(Mood.DIZZY, 1300); say(BuddySound.DIZZY) }
                ended == Mood.POOP -> {                                       // relief; and now and then, a look at the work
                    val mine = world.poops().minByOrNull { hypot(it.x - px, it.y - py) }
                    if (mine != null && Math.random() < admireChance) { facing = if (mine.x > px) 1f else -1f; goSniff(mine, now) }
                    else {                                                    // and a few steps away from it
                        setMood(Mood.HAPPY, 600); say(BuddySound.HAPPY)
                        postDelayed({ if (mood == Mood.IDLE && goalX.isNaN() && width > 0) {
                            goalAct = BuddyAct.WANDER; goalX = (px + facing * radius * 3f).coerceIn(radius, width - radius); goalY = py
                            goalUntil = SystemClock.uptimeMillis() + 3000 } }, 650)
                    }
                }
                ended == Mood.POUNCE -> { pounceOn = null; if (onGround) { setMood(Mood.LAUGH, 900); say(BuddySound.LAUGH) } }   // missed him
            }
        }
        // The brain: needs drift with time, and every couple of seconds it decides what to do next.
        brain.tick(dt, asleep = mood == Mood.SLEEP, busy = now - lastActivity < 3000, bass = bassLevel)
        if (mood == Mood.SLEEP && brain.energy >= 1f && now - moodStart > 30_000) {            // slept enough: up again
            setMood(Mood.STRETCH, 1500); say(BuddySound.YAWN, force = true)
        }
        if (mood == Mood.IDLE && now - lastActivity > 120_000) setMood(Mood.SLEEP, Long.MAX_VALUE / 4)
        // A treat dropped or the ball thrown: they notice straight away.
        val treatNow = world.treats().isNotEmpty(); val ballNow = world.ball() != null
        val powerNow = world.powerUps().isNotEmpty() && power == null
        if (thinking && mood == Mood.IDLE && goalX.isNaN() && !held && power != PowerUp.BOXING && (now > nextThink || (treatNow && goalAct != BuddyAct.EAT && now - lastFrameThink > 600)
                || (powerNow && goalAct != BuddyAct.GET_POWER && now - lastFrameThink > 400))) {
            lastFrameThink = now
            nextThink = now + 1600 + (Math.random() * 2200).toLong()
            // In Pet World a finger on the glass is the most interesting thing there is: they come and see.
            if (world.playground && fingers.isNotEmpty() && fingers.values.none { it.onBuddy } && Math.random() < 0.45)
                act(if (Math.random() < 0.6) BuddyAct.FOLLOW else BuddyAct.INVESTIGATE, now)
            else act(brain.choose(BuddyContext(fingerNear = fingers.isNotEmpty() || now - lastTouchAt < 2500,
                tapRecent = now - lastTouchAt < 6000, bass = bassLevel, ball = ballNow, treat = treatNow,
                friend = friend() != null, friendAsleep = friend()?.mood == Mood.SLEEP, powerUp = powerNow)), now)
        }
        if (mood == Mood.LICK) {                                     // leave slobber where the tongue touches
            val t = (now - moodStart) / 1700f
            if (t in 0.25f..0.85f && marks.size < 40 && Math.random() < 0.35) {
                val (mx, my) = onScreen(puppet.mouthX, puppet.mouthY)
                val a = (Math.random() * 360).toFloat()
                marks.add(Mark(mx + (Math.random().toFloat() - 0.5f) * dp(30f), my + dp(14f) * sizeScale + (Math.random().toFloat()) * dp(16f),
                    false, now, a, dp(10f + (Math.random() * 18).toFloat()) * sizeScale))
            }
        }
        if (mood == Mood.LOOK) { val t = now - moodStart; facing = if ((t / 550) % 2 == 0L) 1f else -1f }
        if (poopDue in 1..now && mood == Mood.IDLE && onGround && !grabbed && goalX.isNaN() && power == null && world.poops().size < 3) poop(now)
        marks.removeAll { now - it.born > (if (it.crack) 6000 else if (it.cloud) 2200 else 4500) }
        if (mood == Mood.SLEEP && now > nextSnore) { nextSnore = now + 4200; if (now - moodStart > 1000) say(BuddySound.SNORE, force = true) }

        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val hw = puppet.w * unit * 0.4f; val hh = puppet.h * unit * 0.4f
        if (canDrift && !drifting && !grabbed && mood != Mood.SLEEP) {
            if (nextDrift == 0L) nextDrift = now + 20_000 + (Math.random() * 25_000).toLong()
            if (now > nextDrift) { drifting = true; vx += (if (Math.random() < 0.5) -1 else 1) * dp(120f); say(BuddySound.STARTLED) }
        }
        if (!canDrift) { drifting = false; nextDrift = 0L }
        if (!placed) {                                                // arrive: each pet drops in from its own side
            placed = true; px = w * (if (who == BUDDY_LARRY) 0.3f else 0.7f); py = h * 0.25f
        }

        // Gravity: ~1 g pulls 1 screen height in about half a second.
        val k = pxPerG
        prevVx = vx; prevVy = vy
        val isCharging = mood == Mood.CHARGE && now - moodStart in 350..1100
        if (grabbed) {                                                // follows the finger, dangling
            val tx = grabX + grabOffX; val ty = grabY + grabOffY
            val nx = px + (tx - px) * min(1f, 22f * dt); val ny = py + (ty - py) * min(1f, 22f * dt)
            vx = (nx - px) / dt; vy = (ny - py) / dt
            spinVel += (-vx / dp(900f) - spin * 6f - spinVel * 3f) * dt * 10f
        } else {
            driving = false
            if (mood == Mood.CHARGE && now - moodStart < 350 && onGround && now - lastDust > 90) { lastDust = now; dust(1, -chargeSide, 0.3f) }   // pawing the ground
            if (isCharging) { vx += (chargeSide * runSpeed * 1.4f - vx) * min(1f, 10f * dt); facing = chargeSide; driving = true }
            if (mood == Mood.ZOOMIES) {                                // tear back and forth
                if (px < w * 0.15f) zoomDir = 1f else if (px > w * 0.85f) zoomDir = -1f
                facing = zoomDir
                if (onGround && windingUp) { vx *= exp(-20f * dt); driving = true; if (now - lastDust > 60) { lastDust = now; dust(1, -zoomDir, 0.4f) } }
                else if (onGround) { vx += (zoomDir * runSpeed * 1.3f - vx) * min(1f, 6f * dt); driving = true }
                if (onGround && brain.personality.hops && !render3d && now > nextStep) { nextStep = now + 300; hop(dp(220f)) }
            }
            if (mood == Mood.FROLIC && onGround && now >= nextLeap && !grabbed) {       // boing... boing... boing
                if (px < w * 0.12f) facing = 1f else if (px > w * 0.88f) facing = -1f
                else if (who != BUDDY_LARRY && Math.random() < 0.35) facing = -facing          // Stiffles zigzags
                val goat = who != BUDDY_LARRY                                             // goat: high jumper; llama: low and fast
                vx = facing * runSpeed * (if (goat) 0.4f else 1.0f)
                jump(dp(if (goat) 760f else 380f)); spinVel = 0f; driving = true
                squash = 0.25f; dust(2, -facing, 0.6f, 0.8f)
                if (Math.random() < 0.3) { val (fx0, fy0) = feet(); fx(FxKind.WORD, fx0, fy0 - radius, 0f, -dp(40f), 600L, dp(15f), (rnd() - 0.5f) * 20f, "boing!", Color.rgb(255, 230, 120)); say(BuddySound.BOING) }
                nextLeap = now + if (goat) 260 else 40
            }
            if (mood == Mood.FROLIC && !onGround) driving = true
            if (mood == Mood.SCOOT && onGround) {                     // Larry, sat down, hauling himself along on his bum
                if (px < w * 0.12f) facing = 1f else if (px > w * 0.88f) facing = -1f
                val pace = scootHps * heightPx * 1.3f
                vx += (facing * pace - vx) * min(1f, 6f * dt)
                driving = abs(vx) < pace * 1.5f                          // still faster than that: skidding into the scoot
            }
            if (mood == Mood.SNIFF && onGround) { vx += (facing * walkSpeed * 0.3f - vx) * min(1f, 12f * dt); driving = true }
            if (flying) stepFly(now, dt)
            else { vx += gx * k * dt * gravMul * (if (isCharging) 0.2f else 1f); vy += gy * k * dt * gravMul }
            if (stickX != 0f || stickY != 0f) {
                vx += stickX * dp(900f) * dt; vy += stickY * dp(500f) * dt
                if (abs(stickX) > 0.2f) driving = true
                if (!isCharging) facing = if (stickX > 0.3f) 1f else if (stickX < -0.3f) -1f else facing
            }
            walk(now, dt)
            val drag = exp((if (fingers.values.any { it.onBuddy }) -9f else if (world.floaty) -0.3f else -0.8f) * dt)
            if (!flying && pounceOn == null) { vx *= drag; vy *= drag }          // an aimed leap or a flight keeps its speed
            if (world.floaty && !onGround) {                         // bob about, gently
                vy += sin(now / 700f + who) * dp(30f) * dt; spinVel += sin(now / 1300f + who * 2) * 0.4f * dt
            }
        }
        px += vx * dt; py += vy * dt
        pounceOn?.let { f ->                                                 // coming down on Larry's back?
            val g = hypot(dgx, dgy).coerceAtLeast(0.1f); val ux = dgx / g; val uy = dgy / g
            val falling = vx * ux + vy * uy > 0f
            val bx = f.px - ux * f.radius * 0.6f; val by = f.py - uy * f.radius * 0.6f
            if (grabbed || f.grabbed || !f.shown) pounceOn = null
            else if (falling && hypot(px - bx, py - by) < (radius + f.radius) * 0.62f) landedOn(f, ux, uy)
        }
        if (now < squishUntil) squash = max(squash, 0.6f * (squishUntil - now) / 550f + 0.15f)
        if (mood != Mood.FLY) flyTilt3d *= exp(-6f * dt)

        // Edges: bounce, bonk if it was hard, slide with friction.
        onGround = false
        var impact = 0f
        fun wall(depth: Float, nx: Float, ny: Float) {
            if (depth >= 0) return
            px -= depth * nx; py -= depth * ny
            val vn = vx * nx + vy * ny
            if (vn < 0) {
                impact = max(impact, -vn)
                vx -= 1.4f * vn * nx; vy -= 1.4f * vn * ny          // 0.4 bounce
                val tx = -ny; val ty = nx
                val vt = vx * tx + vy * ty
                spinVel += vt / (hh * 6f)
                val gn = dgx * -nx + dgy * -ny
                if (gn > 3f) onGround = true
                // hooves grip: they stop where they stop, unless they're pushing themselves along
                // (on a steep slope, a tipped phone, they still slide down it)
                val level = (gn / hypot(dgx, dgy).coerceAtLeast(0.01f) - 0.8f) / 0.2f
                val grip = if (driving) 0f else 3f + 11f * level.coerceIn(0f, 1f)
                val f = exp(-grip * dt); vx = vx * (1 - abs(tx)) + vx * abs(tx) * f; vy = vy * (1 - abs(ty)) + vy * abs(ty) * f
            } else if (dgx * -nx + dgy * -ny > 3f) onGround = true
        }
        val floor = h - world.floorInset
        if (drifting) {                                              // no walls: off they go
            if (px < -hw * 2 || px > w + hw * 2 || py < -hh * 2 || py > h + hh * 2) startAway(now, w, h)
        } else if (!grabbed) { wall(px - hw, 1f, 0f); wall(w - hw - px, -1f, 0f); wall(py - hh, 0f, 1f); wall(floor - hh - py, 0f, -1f) }
        else { px = px.coerceIn(hw * 0.5f, w - hw * 0.5f); py = py.coerceIn(hh * 0.5f, floor - hh * 0.5f) }
        if (mood == Mood.CHARGE && impact > dp(150f) && now - moodStart > 300) {   // the head-butt lands on the wall
            lastBonk = now; squash = 0.35f; kickAll(20f)
            val (_, my) = onScreen(puppet.mouthX, puppet.mouthY)
            marks.add(Mark(if (chargeSide > 0) w - dp(3f) else dp(3f), my, true, now, (Math.random() * 360).toFloat(), dp(46f) * sizeScale))
            impact(if (chargeSide > 0) w - dp(20f) else dp(20f), my, bonkWord(), 1.3f)
            say(BuddySound.BONK, force = true)
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            vx = -chargeSide * dp(500f); hop(dp(250f))
            setMood(Mood.DIZZY, 2200); spinVel += 10f * -chargeSide
            postDelayed({ say(BuddySound.DIZZY, force = true) }, 450)
        } else if (impact > dp(650f) && now - lastBonk > 700) {
            lastBonk = now; squash = min(0.45f, impact / dp(3000f)); kickAll(impact / dp(120f))
            dust((impact / dp(400f)).toInt().coerceIn(2, 7), 0f, 1.6f, 1.2f)                       // a ring of dust
            if (impact > dp(1300f)) { val (fx0, fy0) = feet(); impact(fx0, fy0 - radius * 0.3f, bonkWord(), 0.8f) }
            say(BuddySound.BONK); brain.on(BuddyEvent.BONK)
            if (impact > dp(1300f) && mood != Mood.DIZZY) { setMood(Mood.DIZZY, 1600); activity() }
        }
        // (the frame they touch down: airSince still holds when they took off, prevAir how long they flew)
        if (onGround && airSince != 0L && prevAir > 0.18f && impact <= dp(650f)) { squash = max(squash, 0.18f); dust(2, 0f, 1.2f, 0.8f) }  // a little landing
        if (onGround && airSince != 0L && prevAir > 0.18f) {                                              // ...with a thump (and a jingle)
            world.sound(PetSound.THUMP, (0.4f + prevAir).coerceAtMost(1f) * sizeScale.coerceIn(0.6f, 1.4f))
            if (who == BUDDY_STIFFLES) world.sound(PetSound.JINGLE, 0.8f)
        }
        if (onGround && airSince != 0L && prevAir > 0.25f) landCrouchUntil = now + 150                     // ...soaked up with bent legs
        if (pendingJump > 0f && now >= jumpAt) { val sp = pendingJump; pendingJump = 0f; if (onGround && !grabbed) hop(sp) }
        if (grabbed) pendingJump = 0f
        // Sliding down a tilted phone without walking: they brace and drag their hooves (dust flying), "whoa!"
        run {
            val g = hypot(dgx, dgy)
            val slope = if (g > 3f) min(abs(dgx), abs(dgy)) / g else 0f
            val was = bracing
            bracing = onGround && !driving && !grabbed && mood != Mood.SLEEP && slope > 0.14f && hypot(vx, vy) > walkSpeed * 0.35f
            if (bracing) {
                if (!was && now - lastWhoa > 4000) { lastWhoa = now; shout("whoa!", 700) }
                if (now - lastDust > 55) { lastDust = now; dust(1, sign(vx), 0.5f, 0.9f) }       // hooves throwing dirt
            }
        }
        squash *= exp(-9f * dt)
        footsteps(dt)
        stepTricks(now, dt)
        stepFace(now, dt)
        stepLook(now, dt)

        prevAir = secondsInAir
        if (onGround) { airSince = 0L; flung = false } else if (airSince == 0L) {
            airSince = now
            val g = hypot(dgx, dgy); val ux = if (g > 2f) dgx / g else 0f; val uy = if (g > 2f) dgy / g else 1f
            takeoffUp = max(-(vx * ux + vy * uy), 0f)                                // how fast they left the ground
        }
        bumpPets(now)
        playWithToys(now, dt)
        stepGlobs(now, dt)
        stepFx(now, dt)
        if (now - lastRumbleAt() > 600) rumbleLevel *= exp(-6f * dt)               // no news from the game: settle
        val sh = if (rumbleLevel > 0.06f && mood != Mood.SLEEP) dp(3.5f) * rumbleLevel * sizeScale else 0f
        shakeX = (rnd() - 0.5f) * 2f * sh; shakeY = (rnd() - 0.5f) * sh
        stepPower(now, dt)

        // Face the way they're moving; stand with feet towards "down".
        if (mood != Mood.ZOOMIES && mood != Mood.CHARGE && mood != Mood.SULK && !grabbed) {
            if (vx > dp(60f)) facing = 1f else if (vx < -dp(60f)) facing = -1f
        }
        val g = hypot(dgx, dgy)
        val target = if (g > 3f) atan2(-dgx, dgy) else tilt
        tilt += wrap(target - tilt) * min(1f, 6f * dt)
        if (abs(wrap(target - tilt3dTarget)) > 0.05f) tilt3dTarget = target                 // ~3 degrees: ignore less
        tilt3d += wrap(tilt3dTarget - tilt3d) * min(1f, 3f * dt)
        // Tumbling springs back upright once they land (the short way round).
        spin = wrap(spin)
        if (mood == Mood.ROLL) spinVel = 7f * facing
        else if (!grabbed) spinVel += (-spin * (if (onGround) 40f else 6f) - spinVel * (if (onGround) 8f else 1.5f)) * dt
        spin += spinVel * dt
        if (mood == Mood.DIZZY) spin += 9f * dt * sin((now - moodStart) / 300f)
        turn(dt, now)

        // Pieces: springy joints pushed around by the body's acceleration (things lag and flop),
        // plus whatever the mood wants them to do.
        val ax = (vx - prevVx) / dt; val ay = (vy - prevVy) / dt
        accelX = ax; accelY = ay
        val bodyAng = tilt + spin
        val c = cos(-bodyAng); val s = sin(-bodyAng)
        val fxW = (gx * k - ax) / unit; val fyW = (gy * k - ay) / unit
        var fx = fxW * c - fyW * s; var fy = fxW * s + fyW * c
        fx *= facing
        if (!grabbed) fy -= hypot(gx, gy) * k / unit                    // held up, everything dangles
        val t = (now - moodStart) / 1000f
        for (i in 0 until n) {
            val p = puppet.pieces[i]
            if (p.name == "body") continue
            val rx = (p.left + p.w / 2f - p.px); val ry = (p.top + p.h / 2f - p.py)
            val ca = cos(ang[i]); val sa = sin(ang[i])
            val lx = rx * ca - ry * sa; val ly = rx * sa + ry * ca
            val r2 = max(400f, lx * lx + ly * ly)
            val torque = ((lx * fy - ly * fx) / r2).coerceIn(-400f, 400f) * (if (grabbed) 0.15f else 0.35f)
            var goal = goalFor(p.name, t)
            if (p.name == "head") goal += (lookY * 0.35f - lookX * facing * 0.15f).coerceIn(-0.4f, 0.4f)
            if (trigger > 0.6f) goal += when (p.name) {                 // brace and shiver
                "legs_front" -> -0.35f * trigger; "legs_back" -> 0.3f * trigger; "tail" -> -0.5f * trigger
                else -> 0f
            } + (Math.random().toFloat() - 0.5f) * 0.08f * trigger
            angVel[i] += (torque - p.stiffness * (ang[i] - goal) - p.damping * angVel[i]) * dt
            ang[i] = (ang[i] + angVel[i] * dt).coerceIn(-1.1f, 1.1f)
        }
    }
    private var lastFrameThink = 0L
    private var shownFacing = 1f; private var pendingFacing = 1f; private var pendingFacingSince = 0L

    /** Turning round and tipping: springs towards the way they face, with twirls when thrown and a sway when held. */
    private fun turn(dt: Float, now: Long) {
        if (facing != pendingFacing) { pendingFacing = facing; pendingFacingSince = now }
        if (shownFacing != facing && (now - pendingFacingSince > 180 || grabbed)) shownFacing = facing    // no flip-flopping
        var target = if (shownFacing > 0) BASE_YAW else 180f - BASE_YAW
        if (grabbed) target += sin(now / 430f) * 40f                       // dangling: slowly twisting
        if (mood == Mood.LOOK) target += sin(now / 300f) * 25f
        var diff = (target - yaw) % 360f
        if (diff > 180f) diff -= 360f; if (diff < -180f) diff += 360f
        val chasingTail = mood == Mood.TAILCHASE
        if (chasingTail) yawVel = 560f * facing                             // round and round after that tail
        val twirling = chasingTail || (abs(yawVel) > 240f && !onGround)
        if (!twirling) yawVel += (diff * 70f - yawVel * 14f) * dt          // about a third of a second to turn round
        else if (!chasingTail) yawVel *= exp(-1.2f * dt)
        yaw = (yaw + yawVel * dt) % 360f
        val airborne = !onGround && !grabbed
        var pTarget = BASE_PITCH
        if (airborne) pTarget += (vy / dp(1500f) * (if (render3d) 8f else 25f)).coerceIn(-30f, 30f)   // 3D: the jump clip does it
        if (grabbed) pTarget += sin(now / 610f) * 15f
        if (mood == Mood.LICK) pTarget -= 12f                               // nose to the glass
        pitchVel += ((pTarget - pitch) * 60f - pitchVel * 12f) * dt
        pitch += pitchVel * dt
    }

    // ---------------------------------------------------------------- drifting off (floaty gravity, other layouts)
    // Every so often a floaty pet drifts off the screen. Then its head pops up at the edge, by the keys,
    // and asks for help like a certain paperclip. Tap the head and it floats back in.

    private var drifting = false              // walls are off for this pet: it may leave
    private var nextDrift = 0L
    var away = false; private set             // off the screen, peeking in
    private var awaySince = 0L
    private var peekX = 0f; private var peekY = 0f; private var peekSide = 0   // 0 bottom, 1 left, 2 right, 3 top
    private var peekLine = ""
    private val peekLines = if (who == BUDDY_LARRY) listOf(
        "It looks like you're trying to work. Would you like a llama instead?",
        "Larry has left the chat. Tap to rejoin.",
        "Psst. Tap me. It's cold out here.",
        "I was promised snacks. Tap to bring me back.",
        "Did you mean: Larry? Tap me.",
    ) else listOf(
        "It looks like you lost a goat. Would you like help?",
        "Hi! I'm Stiffles, your helpful goat. Tap me to come back!",
        "MEEEH! Little help here?",
        "I drifted. Tap my face. Please.",
        "It looks like you're typing a letter. Want me to eat it?",
    )
    private val canDrift get() = world.floaty && !world.playground

    private fun startAway(now: Long, w: Float, h: Float) {
        away = true; awaySince = now; drifting = false; goalX = Float.NaN
        // pop up by the keys at the bottom most of the time; otherwise from the side it left by
        peekSide = when {
            Math.random() < 0.65 -> 0
            px < 0 -> 1
            px > w -> 2
            py < 0 -> 3
            else -> 0
        }
        val m = dp(70f)
        when (peekSide) {
            0 -> { peekX = m + Math.random().toFloat() * (w - 2 * m); peekY = h }
            1 -> { peekX = 0f; peekY = m + Math.random().toFloat() * (h - 2 * m) }
            2 -> { peekX = w; peekY = m + Math.random().toFloat() * (h - 2 * m) }
            else -> { peekX = m + Math.random().toFloat() * (w - 2 * m); peekY = 0f }
        }
        peekLine = peekLines.random()
        vx = 0f; vy = 0f
    }

    // ---- for the 3D view (Pet3DView), which draws this pet as a 3D model instead of cardboard
    private companion object Anim {
        val LOCO = setOf("idle", "walk", "run")
        val JUMPY = setOf("hop", "happy", "idle", "walk", "run", "laugh", "startled", "dance")   // in the air: the jump pose
    }
    /** Drawn by Pet3DView: this view then only draws the shadow, marks and mood glyphs. */
    var render3d = false
    /** Which 3D animation fits what they're doing right now. */
    val anim3d: String get() {
        val now = SystemClock.uptimeMillis()
        val raw = rawAnim3d
        val airborne = !onGround && !grabbed && secondsInAir > 0.08f            // a one-frame bump isn't a jump
        val a = when {
            grabbed -> raw
            onGround && (pendingJump > 0f || now < landCrouchUntil) -> "crouch"   // winding up / soaking up a landing
            bracing && raw in LOCO + "scoot" -> "brace"                            // dragging down a tilt
            airborne && raw in JUMPY -> "air"
            !airborne && raw == "hop" -> lastLoco                                  // ground contact flickered: ignore
            else -> raw
        }
        if (a !in LOCO) { pendingLoco = a; return a }
        // idle / walk / run: only switch once the new one has held a moment (no flicker at the thresholds)
        if (a != pendingLoco) { pendingLoco = a; pendingLocoSince = now }
        // speeding up switches at once (the legs must keep up); settling to idle waits a moment (no flicker)
        val faster = (lastLoco == "idle" && a != "idle") || (lastLoco == "walk" && a == "run")
        if (a != lastLoco && (faster || now - pendingLocoSince > 110)) lastLoco = a
        return lastLoco
    }
    private var lastLoco = "idle"; private var pendingLoco = "idle"; private var pendingLocoSince = 0L
    /** Where they are in a jump: 0 take-off, 0.5 the top, 1 landing (plays the air / leap clip by it). */
    val airPhase: Float get() {
        val g = hypot(dgx, dgy); val ux = if (g > 2f) dgx / g else 0f; val uy = if (g > 2f) dgy / g else 1f
        val up = -(vx * ux + vy * uy)
        return (0.5f - 0.5f * up / takeoffUp.coerceAtLeast(dp(120f))).coerceIn(0f, 1f)
    }
    private var takeoffUp = 0f
    private var pendingJump = 0f; private var jumpAt = 0L; private var landCrouchUntil = 0L
    private var bracing = false; private var lastWhoa = 0L

    /** A deliberate jump: in 3D, a quick crouch first (anticipation), then up. Startles and knocks stay instant. */
    private fun jump(speed: Float) {
        if (render3d && onGround && !grabbed) { if (pendingJump == 0f) { pendingJump = speed; jumpAt = SystemClock.uptimeMillis() + 110 } }
        else hop(speed)
    }

    private val rawAnim3d: String get() = when {
        grabbed -> "held"
        mood == Mood.SLEEP -> "sleep"
        mood == Mood.EAT -> "eat"
        mood == Mood.SCRATCH -> "scratch"
        mood == Mood.STARTLED || mood == Mood.FART -> "startled"
        mood == Mood.LAUGH -> "laugh"
        mood == Mood.DIZZY -> "dizzy"
        mood == Mood.ZOOMIES -> "run"
        mood == Mood.CHARGE -> "headbutt"
        mood == Mood.DANCE -> "dance"
        mood == Mood.YAWN -> "yawn"
        mood == Mood.POOP || mood == Mood.SQUISHED -> "crouch"                  // squatting / flattened
        mood == Mood.FLY -> "leap"                                          // stretched out, mid-leap (held by airPhase)
        mood == Mood.POUNCE -> if (onGround) "crouch" else "leap"
        mood == Mood.SNIFF -> if (abs(vx) > walkHps * 0.3f * heightPx * 2.8f) "walk" else "sniff"   // still slowing down from a walk
        mood == Mood.SIT -> "sit"
        mood == Mood.SHAKEOFF -> "shake"
        mood == Mood.SNEEZE -> "sneeze"
        mood == Mood.REAR -> "rear"
        mood == Mood.GROOM -> "groom"
        mood == Mood.TAILCHASE -> "tailchase"
        mood == Mood.WAVE -> "wave"
        mood == Mood.PLAYBOW || mood == Mood.STRETCH -> "playbow"
        mood == Mood.SPIT -> "spit"
        mood == Mood.PREEN -> "eat"
        mood == Mood.HAPPY || mood == Mood.CHEER || mood == Mood.ENJOY -> "happy"
        mood == Mood.SCOOT -> "scoot"
        travel == Travel.SCOOT && onGround && mood == Mood.IDLE -> "scoot"      // scooting over to something
        travel == Travel.BOUND && onGround && mood == Mood.IDLE -> "crouch"     // between leaps: gathered for the next one
        mood == Mood.ROLL -> "crouch"                                       // legs tucked in as they roll over
        mood == Mood.LICK -> "sniff"                                        // nose down to the glass, tongue out (Pet3DView)
        (mood == Mood.SAD || mood == Mood.SULK) && moodUntil - moodStart >= 1500 && onGround -> "sit"   // a good long pout
        mood == Mood.POWERING -> "happy"
        mood == Mood.BOXING -> "box"
        mood == Mood.PUNCH -> if (punchLeft) "jab" else "hook"
        mood == Mood.FROLIC -> if (onGround) "happy" else "leap"
        !onGround -> "hop"
        // sliding along without walking: for Larry, that's a bum scoot; Stiffles just stands and skids to a stop
        !driving && who == BUDDY_LARRY && abs(vx) > walkSpeed * 0.4f -> "scoot"
        !driving -> "idle"
        abs(vx) > walkSpeed * 1.6f -> "run"
        abs(vx) > walkSpeed * 0.2f -> "walk"
        else -> "idle"
    }
    /** Turn (degrees; ~16 facing right, ~164 facing left), tip toward / away, and roll in the screen's plane. */
    val turnDeg get() = yaw
    val tipDeg get() = pitch - BASE_PITCH
    val rollDeg get() = Math.toDegrees((tilt + spin).toDouble()).toFloat()
    /** In 3D they don't cartwheel: just stand the way "down" is. */
    val rollDeg3d get() = Math.toDegrees(tilt3d.toDouble()).toFloat()
    private var tilt3d = 0f; private var tilt3dTarget = 0f
    /** Height of the character on screen, in pixels. */
    val heightPx get() = puppet.h * unit
    /** Body acceleration (screen px/s²), for the swinging parts. */
    var accelX = 0f; private set
    var accelY = 0f; private set
    val speed get() = hypot(vx, vy)
    val vxPx get() = vx
    val squashAmount get() = squash
    /** Held up by a finger, or flying through the air for a moment (for the 3D ragdoll legs). */
    val heldUp get() = grabbed
    val secondsInAir get() = if (onGround || grabbed || airSince == 0L) 0f else (SystemClock.uptimeMillis() - airSince) / 1000f
    private var airSince = 0L
    /** Thrown or knocked flying (until they land): the 3D legs go floppy. */
    var flung = false; private set
    private var nextLeap = 0L
    private var prevAir = 0f
    val shown get() = placed && !away

    /** Hoof steps as they walk and run: one for every stride's worth of ground (Stiffles clops, Larry's pads
     *  puff), quicker and louder at a run. Stiffles' bell jingles along when he runs. */
    private fun footsteps(dt: Float) {
        val sp = abs(vx)
        if (grabbed || mood == Mood.SLEEP) { stepDist = 0f; return }
        val running = sp > walkSpeed * 1.6f
        if (!onGround) return                                            // a bound: the next step comes on touching down
        if (prevAir in 0.04f..0.18f) {                                    // touched down from a bound (bigger jumps thump)
            stepDist = 0f; steps++
            world.sound(if (who == BUDDY_LARRY) PetSound.PAD else PetSound.CLOP, 1.2f)
            return
        }
        if (!driving || sp < walkSpeed * 0.2f) { stepDist = 0f; return }
        stepDist += sp * dt
        val stride = heightPx * (if (running) 0.55f else 0.38f)
        if (stepDist < stride) return
        stepDist -= stride; steps++
        world.sound(if (who == BUDDY_LARRY) PetSound.PAD else PetSound.CLOP, if (running) 1.3f else 0.9f)
        if (running && who == BUDDY_STIFFLES && steps % 3 == 0) world.sound(PetSound.JINGLE, 0.6f)
    }
    private var stepDist = 0f
    private var steps = 0
    internal val stepsTaken get() = steps

    /** 3D tricks. A backflip follows the jump (head up and back at the top, round by the landing), so it
     *  always lands on its feet; if it comes down early it finishes the turn fast rather than snapping. */
    var flipDeg3d = 0f; private set
    /** 3D roll: over onto the back and round, sideways (degrees). */
    var rollDeg3dTrick = 0f; private set
    private var flipping = false
    private var rollStart = 0L
    private fun stepTricks(now: Long, dt: Float) {
        if (flipping) {
            val want = when {
                !onGround -> 360f * airPhase.let { it * it * (3 - 2 * it) }    // in the air: round with the jump
                flipDeg3d > 0f -> 360f                                         // down already: finish the turn
                else -> 0f                                                     // not off the ground yet
            }
            flipDeg3d = min(want.coerceAtLeast(flipDeg3d), flipDeg3d + 900f * dt)   // only ever forward
            if (flipDeg3d >= 359.5f || grabbed || (flipDeg3d == 0f && mood != Mood.CHEER)) { flipping = false; flipDeg3d = 0f }
        }
        if (rollStart != 0L) {
            val t = (now - rollStart) / 900f
            if (t >= 1f || grabbed) { rollStart = 0L; rollDeg3dTrick = 0f }
            else rollDeg3dTrick = 360f * t * t * (3 - 2 * t) * (if (facing > 0) 1f else -1f)
        }
    }

    // ---- the face (3D): eyelids that blink and brows that emote

    /** How open the eyes are: 0 shut, 1 as they rest, past 1 wide (up to 1.3, startled). Blinks included. */
    var eyeOpen = 1f; private set
    /** Brows: [browTilt] +1 cross (inner ends down) .. -1 worried / sad (inner ends up); raise -1 low .. +1 high. */
    var browTilt = 0f; private set
    var browRaiseL = 0f; private set
    var browRaiseR = 0f; private set
    private var eyeLevel = 1f
    private var nextBlink = 0L; private var blinkAt = -10_000L; private var doubleBlink = false

    /** What the mood does to the face, eased, with a blink every few seconds (now and then two in a row). */
    private fun stepFace(now: Long, dt: Float) {
        val t = (now - moodStart) / 1000f
        var open = 1f; var tilt = 0f; var rl = 0f; var rr = 0f
        when (mood) {
            Mood.SLEEP -> { open = 0f; rl = -0.3f; rr = -0.3f }
            Mood.YAWN -> { open = 0.2f; rl = 0.3f; rr = 0.3f; tilt = -0.3f }
            Mood.STARTLED, Mood.FART -> { open = 1.3f; rl = 1f; rr = 1f; tilt = -0.4f }
            Mood.LAUGH -> { open = 0.3f; rl = 0.6f; rr = 0.6f }
            Mood.HAPPY, Mood.CHEER, Mood.ENJOY, Mood.DANCE, Mood.FROLIC -> { open = 0.7f; rl = 0.45f; rr = 0.45f }
            Mood.SULK -> { open = 0.55f; tilt = 1f; rl = -0.5f; rr = -0.5f }
            Mood.SAD -> { open = 0.6f; tilt = -1f; rl = 0.2f; rr = 0.2f }
            Mood.DIZZY -> { open = 0.55f + 0.25f * sin(t * 7f); rl = sin(t * 5f); rr = -sin(t * 5f) }
            Mood.CHARGE, Mood.BOXING, Mood.PUNCH -> { open = 0.8f; tilt = 1f; rl = -0.6f; rr = -0.6f }
            Mood.LOOK, Mood.SNIFF -> { rl = 0.9f; rr = -0.1f; tilt = -0.2f }               // one brow up: curious
            Mood.EAT, Mood.PREEN -> { open = 0.55f; rl = 0.25f; rr = 0.25f }
            Mood.SCRATCH -> { open = 0.35f; rl = 0.4f; rr = 0.4f; tilt = -0.3f }            // aaah, that's the spot
            Mood.SPIT -> { open = 0.65f; tilt = 0.6f; rl = -0.2f; rr = -0.2f }
            Mood.SNEEZE -> { open = if (t < 0.5f) 0.4f + 0.6f * t else 0f; rl = 0.5f; rr = 0.5f }
            Mood.SCOOT -> { open = 0.75f; rl = 0.3f; rr = 0.3f }
            Mood.POOP -> if (t < 1.15f) { open = 0.3f; tilt = 0.7f; rl = -0.4f; rr = -0.4f }      // concentrating...
                else { open = 0.55f; rl = 0.5f; rr = 0.5f }                                        // ...aaah
            Mood.SQUISHED -> { open = 0.1f; rl = 0.7f; rr = 0.7f; tilt = -0.6f }                   // eyes squeezed shut
            Mood.FLY -> { open = 1.15f; rl = 0.9f; rr = 0.9f; tilt = 0.3f }                        // determined
            Mood.POUNCE -> { open = 1.2f; rl = 0.8f; rr = 0.8f }
            else -> {}
        }
        if (grabbed) { open = 1.2f; tilt = -0.7f; rl = 0.8f; rr = 0.8f }                     // "put me down?"
        else if (bracing || (flung && !onGround)) { open = 1.3f; tilt = -0.5f; rl = 1f; rr = 1f }   // whoa!
        // a blink every 2 to 6 seconds (not while the eyes are shut anyway), sometimes a double
        if (now >= nextBlink) {
            if (open > 0.25f) { blinkAt = now; doubleBlink = Math.random() < 0.2 }
            nextBlink = now + 2000 + (Math.random() * 4000).toLong()
        }
        fun shut(ms: Long) = when { ms < 0 -> 0f; ms < 70 -> ms / 70f; ms < 170 -> 1f - (ms - 70) / 100f; else -> 0f }
        val blink = maxOf(shut(now - blinkAt), if (doubleBlink) shut(now - blinkAt - 240) else 0f)
        val k = min(1f, 10f * dt)
        eyeLevel += (open - eyeLevel) * k
        eyeOpen = eyeLevel * (1f - blink)
        browTilt += (tilt - browTilt) * min(1f, 8f * dt)
        browRaiseL += (rl - browRaiseL) * min(1f, 8f * dt)
        browRaiseR += (rr - browRaiseR) * min(1f, 8f * dt)
    }
    internal val blinking get() = SystemClock.uptimeMillis() - blinkAt < 420

    /** A blink right now (a turn of the head, something new catching their eye: when animals blink). */
    private fun blinkNow(now: Long) {
        if (now - blinkAt < 450 || eyeLevel < 0.3f) return                    // (one blink at a time)
        blinkAt = now; doubleBlink = false
        nextBlink = now + 2500 + (Math.random() * 3500).toLong()
    }

    // ---- what catches their eye (3D: the head turns toward it, and Stiffles' eyes)

    /** Where they're looking (this view's pixels) and how much (0: just ahead); [lookAtYou]: out of the screen at you. */
    var gazeX = 0f; private set
    var gazeY = 0f; private set
    var lookWeight = 0f; private set
    var lookAtYou = false; private set
    internal var lookingAt = ""; private set
    private var nextGlance = 0L; private var glanceUntil = 0L
    private var facingSeen = 1f

    /** Your finger for a moment after a tap, a moving ball, a power-up, the nearest treat, the other pet while they
     *  play; with nothing going on, now and then a glance out at you. Something new gets a blink, and so does a turn. */
    private fun stepLook(now: Long, dt: Float) {
        var what = ""; var tx = 0f; var ty = 0f
        val ball = world.ball()
        val f = friend()?.takeIf { it.shown }
        val treat = world.treats().minByOrNull { hypot(it.x - px, it.y - py) }
        when {
            mood == Mood.SLEEP || grabbed || !shown -> {}
            now - lastTouchAt < 1500 -> { what = "finger"; tx = lastTouchX; ty = lastTouchY }
            ball != null && (hypot(ball.vx, ball.vy) > dp(80f) || hypot(ball.x - px, ball.y - py) < radius * 5f) -> { what = "ball"; tx = ball.x; ty = ball.y }
            world.powerUps().isNotEmpty() -> world.powerUps().first().let { what = "power"; tx = it.x; ty = it.y }
            treat != null && hypot(treat.x - px, treat.y - py) < radius * 8f -> { what = "treat"; tx = treat.x; ty = treat.y }
            f != null && goalAct in setOf(BuddyAct.PLAY_FRIEND, BuddyAct.PLAY_TAG, BuddyAct.FLEE, BuddyAct.GROOM_FRIEND, BuddyAct.SNIFF_FRIEND) ->
                { what = "friend"; tx = f.px; ty = f.py - f.radius * 0.5f }
            now < glanceUntil -> what = "you"
        }
        if (what.isEmpty() && mood == Mood.IDLE && now > nextGlance) {
            nextGlance = now + 6000 + (Math.random() * 8000).toLong(); glanceUntil = now + 1300
        }
        if (what != lookingAt) { if (what.isNotEmpty()) blinkNow(now); lookingAt = what }
        if (shownFacing != facingSeen) { facingSeen = shownFacing; blinkNow(now) }      // turning round
        lookAtYou = what == "you"
        if (what.isNotEmpty() && !lookAtYou) { gazeX = tx; gazeY = ty }
        lookWeight += ((if (what.isEmpty()) 0f else 1f) - lookWeight) * min(1f, 5f * dt)
    }

    /** Dancing: a little music-box tune (once, if they both start dancing together). */
    private fun danceTune() {
        val now = SystemClock.uptimeMillis()
        if (now - world.tuneAt > 3000) { world.tuneAt = now; world.sound(PetSound.TUNE) }
    }

    /** Tests: how many times "it" has changed hands in the current game of tag; spit in the air. */
    internal val tagCount get() = tagRounds
    internal val spitFlying get() = globs.size
    /** How many times normal speed the 3D legs must play to keep up with the body (the 3D view plays up to 3x). */
    internal val legRate: Float get() {
        if (!driving || travel == Travel.BOUND) return 0f    // a slide (Larry's bum skid) is a slide; a bound is a leap, not a gait
        val hps = when (anim3d) { "walk" -> walkHps; "sniff" -> walkHps * 0.3f; "run", "headbutt" -> runHps; "scoot" -> scootHps; else -> return 0f }
        return abs(vx) / (hps * heightPx)
    }
    /** Licking the screen: the 3D mouth hangs open so the floppy tongue comes out. */
    val licking get() = mood == Mood.LICK
    /** Tests: clean punches taken in the current boxing match. */
    internal val punchesTaken get() = hitsTaken
    /** Tests: a little shove sideways (px/s). */
    internal fun nudgeForTest(dvx: Float) { vx += dvx }
    internal fun poopForTest() = poop(SystemClock.uptimeMillis())
    internal fun pounceForTest(f: BuddyView) = pounce(f, SystemClock.uptimeMillis())
    internal fun flyForTest() = superFly()
    internal val moodName get() = mood.name
    internal val goalName get() = if (goalX.isNaN()) "" else goalAct.name
    internal fun sleepForTest() = setMood(Mood.SLEEP, Long.MAX_VALUE / 4)
    internal val worldForTest get() = world
    internal fun chargeForTest() = charge(1f)
    /** Tests: off, the pet does only what it's told (no wandering off in the middle of a measurement). */
    internal var thinking = true
    /** Tests: picked up / standing on the floor. */
    internal val isHeld get() = grabbed
    internal val standing get() = onGround

    /** Tests: start drifting off right now. */
    internal fun driftNow() { nextDrift = 1L }

    /** Tests: where to tap to call them back. */
    internal fun peekTapPoint() = peekHeadCentre()

    /** Tapped the peeking head: float right back in. */
    fun comeBack() {
        if (!away) return
        away = false
        val now = SystemClock.uptimeMillis()
        nextDrift = now + 40_000 + (Math.random() * 40_000).toLong()     // stay a while before wandering off again
        val r = radius
        when (peekSide) {                                    // start just outside that edge, sailing in
            0 -> { px = peekX; py = height + r; vx = 0f; vy = -dp(1100f) }
            1 -> { px = -r; py = peekY; vx = dp(1100f); vy = -dp(150f) }
            2 -> { px = width + r; py = peekY; vx = -dp(1100f); vy = -dp(150f) }
            else -> { px = peekX; py = -r; vx = 0f; vy = dp(700f) }
        }
        spinVel = 6f * (if (Math.random() < 0.5) 1 else -1)
        activity(); setMood(Mood.CHEER, 1500); say(BuddySound.CHEER, force = true); kickAll(10f)
        brain.on(BuddyEvent.PLAYED)
    }

    /** Is (x, y) on the peeking head? */
    private fun onPeek(x: Float, y: Float): Boolean {
        if (!away || SystemClock.uptimeMillis() - awaySince < PEEK_DELAY) return false
        val (hx, hy) = peekHeadCentre()
        return hypot(x - hx, y - hy) < dp(60f) * sizeScale
    }

    private fun peekHeadCentre(): Pair<Float, Float> {
        val inset = dp(38f) * sizeScale
        return when (peekSide) {
            0 -> peekX to peekY - inset
            1 -> peekX + inset to peekY
            2 -> peekX - inset to peekY
            else -> peekX to peekY + inset
        }
    }

    /** Bumping into the other pet: shove apart; a head-butt sends them flying. */
    private fun bumpPets(now: Long) {
        for (o in world.pets) {
            if (o === this || o.who < who || !o.placed || !placed || o.away) continue   // each pair once
            if (goingToSniff || o.goingToSniff) continue                              // one walks past the other to have a look
            val dx = o.px - px; val dy = o.py - py
            val d = hypot(dx, dy); val minD = (radius + o.radius) * 0.95f
            if (d >= minD || d < 0.01f) continue
            val nx = dx / d; val ny = dy / d
            val push = (minD - d) / 2f
            if (!grabbed) { px -= nx * push; py -= ny * push }
            if (!o.grabbed) { o.px += nx * push; o.py += ny * push }
            // One landed on the other's back: slide off sideways rather than balance there for ever.
            val g = hypot(dgx, dgy)
            if (g > 3f) {
                val ux = dgx / g; val uy = dgy / g
                val down = nx * ux + ny * uy                                   // > 0: the other one is underneath
                val tx = uy; val ty = -ux                                      // along the floor
                val side = if (nx * tx + ny * ty > 0) -1f else 1f              // away from the one below
                if (down > 0.55f && !grabbed) { px += tx * side * dp(3f); py += ty * side * dp(3f) }
                else if (down < -0.55f && !o.grabbed) { o.px -= tx * side * dp(3f); o.py -= ty * side * dp(3f) }
            }
            val rel = (o.vx - vx) * nx + (o.vy - vy) * ny
            if (rel < 0) {                                             // coming together
                val j = -rel * 0.65f
                vx -= nx * j; vy -= ny * j; o.vx += nx * j; o.vy += ny * j
                when {
                    ram(o, if (nx > 0) 1f else -1f, now) -> {}
                    o.ram(this, if (nx > 0) -1f else 1f, now) -> {}
                    charging -> { o.knocked(if (nx > 0) 1f else -1f); setMood(Mood.LAUGH, 1300); say(BuddySound.LAUGH, force = true) }
                    o.charging -> { knocked(if (nx > 0) -1f else 1f); o.setMood(Mood.LAUGH, 1300); o.say(BuddySound.LAUGH, force = true) }
                    -rel > dp(700f) && now - lastBonk > 600 -> {
                        lastBonk = now; o.lastBonk = now; kickAll(10f); o.kickAll(10f)
                        say(BuddySound.BONK); brain.on(BuddyEvent.BONK); o.brain.on(BuddyEvent.BONK)
                    }
                }
            }
        }
    }

    /** Kick the ball about; gobble up treats. */
    private fun playWithToys(now: Long, dt: Float) {
        if (grabbed) return
        for (t in world.toys) {
            if (mood == Mood.SLEEP && t.kind != Toy.POWER) continue
            if (!t.alive || t.held || t.kind == Toy.POOP) continue
            val d = hypot(t.x - px, t.y - py)
            if (d > radius * 0.85f + t.r) continue
            if (t.kind == Toy.POWER) {
                val p = t.power ?: continue
                if (mood == Mood.POWERING || power != null) continue       // one at a time
                t.alive = false; ate(p); return
            }
            if (t.kind == Toy.BALL) {
                val dir = if (t.x > px) 1f else -1f
                val power = if (charging) 2.2f else 1f
                t.vx = dir * dp(650f + (Math.random() * 400).toFloat()) * power + vx * 0.4f
                t.vy = -dp(350f + (Math.random() * 300).toFloat()) * power
                world.sound(PetSound.KICK, if (charging) 1f else 0.7f)
                if (now - lastSound > 500) say(BuddySound.BOING)
                kickAll(5f); brain.on(BuddyEvent.PLAYED)
                if (goalAct == BuddyAct.CHASE_BALL && Math.random() < 0.3) { setMood(Mood.HAPPY, 600) }
            } else if (mood != Mood.EAT) {
                t.alive = false
                setMood(Mood.EAT, 1700); say(BuddySound.MUNCH, force = true)
                brain.on(BuddyEvent.FED); goalX = Float.NaN
                if (world.playground && poopDue == 0L && Math.random() < 0.45) poopDue = now + 15_000L + (Math.random() * 20_000).toLong()
                // the other pet wanted that
                friend()?.let { f -> if (f.goalAct == BuddyAct.EAT && world.treats().isEmpty() && Math.random() < 0.5) f.postDelayed({ f.sulk() }, 400) }
            }
        }
    }

    /** Where the mood wants each piece (radians from its drawn pose). */
    private fun goalFor(piece: String, t: Float): Float {
        val head = piece == "head"
        if (bracing) return when (piece) {                                   // sliding down a tilt: hooves dug in
            "legs_front" -> -0.6f + 0.08f * sin(t * 30f); "legs_back" -> 0.35f; "head" -> -0.25f; "tail" -> -0.4f; else -> 0f
        }
        return when (if (travel == Travel.SCOOT && onGround && mood == Mood.IDLE) Mood.SCOOT else mood) {
            Mood.LAUGH -> when (piece) { "head" -> 0.22f * sin(t * 38f); "legs_front" -> 0.3f * sin(t * 38f + 1); else -> 0f }
            Mood.STARTLED -> when (piece) { "head" -> -0.25f; "legs_front" -> -0.6f; "legs_back" -> 0.5f; "tail" -> -0.7f; else -> 0f }
            Mood.DIZZY -> if (head) 0.35f * sin(t * 9f) else 0.2f * sin(t * 7f + piece.length)
            Mood.SLEEP -> when (piece) { "head" -> 0.3f + 0.03f * sin(t * 2f); "tail" -> 0.3f; "legs_front" -> 0.25f; else -> 0f }
            Mood.SAD -> when (piece) { "head" -> 0.35f; "tail" -> 0.4f; else -> 0f }
            Mood.CHEER -> when (piece) { "legs_front" -> -0.5f + 0.25f * sin(t * 20f); "head" -> -0.2f; "tail" -> -0.4f * sin(t * 25f); else -> 0f }
            Mood.HAPPY -> if (piece == "tail") 0.4f * sin(t * 25f) else if (head) -0.1f else 0f
            Mood.IDLE -> if (head) 0.04f * sin(t * 2.4f) + 0.12f * bassLevel * sin(t * 12f) else if (piece == "tail") 0.08f * sin(t * 3f) else 0f
            Mood.LICK -> if (head) 0.18f * sin(t * 11f) else 0f
            Mood.CHARGE -> when (piece) { "head" -> 0.45f; "legs_front" -> 0.4f * sin(t * 30f); "legs_back" -> -0.4f * sin(t * 30f); "tail" -> -0.6f; else -> 0f }
            Mood.LOOK -> if (head) -0.15f else 0f
            Mood.ENJOY -> when (piece) { "head" -> 0.22f + 0.1f * sin(t * 5f); "tail" -> 0.45f * sin(t * 22f); "legs_back" -> 0.1f * sin(t * 5f); else -> 0f }
            Mood.SULK -> when (piece) { "head" -> -0.25f; "tail" -> 0.5f; "legs_front" -> 0.15f; else -> 0f }
            Mood.DANCE -> when (piece) {
                "head" -> 0.25f * sin(t * 10f); "legs_front" -> 0.45f * sin(t * 10f); "legs_back" -> -0.4f * sin(t * 10f)
                "tail" -> 0.6f * sin(t * 20f); else -> 0.3f * sin(t * 10f + 1)
            }
            Mood.FART -> when (piece) { "tail" -> -0.9f; "head" -> -0.3f; "legs_back" -> 0.35f; else -> 0f }
            Mood.POOP -> when (piece) { "legs_back" -> -0.45f; "tail" -> -0.95f; "head" -> -0.1f + 0.04f * sin(t * 30f); else -> 0f }
            Mood.SQUISHED -> when (piece) { "legs_front" -> 0.55f; "legs_back" -> -0.55f; "head" -> 0.3f; "tail" -> 0.4f; else -> 0f }
            Mood.FLY -> when (piece) { "legs_front" -> -0.95f; "legs_back" -> 0.8f; "head" -> -0.2f; "tail" -> -0.9f + 0.15f * sin(t * 25f); else -> 0f }
            Mood.POUNCE -> when (piece) { "legs_front" -> -0.6f; "legs_back" -> 0.6f; "head" -> -0.2f; "tail" -> -0.7f; else -> 0f }
            // scratch an itch with a back leg, head tilted into it
            Mood.SCRATCH -> when (piece) { "legs_back" -> -0.25f + 0.5f * sin(t * 45f); "head" -> 0.3f + 0.05f * sin(t * 45f); "tail" -> 0.2f; else -> 0f }
            Mood.ZOOMIES -> when (piece) { "legs_front" -> 0.5f * sin(t * 28f); "legs_back" -> -0.5f * sin(t * 28f); "head" -> -0.15f; "tail" -> -0.6f; else -> 0.3f * sin(t * 20f) }
            Mood.ROLL -> when (piece) { "legs_front" -> 0.6f * sin(t * 18f); "legs_back" -> 0.6f * sin(t * 18f + 2); else -> 0f }
            // nose to the ground, sniff sniff
            Mood.SNIFF -> when (piece) { "head" -> 0.5f + 0.06f * sin(t * 32f); "tail" -> 0.15f * sin(t * 6f); else -> 0f }
            Mood.STRETCH -> when (piece) { "legs_front" -> -0.55f; "legs_back" -> 0.45f; "head" -> -0.25f; "tail" -> -0.4f; else -> 0f }
            Mood.YAWN -> when (piece) { "head" -> -0.45f * sin(PI.toFloat() * min(1f, t / 1.5f)); "tail" -> 0.2f; else -> 0f }
            Mood.EAT -> when (piece) { "head" -> 0.35f + 0.15f * sin(t * 16f); "tail" -> 0.4f * sin(t * 20f); else -> 0f }
            // dangling from your finger, legs flailing
            Mood.HELD -> when (piece) { "legs_front" -> 0.35f + 0.3f * sin(t * 14f); "legs_back" -> 0.35f + 0.3f * sin(t * 14f + 1.5f); "tail" -> 0.6f * sin(t * 10f); "head" -> -0.2f; else -> 0f }
            Mood.BOXING -> when (piece) { "legs_front" -> -0.9f + 0.12f * sin(t * 12f); "head" -> 0.1f; "tail" -> 0.2f * sin(t * 10f); else -> 0f }
            Mood.PUNCH -> when (piece) { "legs_front" -> -1.25f * sin(PI.toFloat() * min(1f, t / 0.38f)) - 0.4f; "head" -> 0.15f; else -> 0f }
            Mood.POWERING -> when (piece) { "head" -> -0.3f + 0.05f * sin(t * 30f); "legs_front" -> -0.3f; "tail" -> -0.6f + 0.2f * sin(t * 30f); else -> 0.05f * sin(t * 40f) }
            Mood.FROLIC -> if (!onGround) when (piece) { "legs_front" -> -0.55f; "legs_back" -> 0.55f; "head" -> -0.25f; "tail" -> -0.6f; else -> 0f }
                else when (piece) { "legs_front" -> 0.2f; "legs_back" -> -0.2f; "tail" -> 0.4f * sin(t * 25f); else -> 0f }
            Mood.SCOOT -> when (piece) { "legs_back" -> -0.6f; "legs_front" -> -0.3f + 0.35f * sin(t * 12f); "head" -> -0.15f; "tail" -> 0.4f * sin(t * 12f); else -> 0f }
            Mood.SIT -> when (piece) { "legs_back" -> -0.6f; "head" -> -0.18f + 0.03f * sin(t * 2f); "tail" -> 0.35f + 0.1f * sin(t * 3f); else -> 0f }
            Mood.SHAKEOFF -> { val e = sin(PI.toFloat() * min(1f, t)); (if (head) 0.4f else 0.25f) * sin(t * 42f + piece.length) * e }
            Mood.SNEEZE -> if (head) (if (t < 0.52f) -0.35f * t / 0.52f else 0.45f * max(0f, 1f - (t - 0.52f) * 2.5f))
                else if (piece == "tail") -0.3f else 0f
            Mood.REAR -> when (piece) { "legs_front" -> -0.75f + 0.25f * sin(t * 16f); "legs_back" -> 0.25f; "head" -> -0.35f; "tail" -> -0.5f * sin(t * 18f); else -> 0f }
            Mood.GROOM -> when (piece) { "head" -> 0.55f + 0.1f * sin(t * 14f); "tail" -> 0.2f * sin(t * 4f); else -> 0f }
            Mood.TAILCHASE -> when (piece) { "tail" -> 0.5f * sin(t * 20f); "head" -> 0.25f; "legs_front" -> 0.4f * sin(t * 22f); "legs_back" -> -0.4f * sin(t * 22f); else -> 0f }
            Mood.WAVE -> when (piece) { "legs_front" -> -0.7f + 0.35f * sin(t * 13f); "head" -> -0.15f; "tail" -> 0.4f * sin(t * 18f); else -> 0f }
            Mood.PLAYBOW -> when (piece) { "head" -> 0.35f; "legs_front" -> -0.55f; "legs_back" -> 0.15f; "tail" -> -0.4f + 0.45f * sin(t * 26f); else -> 0f }
            Mood.SPIT -> if (head) (if (t < 0.45f) -0.4f * t / 0.45f else 0.35f * max(0f, 1f - (t - 0.45f) * 2f)) else 0f
            Mood.PREEN -> when (piece) { "head" -> 0.4f + 0.12f * sin(t * 14f); "tail" -> 0.3f * sin(t * 8f); else -> 0f }
        }
    }

    // ------------------------------------------------------------------ drawing

    private var dayTint = 0
    override fun onDraw(canvas: Canvas) {
        // in Pet World the cardboard pets are lit like the time of day (warm at sunset, blue at night)
        val tint = if (world.playground) DayCycle.look().tint else 0xFFFFFFFF.toInt()
        if (tint != dayTint) { dayTint = tint; bmpPaint.colorFilter = if (tint == 0xFFFFFFFF.toInt()) null else android.graphics.LightingColorFilter(tint, 0) }
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        step(dt)
        if (away) { drawPeek(canvas, now); postInvalidateOnAnimation(); return }
        if (!placed) { postInvalidateOnAnimation(); return }

        val u = unit
        val breathe = if (mood == Mood.SLEEP) 0.03f * sin(now / 700f) else 0.012f * sin(now / 450f)
        val t = (now - moodStart) / 1000f
        // stretching: long and low, then back
        val stretch = if (mood == Mood.STRETCH) 0.14f * sin(PI.toFloat() * min(1f, t / 1.9f)) else 0f
        val sx = u * (1 + squash * 0.6f + bassLevel * 0.06f + stretch)
        val sy = u * (1 - squash + breathe + bassLevel * 0.06f - stretch * 0.8f)
        var jx = shakeX; var jy = shakeY
        if (mood == Mood.STARTLED && now - moodStart < 500) { jx = (Math.random().toFloat() - 0.5f) * dp(6f); jy = (Math.random().toFloat() - 0.5f) * dp(6f) }
        if (mood == Mood.LAUGH) jy = sin(now / 40f) * dp(2.5f)
        if (mood == Mood.CHARGE && now - moodStart < 350) jx = (Math.random().toFloat() - 0.5f) * dp(4f)   // pawing the ground
        if (mood == Mood.SCRATCH) jy = sin(t * 45f) * dp(1.5f)
        // Licking: they come right up to the glass (bigger), lick, and back off. Picked up: a little closer too.
        val lt = if (mood == Mood.LICK) (now - moodStart) / 1700f else -1f
        val near = (if (lt < 0) 1f else 1f + 0.45f * sin(PI.toFloat() * min(1f, lt * 1.15f)).coerceAtLeast(0f)) * (if (grabbed) 1.12f else 1f)

        // a soft shadow on the floor when resting
        if (onGround && !grabbed) {
            shadow.alpha = 60
            val g = hypot(dgx, dgy).coerceAtLeast(0.1f)
            canvas.save(); canvas.translate(px + dgx / g * puppet.h * u * 0.4f, py + dgy / g * puppet.h * u * 0.4f)
            canvas.rotate(Math.toDegrees(atan2(-dgx, dgy).toDouble()).toFloat())
            canvas.drawOval(-puppet.w * u * 0.35f, -dp(4f), puppet.w * u * 0.35f, dp(4f), shadow)
            canvas.restore()
        }

        // Papercraft: every piece is a cardboard slab, drawn back to front through a 3D camera:
        // its edge layers (far to near), then the art on the face nearest to you.
        val seeFront = cos(Math.toRadians(yaw.toDouble())) >= 0
        val tongueOut = lt in 0.2f..0.9f || (mood == Mood.EAT && sin(t * 16f) > 0.3f) || (mood == Mood.YAWN && t in 0.3f..1.2f)
        val light = (0.7f + 0.3f * abs(cos(Math.toRadians(yaw.toDouble())).toFloat()) * cos(Math.toRadians(pitch.toDouble())).toFloat())
        val artPaint = litPaint(light)
        val camDist = dp(520f)
        for (i in if (render3d) emptyList() else farToNear) {
            val p = puppet.pieces[i]
            val bmp = bitmaps[i] ?: continue
            // Seen from the other side the art is printed mirrored, and the stacking is mirrored too,
            // so the head and front legs stay in front of the body whichever way they face.
            val front = if (seeFront) p.depth else -p.depth - THICKNESS
            val back = front + THICKNESS
            for (k in 0..LAYERS) {
                val nearFace = k == LAYERS
                // from the far face towards the near one
                val z = if (seeFront) back - (back - front) * k / LAYERS else front + (back - front) * k / LAYERS
                canvas.save()
                canvas.translate(px + jx, py + jy)
                canvas.rotate(Math.toDegrees((tilt + spin).toDouble()).toFloat())
                papercraftMatrix(m3, yaw, pitch, z * u * near, camDist)
                canvas.concat(m3)
                canvas.scale(abs(sx) * near, sy * near)
                canvas.translate(-puppet.w / 2f, -puppet.h / 2f)
                val headAt = puppet.pieces.getOrNull(headIdx)
                if (p.parent == "head" && headAt != null) rotateAbout(canvas, headAt.px.toFloat(), headAt.py.toFloat(), ang[headIdx])
                if (p.name != "body") rotateAbout(canvas, p.px.toFloat(), p.py.toFloat(), ang[i])
                canvas.drawBitmap(bmp, p.left.toFloat(), p.top.toFloat(), if (nearFace) artPaint else edgePaints[k])
                if (nearFace && p.name != "body") {                       // the brass paper fastener
                    brassEdge.strokeWidth = 2f
                    canvas.drawCircle(p.px.toFloat(), p.py.toFloat(), PIN, brass)
                    canvas.drawCircle(p.px.toFloat(), p.py.toFloat(), PIN, brassEdge)
                    canvas.drawCircle(p.px - 2f, p.py - 2f, 2.2f, brassShine)
                }
                if (nearFace && i == headIdx && tongueOut) {             // the tongue: licking the glass, eating, yawning
                    val sweep = if (lt >= 0) sin((lt - 0.2f) * 28f) else 0f
                    canvas.translate(puppet.mouthX, puppet.mouthY)
                    canvas.rotate(-30f + sweep * 30f)                     // hangs forward, out of the mouth, and swipes
                    val len = if (lt >= 0) 70f else 40f
                    canvas.drawRoundRect(-16f, -6f, 16f, len, 16f, 16f, tongue)
                    canvas.drawLine(0f, 4f, 0f, len - 15f, tongueLine)
                }
                canvas.restore()
            }
        }

        for (m in marks) drawMark(canvas, m, now)
        drawFx(canvas, now)
        drawMood(canvas, now)
        drawGlobs(canvas)
        postInvalidateOnAnimation()
    }

    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val m3 = Matrix()
    /** Pieces from farthest to nearest (the same from either side, see onDraw). */
    private val farToNear = (0 until n).sortedByDescending { puppet.pieces[it].depth }
    /** Cardboard edge layers: darker the farther back they are. */
    private val edgePaints = Array(LAYERS) { k ->
        val f = 0.62f + 0.3f * k / LAYERS
        Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            colorFilter = android.graphics.PorterDuffColorFilter(Color.rgb((176 * f).toInt(), (132 * f).toInt(), (80 * f).toInt()),
                android.graphics.PorterDuff.Mode.SRC_IN)
        }
    }
    /** The art, dimmer as it turns edge-on (cached in steps so no garbage each frame). */
    private val litPaints = arrayOfNulls<Paint>(11)
    private fun litPaint(light: Float): Paint {
        val step = ((light.coerceIn(0.5f, 1f) - 0.5f) * 20).toInt().coerceIn(0, 10)
        return litPaints[step] ?: Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
            val b = 0.5f + step / 20f
            colorFilter = android.graphics.ColorMatrixColorFilter(android.graphics.ColorMatrix().apply { setScale(b, b, b, 1f) })
        }.also { litPaints[step] = it }
    }
    private val bubble = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 250, 220) }
    private val bubbleEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(60, 50, 30); style = Paint.Style.STROKE }
    private val bubbleText = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(40, 32, 20) }
    private var peekSaid = false
    private var peekLayout: android.text.StaticLayout? = null
    private var peekLayoutFor = ""
    private val bubbleTail = android.graphics.Path()

    /** The head poking in from the edge, bobbing, with a speech bubble (a helpful paperclip, but a goat). */
    private fun drawPeek(c: Canvas, now: Long) {
        val since = now - awaySince
        if (since < PEEK_DELAY) { peekSaid = false; return }
        if (!peekSaid) { peekSaid = true; say(if (who == BUDDY_LARRY) BuddySound.HAPPY else BuddySound.TAP, force = true) }
        val head = puppet.pieces.getOrNull(headIdx) ?: return
        val bmp = bitmaps.getOrNull(headIdx) ?: return
        val pop = min(1f, (since - PEEK_DELAY) / 350f)
        val ease = 1f - (1f - pop) * (1f - pop)
        val bob = sin(now / 260f) * dp(4f)
        val u = unit * 1.15f
        val (hx, hy) = peekHeadCentre()
        // the head, sliding in from beyond the edge
        c.save()
        val slide = (1f - ease) * dp(80f)
        when (peekSide) {
            0 -> c.translate(hx, hy + slide + bob)
            1 -> c.translate(hx - slide + bob, hy)
            2 -> c.translate(hx + slide - bob, hy)
            else -> c.translate(hx, hy - slide - bob)
        }
        c.rotate(when (peekSide) { 1 -> 90f; 2 -> -90f; 3 -> 180f; else -> 0f } + sin(now / 400f) * 8f)
        val flip = if (peekSide == 2) -1f else 1f
        c.scale(u * flip, u)
        c.translate(-(head.left + head.w * 0.55f), -(head.top + head.h * 0.45f))
        c.drawBitmap(bmp, head.left.toFloat(), head.top.toFloat(), bmpPaint)
        c.restore()
        // the speech bubble, next to the head, kept on screen
        if (since < PEEK_DELAY + 300) return
        bubbleText.textSize = dp(13f)
        val bw = dp(190f).toInt()
        val layout = peekLayout?.takeIf { peekLayoutFor == peekLine }
            ?: android.text.StaticLayout.Builder.obtain(peekLine, 0, peekLine.length, bubbleText, bw - dp(20f).toInt()).build()
                .also { peekLayout = it; peekLayoutFor = peekLine }
        val bh = layout.height + dp(16f)
        var bx = hx + (if (hx > width / 2f) -bw - dp(54f) else dp(54f))
        var by = hy - bh - dp(30f)
        bx = bx.coerceIn(dp(6f), width - bw - dp(6f)); by = by.coerceIn(dp(6f), height - bh - dp(6f))
        val a = min(1f, (since - PEEK_DELAY - 300) / 250f)
        bubble.alpha = (255 * a).toInt(); bubbleEdge.alpha = (255 * a).toInt(); bubbleText.alpha = (255 * a).toInt()
        bubbleEdge.strokeWidth = dp(2f)
        c.drawRoundRect(bx, by, bx + bw, by + bh, dp(12f), dp(12f), bubble)
        c.drawRoundRect(bx, by, bx + bw, by + bh, dp(12f), dp(12f), bubbleEdge)
        // a little tail pointing at the head
        val tx = (hx).coerceIn(bx + dp(16f), bx + bw - dp(16f)); val ty = by + bh
        bubbleTail.reset()
        bubbleTail.moveTo(tx - dp(8f), ty - 1); bubbleTail.lineTo(tx + dp(8f), ty - 1)
        bubbleTail.lineTo(hx.coerceIn(tx - dp(30f), tx + dp(30f)), ty + dp(14f)); bubbleTail.close()
        c.drawPath(bubbleTail, bubble)
        c.save(); c.translate(bx + dp(10f), by + dp(8f)); layout.draw(c); c.restore()
    }
    private val tongue = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(236, 120, 150) }
    private val tongueLine = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(190, 70, 100); strokeWidth = 3f }
    private val slobber = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val cloudPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val crackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }

    private fun drawMark(canvas: Canvas, m: Mark, now: Long) {
        if (now < m.born) return
        val age = (now - m.born) / (if (m.crack) 6000f else if (m.cloud) 2200f else 4500f)
        val a = (1f - age).coerceIn(0f, 1f)
        if (m.cloud) {                     // a green puff that drifts up and spreads
            cloudPaint.color = Color.argb((120 * a).toInt(), 140, 190, 60)
            canvas.drawCircle(m.x + sin(age * 6f + m.angle) * dp(6f), m.y - age * dp(50f), m.len * (0.6f + age), cloudPaint)
            return
        }
        if (!m.crack) {                    // slobber on the glass: a glossy see-through blob, a shine, a drip running down
            val r = m.len * 0.42f
            val rr = Math.toRadians(m.angle.toDouble())
            val ox = (cos(rr) * r * 0.55f).toFloat(); val oy = (sin(rr) * r * 0.35f).toFloat()
            slobber.style = Paint.Style.FILL
            slobber.color = Color.argb((70 * a).toInt(), 185, 225, 240)
            canvas.drawCircle(m.x, m.y, r, slobber)                                    // a lumpy puddle, not a line
            canvas.drawCircle(m.x + ox, m.y + oy, r * 0.75f, slobber)
            canvas.drawCircle(m.x - ox * 0.8f, m.y - oy * 0.8f, r * 0.6f, slobber)
            if (m.len > dp(9f)) {                                                      // the drip, slowly running down
                val run = r * 2.8f * min(1f, age * 2.2f)
                slobber.style = Paint.Style.STROKE; slobber.strokeWidth = r * 0.32f
                canvas.drawLine(m.x + ox * 0.3f, m.y + r * 0.6f, m.x + ox * 0.3f, m.y + r * 0.6f + run, slobber)
                slobber.style = Paint.Style.FILL
                canvas.drawCircle(m.x + ox * 0.3f, m.y + r * 0.7f + run, r * 0.3f, slobber)
            }
            slobber.style = Paint.Style.STROKE; slobber.strokeWidth = dp(1f)          // the wet edge
            slobber.color = Color.argb((90 * a).toInt(), 225, 245, 255)
            canvas.drawCircle(m.x, m.y, r, slobber)
            slobber.style = Paint.Style.FILL                                           // and the shine
            slobber.color = Color.argb((200 * a).toInt(), 255, 255, 255)
            canvas.drawCircle(m.x - r * 0.35f, m.y - r * 0.4f, max(dp(1.2f), r * 0.16f), slobber)
            slobber.style = Paint.Style.STROKE
        } else {                           // a cracked-glass star
            crackPaint.color = Color.argb((220 * a).toInt(), 255, 255, 255); crackPaint.strokeWidth = dp(1.6f)
            val rnd = java.util.Random(m.born)
            for (i in 0 until 9) {
                var x0 = m.x; var y0 = m.y
                var dir = m.angle + i * 40f + rnd.nextFloat() * 20f
                for (seg in 0 until 4) {
                    val l = m.len * (0.2f + rnd.nextFloat() * 0.25f)
                    val r = Math.toRadians(dir.toDouble())
                    val nx = x0 + (cos(r) * l).toFloat(); val ny = y0 + (sin(r) * l).toFloat()
                    canvas.drawLine(x0, y0, nx, ny, crackPaint)
                    x0 = nx; y0 = ny; dir += rnd.nextFloat() * 50f - 25f
                }
            }
            crackPaint.strokeWidth = dp(1f)
            canvas.drawCircle(m.x, m.y, m.len * 0.35f, crackPaint)
        }
    }

    private fun rotateAbout(c: Canvas, x0: Float, y0: Float, a: Float) {
        c.translate(x0, y0); c.rotate(Math.toDegrees(a.toDouble()).toFloat()); c.translate(-x0, -y0)
    }

    /** "!", "z Z", stars, notes, "HA", "nom": drawn upright beside the head. */
    private fun drawMood(canvas: Canvas, now: Long) {
        val head = puppet.pieces.getOrNull(headIdx) ?: return
        val (hx, hy) = onScreen(head.left + head.w * 0.6f, head.top + head.h * 0.25f)
        val t = (now - moodStart) / 1000f
        fun glyph(s: String, gx: Float, gy: Float, size: Float, color: Int, alpha: Float = 1f) {
            textPaint.textSize = dp(size); strokePaint.textSize = dp(size); strokePaint.strokeWidth = dp(size) * 0.12f
            textPaint.color = color; textPaint.alpha = (255 * alpha).toInt().coerceIn(0, 255)
            strokePaint.alpha = (200 * alpha).toInt().coerceIn(0, 255)
            canvas.drawText(s, gx, gy, strokePaint); canvas.drawText(s, gx, gy, textPaint)
        }
        val up = dp(34f) * sizeScale
        when (mood) {
            Mood.STARTLED -> {
                glyph("!", hx + dp(14f), hy - up * (0.8f + min(0.4f, t)), 30f, Color.rgb(255, 80, 60))
                if (t < 0.6f) {                                               // anime shock lines round the head
                    fxLine.color = Color.argb((255 * (1 - t / 0.6f)).toInt(), 255, 255, 255); fxLine.strokeWidth = dp(2.4f)
                    for (k in 0 until 7) {
                        val a = Math.toRadians((200.0 + k * 22.0)); val r0 = up * (0.7f + t * 0.4f); val r1 = r0 + dp(12f)
                        canvas.drawLine(hx + (cos(a) * r0).toFloat(), hy + (sin(a) * r0).toFloat(), hx + (cos(a) * r1).toFloat(), hy + (sin(a) * r1).toFloat(), fxLine)
                    }
                }
            }
            Mood.SLEEP -> for (k in 0 until 3) {
                val ph = ((t * 0.5f + k / 3f) % 1f)
                glyph(if (k % 2 == 0) "z" else "Z", hx + dp(10f) + ph * dp(26f), hy - up * 0.4f - ph * dp(50f), 14f + 8f * ph,
                    Color.rgb(200, 220, 255), 1f - ph)
            }
            Mood.DIZZY -> for (k in 0 until 3) {
                val a = t * 7f + k * 2.1f
                glyph("✦", hx + cos(a) * dp(26f) * sizeScale, hy - up * 0.5f + sin(a) * dp(9f), 16f, Color.rgb(255, 225, 80))
            }
            Mood.LAUGH -> for (k in 0 until 2) {
                val ph = ((t * 1.4f + k * 0.5f) % 1f)
                glyph("HA", hx + dp(20f) + k * dp(18f), hy - up * 0.5f - ph * dp(40f), 13f + 5f * ph, Color.WHITE, 1f - ph)
            }
            Mood.HAPPY, Mood.CHEER -> {
                val ph = min(1f, t / 0.9f)
                glyph("♪", hx + dp(16f), hy - up * 0.6f - ph * dp(30f), 20f, Color.rgb(255, 210, 90), 1f - ph)
                if (mood == Mood.CHEER) glyph("♫", hx - dp(18f), hy - up * 0.5f - ph * dp(40f), 18f, Color.rgb(140, 220, 255), 1f - ph)
            }
            Mood.SAD -> glyph("…", hx + dp(18f), hy - up * 0.6f, 22f, Color.rgb(200, 200, 220))
            Mood.CHARGE -> if (t < 0.45f) glyph("💢", hx + dp(10f), hy - up * 0.7f, 20f, Color.WHITE)
            Mood.LOOK -> glyph("?", hx + dp(14f) * facing, hy - up * 0.7f, 20f, Color.WHITE, 0.9f)
            Mood.ENJOY -> for (k in 0 until 2) {
                val ph = ((t * 0.9f + k * 0.5f) % 1f)
                glyph("♥", hx + dp(8f) + k * dp(16f) + sin(ph * 9f) * dp(4f), hy - up * 0.5f - ph * dp(44f), 16f + 6f * ph, Color.rgb(255, 90, 130), 1f - ph)
            }
            Mood.FART -> glyph("😳", hx + dp(14f), hy - up * 0.7f, 18f, Color.WHITE, (1f - t / 1.5f).coerceIn(0f, 1f))
            Mood.SULK -> glyph("hmph", hx - dp(20f) * facing, hy - up * 0.6f, 13f, Color.rgb(255, 170, 150), (1f - t / 3.5f).coerceIn(0f, 1f))
            Mood.DANCE -> {
                val ph = ((t * 1.2f) % 1f)
                glyph(if (((t * 1.2f).toInt()) % 2 == 0) "♪" else "♫", hx + dp(12f) + sin(t * 5f) * dp(10f), hy - up * 0.5f - ph * dp(40f), 18f, Color.rgb(255, 220, 110), 1f - ph)
            }
            Mood.EAT -> { val ph = (t * 1.5f) % 1f; glyph("nom", hx + dp(18f) * facing, hy - up * 0.4f - ph * dp(24f), 13f, Color.rgb(255, 230, 160), 1f - ph) }
            Mood.YAWN -> glyph("~", hx + dp(18f) * facing, hy - up * 0.6f, 22f, Color.rgb(210, 210, 240), 0.8f)
            Mood.SNIFF -> if ((t * 3).toInt() % 2 == 0) glyph("sniff", hx + dp(22f) * facing, hy, 11f, Color.rgb(220, 220, 220), 0.8f)
            Mood.SCRATCH -> glyph("scritch", hx - dp(10f) * facing, hy + up * 0.9f, 11f, Color.rgb(230, 220, 200), 0.8f)
            Mood.ZOOMIES -> glyph("!!", hx + dp(10f) * facing, hy - up * 0.6f, 16f, Color.rgb(255, 220, 90))
            Mood.HELD -> if (t < 1.2f) glyph(if (brain.grumpy) "hey!" else "!?", hx + dp(14f), hy - up * 0.7f, 16f, Color.WHITE)
            Mood.SNEEZE -> if (t < 0.52f) glyph(if (t < 0.26f) "ah…" else "ah… ah…", hx + dp(16f) * facing, hy - up * 0.6f, 13f, Color.WHITE, 0.9f)
            Mood.TAILCHASE -> glyph("?!", hx, hy - up * 0.7f, 16f, Color.rgb(255, 220, 90))
            Mood.PLAYBOW -> glyph("!", hx + dp(12f) * facing, hy - up * 0.6f, 22f, Color.rgb(255, 220, 90))
            Mood.PREEN -> { val ph = (t * 0.8f) % 1f; glyph("♥", hx + dp(14f) * facing, hy - up * 0.4f - ph * dp(30f), 16f, Color.rgb(255, 120, 150), 1f - ph) }
            Mood.SHAKEOFF -> glyph("brrr", hx - dp(16f) * facing, hy - up * 0.5f, 12f, Color.rgb(200, 230, 255), 0.85f)
            Mood.POOP -> if (t < 1.15f) glyph("💦", hx + dp(16f) * facing, hy - up * 0.6f, 15f, Color.WHITE, 0.9f)
                else glyph("ahh…", hx + dp(18f) * facing, hy - up * 0.6f, 13f, Color.rgb(230, 230, 255), 0.9f)
            Mood.SQUISHED -> glyph("✦", hx + dp(10f) + sin(t * 12f) * dp(10f), hy - up * 0.6f, 16f, Color.rgb(255, 230, 120), 1f - t)
            Mood.IDLE, Mood.LICK, Mood.ROLL, Mood.STRETCH, Mood.SIT, Mood.REAR, Mood.GROOM, Mood.WAVE, Mood.SPIT, Mood.SCOOT,
            Mood.FLY, Mood.POUNCE -> {}
            Mood.BOXING, Mood.PUNCH -> {}
            Mood.POWERING -> glyph("✦", hx + dp(8f) * facing, hy - up * 0.6f, 22f + 6f * sin(t * 20f), Color.rgb(255, 240, 150))
            Mood.FROLIC -> { val ph = (t * 1.4f) % 1f; glyph("♪", hx + dp(14f) * facing, hy - up * 0.5f - ph * dp(36f), 17f, Color.rgb(255, 230, 120), 1f - ph) }
        }
        if (now < shoutUntil) {                                   // "tag!", "ACHOO!": pops up and fades
            val left = (shoutUntil - now) / 900f
            val pop = 1f + 0.25f * max(0f, left - 0.75f) * 4f
            textPaint.textSize = dp(17f * pop)
            val half = textPaint.measureText(shout) / 2f + dp(4f)
            val sx = (hx - dp(4f) * facing).coerceIn(half, max(half, width - half))      // keep it on screen
            glyph(shout, sx, (hy - up * (1.3f + (1f - left) * 0.4f)).coerceAtLeast(dp(24f)), 17f * pop, Color.rgb(255, 245, 200), min(1f, left * 2f))
        }
    }
}
