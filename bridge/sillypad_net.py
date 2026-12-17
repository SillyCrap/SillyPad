"""
SillyPad Wi-Fi mode: shared by the Windows and Linux/Steam Deck bridges.

The phone sends the same input reports it would send over Bluetooth, but over the local
network, and the bridge turns them into a real keyboard, mouse and Xbox controller.

Protocol (port 47800, UDP for discovery and TCP for input)
  discovery  phone -> broadcast   "SILLYPAD_DISCOVER 1"
             bridge -> phone      "SILLYPAD_BRIDGE 1 <tcp port> <bridge id> <bridge name>"
  handshake  phone -> bridge      "HELLO 1 <phone id> <phone name>\\n"
             bridge -> phone      "OK <bridge name>\\n" | "WAIT\\n" (asking the user) | "DENIED <why>\\n"
  frames     [length][report id][report bytes]   both directions, after OK
             phone -> bridge: 1 keyboard (8), 2 mouse (5), 3 gamepad (13), 0 ping
             bridge -> phone: 4 rumble [big, small], 0 ping,
                              5 switch layout: utf-8 "<layout name>\n<program>" ("" name = back to before)
             phone -> bridge: 7 layout list starts, 6 one layout name (utf-8) - sent on connect/changes
             bridge -> phone: 8 bass level [0-255] (only while the phone asked for it)
             phone -> bridge: 9 bass wanted [1 = measure the PC's bass, 0 = stop]
             bridge -> phone: 10 your player number [1-4, 0 = all controller slots taken]
             phone -> bridge: 11 extra controller [sub 1-3][13-byte gamepad report] (split-screen)
             bridge -> phone: 12 extra controller rumble [sub][big][small]
             phone -> bridge: 13 laser pointer [x u16][y u16][on] (presenter: the bridge draws a dot)
  versions   HELLO may carry "v=<app version>" before the name; OK carries "\tv=<bridge version>"
  players    every phone is its own player (own virtual controller); keyboard and mouse are shared
  Either side drops the connection after 6 s of silence (both ping every second).

Security: a phone must be approved once (Windows asks; Steam Deck accepts new phones only
during a pairing window after it starts). Approved phones are remembered.
"""
import json
import math
import os
from array import array
import socket
import struct
import threading
import time
import uuid

PORT = 47800
PROTO = "1"
DISCOVER = b"SILLYPAD_DISCOVER 1"
ID_PING, ID_KEYBOARD, ID_MOUSE, ID_GAMEPAD, ID_RUMBLE = 0, 1, 2, 3, 4
ID_SWITCH_LAYOUT, ID_LAYOUT_NAME, ID_LAYOUTS_CLEAR = 5, 6, 7
ID_BASS, ID_BASS_WANTED = 8, 9
ID_PLAYER, ID_EXTRA_PAD, ID_EXTRA_RUMBLE = 10, 11, 12
ID_POINTER = 13                 # phone -> bridge: laser pointer [x lo, x hi, y lo, y hi (0-65535 of the screen), on]
ID_WANT_PLAYER = 14             # phone -> bridge: [which of its controllers (0 its own), the player number it wants]
MAX_PLAYERS = 5                 # players 1-4 are Xbox (XInput, which stops at 4); player 5 is a DualShock 4

# The bridge's version. Must match the app's versionName (a CI test checks this).
VERSION = "2.4.5"


def version_tuple(v):
    """'1.6.0' -> (1, 6, 0); anything unreadable -> (0,)."""
    try:
        return tuple(int(x) for x in str(v).strip().lstrip("vV").split("."))
    except ValueError:
        return (0,)
REPORT_SIZES = {ID_KEYBOARD: 8, ID_MOUSE: 5, ID_GAMEPAD: 13}
IDLE_TIMEOUT = 10.0     # seconds of silence before giving up on a phone (Wi-Fi hiccups are shorter)

# ----------------------------------------------------------------------------- keyboard tables

# HID keyboard usage -> (PC scan code set 1, extended). Used for Windows SendInput.
HID_TO_SCAN = {}
for _i, _c in enumerate("abcdefghijklmnopqrstuvwxyz"):
    HID_TO_SCAN[0x04 + _i] = ({"a": 0x1E, "b": 0x30, "c": 0x2E, "d": 0x20, "e": 0x12, "f": 0x21, "g": 0x22,
                              "h": 0x23, "i": 0x17, "j": 0x24, "k": 0x25, "l": 0x26, "m": 0x32, "n": 0x31,
                              "o": 0x18, "p": 0x19, "q": 0x10, "r": 0x13, "s": 0x1F, "t": 0x14, "u": 0x16,
                              "v": 0x2F, "w": 0x11, "x": 0x2D, "y": 0x15, "z": 0x2C}[_c], False)
