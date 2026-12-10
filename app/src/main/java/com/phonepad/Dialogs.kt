package com.phonepad

import android.app.AlertDialog
import android.content.Context
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.SeekBar
import android.widget.TextView

/** All the pop-up menus: picking actions, editing buttons, remapping the controller, profiles. */
object Dialogs {

    private fun list(ctx: Context, title: String, items: List<String>, onPick: (Int) -> Unit) {
        AlertDialog.Builder(ctx).setTitle(title)
            .setItems(items.toTypedArray()) { _, i -> onPick(i) }
            .setNegativeButton("Cancel", null).show()
    }

    fun askText(ctx: Context, title: String, initial: String, onOk: (String) -> Unit) {
        val input = EditText(ctx).apply { setText(initial); inputType = InputType.TYPE_CLASS_TEXT; setSelectAllOnFocus(true) }
        AlertDialog.Builder(ctx).setTitle(title).setView(input)
            .setPositiveButton("OK") { _, _ -> input.text.toString().trim().takeIf { it.isNotEmpty() }?.let(onOk) }
            .setNegativeButton("Cancel", null).show()
    }

    // ---------------- action picker ----------------

    fun pickAction(ctx: Context, title: String, onPicked: (Action) -> Unit) {
        list(ctx, title, listOf("Keyboard key or combo…", "Mouse button…", "Gamepad button…", "Nothing (disable)")) { i ->
            when (i) {
                0 -> pickKey(ctx, onPicked)
                1 -> list(ctx, "Mouse button", Action.MOUSE_NAMES) { onPicked(Action.mouse(it)) }
                2 -> list(ctx, "Gamepad button on PC", Pad.NAMES) { first ->
                    // Optional second button, for chords like Steam+A (Quick Access menu).
                    list(ctx, "Also press another button? (combos like Guide + A)",
                        listOf("No, just ${Pad.NAMES[first]}") + Pad.NAMES.filterIndexed { i, _ -> i != first }) { j ->
                        if (j == 0) onPicked(Action.pad(first))
                        else {
                            val second = (0 until Pad.COUNT).filter { it != first }[j - 1]
                            onPicked(Action.padCombo(first, second))
                        }
                    }
                }
                else -> onPicked(Action.none())
            }
        }
    }

    private fun pickKey(ctx: Context, onPicked: (Action) -> Unit) {
        list(ctx, "Key", KeyMap.NAMED.map { it.first }) { i ->
            val usage = KeyMap.NAMED[i].second
            if (KeyMap.isModifier(usage)) { onPicked(Action.key(usage)); return@list }
            val mods = BooleanArray(4)
            AlertDialog.Builder(ctx).setTitle("Also hold… (optional, for combos like Ctrl+C)")
                .setMultiChoiceItems(arrayOf("Ctrl", "Shift", "Alt", "Win"), mods) { _, w, c -> mods[w] = c }
                .setPositiveButton("OK") { _, _ ->
                    var m = 0; mods.forEachIndexed { j, on -> if (on) m = m or (1 shl j) }
                    onPicked(Action.key(usage, m))
                }.show()
        }
    }

    // ---------------- custom button editor ----------------

    private val SIZES = listOf("S" to 48, "M" to 64, "L" to 84, "XL" to 110)

