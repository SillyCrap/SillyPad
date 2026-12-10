package com.phonepad

/**
 * One composite HID device = keyboard (ID 1) + mouse (ID 2) + gamepad (ID 3).
 * The PC sees three separate input devices, all live at once.
 */
object HidDescriptor {
    const val ID_KEYBOARD = 1
    const val ID_MOUSE = 2
    const val ID_GAMEPAD = 3
    const val ID_RUMBLE = 4

    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    val DESCRIPTOR: ByteArray = b(
        // ---------------- Keyboard ----------------
        // Report: [modifiers][reserved][k1..k6]  (8 bytes)
        0x05, 0x01,       // Usage Page (Generic Desktop)
        0x09, 0x06,       // Usage (Keyboard)
        0xA1, 0x01,       // Collection (Application)
        0x85, ID_KEYBOARD,
        0x05, 0x07,       //   Usage Page (Keyboard/Keypad)
        0x19, 0xE0,       //   Usage Min (Left Ctrl)
        0x29, 0xE7,       //   Usage Max (Right GUI)
        0x15, 0x00,
        0x25, 0x01,
        0x75, 0x01,
        0x95, 0x08,
        0x81, 0x02,       //   Input (Data,Var,Abs) - modifier bits
        0x95, 0x01,
        0x75, 0x08,
        0x81, 0x01,       //   Input (Const) - reserved
        0x95, 0x06,
        0x75, 0x08,
        0x15, 0x00,
        0x25, 0x73,       //   Logical Max 115 (up to F24)
        0x05, 0x07,
        0x19, 0x00,
        0x29, 0x73,
        0x81, 0x00,       //   Input (Data,Array) - 6 key slots
        0xC0,

        // ---------------- Mouse ----------------
        // Report: [buttons][dx][dy][wheel][hwheel]  (5 bytes)
        0x05, 0x01,
        0x09, 0x02,       // Usage (Mouse)
        0xA1, 0x01,
        0x85, ID_MOUSE,
        0x09, 0x01,       //   Usage (Pointer)
        0xA1, 0x00,       //   Collection (Physical)
        0x05, 0x09,       //     Usage Page (Buttons)
        0x19, 0x01,
        0x29, 0x05,
        0x15, 0x00,
        0x25, 0x01,
        0x95, 0x05,
        0x75, 0x01,
        0x81, 0x02,       //     5 buttons
        0x95, 0x01,
        0x75, 0x03,
        0x81, 0x01,       //     3 bits padding
        0x05, 0x01,
        0x09, 0x30,       //     X
        0x09, 0x31,       //     Y
        0x09, 0x38,       //     Wheel
        0x15, 0x81,       //     -127
        0x25, 0x7F,       //     127
        0x75, 0x08,
        0x95, 0x03,
        0x81, 0x06,       //     Input (Data,Var,Rel)
        0x05, 0x0C,       //     Usage Page (Consumer)
        0x0A, 0x38, 0x02, //     Usage (AC Pan) - horizontal scroll
        0x15, 0x81,
        0x25, 0x7F,
        0x75, 0x08,
        0x95, 0x01,
        0x81, 0x06,
        0xC0,
        0xC0,

        // ---------------- Gamepad ----------------
        // Report: [btn lo][btn hi][hat|pad][LX lo,hi][LY][RX][RY][LT][RT]  (13 bytes)
        0x05, 0x01,
        0x09, 0x05,       // Usage (Game Pad)
        0xA1, 0x01,
        0x85, ID_GAMEPAD,
        0x05, 0x09,       //   Buttons 1..16
        0x19, 0x01,
        0x29, 0x10,
        0x15, 0x00,
        0x25, 0x01,
        0x75, 0x01,
        0x95, 0x10,
        0x81, 0x02,
        0x05, 0x01,       //   Hat switch (D-pad)
        0x09, 0x39,
        0x15, 0x00,
        0x25, 0x07,
        0x35, 0x00,
        0x46, 0x3B, 0x01, //   Physical Max 315
        0x65, 0x14,       //   Unit (Degrees)
        0x75, 0x04,
        0x95, 0x01,
        0x81, 0x42,       //   Input (Data,Var,Abs,Null)
        0x65, 0x00,       //   Unit (None)
        0x45, 0x00,       //   Physical Max 0 (reset)
        0x75, 0x04,
        0x95, 0x01,
        0x81, 0x01,       //   4 bits padding
        0x09, 0x30,       //   X  (left stick X)
        0x09, 0x31,       //   Y  (left stick Y)
        0x09, 0x32,       //   Z  (right stick X)
        0x09, 0x35,       //   Rz (right stick Y)
        0x16, 0x01, 0x80, //   -32767
        0x26, 0xFF, 0x7F, //   32767
        0x75, 0x10,
        0x95, 0x04,
        0x81, 0x02,
        0x09, 0x33,       //   Rx (left trigger)
        0x09, 0x34,       //   Ry (right trigger)
        0x15, 0x00,
        0x26, 0xFF, 0x00, //   255
        0x75, 0x08,
        0x95, 0x02,
        0x81, 0x02,
        0xC0,

        // ---------------- Rumble (PC -> phone) ----------------
        // Vendor-defined output report: [big motor 0-255][small motor 0-255].
        // Windows ignores it unless a program writes to it, so it's harmless; a PC-side
        // helper can send game rumble here and the phone glows + vibrates your controller.
        0x06, 0x00, 0xFF, // Usage Page (Vendor 0xFF00)
        0x09, 0x01,       // Usage (Vendor 1)
        0xA1, 0x01,       // Collection (Application)
        0x85, ID_RUMBLE,
        0x09, 0x02,       //   Usage (Vendor 2)
        0x15, 0x00,
        0x26, 0xFF, 0x00,
        0x75, 0x08,
        0x95, 0x02,
        0x91, 0x02,       //   Output (Data,Var,Abs)
        0xC0,
    )
}