for _i in range(10):                                   # 1..9, 0
    HID_TO_SCAN[0x1E + _i] = (0x02 + _i, False)
HID_TO_SCAN.update({
    0x28: (0x1C, False), 0x29: (0x01, False), 0x2A: (0x0E, False), 0x2B: (0x0F, False), 0x2C: (0x39, False),
    0x2D: (0x0C, False), 0x2E: (0x0D, False), 0x2F: (0x1A, False), 0x30: (0x1B, False), 0x31: (0x2B, False),
    0x32: (0x2B, False), 0x33: (0x27, False), 0x34: (0x28, False), 0x35: (0x29, False), 0x36: (0x33, False),
    0x37: (0x34, False), 0x38: (0x35, False), 0x39: (0x3A, False),
    0x44: (0x57, False), 0x45: (0x58, False),                                   # F11, F12
    0x46: (0x37, True), 0x47: (0x46, False),                                    # PrtSc, Scroll Lock
    0x49: (0x52, True), 0x4A: (0x47, True), 0x4B: (0x49, True), 0x4C: (0x53, True),
    0x4D: (0x4F, True), 0x4E: (0x51, True), 0x4F: (0x4D, True), 0x50: (0x4B, True),
    0x51: (0x50, True), 0x52: (0x48, True), 0x65: (0x5D, True),                 # arrows, Menu
    0xE0: (0x1D, False), 0xE1: (0x2A, False), 0xE2: (0x38, False), 0xE3: (0x5B, True),
    0xE4: (0x1D, True), 0xE5: (0x36, False), 0xE6: (0x38, True), 0xE7: (0x5C, True),
})
for _i in range(10):                                   # F1..F10
    HID_TO_SCAN[0x3A + _i] = (0x3B + _i, False)
for _i, _s in enumerate([0x64, 0x65, 0x66, 0x67, 0x68, 0x69, 0x6A, 0x6B, 0x6C, 0x6D, 0x6E, 0x76]):
    HID_TO_SCAN[0x68 + _i] = (_s, False)               # F13..F24
HID_PAUSE = 0x48                                       # sent as a virtual key on Windows (no simple scan code)

# Linux key codes equal set-1 scan codes for the main block; these are the exceptions.
_LINUX_EXTENDED = {0x37: 99, 0x52: 110, 0x47: 102, 0x49: 104, 0x53: 111, 0x4F: 107, 0x51: 109, 0x4D: 106,
                   0x4B: 105, 0x50: 108, 0x48: 103, 0x5D: 127, 0x5B: 125, 0x5C: 126, 0x1D: 97, 0x38: 100}


def linux_keycode(usage):
    """HID keyboard usage -> Linux KEY_* code, or None."""
    if usage == HID_PAUSE:
        return 119                                     # KEY_PAUSE
    if 0x68 <= usage <= 0x73:
        return 183 + (usage - 0x68)                    # KEY_F13..KEY_F24
    sc = HID_TO_SCAN.get(usage)
    if sc is None:
        return None
    scan, ext = sc
    return _LINUX_EXTENDED.get(scan) if ext else scan


# ----------------------------------------------------------------------------- decoding reports

