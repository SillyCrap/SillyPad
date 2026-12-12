package com.sillypad

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * Layout sharing. A layout becomes a short code:  SILLYPAD1:<compressed, base64url JSON>
 * The same code is shown as a QR code, or sent as text (messages, email, Discord…).
 */
object Share {
    private const val PREFIX = "SILLYPAD1:"
    private val FIND = Regex("SILLYPAD1:([A-Za-z0-9_-]+)")
    private const val MAX_BYTES = 64 * 1024

    fun encode(p: Profile): String {
        val raw = p.toJson().toString().toByteArray(Charsets.UTF_8)
        val d = Deflater(Deflater.BEST_COMPRESSION).apply { setInput(raw); finish() }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!d.finished()) out.write(buf, 0, d.deflate(buf))
        d.end()
        return PREFIX + Base64.encodeToString(out.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    /** Finds a layout code anywhere in [text] (so a whole pasted message works). Null if none/invalid. */
    fun decode(text: String): Profile? = runCatching {
        val b64 = FIND.find(text.replace(Regex("\\s"), ""))?.groupValues?.get(1) ?: return null
        val packed = Base64.decode(b64, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
        val inf = Inflater().apply { setInput(packed) }
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        while (!inf.finished()) {
            val n = inf.inflate(buf)
            if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
            out.write(buf, 0, n)
            if (out.size() > MAX_BYTES) return null   // refuse oversized payloads
        }
        inf.end()
        val p = Profile.fromJson(JSONObject(out.toString("UTF-8")))
        // Keep imported buttons sane: on screen and a sensible size.
        p.buttons.forEach {
            it.cx = it.cx.coerceIn(0f, 1f); it.cy = it.cy.coerceIn(0f, 1f)
            it.sizeDp = it.sizeDp.coerceIn(36, 140); it.label = it.label.take(24)
        }
        p.name = p.name.take(40).ifBlank { "Imported" }
        p
    }.getOrNull()

    fun qrBitmap(text: String, sizePx: Int): Bitmap {
        val hints = mapOf(EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.L, EncodeHintType.MARGIN to 2)
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, sizePx, sizePx, hints)
        val px = IntArray(m.width * m.height)
        for (y in 0 until m.height) for (x in 0 until m.width) px[y * m.width + x] = if (m[x, y]) Color.BLACK else Color.WHITE
        return Bitmap.createBitmap(px, m.width, m.height, Bitmap.Config.ARGB_8888)
    }
}
