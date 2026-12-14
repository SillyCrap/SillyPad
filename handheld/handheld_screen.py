"""
SillyPad Handheld's second screen: a PC window (or part of it, like a DS emulator's bottom screen) shown on
the handheld's own display, and the handheld's touchscreen as clicks and drags in that spot. The same
"SCREEN" connection the phone app uses (see bridge/sillypad_screen.py): a second link to the bridge's port, so
big pictures never delay the controller. Only for handhelds the PC has already allowed.

No pygame here: plain Python, tested against the real bridge.
"""
import socket
import struct
import threading
import time

S_PING, S_FRAME, S_STATUS, S_LIST = 0, 1, 2, 3
P_PING, P_TOUCH, P_ACK, P_LIST, P_SELECT = 0, 1, 2, 3, 4
TOUCH_DOWN, TOUCH_MOVE, TOUCH_UP = 0, 1, 2
CROPS = ("all", "top", "bottom", "left", "right")


class ScreenClient:
    """on_frame(jpeg bytes) - call ack() once it's on screen; on_status(text); on_list([(id, title)])."""

    def __init__(self, host, port, dev_id, on_frame=lambda b: None, on_status=lambda t: None, on_list=lambda l: None):
        self.host, self.port, self.dev_id = host, port, dev_id
        self.on_frame, self.on_status, self.on_list = on_frame, on_status, on_list
        self.sock = None
        self.running = True
        self.lock = threading.Lock()
        self.connected = False

    def start(self):
        threading.Thread(target=self._run, daemon=True).start()
        return self

    def stop(self):
        self.running = False
        s, self.sock = self.sock, None
        if s:
            try:
                s.close()
            except OSError:
                pass

    # --- asking the PC ---
    def _send(self, kind, body=b""):
        with self.lock:
            s = self.sock
            if s is None:
                return
            try:
                s.sendall(struct.pack(">HB", len(body) + 1, kind) + bytes(body))
            except OSError:
                pass

    def ask_list(self):
        self._send(P_LIST)

    def show(self, wid, title, crop="all", quality="balanced"):
        self._send(P_SELECT, f"{wid}\t{crop}\t{quality}\t{title}".encode("utf-8")[:400])

    def ack(self):
        self._send(P_ACK)

    def touch(self, action, nx, ny):
        """A touch on the picture: action TOUCH_DOWN/MOVE/UP, (nx, ny) 0..1 across it."""
        x = max(0, min(65535, int(nx * 65535))); y = max(0, min(65535, int(ny * 65535)))
        self._send(P_TOUCH, struct.pack(">BHH", action, x, y))

    # --- the connection ---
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
                s = socket.create_connection((self.host, self.port), timeout=5)
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                s.sendall(f"SCREEN 1 {self.dev_id}\n".encode())
                line = self._readline(s)
                if not line.startswith("OK"):
                    self.on_status(line.split(" ", 1)[1] if " " in line else "The PC can't share its screen")
                    s.close(); time.sleep(5); continue
                self.sock = s; self.connected = True
                self.ask_list()
                self._serve(s)
            except OSError:
                pass
            self.connected = False
            self.sock = None
            if self.running:
                self.on_status("Reconnecting to the PC's screen…")
                time.sleep(2)

    def _serve(self, s):
        s.settimeout(0.5)
        buf = bytearray()
        last_ping = last_rx = time.monotonic()
        while self.running and self.sock is s:
            now = time.monotonic()
            if now - last_ping >= 1.0:
                self._send(P_PING); last_ping = now
            try:
                data = s.recv(65536)
            except socket.timeout:
                if time.monotonic() - last_rx > 8:
                    return
                continue
            if not data:
                return
            last_rx = time.monotonic()
            buf += data
            while len(buf) >= 5:
                n = struct.unpack_from(">I", buf)[0]
                if len(buf) < 4 + n:
                    break
                kind, body = buf[4], bytes(buf[5:4 + n])
                del buf[:4 + n]
                if kind == S_FRAME:
                    self.on_frame(body)
                elif kind == S_STATUS:
                    self.on_status(body.decode("utf-8", "replace"))
                elif kind == S_LIST:
                    rows = [l.split("\t", 1) for l in body.decode("utf-8", "replace").splitlines() if "\t" in l]
                    self.on_list([(a, b) for a, b in rows])