class InputDecoder:
    """Turns SillyPad reports into simple events (diffing against the previous report):
      ("key", usage, down)   ("button", index 0-4, down)   ("move", dx, dy)
      ("wheel", vertical, horizontal)   ("pad", 13-byte gamepad report)
      ("layouts_clear",)   ("layout_name", name)   (the phone's layout list, for game rules)"""

    def __init__(self):
        self.keys = set()
        self.buttons = 0
        self.pointer_on = False

    def decode(self, payload):
        if not payload:
            return []
        rid, body = payload[0], bytes(payload[1:])
        if rid == ID_LAYOUTS_CLEAR:
            return [("layouts_clear",)]
        if rid == ID_EXTRA_PAD:
            if len(body) == 14 and 1 <= body[0] <= 3:
                return [("pad_extra", body[0], bytes(body[1:]))]
            return []
        if rid == ID_WANT_PLAYER:
            if len(body) == 2 and body[0] <= 3 and 1 <= body[1] <= MAX_PLAYERS:
                return [("want_player", body[0], body[1])]
            return []
        if rid == ID_BASS_WANTED:
            return [("bass_wanted", bool(body[:1] == b"\x01"))]
        if rid == ID_POINTER:
            if len(body) != 5:
                return []
            x, y = struct.unpack_from("<HH", body)
            self.pointer_on = body[4] == 1
            return [("pointer", x / 65535, y / 65535, self.pointer_on)]
        if rid == ID_LAYOUT_NAME:
            return [("layout_name", body.decode("utf-8", "replace")[:60])] if body else []
        if REPORT_SIZES.get(rid) != len(body):
            return []
        if rid == ID_KEYBOARD:
            now = {0xE0 + i for i in range(8) if body[0] & (1 << i)} | {k for k in body[2:8] if k > 3}
            ev = [("key", k, False) for k in sorted(self.keys - now)] + [("key", k, True) for k in sorted(now - self.keys)]
            self.keys = now
            return ev
        if rid == ID_MOUSE:
            b, dx, dy, wheel, pan = body[0], *struct.unpack("bbbb", body[1:5])
            ev = [("button", i, bool(b & (1 << i))) for i in range(5) if (b ^ self.buttons) & (1 << i)]
            self.buttons = b
            if dx or dy:
                ev.append(("move", dx, dy))
            if wheel or pan:
                ev.append(("wheel", wheel, pan))
            return ev
        if rid == ID_GAMEPAD:
            return [("pad", body)]
        return []

    def release_all(self):
        """Events that let go of everything still held (connection lost)."""
        ev = [("key", k, False) for k in sorted(self.keys)] + \
             [("button", i, False) for i in range(5) if self.buttons & (1 << i)]
        if self.pointer_on:
            ev.append(("pointer", 0.5, 0.5, False))          # the phone left mid-presentation: hide the laser
        self.keys, self.buttons, self.pointer_on = set(), 0, False
        return ev


# ----------------------------------------------------------------------------- framing

def coalesce(events):
    """Input that arrived together -> as few actions as possible, with the same result.

    If the PC falls behind (two phones streaming sticks and the touchpad at once), reports pile up in the
    network buffer and everything lags further and further behind. So each batch is merged before it's applied:
      - mouse moves add up, and so do scroll steps (a click or a key in between keeps them apart, so
        "move, then click" stays in that order);
      - of several controller reports from the same controller, only the newest is kept, unless a button
        or the d-pad changed in between: a quick tap is never lost, only in-between stick positions are.
    Everything else is kept, in order."""
    out = []
    last_move = last_wheel = None
    last_pad = {}
    for ev in events:
        k = ev[0]
        if k == "move":
            if last_move is not None:
                m = out[last_move]
                out[last_move] = ("move", m[1] + ev[1], m[2] + ev[2])
                continue
            last_move = len(out)
        elif k == "wheel":
            if last_wheel is not None:
                w = out[last_wheel]
                out[last_wheel] = ("wheel", w[1] + ev[1], w[2] + ev[2])
                continue
            last_wheel = len(out)
        elif k in ("pad", "pad_extra"):
            key, body = (k,) if k == "pad" else (k, ev[1]), ev[-1]
            i = last_pad.get(key)
            if i is not None and out[i][-1][:3] == body[:3]:     # same buttons: only the sticks moved
                out[i] = ev
                continue
            last_pad[key] = len(out)
        elif k in ("button", "key"):
            last_move = last_wheel = None                        # keep moves before / after a click apart
        out.append(ev)
    return out


def frame(payload):
    return bytes([len(payload)]) + bytes(payload)


class FrameReader:
    """Reassembles [length][payload] frames from a TCP byte stream."""

    def __init__(self):
        self.buf = bytearray()

    def feed(self, data):
        self.buf += data
        out = []
        while self.buf and len(self.buf) >= 1 + self.buf[0]:
            n = self.buf[0]
            out.append(bytes(self.buf[1:1 + n]))
            del self.buf[:1 + n]
        return out


