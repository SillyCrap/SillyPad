package com.sillypad

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

// ============================================================================
//  Actions: what a controller button or on-screen button does on the PC.
// ============================================================================

enum class ActionKind { NONE, KEY, MOUSE, PAD }

data class Action(val kind: ActionKind = ActionKind.NONE, val code: Int = 0, val mods: Int = 0) {
    fun label(): String = when (kind) {
        ActionKind.NONE -> "Nothing"
        ActionKind.KEY -> modsLabel(mods) + KeyMap.nameOf(code)
        ActionKind.MOUSE -> MOUSE_NAMES.getOrElse(code) { "Mouse $code" }
        ActionKind.PAD -> "Pad " + Pad.NAMES[code] + (if (mods > 0) " + " + Pad.NAMES[mods - 1] else "")
    }

    fun toJson(): JSONObject = JSONObject().put("k", kind.name).put("c", code).put("m", mods)

    companion object {
        val MOUSE_NAMES = listOf("Left click", "Right click", "Middle click", "Mouse back", "Mouse forward")
        fun none() = Action()
        fun pad(i: Int) = Action(ActionKind.PAD, i)
        /** Two gamepad buttons at once, e.g. Steam's chords (Guide+A = Quick Access). For PAD, mods = second button + 1. */
        fun padCombo(first: Int, second: Int) = Action(ActionKind.PAD, first, second + 1)
        fun key(usage: Int, mods: Int = 0) = Action(ActionKind.KEY, usage, mods)
        fun mouse(b: Int) = Action(ActionKind.MOUSE, b)
        fun modsLabel(m: Int) = buildString {
            if (m and KeyMap.MOD_LCTRL != 0) append("Ctrl+")
            if (m and KeyMap.MOD_LSHIFT != 0) append("Shift+")
            if (m and KeyMap.MOD_LALT != 0) append("Alt+")
            if (m and KeyMap.MOD_LGUI != 0) append("Win+")
        }
        /** Reads an action; anything out of range (e.g. from a hand-edited share code) becomes "Nothing". */
        fun fromJson(o: JSONObject): Action {
            val a = Action(runCatching { ActionKind.valueOf(o.optString("k")) }.getOrDefault(ActionKind.NONE),
                o.optInt("c"), o.optInt("m"))
            val valid = when (a.kind) {
                ActionKind.NONE -> true
                ActionKind.KEY -> a.code in 0..0xFF && a.mods in 0..0x0F
                ActionKind.MOUSE -> a.code in MOUSE_NAMES.indices
                ActionKind.PAD -> a.code in 0 until Pad.COUNT && a.mods in 0..Pad.COUNT
            }
            return if (valid) a else Action()
        }
    }
}

/** Controller inputs (physical side) and gamepad outputs (PC side) share these indexes. */
object Pad {
    const val A = 0; const val B = 1; const val X = 2; const val Y = 3
    const val LB = 4; const val RB = 5; const val LT = 6; const val RT = 7
    const val BACK = 8; const val START = 9; const val L3 = 10; const val R3 = 11; const val GUIDE = 12
    const val UP = 13; const val DOWN = 14; const val LEFT = 15; const val RIGHT = 16
    const val COUNT = 17
    val NAMES = listOf("A", "B", "X", "Y", "LB", "RB", "LT", "RT", "Back/Select", "Start", "L3", "R3",
        "Guide/Home", "D-pad Up", "D-pad Down", "D-pad Left", "D-pad Right")
    /** HID button bit for each index; -1 for d-pad (sent as a hat switch). LT/RT also get digital bits 11/12. */
    val BIT = intArrayOf(0, 1, 2, 3, 4, 5, 11, 12, 6, 7, 8, 9, 10, -1, -1, -1, -1)
}

enum class StickMode(val label: String) {
    GAMEPAD("Gamepad stick"), MOUSE("Mouse pointer"), SCROLL("Scroll wheel"),
    WASD("W A S D keys"), ARROWS("Arrow keys"), OFF("Off")
}

// ============================================================================
//  Profiles: one per "what I'm doing right now" (desktop, gaming, browsing…)
// ============================================================================

