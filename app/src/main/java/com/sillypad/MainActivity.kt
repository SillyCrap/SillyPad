package com.sillypad

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.ArrayAdapter
import android.widget.ListView
import android.provider.Settings
import android.bluetooth.BluetoothDevice
import com.google.zxing.integration.android.IntentIntegrator

@SuppressLint("MissingPermission")
class MainActivity : Activity(), HidController.Listener, InputManager.InputDeviceListener, NetLink.Listener {

    private lateinit var state: AppState
    private lateinit var hid: HidController
    private lateinit var router: InputRouter
    private lateinit var net: NetLink
    private val reader = ControllerReader { p -> router.onController(p); flashPad(); pets().forEach { it.controller(p) } }

    private lateinit var root: RootFrame
    private var keyboard: KeyboardView? = null
    private var touchpad: TouchpadView? = null
    private var menuButton: MenuButton? = null
    private var controllerView: VirtualControllerView? = null
    /** Side the strip (scroll wheel + menu) and the menu panel are on: the camera side. */
    private var stripLeft = true
    private var effects: EffectsView? = null
    /** Stiffles / Larry. Kept across rebuilds so they don't teleport when the layout changes. */
    private val petViews = LinkedHashMap<Int, BuddyView>()     // who -> pet (kept across rebuilds)
    private val buddyVoice = BuddyVoice()
    private val petSfx by lazy { PetSfx(buddyVoice) }      // toys, hooves, birds: alongside the voices
    private val world by lazy {
        PetWorld(this).apply {
            sfx = { what, loud -> petSfx.play(what, loud) }
            // a pet ate a power-up: the anime cut-scene plays over everything, then the power kicks in
            onPowerUp = { pet, power, done ->
                val scene = PowerCutsceneView(this@MainActivity, power, pet.petName, pet.portraitRes, pet.facingRight, done)
                root.addView(scene, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                sound(PetSound.STING)
            }
        }
    }
    private var toys: PetToysView? = null
    private var meadow: PetMeadowView? = null
    private var pets3d: Pet3DView? = null
    private fun pets(): Collection<BuddyView> = petViews.values
    /** Second screen: the PC window shown in the middle (layouts with "Second screen" on). */
    private var screenView: ScreenView? = null
    private var screenLink: ScreenLink? = null
    private var pickingSource = false
    private var wheel: ScrollWheelView? = null
    private var menuHint: TextView? = null
    // Camera cutout (from window insets): the scroll wheel lives in that strip.
    private var cutout = android.graphics.Rect()
    private var cutoutHoles: List<android.graphics.Rect> = emptyList()
    private var waitingLabel: TextView? = null
    private var scrim: View? = null
    private var drawer: View? = null
    private var layoutFlyout: ScrollView? = null
    private var statusView: TextView? = null   // only exist while the drawer is open
    private var padView: TextView? = null
    private var editing = false

    private var lastStatus = "Starting…"
    private var lastConnected = false

    /** True once startup finished; lifecycle callbacks do nothing before that. */
    private var ready = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A previous run crashed? Show what happened instead of crashing again silently.
        CrashReport.pending(this)?.let { CrashReport.show(this, it); finish(); return }
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            runCatching { hideSystemBars() }
            runCatching { preferFastestDisplayMode() }   // nice-to-have: never worth a crash
            state = AppState.load(this)
            Fx.level = state.animations
            hid = HidController(applicationContext).also {
                it.listener = this; it.keepAwake = state.keepAwake
                it.autoHost = state.lastHost.ifEmpty { null }
            }
            save()                                      // keeps this phone's id stable from the first launch
            net = NetLink(applicationContext, state.phoneId, this)
            hid.net = net                               // Wi-Fi mode: reports go over the network when connected
            router = InputRouter(hid).apply { profile = state.profile; sensitivity = state.stickSpeed }
            applyControllerFilter()
            (getSystemService(Context.INPUT_SERVICE) as InputManager).registerInputDeviceListener(this, null)
            rebuild()
            ready = true
            if (state.connectionMode == MODE_WIFI) { net.begin(NetLink.Bridge.decode(state.lastBridge)); maybeOfferSetup() }
            else requestBtPermissions()
            handleIncoming(intent)
        } catch (t: Throwable) {
            val report = CrashReport.describe(t, "startup")
            CrashReport.save(this, report)
            CrashReport.show(this, report)
            finish()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncoming(intent)
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
        }
    }

    // ============================================================ permissions

    private fun requestBtPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val needed = arrayOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.BLUETOOTH_ADVERTISE)
                .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (needed.isNotEmpty()) { requestPermissions(needed.toTypedArray(), 1); return }
        }
        hid.start()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        if (!ready) return
        val granted = results.isNotEmpty() && results.all { it == PackageManager.PERMISSION_GRANTED }
        when (code) {
            1 -> if (granted) hid.start() else onStatus("Bluetooth permission is required", false)
            2 -> if (granted) showFindPcs()
                 else Toast.makeText(this, "SillyPad needs the Nearby devices permission to search for PCs", Toast.LENGTH_LONG).show()
        }
    }

    // ============================================================ main screen
    // Nothing but touchpad + keyboard (+ your buttons). All menus live in the hidden drawer.

    private fun dp(v: Int) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun save() {
        state.save(this)
        if (ready) shareLayoutNames()                  // layout added/renamed/removed: tell the PC
    }

    /** Rebuild the screen. With [crossfade], the old screen fades out over the new one. */
    private fun rebuild(crossfade: Boolean = false) {
        val snapshot = if (crossfade && Fx.on && ::root.isInitialized && root.width > 0) runCatching {
            android.graphics.Bitmap.createBitmap(root.width, root.height, android.graphics.Bitmap.Config.ARGB_8888)
                .also { root.draw(android.graphics.Canvas(it)) }
        }.getOrNull() else null
        val s = state.scheme
        val p = state.profile
        // the Presentation layout is held upright like a clicker; everything else is landscape
        val wantOrientation = if (p.slides) android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        if (requestedOrientation != wantOrientation) requestedOrientation = wantOrientation
        window.decorView.setBackgroundColor(s.bg)
        hideLayoutOptions()
        statusView = null; padView = null; drawer = null

        root = RootFrame(this).apply { setBackgroundColor(s.bg); setPadding(0, cutout.top, 0, cutout.bottom) }
        root.preIme = { e -> routeExtraKey(e) || reader.onKey(e) }

        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Middle: the touchpad with its click bars, or (Gaming layout) a full on-screen controller.
        val middle = FrameLayout(this)
        controllerView?.reset() // cancel a primed/held stick on layout rebuild
        controllerView = null
        screenView = null
        wheel = null // do not update a wheel from the previous layout while rebuilding
        if (p.slides) {
            touchpad = null
            middle.addView(PresenterView(this, router, hid, s) { openDrawer() }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        } else if (p.pets) {
            touchpad = null
            middle.addView(petToolbar(), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
                .apply { topMargin = dp(8) })
            middle.addView(TextView(this).apply {
                text = "Tap · stroke the head · poke the butt · hold to pick up and fling · tilt the phone"
                setTextColor(0xFFFFFFFF.toInt()); alpha = 0.6f; textSize = 12f; gravity = Gravity.CENTER
            }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM).apply { bottomMargin = dp(6) })
        } else if (p.screen) {
            touchpad = null
            val sv = ScreenView(this, s).also { it.smooth = state.screenSmooth; it.link = screenLink }
            screenView = sv
            middle.addView(sv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
            middle.addView(TextView(this).apply {
                text = "Source"; setTextColor(s.text); textSize = 12f; typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(12), dp(5), dp(12), dp(5)); alpha = 0.85f
                background = GradientDrawable().apply { setColor(s.surface); cornerRadius = dp(14).toFloat() }
                setOnClickListener { pickScreenSource() }
            }, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END).apply { setMargins(0, dp(8), dp(8), 0) })
        } else if (p.controller) {
            touchpad = null
            controllerView = VirtualControllerView(this, router, s).also { it.editing = editing }
            middle.addView(controllerView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { setMargins(dp(4), dp(4), dp(4), dp(4)) })
        } else {
            val padRow = LinearLayout(this).apply { setPadding(dp(6), dp(6), dp(6), dp(6)) }
            padRow.addView(ClickBar(this, "Left\nclick", 0, hid, s), LinearLayout.LayoutParams(dp(78), MATCH_PARENT))
            touchpad = TouchpadView(this, hid, s).also { applyMouseSettings(it) }
            padRow.addView(touchpad, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { setMargins(dp(6), 0, dp(6), 0) })
            padRow.addView(ClickBar(this, "Right\nclick", 1, hid, s), LinearLayout.LayoutParams(dp(78), MATCH_PARENT))
            middle.addView(padRow, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        val layer = ButtonLayer(this, router, s, p, onMoved = { save() }, onEditRequest = { editButton(it, false) })
        layer.editing = editing
        middle.addView(layer, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT).apply {
            if (!p.controller && !p.screen && !p.pets && !p.slides) setMargins(dp(90), 0, dp(90), 0)
        })
        content.addView(middle, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        keyboard = if (p.keyboard) KeyboardView(this, hid, s).also {
            val h = (resources.displayMetrics.heightPixels * 0.48f).toInt()
            content.addView(it, LinearLayout.LayoutParams(MATCH_PARENT, h).apply { setMargins(dp(4), 0, dp(4), dp(4)) })
        } else null

        // The strip beside the camera cutout: Menu stays at the bottom; scrolling is touchpad-only.
        stripLeft = !(cutout.right > 0 && cutout.left == 0)
        val stripW = maxOf(if (stripLeft) cutout.left else cutout.right, dp(50))
        val strip = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val sw = if (touchpad != null) ScrollWheelView(this, hid, s).also { it.scrollSpeed = state.scrollSpeed } else null
        wheel = sw
        // A plain spacer keeps Menu in the same place when the current layout has no touchpad.
        strip.addView(sw ?: View(this), LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        menuButton = MenuButton(this, s).also { mb ->
            mb.connected = lastConnected
            mb.hint = !state.menuDiscovered
            mb.setOnClickListener { openDrawer() }
            strip.addView(mb, LinearLayout.LayoutParams(MATCH_PARENT, dp(66)).apply { setMargins(0, dp(4), 0, dp(4)) })
        }
        val mainRow = LinearLayout(this).apply {
            // A cutout on the other side too (rare): keep content clear of it.
            setPadding(if (stripLeft) 0 else cutout.left, 0, if (stripLeft) cutout.right else 0, 0)
        }
        val showStrip = !p.slides                                    // upright for slides: the clicker has its own Menu
        if (showStrip && stripLeft) mainRow.addView(strip, LinearLayout.LayoutParams(stripW, MATCH_PARENT))
        mainRow.addView(content, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        if (showStrip && !stripLeft) mainRow.addView(strip, LinearLayout.LayoutParams(stripW, MATCH_PARENT))
        root.addView(mainRow, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        sw?.post { if (wheel === sw && sw.isAttachedToWindow) sw.hole = holeIn(sw) }
        attachPets(p)

        // Edit mode only: a small floating toolbar (gone again when you tap Done)
        if (editing) root.addView(editToolbar(p), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(8) })

        // Drawer scrim (hidden until the drawer opens)
        scrim = View(this).apply {
            setBackgroundColor(Color.argb(140, 0, 0, 0)); visibility = View.GONE
            setOnClickListener { closeDrawer() }
        }
        root.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // "Waiting for PC…" - small, top-center, only while not connected. Tap it to pick a PC.
        waitingLabel = TextView(this).apply {
            textSize = 12f; setTextColor(s.text); alpha = 0.85f
            setPadding(dp(12), dp(4), dp(12), dp(4))
            background = GradientDrawable().apply { setColor(s.surface); cornerRadius = dp(12).toFloat() }
            setOnClickListener { showConnectDialog() }
        }
        root.addView(waitingLabel, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL)
            .apply { topMargin = dp(6) })
        refreshWaitingLabel()

        menuHint = if (state.menuDiscovered) null else TextView(this).apply {
            text = "Menu: tap here"
            textSize = 13f; setTextColor(s.bg); typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = GradientDrawable().apply { setColor(s.accent); cornerRadius = dp(14).toFloat() }
            elevation = dp(4).toFloat()
            setOnClickListener { openDrawer() }
        }.also { b -> root.addView(b, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT)) }
        placeMenuHint()

        // Effects on top of everything (tap bubbles, rumble glow). Touches pass straight through.
        effects = EffectsView(this, s).also {
            it.emojis = EMOJI_SETS[state.emojiSet.coerceIn(0, EMOJI_SETS.lastIndex)].second
            it.bubbleScale = state.bubbleScale
            it.glowStrength = state.glowStrength
            it.glowColor = glowColorOf(state.glowHue)
        }
        root.addView(effects, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.onFingerDown = { x, y ->
            effects?.tap(x, y)
            mash(if (x < root.width / 2f) -1 else 1)
        }
        root.onFinger = { action, id, x, y -> pets().forEach { b -> b.finger(action, id, x - b.left, y - b.top) } }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> placeMenuHint() }

        setContentView(root)
        snapshot?.let { bmp ->
            val img = ImageView(this).apply { setImageBitmap(bmp); scaleType = ImageView.ScaleType.FIT_XY }
            root.addView(img, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            img.animate().alpha(0f).setDuration(if (Fx.full) 260 else 150)
                .withEndAction { (img.parent as? ViewGroup)?.removeView(img); bmp.recycle() }.start()
        }
        root.isFocusableInTouchMode = true
        root.requestFocus()
        // Low latency: hand touch and controller events to us the instant they arrive,
        // instead of batching them until the next screen refresh.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            root.requestUnbufferedDispatch(InputDevice.SOURCE_CLASS_JOYSTICK or InputDevice.SOURCE_CLASS_POINTER)
            // Apps draw edge to edge (Android 15+): keep the click bars and keyboard clear of the camera cutout.
            root.setOnApplyWindowInsetsListener { _, insets ->
                val c = insets.getInsets(WindowInsets.Type.displayCutout())
                val rect = android.graphics.Rect(c.left, c.top, c.right, c.bottom)
                val holes = insets.displayCutout?.boundingRects.orEmpty()
                if (rect != cutout || holes != cutoutHoles) {       // e.g. the phone was flipped around
                    cutout = rect; cutoutHoles = holes
                    root.post { if (!isFinishing) rebuild() }
                }
                insets
            }
        }
        updateBackHandling()
        updateScreenLink()
    }

    /** Ask for the display's fastest refresh rate: most phones sample touch at the refresh rate. */
    private fun preferFastestDisplayMode() {
        @Suppress("DEPRECATION")
        val disp = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display else windowManager.defaultDisplay) ?: return
        val cur = disp.mode
        val best = disp.supportedModes
            .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: return
        window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
    }

    private fun pill(label: String, onClick: () -> Unit) = TextView(this).apply {
        text = label; setTextColor(state.scheme.text); textSize = 14f; gravity = Gravity.CENTER
        setPadding(dp(14), dp(6), dp(14), dp(6))
        background = GradientDrawable().apply { setColor(this@MainActivity.state.scheme.key); cornerRadius = dp(16).toFloat() }
        setOnClickListener { onClick() }
    }

    private fun editToolbar(p: Profile) = LinearLayout(this).apply {
        gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12), dp(6), dp(6), dp(6))
        background = GradientDrawable().apply { setColor(this@MainActivity.state.scheme.surface); cornerRadius = dp(20).toFloat() }
        elevation = dp(6).toFloat()
        addView(TextView(context).apply {
            text = "Editing \"${p.name}\": drag to move · tap to change"; setTextColor(state.scheme.accent); textSize = 13f
        })
        val lp = { LinearLayout.LayoutParams(WRAP_CONTENT, dp(32)).apply { marginStart = dp(8) } }
        addView(pill("＋ Add") { addButton() }, lp())
        addView(pill("Done") { editing = false; rebuild() }, lp())
    }

    // ============================================================ drawer

    private fun openDrawer() {
        if (drawer != null) return
        val s = state.scheme
        val w = minOf(dp(360), (resources.displayMetrics.widthPixels * 0.55f).toInt())
        val left = stripLeft
        val r = dp(22).toFloat()
        val panel = ScrollView(this).apply {
            background = GradientDrawable().apply {
                setColor(s.bg)
                cornerRadii = if (left) floatArrayOf(0f, 0f, r, r, r, r, 0f, 0f) else floatArrayOf(r, r, 0f, 0f, 0f, 0f, r, r)
            }
            elevation = dp(16).toFloat(); isVerticalScrollBarEnabled = false
            addView(drawerContent())
            translationX = if (left) -w.toFloat() else w.toFloat()
        }
        root.addView(panel, FrameLayout.LayoutParams(w, MATCH_PARENT, if (left) Gravity.START else Gravity.END))
        panel.animate().translationX(0f).setDuration(160).start()
        scrim?.apply { alpha = 0f; visibility = View.VISIBLE; animate().alpha(1f).setDuration(160).start() }
        drawer = panel
        panel.setOnScrollChangeListener { _, _, y, _, oldY -> if (y != oldY) hideLayoutOptions() }
        if (Fx.full) (panel.getChildAt(0) as? ViewGroup)?.let { col ->
            for (i in 0 until col.childCount) col.getChildAt(i).apply {
                alpha = 0f; translationX = if (left) -dp(24).toFloat() else dp(24).toFloat()
                animate().alpha(1f).translationX(0f).setStartDelay(60L + 18L * i).setDuration(200).start()
            }
        }
        updateBackHandling()
        if (!state.menuDiscovered) {                     // they found the menu: stop hinting
            state.menuDiscovered = true; save()
            menuButton?.hint = false
            menuHint?.let { (it.parent as? ViewGroup)?.removeView(it) }; menuHint = null
        }
    }

    /** Close the drawer, then (optionally) run [then] once it's gone. */
    private fun closeDrawer(then: (() -> Unit)? = null) {
        hideLayoutOptions()
        val panel = drawer ?: run { then?.invoke(); return }
        drawer = null; statusView = null; padView = null
        updateBackHandling()
        val w = panel.width.toFloat()
        scrim?.visibility = View.GONE
        panel.animate().translationX(if (stripLeft) -w else w).setDuration(140)
            .withEndAction { (panel.parent as? ViewGroup)?.removeView(panel); then?.invoke() }.start()
    }

    private var connDot: View? = null

    /** Close just the side submenu, leaving the main menu and its scroll position intact. */
    private fun hideLayoutOptions() {
        layoutFlyout?.let { (it.parent as? ViewGroup)?.removeView(it) }
        layoutFlyout = null
    }

    /** Anchor a selected layout's settings beside the drawer, not below its unrelated settings.
     * On narrow screens the panel overlaps only as much as needed for readable controls. */
    private fun showLayoutOptions(index: Int, anchor: View) {
        val main = drawer ?: return
        val selected = state.all.getOrNull(index) ?: return
        hideLayoutOptions()
        val widthAvailable = root.width - root.paddingLeft - root.paddingRight
        val heightAvailable = root.height - root.paddingTop - root.paddingBottom
        if (widthAvailable <= 0 || heightAvailable <= 0 || main.width <= 0) return
        val mainLeft = main.left - root.paddingLeft
        val mainRight = main.right - root.paddingLeft
        val leftDrawer = (mainLeft + mainRight) / 2 <= widthAvailable / 2
        val gap = dp(4)
        val sideRoom = if (leftDrawer) widthAvailable - mainRight - gap else mainLeft - gap
        val w = minOf(widthAvailable, dp(320), maxOf(dp(200), sideRoom))
        val x = if (leftDrawer) (mainRight + gap).coerceIn(0, widthAvailable - w)
                else (mainLeft - gap - w).coerceIn(0, widthAvailable - w)
        val colour = state.colorOf(selected)
        val panel = ScrollView(this).apply {
            background = GradientDrawable().apply {
                setColor(blend(this@MainActivity.state.scheme.surface, colour, 0.10f))
                cornerRadius = dp(16).toFloat(); setStroke(dp(2), colour)
            }
            elevation = dp(24).toFloat(); isVerticalScrollBarEnabled = true
            isClickable = true
            addView(layoutOptionsContent(selected))
        }
        panel.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(heightAvailable, View.MeasureSpec.AT_MOST))
        val h = panel.measuredHeight.coerceIn(1, heightAvailable)
        val loc = IntArray(2); anchor.getLocationInWindow(loc)
        val rootLoc = IntArray(2); root.getLocationInWindow(rootLoc)
        val y = (loc[1] - rootLoc[1] - root.paddingTop).coerceIn(0, heightAvailable - h)
        @Suppress("RtlHardcoded") // Coordinates are physical, based on the actual drawer side.
        val lp = FrameLayout.LayoutParams(w, h, Gravity.TOP or Gravity.LEFT).apply {
            leftMargin = x; topMargin = y
        }
        root.addView(panel, lp)
        layoutFlyout = panel
    }

    private fun layoutOptionsContent(p: Profile): View {
        val s = state.scheme
        val lc = state.colorOf(p)
        val dim = (s.text and 0x00FFFFFF) or 0xA6000000.toInt()
        val faint = (s.text and 0x00FFFFFF) or 0x1F000000
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        val using = state.profile === p
        // Merely opening options never switches layouts. An edit or Use action first makes
        // the specific selected profile current, preserving the old release/save/rebuild path.
        fun act(action: () -> Unit) = closeDrawer {
            val target = state.all.indexOfFirst { it === p }
            if (target >= 0) {
                if (target != state.current) switchProfile(target)
                action()
            }
        }
        fun texts(title: String, sub: String?) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { text = title; setTextColor(s.text); textSize = 14f })
            if (sub != null) addView(TextView(context).apply {
                text = sub; setTextColor(dim); textSize = 12f; setPadding(0, dp(2), 0, 0)
            })
        }
        fun rowBase() = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(10), dp(10), dp(8), dp(10)); minimumHeight = dp(48)
            if (col.childCount > 1) col.addView(View(context).apply { setBackgroundColor(faint) },
                LinearLayout.LayoutParams(MATCH_PARENT, 1))
            col.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        fun row(title: String, sub: String? = null, value: String? = null, action: () -> Unit) {
            rowBase().apply {
                addView(texts(title, listOfNotNull(sub, value).takeIf { it.isNotEmpty() }?.joinToString(" · ")),
                    LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(TextView(context).apply { text = "›"; setTextColor(lc); textSize = 20f })
                foreground = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(faint), null, null)
                setOnClickListener { act(action) }
            }
        }
        fun toggle(title: String, sub: String?, on: Boolean, change: (Boolean) -> Unit) {
            rowBase().apply {
                addView(texts(title, sub), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(android.widget.Switch(context).apply {
                    isChecked = on
                    val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
                    thumbTintList = android.content.res.ColorStateList(states, intArrayOf(lc, s.key))
                    trackTintList = android.content.res.ColorStateList(states,
                        intArrayOf((lc and 0x00FFFFFF) or 0x80000000.toInt(), faint))
                    contentDescription = title
                    setOnCheckedChangeListener { _, v -> act { change(v) } }
                })
            }
        }
        col.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(8), dp(6), dp(4), dp(10))
            addView(layoutDot(lc, true, dim), LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(8) })
            addView(TextView(context).apply {
                text = p.name; setTextColor(lc); textSize = 15f; typeface = Typeface.DEFAULT_BOLD
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(TextView(context).apply {
                text = "×"; setTextColor(dim); textSize = 24f; contentDescription = "Close layout options"
                minWidth = dp(40); minimumHeight = dp(40); gravity = Gravity.CENTER
                setOnClickListener { hideLayoutOptions() }
            })
        })
        // Selecting a row previews its settings; this real button is the explicit
        // confirmation, separate from the quieter settings rows underneath.
        val buttonInk = if (Color.luminance(lc) > 0.179f) Color.BLACK else Color.WHITE
        col.addView(android.widget.Button(this).apply {
            text = if (using) "Return to layout" else "Use this layout"
            setAllCaps(false)
            setTextColor(buttonInk)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            minHeight = dp(56)
            minimumHeight = dp(56)
            setPadding(dp(12), dp(12), dp(12), dp(12))
            // A filled layout-colour surface, with contrast and pressed/focused feedback.
            backgroundTintList = null
            background = android.graphics.drawable.RippleDrawable(
                android.content.res.ColorStateList.valueOf((buttonInk and 0x00FFFFFF) or 0x33000000),
                GradientDrawable().apply { setColor(lc); cornerRadius = dp(12).toFloat() },
                GradientDrawable().apply { setColor(Color.WHITE); cornerRadius = dp(12).toFloat() })
            elevation = dp(3).toFloat()
            isFocusable = true
            setOnClickListener { act {} }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            setMargins(dp(2), dp(2), dp(2), dp(12))
        })
        toggle("On-screen controller", "Sticks, D-pad and buttons instead of the touchpad", p.controller) { v ->
            requireEditable { state.profile.controller = v; if (v) state.profile.screen = false; save(); rebuild() }
        }
        toggle("Second screen", "Show a PC window here", p.screen) { v ->
            requireEditable { state.profile.screen = v; if (v) state.profile.controller = false; save(); rebuild() }
        }
        if (p.screen) {
            row("Choose what to show", "A window on your PC, or part of it") { pickScreenSource() }
            row("Picture", "Sharper, or faster on a slow network",
                state.screenQuality.replaceFirstChar { it.uppercase() }) { screenQualityDialog() }
            toggle("Smooth picture", "Off keeps pixel-art games crisp", state.screenSmooth) { v ->
                state.screenSmooth = v; save(); screenView?.smooth = v
            }
        }
        toggle("Keyboard", "Full keyboard along the bottom", p.keyboard) { v ->
            requireEditable { state.profile.keyboard = v; save(); rebuild() }
        }
        if (!p.locked) row("Layout colour", "Its colour in this menu", LayoutColors.nameOf(lc)) { layoutColorDialog() }
        row("On-screen buttons", "Add, move and edit your own buttons") { requireEditable { editing = true; rebuild() } }
        row("Controller button mapping", "Change buttons and sticks") {
            requireEditable { Dialogs.mapping(this, state.profile) { save(); router.profile = state.profile } }
        }
        return col
    }

    private fun drawerContent(): View {
        val s = state.scheme
        val dim = (s.text and 0x00FFFFFF) or 0xA6000000.toInt()
        val faint = (s.text and 0x00FFFFFF) or 0x1F000000
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(16), dp(16), dp(24)) }

        fun header(t: String) = col.addView(TextView(this).apply {
            text = t.uppercase(); setTextColor(dim); textSize = 11.5f; typeface = Typeface.DEFAULT_BOLD
            letterSpacing = 0.1f; setPadding(dp(6), dp(20), 0, dp(8))
        })
        fun card(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(s.surface); cornerRadius = dp(16).toFloat() }
            col.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        fun divider(c: LinearLayout) = c.addView(View(this).apply { setBackgroundColor(faint) },
            LinearLayout.LayoutParams(MATCH_PARENT, 1).apply { marginStart = dp(16) })
        fun texts(title: String, sub: String?) = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(TextView(context).apply { text = title; setTextColor(s.text); textSize = 15f })
            if (sub != null) addView(TextView(context).apply { text = sub; setTextColor(dim); textSize = 12.5f; setPadding(0, dp(2), 0, 0) })
        }
        fun rowBase(c: LinearLayout) = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; setPadding(dp(16), dp(12), dp(14), dp(12)); minimumHeight = dp(52)
            if (c.childCount > 0) divider(c)
            c.addView(this, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        /** A tappable row: title, optional explanation, optional value, and a chevron. Closes the menu, then acts. */
        fun row(c: LinearLayout, title: String, sub: String? = null, value: String? = null, lead: View? = null,
                tint: Int = s.accent, action: () -> Unit): LinearLayout =
            rowBase(c).apply {
                lead?.let { addView(it, LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginEnd = dp(12) }) }
                addView(texts(title, sub), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                if (value != null) addView(TextView(context).apply {
                    text = value; setTextColor(tint); textSize = 13f; setPadding(dp(8), 0, dp(4), 0); maxLines = 1
                })
                addView(TextView(context).apply { text = "›"; setTextColor(dim); textSize = 20f })
                isClickable = true
                foreground = android.graphics.drawable.RippleDrawable(
                    android.content.res.ColorStateList.valueOf(faint), null, null)
                setOnClickListener { closeDrawer { action() } }
            }
        /** An on/off row with a real switch; toggles in place. */
        fun toggle(c: LinearLayout, title: String, sub: String?, on: Boolean, tint: Int = s.accent, change: (Boolean) -> Unit) {
            rowBase(c).apply {
                addView(texts(title, sub), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(android.widget.Switch(context).apply {
                    isChecked = on
                    val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
                    thumbTintList = android.content.res.ColorStateList(states, intArrayOf(tint, s.key))
                    trackTintList = android.content.res.ColorStateList(states,
                        intArrayOf((tint and 0x00FFFFFF) or 0x80000000.toInt(), faint))
                    setOnCheckedChangeListener { _, v -> change(v) }
                })
            }
        }

        // ---- header
        col.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(context).apply { setImageResource(R.mipmap.ic_launcher) }, LinearLayout.LayoutParams(dp(34), dp(34)))
            addView(TextView(context).apply {
                text = "SillyPad"; setTextColor(s.text); textSize = 21f; typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(10), 0, 0, 0)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(TextView(context).apply {
                text = "×"; setTextColor(dim); textSize = 28f; gravity = Gravity.CENTER
                setPadding(dp(10), 0, dp(4), dp(2)); setOnClickListener { closeDrawer() }
                contentDescription = "Close menu"
            })
        })

        // ---- connection: status, and the place to change it
        header("Connection")
        val conn = card()
        rowBase(conn).apply {
            connDot = View(context).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL } }
            addView(connDot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { marginEnd = dp(14) })
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                statusView = TextView(context).apply { textSize = 15f; typeface = Typeface.DEFAULT_BOLD; maxLines = 2 }
                padView = TextView(context).apply { textSize = 12.5f; setPadding(0, dp(2), 0, 0) }
                addView(statusView); addView(padView)
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(TextView(context).apply {
                text = "Change"; setTextColor(s.bg); textSize = 13f; typeface = Typeface.DEFAULT_BOLD
                setPadding(dp(14), dp(7), dp(14), dp(7))
                background = GradientDrawable().apply { setColor(s.accent); cornerRadius = dp(16).toFloat() }
                setOnClickListener { closeDrawer { showConnectDialog() } }
            })
            isClickable = true
            setOnClickListener { closeDrawer { showConnectDialog() } }
        }
        onStatus(lastStatus, lastConnected)
        refreshPadLabel()
        if (lastConnected && myPlayer > 0 && !bridgeOutdated())
            row(conn, "Player number", "Swap places with another player", "Player $myPlayer") { closeDrawer { choosePlayer() } }
        if (bridgeOutdated()) row(conn, "Update the PC's Bridge", "It's ${net.bridgeVersion.ifEmpty { "older than 1.6" }}; this app is ${net.appVersion}",
            "Update") { showPcSetup(updating = true) }
        if (appOutdated()) row(conn, "Update SillyPad", "Your PC has a newer version (${net.bridgeVersion})", "Update") { openAppUpdate() }
        row(conn, "Set up your PC or Steam Deck", "Get SillyPad Bridge onto your computer") { showPcSetup() }

        // ---- layouts
        header("Layouts")
        val lays = card()
        val layouts = state.all
        // An old starter migration or duplicate shortcut can leave identically named built-ins.
        // Keep the active one if applicable; do not remove any saved profiles (Manage layouts still lists them).
        fun canonical(name: String, match: (Profile) -> Boolean): Int {
            val candidates = layouts.indices.filter { layouts[it].name == name && match(layouts[it]) }
            return if (state.current in candidates) state.current else candidates.firstOrNull() ?: -1
        }
        val petIndex = canonical("Pet World") { it.pets }
        val presenterIndex = canonical("Presentation") { it.slides }
        layouts.forEachIndexed { i, prof ->
            if (prof.pets && prof.name == "Pet World" && i != petIndex) return@forEachIndexed
            if (prof.slides && prof.name == "Presentation" && i != presenterIndex) return@forEachIndexed
            val sub = when {
                prof.locked -> "Default: keyboard and touchpad"
                prof.pets -> "Stiffles and Larry's meadow"
                prof.slides -> "A clicker for slides, laser pointer and timer"
                prof.screen -> "A PC window on the phone"
                prof.controller -> "On-screen controller"
                prof.keyboard -> "Touchpad and keyboard"
                else -> "Touchpad"
            }
            val colour = state.colorOf(prof)
            val on = i == state.current
            row(lays, prof.name, sub, if (on) "Using" else null, lead = layoutDot(colour, on, dim), tint = colour) {}.apply {
                setOnClickListener { showLayoutOptions(i, this) }
                if (on) background = GradientDrawable().apply {          // the chosen layout glows in its colour
                    setColor((colour and 0x00FFFFFF) or 0x24000000)
                    cornerRadius = dp(16).toFloat()
                }
            }
        }
        row(lays, "New layout", "Starts as a copy of the current one") { newLayout() }
        // A deleted special layout can be restored here, never by a second shortcut elsewhere.
        if (layouts.none { it.pets })
            row(lays, "Pet World", "A grassy meadow with just the pets") { openPlayground() }
        if (layouts.none { it.slides })
            row(lays, "Presentation", "A clicker for slides, held upright: Next, Back, a laser pointer and a timer") { openPresentation() }
        row(lays, "Manage layouts", "Rename, duplicate or delete") {
            Dialogs.manageProfiles(this, state) { save(); router.profile = state.profile; rebuild() }
        }

        // ---- mouse & controller
        header("Mouse and controller")
        val mc = card()
        row(mc, "Mouse and touchpad", "Speed, acceleration, scrolling", "%.1fx".format(state.sensitivity)) {
            Dialogs.mouseSettings(this, state, apply = { applyMouseSettings(touchpad) }, onDone = { save() })
        }
        row(mc, "Controller", "Which controller to send to the PC",
            gamepads().firstOrNull { it.descriptor == state.controllerDescriptor }?.name ?: "Any") { chooseController() }
        row(mc, "Rumble vibrates", null,
            if (!state.rumbleVibrate) "Off" else listOf("Both", "Controller", "Phone")[state.rumbleTarget.coerceIn(0, 2)]) {
            AlertDialog.Builder(this).setTitle("When a game rumbles, vibrate…")
                .setSingleChoiceItems((Rumble.TARGET_NAMES + "Nothing (glow only)").toTypedArray(),
                    if (!state.rumbleVibrate) 3 else state.rumbleTarget.coerceIn(0, 2)) { d, i ->
                    if (i == 3) state.rumbleVibrate = false else { state.rumbleVibrate = true; state.rumbleTarget = i }
                    save(); d.dismiss()
                }.show()
        }
        toggle(mc, "Split-screen", "Extra controllers on this phone become extra players", state.splitScreen) { v ->
            state.splitScreen = v; save(); applyControllerFilter(); forgetMissingExtras()
            if (!v) { extras.values.forEach { net.sendExtraPad(it.sub, GamepadState().toReport()) }; extras.clear() }
        }
        toggle(mc, "Rumble glow", "Screen edges glow when the game rumbles", state.rumbleGlow) { v -> state.rumbleGlow = v; save() }
        row(mc, "Rumble glow", "How bright the rumble and bass glow is, and its colour",
            "%.1fx · %s".format(state.glowStrength, hueName(state.glowHue))) { glowStrengthDialog() }
        row(mc, "Bass rumble", "Glow (and vibrate) with the bass of what the PC plays",
            listOf("Off", "Glow", "Glow + vibrate")[state.bassMode.coerceIn(0, 2)]) { bassDialog() }
        row(mc, "Test rumble") { testRumble() }

        // ---- pets
        header("Pets")
        val pc = card()
        toggle(pc, "Pets on gamepad layouts", "Cardboard chaos on the on-screen controller: mash buttons and see (taps go through them)",
            state.petsOnPads) { v ->
            state.petsOnPads = v; save()
            attachPets(state.profile); effects?.bringToFront()
            pets().forEach { b -> b.post { b.showOff() } }
        }
        toggle(pc, "Pets on other layouts", "They hang out on top of your touchpad and keyboard screens too",
            state.petsEverywhere) { v ->
            state.petsEverywhere = v; save()
            attachPets(state.profile); effects?.bringToFront()
            pets().forEach { b -> b.post { b.showOff() } }
        }
        toggle(pc, "Floaty gravity", "They drift and bob about like they're on the moon", state.floatGravity) { v ->
            state.floatGravity = v; save(); world.floaty = v
            if (!v) pets().forEach { it.activity() }
        }
        row(pc, "Pet settings", "Noises, volume, size and how they're feeling") { petSettingsDialog() }

        // ---- look and feel
        header("Look and feel")
        val look = card()
        row(look, "Color scheme", null, state.scheme.name) {
            AlertDialog.Builder(this).setTitle("Color scheme")
                .setSingleChoiceItems(SCHEMES.map { it.name }.toTypedArray(), state.schemeIndex) { d, i ->
                    state.schemeIndex = i; save(); d.dismiss(); rebuild(crossfade = true)
                }.show()
        }
        row(look, "Tap bubbles", "Little emoji bubbles where you tap",
            EMOJI_SETS[state.emojiSet.coerceIn(0, EMOJI_SETS.lastIndex)].first.substringBefore(" ")) { chooseEmojiSet() }
        row(look, "Bubble size", null, "%.1fx".format(state.bubbleScale)) { bubbleSizeDialog() }
        row(look, "Animations", "Ripples, key pops, menu and layout transitions",
            listOf("Off", "Subtle", "Full")[state.animations.coerceIn(0, 2)]) {
            AlertDialog.Builder(this).setTitle("Animations")
                .setSingleChoiceItems(arrayOf("Off", "Subtle", "Full"), state.animations) { d, i ->
                    state.animations = i; Fx.level = i; save(); d.dismiss()
                }.show()
        }

        // ---- sharing
        header("Share layouts")
        val sh = card()
        row(sh, "Show QR code", "A friend scans it to get this layout") { showQr(state.profile) }
        row(sh, "Scan a QR code") { scanQr() }
        row(sh, "Send as text", "Messages, email, Discord…") { shareText(state.profile) }
        row(sh, "Paste a layout code") { pasteCode() }

        // ---- advanced
        header("Advanced")
        val adv = card()
        toggle(adv, "Low-latency mode", "Keeps the connection awake; uses a little more battery", state.keepAwake) { v ->
            state.keepAwake = v; hid.keepAwake = v; save()
        }
        row(adv, "Connection diagnostics", "Details to share if something isn't working") { showDiagnostics() }

        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
        col.addView(TextView(this).apply {
            text = "SillyPad $version"; setTextColor(dim); textSize = 12f; gravity = Gravity.CENTER
            setPadding(0, dp(20), 0, 0)
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        return col
    }

    // ---------- Back: closes the menu / leaves edit mode; otherwise leaves the app as usual ----------
    // Android 13+ (and always on Android 16) uses OnBackInvokedCallback; it's registered only while
    // there is something for Back to close, so Back keeps its normal meaning the rest of the time.

    private var backCallback: android.window.OnBackInvokedCallback? = null

    private fun handleBack(): Boolean {
        when {
            layoutFlyout != null -> hideLayoutOptions()
            drawer != null -> closeDrawer()
            editing -> { editing = false; rebuild() }
            else -> return false
        }
        return true
    }

    private fun updateBackHandling() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val needed = drawer != null || editing
        val d = onBackInvokedDispatcher
        if (needed && backCallback == null) {
            val cb = android.window.OnBackInvokedCallback { handleBack(); updateBackHandling() }
            d.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, cb)
            backCallback = cb
        } else if (!needed) {
            backCallback?.let { d.unregisterOnBackInvokedCallback(it) }
            backCallback = null
        }
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onBackPressed() {            // Android 12 and older
        if (!handleBack()) super.onBackPressed()
    }

    // ============================================================ layouts

    private fun switchProfile(i: Int) {
        state.current = i; save()
        editing = false
        router.profile = state.profile   // releases anything held by the old layout
        rebuild(crossfade = true)
    }

    private fun uniqueName(base: String): String {
        val names = state.all.map { it.name }.toSet()
        if (base !in names) return base
        var n = 2
        while ("$base ($n)" in names) n++
        return "$base ($n)"
    }

    /** A layout's colour dot in the menu: filled when it's the one in use, a ring otherwise. */
    private fun layoutDot(colour: Int, filled: Boolean, ring: Int) = View(this).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            if (filled) { setColor(colour); setStroke(dp(2), (colour and 0x00FFFFFF) or 0x66000000) }
            else { setColor((colour and 0x00FFFFFF) or 0x33000000); setStroke(dp(2), colour) }
        }
    }

    private fun blend(a: Int, b: Int, t: Float): Int {
        fun ch(sh: Int) = (((a shr sh) and 255) * (1 - t) + ((b shr sh) and 255) * t).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (ch(16) shl 16) or (ch(8) shl 8) or ch(0)
    }

    private fun layoutColorDialog() {
        val p = state.profile
        val current = LayoutColors.COLORS.indexOf(state.colorOf(p))
        val items = LayoutColors.NAMES.mapIndexed { i, n ->
            android.text.SpannableString("●  $n").apply {
                setSpan(android.text.style.ForegroundColorSpan(LayoutColors.COLORS[i]), 0, 1, 0)
            }
        }.toTypedArray<CharSequence>()
        AlertDialog.Builder(this).setTitle("Colour for ${p.name}")
            .setSingleChoiceItems(items, current) { d, i -> p.color = LayoutColors.COLORS[i]; save(); d.dismiss() }
            .show()
    }

    private fun newLayout(onCreated: (() -> Unit)? = null) {
        val suggested = uniqueName(if (state.profile.locked) "My layout" else "${state.profile.name} copy")
        Dialogs.askText(this, "Name for the new layout", suggested) { name ->
            state.profiles.add(state.profile.duplicate(uniqueName(name)))
            switchProfile(state.all.lastIndex)
            onCreated?.invoke()
        }
    }

    /** Keyboard & Mouse is the fixed default. Offer an editable copy instead of changing it. */
    private fun requireEditable(then: () -> Unit) {
        if (!state.profile.locked) { then(); return }
        AlertDialog.Builder(this).setTitle("Keyboard & Mouse is the default")
            .setMessage("The default layout always stays the same, so you can get back to a plain keyboard and mouse. " +
                "Make your own copy to customize?")
            .setPositiveButton("Make a copy") { _, _ -> newLayout(then) }
            .setNegativeButton("Cancel", null).show()
    }

    // ============================================================ sharing

    private fun showQr(p: Profile) {
        val code = Share.encode(p)
        val size = (minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels) * 0.7f).toInt()
        val img = ImageView(this).apply {
            setImageBitmap(Share.qrBitmap(code, size)); setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8)); adjustViewBounds = true
        }
        val box = FrameLayout(this).apply {
            addView(img, FrameLayout.LayoutParams(size, size, Gravity.CENTER)); setPadding(0, dp(8), 0, 0)
        }
        AlertDialog.Builder(this).setTitle("Share \"${p.name}\"")
            .setMessage("On the other phone, open SillyPad's menu → \"Scan a QR code to import\".")
            .setView(box)
            .setPositiveButton("Close", null)
            .setNeutralButton("Send as text") { _, _ -> shareText(p) }
            .show()
    }

    private fun shareText(p: Profile) {
        val text = "SillyPad layout \"${p.name}\". Copy this whole message, then in SillyPad choose " +
            "\"Import a pasted layout code\" (or share it straight to SillyPad):\n\n${Share.encode(p)}"
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "SillyPad layout: ${p.name}")
            .putExtra(Intent.EXTRA_TEXT, text), "Send layout"))
    }

    private fun scanQr() {
        IntentIntegrator(this)
            .setDesiredBarcodeFormats(IntentIntegrator.QR_CODE)
            .setPrompt("Point at a SillyPad layout QR code")
            .setBeepEnabled(false)
            .initiateScan()
    }

    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val r = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (r != null) { r.contents?.let { importCode(it) }; return }
        super.onActivityResult(requestCode, resultCode, data)
    }

    private fun pasteCode() {
        val clip = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).primaryClip
        val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString().orEmpty()
        Dialogs.askText(this, "Paste a layout code", if (text.contains("SILLYPAD1:")) text else "") { importCode(it) }
    }

    /** Text shared to SillyPad from another app (Messages, email, Discord…). */
    private fun handleIncoming(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            intent.getStringExtra(Intent.EXTRA_TEXT)?.let { root.post { importCode(it) } }
            intent.action = null   // don't import again on rotation/recreate
        }
    }

    private fun importCode(text: String) {
        val p = Share.decode(text)
        if (p == null) {
            Toast.makeText(this, "That isn't a SillyPad layout code", Toast.LENGTH_LONG).show(); return
        }
        p.name = uniqueName(p.name)
        val remaps = (0 until Pad.COUNT).count { p.mapping[it] != Action.pad(it) }
        AlertDialog.Builder(this).setTitle("Import \"${p.name}\"?")
            .setMessage("${p.buttons.size} on-screen buttons · $remaps controller remaps · keyboard ${if (p.keyboard) "shown" else "hidden"}\n" +
                "Left stick: ${p.leftStick.label} · Right stick: ${p.rightStick.label}")
            .setPositiveButton("Import & use") { _, _ -> state.profiles.add(p); switchProfile(state.all.lastIndex) }
            .setNeutralButton("Import") { _, _ -> state.profiles.add(p); save() }
            .setNegativeButton("Cancel", null).show()
    }

    // ============================================================ effects

    /** The camera hole in [v]'s own coordinates, if it overlaps the view. */
    private fun holeIn(v: View): android.graphics.RectF? {
        val loc = IntArray(2); v.getLocationInWindow(loc)
        for (h in cutoutHoles) {
            val r = android.graphics.RectF(h); r.offset(-loc[0].toFloat(), -loc[1].toFloat())
            if (r.right > 0 && r.left < v.width && r.bottom > 0 && r.top < v.height) return r
        }
        return null
    }

    /** Keeps the "Menu: tap here" bubble beside the Menu button. */
    private fun placeMenuHint() {
        val b = menuHint ?: return
        val mb = menuButton ?: return
        b.post {
            val loc = IntArray(2); val rootLoc = IntArray(2)
            mb.getLocationInWindow(loc); root.getLocationInWindow(rootLoc)
            val x = (loc[0] - rootLoc[0]).toFloat(); val y = (loc[1] - rootLoc[1]).toFloat()
            b.x = if (stripLeft) x + mb.width + dp(6) else x - b.width - dp(6)
            b.y = y + (mb.height - b.height) / 2f
        }
    }

    private fun applyMouseSettings(t: TouchpadView?) {
        t?.let {
            it.sensitivity = state.sensitivity; it.accel = state.accel
            it.scrollSpeed = state.scrollSpeed; it.naturalScroll = state.naturalScroll
        }
        wheel?.scrollSpeed = state.scrollSpeed
        if (::router.isInitialized) router.sensitivity = state.stickSpeed
    }

    private fun glowColorOf(hue: Float): Int? = if (hue < 0f) null else Color.HSVToColor(floatArrayOf(hue, 0.85f, 1f))
    private fun hueName(hue: Float) = when {
        hue < 0f -> "Theme colour"
        hue < 15f || hue >= 345f -> "Red"; hue < 40f -> "Orange"; hue < 65f -> "Yellow"; hue < 150f -> "Green"
        hue < 190f -> "Cyan"; hue < 250f -> "Blue"; hue < 290f -> "Purple"; else -> "Pink"
    }

    /** Glow strength and colour, previewed live with a test pulse while you drag. */
    private fun glowStrengthDialog() {
        var lastPreview = 0L
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), 0, dp(20), 0) }
        fun preview() {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastPreview > 500) {                       // a short preview pulse
                lastPreview = now
                effects?.rumble(0.8f, 0.8f); root.postDelayed({ effects?.rumble(0f, 0f) }, 350)
            }
        }
        box.addView(Dialogs.slider(this, "Glow strength", 0.2f, 2f, state.glowStrength, { "%.1fx".format(it) }) { v ->
            state.glowStrength = v; effects?.glowStrength = v; preview()
        })
        // colour: all the way left is the colour scheme's own; then round the rainbow
        box.addView(Dialogs.slider(this, "Colour", -1f, 360f, state.glowHue, { hueName(if (it < 0f) -1f else it) }) { v ->
            state.glowHue = if (v < 0f) -1f else v; effects?.glowColor = glowColorOf(state.glowHue); preview()
        })
        Dialogs.showTryItDialog(this, "Rumble glow", box) { save() }
    }

    /** Bass rumble: off / glow / glow + vibrate, and how sensitive it is. */
    private fun bassDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), 0) }
        box.addView(TextView(this).apply {
            text = "Pulses with the deep bass (explosions, engines, subwoofer-heavy music) of whatever your PC or " +
                "Steam Deck is playing. The PC only sends how strong the bass is; no sound leaves your computer."
            textSize = 13f; alpha = 0.8f
        })
        val group = android.widget.RadioGroup(this)
        listOf("Off", "Glow only", "Glow + vibrate").forEachIndexed { i, t ->
            group.addView(android.widget.RadioButton(this).apply { text = t; id = 500 + i; isChecked = state.bassMode == i })
        }
        group.setOnCheckedChangeListener { _, id ->
            state.bassMode = (id - 500).coerceIn(0, 2)
            net.sendBassWanted(state.bassMode > 0)
            if (state.bassMode == 0) effects?.bass(0f)
        }
        box.addView(group)
        box.addView(Dialogs.slider(this, "Sensitivity", 0.3f, 3f, state.bassSensitivity, { "%.1fx".format(it) }) { v ->
            state.bassSensitivity = v
        })
        box.addView(TextView(this).apply {
            text = if (bridgeOutdated()) "Your PC's SillyPad Bridge is too old for bass rumble: update it (menu → Set up your PC)."
                   else "Needs SillyPad Bridge 1.5 or newer on the computer, connected over Wi-Fi."
            textSize = 12f; alpha = 0.6f; setPadding(0, dp(8), 0, 0)
        })
        Dialogs.showTryItDialog(this, "Bass rumble", box) { save() }
    }

    /** Size slider that pops sample bubbles while you drag, so you see the size live. */
    private fun bubbleSizeDialog() {
        var lastSample = 0L
        val pad = dp(20)
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, 0, pad, 0) }
        box.addView(Dialogs.slider(this, "Bubble size", 0.4f, 3f, state.bubbleScale, { "%.1fx".format(it) }) { v ->
            state.bubbleScale = v
            effects?.bubbleScale = v
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastSample > 180) {                     // a sample bubble a few times a second
                lastSample = now
                val e = effects ?: return@slider
                e.sample(e.width * (0.25f + Math.random().toFloat() * 0.3f), e.height * 0.75f, EMOJI_SETS[1].second)
            }
        })
        if (state.emojiSet == 0) box.addView(TextView(this).apply {
            text = "Tap bubbles are off: pick a set under Effects → Tap bubbles to see them when you tap."
            textSize = 12f; alpha = 0.7f
        })
        Dialogs.showTryItDialog(this, "Bubble size", box) { save() }
    }

    // ---------- Second screen ----------

    private val screenListener = object : ScreenLink.Listener {
        override fun onScreenFrame(bmp: android.graphics.Bitmap, done: () -> Unit) {
            screenView?.show(bmp); done()
        }
        override fun onScreenStatus(text: String) {
            screenView?.let { if (text.startsWith("Showing")) it.status = text else { it.status = text; it.clear() } }
        }
        override fun onScreenList(windows: List<Pair<String, String>>) {
            if (!pickingSource || isFinishing) return
            pickingSource = false
            if (windows.isEmpty()) { Toast.makeText(this@MainActivity, "No windows found on the PC", Toast.LENGTH_LONG).show(); return }
            AlertDialog.Builder(this@MainActivity).setTitle("Show which window?")
                .setItems(windows.map { it.second }.toTypedArray()) { _, i ->
                    val (id, title) = windows[i]
                    val parts = listOf("all" to "Whole window", "bottom" to "Bottom half (DS touch screen)", "top" to "Top half",
                        "left" to "Left half", "right" to "Right half")
                    AlertDialog.Builder(this@MainActivity).setTitle(title)
                        .setItems(parts.map { it.second }.toTypedArray()) { _, j ->
                            screenLink?.select(id, parts[j].first, state.screenQuality, title)
                        }.show()
                }
                .setNegativeButton("Cancel", null).show()
        }
    }

    /** The second-screen connection runs while a second-screen layout is up and the PC is connected. */
    private fun updateScreenLink() {
        if (!ready) return
        val sv = screenView
        val target = net.target
        val bridgeTooOld = net.connected && net.bridgeVersion.isNotEmpty() && older(net.bridgeVersion, "2.0.0") ||
            net.connected && net.bridgeVersion.isEmpty()
        val want = sv != null && state.connectionMode == MODE_WIFI && net.connected && target != null && !bridgeTooOld
        if (want) {
            val link = screenLink ?: ScreenLink(state.phoneId, screenListener).also { screenLink = it }
            sv!!.link = link
            link.start(target!!)
        } else {
            screenLink?.stop()
            sv?.clear()
            sv?.status = when {
                state.connectionMode != MODE_WIFI -> "The second screen works in Wi-Fi mode: menu → Change → Use Wi-Fi instead."
                !net.connected -> "Connect to your PC to see its screen here."
                bridgeTooOld -> "Your PC is running an old SillyPad Bridge (" + net.bridgeVersion.ifEmpty { "before 1.6" } +
                    "), which has no second screen. Update it: menu → Update the PC's Bridge."
                else -> "Connecting…"
            }
        }
    }

    private fun pickScreenSource() {
        val link = screenLink
        if (link == null || !link.active) {
            Toast.makeText(this, screenView?.status ?: "Connect to your PC first", Toast.LENGTH_LONG).show(); return
        }
        pickingSource = true
        link.requestList()
        root.postDelayed({ if (pickingSource) { pickingSource = false
            Toast.makeText(this, "The PC didn't answer. Is SillyPad Bridge 2.0 running?", Toast.LENGTH_LONG).show() } }, 4000)
    }

    private fun screenQualityDialog() {
        val opts = listOf("sharp" to "Sharp (good Wi-Fi or USB)", "balanced" to "Balanced", "fast" to "Fast (busy or slow network)")
        AlertDialog.Builder(this).setTitle("Second screen picture")
            .setSingleChoiceItems(opts.map { it.second }.toTypedArray(), opts.indexOfFirst { it.first == state.screenQuality }.coerceAtLeast(0)) { d, i ->
                state.screenQuality = opts[i].first; save(); d.dismiss()
                Toast.makeText(this, "Applies the next time you choose what to show", Toast.LENGTH_SHORT).show()
            }.show()
    }

    // ---------- Stiffles / Larry ----------

    /** Puts the right pets on screen: the playground's in the Pets layout, otherwise the "every layout" choice. */
    private fun attachPets(p: Profile) {
        rememberPets()
        val want = if (p.pets || (if (p.controller) state.petsOnPads else state.petsEverywhere)) petList(state.playPets) else emptyList()
        world.playground = p.pets
        world.floaty = state.floatGravity
        meadow?.let { (it.parent as? ViewGroup)?.removeView(it) }
        meadow = if (p.pets) PetMeadowView(this, world, state.scheme).also { m ->
            root.addView(m, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))           // behind everything
            world.floorInset = m.grassHeight * 0.45f
        } else null
        if (!p.pets) world.floorInset = 0f
        for (who in petViews.keys.toList()) if (who !in want) { petViews.remove(who)?.let { (it.parent as? ViewGroup)?.removeView(it) } }
        toys?.let { (it.parent as? ViewGroup)?.removeView(it) }
        toys = if (p.pets) PetToysView(this, world).also { root.addView(it, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)) } else null
        if (!p.pets) world.toys.clear()
        buddyVoice.enabled = state.buddySounds; buddyVoice.volume = state.buddyVolume
        // Pet World in 3D: one see-through 3D layer draws the pets; the pet views keep the physics and glyphs.
        pets3d?.let { (it.parent as? ViewGroup)?.removeView(it) }
        // A phone whose graphics can't run it crashes in native code (no exception to catch). So: note that we're
        // trying, clear the note once frames have drawn (or the 3D view closes normally), and if the app starts with
        // the note still there, 3D crashed last time: switch this phone to the cardboard pets.
        val guard = getSharedPreferences("pets3d", MODE_PRIVATE)
        if (p.pets && state.pets3d && guard.getBoolean("trying", false)) {
            state.pets3d = false; state.save(this)
            guard.edit().putBoolean("trying", false).commit()
            Toast.makeText(this, "3D pets didn't work on this phone, so Pet World uses the cardboard ones. " +
                "You can try 3D again in Menu → Pets.", Toast.LENGTH_LONG).show()
        }
        val use3d = p.pets && state.pets3d && Pet3DView.available()
        if (use3d) guard.edit().putBoolean("trying", true).commit()
        pets3d = if (use3d) runCatching {
            Pet3DView(this, world) { guard.edit().putBoolean("trying", false).apply() }
        }.getOrNull()?.also { v ->
            root.addView(v, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            v.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {}
                override fun onViewDetachedFromWindow(v: View) { guard.edit().putBoolean("trying", false).apply() }
            })
        } else null
        if (use3d && pets3d == null) guard.edit().putBoolean("trying", false).apply()
        for (who in want) {
            val b = petViews[who] ?: BuddyView(this, who, buddyVoice, state.buddyLove(who), world).also { petViews[who] = it }
            (b.parent as? ViewGroup)?.removeView(b)
            b.sizeScale = state.buddySize * (if (p.pets) 1.6f else 1f)
            b.render3d = pets3d != null
            root.addView(b, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
    }

    /** The Pets layout's toolbar: treats, the ball, and who's playing. */
    private fun petToolbar(): View {
        val s = state.scheme
        fun chip(label: String, on: Boolean = false, click: (TextView) -> Unit) = TextView(this).apply {
            text = label; textSize = 13f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            fun paint(active: Boolean) {
                setTextColor(if (active) s.bg else s.text)
                background = GradientDrawable().apply { setColor(if (active) s.accent else s.surface); cornerRadius = dp(16).toFloat() }
            }
            paint(on)
            setOnClickListener { click(this); if (tag == "toggle") paint(isSelected) }
        }
        fun toggleChip(label: String, who: Int) = chip(label, (state.playPets and who) != 0) { v ->
            val next = state.playPets xor who
            if (next == 0) { Toast.makeText(this, "Somebody has to play!", Toast.LENGTH_SHORT).show(); return@chip }
            state.playPets = next; save(); v.isSelected = (next and who) != 0
            attachPets(state.profile); effects?.bringToFront()
            petViews[who]?.post { petViews[who]?.showOff() }
        }.apply { tag = "toggle"; isSelected = (state.playPets and who) != 0 }
        return LinearLayout(this).apply {
            val lp = { LinearLayout.LayoutParams(WRAP_CONTENT, dp(34)).apply { marginEnd = dp(8) } }
            addView(chip("🍎 Treat") { toys?.dropTreat() }, lp())
            addView(chip("⚽ Ball") { toys?.throwBall() }, lp())
            addView(chip("✨ Power") { toys?.spawnPowerUp() }, lp())
            addView(chip("🌗") { DayCycle.skip(3f) }, lp())   // skip ahead 3 hours, fading through them
            addView(toggleChip("Stiffles", BUDDY_STIFFLES), lp())
            addView(toggleChip("Larry", BUDDY_LARRY), lp())
            addView(chip("3D", state.pets3d) { v ->
                if (!state.pets3d && !Pet3DView.available()) {
                    Toast.makeText(this@MainActivity, "This phone can't show 3D pets", Toast.LENGTH_SHORT).show(); return@chip
                }
                state.pets3d = !state.pets3d; save(); v.isSelected = state.pets3d
                attachPets(state.profile); effects?.bringToFront()
            }.apply { tag = "toggle"; isSelected = state.pets3d }, lp())
            addView(chip("Floaty", state.floatGravity) { v ->
                state.floatGravity = !state.floatGravity; save(); world.floaty = state.floatGravity; v.isSelected = state.floatGravity
            }.apply { tag = "toggle"; isSelected = state.floatGravity }, lp())
            addView(chip("Clear") { toys?.clear() }, lp())
        }
    }

    /** Switch to the Pets layout (adding it back if it was deleted). */
    private fun openPresentation() {
        var i = state.all.indexOfFirst { it.slides }
        if (i < 0) { state.profiles.add(Profile.presentation()); i = state.all.lastIndex; save() }
        switchProfile(i)
    }

    private fun openPlayground() {
        var i = state.all.indexOfFirst { it.pets }
        if (i < 0) { state.profiles.add(Profile.petPlayground()); i = state.all.lastIndex; save() }
        switchProfile(i)
    }

    // Mashing: 7 presses within 1.6 s on one side of the screen makes the pets head-butt that side.
    private val mashTimes = ArrayDeque<Pair<Long, Int>>()
    private fun mash(side: Int) {
        if (petViews.isEmpty()) return
        val now = android.os.SystemClock.uptimeMillis()
        mashTimes.addLast(now to side)
        while (mashTimes.isNotEmpty() && now - mashTimes.first().first > 1600) mashTimes.removeFirst()
        if (mashTimes.size >= 7) {
            val s = if (mashTimes.sumOf { it.second } < 0) -1 else 1
            mashTimes.clear()
            pets().forEach { it.mashed(s) }
        }
    }

    /** Controller buttons count as mashing too: left-hand buttons mean the left side. */
    private fun mashKey(e: KeyEvent) {
        if (e.action != KeyEvent.ACTION_DOWN || e.repeatCount != 0 || !KeyEvent.isGamepadButton(e.keyCode) && e.keyCode !in
            KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT) return
        val left = e.keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT || e.keyCode in setOf(
            KeyEvent.KEYCODE_BUTTON_L1, KeyEvent.KEYCODE_BUTTON_L2, KeyEvent.KEYCODE_BUTTON_THUMBL, KeyEvent.KEYCODE_BUTTON_SELECT)
        mash(if (left) -1 else 1)
    }

    /** Keep how much each pet likes you, so they remember next time. */
    private fun rememberPets() { pets().forEach { state.setBuddyLove(it.who, it.brain.affection) } }

    override fun onResume() {
        super.onResume()
        if (ready) { updateScreenLink(); world.resume() }
    }

    override fun onPause() {
        super.onPause()
        if (ready) { controllerView?.reset(); screenLink?.stop(); world.pause() }      // no streaming, no sensors in the background
        if (ready && petViews.isNotEmpty()) { rememberPets(); state.save(this) }
    }

    private fun petSettingsDialog() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), 0) }
        for (b in pets()) box.addView(TextView(this).apply {
            text = "${Puppets.NAMES[b.who].substringBefore(" ")}: ${b.describe()}"
            textSize = 14f; typeface = Typeface.DEFAULT_BOLD; setPadding(0, 0, 0, dp(4))
        })
        box.addView(TextView(this).apply {
            text = "Tilt the phone and they tumble that way. Scratch their heads and they warm up to you (they remember); " +
                "annoy them and they sulk, or worse. In the Pets playground you can pick them up and throw them, " +
                "drop treats and throw a ball."
            textSize = 13f; alpha = 0.8f; setPadding(0, dp(4), 0, 0)
        })
        box.addView(android.widget.CheckBox(this).apply {
            text = "Noises"; isChecked = state.buddySounds
            setOnCheckedChangeListener { _, v -> state.buddySounds = v; buddyVoice.enabled = v; if (v) pets().firstOrNull()?.showOff() }
        })
        var lastPreview = 0L
        box.addView(Dialogs.slider(this, "Volume", 0f, 1f, state.buddyVolume, { "${(it * 100).toInt()}%" }) { v ->
            state.buddyVolume = v; buddyVoice.volume = v
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastPreview > 700) { lastPreview = now; pets().firstOrNull()?.showOff() }
        })
        box.addView(Dialogs.slider(this, "Size", 0.5f, 2f, state.buddySize, { "%.1fx".format(it) }) { v ->
            state.buddySize = v; pets().forEach { it.sizeScale = v * (if (state.profile.pets) 1.6f else 1f) }
        })
        Dialogs.showTryItDialog(this, "Pets", box) { save() }
    }

    private fun chooseEmojiSet() {
        AlertDialog.Builder(this).setTitle("Tap bubbles")
            .setSingleChoiceItems(EMOJI_SETS.map { it.first }.toTypedArray(), state.emojiSet) { d, i ->
                state.emojiSet = i; save()
                effects?.emojis = EMOJI_SETS[i].second
                d.dismiss()
            }.show()
    }

    /** Rumble from the PC (via the rumble report) or from the test button. */
    private fun rumbleControllers() = gamepads()
        .filter { state.controllerDescriptor.isEmpty() || it.descriptor == state.controllerDescriptor }

    /** Rumble from the PC (via the bridge) or from the test. Returns what vibrated. */
    private fun doRumble(big: Float, small: Float): String {
        if (state.rumbleGlow) effects?.rumble(big, small)
        pets().forEach { it.rumble(big, small) }
        return if (state.rumbleVibrate) Rumble.apply(this, state.rumbleTarget, rumbleControllers(), big, small) else "nothing"
    }

    override fun onRumble(big: Float, small: Float) { doRumble(big, small) }

    /** Big motor, then small motor, then both, then stop: shows the left/right glow. Says what vibrated. */
    private fun testRumble() {
        val what = doRumble(1f, 0f)
        val pads = rumbleControllers()
        val note = when {
            !state.rumbleVibrate -> "Vibration is off (glow only)."
            pads.isNotEmpty() && pads.none { Rumble.controllerCanRumble(it) } && state.rumbleTarget != Rumble.PHONE ->
                "Vibrating: $what. Your controller (${pads.first().name}) doesn't let Android use its rumble motors, " +
                    "so it can't vibrate from the phone."
            else -> "Vibrating: $what."
        }
        Toast.makeText(this, note, Toast.LENGTH_LONG).show()
        val steps = listOf(700L to (0f to 1f), 1400L to (1f to 1f), 2100L to (0f to 0f))
        steps.forEach { (at, lv) -> root.postDelayed({ doRumble(lv.first, lv.second) }, at) }
    }

    // ============================================================ custom buttons

    private fun addButton() = editButton(CustomButton("New", Action.key(KeyMap.ESC), 0.5f, 0.5f, 64), true)

    private fun editButton(b: CustomButton, isNew: Boolean) {
        Dialogs.editButton(this, b, isNew,
            onSave = { if (isNew) state.profile.buttons.add(b); save(); rebuild() },
            onDelete = { state.profile.buttons.remove(b); save(); rebuild() })
    }

    // ============================================================ PC connection

    // ============================================================ Wi-Fi mode

    override fun onNetStatus(text: String, connected: Boolean) {
        if (state.connectionMode == MODE_WIFI) onStatus(text, connected)
    }

    override fun onNetRumble(big: Float, small: Float) { doRumble(big, small) }

    private var lastBassPulse = 0L
    private var lastBass = 0f

    override fun onNetBass(level: Float) {
        if (state.bassMode == 0) return
        val l = (level * state.bassSensitivity).coerceIn(0f, 1f)
        effects?.bass(l)
        pets().forEach { it.bass(l) }
        if (state.bassMode == 2) {
            // Buzz on bass hits: when the bass jumps up past the threshold (not continuously).
            val now = android.os.SystemClock.uptimeMillis()
            if (l > 0.45f && (lastBass <= 0.45f || now - lastBassPulse > 160)) {
                lastBassPulse = now
                Rumble.pulse(this, state.rumbleTarget, rumbleControllers(), l, (40 + 60 * l).toLong())
            }
        }
        lastBass = l
    }

    override fun onBridgeConnected(bridge: NetLink.Bridge) {
        val enc = bridge.encode()
        if (state.lastBridge != enc) { state.lastBridge = enc; save() }
        sentLayoutNames = null; shareLayoutNames()
        net.sendBassWanted(state.bassMode > 0)
        root.postDelayed({ checkVersions() }, 600)     // after the player number has arrived
    }

    // ---------- game rules from the PC: switch layout while a game is in front ----------

    private var sentLayoutNames: List<String>? = null
    private var layoutBeforeGame: String? = null      // what to go back to when the game closes

    /** Keeps the PC's list of our layouts up to date (it offers them in its game rules). */
    private fun shareLayoutNames() {
        if (!::net.isInitialized || !net.connected) return
        val names = state.all.map { it.name }
        if (names == sentLayoutNames) return
        sentLayoutNames = names
        net.sendLayoutNames(names)
    }

    override fun onNetSwitchLayout(layout: String, program: String) {
        if (layout.isEmpty()) {                        // the game closed: back to what you had
            val back = layoutBeforeGame ?: return
            layoutBeforeGame = null
            val i = state.all.indexOfFirst { it.name == back }
            if (i >= 0 && i != state.current) switchProfile(i)
            return
        }
        val i = state.all.indexOfFirst { it.name.equals(layout, ignoreCase = true) }
        if (i < 0 || i == state.current) return
        if (layoutBeforeGame == null) layoutBeforeGame = state.profile.name
        switchProfile(i)
        Toast.makeText(this, (if (program.isNotEmpty()) "$program: " else "") + "switched to ${state.profile.name}",
            Toast.LENGTH_SHORT).show()
    }

    private fun switchMode(mode: Int) {
        state.connectionMode = mode; save()
        recreate()                                  // restart cleanly in the new mode
    }

    /** Wi-Fi mode: find SillyPad Bridge on any network the phone is on and connect. */
    private fun showWifiConnect() {
        Toast.makeText(this, "Searching for SillyPad Bridge…", Toast.LENGTH_SHORT).show()
        net.discover { found ->
            if (isFinishing) return@discover
            val current = net.target
            val labels = found.map { b ->
                "💻  ${b.name}  (${b.host})" + (if (net.connected && current?.id == b.id) "  ✓ connected" else "")
            } + listOf("🔄  Search again", "📶  Use it anywhere (hotspot / USB)…", "⌨  Enter the PC's address…",
                       "📥  Set up your PC / Steam Deck (get SillyPad Bridge)…", "🩺  Connection diagnostics…",
                       "🔵  Use Bluetooth instead (phones that support it)", "⏏  Disconnect")
            AlertDialog.Builder(this)
                .setTitle(if (found.isEmpty()) "No PC found yet" else "Connect to a PC (Wi-Fi)")
                .setItems(labels.toTypedArray()) { _, i ->
                    when (i - found.size) {
                        in Int.MIN_VALUE..-1 -> net.connectTo(found[i])
                        0 -> showWifiConnect()
                        1 -> showAnywhereHelp()
                        2 -> Dialogs.askText(this, "PC address (shown in SillyPad Bridge's log)", "") { text ->
                            val host = text.substringBefore(":").trim()
                            val port = text.substringAfter(":", "").toIntOrNull() ?: NetLink.PORT
                            if (host.isNotEmpty()) net.connectTo(NetLink.Bridge(host, port, "", host))
                        }
                        3 -> showPcSetup()
                        4 -> showDiagnostics()
                        5 -> switchMode(MODE_BLUETOOTH)
                        else -> net.disconnect()
                    }
                }.show()
        }
    }

    private fun openHotspotSettings() {
        val tries = listOf(Intent("android.settings.TETHER_SETTINGS"),
            Intent().setClassName("com.android.settings", "com.android.settings.TetherSettings"),
            Intent(Settings.ACTION_WIRELESS_SETTINGS))
        for (t in tries) if (runCatching { startActivity(t) }.isSuccess) return
    }

    private fun showAnywhereHelp() {
        AlertDialog.Builder(this).setTitle("Use SillyPad anywhere")
            .setMessage("No router or internet needed. Your input never leaves the phone and PC, so it uses no mobile data.\n\n" +
                "Phone hotspot (wireless):\n" +
                "1. Turn on this phone's hotspot.\n" +
                "2. Connect the PC / Steam Deck to the hotspot's Wi-Fi.\n" +
                "3. SillyPad finds it by itself.\n\n" +
                "USB cable (lowest latency):\n" +
                "1. Plug the phone into the PC.\n" +
                "2. Turn on USB tethering (same settings page as the hotspot).\n" +
                "3. SillyPad finds it by itself.\n\n" +
                "Windows: if a firewall question appears for SillyPad Bridge, allow it on Public networks too " +
                "(hotspots usually count as public).")
            .setPositiveButton("Open hotspot settings") { _, _ -> openHotspotSettings() }
            .setNegativeButton("Close", null).show()
    }

    // ---------- Set up your PC: hand SillyPad Bridge to the computer straight from the phone ----------

    private var shareServer: BridgeShare.Server? = null

    private fun showPcSetup(updating: Boolean = false) {
        val pad = dp(20)
        val status = TextView(this).apply { textSize = 13f; setPadding(0, dp(10), 0, 0) }
        val addrs = TextView(this).apply {
            textSize = 18f; typeface = Typeface.MONOSPACE; setTextIsSelectable(true); setPadding(0, dp(8), 0, 0)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(pad, dp(4), pad, 0)
            addView(TextView(context).apply {
                text = "SillyPad needs the free SillyPad Bridge on your PC or Steam Deck. No cable needed:\n" +
                    "1. Put the computer on the same network as this phone (Wi-Fi, this phone's hotspot, or USB tethering).\n" +
                    "2. In the computer's web browser, type this address:"
                textSize = 14f
            })
            addView(addrs)
            addView(status)
            if (updating) addView(TextView(context).apply {
                text = "Updating: your PC is running an older SillyPad Bridge (" + net.bridgeVersion.ifEmpty { "before 1.6" } +
                    "). Download the new SillyPadBridge.exe from the address above and run it: it stops the old one and replaces it. " +
                    "From 2.3.1 on, the bridge's icon by the clock shows its version, and Settings → Apps lists it (with Uninstall)."
                textSize = 13f; setPadding(0, dp(12), 0, 0); setTextColor(state.scheme.accent)
            })
        }
        val dialog = AlertDialog.Builder(this).setTitle(if (updating) "Update the PC's SillyPad Bridge" else "Set up your PC / Steam Deck")
            .setView(ScrollView(this).apply { addView(box) })
            .setNeutralButton("Send link instead") { _, _ -> shareReleaseLink() }
            .setNegativeButton("Close", null)
            .setOnDismissListener { shareServer?.stop(); shareServer = null }
            .create()
        dialog.show()

        fun serve(note: String?) {
            val srv = shareServer ?: BridgeShare.Server(applicationContext).also { shareServer = it }
            if (!srv.running && !srv.start()) { status.text = "Couldn't start sharing on this phone. Use \"Send link instead\"."; return }
            val list = BridgeShare.addresses(srv.port)
            addrs.text = if (list.isEmpty())
                "(no network yet)"
            else list.joinToString("\n") { (url, kind) -> "$url\n   ↳ $kind" }
            status.text = if (list.isEmpty())
                "This phone isn't on a network the computer can reach. Join the same Wi-Fi, or turn on the hotspot or USB tethering, then open this again."
            else "Keep this screen open while the computer downloads. The page has the Windows download " +
                "and a one-line install command for Steam Deck." + (note?.let { "\n($it)" } ?: "")
        }

        if (BridgeShare.haveFiles(this)) serve(null)          // show the address right away...
        status.text = "Checking for the latest SillyPad Bridge…"
        BridgeShare.fetch(this, force = false, progress = { status.text = it }) { ok, err ->   // ...and refresh in the background
            if (!dialog.isShowing) return@fetch
            if (ok) serve(if (err != null) "Couldn't check for updates, so sharing the copy saved earlier" else null)
            else status.text = "Couldn't download SillyPad Bridge ($err). This phone needs internet once for this step, " +
                "or tap \"Send link instead\" and download it on the computer."
        }
    }

    private fun shareReleaseLink() {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_SUBJECT, "SillyPad Bridge download")
            .putExtra(Intent.EXTRA_TEXT, "SillyPad Bridge for Windows and Steam Deck (open this on the computer):\n" +
                BridgeShare.RELEASES_PAGE), "Send the download link"))
    }

    /** First launch: offer to set up the computer side once. */
    private fun maybeOfferSetup() {
        if (state.setupOffered || state.lastBridge.isNotEmpty()) return
        state.setupOffered = true; save()
        root.postDelayed({
            if (isFinishing || lastConnected) return@postDelayed
            AlertDialog.Builder(this).setTitle("Welcome to SillyPad 🎮")
                .setMessage("Your phone becomes a touchpad, keyboard and controller for your PC or Steam Deck.\n\n" +
                    "The computer needs the free SillyPad Bridge. Set it up now? It takes about a minute, and SillyPad can hand it to the computer directly.")
                .setPositiveButton("Set up my PC") { _, _ -> showPcSetup() }
                .setNegativeButton("Later", null).show()
        }, 1200)
    }

    private fun showConnectDialog() {
        if (state.connectionMode == MODE_WIFI) { showWifiConnect(); return }
        // Paired computers first, then everything else that's paired.
        val devices = hid.bondedDevices().sortedByDescending { PcFinder.isComputer(it) }
        val labels = devices.map { d ->
            (if (PcFinder.isComputer(d)) "💻  " else "📱  ") + hid.name(d) + (if (hid.host == d) "  ✓ connected" else "")
        } + listOf("🔍  Find PCs nearby…", "➕  Pair from the PC (make this phone visible)…",
                   "🛠  PC shows this phone as a phone? Fix it…", "🩺  Connection diagnostics…",
                   "📶  Use Wi-Fi instead (works on every phone)", "⏏  Disconnect")
        AlertDialog.Builder(this).setTitle("Connect to a PC")
            .setItems(labels.toTypedArray()) { _, i ->
                when (i - devices.size) {
                    in Int.MIN_VALUE..-1 -> hid.connect(devices[i])
                    0 -> findPcs()
                    1 -> pairFromPc()
                    2 -> showPhoneNotControllerHelp(null)
                    3 -> showDiagnostics()
                    4 -> switchMode(MODE_WIFI)
                    else -> hid.disconnect()
                }
            }.show()
    }

    /** Makes the phone visible and explains what to do on the PC. */
    private fun pairFromPc() {
        startActivity(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
            .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, 300))
        AlertDialog.Builder(this).setTitle("Pair from the PC")
            .setMessage("Keep SillyPad open while you pair. That's how the PC learns the phone is a keyboard, mouse and controller.\n\n" +
                "Windows: Settings → Bluetooth & devices → Add device → Bluetooth → pick this phone, then confirm the code on both.\n" +
                "Steam Deck: Settings → Bluetooth → pick this phone.\n\n" +
                "Was this phone paired with the PC before? Remove it on the PC first, or the PC will keep treating it as a phone.")
            .setPositiveButton("OK", null).show()
    }

    /** The usual reason a connection fails: the PC paired with the phone as a phone. */
    private fun showPhoneNotControllerHelp(pcName: String?) {
        if (isFinishing) return
        val pc = pcName ?: "your PC"
        AlertDialog.Builder(this).setTitle(if (pcName != null) "Couldn't connect to $pc" else "PC sees the phone as a phone")
            .setMessage("The PC remembers this phone as a phone, not as a keyboard, mouse and controller. " +
                "That happens when they were paired while SillyPad wasn't open. Pair them again:\n\n" +
                "1. On the PC: Settings → Bluetooth & devices → this phone → ⋯ → Remove device.\n" +
                "2. On this phone: Bluetooth settings → $pc → Forget / Unpair.\n" +
                "3. With SillyPad open: menu → Connect to PC → Find PCs nearby → tap $pc " +
                "(or pair from the PC). Accept the code on both.\n\n" +
                "Still only a phone on Windows? Control Panel → Devices and Printers → right-click the phone → " +
                "Properties → Services → tick \"Drivers for keyboard, mice, etc. (HID)\".")
            .setPositiveButton("Phone's Bluetooth settings") { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) }
            }
            .setNegativeButton("Close", null).show()
    }

    override fun onConnectFailed(pcName: String) = showPhoneNotControllerHelp(pcName)

    // ---------- Find PCs nearby ----------

    private var finder: PcFinder? = null

    private fun findPcs() {
        val needed = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) arrayOf(Manifest.permission.BLUETOOTH_SCAN)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 2) else showFindPcs()
    }

    private fun showFindPcs() {
        val shown = mutableListOf<BluetoothDevice>()
        val adapter = ArrayAdapter<String>(this, android.R.layout.simple_list_item_1)
        var dialog: AlertDialog? = null
        val f = PcFinder(this, hid,
            onUpdate = {
                val list = finder?.found?.values?.sortedByDescending { PcFinder.isComputer(it) }.orEmpty()
                shown.clear(); shown.addAll(list)
                adapter.clear()
                adapter.addAll(list.map { (if (PcFinder.isComputer(it)) "💻  " else "•  ") + hid.name(it) })
                dialog?.setTitle(if (finder?.scanning == true) "Searching for PCs…" else "PCs nearby (tap to pair)")
            },
            onMessage = { Toast.makeText(this, it, Toast.LENGTH_LONG).show() })
        finder = f
        val list = ListView(this).apply {
            this.adapter = adapter
            setOnItemClickListener { _, _, pos, _ -> shown.getOrNull(pos)?.let { f.pair(it) }; dialog?.dismiss() }
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(4), dp(20), 0)
            addView(TextView(context).apply {
                text = "Keep SillyPad open. On Windows, open Settings → Bluetooth & devices so the PC can be found."
                textSize = 13f
            })
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, dp(220)))
        }
        val d = AlertDialog.Builder(this).setTitle("Searching for PCs…").setView(box)
            .setNeutralButton("Search again", null)
            .setNegativeButton("Close", null)
            .setOnDismissListener { f.stop() }
            .create()
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { f.start() }   // keeps the dialog open
        }
        dialog = d
        d.show()
        f.start()
    }

    // ---------- Diagnostics ----------

    private fun diagnosticsText(): String {
        fun perm(p: String) = if (checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED) "yes" else "NO"
        val paired = hid.bondedDevices().joinToString("\n") {
            "  " + (if (PcFinder.isComputer(it)) "[computer] " else "[other] ") + hid.name(it) + (if (hid.host == it) "  (connected)" else "")
        }.ifEmpty { "  (none)" }
        val history = synchronized(hid.history) { hid.history.joinToString("\n") { "  $it" } }.ifEmpty { "  (none)" }
        return buildString {
            appendLine("SillyPad connection diagnostics")
            appendLine("Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Mode: ${if (state.connectionMode == MODE_WIFI) "Wi-Fi" else "Bluetooth"}")
            if (state.connectionMode == MODE_WIFI) {
                appendLine("Wi-Fi link: ${if (net.connected) "connected to ${net.target?.name}" else "not connected"}")
                appendLine("Last PC: ${NetLink.Bridge.decode(state.lastBridge)?.let { "${it.name} (${it.host})" } ?: "none"}")
                appendLine("This phone's networks: ${net.localAddresses().joinToString(", ").ifEmpty { "none" }}")
                appendLine("Recent Wi-Fi events:")
                appendLine(synchronized(net.history) { net.history.joinToString("\n") { "  $it" } }.ifEmpty { "  (none)" })
                return@buildString
            }
            appendLine("Bluetooth present: ${if (hid.hasBluetooth) "yes" else "NO"}, on: ${if (hid.bluetoothOn) "yes" else "NO"}")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                appendLine("Permission Nearby devices (connect): ${perm(Manifest.permission.BLUETOOTH_CONNECT)}, " +
                    "(visible): ${perm(Manifest.permission.BLUETOOTH_ADVERTISE)}, (search): ${perm(Manifest.permission.BLUETOOTH_SCAN)}")
            }
            appendLine("Keyboard/mouse/controller service available: ${if (hid.serviceReady) "yes" else "NO (phone may block HID Device mode)"}")
            appendLine("Registered with Bluetooth: ${if (hid.isRegistered) "yes" else "NO"}")
            appendLine("Connected PC: ${hid.host?.let { hid.name(it) } ?: "none"}")
            appendLine("Paired devices:"); appendLine(paired)
            appendLine("Recent events:"); append(history)
        }
    }

    private fun showDiagnostics() {
        val text = diagnosticsText()
        val tv = TextView(this).apply {
            this.text = text; textSize = 12f; typeface = Typeface.MONOSPACE; setTextIsSelectable(true)
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        AlertDialog.Builder(this).setTitle("Connection diagnostics")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Copy") { _, _ ->
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("SillyPad diagnostics", text))
                Toast.makeText(this, "Copied: paste it to Claude", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null).show()
    }

    private var warnedUnsupported = false

    private fun refreshWaitingLabel() {
        val w = waitingLabel ?: return
        w.visibility = if (lastConnected || editing || state.profile.pets) View.GONE else View.VISIBLE   // Pet World needs no PC
        w.text = when {
            state.connectionMode == MODE_WIFI -> when {
                lastStatus.startsWith("Allow this phone") -> "⏳ Approve this phone on the PC"
                lastStatus.contains("didn't allow") -> "⚠ The PC refused · tap to try again"
                state.lastBridge.isNotEmpty() -> "⏳ Looking for your PC… (tap)"
                else -> "⏳ Not connected · tap to find your PC"
            }
            lastStatus.startsWith("This phone doesn't allow") -> "⚠ Bluetooth keyboard/mouse mode blocked"
            lastStatus.startsWith("Turn Bluetooth on") -> "⚠ Turn Bluetooth on"
            state.lastHost.isNotEmpty() -> "⏳ Waiting for PC… (tap to choose)"
            else -> "⏳ Not connected · tap to pick your PC"
        }
    }

    override fun onHostConnected(address: String) {
        if (state.lastHost != address) { state.lastHost = address; save() }
        hid.autoHost = address
    }

    override fun onStatus(text: String, connected: Boolean) {
        if (connected && !lastConnected) effects?.shimmer()       // a sweep of light when the PC connects
        if (connected != lastConnected && ready) pets().forEach { it.connectedChanged(connected) }
        lastStatus = text; lastConnected = connected
        refreshWaitingLabel()
        // Important problems pop up; normal status stays in the drawer.
        if (text.startsWith("This phone doesn't allow") && !warnedUnsupported && !isFinishing) {
            warnedUnsupported = true
            AlertDialog.Builder(this).setTitle("Bluetooth keyboard/mouse mode blocked")
                .setMessage("$text\n\nSillyPad turns your phone into a Bluetooth keyboard, mouse and gamepad, " +
                    "and your phone's software doesn't allow that. The touchpad and keyboard will open, " +
                    "but the PC won't receive anything.")
                .setPositiveButton("OK", null).show()
        }
        menuButton?.connected = connected
        updateScreenLink()
        statusView?.let {
            it.text = if (connected) text else "Not connected"
            it.setTextColor(state.scheme.text)
        }
        // Dot: green = connected, amber = waiting for approval / searching, grey = not connected
        (connDot?.background as? GradientDrawable)?.setColor(when {
            connected -> Color.rgb(70, 200, 110)
            text.startsWith("Allow this phone") || text.startsWith("Connecting") || text.startsWith("Looking") -> Color.rgb(240, 170, 40)
            else -> (state.scheme.text and 0x00FFFFFF) or 0x66000000
        })
        if (!connected) padView?.let { pv -> pv.text = text; pv.setTextColor((state.scheme.text and 0x00FFFFFF) or 0xA6000000.toInt()) }
    }

    // ============================================================ controllers

    private fun gamepads(): List<InputDevice> = InputDevice.getDeviceIds().toList()
        .mapNotNull { InputDevice.getDevice(it) }
        .filter { !it.isVirtual && ControllerReader.isGamepad(it.sources) }
        .also { list -> list.forEach { knownPads.add(it.id) } }
    /** Controllers seen so far (a removed device can't be asked what it was any more). */
    private val knownPads = HashSet<Int>()

    /** Split-screen is active: Wi-Fi mode, setting on, and more than one controller connected. */
    private fun splitActive() = state.splitScreen && state.connectionMode == MODE_WIFI && gamepads().size > 1

    /** The phone's own controller: the chosen one, or else the first connected one. */
    private fun primaryPad(): InputDevice? {
        val pads = gamepads()
        return pads.firstOrNull { it.descriptor == state.controllerDescriptor } ?: pads.firstOrNull()
    }

    private fun applyControllerFilter() {
        val want = state.controllerDescriptor
        reader.accept = { d ->
            when {
                want.isNotEmpty() && !splitActive() -> d?.descriptor == want
                splitActive() -> d == null || d.id == primaryPad()?.id      // extras are handled separately
                else -> true                                                 // one player: any controller
            }
        }
    }

    // ---------- split-screen: extra controllers on this phone are extra players ----------

    private class Extra(val sub: Int, val reader: ControllerReader)
    private val extras = HashMap<Int, Extra>()           // input device id -> its player slot on this phone

    /** If [dev] is an extra controller (split-screen), returns its reader, creating it as needed. */
    private fun extraFor(dev: InputDevice?): ControllerReader? {
        if (dev == null || !ControllerReader.isGamepad(dev.sources) || !splitActive()) return null
        if (dev.id == primaryPad()?.id) return null
        extras[dev.id]?.let { return it.reader }
        val sub = (1..3).firstOrNull { s -> extras.values.none { it.sub == s } } ?: return null
        val r = ControllerReader { p -> net.sendExtraPad(sub, passthroughReport(p)); flashPad() }
        extras[dev.id] = Extra(sub, r)
        Toast.makeText(this, "${dev.name}: extra player on this phone", Toast.LENGTH_SHORT).show()
        refreshPadLabel()
        return r
    }

    private fun routeExtraKey(e: KeyEvent) = extraFor(e.device)?.onKey(e) == true
    private fun routeExtraMotion(e: MotionEvent) = extraFor(e.device)?.onMotion(e) == true

    private fun forgetMissingExtras() {
        val present = gamepads().map { it.id }.toSet()
        extras.entries.removeAll { (id, x) ->
            (id !in present).also { gone -> if (gone) net.sendExtraPad(x.sub, GamepadState().toReport()) }   // let go
        }
    }

    override fun onNetExtraRumble(sub: Int, big: Float, small: Float) {
        pets().forEach { it.rumble(big, small) }                                   // the pets feel every player's rumble
        val id = extras.entries.firstOrNull { it.value.sub == sub }?.key ?: return
        InputDevice.getDevice(id)?.let { Rumble.controllers(listOf(it), big, small) }
    }

    // ---------- player number and versions ----------

    private var myPlayer = -1
    private var warnedBridgeOld = false

    override fun onNetPlayer(player: Int) {
        val changed = player != myPlayer
        myPlayer = player
        if (changed && player == 0)
            Toast.makeText(this, "4 players are already connected: this phone works as keyboard and mouse only.", Toast.LENGTH_LONG).show()
        else if (changed && player > 1) Toast.makeText(this, "You're player $player", Toast.LENGTH_SHORT).show()
        refreshPadLabel()
    }

    private fun versionOf(v: String): List<Int> = v.trim().removePrefix("v").removePrefix("V").split(".").map { it.toIntOrNull() ?: 0 }
    private fun older(a: String, b: String): Boolean {
        val x = versionOf(a); val y = versionOf(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val p = x.getOrElse(i) { 0 }; val q = y.getOrElse(i) { 0 }
            if (p != q) return p < q
        }
        return false
    }
    /** The PC's bridge is older than this app (bridges before 1.6 don't report a version). */
    private fun bridgeOutdated() = net.connected && (net.bridgeVersion.isEmpty() || older(net.bridgeVersion, net.appVersion))
    private fun appOutdated() = net.connected && net.bridgeVersion.isNotEmpty() && older(net.appVersion, net.bridgeVersion)

    private fun checkVersions() {
        if (bridgeOutdated() && !warnedBridgeOld && !isFinishing) {
            warnedBridgeOld = true
            AlertDialog.Builder(this).setTitle("Update SillyPad Bridge on your PC")
                .setMessage("The Bridge on your computer is older than this app (" +
                    (net.bridgeVersion.ifEmpty { "before 1.6" }) + " vs ${net.appVersion}), so newer features " +
                    "like bass rumble and split-screen won't work yet. Everything else keeps working.\n\n" +
                    "Update it now? This phone can hand the new version to your computer.")
                .setPositiveButton("Update now") { _, _ -> showPcSetup() }
                .setNegativeButton("Later", null).show()
        }
        refreshPadLabel()
    }

    private fun openAppUpdate() {
        val market = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://details?id=$packageName"))
        if (runCatching { startActivity(market) }.isFailure)
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(BridgeShare.RELEASES_PAGE))) }
    }

    private fun chooseController() {
        val pads = gamepads()
        if (pads.isEmpty()) {
            AlertDialog.Builder(this).setTitle("No controller found")
                .setMessage("Pair your controller with this phone in Android's Bluetooth settings (not with the PC), " +
                    "or plug it in with USB.")
                .setPositiveButton("OK", null).show(); return
        }
        val labels = listOf("Any connected controller") + pads.map { it.name }
        val checked = if (state.controllerDescriptor.isEmpty()) 0
            else pads.indexOfFirst { it.descriptor == state.controllerDescriptor } + 1
        AlertDialog.Builder(this).setTitle("Controller to forward to the PC")
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, i ->
                state.controllerDescriptor = if (i == 0) "" else pads[i - 1].descriptor
                save(); applyControllerFilter(); router.releaseAll(); reader.reset(); d.dismiss()
            }.show()
    }

    /** Pick a player number (1-5): the PC swaps this phone with whoever has it (or it just moves, if free). */
    private fun choosePlayer() {
        val names = Array(5) { i -> "Player ${i + 1}" + if (i + 1 == myPlayer) "  (you)" else "" }
        AlertDialog.Builder(this).setTitle("Be player…")
            .setSingleChoiceItems(names, (myPlayer - 1).coerceIn(-1, 4)) { d, which ->
                d.dismiss()
                if (which + 1 != myPlayer) { net.requestPlayer(which + 1); android.widget.Toast.makeText(this, "Asking the PC to make you player ${which + 1}…", android.widget.Toast.LENGTH_SHORT).show() }
            }
            .setNegativeButton("Cancel", null).show()
    }

    private fun refreshPadLabel() {
        val pv = padView ?: return
        val pads = gamepads()
        val chosen = pads.firstOrNull { it.descriptor == state.controllerDescriptor }
        pv.text = when {
            pads.isEmpty() -> "No controller connected to the phone"
            chosen != null -> "Controller: ${chosen.name}"
            state.controllerDescriptor.isNotEmpty() -> "Chosen controller is offline"
            else -> "Controller: ${pads.first().name}" + if (pads.size > 1) " (+${pads.size - 1} more)" else ""
        }
        if (myPlayer > 0 && lastConnected) pv.text = "Player $myPlayer · " + pv.text
        if (myPlayer == 0 && lastConnected) pv.text = "Keyboard and mouse only (5 players already) · " + pv.text
        if (extras.isNotEmpty()) pv.text = pv.text.toString() + " · +${extras.size} more player" + (if (extras.size > 1) "s" else "")
        when {
            lastConnected && bridgeOutdated() -> pv.text = pv.text.toString() + "\nThe PC's Bridge is out of date: tap Change → Set up your PC"
            lastConnected && appOutdated() -> pv.text = pv.text.toString() + "\nA newer SillyPad is available"
        }
        pv.setTextColor((state.scheme.text and 0x00FFFFFF) or 0xA6000000.toInt())
        if (!lastConnected) pv.text = lastStatus                     // while not connected, say why
    }

    private var flashPending = false
    private fun flashPad() {
        val pv = padView ?: return
        pv.setTextColor(state.scheme.accent)
        if (!flashPending) {
            flashPending = true
            pv.postDelayed({ flashPending = false; padView?.setTextColor(state.scheme.text) }, 600)
        }
    }

    override fun onInputDeviceAdded(id: Int) {
        if (!ready) return
        InputDevice.getDevice(id)?.takeIf { !it.isVirtual && ControllerReader.isGamepad(it.sources) }?.let { pets().forEach { b -> b.controllerConnected(true) } }
        reader.forgetDevices(); applyControllerFilter(); refreshPadLabel()
    }
    override fun onInputDeviceRemoved(id: Int) {
        if (!ready) return
        if (knownPads.remove(id)) pets().forEach { it.controllerConnected(false) }
        router.releaseAll(); reader.reset(); reader.forgetDevices()
        forgetMissingExtras(); applyControllerFilter(); refreshPadLabel()
    }
    override fun onInputDeviceChanged(id: Int) {
        if (!ready) return
        reader.forgetDevices(); refreshPadLabel()
    }

    // ============================================================ controller input
    // Controller events are grabbed first, so the controller works no matter what you're touching.

    override fun dispatchKeyEvent(e: KeyEvent): Boolean {
        if (ready && state.profile.slides && (e.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || e.keyCode == KeyEvent.KEYCODE_VOLUME_UP)) {
            val key = Action.key(if (e.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) KeyMap.RIGHT else KeyMap.LEFT)   // a clicker in your pocket
            if (e.action == KeyEvent.ACTION_DOWN && e.repeatCount == 0) router.press(key)
            else if (e.action == KeyEvent.ACTION_UP) router.release(key)
            return true
        }
        if (ready) mashKey(e)
        return (ready && (routeExtraKey(e) || reader.onKey(e))) || super.dispatchKeyEvent(e)
    }

    override fun dispatchGenericMotionEvent(e: MotionEvent): Boolean =
        (ready && (routeExtraMotion(e) || reader.onMotion(e))) || super.dispatchGenericMotionEvent(e)

    // ============================================================ lifecycle

    private var lastOrientation = 0
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        if (ready && newConfig.orientation != lastOrientation) { lastOrientation = newConfig.orientation; rebuild() }   // portrait <-> landscape
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!ready) return
        if (hasFocus) runCatching { hideSystemBars() }
        else {                                                                                  // nothing stuck
            router.releaseAll(); reader.reset(); keyboard?.reset(); controllerView?.reset(); Rumble.stopAll(this, gamepads())
            for (x in extras.values) { x.reader.reset(); net.sendExtraPad(x.sub, GamepadState().toReport()) }   // the extra players too
        }
    }

    override fun onDestroy() {
        if (ready) {
            (getSystemService(Context.INPUT_SERVICE) as InputManager).unregisterInputDeviceListener(this)
            shareServer?.stop()
            screenLink?.stop()
            buddyVoice.release(); petSfx.release()
            net.stop()
            hid.stop()
        }
        super.onDestroy()
    }
}