def parse_hello(line):
    """'HELLO 1 <phone id> [v=<app version>] <name>' -> (phone_id, name, version) or None.
    (version is "" for older apps that don't send one.)"""
    parts = line.strip().split(" ", 3)
    if len(parts) < 3 or parts[0] != "HELLO" or parts[1] != PROTO or not parts[2]:
        return None
    rest = parts[3] if len(parts) > 3 else ""
    version = ""
    if rest.startswith("v="):
        v, _, rest = rest.partition(" ")
        version = v[2:][:20]
    return parts[2][:64], (rest or "Phone")[:64], version


def bridge_reply(port, bridge_id, name):
    return f"SILLYPAD_BRIDGE {PROTO} {port} {bridge_id} {name}".encode()


# ----------------------------------------------------------------------------- remembered phones

class TrustStore:
    """Remembers this bridge's id and which phones were approved (JSON file)."""

    def __init__(self, path):
        self.path = path
        self.lock = threading.Lock()
        try:
            with open(path) as f:
                self.data = json.load(f)
        except (OSError, ValueError):
            self.data = {}
        self.data.setdefault("bridge_id", uuid.uuid4().hex[:12])
        self.data.setdefault("phones", {})
        self._save()

    @property
    def bridge_id(self):
        return self.data["bridge_id"]

    def trusted(self, phone_id):
        return phone_id in self.data["phones"]

    def trust(self, phone_id, name):
        with self.lock:
            self.data["phones"][phone_id] = name
            self._save()

    def _save(self):
        try:
            os.makedirs(os.path.dirname(self.path) or ".", exist_ok=True)
            tmp = self.path + ".tmp"
            with open(tmp, "w") as f:
                json.dump(self.data, f, indent=1)
            os.replace(tmp, self.path)
        except OSError:
            pass


# ----------------------------------------------------------------------------- bass rumble

class BassMeter:
    """How much deep bass (below ~120 Hz) is in an audio stream, as 0..1 levels (50 per second).

    Two one-pole low-pass filters keep the bass, a very slow one removes the DC offset, and the
    RMS of each 20 ms window is compared with the loudest recent bass (which fades over ~10 s),
    so it adapts to the volume. True silence is 0. Pure Python: no audio libraries needed."""

    def __init__(self, rate=48000, channels=2, cutoff=120.0, window_ms=20, sensitivity=1.0):
        self.rate, self.channels = rate, max(1, channels)
        self.a = 1 - math.exp(-2 * math.pi * cutoff / rate)
        self.adc = 1 - math.exp(-2 * math.pi * 15.0 / rate)
        self.lp1 = self.lp2 = self.dc = 0.0
        self.window = max(1, int(rate * window_ms / 1000))
        self.acc, self.n = 0.0, 0
        self.peak = 0.02
        self.sensitivity = sensitivity
        self._tail = b""

    def feed(self, pcm):
        """16-bit little-endian interleaved PCM bytes -> list of new levels."""
        pcm = self._tail + bytes(pcm)
        frame = 2 * self.channels
        usable = len(pcm) - len(pcm) % frame
        self._tail = pcm[usable:]
        samples = array("h")
        samples.frombytes(pcm[:usable])
        a, adc, lp1, lp2, dc = self.a, self.adc, self.lp1, self.lp2, self.dc
        acc, n, win, ch = self.acc, self.n, self.window, self.channels
        # Mix every channel: on 5.1/7.1 the subwoofer has its own (LFE) channel, and that's the bass we want.
        scale = 1 / (32768 * ch)
        levels = []
        for i in range(0, len(samples), ch):
            if ch == 2:
                x = (samples[i] + samples[i + 1]) * scale
            elif ch == 1:
                x = samples[i] * scale
            else:
                x = sum(samples[i:i + ch]) * scale
            lp1 += a * (x - lp1)
            lp2 += a * (lp1 - lp2)
            dc += adc * (lp2 - dc)
            y = lp2 - dc
            acc += y * y
            n += 1
            if n >= win:
                levels.append(self._level(math.sqrt(acc / n)))
                acc, n = 0.0, 0
        self.lp1, self.lp2, self.dc, self.acc, self.n = lp1, lp2, dc, acc, n
        return levels

    def _level(self, rms):
        self.peak = max(rms, self.peak * 0.9986, 0.02)      # loudest recent bass, fading over ~10 s
        if rms < 0.003:                                      # silence (about -50 dB)
            return 0.0
        return min(1.0, (rms / self.peak) ** 1.6 * self.sensitivity)


