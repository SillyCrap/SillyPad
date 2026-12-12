package com.sillypad

import android.app.Activity
import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter

/**
 * If SillyPad ever crashes, the error is saved and shown on the next launch
 * (with a Copy button) instead of the app just closing with no explanation.
 */
object CrashReport {
    private fun file(ctx: Context) = File(ctx.filesDir, "last_crash.txt")

    fun describe(t: Throwable, where: String): String {
        val sw = StringWriter()
        t.printStackTrace(PrintWriter(sw))
        return "SillyPad crash ($where)\n" +
            "Phone: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n\n" +
            sw.toString()
    }

    fun save(ctx: Context, text: String) = runCatching { file(ctx).writeText(text) }

    fun pending(ctx: Context): String? = file(ctx).takeIf { it.exists() }?.readText()

    fun clear(ctx: Context) { file(ctx).delete() }

    /** Show the crash screen now. */
    fun show(activity: Activity, text: String) {
        activity.startActivity(Intent(activity, CrashActivity::class.java).putExtra("text", text)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
    }
}

/** Catches crashes on any thread and saves them before the app closes. */
class SillyPadApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            CrashReport.save(this, CrashReport.describe(error, "thread ${thread.name}"))
            previous?.uncaughtException(thread, error)
        }
    }
}

/** Plain screen (no app features, so it can't crash itself) showing the saved error. */
class CrashActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val text = intent.getStringExtra("text") ?: CrashReport.pending(this) ?: "No crash details were saved."
        val pad = (16 * resources.displayMetrics.density).toInt()

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        col.addView(TextView(this).apply {
            this.text = "SillyPad hit an error"
            textSize = 20f; setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD
        })
        col.addView(TextView(this).apply {
            this.text = "Tap Copy and paste this to Claude so it can be fixed."
            setTextColor(Color.LTGRAY); setPadding(0, pad / 2, 0, pad / 2)
        })
        val buttons = LinearLayout(this)
        buttons.addView(Button(this).apply {
            this.text = "Copy"
            setOnClickListener {
                (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                    .setPrimaryClip(ClipData.newPlainText("SillyPad crash", text))
                Toast.makeText(this@CrashActivity, "Copied", Toast.LENGTH_SHORT).show()
            }
        })
        buttons.addView(Button(this).apply {
            this.text = "Try again"
            setOnClickListener {
                CrashReport.clear(this@CrashActivity)
                startActivity(Intent(this@CrashActivity, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
                finish()
            }
        })
        col.addView(buttons)
        col.addView(TextView(this).apply {
            this.text = text; setTextColor(Color.rgb(255, 180, 160)); typeface = Typeface.MONOSPACE
            textSize = 11f; setTextIsSelectable(true); setPadding(0, pad, 0, 0)
        })
        setContentView(ScrollView(this).apply { setBackgroundColor(Color.rgb(20, 20, 24)); addView(col) })
    }
}