data class CustomButton(
    var label: String,
    var action: Action,
    var cx: Float = 0.5f,   // center position as a fraction of the button area
    var cy: Float = 0.5f,
    var sizeDp: Int = 64,
    var toggle: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("label", label).put("action", action.toJson())
        .put("cx", cx.toDouble()).put("cy", cy.toDouble()).put("size", sizeDp).put("toggle", toggle)

    companion object {
        fun fromJson(o: JSONObject) = CustomButton(
            o.optString("label", "?"), Action.fromJson(o.optJSONObject("action") ?: JSONObject()),
            o.optDouble("cx", 0.5).toFloat(), o.optDouble("cy", 0.5).toFloat(),
            o.optInt("size", 64), o.optBoolean("toggle", false))
    }
}

data class Profile(
    var name: String,
    var keyboard: Boolean = true,
    val buttons: MutableList<CustomButton> = mutableListOf(),
    val mapping: Array<Action> = Array(Pad.COUNT) { Action.pad(it) },
    var leftStick: StickMode = StickMode.GAMEPAD,
    var rightStick: StickMode = StickMode.GAMEPAD,
    /** Show a full on-screen Xbox controller instead of the touchpad. */
    var controller: Boolean = false,
    /** Second screen: show a PC window (e.g. a DS emulator's touch screen) instead of the touchpad. */
    var screen: Boolean = false,
    /** Pet playground: an empty screen with the pets, toys and treats. */
    var pets: Boolean = false,
    /** The built-in Keyboard & Mouse layout: always available, never edited or deleted. */
    val locked: Boolean = false,
    /** Presenter bar: Back, hold-for-laser-pointer, Next (for slides). Replaced by the Presentation layout. */
    var presenter: Boolean = false,
    /** The Presentation layout: a clicker for slides, held upright (portrait). */
    var slides: Boolean = false,
    /** The layout's colour in the menu (ARGB); 0 = not chosen yet (one is given out the first time it's shown). */
    var color: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("name", name).put("keyboard", keyboard)
        .put("buttons", JSONArray().apply { buttons.forEach { put(it.toJson()) } })
        .put("mapping", JSONArray().apply { mapping.forEach { put(it.toJson()) } })
        .put("leftStick", leftStick.name).put("rightStick", rightStick.name).put("controller", controller).put("screen", screen).put("pets", pets).put("presenter", presenter).put("slides", slides)
        .put("color", color)

    /** A copy gets its own colour (handed out when it's first shown), so two layouts never look alike by accident. */
    fun duplicate(newName: String): Profile = fromJson(toJson()).also { it.name = newName; it.color = 0 }

    companion object {
        fun fromJson(o: JSONObject): Profile {
            val p = Profile(o.optString("name", "Profile"), o.optBoolean("keyboard", true))
            o.optJSONArray("buttons")?.let { a -> for (i in 0 until a.length()) p.buttons.add(CustomButton.fromJson(a.getJSONObject(i))) }
            o.optJSONArray("mapping")?.let { a -> for (i in 0 until minOf(a.length(), Pad.COUNT)) p.mapping[i] = Action.fromJson(a.getJSONObject(i)) }
            p.leftStick = runCatching { StickMode.valueOf(o.optString("leftStick")) }.getOrDefault(StickMode.GAMEPAD)
            p.rightStick = runCatching { StickMode.valueOf(o.optString("rightStick")) }.getOrDefault(StickMode.GAMEPAD)
            p.controller = o.optBoolean("controller", false)
            p.screen = o.optBoolean("screen", false)
            p.pets = o.optBoolean("pets", false)
            p.presenter = o.optBoolean("presenter", false)
            p.slides = o.optBoolean("slides", false)
            p.color = o.optInt("color", 0)
            return p
        }

        /** The dedicated default: full keyboard + touchpad + click bars, controller passed straight through. */
        fun keyboardMouse() = Profile("Keyboard & Mouse", keyboard = true, locked = true)

        /** Starter layouts the user can change freely. */
        fun defaults(): MutableList<Profile> {

            // Full on-screen Xbox controller (sticks, D-pad, ABXY, bumpers, triggers…)
            val gaming = Profile("Gaming", keyboard = false, controller = true)

            val browsing = Profile("Browsing", keyboard = false).apply {
                // Controller drives the PC like a mouse: left stick = pointer, right stick = scroll.
                leftStick = StickMode.MOUSE; rightStick = StickMode.SCROLL
                mapping[Pad.A] = Action.mouse(0)
                mapping[Pad.B] = Action.mouse(1)
                mapping[Pad.LB] = Action.key(KeyMap.TAB, KeyMap.MOD_LCTRL or KeyMap.MOD_LSHIFT)
                mapping[Pad.RB] = Action.key(KeyMap.TAB, KeyMap.MOD_LCTRL)
                mapping[Pad.X] = Action.key(KeyMap.LEFT, KeyMap.MOD_LALT)
                mapping[Pad.Y] = Action.key(KeyMap.letter('t'), KeyMap.MOD_LCTRL)
                buttons += CustomButton("◀ Back", Action.key(KeyMap.LEFT, KeyMap.MOD_LALT), 0.12f, 0.2f, 64)
                buttons += CustomButton("Fwd ▶", Action.key(KeyMap.RIGHT, KeyMap.MOD_LALT), 0.12f, 0.55f, 64)
                buttons += CustomButton("New tab", Action.key(KeyMap.letter('t'), KeyMap.MOD_LCTRL), 0.88f, 0.2f, 64)
                buttons += CustomButton("Close", Action.key(KeyMap.letter('w'), KeyMap.MOD_LCTRL), 0.88f, 0.55f, 64)
            }
            return mutableListOf(gaming, browsing, steamDeck(), secondScreen(), petPlayground())
        }

        /** Pet World: a grassy meadow with just the pets, to play with Stiffles and Larry. */
        fun petPlayground() = Profile("Pet World", keyboard = false, pets = true)
        fun presentation() = Profile("Presentation", keyboard = false, slides = true)

        /** A PC window on the phone, e.g. a DS emulator's bottom screen; your controller plays. */
        fun secondScreen() = Profile("Second screen", keyboard = false, screen = true)

        /** Steam's own controls, as Steam-button chords on the (virtual) Xbox controller. */
        fun steamDeck() = Profile("Steam Deck", keyboard = false).apply {
            buttons += CustomButton("Steam", Action.pad(Pad.GUIDE), 0.12f, 0.2f, 64)
            buttons += CustomButton("⋯ Quick", Action.padCombo(Pad.GUIDE, Pad.A), 0.12f, 0.55f, 64)
            buttons += CustomButton("Keyboard", Action.padCombo(Pad.GUIDE, Pad.X), 0.88f, 0.2f, 64)
            buttons += CustomButton("Screenshot", Action.padCombo(Pad.GUIDE, Pad.RB), 0.88f, 0.55f, 64)
        }
    }
}