class BassCapture:
    """Listens to what the computer is playing and sends bass levels, while the phone wants them.

    open_source() -> (read, rate, channels, close): platform-specific (WASAPI loopback on Windows,
    PipeWire monitor on Linux). The sound itself never leaves the computer: only the level does."""

    def __init__(self, open_source, send_level, log=print):
        self.open_source, self.send_level, self.log = open_source, send_level, log
        self.running = False
        self.thread = None

    def set_wanted(self, on):
        if on and not self.running:
            self.running = True
            self.thread = threading.Thread(target=self._run, daemon=True)
            self.thread.start()
        elif not on and self.running:
            self.running = False

    def _run(self):
        failures = 0
        last = -1
        while self.running:
            try:
                read, rate, channels, close = self.open_source()
            except Exception as e:  # noqa: BLE001
                failures += 1
                if failures == 1:
                    self.log(f"Bass rumble: can't listen to the computer's audio ({e!r}); retrying.")
                time.sleep(min(30, 2 * failures))
                continue
            self.log("Bass rumble: listening to the computer's audio (only the bass level is sent).")
            meter = BassMeter(rate, channels)
            try:
                while self.running:
                    data = read()
                    if not data:
                        break
                    for lvl in meter.feed(data):
                        q = int(lvl * 255)
                        if q != last:
                            last = q
                            self.send_level(lvl)
            except Exception as e:  # noqa: BLE001  (device changed, stream ended…)
                self.log(f"Bass rumble: audio stream ended ({e!r}); reopening.")
            finally:
                try:
                    close()
                except Exception:  # noqa: BLE001
                    pass
            time.sleep(0.5)
        self.send_level(0.0)
        self.log("Bass rumble: stopped listening.")


# ----------------------------------------------------------------------------- server

class _Client:
    """One connected phone."""

    def __init__(self, sock, phone_id, name, version, addr):
        self.sock, self.phone_id, self.name, self.version, self.addr = sock, phone_id, name, version, addr
        self.decoder = InputDecoder()
        self.subs = {}                  # 0 = the phone's own controller, 1-3 = extra controllers -> player
        self.wants_bass = False
        self.send_lock = threading.Lock()
        self.drop_reason = ""
        self.last_rx = time.monotonic()

    @property
    def player(self):
        return self.subs.get(0, 0)


