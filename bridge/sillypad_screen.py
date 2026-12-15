"""SillyPad second screen: show one window (or part of it) on the phone, and turn the phone's
touches into mouse clicks / drags in that spot. Made for things like a DS emulator's bottom screen.

The phone opens a second connection to the bridge's port and says "SCREEN 1 <phone id>". After "OK":

  PC -> phone   [4-byte big-endian length][kind][body]
      kind 0 ping, 1 JPEG frame, 2 status text (UTF-8), 3 window list ("id\\ttitle" lines)
  phone -> PC   [2-byte big-endian length][kind][body]
      kind 0 ping, 1 touch (action u8: 0 down 1 move 2 up, x u16, y u16; 0..65535 across the picture),
      2 ack (a frame was shown), 3 send the window list, 4 show this ("id\\tcrop\\tquality\\ttitle")

A separate connection keeps big pictures from ever delaying the controller and keyboard input.
The PC sends a new frame only while fewer than MAX_IN_FLIGHT are unacknowledged, so the picture
never lags behind on a slow network: it drops frames instead.
"""

import io
import socket
import struct
import sys
import threading
import time
import zlib

S_PING, S_FRAME, S_STATUS, S_LIST = 0, 1, 2, 3
P_PING, P_TOUCH, P_ACK, P_LIST, P_SELECT = 0, 1, 2, 3, 4
TOUCH_DOWN, TOUCH_MOVE, TOUCH_UP = 0, 1, 2

# Part of the window to show: (left, top, right, bottom) as fractions.
CROPS = {
    "all": (0.0, 0.0, 1.0, 1.0),
    "top": (0.0, 0.0, 1.0, 0.5),
    "bottom": (0.0, 0.5, 1.0, 1.0),
    "left": (0.0, 0.0, 0.5, 1.0),
    "right": (0.5, 0.0, 1.0, 1.0),
}
# quality name -> (JPEG quality, longest side in pixels, max frames per second)
QUALITY = {"sharp": (85, 1600, 30), "balanced": (70, 1280, 40), "fast": (55, 960, 50)}
MAX_IN_FLIGHT = 2
ACK_TIMEOUT = 2.0          # a lost ack mustn't freeze the picture forever


def pc_frame(kind, body=b""):
    return struct.pack(">IB", len(body) + 1, kind) + bytes(body)


def phone_frame(kind, body=b""):
    return struct.pack(">HB", len(body) + 1, kind) + bytes(body)


class PhoneReader:
    """Reassembles the phone's [2-byte length][kind][body] messages."""

    def __init__(self):
        self.buf = bytearray()

    def feed(self, data):
        self.buf += data
        out = []
        while len(self.buf) >= 2:
            n = struct.unpack(">H", self.buf[:2])[0]
            if len(self.buf) < 2 + n:
                break
            msg = bytes(self.buf[2:2 + n])
            del self.buf[:2 + n]
            if msg:
                out.append((msg[0], msg[1:]))
        return out


def crop_rect(rect, crop):
    """Window rect (left, top, right, bottom) -> the part to show."""
    l, t, r, b = rect
    fl, ft, fr, fb = CROPS.get(crop, CROPS["all"])
    w, h = r - l, b - t
    return (l + round(w * fl), t + round(h * ft), l + round(w * fr), t + round(h * fb))


def touch_point(rect, nx, ny):
    """Phone's 0..65535 picture coordinates -> a screen pixel inside [rect]."""
    l, t, r, b = rect
    x = l + round(nx / 65535 * max(0, r - l - 1))
    y = t + round(ny / 65535 * max(0, b - t - 1))
    return x, y


def fit(size, longest):
    """Shrink (w, h) so the longest side is at most [longest]; never enlarge."""
    w, h = size
    s = min(1.0, longest / max(w, h, 1))
    return max(1, round(w * s)), max(1, round(h * s))


class Selection:
    def __init__(self, wid, crop, quality, title):
        self.wid, self.title = wid, title
        self.crop = crop if crop in CROPS else "all"
        self.quality = quality if quality in QUALITY else "balanced"

    def describe(self):
        part = {"all": "", "top": " (top half)", "bottom": " (bottom half)", "left": " (left half)",
                "right": " (right half)"}[self.crop]
        return f"{self.title}{part}"