// ============================================================================
//  Color schemes
// ============================================================================

/** Colour-coding for layouts: each layout has its own colour, and its settings wear it. */
object LayoutColors {
    val NAMES = listOf("Green", "Orange", "Pink", "Purple", "Teal", "Yellow", "Red", "Lime", "Sky")
    val COLORS = intArrayOf(
        0xFF3DD68C.toInt(), 0xFFFF9A3C.toInt(), 0xFFFF6FAE.toInt(), 0xFFA47CFF.toInt(), 0xFF2CCFCF.toInt(),
        0xFFFFD23F.toInt(), 0xFFFF5A5A.toInt(), 0xFFB5E61D.toInt(), 0xFF5BC0FF.toInt())
    /** Keyboard & Mouse, the fixed default, is always this blue. */
    const val BASE = 0xFF4C8DF6.toInt()

    fun nameOf(c: Int) = if (c == BASE) "Blue" else NAMES.getOrElse(COLORS.indexOf(c)) { "Custom" }

    /** The first colour no other layout uses (cycling if there are more layouts than colours). */
    fun nextFree(used: Collection<Int>): Int =
        COLORS.firstOrNull { it !in used } ?: COLORS[used.size % COLORS.size]
}

data class Scheme(
    val name: String, val bg: Int, val surface: Int, val key: Int, val keyDown: Int,
    val text: Int, val accent: Int, val pad: Int,
)

private fun c(v: Long) = v.toInt()

