"""
SillyPad Handheld: a Steam Deck or ROG Ally X as a controller (and, later, second screen) for a PC
running SillyPad Bridge. It speaks exactly what the SillyPad phone app speaks (see bridge/sillypad_net.py):
UDP discovery on port 47800, then a TCP connection, "HELLO 1 <id> v=<version> <name>", and length-prefixed
frames: the handheld sends its controller as gamepad reports (id 3) and pings (id 0); the PC sends rumble
(id 4), the player number (id 10) and pings.

No pygame here: this part is plain Python, so it can be tested anywhere.
"""
import os
import socket
import struct
import sys
import threading
import time
import uuid

VERSION = "2.4.3"
PORT = 47800
DISCOVER = b"SILLYPAD_DISCOVER 1"
ID_PING, ID_MOUSE, ID_GAMEPAD, ID_RUMBLE, ID_PLAYER = 0, 2, 3, 4, 10
ID_SWITCH_LAYOUT = 5
# Button bits in the gamepad report, in SillyPad's order (the bridge maps them to Xbox buttons).
BUTTONS = ["a", "b", "x", "y", "lb", "rb", "back", "start", "l3", "r3", "guide"]


def config_dir():
    base = os.environ.get("APPDATA") if sys.platform == "win32" else os.path.join(os.path.expanduser("~"), ".config")
    d = os.path.join(base or os.path.expanduser("~"), "sillypad-handheld")
    os.makedirs(d, exist_ok=True)
    return d


def device_id():
    """This handheld's id, made once and kept: the PC remembers it (approved once, same player number)."""
    p = os.path.join(config_dir(), "id")
    try:
        with open(p) as f:
            v = f.read().strip()
        if v:
            return v
    except OSError:
        pass
    v = "hh" + uuid.uuid4().hex[:14]
    with open(p, "w") as f:
        f.write(v)
    return v


def device_name():
    n = socket.gethostname() or "Handheld"
    return {"steamdeck": "Steam Deck"}.get(n.lower(), n)[:40]


def pad_report(s):
    """Controller state -> SillyPad's 13-byte gamepad report.
    s: buttons (set of names from BUTTONS), dpad (set of "up"/"down"/"left"/"right"),
       lx, ly, rx, ry (-1..1, down is +y), lt, rt (0..1)."""
    bits = 0
    for i, name in enumerate(BUTTONS):
        if name in s.get("buttons", ()):
            bits |= 1 << i
    d = s.get("dpad", ())
    u, dn, l, r = "up" in d and "down" not in d, "down" in d and "up" not in d, "left" in d and "right" not in d, "right" in d and "left" not in d
    hat = 1 if u and r else 3 if dn and r else 5 if dn and l else 7 if u and l else 0 if u else 2 if r else 4 if dn else 6 if l else 8
    ax = lambda v: max(-32767, min(32767, int(round(max(-1.0, min(1.0, v)) * 32767))))
    tr = lambda v: max(0, min(255, int(round(max(0.0, min(1.0, v)) * 255))))
    return struct.pack("<BBBhhhhBB", bits & 0xFF, (bits >> 8) & 0xFF, hat,
                       ax(s.get("lx", 0)), ax(s.get("ly", 0)), ax(s.get("rx", 0)), ax(s.get("ry", 0)),
                       tr(s.get("lt", 0)), tr(s.get("rt", 0)))


def discover(timeout=1.5, port=PORT):
    """Bridges answering on the local network: [(host, tcp port, bridge id, name)]."""
    found = {}
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
        s.settimeout(0.2)
        for target in ("255.255.255.255", "127.0.0.1"):
            try:
                s.sendto(DISCOVER, (target, port))
            except OSError:
                pass
        end = time.time() + timeout
        while time.time() < end:
            try:
                data, addr = s.recvfrom(256)
            except socket.timeout:
                continue
            except OSError:
                break
            parts = data.decode("utf-8", "replace").split(" ", 4)
            if len(parts) == 5 and parts[0] == "SILLYPAD_BRIDGE" and parts[1] == "1":
                found[parts[3]] = (addr[0], int(parts[2]), parts[3], parts[4].strip())
    finally:
        s.close()
    return list(found.values())