    fun editButton(ctx: Context, b: CustomButton, isNew: Boolean, onSave: () -> Unit, onDelete: () -> Unit) {
        val pad = (16 * ctx.resources.displayMetrics.density).toInt()
        var action = b.action
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad / 2, pad, 0) }
        val label = EditText(ctx).apply { setText(b.label); hint = "Label"; inputType = InputType.TYPE_CLASS_TEXT }
        val actionBtn = Button(ctx).apply { isAllCaps = false; text = "Does: ${action.label()}" }
        actionBtn.setOnClickListener {
            pickAction(ctx, "What should this button do?") { a ->
                val autoLabel = label.text.isBlank() || label.text.toString() == action.label() || label.text.toString() == "New"
                action = a; actionBtn.text = "Does: ${a.label()}"
                if (autoLabel) label.setText(a.label())
            }
        }
        val sizes = RadioGroup(ctx).apply { orientation = RadioGroup.HORIZONTAL }
        SIZES.forEachIndexed { i, (name, dp) ->
            sizes.addView(RadioButton(ctx).apply { text = name; id = 100 + i; isChecked = dp == b.sizeDp })
        }
        if (sizes.checkedRadioButtonId == -1) sizes.check(101)
        val toggle = CheckBox(ctx).apply { text = "Toggle (tap on, tap off) instead of hold"; isChecked = b.toggle }
        box.addView(TextView(ctx).apply { text = "Label" }); box.addView(label)
        box.addView(actionBtn)
        box.addView(TextView(ctx).apply { text = "Size" }); box.addView(sizes)
        box.addView(toggle)

        AlertDialog.Builder(ctx).setTitle(if (isNew) "New button" else "Edit button").setView(box)
            .setPositiveButton("Save") { _, _ ->
                b.label = label.text.toString().ifBlank { action.label() }
                b.action = action
                b.sizeDp = SIZES[(sizes.checkedRadioButtonId - 100).coerceIn(0, SIZES.lastIndex)].second
                b.toggle = toggle.isChecked
                onSave()
            }
            .setNeutralButton(if (isNew) "Cancel" else "Delete") { _, _ -> if (!isNew) onDelete() }
            .apply { if (!isNew) setNegativeButton("Cancel", null) }
            .show()
    }

    // ---------------- controller remapping ----------------

    fun mapping(ctx: Context, p: Profile, onChanged: () -> Unit) {
        val items = (0 until Pad.COUNT).map { "${Pad.NAMES[it]}   →   ${p.mapping[it].label()}" } +
            listOf("Left stick   →   ${p.leftStick.label}", "Right stick   →   ${p.rightStick.label}",
                   "↺  Reset to normal (every button = itself)")
        list(ctx, "Controller mapping · ${p.name}", items) { i ->
            val reopen = { onChanged(); mapping(ctx, p, onChanged) }
            when {
                i < Pad.COUNT -> pickAction(ctx, "When I press ${Pad.NAMES[i]}…") { p.mapping[i] = it; reopen() }
                i == Pad.COUNT || i == Pad.COUNT + 1 -> {
                    val left = i == Pad.COUNT
                    list(ctx, if (left) "Left stick acts as" else "Right stick acts as", StickMode.entries.map { it.label }) { m ->
                        if (left) p.leftStick = StickMode.entries[m] else p.rightStick = StickMode.entries[m]
                        reopen()
                    }
                }
                else -> {
                    for (j in 0 until Pad.COUNT) p.mapping[j] = Action.pad(j)
                    p.leftStick = StickMode.GAMEPAD; p.rightStick = StickMode.GAMEPAD
                    reopen()
                }
            }
        }
    }

    // ---------------- profiles ----------------

    /** Only the user's own layouts are listed: Keyboard & Mouse can't be renamed or deleted. */
    fun manageProfiles(ctx: Context, s: AppState, onChanged: () -> Unit) {
        if (s.profiles.isEmpty()) {
            AlertDialog.Builder(ctx).setMessage("You have no custom layouts yet. Use \"New layout\" to make one.")
                .setPositiveButton("OK", null).show(); return
        }
        list(ctx, "Manage layouts", s.profiles.map { it.name }) { i ->
            val p = s.profiles[i]
            val idx = i + 1                       // position in s.all (0 is Keyboard & Mouse)
            val opts = listOf("Rename", "Duplicate", "Delete")
            list(ctx, p.name, opts) { o ->
                when (opts[o]) {
                    "Rename" -> askText(ctx, "Rename layout", p.name) { p.name = it; onChanged() }
                    "Duplicate" -> {
                        s.profiles.add(i + 1, p.duplicate("${p.name} copy"))
                        if (s.current > idx) s.current++
                        onChanged()
                    }
                    "Delete" -> AlertDialog.Builder(ctx).setMessage("Delete \"${p.name}\"?")
                        .setPositiveButton("Delete") { _, _ ->
                            s.profiles.removeAt(i)
                            if (s.current == idx) s.current = 0 else if (s.current > idx) s.current--
                            onChanged()
                        }.setNegativeButton("Cancel", null).show()
                }
            }
        }
    }

    fun speed(ctx: Context, s: AppState, onChanged: () -> Unit) {
        val pad = (20 * ctx.resources.displayMetrics.density).toInt()
        val label = TextView(ctx)
        val bar = SeekBar(ctx).apply {
            max = 30; progress = (s.sensitivity * 10).toInt() - 3
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, v: Int, user: Boolean) {
                    s.sensitivity = (v + 3) / 10f; label.text = "Pointer speed: %.1fx".format(s.sensitivity)
                }
                override fun onStartTrackingTouch(sb: SeekBar) {}
                override fun onStopTrackingTouch(sb: SeekBar) {}
            })
        }
        label.text = "Pointer speed: %.1fx".format(s.sensitivity)
        val box = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, 0); addView(label); addView(bar) }
        AlertDialog.Builder(ctx).setTitle("Touchpad & stick speed").setView(box)
            .setPositiveButton("Done") { _, _ -> onChanged() }.setOnCancelListener { onChanged() }.show()
    }
}