/** Root layout that sees key events before anything else can eat them. */
class RootFrame(ctx: Context) : FrameLayout(ctx) {
    var preIme: ((KeyEvent) -> Boolean)? = null
    /** Sees every finger that touches down anywhere (for tap bubbles), without consuming it. */
    var onFingerDown: ((Float, Float) -> Unit)? = null
    /** Every finger's down / move / up (action, pointer id, x, y): for petting the buddy. */
    var onFinger: ((Int, Int, Float, Float) -> Unit)? = null

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        val handled = super.dispatchTouchEvent(e)   // real input first...
        onFinger?.let { f ->
            val a = e.actionMasked
            if (a == MotionEvent.ACTION_MOVE) for (i in 0 until e.pointerCount) f(a, e.getPointerId(i), e.getX(i), e.getY(i))
            else { val i = e.actionIndex; f(a, e.getPointerId(i), e.getX(i), e.getY(i)) }
        }
        if (e.actionMasked == MotionEvent.ACTION_DOWN || e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            val i = e.actionIndex
            onFingerDown?.invoke(e.getX(i), e.getY(i))   // ...eye candy after
        }
        return handled
    }

    override fun dispatchKeyEventPreIme(event: KeyEvent): Boolean =
        preIme?.invoke(event) == true || super.dispatchKeyEventPreIme(event)
}
