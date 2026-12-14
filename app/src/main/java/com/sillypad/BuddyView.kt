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
import kotlin.math.sin
import kotlin.math.sqrt

/** How long after drifting off before the head pops up asking for help (ms). */
private const val PEEK_DELAY = 1800L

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
    private val unit get() = dp(96f) * sizeScale / puppet.h           // screen px per character px
    /** Rough size of the body, for bumping into things. */
    val radius get() = puppet.h * unit * 0.42f

    // Body physics (screen pixels, centre of the character)
    var px = -1f; private set
    var py = -1f; private set
    private var vx = 0f; private var vy = 0f
    private var prevVx = 0f; private var prevVy = 0f
    private var tilt = 0f                    // body angle, follows "down"
    private var spin = 0f; private var spinVel = 0f     // extra tumbling on top of that
    private var facing = 1f                  // 1 = facing right (as drawn), -1 = left
    private var onGround = false
    private val gx get() = world.gx
    private val gy get() = world.gy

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
    }

    /** The other pet farted right next to them. */
    fun smelled() {
        activity(); brain.on(BuddyEvent.BULLIED)
        setMood(Mood.STARTLED, 900); hop(dp(300f)); vx += -facing * dp(300f); say(BuddySound.STARTLED, force = true)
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
        hop(dp(380f)); kickAll(6f)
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
                if (!grabbed && grabCandidate && hypot(e.x - grabX, e.y - grabY) > dp(12f) &&
                    e.eventTime - e.downTime > 160 && zoneAt(e.x, e.y) == null) beginGrab()   // dragged off the body quickly: grab too
                grabX = e.x; grabY = e.y
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(startGrab)
                grabCandidate = false
                if (grabbed) {
                    grabbed = false
                    val speed = hypot(vx, vy)
                    val cap = dp(4500f); if (speed > cap) { vx *= cap / speed; vy *= cap / speed }
                    spinVel += vx / dp(300f)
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
        if (level > 0.6f && bassLevel <= 0.6f && now - lastBassHop > 350 && onGround && mood != Mood.SLEEP && !grabbed) {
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

    /** The phone was shaken. */
    fun shaken() {
        if (mood == Mood.DIZZY || grabbed) return
        activity(); brain.on(BuddyEvent.SHAKE); setMood(Mood.DIZZY, 2600); spinVel += 18f * (if (Math.random() < 0.5) 1 else -1); kickAll(14f)
        say(BuddySound.DIZZY, force = true)
    }

    /**
     * Someone is mashing a button on the [side] of the screen (-1 left, 1 right): they get fed up,
     * charge at that side and head-butt it.
     */
    fun mashed(side: Int) {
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
        setMood(Mood.DIZZY, 2000)
        say(BuddySound.BONK, force = true)
        postDelayed({ say(BuddySound.DIZZY, force = true) }, 500)
    }

    /** A friendly nuzzle with the other pet. */
    fun nuzzled() { activity(); brain.on(BuddyEvent.PLAYED); setMood(Mood.ENJOY, 1500); say(BuddySound.PURR); goalX = Float.NaN }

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

    private fun friend(): BuddyView? = world.pets.firstOrNull { it !== this && it.isAttachedToWindow }

    /** Act on the brain's decision. */
    private fun act(a: BuddyAct, now: Long) {
        goalAct = a; goalX = Float.NaN
        when (a) {
            BuddyAct.REST -> {}
            BuddyAct.WANDER -> { goalX = (0.1f + 0.8f * Math.random().toFloat()) * width; goalY = (0.1f + 0.8f * Math.random().toFloat()) * height; goalUntil = now + 6000 }
            BuddyAct.FOLLOW -> { goalX = lastTouchX; goalY = lastTouchY; goalUntil = now + 5000 }
            BuddyAct.INVESTIGATE -> { goalX = lastTouchX; goalY = lastTouchY; goalUntil = now + 5000 }
            BuddyAct.CHASE_BALL -> world.ball()?.let { goalX = it.x; goalY = it.y; goalUntil = now + 7000 }
            BuddyAct.EAT -> world.treats().minByOrNull { hypot(it.x - px, it.y - py) }?.let { goalX = it.x; goalY = it.y; goalUntil = now + 8000 }
            BuddyAct.PLAY_FRIEND -> friend()?.let { goalX = it.px; goalY = it.py; goalUntil = now + 6000 }
            BuddyAct.LICK -> { setMood(Mood.LICK, 1700); say(BuddySound.SLURP, force = true) }
            BuddyAct.LOOK -> setMood(Mood.LOOK, 2200)
            BuddyAct.NAP -> if (now - lastActivity > 8000) setMood(Mood.SLEEP, Long.MAX_VALUE / 4)
            BuddyAct.SULK -> sulk()
            BuddyAct.DANCE -> setMood(Mood.DANCE, 4000)
            BuddyAct.SHOW_OFF -> {                                   // a backflip!
                setMood(Mood.CHEER, 1200); hop(dp(560f)); spinVel += 15f * facing; kickAll(10f)
                say(BuddySound.CHEER)
            }
            BuddyAct.SCRATCH -> setMood(Mood.SCRATCH, 1700)
            BuddyAct.ZOOMIES -> { setMood(Mood.ZOOMIES, 3400); zoomDir = if (px < width / 2f) 1f else -1f; say(BuddySound.LAUGH) }
            BuddyAct.ROLL -> if (onGround) { setMood(Mood.ROLL, 1300); spinVel = 7f * facing; hop(dp(150f)) }
            BuddyAct.SNIFF -> setMood(Mood.SNIFF, 2300)
            BuddyAct.STRETCH -> setMood(Mood.STRETCH, 1900)
            BuddyAct.YAWN -> { setMood(Mood.YAWN, 1600); say(BuddySound.YAWN, force = true) }
        }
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
            BuddyAct.PLAY_FRIEND -> if (!goalX.isNaN()) friend()?.let { goalX = it.px; goalY = it.py } ?: run { goalX = Float.NaN }
            else -> {}
        }
        if (goalX.isNaN()) return
        if (now > goalUntil || (mood != Mood.IDLE && mood != Mood.LOOK) || held) { goalX = Float.NaN; return }
        val g = hypot(gx, gy)
        val dx = goalX - px; val dy = goalY - py
        val fast = (if (goalAct == BuddyAct.CHASE_BALL || goalAct == BuddyAct.EAT) 1.5f else 1f) * brain.personality.speed
        val near = if (goalAct == BuddyAct.PLAY_FRIEND) radius * 1.8f else dp(26f)
        if (g < 3f) {                                                     // floating: swim straight there
            val d = hypot(dx, dy)
            if (d < near) { arrived(now); return }
            vx += dx / d * dp(400f) * fast * dt; vy += dy / d * dp(400f) * fast * dt
            if (abs(dx) > dp(10f)) facing = if (dx > 0) 1f else -1f
            return
        }
        val tx = gy / g; val ty = -gx / g                                  // along the floor
        val along = dx * tx + dy * ty
        if (abs(along) < near) { arrived(now); return }
        val dir = if (along > 0) 1f else -1f
        if (abs(tx) > 0.3f) facing = if (dir * tx > 0) 1f else -1f
        if (!onGround) return
        if (brain.personality.hops) {
            if (now > nextStep) {
                nextStep = now + (420 / fast).toLong()
                vx += tx * dir * dp(240f) * fast; vy += ty * dir * dp(240f) * fast; hop(dp(200f)); kickAll(3f)
            }
        } else { vx += tx * dir * dp(1100f) * fast * dt; vy += ty * dir * dp(1100f) * fast * dt }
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
        if (mood != Mood.IDLE && mood != Mood.SLEEP && mood != Mood.HELD && now > moodUntil) {
            if (mood == Mood.YAWN && brain.sleepy) setMood(Mood.SLEEP, Long.MAX_VALUE / 4) else mood = Mood.IDLE
        }
        // The brain: needs drift with time, and every couple of seconds it decides what to do next.
        brain.tick(dt, asleep = mood == Mood.SLEEP, busy = now - lastActivity < 3000, bass = bassLevel)
        if (mood == Mood.SLEEP && brain.energy >= 1f && now - moodStart > 30_000) {            // slept enough: up again
            setMood(Mood.STRETCH, 1500); say(BuddySound.YAWN, force = true)
        }
        if (mood == Mood.IDLE && now - lastActivity > 120_000) setMood(Mood.SLEEP, Long.MAX_VALUE / 4)
        // A treat dropped or the ball thrown: they notice straight away.
        val treatNow = world.treats().isNotEmpty(); val ballNow = world.ball() != null
        if (mood == Mood.IDLE && goalX.isNaN() && !held && (now > nextThink || (treatNow && goalAct != BuddyAct.EAT && now - lastFrameThink > 600))) {
            lastFrameThink = now
            nextThink = now + 1600 + (Math.random() * 2200).toLong()
            // In Pet World a finger on the glass is the most interesting thing there is: they come and see.
            if (world.playground && fingers.isNotEmpty() && fingers.values.none { it.onBuddy } && Math.random() < 0.45)
                act(if (Math.random() < 0.6) BuddyAct.FOLLOW else BuddyAct.INVESTIGATE, now)
            else act(brain.choose(BuddyContext(fingerNear = fingers.isNotEmpty() || now - lastTouchAt < 2500,
                tapRecent = now - lastTouchAt < 6000, bass = bassLevel, ball = ballNow, treat = treatNow,
                friend = friend() != null)), now)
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
        marks.removeAll { now - it.born > (if (it.crack) 6000 else if (it.cloud) 2200 else 4500) }
        if (mood == Mood.SLEEP && now > nextSnore) { nextSnore = now + 4200; if (now - moodStart > 1000) say(BuddySound.SNORE, force = true) }

        val w = width.toFloat(); val h = height.toFloat()
        if (w <= 0 || h <= 0) return
        val hw = puppet.w * unit * 0.4f; val hh = puppet.h * unit * 0.4f
        if (away) {
            if (!canDrift) comeBack()                               // floaty turned off: straight back
            return
        }
        if (canDrift && !drifting && !grabbed && mood != Mood.SLEEP) {
            if (nextDrift == 0L) nextDrift = now + 20_000 + (Math.random() * 25_000).toLong()
            if (now > nextDrift) { drifting = true; vx += (if (Math.random() < 0.5) -1 else 1) * dp(120f); say(BuddySound.STARTLED) }
        }
        if (!canDrift) { drifting = false; nextDrift = 0L }
        if (px < 0) {                                                 // arrive: each pet drops in from its own side
            px = w * (if (who == BUDDY_LARRY) 0.3f else 0.7f); py = h * 0.25f
        }

        // Gravity: ~1 g pulls 1 screen height in about half a second.
        val k = dp(230f)
        prevVx = vx; prevVy = vy
        val isCharging = mood == Mood.CHARGE && now - moodStart in 350..1100
        if (grabbed) {                                                // follows the finger, dangling
            val tx = grabX + grabOffX; val ty = grabY + grabOffY
            val nx = px + (tx - px) * min(1f, 22f * dt); val ny = py + (ty - py) * min(1f, 22f * dt)
            vx = (nx - px) / dt; vy = (ny - py) / dt
            spinVel += (-vx / dp(900f) - spin * 6f - spinVel * 3f) * dt * 10f
        } else {
            if (isCharging) vx += (chargeSide * dp(1900f) - vx) * min(1f, 10f * dt).also { facing = chargeSide }
            if (mood == Mood.ZOOMIES) {                                // tear back and forth
                if (px < w * 0.15f) zoomDir = 1f else if (px > w * 0.85f) zoomDir = -1f
                facing = zoomDir
                if (onGround) vx += (zoomDir * dp(900f) * brain.personality.speed - vx) * min(1f, 6f * dt)
                if (onGround && brain.personality.hops && now > nextStep) { nextStep = now + 300; hop(dp(220f)) }
            }
            if (mood == Mood.SNIFF && onGround) vx += facing * dp(120f) * dt
            vx += gx * k * dt * (if (isCharging) 0.2f else 1f); vy += gy * k * dt
            if (stickX != 0f || stickY != 0f) {
                vx += stickX * dp(900f) * dt; vy += stickY * dp(500f) * dt
                if (!isCharging) facing = if (stickX > 0.3f) 1f else if (stickX < -0.3f) -1f else facing
            }
            walk(now, dt)
            val drag = exp((if (fingers.values.any { it.onBuddy }) -9f else if (world.floaty) -0.3f else -0.8f) * dt); vx *= drag; vy *= drag
            if (world.floaty && !onGround) {                         // bob about, gently
                vy += sin(now / 700f + who) * dp(30f) * dt; spinVel += sin(now / 1300f + who * 2) * 0.4f * dt
            }
        }
        px += vx * dt; py += vy * dt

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
                val gn = gx * -nx + gy * -ny
                if (gn > 3f) onGround = true
                val f = exp(-5f * dt); vx = vx * (1 - abs(tx)) + vx * abs(tx) * f; vy = vy * (1 - abs(ty)) + vy * abs(ty) * f
            } else if (gx * -nx + gy * -ny > 3f) onGround = true
        }
        val floor = h - world.floorInset
        if (drifting) {                                              // no walls: off they go
            if (px < -hw * 2 || px > w + hw * 2 || py < -hh * 2 || py > h + hh * 2) startAway(now, w, h)
        } else if (!grabbed) { wall(px - hw, 1f, 0f); wall(w - hw - px, -1f, 0f); wall(py - hh, 0f, 1f); wall(floor - hh - py, 0f, -1f) }
        else { px = px.coerceIn(hw * 0.5f, w - hw * 0.5f); py = py.coerceIn(hh * 0.5f, floor - hh * 0.5f) }
        if (mood == Mood.CHARGE && impact > dp(500f) && now - moodStart > 300) {   // the head-butt lands on the wall
            lastBonk = now; squash = 0.35f; kickAll(20f)
            val (_, my) = onScreen(puppet.mouthX, puppet.mouthY)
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

        bumpPets(now)
        playWithToys(now, dt)

        // Face the way they're moving; stand with feet towards "down".
        if (mood != Mood.ZOOMIES && mood != Mood.CHARGE && mood != Mood.SULK && !grabbed) {
            if (vx > dp(60f)) facing = 1f else if (vx < -dp(60f)) facing = -1f
        }
        val g = hypot(gx, gy)
        val target = if (g > 3f) atan2(-gx, gy) else tilt
        tilt += wrap(target - tilt) * min(1f, 6f * dt)
        // Tumbling springs back upright once they land (the short way round).
        spin = wrap(spin)
        if (mood == Mood.ROLL) spinVel = 7f * facing
        else if (!grabbed) spinVel += (-spin * (if (onGround) 40f else 6f) - spinVel * (if (onGround) 8f else 1.5f)) * dt
        spin += spinVel * dt
        if (mood == Mood.DIZZY) spin += 9f * dt * sin((now - moodStart) / 300f)

        // Pieces: springy joints pushed around by the body's acceleration (things lag and flop),
        // plus whatever the mood wants them to do.
        val ax = (vx - prevVx) / dt; val ay = (vy - prevVy) / dt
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
            if (o === this || o.who < who || o.px < 0) continue           // each pair once
            val dx = o.px - px; val dy = o.py - py
            val d = hypot(dx, dy); val minD = (radius + o.radius) * 0.95f
            if (d >= minD || d < 0.01f) continue
            val nx = dx / d; val ny = dy / d
            val push = (minD - d) / 2f
            if (!grabbed) { px -= nx * push; py -= ny * push }
            if (!o.grabbed) { o.px += nx * push; o.py += ny * push }
            val rel = (o.vx - vx) * nx + (o.vy - vy) * ny
            if (rel < 0) {                                             // coming together
                val j = -rel * 0.65f
                vx -= nx * j; vy -= ny * j; o.vx += nx * j; o.vy += ny * j
                when {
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
        if (grabbed || mood == Mood.SLEEP) return
        for (t in world.toys) {
            if (!t.alive || t.held) continue
            val d = hypot(t.x - px, t.y - py)
            if (d > radius * 0.85f + t.r) continue
            if (t.kind == Toy.BALL) {
                val dir = if (t.x > px) 1f else -1f
                val power = if (charging) 2.2f else 1f
                t.vx = dir * dp(650f + (Math.random() * 400).toFloat()) * power + vx * 0.4f
                t.vy = -dp(350f + (Math.random() * 300).toFloat()) * power
                if (now - lastSound > 500) say(BuddySound.BOING)
                kickAll(5f); brain.on(BuddyEvent.PLAYED)
                if (goalAct == BuddyAct.CHASE_BALL && Math.random() < 0.3) { setMood(Mood.HAPPY, 600) }
            } else if (mood != Mood.EAT) {
                t.alive = false
                setMood(Mood.EAT, 1700); say(BuddySound.MUNCH, force = true)
                brain.on(BuddyEvent.FED); goalX = Float.NaN
                // the other pet wanted that
                friend()?.let { f -> if (f.goalAct == BuddyAct.EAT && world.treats().isEmpty() && Math.random() < 0.5) f.postDelayed({ f.sulk() }, 400) }
            }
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
        }
    }

    // ------------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        val dt = if (lastFrame == 0L) 0.016f else ((now - lastFrame) / 1000f).coerceIn(0.001f, 0.05f)
        lastFrame = now
        step(dt)
        if (away) { drawPeek(canvas, now); postInvalidateOnAnimation(); return }
        if (px < 0) { postInvalidateOnAnimation(); return }

        val u = unit
        val breathe = if (mood == Mood.SLEEP) 0.03f * sin(now / 700f) else 0.012f * sin(now / 450f)
        val t = (now - moodStart) / 1000f
        // stretching: long and low, then back
        val stretch = if (mood == Mood.STRETCH) 0.14f * sin(PI.toFloat() * min(1f, t / 1.9f)) else 0f
        val sx = u * (1 + squash * 0.6f + bassLevel * 0.06f + stretch) * facing
        val sy = u * (1 - squash + breathe + bassLevel * 0.06f - stretch * 0.8f)
        var jx = 0f; var jy = 0f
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
            val g = hypot(gx, gy).coerceAtLeast(0.1f)
            canvas.save(); canvas.translate(px + gx / g * puppet.h * u * 0.4f, py + gy / g * puppet.h * u * 0.4f)
            canvas.rotate(Math.toDegrees(atan2(-gx, gy).toDouble()).toFloat())
            canvas.drawOval(-puppet.w * u * 0.35f, -dp(4f), puppet.w * u * 0.35f, dp(4f), shadow)
            canvas.restore()
        }

        canvas.save()
        canvas.translate(px + jx, py + jy)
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
        val tongueOut = lt in 0.2f..0.9f || (mood == Mood.EAT && sin(t * 16f) > 0.3f) || (mood == Mood.YAWN && t in 0.3f..1.2f)
        if (tongueOut) {                                               // the tongue, licking the glass / eating / yawning
            val sweep = if (lt >= 0) sin((lt - 0.2f) * 28f) else 0f
            canvas.save()
            puppet.pieces.getOrNull(headIdx)?.let { rotateAbout(canvas, it.px.toFloat(), it.py.toFloat(), ang[headIdx]) }   // moves with the head
            canvas.translate(puppet.mouthX, puppet.mouthY)
            canvas.rotate(-30f + sweep * 30f)                         // hangs forward, out of the mouth, and swipes
            val len = if (lt >= 0) 70f else 40f
            canvas.drawRoundRect(-16f, -6f, 16f, len, 16f, 16f, tongue)
            canvas.drawLine(0f, 4f, 0f, len - 15f, tongueLine)
            canvas.restore()
        }
        canvas.restore()

        for (m in marks) drawMark(canvas, m, now)
        drawMood(canvas, now)
        postInvalidateOnAnimation()
    }

    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.BLACK }
    private val bubble = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(255, 250, 220) }
    private val bubbleEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(60, 50, 30); style = Paint.Style.STROKE }
    private val bubbleText = android.text.TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(40, 32, 20) }
    private var peekSaid = false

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
        val layout = android.text.StaticLayout.Builder.obtain(peekLine, 0, peekLine.length, bubbleText, bw - dp(20f).toInt()).build()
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
        val tail = android.graphics.Path().apply { moveTo(tx - dp(8f), ty - 1); lineTo(tx + dp(8f), ty - 1); lineTo(hx.coerceIn(tx - dp(30f), tx + dp(30f)), ty + dp(14f)); close() }
        c.drawPath(tail, bubble)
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
            Mood.EAT -> { val ph = (t * 1.5f) % 1f; glyph("nom", hx + dp(18f) * facing, hy - up * 0.4f - ph * dp(24f), 13f, Color.rgb(255, 230, 160), 1f - ph) }
            Mood.YAWN -> glyph("~", hx + dp(18f) * facing, hy - up * 0.6f, 22f, Color.rgb(210, 210, 240), 0.8f)
            Mood.SNIFF -> if ((t * 3).toInt() % 2 == 0) glyph("sniff", hx + dp(22f) * facing, hy, 11f, Color.rgb(220, 220, 220), 0.8f)
            Mood.SCRATCH -> glyph("scritch", hx - dp(10f) * facing, hy + up * 0.9f, 11f, Color.rgb(230, 220, 200), 0.8f)
            Mood.ZOOMIES -> glyph("!!", hx + dp(10f) * facing, hy - up * 0.6f, 16f, Color.rgb(255, 220, 90))
            Mood.HELD -> if (t < 1.2f) glyph(if (brain.grumpy) "hey!" else "!?", hx + dp(14f), hy - up * 0.7f, 16f, Color.WHITE)
            Mood.IDLE, Mood.LICK, Mood.ROLL, Mood.STRETCH -> {}
        }
    }
}
