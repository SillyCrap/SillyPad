package com.sillypad

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import android.util.TypedValue
import android.view.Surface
import android.view.View
import android.view.WindowManager
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** One cardboard piece: where it sits in the character (in the character's own pixels) and its pin. */
class Piece(val name: String, val res: Int, val left: Int, val top: Int, val px: Int, val py: Int, val w: Int, val h: Int,
            val parent: String = "body", val stiffness: Float = 70f, val damping: Float = 5f)

/** A cardboard puppet: the pieces in drawing order. Made by store/make_buddies.py from the character art. */
class Puppet(val w: Int, val h: Int, val pieces: List<Piece>, val mouthX: Float, val mouthY: Float)

object Puppets {
    val STIFFLES = Puppet(380, 369, listOf(
        Piece("legs_back", R.drawable.stiffles_legs_back, -12, 241, 92, 276, 153, 140, stiffness = 55f),
        Piece("tail", R.drawable.stiffles_tail, 26, 156, 72, 215, 72, 87, stiffness = 35f, damping = 2.5f),
        Piece("body", R.drawable.stiffles_body, 37, 126, 149, 218, 264, 190),
        Piece("legs_front", R.drawable.stiffles_legs_front, 189, 233, 261, 261, 110, 120, stiffness = 55f),
        Piece("head", R.drawable.stiffles_head, 103, -12, 244, 189, 289, 323, stiffness = 90f, damping = 6f),
        Piece("bell", R.drawable.stiffles_bell, 119, 61, 172, 75, 80, 81, parent = "head", stiffness = 14f, damping = 1.2f),
    ), mouthX = 304f, mouthY = 242f)
    val LARRY = Puppet(380, 368, listOf(
        Piece("legs_back", R.drawable.larry_legs_back, 177, 258, 200, 312, 85, 103, stiffness = 55f),
        Piece("tail", R.drawable.larry_tail, -6, 280, 55, 318, 82, 85, stiffness = 35f, damping = 2.5f),
        Piece("scarf", R.drawable.larry_scarf, -12, 125, 159, 160, 202, 95, stiffness = 18f, damping = 1.6f),
        Piece("body", R.drawable.larry_body, -12, 96, 154, 239, 294, 283),
        Piece("legs_front", R.drawable.larry_legs_front, 208, 89, 248, 191, 184, 185, stiffness = 55f),
        Piece("head", R.drawable.larry_head, 110, -12, 222, 130, 220, 168, stiffness = 80f, damping = 5f),
    ), mouthX = 257f, mouthY = 107f)
    fun of(who: Int) = if (who == BUDDY_LARRY) LARRY else STIFFLES
    val NAMES = listOf("Nobody", "Stiffles the Goat", "Larry the Llama")
}

/**
 * Stiffles / Larry: a cardboard rag-doll companion that lives on top of the screen.
 * Falls the way you tilt the phone, bounces off the edges, and reacts (with noises) to what happens:
 * taps, rumble, bass, shaking, the PC connecting, and being left alone.
 * Touches always pass straight through to the touchpad and keys underneath.
 */
class BuddyView(ctx: Context, val who: Int, private val voice: BuddyVoice?, affection: Float = 0.3f) : View(ctx), SensorEventListener {

    private enum class Mood { IDLE, HAPPY, STARTLED, LAUGH, DIZZY, SLEEP, SAD, CHEER, LICK, CHARGE, LOOK, ENJOY, FART, SULK, DANCE }

    /** Needs and decisions: see [BuddyBrain]. */
    val brain = BuddyBrain(who, affection)
    private var nextThink = 0L
    // Where they're heading on their own (wandering, following a finger, checking out a tap).
    private var goalX = Float.NaN; private var goalY = Float.NaN
    private var goalUntil = 0L
    private var goalAct = BuddyAct.REST
    private var nextStep = 0L
    private var lastTouchX = 0f; private var lastTouchY = 0f; private var lastTouchAt = 0L

    /** Something left on the glass: slobber from a lick, or a crack from a head-butt. */
    private class Mark(val x: Float, val y: Float, val crack: Boolean, val born: Long, val angle: Float, val len: Float, val cloud: Boolean = false)
    private val marks = ArrayList<Mark>()
    private var chargeSide = 0f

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
    private val unit get() = dp(96f) * sizeScale / puppet.h           // screen px per character px

    // Body physics (screen pixels, centre of the character)
    private var x = -1f; private var y = -1f
    private var vx = 0f; private var vy = 0f
    private var prevVx = 0f; private var prevVy = 0f
    private var tilt = 0f                    // body angle, follows "down"
    private var spin = 0f; private var spinVel = 0f     // extra tumbling on top of that
    private var facing = 1f                  // 1 = facing right (as drawn), -1 = left
    private var onGround = false

    // Gravity in screen coordinates (m/s²), low-passed; and the raw reading for shake detection.
    private var gx = 0f; private var gy = 9.8f
    private var lastShake = 0L; private var shakes = 0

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
        isClickable = false; isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    // ------------------------------------------------------------------ reactions (called by the app)

    // ---- fingers: tap them, or pet them (head = happy, butt = fart)

    private class Finger(val downAt: Long, val sx: Float, val sy: Float, var lx: Float, var ly: Float,
                         var travel: Float = 0f, val onBuddy: Boolean, var headPet: Float = 0f, var buttPet: Float = 0f)
    private val fingers = HashMap<Int, Finger>()
    private var lastPetSound = 0L
    private var lastFart = 0L
    private val held get() = fingers.values.any { it.onBuddy }

    /** Which part of the character is under the screen point: "head", "butt", "body" or null. */
    private fun zoneAt(tx: Float, ty: Float): String? {
        val m = Matrix()
        m.postTranslate(-puppet.w / 2f, -puppet.h / 2f)
        m.postScale(unit * facing, unit)
        m.postRotate(Math.toDegrees((tilt + spin).toDouble()).toFloat())
        m.postTranslate(x, y)
        val inv = Matrix(); if (!m.invert(inv)) return null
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
            android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_POINTER_DOWN -> {
                val wasAsleep = mood == Mood.SLEEP
                activity()
                val on = zoneAt(tx, ty) != null
                fingers[id] = Finger(now, tx, ty, tx, ty, onBuddy = on)
                lastTouchX = tx; lastTouchY = ty; lastTouchAt = now
                if (!on) brain.on(BuddyEvent.INPUT)
                if (!on && wasAsleep) { setMood(Mood.STARTLED, 700); hop(dp(200f)); say(BuddySound.STARTLED) }
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                val f = fingers[id] ?: return
                val d = hypot(tx - f.lx, ty - f.ly)
                f.travel += d; f.lx = tx; f.ly = ty
                lastTouchX = tx; lastTouchY = ty; lastTouchAt = now
                if (goalAct == BuddyAct.FOLLOW) { goalX = tx; goalY = ty }
                when (zoneAt(tx, ty)) {
                    "head" -> f.headPet += d
                    "butt" -> f.buttPet += d
                }
                if (f.headPet > dp(70f)) {                  // a good head scratch
                    f.headPet = 0f; activity()
                    if (mood != Mood.ENJOY && !brain.acceptsPet()) {          // still cross with you: turns away
                        brain.on(BuddyEvent.HEAD_PET)                          // ...but it still helps a little
                        if (mood != Mood.SULK) { sulk(); }
                    } else {
                        brain.on(BuddyEvent.HEAD_PET)
                        if (mood != Mood.ENJOY) setMood(Mood.ENJOY, 1600) else moodUntil = now + 1600
                        if (now - lastPetSound > 2200) { lastPetSound = now; say(BuddySound.PURR, force = true) }
                    }
                }
                if (f.buttPet > dp(60f) && now - lastFart > 2500) {
                    f.buttPet = 0f; lastFart = now; activity(); brain.on(BuddyEvent.BUTT_POKE)
                    setMood(Mood.FART, 1500); say(BuddySound.FART, force = true)
                    val (bx, by) = buttOnScreen()
                    for (k in 0 until 5) marks.add(Mark(bx + (Math.random().toFloat() - 0.5f) * dp(24f), by + (Math.random().toFloat() - 0.5f) * dp(16f),
                        false, now + k * 70L, (Math.random() * 360).toFloat(), dp(14f + k * 3f) * sizeScale, cloud = true))
                    postDelayed({ vx += facing * dp(500f); hop(dp(180f)) }, 350)       // scoot away, embarrassed
                }
            }
            android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_POINTER_UP, android.view.MotionEvent.ACTION_CANCEL -> {
                val f = fingers.remove(id) ?: return
                if (action != android.view.MotionEvent.ACTION_CANCEL && f.onBuddy && f.travel < dp(14f) && now - f.downAt < 350) tapped(zoneAt(tx, ty))
                if (action == android.view.MotionEvent.ACTION_UP || action == android.view.MotionEvent.ACTION_CANCEL) fingers.clear()
            }
        }
    }

    private fun buttOnScreen(): Pair<Float, Float> {
        val tail = puppet.pieces.firstOrNull { it.name == "tail" }
        val m = Matrix()
        m.postTranslate(-puppet.w / 2f, -puppet.h / 2f)
        m.postScale(unit * facing, unit)
        m.postRotate(Math.toDegrees((tilt + spin).toDouble()).toFloat())
        m.postTranslate(x, y)
        val pt = floatArrayOf((tail?.px ?: 40).toFloat(), (tail?.py ?: puppet.h / 2).toFloat()); m.mapPoints(pt)
        return pt[0] to pt[1]
    }

    /** A quick tap on them. A tap on the butt counts as a (very short) pet there. */
    private fun tapped(zone: String?) {
        val wasAsleep = mood == Mood.SLEEP
        activity()
        brain.on(if (zone == "butt") BuddyEvent.BUTT_POKE else BuddyEvent.TAP)
        if (!wasAsleep && brain.furious) { mashed(if (lastTouchX < x) -1 else 1); return }   // had enough: head-butts at you
        if (!wasAsleep && brain.grumpy) { sulk(); return }
        if (zone == "butt" && !wasAsleep && Math.random() < 0.35 && SystemClock.uptimeMillis() - lastFart > 2500) {
            lastFart = SystemClock.uptimeMillis()
            setMood(Mood.FART, 1300); say(BuddySound.FART, force = true)
            val (bx, by) = buttOnScreen()
            marks.add(Mark(bx, by, false, lastFart, 0f, dp(16f) * sizeScale, cloud = true)); return
        }
        run {
            val now = SystemClock.uptimeMillis()
            lastTaps.addLast(now); while (lastTaps.isNotEmpty() && now - lastTaps.first() > 1500) lastTaps.removeFirst()
            hop(dp(380f)); kickAll(6f)
            when {
                lastTaps.size >= 3 -> { setMood(Mood.LAUGH, 1400); say(BuddySound.LAUGH, force = true); lastTaps.clear() }
                wasAsleep -> { setMood(Mood.STARTLED, 900); say(BuddySound.STARTLED, force = true) }
                else -> { setMood(Mood.HAPPY, 700); say(BuddySound.TAP) }
            }
        }
    }

    // ---- the controller: they bounce along with your presses, lean with the sticks, brace on triggers

    private val prevPressed = BooleanArray(Pad.COUNT)
    private var stickX = 0f; private var stickY = 0f
    private var lookX = 0f; private var lookY = 0f
    private var trigger = 0f

    fun controller(p: PhysState) {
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
    fun rumble(big: Float, small: Float) {
        val level = max(big, small)
        val now = SystemClock.uptimeMillis()
        if (level > 0.35f && lastRumble <= 0.15f) {
            rumbleSince = now; laughedThisRumble = false
            activity(); brain.on(BuddyEvent.RUMBLE)
            if (!brain.startles(level)) { kickAll(4f * level); lastRumble = level; return }   // Larry barely flinches
            setMood(Mood.STARTLED, 800); hop(dp(260f) * level); kickAll(10f * level)
            say(BuddySound.STARTLED)
        } else if (level > 0.35f && !laughedThisRumble && now - rumbleSince > 900) {
            laughedThisRumble = true
            setMood(Mood.LAUGH, 1500); say(BuddySound.LAUGH, force = true)
        }
        if (level > 0.2f) kickAll(3f * level)
        lastRumble = level
    }

    /** Bass from the PC: they bob along, and hop on big hits. */
    fun bass(level: Float) {
        val now = SystemClock.uptimeMillis()
        if (level > 0.6f && bassLevel <= 0.6f && now - lastBassHop > 350 && onGround && mood != Mood.SLEEP) {
            lastBassHop = now; hop(dp(160f) * level)
            if (headIdx >= 0) angVel[headIdx] += 5f * level
        }
        bassLevel = level
    }

    fun connectedChanged(connected: Boolean) {
        activity()
        if (connected) { brain.on(BuddyEvent.CONNECTED); setMood(Mood.CHEER, 1500); hop(dp(420f)); kickAll(8f); say(BuddySound.CHEER, force = true) }
        else { setMood(Mood.SAD, 2500); say(BuddySound.SAD, force = true) }
    }

    /**
     * Someone is mashing a button on the [side] of the screen (-1 left, 1 right): they get fed up,
     * charge at that side and head-butt it.
     */
    fun mashed(side: Int) {
        if (mood == Mood.CHARGE) return
        activity(); brain.on(BuddyEvent.MASH)
        chargeSide = if (side < 0) -1f else 1f
        facing = chargeSide
        setMood(Mood.CHARGE, 1800)
        say(BuddySound.CHARGE, force = true)
        if (headIdx >= 0) angVel[headIdx] += 6f
    }

    /** Settings preview: show off a little. */
    fun showOff() { activity(); setMood(Mood.HAPPY, 900); hop(dp(380f)); kickAll(8f); say(BuddySound.HAPPY, force = true) }

    private fun sulk() {
        setMood(Mood.SULK, 3500)
        facing = if (lastTouchX < x) 1f else -1f                 // turn their back on you
        goalX = Float.NaN
        say(BuddySound.HMPH, force = true)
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

    /** For tests and the settings preview: do [a] now. */
    internal fun perform(a: BuddyAct) = act(a, SystemClock.uptimeMillis())

    /** Act on the brain's decision. */
    private fun act(a: BuddyAct, now: Long) {
        goalAct = a; goalX = Float.NaN
        when (a) {
            BuddyAct.REST -> {}
            BuddyAct.WANDER -> { goalX = (0.1f + 0.8f * Math.random().toFloat()) * width; goalY = (0.1f + 0.8f * Math.random().toFloat()) * height; goalUntil = now + 6000 }
            BuddyAct.FOLLOW -> { goalX = lastTouchX; goalY = lastTouchY; goalUntil = now + 5000 }
            BuddyAct.INVESTIGATE -> { goalX = lastTouchX; goalY = lastTouchY; goalUntil = now + 5000 }
            BuddyAct.LICK -> { setMood(Mood.LICK, 1700); say(BuddySound.SLURP, force = true) }
            BuddyAct.LOOK -> setMood(Mood.LOOK, 2200)
            BuddyAct.NAP -> if (now - lastActivity > 8000) { setMood(Mood.SLEEP, Long.MAX_VALUE / 4) }
            BuddyAct.SULK -> sulk()
            BuddyAct.DANCE -> setMood(Mood.DANCE, 4000)
            BuddyAct.SHOW_OFF -> {                                   // a backflip!
                setMood(Mood.CHEER, 1200); hop(dp(560f)); spinVel += 15f * facing; kickAll(10f)
                say(BuddySound.CHEER)
            }
        }
    }

    /** Walk towards the goal: Stiffles hops along, Larry scoots. Lying flat, they just drift over. */
    private fun walk(now: Long, dt: Float) {
        if (goalX.isNaN()) return
        if (now > goalUntil || (mood != Mood.IDLE && mood != Mood.LOOK) || held) { goalX = Float.NaN; return }
        val g = hypot(gx, gy)
        val dx = goalX - x; val dy = goalY - y
        if (g < 3f) {                                                     // floating: swim straight there
            val d = hypot(dx, dy)
            if (d < dp(30f)) { arrived(now); return }
            vx += dx / d * dp(400f) * dt; vy += dy / d * dp(400f) * dt
            if (abs(dx) > dp(10f)) facing = if (dx > 0) 1f else -1f
            return
        }
        val tx = gy / g; val ty = -gx / g                                  // along the floor
        val along = dx * tx + dy * ty
        if (abs(along) < dp(26f)) { arrived(now); return }
        val dir = if (along > 0) 1f else -1f
        if (abs(tx) > 0.3f) facing = if (dir * tx > 0) 1f else -1f
        if (!onGround) return
        if (brain.personality.hops) {
            if (now > nextStep) { nextStep = now + 420; vx += tx * dir * dp(240f); vy += ty * dir * dp(240f); hop(dp(200f)); kickAll(3f) }
        } else { vx += tx * dir * dp(1100f) * dt; vy += ty * dir * dp(1100f) * dt }
    }

    private fun arrived(now: Long) {
        val what = goalAct
        goalX = Float.NaN
        when (what) {
            BuddyAct.INVESTIGATE -> if (brain.affection > 0.35f && Math.random() < 0.5) act(BuddyAct.LICK, now) else setMood(Mood.LOOK, 1500)
            BuddyAct.FOLLOW -> if (Math.random() < 0.3) { setMood(Mood.HAPPY, 700); say(BuddySound.TAP) }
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
    }

    /** Jump away from "down". */
    private fun hop(speed: Float) {
        val g = hypot(gx, gy)
        val ux = if (g > 2f) gx / g else 0f; val uy = if (g > 2f) gy / g else 1f
        vx -= ux * speed + (Math.random().toFloat() - 0.5f) * speed * 0.4f
        vy -= uy * speed
        spinVel += (Math.random().toFloat() - 0.5f) * 4f
    }

    private fun kickAll(amount: Float) {
        for (i in 0 until n) if (puppet.pieces[i].name != "body") angVel[i] += (Math.random().toFloat() - 0.5f) * 2 * amount
    }

    // ------------------------------------------------------------------ sensors

    private val sensors get() = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        lastFrame = 0L
        postInvalidateOnAnimation()
    }

    override fun onDetachedFromWindow() {
        sensors.unregisterListener(this)
        super.onDetachedFromWindow()
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun rotation(): Int = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) context.display?.rotation ?: Surface.ROTATION_0
        else @Suppress("DEPRECATION") (context.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
    }.getOrDefault(Surface.ROTATION_0)

    override fun onSensorChanged(e: SensorEvent) {
        val ax = e.values[0]; val ay = e.values[1]; val az = e.values[2]
        // The phone's "down", turned into screen directions (x right, y down).
        val (sx, sy) = when (rotation()) {
            Surface.ROTATION_90 -> -ay to -ax
            Surface.ROTATION_180 -> ax to -ay
            Surface.ROTATION_270 -> ay to ax
            else -> -ax to ay
        }
        // Shake: the reading jumps far from steady gravity, a few times in quick succession.
        val jolt = abs(sqrt(ax * ax + ay * ay + az * az) - 9.81f)
        val now = SystemClock.uptimeMillis()
        if (jolt > 11f && now - lastShake > 120) {
            shakes = if (now - lastShake < 600) shakes + 1 else 1
            lastShake = now
            if (shakes >= 3 && mood != Mood.DIZZY) {
                activity(); brain.on(BuddyEvent.SHAKE); setMood(Mood.DIZZY, 2600); spinVel += 18f * (if (Math.random() < 0.5) 1 else -1); kickAll(14f)
                say(BuddySound.DIZZY, force = true)
            }
        }
        gx += (sx - gx) * 0.25f; gy += (sy - gy) * 0.25f
    }

    // ------------------------------------------------------------------ simulation

    private fun step(dt: Float) {
        val now = SystemClock.uptimeMillis()
        if (mood != Mood.IDLE && mood != Mood.SLEEP && now > moodUntil) mood = Mood.IDLE
        // The brain: needs drift with time, and every couple of seconds it decides what to do next.
        brain.tick(dt, asleep = mood == Mood.SLEEP, busy = now - lastActivity < 3000, bass = bassLevel)
        if (mood == Mood.SLEEP && brain.energy >= 1f && now - moodStart > 30_000) {            // slept enough: up again
            setMood(Mood.HAPPY, 900); hop(dp(250f)); say(BuddySound.HAPPY, force = true)
        }
        if (mood == Mood.IDLE && now - lastActivity > 120_000) { setMood(Mood.SLEEP, Long.MAX_VALUE / 4) }
        if (mood == Mood.IDLE && goalX.isNaN() && !held && now > nextThink) {
            nextThink = now + 1800 + (Math.random() * 2400).toLong()
            act(brain.choose(fingerNear = fingers.isNotEmpty() || now - lastTouchAt < 2500,
                tapRecent = now - lastTouchAt < 6000, bass = bassLevel), now)
        }
        if (mood == Mood.LICK) {                                     // leave slobber where the tongue touches
            val t = (now - moodStart) / 1700f
            if (t in 0.25f..0.85f && marks.size < 40 && Math.random() < 0.35) {
                val (mx, my) = mouthOnScreen()
                val a = (Math.random() * 360).toFloat()
                marks.add(Mark(mx + (Math.random().toFloat() - 0.5f) * dp(30f), my + dp(14f) * sizeScale + (Math.random().toFloat()) * dp(16f),
                    false, now, a, dp(10f + (Math.random() * 18).toFloat()) * sizeScale))
            }
        }
        if (mood == Mood.LOOK) { val t = now - moodStart; facing = if ((t / 550) % 2 == 0L) 1f else -1f }
        marks.removeAll { now - it.born > (if (it.crack) 6000 else if (it.cloud) 2200 else 4500) }
        if (mood == Mood.SLEEP && now > nextSnore) { nextSnore = now + 4200; if (now - moodStart > 1000) say(BuddySound.SNORE, force = true) }

        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val hw = puppet.w * unit * 0.4f; val hh = puppet.h * unit * 0.4f
        if (x < 0) { x = w * 0.7f; y = h * 0.3f }

        // Gravity: ~1 g pulls 1 screen height in about half a second. Lying flat? They drift gently.
        val k = dp(230f)
        prevVx = vx; prevVy = vy
        val charging = mood == Mood.CHARGE && now - moodStart in 350..1100
        if (charging) {                                               // wind up, then run at the wall
            vx += (chargeSide * dp(1900f) - vx) * min(1f, 10f * dt); facing = chargeSide
        }
        vx += gx * k * dt * (if (charging) 0.2f else 1f); vy += gy * k * dt
        if (stickX != 0f || stickY != 0f) { vx += stickX * dp(900f) * dt; vy += stickY * dp(500f) * dt; if (!charging) facing = if (stickX > 0.3f) 1f else if (stickX < -0.3f) -1f else facing }
        walk(now, dt)
        val drag = exp((if (held) -9f else -0.8f) * dt); vx *= drag; vy *= drag
        x += vx * dt; y += vy * dt

        // Edges: bounce, bonk if it was hard, slide with friction.
        onGround = false
        var impact = 0f
        fun wall(depth: Float, nx: Float, ny: Float) {
            if (depth >= 0) return
            x -= depth * nx; y -= depth * ny
            val vn = vx * nx + vy * ny
            if (vn < 0) {
                impact = max(impact, -vn)
                vx -= 1.4f * vn * nx; vy -= 1.4f * vn * ny          // 0.4 bounce
                val tx = -ny; val ty = nx
                val vt = vx * tx + vy * ty
                spinVel += vt / (hh * 6f)
                val g = gx * -nx + gy * -ny
                if (g > 3f) onGround = true
                val f = exp(-5f * dt); vx = vx * (1 - abs(tx)) + vx * abs(tx) * f; vy = vy * (1 - abs(ty)) + vy * abs(ty) * f
            }
        }
        wall(x - hw, 1f, 0f); wall(w - hw - x, -1f, 0f); wall(y - hh, 0f, 1f); wall(h - hh - y, 0f, -1f)
        if (mood == Mood.CHARGE && impact > dp(500f) && now - moodStart > 300) {   // the head-butt lands
            lastBonk = now; squash = 0.35f; kickAll(20f)
            val (mx, my) = mouthOnScreen()
            marks.add(Mark(if (chargeSide > 0) w - dp(3f) else dp(3f), my, true, now, (Math.random() * 360).toFloat(), dp(46f) * sizeScale))
            say(BuddySound.BONK, force = true)
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            vx = -chargeSide * dp(500f); hop(dp(250f))
            setMood(Mood.DIZZY, 2200); spinVel += 10f * -chargeSide
            postDelayed({ say(BuddySound.DIZZY, force = true) }, 450)
        } else if (impact > dp(650f) && now - lastBonk > 700) {
            lastBonk = now; squash = min(0.35f, impact / dp(4000f)); kickAll(impact / dp(120f))
            say(BuddySound.BONK); brain.on(BuddyEvent.BONK)
            if (impact > dp(1300f) && mood != Mood.DIZZY) { setMood(Mood.DIZZY, 1600); activity() }
        }
        squash *= exp(-9f * dt)

        // Face the way they're moving; stand with feet towards "down".
        if (vx > dp(60f)) facing = 1f else if (vx < -dp(60f)) facing = -1f
        val g = hypot(gx, gy)
        val target = if (g > 3f) atan2(-gx, gy) else tilt
        var d = target - tilt
        while (d > PI) d -= (2 * PI).toFloat(); while (d < -PI) d += (2 * PI).toFloat()
        tilt += d * min(1f, 6f * dt)
        // Tumbling springs back upright once they land.
        spinVel += (-spin * (if (onGround) 40f else 6f) - spinVel * (if (onGround) 8f else 1.5f)) * dt
        spin += spinVel * dt
        if (mood == Mood.DIZZY) spin = (spin + 9f * dt * sin((now - moodStart) / 300f)) % (2 * PI).toFloat()

        // Pieces: springy joints pushed around by the body's acceleration (things lag and flop),
        // plus whatever the mood wants them to do.
        val ax = (vx - prevVx) / dt; val ay = (vy - prevVy) / dt
        // Apparent gravity in the puppet's own frame, minus the "normal" pull the art was posed under.
        val bodyAng = tilt + spin
        val c = cos(-bodyAng); val s = sin(-bodyAng)
        val fxW = (gx * k - ax) / unit; val fyW = (gy * k - ay) / unit
        var fx = fxW * c - fyW * s; var fy = fxW * s + fyW * c
        fx *= facing
        fy -= hypot(gx, gy) * k / unit
        val t = (now - moodStart) / 1000f
        for (i in 0 until n) {
            val p = puppet.pieces[i]
            if (p.name == "body") continue
            val rx = (p.left + p.w / 2f - p.px); val ry = (p.top + p.h / 2f - p.py)
            val ca = cos(ang[i]); val sa = sin(ang[i])
            val lx = rx * ca - ry * sa; val ly = rx * sa + ry * ca
            val r2 = max(400f, lx * lx + ly * ly)
            val torque = ((lx * fy - ly * fx) / r2).coerceIn(-400f, 400f) * 0.35f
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

    /** Where the mood wants each piece (radians from its drawn pose). */
    private fun goalFor(piece: String, t: Float): Float {
        val head = piece == "head"
        return when (mood) {
            Mood.LAUGH -> when (piece) { "head" -> 0.22f * sin(t * 38f); "legs_front" -> 0.3f * sin(t * 38f + 1); else -> 0f }
            Mood.STARTLED -> when (piece) { "head" -> -0.25f; "legs_front" -> -0.6f; "legs_back" -> 0.5f; "tail" -> -0.7f; else -> 0f }
            Mood.DIZZY -> if (head) 0.35f * sin(t * 9f) else 0.2f * sin(t * 7f + piece.length)
            Mood.SLEEP -> when (piece) { "head" -> 0.3f + 0.03f * sin(t * 2f); "tail" -> 0.3f; "legs_front" -> 0.25f; else -> 0f }
            Mood.SAD -> when (piece) { "head" -> 0.35f; "tail" -> 0.4f; else -> 0f }
            Mood.CHEER -> when (piece) { "legs_front" -> -0.5f + 0.25f * sin(t * 20f); "head" -> -0.2f; "tail" -> -0.4f * sin(t * 25f); else -> 0f }
            Mood.HAPPY -> if (piece == "tail") 0.4f * sin(t * 25f) else if (head) -0.1f else 0f
            Mood.IDLE -> if (head) 0.04f * sin(t * 2.4f) + 0.12f * bassLevel * sin(t * 12f) else 0f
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
        }
    }

    // ------------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        step(dt)
        if (x < 0) { postInvalidateOnAnimation(); return }

        val u = unit
        val breathe = if (mood == Mood.SLEEP) 0.03f * sin(now / 700f) else 0.012f * sin(now / 450f)
        val sx = u * (1 + squash * 0.6f + bassLevel * 0.06f) * facing
        val sy = u * (1 - squash + breathe + bassLevel * 0.06f)
        var jx = 0f; var jy = 0f
        if (mood == Mood.STARTLED && now - moodStart < 500) { jx = (Math.random().toFloat() - 0.5f) * dp(6f); jy = (Math.random().toFloat() - 0.5f) * dp(6f) }
        if (mood == Mood.LAUGH) jy = sin(now / 40f) * dp(2.5f)
        if (mood == Mood.CHARGE && now - moodStart < 350) jx = (Math.random().toFloat() - 0.5f) * dp(4f)   // pawing the ground
        // Licking: they come right up to the glass (bigger), lick, and back off.
        val lt = if (mood == Mood.LICK) (now - moodStart) / 1700f else -1f
        val near = if (lt < 0) 1f else 1f + 0.45f * sin(PI.toFloat() * min(1f, lt * 1.15f)).coerceAtLeast(0f)

        canvas.save()
        canvas.translate(x + jx, y + jy)
        canvas.rotate(Math.toDegrees((tilt + spin).toDouble()).toFloat())
        canvas.scale(sx * near, sy * near)
        canvas.translate(-puppet.w / 2f, -puppet.h / 2f)
        val headAt = puppet.pieces.getOrNull(headIdx)
        val pin = 7f
        brassEdge.strokeWidth = 2f
        for (i in 0 until n) {
            val p = puppet.pieces[i]
            val bmp = bitmaps[i] ?: continue
            canvas.save()
            if (p.parent == "head" && headAt != null) rotateAbout(canvas, headAt.px.toFloat(), headAt.py.toFloat(), ang[headIdx])
            if (p.name != "body") rotateAbout(canvas, p.px.toFloat(), p.py.toFloat(), ang[i])
            canvas.drawBitmap(bmp, p.left.toFloat(), p.top.toFloat(), bmpPaint)
            if (p.name != "body") {                                     // the brass paper fastener
                canvas.drawCircle(p.px.toFloat(), p.py.toFloat(), pin, brass)
                canvas.drawCircle(p.px.toFloat(), p.py.toFloat(), pin, brassEdge)
                canvas.drawCircle(p.px - 2f, p.py - 2f, 2.2f, brassShine)
            }
            canvas.restore()
        }
        if (lt in 0.2f..0.9f) {                                        // the tongue, pressed against the glass
            val sweep = sin((lt - 0.2f) * 28f)
            canvas.save()
            puppet.pieces.getOrNull(headIdx)?.let { rotateAbout(canvas, it.px.toFloat(), it.py.toFloat(), ang[headIdx]) }   // moves with the head
            canvas.translate(puppet.mouthX, puppet.mouthY)
            canvas.rotate(-30f + sweep * 30f)                         // hangs forward, out of the mouth, and swipes
            canvas.drawRoundRect(-16f, -6f, 16f, 70f, 16f, 16f, tongue)
            canvas.drawLine(0f, 4f, 0f, 55f, tongueLine)
            canvas.restore()
        }
        canvas.restore()

        for (m in marks) drawMark(canvas, m, now)
        drawMood(canvas, now)
        postInvalidateOnAnimation()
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
        if (!m.crack) {                    // a wet smear that dries up
            slobber.strokeWidth = dp(7f) * sizeScale
            slobber.color = Color.argb((110 * a).toInt(), 200, 230, 255)
            val r = Math.toRadians(m.angle.toDouble())
            val dx = (cos(r) * m.len).toFloat(); val dy = (sin(r) * m.len).toFloat()
            canvas.drawLine(m.x - dx, m.y - dy, m.x + dx, m.y + dy, slobber)
            slobber.strokeWidth = dp(2f); slobber.color = Color.argb((160 * a).toInt(), 255, 255, 255)
            canvas.drawLine(m.x - dx * 0.5f, m.y - dy * 0.5f - dp(1.5f), m.x + dx * 0.3f, m.y + dy * 0.3f - dp(1.5f), slobber)
        } else {                           // a cracked-glass star
            crackPaint.color = Color.argb((220 * a).toInt(), 255, 255, 255); crackPaint.strokeWidth = dp(1.6f)
            val rnd = java.util.Random(m.born)
            for (i in 0 until 9) {
                var px = m.x; var py = m.y
                var dir = m.angle + i * 40f + rnd.nextFloat() * 20f
                for (seg in 0 until 4) {
                    val l = m.len * (0.2f + rnd.nextFloat() * 0.25f)
                    val r = Math.toRadians(dir.toDouble())
                    val nx = px + (cos(r) * l).toFloat(); val ny = py + (sin(r) * l).toFloat()
                    canvas.drawLine(px, py, nx, ny, crackPaint)
                    px = nx; py = ny; dir += rnd.nextFloat() * 50f - 25f
                }
            }
            crackPaint.strokeWidth = dp(1f)
            canvas.drawCircle(m.x, m.y, m.len * 0.35f, crackPaint)
        }
    }

    /** Where the mouth is on screen right now. */
    private fun mouthOnScreen(): Pair<Float, Float> {
        val m = Matrix()
        m.postTranslate(-puppet.w / 2f, -puppet.h / 2f)
        m.postScale(unit * facing, unit)
        m.postRotate(Math.toDegrees((tilt + spin).toDouble()).toFloat())
        m.postTranslate(x, y)
        val pt = floatArrayOf(puppet.mouthX, puppet.mouthY); m.mapPoints(pt)
        return pt[0] to pt[1]
    }

    private fun rotateAbout(c: Canvas, px: Float, py: Float, a: Float) {
        c.translate(px, py); c.rotate(Math.toDegrees(a.toDouble()).toFloat()); c.translate(-px, -py)
    }

    /** "!", "z Z", stars, notes, "HA": drawn upright beside the head. */
    private fun drawMood(canvas: Canvas, now: Long) {
        val head = puppet.pieces.getOrNull(headIdx) ?: return
        // head centre, through the body transform
        val m = Matrix()
        m.postTranslate(-puppet.w / 2f, -puppet.h / 2f)
        m.postScale(unit * facing, unit)
        m.postRotate(Math.toDegrees((tilt + spin).toDouble()).toFloat())
        m.postTranslate(x, y)
        val pt = floatArrayOf(head.left + head.w * 0.6f, head.top + head.h * 0.25f)
        m.mapPoints(pt)
        val hx = pt[0]; val hy = pt[1]
        val t = (now - moodStart) / 1000f
        fun glyph(s: String, gx: Float, gy: Float, size: Float, color: Int, alpha: Float = 1f) {
            textPaint.textSize = dp(size); strokePaint.textSize = dp(size); strokePaint.strokeWidth = dp(size) * 0.12f
            textPaint.color = color; textPaint.alpha = (255 * alpha).toInt().coerceIn(0, 255)
            strokePaint.alpha = (200 * alpha).toInt().coerceIn(0, 255)
            canvas.drawText(s, gx, gy, strokePaint); canvas.drawText(s, gx, gy, textPaint)
        }
        val up = dp(34f) * sizeScale
        when (mood) {
            Mood.STARTLED -> glyph("!", hx + dp(14f), hy - up * (0.8f + min(0.4f, t)), 30f, Color.rgb(255, 80, 60))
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
            Mood.IDLE, Mood.LICK -> {}
        }
    }
}