class ScreenSession:
    """One phone's second screen. [source] does the platform work:
         windows() -> [(id, title)]      rect(id) -> (l, t, r, b) or None (closed / minimized)
         grab(rect) -> PIL RGB image     touch(action, x, y)
    [memory] remembers each phone's last choice, so it comes back by itself next time."""

    def __init__(self, sock, source, phone_id, memory=None, log=print):
        self.sock, self.source, self.phone_id, self.log = sock, source, phone_id, log
        self.memory = memory if memory is not None else {}
        self.sel = None
        self.in_flight = 0
        self.last_ack = time.monotonic()
        self.cond = threading.Condition()
        self.send_lock = threading.Lock()
        self.alive = True
        self.rect = None            # what's being shown right now, on screen
        self.frames_sent = 0
        remembered = self.memory.get(phone_id)
        if remembered:
            self.sel = Selection(*remembered)

    # --- sending ---
    def _send(self, kind, body=b""):
        try:
            with self.send_lock:
                self.sock.sendall(pc_frame(kind, body))
            return True
        except OSError:
            self.alive = False
            return False

    def status(self, text):
        self._send(S_STATUS, text.encode("utf-8")[:500])

    def send_list(self):
        try:
            items = self.source.windows()
        except Exception as e:  # noqa: BLE001
            self.log(f"Second screen: couldn't list windows ({e!r})")
            items = []
        body = "\n".join(f"{wid}\t{title.replace(chr(9), ' ').replace(chr(10), ' ')}" for wid, title in items)
        self._send(S_LIST, body.encode("utf-8"))

    # --- receiving ---
    def _reader(self):
        reader = PhoneReader()
        self.sock.settimeout(1.0)
        last_rx = time.monotonic()
        while self.alive:
            try:
                data = self.sock.recv(4096)
            except socket.timeout:
                if time.monotonic() - last_rx > 10:
                    break
                continue
            except OSError:
                break
            if not data:
                break
            last_rx = time.monotonic()
            for kind, body in reader.feed(data):
                self.handle(kind, body)
        self.alive = False
        with self.cond:
            self.cond.notify_all()

    def handle(self, kind, body):
        if kind == P_ACK:
            with self.cond:
                self.in_flight = max(0, self.in_flight - 1)
                self.last_ack = time.monotonic()
                self.cond.notify_all()
        elif kind == P_TOUCH and len(body) >= 5:
            action, nx, ny = struct.unpack(">BHH", body[:5])
            rect = self.rect
            if rect is not None and action in (TOUCH_DOWN, TOUCH_MOVE, TOUCH_UP):
                x, y = touch_point(rect, nx, ny)
                try:
                    self.source.touch(action, x, y)
                except Exception as e:  # noqa: BLE001
                    self.log(f"Second screen: touch failed ({e!r})")
        elif kind == P_LIST:
            self.send_list()
        elif kind == P_SELECT:
            parts = body.decode("utf-8", "replace").split("\t", 3)
            if len(parts) == 4:
                self.sel = Selection(*parts)
                self.memory[self.phone_id] = (self.sel.wid, self.sel.crop, self.sel.quality, self.sel.title)
                self.rect = None
                self.log(f"Second screen: showing {self.sel.describe()} on the phone.")
                with self.cond:
                    self.in_flight = 0
                    self.cond.notify_all()

    # --- the picture ---
    def _find_again(self, sel):
        """The window was closed and maybe reopened (new id): find it by its title."""
        try:
            for wid, title in self.source.windows():
                if title == sel.title or (sel.title and title.split(" ")[0] == sel.title.split(" ")[0]):
                    return wid
        except Exception:  # noqa: BLE001
            pass
        return None

    def run(self):
        """Serve until the phone goes away. Blocks."""
        threading.Thread(target=self._reader, daemon=True).start()
        told = None
        last_sig, last_sent, last_ping, last_search = None, 0.0, 0.0, 0.0
        while self.alive:
            now = time.monotonic()
            sel = self.sel
            if sel is None:
                if told != "pick":
                    self.status("Pick a window to show here: tap the Source button.")
                    told = "pick"
                if now - last_ping > 1:
                    self._send(S_PING); last_ping = now
                time.sleep(0.2)
                continue
            # flow control
            with self.cond:
                if self.in_flight >= MAX_IN_FLIGHT:
                    if time.monotonic() - self.last_ack > ACK_TIMEOUT:
                        self.in_flight = 0
                    else:
                        self.cond.wait(0.25)
                        continue
            cast = self.source.jpeg(sel.wid) if hasattr(self.source, "jpeg") else None
            if cast is not None:                     # a game's cast view: already a JPEG, sent on as it is
                if told != "showing":
                    self.status("Showing " + sel.describe()); told = "showing"
                self.rect = None                     # (touches don't click the PC's desktop)
                if cast[1] != last_sent:
                    with self.cond:
                        self.in_flight += 1
                    if not self._send(S_FRAME, cast[0]):
                        break
                    self.frames_sent += 1
                    last_sent = cast[1]
                time.sleep(1 / 60)
                continue
            try:
                rect = self.source.rect(sel.wid)
            except Exception:  # noqa: BLE001
                rect = None
            if rect is None or rect[2] - rect[0] < 8 or rect[3] - rect[1] < 8:
                if now - last_search > 1:
                    last_search = now
                    wid = self._find_again(sel)
                    if wid and wid != sel.wid:
                        sel.wid = wid
                        continue
                if told != "gone":
                    self.status(f"Waiting for \"{sel.title}\": it's closed or minimized.")
                    told = "gone"
                if now - last_ping > 1:
                    self._send(S_PING); last_ping = now
                self.rect = None
                time.sleep(0.25)
                continue
            area = crop_rect(rect, sel.crop)
            q, longest, fps = QUALITY[sel.quality]
            try:
                img = self.source.grab(area)
            except Exception as e:  # noqa: BLE001
                if told != "grab":
                    self.status(f"Couldn't capture \"{sel.title}\" ({e.__class__.__name__}).")
                    self.log(f"Second screen: capture failed ({e!r})")
                    told = "grab"
                time.sleep(0.5)
                continue
            self.rect = area
            if told != "showing":
                self.status("Showing " + sel.describe())
                told = "showing"
            size = fit(img.size, longest)
            if size != img.size:
                img = img.resize(size, 2)            # 2 = bilinear: fast and fine for UI and pixel art at this size
            sig = zlib.crc32(img.resize((48, 36), 0).tobytes())
            if sig == last_sig and now - last_sent < 1.0:      # nothing changed: save the Wi-Fi
                time.sleep(1 / fps)
                continue
            buf = io.BytesIO()
            img.save(buf, "JPEG", quality=q)
            with self.cond:
                self.in_flight += 1
            if not self._send(S_FRAME, buf.getvalue()):
                break
            self.frames_sent += 1
            last_sig, last_sent = sig, now
            spare = 1 / fps - (time.monotonic() - now)
            if spare > 0:
                time.sleep(spare)
        try:
            self.sock.close()
        except OSError:
            pass