val SCHEMES = listOf(
    Scheme("Midnight", c(0xFF121418), c(0xFF1E2128), c(0xFF2C3039), c(0xFF4A78C8), c(0xFFE8EAF0), c(0xFF5A9CFF), c(0xFF181A20)),
    Scheme("Ocean",    c(0xFF08151F), c(0xFF102536), c(0xFF19384E), c(0xFF1F8FB8), c(0xFFDDF2FF), c(0xFF34C6F4), c(0xFF0C1D2A)),
    Scheme("Ember",    c(0xFF161010), c(0xFF261915), c(0xFF3A261E), c(0xFFD2562C), c(0xFFFFECE3), c(0xFFFF7A45), c(0xFF1D1411)),
    Scheme("Forest",   c(0xFF0D1610), c(0xFF16251A), c(0xFF213826), c(0xFF3E9E5A), c(0xFFE6F5EA), c(0xFF5DD37F), c(0xFF111C14)),
    Scheme("Neon",     c(0xFF0B0814), c(0xFF161026), c(0xFF22183A), c(0xFFB43CFF), c(0xFFF3E9FF), c(0xFFFF3CC8), c(0xFF110C1E)),
    Scheme("Light",    c(0xFFE9EBEF), c(0xFFF7F8FA), c(0xFFFFFFFF), c(0xFF8FB4F5), c(0xFF1D2128), c(0xFF2F6FE0), c(0xFFDDE0E6)),
)

// ============================================================================
//  Tap-bubble emoji sets
// ============================================================================

val EMOJI_SETS: List<Pair<String, List<String>>> = run {
    val party = listOf("🎉", "✨", "🥳", "🎈", "🎊", "⭐", "🪩")
    val hearts = listOf("❤️", "💖", "💜", "💙", "💚", "🧡", "💛", "💕")
    val gaming = listOf("🎮", "👾", "🕹️", "🏆", "💥", "⚡", "🔥", "💎")
    val cute = listOf("🐱", "🐶", "🐰", "🦊", "🐼", "🐸", "🐥", "🐙")
    val nature = listOf("🌸", "🌼", "🍀", "🌙", "☀️", "🌈", "🍃", "🦋")
    val food = listOf("🍕", "🍩", "🍓", "🌮", "🍪", "🧋", "🍉", "🍔")
    listOf("Off" to emptyList(), "Party 🎉" to party, "Hearts 💖" to hearts, "Gaming 🎮" to gaming,
        "Cute 🐱" to cute, "Nature 🌸" to nature, "Food 🍕" to food,
        "Everything 🎲" to party + hearts + gaming + cute + nature + food)
}

// ============================================================================
//  Saved state
// ============================================================================

/** Animation level for every view: 0 off, 1 subtle, 2 full (from AppState.animations). */
object Fx {
    @Volatile var level = 2
    val on get() = level > 0
    val full get() = level >= 2
}

const val BUDDY_NONE = 0
const val BUDDY_STIFFLES = 1
const val BUDDY_LARRY = 2
const val PETS_BOTH = 3

/** 0 / 1 / 2 / 3 (none, Stiffles, Larry, both) -> who to show. */
fun petList(v: Int): List<Int> = when (v) { BUDDY_STIFFLES -> listOf(BUDDY_STIFFLES); BUDDY_LARRY -> listOf(BUDDY_LARRY)
    PETS_BOTH -> listOf(BUDDY_STIFFLES, BUDDY_LARRY); else -> emptyList() }

const val MODE_WIFI = 0
const val MODE_BLUETOOTH = 1

/** Version of the starter-layout set (2 = adds Steam Deck). */
/** Version of the starter-layout set (2 = adds Steam Deck, 3 = Gaming becomes an on-screen controller). */
const val STARTERS = 5
/** Default pointer speed. */
const val DEFAULT_SPEED = 2.0f

