package com.sillypad

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URL

/**
 * "Set up your PC": gets SillyPad Bridge onto a computer without cables or file browsing.
 *
 * 1. The phone downloads the latest Bridge from GitHub Releases once (kept for next time).
 * 2. While the setup screen is open, the phone serves it on the local network (Wi-Fi, hotspot,
 *    USB tethering). On the PC you type the address shown, e.g. http://192.168.1.23:8080,
 *    and download it from the page. Steam Deck gets a one-line install command.
 * Nothing is installed or run on the phone: it only stores and hands over the files.
 */
object BridgeShare {
    /** Where the official builds are published (GitHub Releases, filled by the Build workflow). */
    const val RELEASES_PAGE = "https://github.com/SillyCrap/SillyPad-downloads/releases/latest"
    private const val DOWNLOAD_BASE = "https://github.com/SillyCrap/SillyPad-downloads/releases/latest/download/"
    const val WINDOWS = "SillyPadBridge.exe"
    const val DECK = "SillyPadBridge-SteamDeck.tar.gz"
    private const val MAX_AGE_MS = 3L * 24 * 3600 * 1000      // refresh copies older than 3 days

    private val main = Handler(Looper.getMainLooper())

    private fun dir(ctx: Context) = File(ctx.filesDir, "bridge").apply { mkdirs() }
    fun file(ctx: Context, name: String) = File(dir(ctx), name)

    fun haveFiles(ctx: Context) = listOf(WINDOWS, DECK).all { file(ctx, it).length() > 0 }

    // ------------------------------------------------------------------ download (once)

    /** Downloads both installers if missing or old. Callbacks run on the main thread. */
    fun fetch(ctx: Context, force: Boolean, progress: (String) -> Unit, done: (Boolean, String?) -> Unit) {
        Thread({
            try {
                for (name in listOf(WINDOWS, DECK)) {
                    val f = file(ctx, name)
                    val fresh = f.length() > 0 && System.currentTimeMillis() - f.lastModified() < MAX_AGE_MS
                    if (fresh && !force) continue
                    download(DOWNLOAD_BASE + name, f, name) { pct -> main.post { progress("Downloading $name… $pct%") } }
                }
                main.post { done(true, null) }
            } catch (e: Exception) {
                // An older copy still works; only fail if we have nothing to hand out.
                val ok = haveFiles(ctx)
                main.post { done(ok, e.message ?: e.javaClass.simpleName) }
            }
        }, "bridge-download").start()
    }