# ----------------------------------------------------------------------------- Windows

def make_dpi_aware():
    """Real pixels everywhere (window rects, capture and clicks all agree on high-DPI screens)."""
    if sys.platform != "win32":
        return
    import ctypes
    try:
        ctypes.windll.user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))   # per-monitor v2
    except (AttributeError, OSError):
        try:
            ctypes.windll.shcore.SetProcessDpiAwareness(2)
        except (AttributeError, OSError):
            pass


class WinSource:
    """Windows: lists top-level windows and monitors, captures with mss, clicks with SendInput."""

    def __init__(self):
        import ctypes
        from ctypes import wintypes
        self.ctypes, self.wintypes = ctypes, wintypes
        self.user32 = ctypes.windll.user32
        try:
            self.dwm = ctypes.windll.dwmapi
        except OSError:
            self.dwm = None
        self.local = threading.local()
        ULONG_PTR = ctypes.c_size_t

        class MOUSEINPUT(ctypes.Structure):
            _fields_ = [("dx", wintypes.LONG), ("dy", wintypes.LONG), ("mouseData", wintypes.DWORD),
                        ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD), ("dwExtraInfo", ULONG_PTR)]

        class KEYBDINPUT(ctypes.Structure):
            _fields_ = [("wVk", wintypes.WORD), ("wScan", wintypes.WORD), ("dwFlags", wintypes.DWORD),
                        ("time", wintypes.DWORD), ("dwExtraInfo", ULONG_PTR)]

        class _U(ctypes.Union):
            _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT)]

        class INPUT(ctypes.Structure):
            _fields_ = [("type", wintypes.DWORD), ("u", _U)]

        self.INPUT = INPUT
        self.saved_cursor = None

    def _mss(self):
        s = getattr(self.local, "sct", None)
        if s is None:
            import mss
            s = self.local.sct = mss.mss()
        return s

    def windows(self):
        ct, wt, u = self.ctypes, self.wintypes, self.user32
        out = []
        own_pid = __import__("os").getpid()

        def cloaked(hwnd):
            if not self.dwm:
                return False
            v = ct.c_int(0)
            self.dwm.DwmGetWindowAttribute(hwnd, 14, ct.byref(v), ct.sizeof(v))     # DWMWA_CLOAKED
            return v.value != 0

        @ct.WINFUNCTYPE(wt.BOOL, wt.HWND, wt.LPARAM)
        def each(hwnd, _):
            if not u.IsWindowVisible(hwnd) or u.IsIconic(hwnd):
                return True
            if u.GetWindowLongW(hwnd, -20) & 0x80:                 # WS_EX_TOOLWINDOW
                return True
            n = u.GetWindowTextLengthW(hwnd)
            if n == 0 or cloaked(hwnd):
                return True
            pid = wt.DWORD(0); u.GetWindowThreadProcessId(hwnd, ct.byref(pid))
            if pid.value == own_pid:
                return True
            buf = ct.create_unicode_buffer(n + 1); u.GetWindowTextW(hwnd, buf, n + 1)
            r = self.rect(str(hwnd))
            if r and r[2] - r[0] >= 120 and r[3] - r[1] >= 90 and buf.value not in ("Program Manager",):
                out.append((str(hwnd), buf.value))
            return True

        u.EnumWindows(each, 0)
        for i, m in enumerate(self._mss().monitors[1:], 1):
            out.append((f"mon:{i}", f"Whole screen {i} ({m['width']}x{m['height']})"))
        return out

    def rect(self, wid):
        if wid.startswith("mon:"):
            mons = self._mss().monitors
            i = int(wid[4:])
            if 1 <= i < len(mons):
                m = mons[i]
                return (m["left"], m["top"], m["left"] + m["width"], m["top"] + m["height"])
            return None
        ct, wt, u = self.ctypes, self.wintypes, self.user32
        hwnd = wt.HWND(int(wid))
        if not u.IsWindow(hwnd) or u.IsIconic(hwnd):
            return None
        rc = wt.RECT()
        if not u.GetClientRect(hwnd, ct.byref(rc)):
            return None
        pt = wt.POINT(0, 0)
        u.ClientToScreen(hwnd, ct.byref(pt))
        return (pt.x, pt.y, pt.x + rc.right, pt.y + rc.bottom)

    def grab(self, rect):
        from PIL import Image
        l, t, r, b = rect
        shot = self._mss().grab({"left": l, "top": t, "width": r - l, "height": b - t})
        return Image.frombytes("RGB", shot.size, shot.bgra, "raw", "BGRX")

    def touch(self, action, x, y):
        u = self.user32
        if action == TOUCH_DOWN:                                    # put the mouse back afterwards
            p = self.wintypes.POINT(); u.GetCursorPos(self.ctypes.byref(p)); self.saved_cursor = (p.x, p.y)
        vx, vy, vw, vh = (u.GetSystemMetrics(i) for i in (76, 77, 78, 79))
        nx = round((x - vx) * 65535 / max(1, vw - 1)); ny = round((y - vy) * 65535 / max(1, vh - 1))
        flags = 0x0001 | 0x8000 | 0x4000                            # move, absolute, whole virtual desktop
        flags |= {TOUCH_DOWN: 0x0002, TOUCH_UP: 0x0004}.get(action, 0)
        i = self.INPUT(type=0)
        i.u.mi.dx, i.u.mi.dy, i.u.mi.dwFlags = nx, ny, flags
        arr = (self.INPUT * 1)(i)
        u.SendInput(1, arr, self.ctypes.sizeof(self.INPUT))
        if action == TOUCH_UP and self.saved_cursor:
            sx, sy = self.saved_cursor
            self.saved_cursor = None
            time.sleep(0.03)
            u.SetCursorPos(sx, sy)