class Link:
    """One connection to a PC's bridge. Callbacks run on the link's thread:
    on_status(text, connected), on_player(n), on_rumble(big 0..1, small 0..1)."""

    def __init__(self, host, port, on_status=lambda t, c: None, on_player=lambda n: None, on_rumble=lambda b, s: None,
                 dev_id=None, name=None, on_switch=lambda layout, program: None):
        self.host, self.port = host, port
        self.on_status, self.on_player, self.on_rumble = on_status, on_player, on_rumble
        self.on_switch = on_switch                      # the PC asks for a layout: "Second screen" (a game cast) or "" (back)
        self.dev_id, self.name = dev_id or device_id(), name or device_name()
        self.sock = None
        self.connected = False
        self.running = True
        self.bridge_name = ""
        self.lock = threading.Lock()
        self.last_report = None

    def start(self):
        threading.Thread(target=self._run, daemon=True).start()
        return self

    def stop(self):
        self.running = False
        self._close()

    def send_pad(self, report, force=False):
        """Send the controller (only when it changed, unless forced)."""
        if report == self.last_report and not force:
            return
        self.last_report = report
        self._send(bytes([ID_GAMEPAD]) + report)

    def send_mouse(self, buttons, dx=0, dy=0, wheel=0, pan=0, force=False):
        """The PC's mouse (from the Deck's trackpad): buttons bit 0 left, 1 right, 2 middle; moves split into
        steps the protocol can carry (-127..127 each)."""
        changed = buttons != getattr(self, "mouse_buttons", 0)
        self.mouse_buttons = buttons
        steps = max(1, -(-max(abs(dx), abs(dy), abs(wheel), abs(pan)) // 127))
        if not (dx or dy or wheel or pan or changed or force):
            return
        sent = [0, 0, 0, 0]
        for i in range(1, steps + 1):
            part = [int(round(v * i / steps)) - p for v, p in zip((dx, dy, wheel, pan), sent)]
            sent = [p + q for p, q in zip(sent, part)]
            self._send(bytes([ID_MOUSE, buttons & 0x1F]) + struct.pack("bbbb", *part))

    def _send(self, payload):
        with self.lock:
            s = self.sock
            if s is None or not self.connected:
                return
            try:
                s.sendall(bytes([len(payload)]) + payload)
            except OSError:
                pass

    def _close(self):
        s, self.sock = self.sock, None
        if s:
            try:
                s.close()
            except OSError:
                pass
        if self.connected:
            self.connected = False
            self.on_status("Disconnected", False)

    def _readline(self, s):
        line = b""
        while not line.endswith(b"\n"):
            ch = s.recv(1)
            if not ch:
                raise OSError("closed")
            line += ch
        return line.decode("utf-8", "replace").strip()

    def _run(self):
        while self.running:
            try:
                self.on_status(f"Connecting to {self.host}…", False)
                s = socket.create_connection((self.host, self.port), timeout=5)
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                s.sendall(f"HELLO 1 {self.dev_id} v={VERSION} {self.name}\n".encode())
                s.settimeout(120)
                line = self._readline(s)
                while line == "WAIT":
                    self.on_status("Allow this handheld on the PC…", False)
                    line = self._readline(s)
                if not line.startswith("OK"):
                    self.on_status("The PC said no" if line.startswith("DENIED") else "Couldn't connect", False)
                    s.close(); time.sleep(5); continue
                self.bridge_name = line[3:].split("\t")[0]
                self.sock = s; self.connected = True
                self.on_status(f"Connected to {self.bridge_name}", True)
                if self.last_report is not None:
                    self.send_pad(self.last_report, force=True)
                self._serve(s)
            except OSError:
                pass
            self._close()
            if self.running:
                time.sleep(2)                              # and try again

    def _serve(self, s):
        s.settimeout(0.5)
        buf = b""
        last_rx = last_ping = time.monotonic()
        while self.running and self.sock is s:
            now = time.monotonic()
            if now - last_ping >= 1.0:
                self._send(bytes([ID_PING])); last_ping = now
            try:
                data = s.recv(4096)
            except socket.timeout:
                if time.monotonic() - last_rx > 6:
                    return                                 # the PC went quiet: reconnect
                continue
            if not data:
                return
            last_rx = time.monotonic()
            buf += data
            while buf and len(buf) >= 1 + buf[0]:
                n = buf[0]; payload = buf[1:1 + n]; buf = buf[1 + n:]
                if not payload:
                    continue
                if payload[0] == ID_RUMBLE and len(payload) >= 3:
                    self.on_rumble(payload[1] / 255, payload[2] / 255)
                elif payload[0] == ID_PLAYER and len(payload) >= 2:
                    self.on_player(payload[1])
                elif payload[0] == ID_SWITCH_LAYOUT:
                    text = payload[1:].decode("utf-8", "replace")
                    layout, _, program = text.partition("\n")
                    self.on_switch(layout, program)
