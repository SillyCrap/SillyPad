package com.sillypad

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.Matrix
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import android.view.TextureView
import com.google.android.filament.Camera
import com.google.android.filament.Engine
import com.google.android.filament.EntityManager
import com.google.android.filament.Filament
import com.google.android.filament.IndirectLight
import com.google.android.filament.LightManager
import com.google.android.filament.Renderer
import com.google.android.filament.Scene
import com.google.android.filament.SwapChain
import com.google.android.filament.View
import com.google.android.filament.Viewport
import com.google.android.filament.android.UiHelper
import com.google.android.filament.gltfio.Animator
import com.google.android.filament.gltfio.AssetLoader
import com.google.android.filament.gltfio.FilamentAsset
import com.google.android.filament.gltfio.Gltfio
import com.google.android.filament.gltfio.ResourceLoader
import com.google.android.filament.gltfio.UbershaderProvider
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Pet World in 3D: draws the pets as animated 3D models (Filament) on a see-through layer.
 * The pets themselves (BuddyView) keep doing all the physics, thinking and reacting; this view
 * just reads where each one is, which way it faces and what it's doing, picks the matching
 * animation (cross-fading between them), and swings the loose parts (bell, scarf, bags, tongue,
 * mug) with springs driven by how the body moves.
 */
@SuppressLint("ViewConstructor")
class Pet3DView(ctx: Context, private val world: PetWorld, private val onHealthy: () -> Unit = {}) : TextureView(ctx), Choreographer.FrameCallback {

    companion object {
        private const val TAG = "Pet3DView"
        private var loaded: Boolean? = null

        /** Loads the 3D engine once. False if this phone can't run it (then Pet World stays 2D). */
        fun available(): Boolean {
            loaded?.let { return it }
            loaded = runCatching { Filament.init(); Gltfio.init(); true }
                .onFailure { Log.w(TAG, "3D not available: $it") }.getOrDefault(false)
            return loaded!!
        }

        private val FILES = mapOf(BUDDY_STIFFLES to "pets/stiffles.glb", BUDDY_LARRY to "pets/larry.glb")

        /** Clips that play once and hold their last frame, rather than loop. */
        private val ONCE = setOf("startled", "hop", "sneeze", "spit", "jab", "hook")
        /** How far the jaw swings up from the sculpted (wide open) mouth to close it, per pet (degrees). */
        private val CLOSE = mapOf(BUDDY_STIFFLES to 38f, BUDDY_LARRY to 22f)
        /** How far Stiffles' lids (shells round his big eyes) turn from where they rest to shut (degrees, from the rig). */
        private val LID_CLOSED = mapOf(BUDDY_STIFFLES to 169f)
        /** Larry's deep-set eyes have curtains instead: grown from nothing (open) to full (shut), only for blinks and
         *  sleep. In between he just stares from under his own heavy lids (a half curtain would show). */
        private val LID_CURTAIN = setOf(BUDDY_LARRY)
        private const val BROW_TILT = 22f                       // degrees, at browTilt 1
        private const val BROW_RAISE = 0.035f                   // model units, at raise 1
        /** How open the mouth is in each clip (0 closed .. 1 as sculpted); anything else rests closed. */
        private val OPEN = mapOf(
            "laugh" to 1.2f, "startled" to 1.25f, "yawn" to 1.3f, "sneeze" to 1.15f, "spit" to 1f, "brace" to 1.1f, "held" to 1f,
            "run" to 0.9f, "headbutt" to 0.7f, "air" to 0.6f, "leap" to 0.7f, "rear" to 0.7f, "tailchase" to 0.6f,
            "happy" to 0.5f, "dance" to 0.5f, "playbow" to 0.5f, "wave" to 0.4f, "dizzy" to 0.5f, "eat" to 0.35f,
            "scoot" to 0.4f, "crouch" to 0.2f, "shake" to 0.3f, "box" to 0.15f, "jab" to 0.6f, "hook" to 0.6f,
        )
        /** Played by where the pet is in its jump (take-off, top, landing), not by the clock. */
        private val BY_JUMP = setOf("air", "leap")
        /** How long (s) to blend into or out of a clip that's a big change of pose (the rest take 0.22 s). */
        private val SLOW_BLEND = mapOf("sit" to 0.75f, "sleep" to 0.9f, "playbow" to 0.45f, "scoot" to 0.5f,
            "groom" to 0.45f, "eat" to 0.4f, "box" to 0.35f, "rear" to 0.4f, "scratch" to 0.4f)
        /** Clips with a way in: played once, then they loop from this far through (rear: up, then paddling). */
        private val HOLD_FROM = mapOf("rear" to 0.5f)
        /** How fast a planted hoof moves back in each gait (model units/s, measured by store/rig_pets.py):
         *  walk and run play at the speed that matches how fast the pet is really going, so hooves don't skate.
         *  The head-down charge uses the run's legs. */
        private val GROUND_SPEED = mapOf(
            BUDDY_STIFFLES to mapOf("walk" to 0.50f, "sniff" to 0.15f, "run" to 1.74f, "headbutt" to 1.74f),
            BUDDY_LARRY to mapOf("walk" to 0.64f, "sniff" to 0.19f, "run" to 2.77f, "headbutt" to 2.77f, "scoot" to 0.81f),
        )
    }

