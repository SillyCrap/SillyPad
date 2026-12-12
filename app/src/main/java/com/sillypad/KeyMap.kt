package com.sillypad

/** USB HID keyboard usage codes and names. */
object KeyMap {
    const val MOD_LCTRL = 0x01; const val MOD_LSHIFT = 0x02; const val MOD_LALT = 0x04; const val MOD_LGUI = 0x08

    const val ENTER = 0x28; const val ESC = 0x29; const val BACKSPACE = 0x2A; const val TAB = 0x2B
    const val SPACE = 0x2C; const val CAPS = 0x39; const val DELETE = 0x4C; const val HOME = 0x4A; const val END = 0x4D
    const val PAGE_UP = 0x4B; const val PAGE_DOWN = 0x4E; const val INSERT = 0x49; const val PRINT_SCREEN = 0x46
    const val RIGHT = 0x4F; const val LEFT = 0x50; const val DOWN = 0x51; const val UP = 0x52
    const val LCTRL = 0xE0; const val LSHIFT = 0xE1; const val LALT = 0xE2; const val LGUI = 0xE3

    fun letter(c: Char) = 0x04 + (c.lowercaseChar() - 'a')
    fun digit(d: Int) = if (d == 0) 0x27 else 0x1E + d - 1
    /** F1..F24 */
    fun f(n: Int) = if (n <= 12) 0x3A + n - 1 else 0x68 + n - 13

    fun isModifier(usage: Int) = usage in 0xE0..0xE7

    /** Every key you can pick when binding a button, in picker order. */
    val NAMED: List<Pair<String, Int>> = buildList {
        add("Esc" to ESC); add("Tab" to TAB); add("Enter" to ENTER); add("Space" to SPACE)
        add("Backspace" to BACKSPACE); add("Delete" to DELETE); add("Insert" to INSERT)
        add("Home" to HOME); add("End" to END); add("Page Up" to PAGE_UP); add("Page Down" to PAGE_DOWN)
        add("Up" to UP); add("Down" to DOWN); add("Left" to LEFT); add("Right" to RIGHT)
        add("Caps Lock" to CAPS); add("Print Screen" to PRINT_SCREEN); add("Scroll Lock" to 0x47)
        add("Pause" to 0x48); add("Menu" to 0x65)
        add("Shift" to LSHIFT); add("Ctrl" to LCTRL); add("Alt" to LALT); add("Win" to LGUI)
        for (ch in 'A'..'Z') add(ch.toString() to letter(ch))
        for (d in 0..9) add(d.toString() to digit(d))
        for (n in 1..24) add("F$n" to f(n))
        add("-" to 0x2D); add("=" to 0x2E); add("[" to 0x2F); add("]" to 0x30); add("\\" to 0x31)
        add(";" to 0x33); add("'" to 0x34); add("` (tilde)" to 0x35); add("," to 0x36); add("." to 0x37); add("/" to 0x38)
    }

    private val byUsage = NAMED.associate { it.second to it.first }
    fun nameOf(usage: Int): String = byUsage[usage] ?: "Key 0x%02X".format(usage)
}
