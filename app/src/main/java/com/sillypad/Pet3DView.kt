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
    }

    /** A loose part on a spring: swings about two axes. */
    private class Jiggle(val entity: Int, val stiffness: Float, val damping: Float, val limit: Float, val gain: Float, val flutter: Float) {
        var a = 0f; var b = 0f; var va = 0f; var vb = 0f        // degrees, degrees/s
    }

    private class Model(val asset: FilamentAsset, val animator: Animator, val clips: Map<String, Int>, val jiggles: List<Jiggle>,
                        val centre: FloatArray, val half: FloatArray) {
        var inScene = false
        var clip = -1; var time = 0f
        var prevClip = -1; var prevTime = 0f; var fade = 1f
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
        scene.indirectLight = IndirectLight.Builder().irradiance(1, floatArrayOf(0.85f, 0.9f, 1f)).intensity(32_000f).build(engine)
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
        fun j(name: String, k: Float, c: Float, lim: Float, gain: Float, flutter: Float = 0f) =
            asset.getFirstEntityByName(name).takeIf { it != 0 }?.let { Jiggle(it, k, c, lim, gain, flutter) }
        val jiggles = listOfNotNull(
            j("bell", 38f, 2.2f, 55f, 1.1f),
            j("mug", 26f, 2.0f, 65f, 1.3f),
            j("scarf", 55f, 4.5f, 40f, 0.8f, flutter = 9f),
            j("tongue", 80f, 5f, 30f, 0.7f, flutter = 3f),
            j("bag_L", 140f, 9f, 14f, 0.35f),
            j("bag_R", 140f, 9f, 14f, 0.35f),
        )
        val box = asset.boundingBox
        Model(asset, animator, clips, jiggles, box.center.copyOf(), box.halfExtent.copyOf()).also { models[who] = it }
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
        }
        val dur = md.animator.getAnimationDuration(md.clip).coerceAtLeast(0.01f)
        val once = pet.anim3d == "startled" || pet.anim3d == "hop"
        md.time += dt * (if (pet.anim3d == "run" && pet.who == BUDDY_LARRY) 1.3f else 1f)
        val t = if (once) min(md.time, dur - 0.001f) else md.time % dur
        md.animator.applyAnimation(md.clip, t)
        if (md.fade < 1f && md.prevClip >= 0) {
            md.fade = min(1f, md.fade + dt / 0.22f)
            md.prevTime += dt
            val pd = md.animator.getAnimationDuration(md.prevClip).coerceAtLeast(0.01f)
            md.animator.applyCrossFade(md.prevClip, md.prevTime % pd, 1f - md.fade)
        }
        swing(md, pet, dt)
        md.animator.updateBoneMatrices()
    }

    /** Springs on the loose parts, pushed by the body's acceleration (it lags, then swings back). */
    private fun swing(md: Model, pet: BuddyView, dt: Float) {
        val tm = engine.transformManager
        val facing = if (pet.turnDeg in 90f..270f) -1f else 1f
        val fwd = pet.accelX * facing / 2500f              // speeding up forwards swings parts back
        val up = pet.accelY / 2500f                        // jolts up and down
        val now = System.nanoTime() / 1e9f
        for (j in md.jiggles) {
            val flutter = if (j.flutter > 0f) sin(now * 14f + j.entity) * j.flutter * min(1f, pet.speed / 900f) else 0f
            j.va += (-j.stiffness * j.a - j.damping * j.va + j.gain * fwd * 60f) * dt * 10f
            j.vb += (-j.stiffness * j.b - j.damping * j.vb + j.gain * up * 60f) * dt * 10f
            j.a = (j.a + j.va * dt).coerceIn(-j.limit, j.limit)
            j.b = (j.b + j.vb * dt).coerceIn(-j.limit, j.limit)
            val inst = tm.getInstance(j.entity)
            if (inst == 0) continue
            tm.getTransform(inst, tmp)
            Matrix.rotateM(tmp, 0, j.a + flutter, 1f, 0f, 0f)
            Matrix.rotateM(tmp, 0, j.b, 0f, 0f, 1f)
            tm.setTransform(inst, tmp)
        }
    }

    /** Puts the model where the pet is: feet on its floor line, turned, tipped and rolled like the cardboard one. */
    private fun place(md: Model, pet: BuddyView, h: Float, depth: Float) {
        val modelH = md.half[1] * 2f
        val s = pet.heightPx * 1.15f / modelH * (1f + pet.squashAmount * 0.3f)
        // the pivot: the body's centre, 40% of the height above the feet (as the cardboard pets stand)
        val pivotY = md.centre[1] - md.half[1] + 0.4f * modelH
        Matrix.setIdentityM(m, 0)
        Matrix.translateM(m, 0, pet.px, h - pet.py, depth)
        Matrix.rotateM(m, 0, -pet.rollDeg, 0f, 0f, 1f)
        Matrix.rotateM(m, 0, 12f - pet.tipDeg, 1f, 0f, 0f)        // seen from a little above
        Matrix.rotateM(m, 0, 90f - pet.turnDeg, 0f, 1f, 0f)       // head to the right at turn 0; a three-quarter view
        Matrix.scaleM(m, 0, s, s * (1f - pet.squashAmount * 0.5f), s)
        Matrix.translateM(m, 0, -md.centre[0], -pivotY, -md.centre[2])
        val tm = engine.transformManager
        tm.setTransform(tm.getInstance(md.asset.root), m)
    }
}