    /**
     * A loose part: a damped pendulum (swings about two axes, [hz] times a second, settling at rate [zeta]).
     * [hang]: how much it hangs towards the real "down" whatever the head or tail is doing (1: the bell, the mug,
     * the scarf; partly: the floppy tongue). [wag]: a tail, wagging with the mood. [mouth]: swings as the jaw moves.
     */
    private class Jiggle(val entity: Int, hz: Float, zeta: Float, val limit: Float, val gain: Float, val hang: Float,
                         val flutter: Float = 0f, val bounce: Boolean = false, val wag: Boolean = false, val mouth: Float = 0f) {
        val k = (2 * Math.PI.toFloat() * hz).let { it * it }
        val c = 2 * zeta * 2 * Math.PI.toFloat() * hz
        var a = 0f; var b = 0f; var va = 0f; var vb = 0f        // degrees, degrees/s
    }

    /** A damped spring for one bend of the spine (degrees). */
    private class Spring(hz: Float, zeta: Float) {
        val k = (2 * Math.PI.toFloat() * hz).let { it * it }
        val c = 2 * zeta * 2 * Math.PI.toFloat() * hz
        var x = 0f; var v = 0f
        fun step(target: Float, dt: Float, limit: Float) { v += (k * (target - x) - c * v) * dt; x = (x + v * dt).coerceIn(-limit, limit) }
    }

    /**
     * The soft body: the spine bends with what happens to it (sags and bounces on landing, the head lags when
     * they set off, the back curves into a turn, a bump makes them wobble), and the legs go floppy (ragdoll)
     * when they're held up or flying. Bone names and bend directions come from store/rig_pets.py
     * (both pets: +X on the chest lowers the front, -X on the hips lowers the rear, +X on the neck lowers the head).
     */
    private class Soft(val chest: Int, val hips: Int, val neck: Int, val head: Int, val legs: IntArray) {
        val chestX = Spring(3.2f, 0.28f); val hipsX = Spring(3.2f, 0.28f)
        val neckX = Spring(2.6f, 0.25f); val headX = Spring(3.0f, 0.3f)
        val chestZ = Spring(2.4f, 0.35f); val hipsZ = Spring(2.4f, 0.35f)
        var rag = 0f
        val legDir = FloatArray(12)
    }

    /** lid_L, lid_R, brow_L, brow_R and their rest transforms (local, 16 floats each). */
    private class Face(val entities: IntArray, val rest: FloatArray)

    private class Model(val asset: FilamentAsset, val animator: Animator, val clips: Map<String, Int>, val jiggles: List<Jiggle>,
                        val jaw: Int, val centre: FloatArray, val half: FloatArray, val soft: Soft) {
        var lastTurn = 0f
        var ax = 0f; var ay = 0f                     // the body's acceleration, smoothed (raw is spiky frame to frame)
        var open = 0f                                // how open the mouth is (eased)
        var gloves = IntArray(0); var glovesOn = true
        var face: Face? = null                        // eyelids and brows (models from 2.3.1 on)
        var eyes = IntArray(0)                        // eye_L, eye_R: eyeballs that turn (Stiffles)
        val look = floatArrayOf(0f, 0f, 1f); var lookW = 0f     // where they look (view space), eased
        var lastMouth = 0f
        var inScene = false
        var clip = -1; var time = 0f
        var prevClip = -1; var prevTime = 0f; var fade = 1f; var fadeTime = 0.22f
        var clipName = ""
    }

    private val engine = Engine.create()
    private val renderer = engine.createRenderer()
    private val scene: Scene = engine.createScene()
    private val view: View = engine.createView()
    private val camera: Camera = engine.createCamera(EntityManager.get().create())
    private val ui = UiHelper(UiHelper.ContextErrorPolicy.DONT_CHECK)
    private var swapChain: SwapChain? = null
    private val loader = AssetLoader(engine, UbershaderProvider(engine), EntityManager.get())
    private val resources = ResourceLoader(engine)
    private val models = HashMap<Int, Model>()
    private val lights = IntArray(2)
    private var ambient: IndirectLight? = null
    private var lastDayTint = 0

    /** Day and night: the sun's colour and strength and the soft all-round light follow Pet World's clock. */
    private fun dayLight() {
        val day = DayCycle.look()
        if (day.tint == lastDayTint) return
        lastDayTint = day.tint
        val r = ((day.tint shr 16) and 0xFF) / 255f; val g = ((day.tint shr 8) and 0xFF) / 255f; val b = (day.tint and 0xFF) / 255f
        val lm = engine.lightManager
        lm.getInstance(lights[0]).takeIf { it != 0 }?.let { lm.setColor(it, r, g * 0.97f, b * 0.9f); lm.setIntensity(it, 95_000f * day.light) }
        lm.getInstance(lights[1]).takeIf { it != 0 }?.let { lm.setColor(it, r * 0.85f, g * 0.9f, b); lm.setIntensity(it, 30_000f * (0.5f + 0.5f * day.light)) }
        ambient?.intensity = 32_000f * (0.45f + 0.55f * day.light)
    }
    private var lastFrame = 0L
    private val m = FloatArray(16)
    private val tmp = FloatArray(16)
    private var running = false
    private var framesDrawn = 0                                 // after a few seconds of frames, 3D works on this phone