def screen_handler(source_factory, log=print):
    """A NetServer on_screen callback: runs a ScreenSession per phone, remembering choices."""
    memory = {}
    state = {"source": None}

    sessions = set()

    def handle(sock, phone_id):
        if state["source"] is None:
            state["source"] = source_factory()
        s = ScreenSession(sock, state["source"], phone_id, memory, log)
        sessions.add(s)
        try:
            s.run()
        finally:
            sessions.discard(s)

    def active():
        """[(phone id, window title)] being shown on phones right now (for the panel's "sharing" notice)."""
        return [(s.phone_id, s.sel.title) for s in list(sessions) if s.alive and s.sel is not None]

    def stop_all():
        """Stop every second screen now (the panel's Stop button). The phone can pick a window again."""
        for s in list(sessions):
            s.alive = False
            try:
                s.sock.shutdown(2)
            except OSError:
                pass
    def preselect(phone_id, wid, title, quality="fast"):
        """Have [phone_id]'s second screen show [wid] (next time it opens, or right now if it's open)."""
        memory[phone_id] = (wid, "all", quality, title)
        for s in list(sessions):
            if s.phone_id == phone_id and s.alive:
                s.sel = Selection(wid, "all", quality, title)
                with s.cond:
                    s.in_flight = 0
                    s.cond.notify_all()

    def forget(phone_id, wid):
        if memory.get(phone_id, (None,))[0] == wid:
            memory.pop(phone_id, None)

    handle.preselect = preselect
    handle.forget = forget
    handle.active = active
    handle.stop_all = stop_all
    return handle