    private fun download(url: String, dest: File, name: String, onPct: (Int) -> Unit) {
        val c = URL(url).openConnection() as HttpURLConnection   // GitHub redirects to its file host
        c.instanceFollowRedirects = true
        c.connectTimeout = 15000; c.readTimeout = 30000
        c.setRequestProperty("User-Agent", "SillyPad")
        if (c.responseCode != 200) throw java.io.IOException("download failed (HTTP ${c.responseCode})")
        val total = c.contentLengthLong
        val part = File(dest.path + ".part")
        c.inputStream.use { input ->
            part.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                var got = 0L; var lastPct = -1
                while (true) {
                    val n = input.read(buf); if (n < 0) break
                    out.write(buf, 0, n); got += n
                    if (total > 0) { val p = (got * 100 / total).toInt(); if (p != lastPct) { lastPct = p; onPct(p) } }
                }
            }
        }
        // Sanity check: a Windows program starts with "MZ", a .tar.gz with 1F 8B.
        val head = part.inputStream().use { val b = ByteArray(2); it.read(b); b }
        val ok = if (name.endsWith(".exe")) head[0] == 'M'.code.toByte() && head[1] == 'Z'.code.toByte()
                 else head[0] == 0x1F.toByte() && head[1] == 0x8B.toByte()
        if (!ok) { part.delete(); throw java.io.IOException("$name looks damaged; try again") }
        if (!part.renameTo(dest)) { dest.delete(); part.renameTo(dest) }
    }

    // ------------------------------------------------------------------ addresses the PC can use

    /** (address, which network) for each network a PC could reach this phone on. */
    fun addresses(port: Int): List<Pair<String, String>> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .filterNot { n -> listOf("rmnet", "ccmni", "v4-rmnet", "dummy", "tun", "ifb", "p2p").any { n.name.startsWith(it) } }
            .flatMap { ni ->
                val kind = when {
                    ni.name.startsWith("rndis") || ni.name.startsWith("usb") || ni.name.startsWith("ncm") -> "USB tethering"
                    ni.name.startsWith("ap") || ni.name.startsWith("swlan") || ni.name.startsWith("softap") -> "Phone hotspot"
                    else -> "Wi-Fi"
                }
                ni.inetAddresses.toList().filterIsInstance<Inet4Address>().map { "http://${it.hostAddress}:$port" to kind }
            }
    }.getOrDefault(emptyList())

    // ------------------------------------------------------------------ tiny local web server

    class Server(private val ctx: Context) {
        private var socket: ServerSocket? = null
        @Volatile var running = false
            private set
        var port = 0
            private set

        /** Starts on 8080 (or the next free port). Returns false if no port could be opened. */
        fun start(): Boolean {
            for (p in 8080..8090) {
                val s = runCatching { ServerSocket(p) }.getOrNull() ?: continue
                socket = s; port = p; running = true
                Thread({ acceptLoop(s) }, "bridge-share").apply { isDaemon = true; start() }
                return true
            }
            return false
        }

        fun stop() {
            running = false
            runCatching { socket?.close() }
            socket = null
        }

        private fun acceptLoop(s: ServerSocket) {
            while (running) {
                val c = runCatching { s.accept() }.getOrNull() ?: break
                Thread({ runCatching { handle(c) }; runCatching { c.close() } }, "bridge-share-client").start()
            }
        }

        private fun readHead(input: InputStream): List<String> {
            val lines = mutableListOf<String>(); val sb = StringBuilder()
            while (lines.size < 50) {
                val ch = input.read(); if (ch < 0) break
                if (ch == '\n'.code) { val l = sb.toString().trimEnd('\r'); if (l.isEmpty()) break; lines += l; sb.clear() }
                else if (sb.length < 2048) sb.append(ch.toChar())
            }
            return lines
        }

        private fun handle(c: Socket) {
            c.soTimeout = 15000
            val head = readHead(c.getInputStream())
            val path = head.firstOrNull()?.split(" ")?.getOrNull(1)?.substringBefore("?") ?: return
            val host = head.firstOrNull { it.startsWith("Host:", ignoreCase = true) }?.substringAfter(":")?.trim()
                ?: "PHONE:$port"
            val out = c.getOutputStream()
            when (path) {
                "/", "/index.html" -> text(out, "text/html; charset=utf-8", page(host))
                "/deck" -> text(out, "text/plain; charset=utf-8", deckScript(host))
                "/$WINDOWS", "/$DECK" -> {
                    val f = file(ctx, path.removePrefix("/"))
                    if (f.length() > 0) sendFile(out, f) else text(out, "text/plain", "Not downloaded yet", 404)
                }
                else -> text(out, "text/plain", "Not found", 404)
            }
        }

        private fun text(out: OutputStream, type: String, body: String, code: Int = 200) {
            val bytes = body.toByteArray(Charsets.UTF_8)
            out.write(("HTTP/1.1 $code ${if (code == 200) "OK" else "Not Found"}\r\nContent-Type: $type\r\n" +
                "Content-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n").toByteArray())
            out.write(bytes); out.flush()
        }

        private fun sendFile(out: OutputStream, f: File) {
            out.write(("HTTP/1.1 200 OK\r\nContent-Type: application/octet-stream\r\nContent-Length: ${f.length()}\r\n" +
                "Content-Disposition: attachment; filename=\"${f.name}\"\r\nConnection: close\r\n\r\n").toByteArray())
            f.inputStream().use { it.copyTo(out, 64 * 1024) }
            out.flush()
        }

        private fun deckScript(host: String) = """#!/bin/bash
# SillyPad Bridge installer for Steam Deck, served by the SillyPad app on your phone.
set -e
T="${'$'}(mktemp -d)"
cd "${'$'}T"
echo "Downloading SillyPad Bridge from your phone..."
curl -fsSL "http://$host/$DECK" -o bridge.tar.gz
tar xzf bridge.tar.gz
bash SillyPadBridge-SteamDeck/install.sh
"""

        private fun page(host: String) = """<!DOCTYPE html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>SillyPad Bridge</title>
<style>
 body{margin:0;font-family:system-ui,-apple-system,Segoe UI,sans-serif;background:#121418;color:#e8eaf0}
 .wrap{max-width:720px;margin:0 auto;padding:40px 24px}
 h1{font-size:28px;margin:0 0 6px} p{color:#b9bdc8;line-height:1.5}
 .card{background:#1e2128;border-radius:16px;padding:22px 24px;margin:18px 0}
 h2{margin:0 0 8px;font-size:20px}
 a.btn{display:inline-block;background:linear-gradient(135deg,#3a7bff,#9b4dff);color:#fff;text-decoration:none;
   padding:12px 22px;border-radius:12px;font-weight:600;margin-top:8px}
 code{display:block;background:#0b0c0f;border-radius:10px;padding:12px 14px;margin-top:10px;color:#9fe3b5;
   font-size:15px;word-break:break-all;user-select:all}
 ol{color:#b9bdc8;line-height:1.7;padding-left:20px}
</style></head><body><div class="wrap">
<h1>🎮 SillyPad Bridge</h1>
<p>This page comes straight from your phone. Download the Bridge for this computer, then connect from SillyPad.</p>
<div class="card"><h2>Windows</h2>
<a class="btn" href="/$WINDOWS" download>Download SillyPadBridge.exe</a>
<ol><li>Open the downloaded file once. It installs itself and starts with Windows from then on.</li>
<li>If Windows shows "Windows protected your PC", click <b>More info → Run anyway</b>.</li>
<li>Allow it in the firewall question (tick <b>Public</b> too if you use your phone's hotspot).</li>
<li>For the controller, also install the free <a style="color:#8fb4f5" href="https://github.com/nefarius/ViGEmBus/releases">ViGEmBus driver</a>.</li></ol></div>
<div class="card"><h2>Steam Deck / Linux</h2>
<p>In Desktop Mode, open <b>Konsole</b> and paste this (it asks for your password once):</p>
<code>curl -fsSL http://$host/deck | bash</code>
<p>After that it starts on every boot, straight into Gaming Mode.</p>
<a class="btn" href="/$DECK" download>Or download the Steam Deck files</a></div>
</div></body></html>"""
    }
}