    init {
        isOpaque = false
        view.scene = scene
        view.camera = camera
        view.blendMode = View.BlendMode.TRANSLUCENT                 // see the meadow through it
        renderer.clearOptions = renderer.clearOptions.apply { clear = true; clearColor = doubleArrayOf(0.0, 0.0, 0.0, 0.0) }
        // Soft all-round light, a warm sun from the upper left, a cool fill from the front right.
        scene.indirectLight = IndirectLight.Builder().irradiance(1, floatArrayOf(0.85f, 0.9f, 1f)).intensity(32_000f).build(engine).also { ambient = it }
        lights[0] = EntityManager.get().create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL).color(1f, 0.95f, 0.86f).intensity(95_000f)
            .direction(0.45f, -0.75f, -0.5f).castShadows(false).build(engine, lights[0])
        lights[1] = EntityManager.get().create()
        LightManager.Builder(LightManager.Type.DIRECTIONAL).color(0.8f, 0.88f, 1f).intensity(30_000f)
            .direction(-0.6f, -0.1f, -0.8f).castShadows(false).build(engine, lights[1])
        scene.addEntities(lights)
        ui.isOpaque = false
        ui.renderCallback = object : UiHelper.RendererCallback {
            override fun onNativeWindowChanged(surface: Surface) {
                swapChain?.let { engine.destroySwapChain(it) }
                swapChain = engine.createSwapChain(surface, ui.swapChainFlags)
            }
            override fun onDetachedFromSurface() {
                swapChain?.let { engine.destroySwapChain(it); engine.flushAndWait() }
                swapChain = null
            }
            override fun onResized(width: Int, height: Int) {
                view.viewport = Viewport(0, 0, width, height)
                // Screen pixels, y up, looking straight at the glass from the front.
                camera.setProjection(Camera.Projection.ORTHO, 0.0, width.toDouble(), 0.0, height.toDouble(), 1.0, 6000.0)
                camera.lookAt(0.0, 0.0, 3000.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0)
            }
        }
        ui.attachTo(this)
    }

    private fun load(who: Int): Model? = models[who] ?: runCatching {
        val bytes = context.assets.open(FILES.getValue(who)).use { it.readBytes() }
        val buf = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.nativeOrder()).put(bytes).also { it.flip() }
        val asset = loader.createAsset(buf) ?: error("couldn't read ${FILES[who]}")
        resources.loadResources(asset)
        asset.releaseSourceData()
        val animator = asset.instance.animator
        val clips = (0 until animator.animationCount).associateBy { animator.getAnimationName(it) }
        fun j(name: String, hz: Float, zeta: Float, lim: Float, gain: Float, hang: Float = 0f, flutter: Float = 0f,
              bounce: Boolean = false, wag: Boolean = false, mouth: Float = 0f) =
            asset.getFirstEntityByName(name).takeIf { it != 0 }?.let { Jiggle(it, hz, zeta, lim, gain, hang, flutter, bounce, wag, mouth) }
        val jiggles = listOfNotNull(                                // parents before children: the tongue root, then its tip
            j("bell", 1.3f, 0.06f, 55f, 1.2f, hang = 1f),
            j("mug", 1.0f, 0.07f, 60f, 1.3f, hang = 1f),
            j("scarf", 2.0f, 0.22f, 35f, 0.9f, hang = 1f, flutter = 8f),
            // the tongue: three loose links, each floppier than the last, sagging under its own weight
            j("tongue", 2.6f, 0.12f, 30f, 0.8f, hang = 0.25f, flutter = 4f, mouth = 14f),
            j("tongue_2", 2.0f, 0.09f, 40f, 1.0f, hang = 0.4f, flutter = 6f, mouth = 10f),
            j("tongue_3", 1.6f, 0.07f, 50f, 1.2f, hang = 0.55f, flutter = 8f, mouth = 8f),
            j("tail", 2.4f, 0.16f, 35f, 0.9f, wag = true),
        )
        val box = asset.boundingBox
        fun e(n: String) = asset.getFirstEntityByName(n)
        val soft = Soft(e("chest"), e("hips"), e("neck"), e("head"),
            intArrayOf(e("FL_upper"), e("FL_lower"), e("FR_upper"), e("FR_lower"), e("BL_upper"), e("BL_lower"), e("BR_upper"), e("BR_lower")))
        Model(asset, animator, clips, jiggles, e("jaw"), box.center.copyOf(), box.halfExtent.copyOf(), soft).also { m ->
            // the gloves' renderables: the node itself, or its child that carries the mesh
            m.gloves = listOf("glove_L", "glove_R").flatMap { n -> asset.getEntitiesByName(n).toList() }
                .flatMap { ent -> listOf(ent) + engine.transformManager.getChildren(engine.transformManager.getInstance(ent), null).toList() }
                .filter { engine.renderableManager.hasComponent(it) }.toIntArray()
            showGloves(m, null)
            m.eyes = intArrayOf(e("eye_L"), e("eye_R")).filter { it != 0 }.toIntArray()
            val faceParts = intArrayOf(e("lid_L"), e("lid_R"), e("brow_L"), e("brow_R"))
            if (faceParts.any { it != 0 }) {
                val rest = FloatArray(64)
                val tm = engine.transformManager
                val t = FloatArray(16)
                for (k in 0 until 4) {
                    val inst = if (faceParts[k] != 0) tm.getInstance(faceParts[k]) else 0
                    if (inst != 0) tm.getTransform(inst, t) else Matrix.setIdentityM(t, 0)
                    System.arraycopy(t, 0, rest, k * 16, 16)                        // where each rests (the app turns from there)
                }
                m.face = Face(faceParts, rest)
            }
            models[who] = m
        }
    }.onFailure { Log.w(TAG, "couldn't load pet $who: $it") }.getOrNull()

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        running = true; lastFrame = 0L
        Choreographer.getInstance().postFrameCallback(this)
    }

    override fun onDetachedFromWindow() {
        running = false
        Choreographer.getInstance().removeFrameCallback(this)
        super.onDetachedFromWindow()
        release()
    }

    private var released = false
    private fun release() {
        if (released) return
        released = true
        ui.detach()
        for (md in models.values) { scene.removeEntities(md.asset.entities); loader.destroyAsset(md.asset) }
        models.clear()
        resources.destroy(); loader.destroy()
        lights.forEach { engine.destroyEntity(it); EntityManager.get().destroy(it) }
        engine.destroyRenderer(renderer); engine.destroyView(view); engine.destroyScene(scene)
        engine.destroyCameraComponent(camera.entity); EntityManager.get().destroy(camera.entity)
        swapChain?.let { engine.destroySwapChain(it) }
        engine.destroy()
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!running) return
        Choreographer.getInstance().postFrameCallback(this)
        val dt = if (lastFrame == 0L) 0.016f else ((frameTimeNanos - lastFrame) / 1e9f).coerceIn(0.001f, 0.05f)
        lastFrame = frameTimeNanos
        dayLight()
        val sc = swapChain ?: return
        if (!ui.isReadyToRender) return
        val h = height.toFloat()

        val showing = HashSet<Int>()
        for (pet in world.pets) {
            if (!pet.render3d || !pet.shown) continue
            val md = load(pet.who) ?: continue
            showing += pet.who
            if (!md.inScene) { scene.addEntities(md.asset.entities); md.inScene = true }
            animate(md, pet, dt)
            place(md, pet, h, if (pet.who == BUDDY_LARRY) -400f else 0f)
        }
        for ((who, md) in models) if (md.inScene && who !in showing) { scene.removeEntities(md.asset.entities); md.inScene = false }

        if (renderer.beginFrame(sc, frameTimeNanos)) {
            renderer.render(view)
            renderer.endFrame()
            if (showing.isNotEmpty() && ++framesDrawn == 180) onHealthy()
        }
    }

    /** Plays the clip that fits, cross-fading from the last one; then swings the loose parts. */
    private fun animate(md: Model, pet: BuddyView, dt: Float) {
        val want = md.clips[pet.anim3d] ?: md.clips["idle"] ?: return
        if (want != md.clip) {
            md.prevClip = md.clip; md.prevTime = md.time
            md.clip = want; md.time = 0f; md.fade = if (md.prevClip < 0) 1f else 0f
            // big changes of pose (sitting down, lying down, getting back up) blend slowly; quick moves stay snappy
            md.fadeTime = maxOf(SLOW_BLEND[pet.anim3d] ?: 0.22f, SLOW_BLEND[md.clipName] ?: 0.22f)
            md.clipName = pet.anim3d
        }
        val dur = md.animator.getAnimationDuration(md.clip).coerceAtLeast(0.01f)
        val once = pet.anim3d in ONCE
        md.time += dt * playbackRate(pet)
        val from = HOLD_FROM[pet.anim3d]
        val t = when {
            pet.anim3d in BY_JUMP -> pet.airPhase * (dur - 0.001f)
            once -> min(md.time, dur - 0.001f)
            from != null -> {                                            // the way in once, then loop the rest
                val f = from * dur
                if (md.time >= dur) md.time = f + (md.time - f) % (dur - f)
                md.time
            }
            else -> { md.time %= dur; md.time }                         // kept small: hours of idling stay smooth
        }
        md.animator.applyAnimation(md.clip, t)
        if (md.fade < 1f && md.prevClip >= 0) {
            md.fade = min(1f, md.fade + dt / md.fadeTime)
            md.prevTime += dt
            val pd = md.animator.getAnimationDuration(md.prevClip).coerceAtLeast(0.01f)
            md.prevTime %= pd
            val e = md.fade * md.fade * (3f - 2f * md.fade)                     // eased: settles in, no sudden start or stop
            md.animator.applyCrossFade(md.prevClip, md.prevTime, 1f - e)
        }
        showGloves(md, pet)
        talk(md, pet, dt)                                           // the jaw first: the tongue swings from where it ends up
        face(md, pet)
        soften(md, pet, dt)                                         // then the spine and floppy legs: the bell and mug hang from there
        swing(md, pet, dt)
        aim(md, pet, dt)
        md.animator.updateBoneMatrices()
    }

    /** Walk and run play at the pace that matches how fast the pet is moving (hooves don't skate). */
    private fun playbackRate(pet: BuddyView): Float {
        if (pet.windingUp) return 3f                                         // legs a blur on the spot

        val gait = pet.anim3d
        val ground = GROUND_SPEED[pet.who]?.get(gait) ?: return 1f
        val md = models[pet.who] ?: return 1f
        val pxPerUnit = pet.heightPx * 1.15f / (md.half[1] * 2f)
        return (abs(pet.vxPx) / pxPerUnit / ground).coerceIn(0.4f, 3f)
    }

    /** The eyelids blink and the brows emote: each turned from its rest pose by what the pet's face wants. */
    private fun face(md: Model, pet: BuddyView) {
        val f = md.face ?: return
        val tm = engine.transformManager
        val o = pet.eyeOpen
        val curtain = pet.who in LID_CURTAIN
        val gazeDown = -md.look[1] * md.lookW                                                   // lids follow the eyes up and down
        val lid = (if (o <= 1f) (LID_CLOSED[pet.who] ?: 140f) * (1f - o) else -50f * (o - 1f)) + 22f * gazeDown
        val drawn = ((0.4f - o) / 0.3f).coerceIn(0.001f, 1f)                                  // a curtain: shut or not
        for (k in 0 until 4) {
            val e = f.entities[k]; if (e == 0) continue
            val inst = tm.getInstance(e); if (inst == 0) continue
            System.arraycopy(f.rest, k * 16, tmp, 0, 16)
            if (k < 2 && curtain) Matrix.scaleM(tmp, 0, drawn, drawn, drawn)              // Larry: the curtain grows over the eye
            else if (k < 2) Matrix.rotateM(tmp, 0, lid, 0f, 1f, 0f)                    // Stiffles: about the eye's left-right axis
            else {                                                                    // brow_L, brow_R: raise along up, tilt in the face
                val left = k == 2
                Matrix.translateM(tmp, 0, 0f, 0f, BROW_RAISE * (if (left) pet.browRaiseL else pet.browRaiseR))
                Matrix.rotateM(tmp, 0, BROW_TILT * pet.browTilt * (if (left) 1f else -1f), 0f, 1f, 0f)
            }
            tm.setTransform(inst, tmp)
        }
    }

    /** Looking at things: the head turns part of the way toward what caught the pet's eye, then the eyeballs (where
     *  they can turn: Stiffles') the rest. Directions in view space: x right, y up, z out of the screen at you. */
    private fun aim(md: Model, pet: BuddyView, dt: Float) {
        var dx: Float; var dy: Float; var dz: Float
        if (pet.lookAtYou) { dx = 0f; dy = 0.1f; dz = 1f }
        else {
            val ahead = if (pet.turnDeg < 90f) 1f else -1f
            val hx = pet.px + ahead * pet.heightPx * 0.35f; val hy = pet.py - pet.heightPx * 0.55f
            dx = pet.gazeX - hx; dy = -(pet.gazeY - hy)
            val l = kotlin.math.hypot(dx, dy).coerceAtLeast(1f)
            dx /= l; dy /= l; dz = 0.45f                                      // a little toward you, so the face shows
        }
        val n = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        val k = min(1f, 6f * dt)
        md.look[0] += (dx / n - md.look[0]) * k; md.look[1] += (dy / n - md.look[1]) * k; md.look[2] += (dz / n - md.look[2]) * k
        md.lookW += (pet.lookWeight - md.lookW) * min(1f, 5f * dt)
        if (md.lookW < 0.01f) return
        turnToward(md.soft.head, md.look, 30f, 0.55f * md.lookW)
        for (eye in md.eyes) turnToward(eye, md.look, 20f, md.lookW)
    }

    /** Turn entity [e] (its forward: local +Y, the way its bone points) toward view-space direction [d], at most
     *  [maxDeg], by [amount] of the way. */
    private fun turnToward(e: Int, d: FloatArray, maxDeg: Float, amount: Float) {
        if (e == 0) return
        val tm = engine.transformManager
        val inst = tm.getInstance(e); if (inst == 0) return
        tm.getWorldTransform(inst, world4)
        fun len(a: Float, b: Float, c: Float) = kotlin.math.sqrt(a * a + b * b + c * c).coerceAtLeast(1e-6f)
        val fl = len(world4[4], world4[5], world4[6])
        val fx = world4[4] / fl; val fy = world4[5] / fl; val fz = world4[6] / fl
        val ax = fy * d[2] - fz * d[1]; val ay = fz * d[0] - fx * d[2]; val az = fx * d[1] - fy * d[0]
        val sinA = len(ax, ay, az); if (sinA < 1e-4f) return
        val angle = kotlin.math.atan2(sinA, fx * d[0] + fy * d[1] + fz * d[2])
        val deg = Math.toDegrees(min(angle, Math.toRadians(maxDeg.toDouble()).toFloat()).toDouble()).toFloat() * amount
        if (kotlin.math.abs(deg) < 0.05f) return
        // the axis in the entity's own frame (its world rotation's transpose; columns normalized: the model is scaled)
        val c0 = len(world4[0], world4[1], world4[2]); val c2 = len(world4[8], world4[9], world4[10])
        val lx = (world4[0] * ax + world4[1] * ay + world4[2] * az) / c0
        val ly = (world4[4] * ax + world4[5] * ay + world4[6] * az) / fl
        val lz = (world4[8] * ax + world4[9] * ay + world4[10] * az) / c2
        tm.getTransform(inst, tmp)
        Matrix.rotateM(tmp, 0, deg, lx, ly, lz)
        tm.setTransform(inst, tmp)
    }

    /** The boxing gloves (in the model, on the front hooves) show only during a boxing match. */
    private fun showGloves(md: Model, pet: BuddyView?) {
        val on = pet?.gloves ?: false
        if (on == md.glovesOn) return
        md.glovesOn = on
        val rm = engine.renderableManager
        for (e in md.gloves) {
            val inst = rm.getInstance(e); if (inst == 0) continue
            rm.setLayerMask(inst, 0xFF, if (on) 0x01 else 0x00)
        }
    }

    private fun bend(tm: com.google.android.filament.TransformManager, entity: Int, deg: Float, x: Float, z: Float) {
        if (entity == 0 || kotlin.math.abs(deg) < 0.01f) return
        val inst = tm.getInstance(entity); if (inst == 0) return
        tm.getTransform(inst, tmp)
        Matrix.rotateM(tmp, 0, deg, x, 0f, z)
        tm.setTransform(inst, tmp)
    }

    private fun soften(md: Model, pet: BuddyView, dt: Float) {
        val sb = md.soft
        val tm = engine.transformManager
        val g = 9.8f * 230f * context.resources.displayMetrics.density
        val facing = if (pet.turnDeg in 90f..270f) -1f else 1f
        md.ax += (pet.accelX - md.ax) * min(1f, 14f * dt); md.ay += (pet.accelY - md.ay) * min(1f, 14f * dt)
        val fwd = (md.ax * facing / g).coerceIn(-2f, 2f)                // speeding up (+) or braking
        val up = (-md.ay / g).coerceIn(-1.5f, 4f)                         // a landing or a bump from below (+), falling (-)
        val turn = ((pet.turnDeg - md.lastTurn).let { if (it > 180f) it - 360f else if (it < -180f) it + 360f else it } / dt.coerceAtLeast(1e-3f) * 0.02f)
            .coerceIn(-14f, 14f)
        val sleepy = pet.anim3d == "sleep"
        sb.chestX.step(if (sleepy) 0f else 5f * up + 4f * fwd, dt, 22f)
        sb.hipsX.step(if (sleepy) 0f else -(5f * up - 3f * fwd), dt, 22f)
        sb.neckX.step(if (sleepy) 0f else 8f * up - 12f * fwd, dt, 28f)
        sb.headX.step(if (sleepy) 0f else 4f * up - 6f * fwd, dt, 20f)
        sb.chestZ.step(-turn, dt, 16f)
        sb.hipsZ.step(turn, dt, 16f)
        // the legs hang off the spine: remember which way each upper leg points, bend the back, then turn the
        // legs back to it, so a bending back doesn't lift the hooves off the ground
        for (i in 0 until 4) {
            val inst = sb.legs[i * 2].let { if (it == 0) 0 else tm.getInstance(it) }
            if (inst == 0) continue
            tm.getWorldTransform(inst, world4)
            sb.legDir[i * 3] = world4[4]; sb.legDir[i * 3 + 1] = world4[5]; sb.legDir[i * 3 + 2] = world4[6]
        }
        bend(tm, sb.hips, sb.hipsX.x, 1f, 0f); bend(tm, sb.hips, sb.hipsZ.x, 0f, 1f)
        bend(tm, sb.chest, sb.chestX.x, 1f, 0f); bend(tm, sb.chest, sb.chestZ.x, 0f, 1f)
        for (i in 0 until 4) {
            val inst = sb.legs[i * 2].let { if (it == 0) 0 else tm.getInstance(it) }
            if (inst == 0) continue
            tm.getTransform(inst, tmp)
            alignTo(tm, inst, sb.legDir[i * 3], sb.legDir[i * 3 + 1], sb.legDir[i * 3 + 2], 1f)
            tm.setTransform(inst, tmp)
        }
        bend(tm, sb.neck, sb.neckX.x, 1f, 0f); bend(tm, sb.head, sb.headX.x, 1f, 0f)
        // ragdoll: dangling from a finger, or flying after a fling or a knock, the legs go floppy
        val ragTarget = when {                                       // only when thrown or knocked flying, not on a hop or a leap
            pet.heldUp -> 0.45f
            pet.flung && pet.secondsInAir > 0.12f -> 0.8f
            else -> 0f
        }
        sb.rag += (ragTarget - sb.rag) * min(1f, (if (ragTarget > sb.rag) 5f else 9f) * dt)
        if (sb.rag > 0.02f) {
            var dx = world.gx; var dy = -world.gy
            val dl = kotlin.math.hypot(dx, dy).coerceAtLeast(0.001f); dx /= dl; dy /= dl
            val now = System.nanoTime() / 1e9f
            for (i in sb.legs.indices) {
                val ent = sb.legs[i]; if (ent == 0) continue
                val inst = tm.getInstance(ent); if (inst == 0) continue
                tm.getTransform(inst, tmp)
                hangDown(tm, inst, dx, dy, sb.rag * (if (i % 2 == 0) 0.6f else 0.8f))
                Matrix.rotateM(tmp, 0, sb.rag * 14f * sin(now * 9f + i * 1.7f), 1f, 0f, 0f)     // a little flail
                tm.setTransform(inst, tmp)
            }
        }
    }

    /** The jaw moves while the pet is making a noise (on top of whatever the animation does). */
    /**
     * The mouth: both pets were sculpted mid-scream, so the jaw swings up (by [CLOSE] degrees) to close it, the
     * lower teeth meeting the upper ones. It opens as far as the moment wants (a laugh, a yelp, a yawn, panting,
     * "whoa!"), easing between, and flaps with every noise they make. The tongue keeps its floppy physics.
     */
    private fun talk(md: Model, pet: BuddyView, dt: Float) {
        if (md.jaw == 0) return
        val want = if (pet.licking) 0.6f else OPEN[pet.anim3d] ?: 0f
        md.open += (want - md.open) * min(1f, 14f * dt)
        val noise = pet.mouthOpen
        val open = maxOf(md.open, noise * 1.1f)
        // past 1 the jaw drops further than it was sculpted (a big laugh, a yawn); a noise flaps it on top
        val deg = -(CLOSE[pet.who] ?: 30f) * (1f - open) + 6f * noise      // + opens (measured by the rig script)
        if (kotlin.math.abs(deg) < 0.05f) return
        val tm = engine.transformManager
        val inst = tm.getInstance(md.jaw); if (inst == 0) return
        tm.getTransform(inst, tmp)
        Matrix.rotateM(tmp, 0, deg, 1f, 0f, 0f)
        tm.setTransform(inst, tmp)
    }

    private val world4 = FloatArray(16)
    private val inv4 = FloatArray(16)
    private val vec = FloatArray(4)
    private val out4 = FloatArray(4)

    /**
     * The loose parts: each is a damped pendulum. Hanging ones first turn to point at the real "down"
     * (so the bell hangs straight whatever Stiffles' head is doing), then everything swings, pushed by
     * the body speeding up / slowing down / turning, and a little by every step.
     */
    private fun swing(md: Model, pet: BuddyView, dt: Float) {
        val tm = engine.transformManager
        val facing = if (pet.turnDeg in 90f..270f) -1f else 1f
        val g = 9.8f * 230f * context.resources.displayMetrics.density                  // the pets' gravity in px/s² (see BuddyView)
        // pendulum targets: tilt the way a hanging thing does when its pivot accelerates
        val fwd = Math.toDegrees(kotlin.math.atan2(-md.ax * facing, g).toDouble()).toFloat()
        val side = Math.toDegrees(kotlin.math.atan2(-md.ay, g).toDouble()).toFloat()
        val turnRate = (pet.turnDeg - md.lastTurn).let { if (it > 180f) it - 360f else if (it < -180f) it + 360f else it } / dt
        md.lastTurn = pet.turnDeg
        val now = System.nanoTime() / 1e9f
        val step = when (pet.anim3d) { "walk" -> 9f; "run", "headbutt" -> 16f; "held" -> 10f; else -> 0f }
        val stepWave = if (step > 0f) step * sin(now * (if (pet.anim3d == "walk") 7f else 13f)) else 0f
        // which way is down, in the 3D scene (y up there)
        var dx = world.gx; var dy = -world.gy
        val dl = kotlin.math.hypot(dx, dy).coerceAtLeast(0.001f); dx /= dl; dy /= dl
        // the tail wags with the mood: fast and wide when happy, a steady swish walking, a lazy flick at rest
        val (wagHz, wagDeg) = when (pet.anim3d) {
            "happy", "dance", "playbow", "wave", "laugh", "eat", "tailchase" -> 9f to 26f
            "run", "headbutt", "scoot" -> 5f to 14f
            "walk", "sniff" -> 3f to 10f
            "sleep" -> 0f to 0f
            "startled", "held" -> 14f to 10f
            else -> 1.2f to 8f
        }
        val mouthNow = pet.mouthOpen
        val mouthVel = (mouthNow - md.lastMouth) / dt.coerceAtLeast(1e-3f); md.lastMouth = mouthNow
        for (j in md.jiggles) {
            val inst = tm.getInstance(j.entity)
            if (inst == 0) continue
            // the tongue gets flicked about when the jaw snaps open and shut
            val targetA = (fwd + stepWave) * j.gain + (if (j.bounce) side * 0.6f else 0f) + j.mouth * mouthNow
            if (j.mouth > 0f) j.va += mouthVel * j.mouth * 0.15f
            val wagNow = if (j.wag) sin(now * wagHz * 2 * Math.PI.toFloat()) * wagDeg else 0f
            val targetB = (-turnRate * 0.04f + (if (j.bounce) 0f else side * 0.5f)) * j.gain + wagNow
            j.va += (j.k * (targetA - j.a) - j.c * j.va) * dt
            j.vb += (j.k * (targetB - j.b) - j.c * j.vb) * dt
            j.a = (j.a + j.va * dt).coerceIn(-j.limit, j.limit)
            j.b = (j.b + j.vb * dt).coerceIn(-j.limit, j.limit)
            tm.getTransform(inst, tmp)
            if (j.hang > 0f) hangDown(tm, inst, dx, dy, j.hang)
            val flutter = if (j.flutter > 0f) sin(now * 15f + j.entity) * j.flutter * min(1f, 0.2f + pet.speed / 900f) else 0f
            Matrix.rotateM(tmp, 0, j.a + flutter, 1f, 0f, 0f)
            Matrix.rotateM(tmp, 0, j.b, 0f, 0f, 1f)
            tm.setTransform(inst, tmp)
        }
    }

    /** Turns a bone (whose local transform is in [tmp]) so that it points along the real "down" (dx, dy, 0). */
    private fun hangDown(tm: com.google.android.filament.TransformManager, inst: Int, dx: Float, dy: Float, amount: Float = 1f) =
        alignTo(tm, inst, dx, dy, 0f, amount)

    /** Turns a bone (whose local transform is in [tmp]) so that it points (by [amount]) along the world direction (dx, dy, dz). */
    private fun alignTo(tm: com.google.android.filament.TransformManager, inst: Int, tx: Float, ty: Float, tz: Float, amount: Float) {
        val tl = kotlin.math.sqrt(tx * tx + ty * ty + tz * tz).coerceAtLeast(1e-6f)
        val dx = tx / tl; val dy = ty / tl; val dz = tz / tl
        tm.getWorldTransform(inst, world4)
        // the bone points along its own +Y
        var bx = world4[4]; var by = world4[5]; var bz = world4[6]
        val bl = kotlin.math.sqrt(bx * bx + by * by + bz * bz).coerceAtLeast(1e-6f); bx /= bl; by /= bl; bz /= bl
        // axis = bone x down, angle between them
        val ax = by * dz - bz * dy; val ay = bz * dx - bx * dz; val az = bx * dy - by * dx
        val sinA = kotlin.math.sqrt(ax * ax + ay * ay + az * az)
        val cosA = bx * dx + by * dy + bz * dz
        val angle = Math.toDegrees(kotlin.math.atan2(sinA, cosA).toDouble()).toFloat()
        if (sinA < 1e-4f || angle < 0.5f) return
        // the axis, in the bone's own frame: through the inverse of its world transform (direction only)
        if (!Matrix.invertM(inv4, 0, world4, 0)) return
        vec[0] = ax / sinA; vec[1] = ay / sinA; vec[2] = az / sinA; vec[3] = 0f
        Matrix.multiplyMV(out4, 0, inv4, 0, vec, 0)
        val l = kotlin.math.sqrt(out4[0] * out4[0] + out4[1] * out4[1] + out4[2] * out4[2]).coerceAtLeast(1e-6f)
        Matrix.rotateM(tmp, 0, angle * amount, out4[0] / l, out4[1] / l, out4[2] / l)
    }

    /** Puts the model where the pet is: feet on its floor line, turned, tipped and rolled like the cardboard one. */
    private fun place(md: Model, pet: BuddyView, h: Float, depth: Float) {
        val modelH = md.half[1] * 2f
        val s = pet.heightPx * 1.15f / modelH
        // cartoon squash and stretch, keeping the volume: flattened on landing, drawn out when flying
        val sy = (1f - pet.squashAmount * 0.9f + pet.toonStretch).coerceIn(0.55f, 1.4f)
        val sxz = 1f / kotlin.math.sqrt(sy)
        // the pivot: the body's centre, 40% of the height above the feet (as the cardboard pets stand)
        val pivotY = md.centre[1] - md.half[1] + 0.4f * modelH
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, pet.px + pet.shakeX, h - pet.py - pet.shakeY, depth)     // + the rumble shiver
        Matrix.rotateM(m, 0, -pet.rollDeg3d, 0f, 0f, 1f)                 // no cartoon tumbling in 3D: they stand the way down is
        Matrix.rotateM(m, 0, 12f - pet.tipDeg, 1f, 0f, 0f)        // seen from a little above
        Matrix.rotateM(m, 0, 90f - pet.turnDeg, 0f, 1f, 0f)       // head to the right at turn 0; a three-quarter view
        // tricks, about the body's own middle: a backflip turns about its side (+X), nose (+Z) up and over;
        // a roll turns about its length (+Z), over onto its back
        if (pet.flipDeg3d != 0f) Matrix.rotateM(m, 0, -pet.flipDeg3d, 1f, 0f, 0f)
        if (pet.flyTilt3d > 0.1f) Matrix.rotateM(m, 0, -pet.flyTilt3d, 1f, 0f, 0f)     // flying: chest up, superhero style
        if (pet.rollDeg3dTrick != 0f) Matrix.rotateM(m, 0, pet.rollDeg3dTrick, 0f, 0f, 1f)
        Matrix.scaleM(m, 0, s * sxz, s * sy, s * sxz)
        Matrix.translateM(m, 0, 0f, -0.4f * modelH * (1f - sy) / sy, 0f)  // squash down onto the feet, not into the air
        Matrix.translateM(m, 0, -md.centre[0], -pivotY, -md.centre[2])
        val tm = engine.transformManager
        tm.setTransform(tm.getInstance(md.asset.root), m)
    }
}