class NetServer:
    """Discovery responder + TCP server for several phones at once (split-screen).

    Every phone is its own player (1-4) with its own virtual controller; extra controllers on a
    phone become more players. Keyboard and mouse input from any phone is shared. A phone that
    reconnects replaces its old connection and gets its player number back.

    on_events(events, player)   decoded input (see InputDecoder); player 0 = no controller slot
    approve(id, name)           asked for phones not yet trusted; return True to allow (may block)
    log(msg)                    status messages
    on_screen(sock, phone_id)   serves a phone's second-screen connection (blocks); None = not offered
    """

    def __init__(self, name, trust, on_events, approve, log=print, port=PORT, host="0.0.0.0", on_screen=None, hub=None):
        self.name = name.replace("\n", " ").replace("\t", " ")[:40] or "PC"
        self.trust, self.on_events, self.approve, self.log = trust, on_events, approve, log
        self.on_screen = on_screen
        self.hub = hub                           # the update hub (sillypad_updates.UpdateHub), if updates are on
        self.port, self.host = port, host
        self.clients = {}               # phone id -> _Client
        self.pending = {}               # phone id -> approval in progress: {"done": Event, "ok": bool}
        self.player_of = {}             # (phone id, sub) -> player, remembered across reconnects
        self.lock = threading.Lock()
        self.reported_errors = set()
        self.running = False
        self.udp = self.tcp = None

    # --- lifecycle ---
    def start(self):
        """Binds the port exclusively: if another bridge already runs, this raises instead of
        silently sharing the port (Windows' SO_REUSEADDR would let two bridges split the phones' traffic)."""
        self.tcp = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.udp = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        try:
            if hasattr(socket, "SO_EXCLUSIVEADDRUSE"):                       # Windows
                self.tcp.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
                self.udp.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            else:                                                          # Linux: quick restarts only
                self.tcp.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            self.tcp.bind((self.host, self.port))
            self.port = self.tcp.getsockname()[1]
            self.udp.bind((self.host, self.port))
            self.tcp.listen(8)
        except OSError:
            for sk in (self.tcp, self.udp):
                sk.close()
            raise
        self.running = True
        threading.Thread(target=self._discovery, daemon=True).start()
        threading.Thread(target=self._accept, daemon=True).start()
        self.log(f"Wi-Fi mode ready: SillyPad can find this computer as \"{self.name}\" (port {self.port}).")
        return self

    def stop(self):
        self.running = False
        for s in (self.udp, self.tcp):
            try:
                s.shutdown(socket.SHUT_RDWR)          # wakes the threads waiting on it, so the port is really free
            except (OSError, AttributeError):
                pass
            try:
                s.close()
            except (OSError, AttributeError):
                pass
        with self.lock:
            socks = [c.sock for c in self.clients.values()]
        for sk in socks:
            try:
                sk.close()
            except OSError:
                pass

    # --- who's connected ---
    @property
    def connected(self):
        return bool(self.clients)

    @property
    def client_name(self):
        with self.lock:
            return ", ".join(c.name for c in self.clients.values())

    def phones(self):
        """[(name, player, app version, extra players)] of connected phones, for the tray."""
        with self.lock:
            return [(c.name, c.player, c.version, sorted(p for s, p in c.subs.items() if s)) for c in self.clients.values()]

    def _held_players(self, except_key=None):
        return {p for c in self.clients.values() for s, p in c.subs.items() if (c.phone_id, s) != except_key and p}

    def _assign(self, client, sub):
        """Player number for a phone's controller: its old number if still free, else the lowest free one."""
        with self.lock:
            if sub in client.subs:
                return client.subs[sub]
            key = (client.phone_id, sub)
            held = self._held_players(except_key=key)
            p = self.player_of.get(key)
            if not p or p in held:
                p = next((n for n in range(1, MAX_PLAYERS + 1) if n not in held), 0)
            if p:
                self.player_of[key] = p
            client.subs[sub] = p
            return p

    # --- player order ---
    def players(self):
        """[(player, device name, extra controller number or 0)] in player order, for the tray's Player order menu."""
        with self.lock:
            out = [(p, c.name, s) for c in self.clients.values() for s, p in c.subs.items() if p]
        return sorted(out)

    def swap_players(self, a, b):
        """Swap two players' numbers (who is player 1, 2, 3, 4). Both controllers let go of everything first,
        the virtual controllers stay plugged in (games don't lose anyone), and the devices are told their new
        numbers. A free number works too: then it's a move."""
        if a == b or not (1 <= a <= MAX_PLAYERS and 1 <= b <= MAX_PLAYERS):
            return False
        with self.lock:
            for c in self.clients.values():
                for s, p in list(c.subs.items()):
                    if p == a:
                        c.subs[s] = b
                    elif p == b:
                        c.subs[s] = a
            for k, p in list(self.player_of.items()):           # and remembered that way for reconnects
                if p == a:
                    self.player_of[k] = b
                elif p == b:
                    self.player_of[k] = a
            told = [c for c in self.clients.values() if c.subs.get(0) in (a, b)]
        self._deliver([("player_gone",)], a)
        self._deliver([("player_gone",)], b)
        for c in told:
            self._send(bytes([ID_PLAYER, c.player]), c)
        self.log(f"Player order: players {a} and {b} swapped.")
        return True

    # --- outgoing ---
    def send_rumble(self, big, small, player=1):
        """Rumble for one player's controller (goes to the phone that owns it)."""
        big, small = max(0, min(255, int(big))), max(0, min(255, int(small)))
        with self.lock:
            owners = [(c, s) for c in self.clients.values() for s, p in c.subs.items() if p == player and p]
        for c, s in owners:
            self._send(bytes([ID_RUMBLE, big, small]) if s == 0 else bytes([ID_EXTRA_RUMBLE, s, big, small]), c)

    def send_bass(self, level):
        """Bass level 0..1, to every phone that asked for bass rumble."""
        with self.lock:
            targets = [c for c in self.clients.values() if c.wants_bass]
        for c in targets:
            self._send(bytes([ID_BASS, max(0, min(255, int(level * 255)))]), c)

    def send_switch_layout(self, layout, program=""):
        """Ask the phones to switch to a layout ("" = back to the one they had before)."""
        data = (layout + "\n" + program).encode("utf-8")[:250]
        with self.lock:
            targets = list(self.clients.values())
        for c in targets:
            self._send(bytes([ID_SWITCH_LAYOUT]) + data, c)

    def device_of(self, player):
        """The id of the phone / handheld that is [player] itself (not one of its extra controllers), or None."""
        with self.lock:
            for c in self.clients.values():
                if c.subs.get(0) == player:
                    return c.phone_id
        return None

    def send_switch_layout_to(self, player, layout, program=""):
        """Ask just [player]'s device to switch layout ("" = back to what it had)."""
        data = (layout + "\n" + program).encode("utf-8")[:250]
        with self.lock:
            targets = [c for c in self.clients.values() if c.subs.get(0) == player]
        for c in targets:
            self._send(bytes([ID_SWITCH_LAYOUT]) + data, c)
        return bool(targets)

    def _send(self, payload, client):
        try:
            with client.send_lock:
                client.sock.sendall(frame(payload))
        except OSError:
            pass

    # --- discovery ---
    def _discovery(self):
        while self.running:
            try:
                data, addr = self.udp.recvfrom(256)
            except OSError:
                if not self.running:
                    return
                continue
            if data.strip() == DISCOVER:
                try:
                    self.udp.sendto(bridge_reply(self.port, self.trust.bridge_id, self.name), addr)
                except OSError:
                    pass

    # --- connections ---
    def _accept(self):
        while self.running:
            try:
                sock, addr = self.tcp.accept()
            except OSError:
                if not self.running:
                    return
                continue
            threading.Thread(target=self._handle, args=(sock, addr), daemon=True).start()

    def _readline(self, sock, timeout):
        sock.settimeout(timeout)
        line = b""
        while not line.endswith(b"\n") and len(line) < 256:
            ch = sock.recv(1)
            if not ch:
                raise OSError("closed")
            line += ch
        return line.decode("utf-8", "replace")

    def _handle(self, sock, addr):
        client = None
        try:
            sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)    # no batching: lowest latency
            line = self._readline(sock, 10)
            if line.startswith("SCREEN "):
                self._screen(sock, line)
                return
            if line.startswith("UPDATE "):                  # a device of ours asking for a newer build of itself
                import sillypad_updates as updates
                updates.serve(sock, line, self.hub, self.trust.trusted,
                              lambda dev, what: self._ask(dev, what, addr), log=self.log)
                return
            hello = parse_hello(line)
            if hello is None:
                sock.sendall(b"DENIED bad hello\n")
                return
            phone_id, phone_name, version = hello
            if not self.trust.trusted(phone_id):
                sock.sendall(b"WAIT\n")
                if not self._ask(phone_id, phone_name, addr):
                    sock.sendall(b"DENIED not allowed\n")
                    return
            sock.sendall(f"OK {self.name}\tv={VERSION}\n".encode())
            with self.lock:
                old = self.clients.get(phone_id)
                # Two phones with the same id (one was set up by copying the other) would keep knocking each
                # other off: a second, live phone from another address is its own phone, not a reconnect.
                if old is not None and old.addr[0] != addr[0] and time.monotonic() - old.last_rx < 3.0:
                    self.log(f"Two phones share an id (\"{old.name}\" and \"{phone_name}\"): keeping both connected.")
                    phone_id = f"{phone_id}@{addr[0]}"
                    old = self.clients.get(phone_id)
                client = _Client(sock, phone_id, phone_name, version, addr)
                self.clients[phone_id] = client
            if old is not None:                      # the same phone reconnected (e.g. new IP): newest wins
                try:
                    old.sock.close()
                except OSError:
                    pass
            player = self._assign(client, 0)
            self._send(bytes([ID_PLAYER, player]), client)
            note = f"player {player}" if player else "no controller slot left (5 players already)"
            if version and version_tuple(version) < version_tuple(VERSION):
                note += f", app {version} is older than this bridge ({VERSION})"
            self.log(f"Phone \"{phone_name}\" connected over Wi-Fi ({addr[0]}): {note}.")
            self._serve(client)
        except OSError:
            pass
        finally:
            if client is not None:
                self._cleanup(client)
            try:
                sock.close()
            except OSError:
                pass

    def _ask(self, phone_id, phone_name, addr):
        """Ask once whether a new phone may connect. If the phone retries while the question is still
        on screen (it gives up waiting after a minute), the retry waits for the same answer: one pop-up, not a pile."""
        with self.lock:
            p = self.pending.get(phone_id)
            asking = p is None
            if asking:
                p = self.pending[phone_id] = {"done": threading.Event(), "ok": False}
        if not asking:
            p["done"].wait()
            return p["ok"]
        try:
            self.log(f"New phone \"{phone_name}\" ({addr[0]}) wants to connect.")
            p["ok"] = bool(self.approve(phone_id, phone_name))
            if p["ok"]:
                self.trust.trust(phone_id, phone_name)
            else:
                self.log(f"Refused \"{phone_name}\".")
            return p["ok"]
        finally:
            p["done"].set()
            with self.lock:
                self.pending.pop(phone_id, None)

    def _screen(self, sock, line):
        """A phone's second-screen connection: 'SCREEN 1 <phone id>'. Only for phones already allowed."""
        parts = line.strip().split(" ")
        if len(parts) < 3 or parts[1] != PROTO or not self.trust.trusted(parts[2][:64]):
            sock.sendall(b"DENIED not allowed\n")
            return
        if self.on_screen is None:
            sock.sendall(b"NONE This computer's SillyPad Bridge can't share its screen (yet)\n")
            return
        sock.sendall(b"OK\n")
        self.on_screen(sock, parts[2][:64])

    def _cleanup(self, client):
        rel = client.decoder.release_all()           # never leave a key or button held down
        if rel:
            self._deliver(rel, client.player)
        for p in set(client.subs.values()):
            if p:
                self._deliver([("player_gone",)], p)  # its controller(s) go neutral, stay plugged in
        with self.lock:
            current = self.clients.get(client.phone_id) is client
            if current:
                del self.clients[client.phone_id]
            anyone_wants = any(c.wants_bass for c in self.clients.values())
        self._deliver([("bass_wanted", anyone_wants)], 0)
        if current:
            why = client.drop_reason or "connection lost"
            self.log(f"Phone \"{client.name}\" disconnected (Wi-Fi): {why}. Waiting for it to come back...")

    def _serve(self, client):
        sock = client.sock
        reader = FrameReader()
        sock.settimeout(1.0)
        last_rx = last_ping = time.monotonic()
        while self.running and self.clients.get(client.phone_id) is client:
            now = time.monotonic()
            if now - last_ping >= 1.0:
                self._send(bytes([ID_PING]), client)
                last_ping = now
            try:
                data = sock.recv(65536)                     # everything that's waiting, in one go
            except socket.timeout:
                if time.monotonic() - last_rx > IDLE_TIMEOUT:
                    client.drop_reason = f"no signal from the phone for {IDLE_TIMEOUT:.0f} s (Wi-Fi dropped, or the app closed)"
                    return
                continue
            if not data:
                client.drop_reason = "the phone closed the connection"
                return
            last_rx = client.last_rx = time.monotonic()
            events = []
            for payload in reader.feed(data):
                events.extend(client.decoder.decode(payload))
            if events:
                self._route(client, coalesce(events))       # merged: a backlog can't build up

    def _route(self, client, events):
        main = []
        for ev in events:
            if ev[0] == "pad_extra":                 # an extra controller on that phone = its own player
                p = self._assign(client, ev[1])
                if p:
                    self._deliver([("pad", ev[2])], p)
            elif ev[0] == "want_player":            # "make me player N": swap with whoever is (or take it if free)
                current = client.subs.get(ev[1])
                if current and current != ev[2]:
                    self.log(f"\"{client.name}\" asked to be player {ev[2]} (was {current})")
                    self.swap_players(current, ev[2])
            elif ev[0] == "bass_wanted":
                client.wants_bass = ev[1]
                with self.lock:
                    anyone = any(c.wants_bass for c in self.clients.values())
                self._deliver([("bass_wanted", anyone)], 0)
            else:
                main.append(ev)
        if main:
            self._deliver(main, client.player)

    def _deliver(self, events, player):
        """Hand input to the bridge. A problem applying it (e.g. the controller driver missing)
        must never cost the connection: log it once and keep going."""
        for ev in events:                       # one at a time: one that fails can't take the rest with it
            try:
                self.on_events([ev], player)
            except Exception as e:  # noqa: BLE001
                key = type(e).__name__ + str(e)[:80]
                if key not in self.reported_errors:
                    self.reported_errors.add(key)
                    self.log(f"Couldn't apply some input ({e!r}); the connection stays up.")