class AppState(
    var schemeIndex: Int = 0,
    var sensitivity: Float = DEFAULT_SPEED,
    var controllerDescriptor: String = "",   // "" = use any connected controller
    var current: Int = 0,                    // index into [all]; 0 = Keyboard & Mouse
    val profiles: MutableList<Profile> = Profile.defaults(),  // the user's own layouts
    var handleSide: Int = 1,                 // menu handle: 0 = left edge, 1 = right edge
    var handleY: Float = 0.4f,               // menu handle height, 0 = top, 1 = bottom
    var emojiSet: Int = 0,                   // index into EMOJI_SETS; 0 = off
    var rumbleGlow: Boolean = true,          // glow/spark border while rumbling
    var rumbleVibrate: Boolean = true,       // pass rumble on to the controller's motors
    var keepAwake: Boolean = true,           // low-latency mode: keep the Bluetooth link out of sniff
    var lastHost: String = "",               // Bluetooth address of the last PC, for auto-reconnect
    var starters: Int = STARTERS,            // which starter layouts this install has been given
    var rumbleTarget: Int = Rumble.BOTH,     // where rumble goes: controller, phone, or both
    var connectionMode: Int = MODE_WIFI,     // Wi-Fi (works on every phone) or Bluetooth
    var lastBridge: String = "",             // last SillyPad Bridge used in Wi-Fi mode (NetLink.Bridge.encode)
    var phoneId: String = java.util.UUID.randomUUID().toString().replace("-", "").take(16),
    var accel: Int = 2,                      // pointer acceleration: 0 off, 1 low, 2 medium, 3 high
    var scrollSpeed: Float = 1f,             // two-finger scroll speed multiplier
    var naturalScroll: Boolean = true,       // true = content follows fingers (like a phone)
    var stickSpeed: Float = 1.4f,            // controller stick as mouse
    var bubbleScale: Float = 1f,             // tap-bubble emoji size
    var setupOffered: Boolean = false,       // first-run "set up your PC" offer shown
    var menuDiscovered: Boolean = false,     // the menu has been opened at least once (stops the hint)
    var bassMode: Int = 0,                   // bass rumble: 0 off, 1 glow, 2 glow + vibrate
    var bassSensitivity: Float = 1f,
    var animations: Int = 2,                 // 0 off, 1 subtle, 2 full
    var glowStrength: Float = 1f,            // rumble / bass glow intensity
    var splitScreen: Boolean = true,         // extra controllers on this phone become extra players
    var petsEverywhere: Boolean = false,     // the pets also hang out on the other (non-gamepad) layouts
    var playPets: Int = PETS_BOTH,           // which pets: 1 Stiffles, 2 Larry, 3 both
    var floatGravity: Boolean = false,       // floaty, moon-like gravity for the pets
    var pets3d: Boolean = true,              // Pet World draws the pets in 3D (falls back to 2D if the phone can't)
    var buddySounds: Boolean = true,         // the companion makes noises
    var buddySize: Float = 1f,               // companion size multiplier
    var buddyVolume: Float = 0.7f,
    var loveStiffles: Float = 0.3f,          // how much each buddy likes you (their long-term memory)
    var loveLarry: Float = 0.3f,
    var screenQuality: String = "balanced",  // second screen: sharp / balanced / fast
    var screenSmooth: Boolean = false,       // second screen: smooth scaling (off = crisp pixels)
    var petsOnPads: Boolean = false,         // the pets on the on-screen gamepad layouts too (cardboard pets, mash-chaos)
    var idDevice: String = "",
    var basePresenter: Boolean = false,      // the Keyboard & Mouse layout's presenter bar (that layout itself isn't saved)               // the device [phoneId] was made on (copied to another phone: make a new one)
    var glowHue: Float = -1f,                // rumble glow colour: -1 the colour scheme's, else a hue 0..360 (set after the rest)
) {
    fun buddyLove(who: Int) = if (who == BUDDY_LARRY) loveLarry else loveStiffles
    fun setBuddyLove(who: Int, v: Float) { if (who == BUDDY_LARRY) loveLarry = v else if (who == BUDDY_STIFFLES) loveStiffles = v }

    private val base = Profile.keyboardMouse()
    /** Keyboard & Mouse first, then the user's layouts. */
    val all: List<Profile> get() = listOf(base.also { it.presenter = basePresenter }) + profiles
    val scheme get() = SCHEMES[schemeIndex.coerceIn(0, SCHEMES.lastIndex)]
    val profile: Profile get() = all[current.coerceIn(0, all.lastIndex)]

    /** The colour of layout [p]: Keyboard & Mouse is blue; others keep the one they were given, or get the next free one. */
    fun colorOf(p: Profile): Int {
        if (p.locked) return LayoutColors.BASE
        if (p.color == 0) p.color = LayoutColors.nextFree(profiles.filter { it !== p && it.color != 0 }.map { it.color })
        return p.color
    }

    companion object {
        private const val PREFS = "sillypad"; private const val KEY = "state"
        private const val KEY_GOOD = "state_last_good"; private const val KEY_BROKEN = "state_unreadable"

        /** This device (Android's per-device, per-app id). */
        private fun deviceTag(ctx: Context): String = runCatching {
            android.provider.Settings.Secure.getString(ctx.contentResolver, android.provider.Settings.Secure.ANDROID_ID)
        }.getOrNull() ?: ""

        fun load(ctx: Context): AppState = loadRaw(ctx).also { st ->
            // The PC tells phones apart by phoneId. If this app's data was copied from another phone (setting up a
            // new phone by transferring from an old one), both would share it and knock each other off the PC:
            // a phone whose id was made elsewhere gets its own.
            val dev = deviceTag(ctx)
            if (dev.isNotEmpty() && st.idDevice != dev) {
                if (st.idDevice.isNotEmpty()) st.phoneId = java.util.UUID.randomUUID().toString().replace("-", "").take(16)
                st.idDevice = dev
                runCatching { st.save(ctx) }
            }
        }

        /** Settings survive every update: a copy of the last settings that loaded fine is kept, and used if the
         *  saved ones can't be read; one unreadable layout is skipped rather than costing everything. */
        private fun loadRaw(ctx: Context): AppState {
            val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY, null) ?: return AppState()
            parse(raw)?.let { st -> prefs.edit().putString(KEY_GOOD, raw).apply(); return st }
            // couldn't read them: keep that copy to one side (never overwrite it) and fall back to the last good one
            prefs.edit().putString(KEY_BROKEN, raw).apply()
            return prefs.getString(KEY_GOOD, null)?.let { parse(it) } ?: AppState()
        }

        private fun parse(raw: String): AppState? {
            return runCatching {
                val o = JSONObject(raw)
                val list = mutableListOf<Profile>()
                o.optJSONArray("profiles")?.let { a -> for (i in 0 until a.length()) runCatching { list.add(Profile.fromJson(a.getJSONObject(i))) } }
                AppState(o.optInt("scheme"), o.optDouble("sensitivity", DEFAULT_SPEED.toDouble()).toFloat(),
                    o.optString("controller", ""), o.optInt("current"), list,
                    o.optInt("handleSide", 1), o.optDouble("handleY", 0.4).toFloat(),
                    o.optInt("emojiSet", 0), o.optBoolean("rumbleGlow", true), o.optBoolean("rumbleVibrate", true),
                    o.optBoolean("keepAwake", true), o.optString("lastHost", ""), o.optInt("starters", 1),
                    o.optInt("rumbleTarget", Rumble.BOTH), o.optInt("connectionMode", MODE_WIFI),
                    o.optString("lastBridge", ""),
                    o.optString("phoneId", "").ifEmpty { java.util.UUID.randomUUID().toString().replace("-", "").take(16) },
                    o.optInt("accel", 2).coerceIn(0, 3), o.optDouble("scrollSpeed", 1.0).toFloat().coerceIn(0.2f, 4f),
                    o.optBoolean("naturalScroll", true), o.optDouble("stickSpeed", 1.4).toFloat().coerceIn(0.2f, 4f),
                    o.optDouble("bubbleScale", 1.0).toFloat().coerceIn(0.4f, 3f),
                    o.optBoolean("setupOffered", false), o.optBoolean("menuDiscovered", false),
                    o.optInt("bassMode", 0).coerceIn(0, 2), o.optDouble("bassSensitivity", 1.0).toFloat().coerceIn(0.3f, 3f),
                    o.optInt("animations", 2).coerceIn(0, 2), o.optDouble("glowStrength", 1.0).toFloat().coerceIn(0.2f, 2f),
                    o.optBoolean("splitScreen", true),
                    o.optBoolean("petsEverywhere", false), o.optInt("playPets", PETS_BOTH).coerceIn(1, 3),
                    o.optBoolean("floatGravity", false), o.optBoolean("pets3d", true),
                    o.optBoolean("buddySounds", true),
                    o.optDouble("buddySize", 1.0).toFloat().coerceIn(0.5f, 2f),
                    o.optDouble("buddyVolume", 0.7).toFloat().coerceIn(0f, 1f),
                    o.optDouble("loveStiffles", 0.3).toFloat().coerceIn(0f, 1f), o.optDouble("loveLarry", 0.3).toFloat().coerceIn(0f, 1f),
                    o.optString("screenQuality", "balanced"), o.optBoolean("screenSmooth", false))
                    .also { st ->
                        st.petsOnPads = o.optBoolean("petsOnPads", st.petsEverywhere)
                        st.idDevice = o.optString("idDevice", "")
                        st.basePresenter = o.optBoolean("basePresenter", false)     // before 2.2 one switch did both
                        st.glowHue = o.optDouble("glowHue", -1.0).toFloat().coerceIn(-1f, 360f)
                        // 2.3.1 replaced the presenter bar with a Presentation layout: whoever used the bar gets the
                        // layout, once (the old switches are cleared, so deleting the layout later is respected)
                        if ((st.basePresenter || st.profiles.any { it.presenter }) && st.profiles.none { it.slides })
                            st.profiles.add(Profile.presentation())
                        st.basePresenter = false; st.profiles.forEach { it.presenter = false }
                        // 2.0 had one setting, "buddy" (0 none, 1 Stiffles, 2 Larry), shown on every layout: keep that choice.
                        if (!o.has("petsEverywhere") && o.has("buddy")) {
                            val b = o.optInt("buddy", BUDDY_NONE)
                            st.petsEverywhere = b != BUDDY_NONE
                            if (b == BUDDY_STIFFLES || b == BUDDY_LARRY) st.playPets = b
                        }
                        // Layouts added in later versions show up once for people who already use the app.
                        if (st.starters < 2) { st.profiles.add(Profile.steamDeck()); st.starters = 2 }
                        if (st.starters < 3) {
                            // Gaming becomes a full on-screen controller; its old starter buttons go.
                            st.profiles.firstOrNull { it.name == "Gaming" }?.let { g ->
                                g.controller = true; g.keyboard = false
                                if (g.buttons.map { it.label }.toSet() == setOf("Esc", "Tab", "Map", "Inv")) g.buttons.clear()
                            }
                            // Pointer speed is now 2x by default; only change it if it was never adjusted.
                            if (kotlin.math.abs(st.sensitivity - 1.4f) < 0.001f) st.sensitivity = DEFAULT_SPEED
                            st.starters = 3
                        }
                        if (st.starters < 4) { st.profiles.add(Profile.secondScreen()); st.starters = 4 }
                        if (st.starters < 5) {
                            if (st.profiles.none { it.pets }) st.profiles.add(Profile.petPlayground())
                            st.starters = 5
                        }
                    }
            }.getOrNull()
        }
    }

    fun save(ctx: Context) {
        val o = JSONObject().put("scheme", schemeIndex).put("sensitivity", sensitivity.toDouble())
            .put("controller", controllerDescriptor).put("current", current)
            .put("handleSide", handleSide).put("handleY", handleY.toDouble())
            .put("emojiSet", emojiSet).put("rumbleGlow", rumbleGlow).put("rumbleVibrate", rumbleVibrate).put("keepAwake", keepAwake).put("lastHost", lastHost).put("starters", starters).put("rumbleTarget", rumbleTarget)
            .put("connectionMode", connectionMode).put("lastBridge", lastBridge).put("phoneId", phoneId)
            .put("accel", accel).put("scrollSpeed", scrollSpeed.toDouble()).put("naturalScroll", naturalScroll)
            .put("stickSpeed", stickSpeed.toDouble()).put("bubbleScale", bubbleScale.toDouble())
            .put("setupOffered", setupOffered).put("menuDiscovered", menuDiscovered)
            .put("bassMode", bassMode).put("bassSensitivity", bassSensitivity.toDouble()).put("animations", animations).put("glowStrength", glowStrength.toDouble()).put("glowHue", glowHue.toDouble()).put("splitScreen", splitScreen)
            .put("petsEverywhere", petsEverywhere).put("petsOnPads", petsOnPads).put("idDevice", idDevice).put("basePresenter", basePresenter).put("playPets", playPets).put("floatGravity", floatGravity).put("pets3d", pets3d).put("buddySounds", buddySounds).put("buddySize", buddySize.toDouble()).put("buddyVolume", buddyVolume.toDouble())
            .put("loveStiffles", loveStiffles.toDouble()).put("loveLarry", loveLarry.toDouble()).put("screenQuality", screenQuality).put("screenSmooth", screenSmooth)
            .put("profiles", JSONArray().apply { profiles.forEach { put(it.toJson()) } })
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, o.toString()).apply()
    }
}
