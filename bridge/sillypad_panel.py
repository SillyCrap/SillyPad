"""
SillyPad Bridge's taskbar popup: click the tray icon and a small panel slides up from the corner of the
taskbar (like Windows' own flyouts, not a full window). Stiffles and Larry stand in a little meadow under
a sky that follows the clock, acting out what the bridge is doing. Below them: a new phone to allow, an
update, who's playing (and in what order), and the settings. Click away and it goes.

Everything is drawn on one tkinter Canvas, scaled for the screen's DPI. The panel runs its own Tk thread;
[Panel.toggle], [Panel.show] and [Panel.call] may be called from any thread.

The pure parts (placement, the sky, the pets' mood and what they say) don't need tkinter, so they're
tested anywhere; see test_panel.py.
"""
import math
import os
import queue
import random
import sys
import threading
import time

WIDTH = 384                       # dp; everything below is in dp and scaled by the screen's DPI
SCENE_H = 178
BG = "#121418"
SURFACE = "#1E2128"
SURFACE_HI = "#2C3039"
TEXT = "#E8EAF0"
DIM = "#9AA0AE"
ACCENT = "#5A9CFF"
AMBER = "#F0AA28"
DANGER = "#E0605A"
PLAYER_COLORS = {1: "#4CAF50", 2: "#2196F3", 3: "#F44336", 4: "#FFC107"}     # as on the phone and the Deck


# ----------------------------------------------------------------------------- pure helpers

def place_panel(screen, work, size, margin=12):
    """Where the panel goes: in the corner by the tray, just off the taskbar, whichever edge it's on.
    screen = (w, h); work = (left, top, right, bottom), the desktop minus the taskbar; size = (w, h)."""
    sw, sh = screen
    l, t, r, b = work
    w, h = size
    if t > 0 and b >= sh:                           # taskbar on top: drop down from the top right
        return r - w - margin, t + margin
    if l > 0 and r >= sw:                           # on the left: bottom left
        return l + margin, b - h - margin
    return r - w - margin, b - h - margin           # bottom (the usual), or right: bottom right


def _hex(c):
    return "#%02x%02x%02x" % tuple(max(0, min(255, int(round(v)))) for v in c)


def _mix(a, b, t):
    return tuple(a[i] + (b[i] - a[i]) * t for i in range(3))


def _rgb(h):
    return tuple(int(h[i:i + 2], 16) for i in (1, 3, 5))


# hour, sky top, sky bottom, grass (the same day as Pet World on the phone)
_SKY = [
    (0.0, "#0B1030", "#2A2F5C", "#1E3A22"), (4.3, "#0E1436", "#33305E", "#1E3A22"),
    (5.2, "#222A62", "#7A4A7A", "#2A4A2C"), (6.0, "#3B4A8C", "#F29A7A", "#3E6E34"),
    (7.5, "#6AA3E0", "#FFD9A8", "#4F8F3A"), (10.0, "#5FA8E8", "#C4E6FF", "#4F8F3A"),
    (16.5, "#5FA8E8", "#C4E6FF", "#4F8F3A"), (18.5, "#4A5FA8", "#FF9A5C", "#4A7A34"),
    (20.0, "#262C60", "#8A5C8C", "#2E4A2C"), (21.5, "#0B1030", "#2A2F5C", "#1E3A22"),
    (24.0, "#0B1030", "#2A2F5C", "#1E3A22"),
]


def sky(hour):
    """(top colour, bottom colour, grass colour, how starry 0..1, sun or moon: ('sun'|'moon', x 0..1, up 0..1))."""
    h = hour % 24
    for i in range(len(_SKY) - 1):
        a, b = _SKY[i], _SKY[i + 1]
        if a[0] <= h <= b[0]:
            t = (h - a[0]) / (b[0] - a[0])
            t = t * t * (3 - 2 * t)
            top, bot, grass = (_hex(_mix(_rgb(a[k]), _rgb(b[k]), t)) for k in (1, 2, 3))
            break
    # stars: full from 21:30 to 4:30, fading in and out either side
    if h >= 21.5 or h <= 4.3:
        stars = 1.0
    elif 20.0 < h < 21.5:
        stars = (h - 20.0) / 1.5
    elif 4.3 < h < 5.6:
        stars = 1 - (h - 4.3) / 1.3
    else:
        stars = 0.0
    if 5.6 <= h <= 19.4:
        p = (h - 5.6) / 13.8; body = "sun"
    else:
        p = ((h - 18.6) % 24) / 11.8; body = "moon"
    p = max(0.0, min(1.0, p))
    return top, bot, grass, stars, (body, 0.1 + 0.8 * p, math.sin(math.pi * p))


def mood(state, players, approving):
    """What the pets are up to: 'asleep' (nobody's here), 'excited' (someone wants to play), 'happy' (playing)."""
    if approving:
        return "excited"
    if state == "connected" or players:
        return "happy"
    return "asleep"


def speech(state, status_text, players, approving):
    """(who says it, what they say) in the speech bubble."""
    if approving:
        return "larry", f"“{approving}” wants to play! Let them in?"
    if players:
        n = len(players)
        return "stiffles", ("One player, let's go!" if n == 1 else f"{n} players! Party time!")
    if state == "connected":
        return "stiffles", "Your phone's here. Keyboard and mouse ready!"
    return "larry", "Waiting for a phone… open SillyPad on it and pick this PC."


QUIPS = {
    "stiffles": ["Meh-eh-eh!", "BAAA!", "Is that a snack?", "I can headbutt that.", "*jingle jingle*", "Bleh!"],
    "larry": ["Hmm-hmm.", "*cluck*", "Mind the spit.", "Llama time.", "Hmmmm?", "Adventure awaits."],
}


def wrap(text, max_chars):
    """Word-wrap into lines of at most [max_chars] characters (a speech bubble's lines)."""
    out, line = [], ""
    for word in text.split():
        if line and len(line) + 1 + len(word) > max_chars:
            out.append(line); line = word
        else:
            line = f"{line} {word}" if line else word
    if line:
        out.append(line)
    return out or [""]


def player_rows(players, max_players=4):
    """[(player, device name, extra controller number)] -> [(player, title, subtitle, can move up, can move down)]."""
    rows = []
    for p, name, sub in sorted(players):
        rows.append((p, name, f"extra controller {sub + 1}" if sub else "controller", p > 1, p < max_players))
    return rows


def asset_path(name):
    """art/<name> next to this file, or inside the single-file Windows build."""
    base = getattr(sys, "_MEIPASS", os.path.dirname(os.path.abspath(__file__)))
    return os.path.join(base, "art", name)


# ----------------------------------------------------------------------------- the panel

class Panel:
    """The popup. [model] is what it shows and changes (see TrayApp's PanelModel): status(), players(),
    swap(a, b), approving(), answer(ok), update(), get(key)/set(key, value) for 'pad_type', 'rumble',
    'startup', 'update_check', and actions open_rules(root), open_phones(root), open_log(), open_update(),
    quit(); plus version."""

    def __init__(self, model):
        self.model = model
        self.q = queue.Queue()
        self.root = None
        self.ready = threading.Event()
        self.visible = False
        self.hidden_at = 0.0
        self.hits = []                         # (x0, y0, x1, y1, action) for clicks, rebuilt every draw
        self.hop = {"stiffles": 0.0, "larry": 0.0}      # when each last hopped (time)
        self.quip = None                       # (who, text, until)
        self.t0 = time.time()
        self.anim_y = 0.0                      # slide-in offset (dp)
        self.height = 400

    # --- threads ---
    def start(self):
        threading.Thread(target=self._run, name="sillypad-panel", daemon=True).start()
        self.ready.wait(10)
        return self

    def call(self, fn, *args):
        """Run fn(*args) on the panel's thread (where Tk lives)."""
        self.q.put((fn, args))

    def toggle(self):
        self.call(self._toggle)

    def show(self):
        self.call(self._show)

    def hide(self):
        self.call(self._hide)

    def _pump(self):
        try:
            while True:
                fn, args = self.q.get_nowait()
                try:
                    fn(*args)
                except Exception as e:  # noqa: BLE001 - one bad call mustn't take the panel down
                    print("panel:", repr(e), file=sys.stderr)
        except queue.Empty:
            pass
        self.root.after(30, self._pump)

    def _run(self):
        import tkinter as tk
        import tkinter.font as tkfont
        self.tk = tk
        root = self.root = tk.Tk()
        root.withdraw()
        root.overrideredirect(True)            # no title bar: a flyout, not a window
        root.attributes("-topmost", True)
        root.configure(bg=BG)
        self.s = max(1.0, root.winfo_fpixels("1i") / 96.0)
        fams = set(tkfont.families())
        face = next((f for f in ("Segoe UI Variable Text", "Segoe UI", "Helvetica Neue", "DejaVu Sans") if f in fams), "TkDefaultFont")
        bold = next((f for f in ("Segoe UI Semibold", "Segoe UI Variable Display Semib") if f in fams), face)
        self.f_body = tkfont.Font(family=face, size=-self.px(13))
        self.f_small = tkfont.Font(family=face, size=-self.px(11))
        self.f_title = tkfont.Font(family=bold, size=-self.px(12), weight="bold")
        self.f_head = tkfont.Font(family=bold, size=-self.px(16), weight="bold")
        self.f_bubble = tkfont.Font(family=face, size=-self.px(12))
        self.f_big = tkfont.Font(family=bold, size=-self.px(15), weight="bold")
        self.canvas = tk.Canvas(root, width=self.px(WIDTH), height=self.px(self.height), bg=BG, highlightthickness=0, bd=0)
        self.canvas.pack(fill="both", expand=True)
        self.canvas.bind("<Button-1>", self._click)
        self.canvas.bind("<Motion>", self._hover)
        root.bind("<Escape>", lambda e: self._hide())
        root.bind("<FocusOut>", lambda e: root.after(120, self._maybe_hide))
        try:
            self._load_art()
        except Exception as e:  # noqa: BLE001 - no pictures is better than no panel
            print("panel art:", repr(e), file=sys.stderr)
            self.art = {}
        self.ready.set()
        root.after(30, self._pump)
        root.after(33, self._tick)
        root.mainloop()

    def px(self, v):
        return int(round(v * self.s))

    # --- art ---
    def _load_art(self):
        from PIL import Image, ImageTk
        self.art = {}
        h = self.px(112)
        for who, flip in (("stiffles", False), ("larry", True)):
            try:
                im = Image.open(asset_path(f"{who}.png")).convert("RGBA")
            except OSError:
                im = Image.new("RGBA", (10, 10), (0, 0, 0, 0))
            if flip:
                im = im.transpose(Image.FLIP_LEFT_RIGHT)            # Larry faces Stiffles
            base = im.resize((max(1, round(im.width * h / im.height)), h), Image.LANCZOS)
            frames = {"stand": base,
                      "squash": base.resize((round(base.width * 1.04), round(base.height * 0.94)), Image.LANCZOS),
                      "stretch": base.resize((round(base.width * 0.95), round(base.height * 1.07)), Image.LANCZOS)}
            self.art[who] = {k: ImageTk.PhotoImage(v) for k, v in frames.items()}

    # --- show / hide ---
    def _toggle(self):
        if self.visible:
            self._hide()
        elif time.time() - self.hidden_at > 0.35:      # the tray click that took focus away: don't reopen at once
            self._show()

    def _show(self):
        root = self.root
        self._layout()
        self.visible = True
        self.anim_y = 18.0
        try:
            root.attributes("-alpha", 0.0)
        except Exception:  # noqa: BLE001
            pass
        root.deiconify()
        root.lift()
        self._round_corners()
        root.focus_force()
        self._place()

    def _hide(self):
        if not self.visible:
            return
        self.visible = False
        self.hidden_at = time.time()
        self.root.withdraw()

    def _maybe_hide(self):
        if self.visible and self.root.focus_get() is None and not self.model.approving():
            self._hide()

    def _work_area(self):
        sw, sh = self.root.winfo_screenwidth(), self.root.winfo_screenheight()
        if sys.platform == "win32":
            import ctypes
            from ctypes import wintypes
            r = wintypes.RECT()
            if ctypes.windll.user32.SystemParametersInfoW(0x30, 0, ctypes.byref(r), 0):     # SPI_GETWORKAREA
                return (sw, sh), (r.left, r.top, r.right, r.bottom)
        return (sw, sh), (0, 0, sw, sh - self.px(48))

    def _place(self):
        screen, work = self._work_area()
        w, h = self.px(WIDTH), self.px(self.height)
        x, y = place_panel(screen, work, (w, h), self.px(12))
        self.root.geometry(f"{w}x{h}+{x}+{y + self.px(self.anim_y)}")

    def _round_corners(self):
        if sys.platform != "win32":
            return
        try:                                                   # Windows 11: rounded, like its own flyouts
            import ctypes
            hwnd = ctypes.windll.user32.GetParent(self.root.winfo_id())
            pref = ctypes.c_int(2)                             # DWMWCP_ROUND
            ctypes.windll.dwmapi.DwmSetWindowAttribute(hwnd, 33, ctypes.byref(pref), ctypes.sizeof(pref))
        except Exception:  # noqa: BLE001 - older Windows: square corners
            pass

    # --- the frame loop ---
    def _tick(self):
        try:
            if self.visible:
                if self.anim_y > 0.01:                          # slide up and fade in
                    self.anim_y *= 0.6
                    try:
                        self.root.attributes("-alpha", max(0.0, min(1.0, 1 - self.anim_y / 18.0)))
                    except Exception:  # noqa: BLE001
                        pass
                    self._place()
                old = self.height
                self._draw()
                if self.height != old:
                    self.canvas.configure(height=self.px(self.height)); self._place()
            elif self.model.approving() and time.time() - self.hidden_at > 0.5:
                self._show()                                    # a new phone at the door: show the question
        finally:
            self.root.after(33, self._tick)

    def _layout(self):
        self._draw()
        self.canvas.configure(height=self.px(self.height))

    # --- drawing ---
    def _rrect(self, x0, y0, x1, y1, r, fill, outline="", tags=None, width=1):
        c, p = self.canvas, self.px
        x0, y0, x1, y1, r = p(x0), p(y0), p(x1), p(y1), p(r)
        pts = [x0 + r, y0, x1 - r, y0, x1, y0, x1, y0 + r, x1, y1 - r, x1, y1, x1 - r, y1, x0 + r, y1, x0, y1, x0, y1 - r, x0, y0 + r, x0, y0]
        return c.create_polygon(pts, smooth=True, fill=fill, outline=outline, width=width, tags=tags)

    def _text(self, x, y, text, font, fill=TEXT, anchor="nw", width=None):
        kw = dict(text=text, font=font, fill=fill, anchor=anchor)
        if width:
            kw["width"] = self.px(width)
        return self.canvas.create_text(self.px(x), self.px(y), **kw)

    def _fit(self, text, font, width_dp):
        """Shorten [text] with an ellipsis to fit [width_dp] (names and window titles can be long)."""
        w = self.px(width_dp)
        if font.measure(text) <= w:
            return text
        while text and font.measure(text + "\u2026") > w:
            text = text[:-1]
        return text.rstrip() + "\u2026"

    def _controller_picker(self, model, y, pad):
        """Three disjoint selectable regions, including Auto."""
        selected = model.get("pad_type")
        left, right = WIDTH - pad - 242, WIDTH - pad - 10
        width = (right - left) / 3
        self._rrect(left, y + 9, right, y + 37, 14, BG)
        for i, (kind, label) in enumerate((("auto", "Auto"), ("x360", "Xbox"), ("ds4", "PlayStation"))):
            x0, x1 = left + i * width, left + (i + 1) * width
            on = selected == kind
            if on:
                self._rrect(x0 + 2, y + 11, x1 - 2, y + 35, 12, ACCENT)
            self._text((x0 + x1) / 2, y + 23, label, self.f_small, "#0B1020" if on else DIM, anchor="center")
            self._hit(x0 + 1, y + 9, x1 - 1, y + 37, lambda k=kind: model.set("pad_type", k))
            self.hit_keys.append((self.px(x0 + 1), self.px(y + 9), self.px(x1 - 1), self.px(y + 37), "pad:" + kind))

    def _hit(self, x0, y0, x1, y1, action):
        self.hits.append((self.px(x0), self.px(y0), self.px(x1), self.px(y1), action))

    def _button(self, x0, y0, x1, y1, label, action, fill=SURFACE_HI, fg=TEXT, font=None, hover_key=None):
        hot = self.hover == (hover_key or label)
        self._rrect(x0, y0, x1, y1, 9, self._lighten(fill) if hot else fill)
        self._text((x0 + x1) / 2, (y0 + y1) / 2, label, font or self.f_body, fg, anchor="center")
        self._hit(x0, y0, x1, y1, action)
        self.hit_keys.append((self.px(x0), self.px(y0), self.px(x1), self.px(y1), hover_key or label))

    @staticmethod
    def _lighten(c):
        return _hex(_mix(_rgb(c), (255, 255, 255), 0.12))

    hover = None
    hit_keys = []

    def _draw(self):
        c = self.canvas
        c.delete("all")
        self.hits = []; self.hit_keys = []
        m = self.model
        state, status_text = m.status()
        players = m.players()
        approving = m.approving()
        now = time.time()
        y = self._scene(state, status_text, players, approving, now)
        pad = 16
        # the status strip: a coloured dot, what's going on in plain words, and this PC's name (as phones see it)
        col = {"connected": "#3CBE64", "approve": AMBER}.get(state, "#8A8F9C")
        c.create_rectangle(0, self.px(y), self.px(WIDTH), self.px(y + 40), fill=SURFACE, outline="")
        c.create_oval(self.px(pad), self.px(y + 15), self.px(pad + 10), self.px(y + 25), fill=col, outline="")
        label = {"connected": "Connected", "approve": "A phone is asking to connect"}.get(state, "Waiting for a phone")
        self._text(pad + 18, y + 20, label, self.f_title, TEXT, anchor="w")
        pc = getattr(m, "pc_name", lambda: "")()
        if pc:
            self._text(WIDTH - pad, y + 20, f"This PC: {pc}", self.f_small, DIM, anchor="e")
        y += 40 + 12
        drv = getattr(m, "driver", lambda: "ok")()
        if drv != "ok":                                         # no ViGEmBus: offer it here, one click
            self._rrect(pad, y, WIDTH - pad, y + 70, 14, "#3A2C12", outline=AMBER, width=self.px(1.2))
            title, body = {
                "missing": ("Controllers need a driver", "Keyboard and mouse work now. One click installs the free "
                            "ViGEmBus driver (Windows asks first)."),
                "installing": ("Installing the controller driver\u2026", "Say yes when Windows asks. The bridge restarts when it's done."),
                "restart": ("Restart the PC to finish", "The controller driver is installed. Windows needs a restart "
                            "before controllers show up; keyboard and mouse work now."),
                "failed": ("The driver didn't install", "Windows may have said no. Try again, or restart the PC and try again."),
            }.get(drv, ("", ""))
            busy = drv in ("installing", "restart")
            room = WIDTH - 2 * pad - 28 - (0 if busy else 100)
            self._text(pad + 14, y + 10, self._fit(title, self.f_title, room), self.f_title, AMBER)
            self._text(pad + 14, y + 30, body, self.f_small, TEXT, width=room)
            if not busy:
                self._button(WIDTH - pad - 98, y + 20, WIDTH - pad - 12, y + 50, "Install" if drv == "missing" else "Try again",
                             m.install_driver, fill=ACCENT, fg="#0B1020", hover_key="driver")
            y += 82
        sharing = getattr(m, "sharing", lambda: [])()
        if sharing:                                             # never share the screen without saying so
            self._rrect(pad, y, WIDTH - pad, y + 52, 14, "#3A1E22", outline=DANGER, width=self.px(1))
            c.create_oval(self.px(pad + 14), self.px(y + 21), self.px(pad + 24), self.px(y + 31), fill=DANGER, outline="")
            who, title = sharing[0]
            more = f" (+{len(sharing) - 1} more)" if len(sharing) > 1 else ""
            room = WIDTH - 2 * pad - 32 - 96
            self._text(pad + 32, y + 9, self._fit(f"Showing a window on {who}" + more, self.f_title, room), self.f_title, "#FFB4B0")
            self._text(pad + 32, y + 28, self._fit(f"\u201c{title}\u201d", self.f_small, room), self.f_small, TEXT)
            self._button(WIDTH - pad - 76, y + 12, WIDTH - pad - 12, y + 40, "Stop", m.stop_sharing, fill=DANGER, fg="#FFFFFF")
            y += 64
        if approving:
            self._rrect(pad, y, WIDTH - pad, y + 96, 14, "#3A2C12", outline=AMBER, width=self.px(1.5))
            self._text(pad + 14, y + 12, "A new phone wants to connect", self.f_title, AMBER)
            self._text(pad + 14, y + 32, f"“{approving}” would like to be your keyboard, mouse and controller.",
                       self.f_small, TEXT, width=WIDTH - 2 * pad - 28)
            self._button(WIDTH - pad - 220, y + 58, WIDTH - pad - 116, y + 86, "Not now", lambda: m.answer(False))
            self._button(WIDTH - pad - 108, y + 58, WIDTH - pad - 12, y + 86, "Allow", lambda: m.answer(True), fill=ACCENT, fg="#0B1020")
            y += 108
        upd = m.update()
        if upd:
            self._rrect(pad, y, WIDTH - pad, y + 48, 14, "#16284A")
            self._text(pad + 14, y + 8, f"SillyPad {upd[0]} is out!", self.f_title, TEXT)
            self._text(pad + 14, y + 26, "New tricks for the bridge and the phone.", self.f_small, DIM)
            self._button(WIDTH - pad - 96, y + 10, WIDTH - pad - 12, y + 38, "Get it", m.open_update, fill=ACCENT, fg="#0B1020")
            y += 60
        # players
        self._text(pad, y, "PLAYERS", self.f_small, DIM)
        y += 20
        rows = player_rows(players)
        if not rows:
            self._rrect(pad, y, WIDTH - pad, y + 48, 12, SURFACE)
            self._text(WIDTH / 2, y + 24, "No controllers yet", self.f_body, DIM, anchor="center")
            y += 58
        for p, name, sub, up, down in rows:
            self._rrect(pad, y, WIDTH - pad, y + 48, 12, SURFACE)
            col = PLAYER_COLORS.get(p, ACCENT)
            c.create_oval(self.px(pad + 10), self.px(y + 8), self.px(pad + 42), self.px(y + 40), fill=col, outline="")
            self._text(pad + 26, y + 24, str(p), self.f_big, "#101010", anchor="center")
            self._text(pad + 54, y + 7, self._fit(name, self.f_body, WIDTH - 2 * pad - 54 - 90), self.f_body, TEXT)
            self._text(pad + 54, y + 27, sub, self.f_small, DIM)
            if up:
                self._button(WIDTH - pad - 76, y + 10, WIDTH - pad - 46, y + 38, "▲", lambda a=p: m.swap(a, a - 1), hover_key=f"up{p}")
            if down:
                self._button(WIDTH - pad - 40, y + 10, WIDTH - pad - 10, y + 38, "▼", lambda a=p: m.swap(a, a + 1), hover_key=f"dn{p}")
            y += 54
        for name, ver in getattr(m, "devices", lambda: [])():     # phones here as keyboard & mouse only
            self._rrect(pad, y, WIDTH - pad, y + 40, 12, SURFACE)
            c.create_oval(self.px(pad + 14), self.px(y + 14), self.px(pad + 26), self.px(y + 26), outline=DIM, width=self.px(1.5))
            self._text(pad + 38, y + 20, self._fit(name, self.f_body, WIDTH - 2 * pad - 38 - 150), self.f_body, TEXT, anchor="w")
            self._text(WIDTH - pad - 12, y + 20, "keyboard & mouse" + (f" \u00b7 {ver}" if ver else ""), self.f_small, DIM, anchor="e")
            y += 46
        # settings
        y += 6
        self._text(pad, y, "SETTINGS", self.f_small, DIM)
        y += 20
        self._rrect(pad, y, WIDTH - pad, y + 46, 12, SURFACE)
        self._text(pad + 14, y + 23, "Controller", self.f_body, TEXT, anchor="w")
        self._controller_picker(m, y, pad)
        y += 52
        for key, label in (("rumble", "Rumble on the phone"), ("pet_sounds", "Pet sounds"), ("startup", "Start with Windows"),
                           ("update_check", "Check for updates")):
            on = bool(m.get(key))
            self._rrect(pad, y, WIDTH - pad, y + 42, 12, SURFACE)
            self._text(pad + 14, y + 21, label, self.f_body, TEXT, anchor="w")
            tx = WIDTH - pad - 58
            self._rrect(tx, y + 11, tx + 44, y + 31, 10, ACCENT if on else "#454A56")
            kx = tx + (32 if on else 12)
            c.create_oval(self.px(kx - 8), self.px(y + 13), self.px(kx + 8), self.px(y + 29), fill="#FFFFFF", outline="")
            self._hit(pad, y, WIDTH - pad, y + 42, lambda k=key, v=on: m.set(k, not v))
            y += 48
        # footer
        y += 4
        bw = (WIDTH - 2 * pad - 3 * 6) / 4
        for i, (label, act) in enumerate((("Game rules", lambda: m.open_rules(self.root)), ("Phones", lambda: m.open_phones(self.root)),
                                          ("Log", m.open_log), ("Quit", m.quit))):
            x0 = pad + i * (bw + 6)
            self._button(x0, y, x0 + bw, y + 32, label, act, fill=SURFACE if label != "Quit" else "#3A1E22",
                         fg=TEXT if label != "Quit" else "#FFB4B0", font=self.f_small)
        y += 40
        self._text(WIDTH / 2, y, f"SillyPad Bridge {m.version}", self.f_small, "#5C6270", anchor="n")
        self.height = int(y + 24)

    def _scene(self, state, status_text, players, approving, now):
        """The meadow at the top: sky by the clock, stars, the sun or moon, grass, the pets, a speech bubble."""
        c, p = self.canvas, self.px
        lt = time.localtime(now)
        top, bot, grass, stars, (body, bx, bup) = sky(lt.tm_hour + lt.tm_min / 60 + getattr(self, "hour_offset", 0.0))
        T, B = _rgb(top), _rgb(bot)
        bands = 36
        for i in range(bands):
            y0 = SCENE_H * i / bands; y1 = SCENE_H * (i + 1) / bands
            c.create_rectangle(0, p(y0), p(WIDTH), p(y1) + 1, fill=_hex(_mix(T, B, i / (bands - 1))), outline="")
        if stars > 0:
            rnd = random.Random(7)
            for i in range(28):
                sx, sy = rnd.random() * WIDTH, rnd.random() * SCENE_H * 0.6
                tw = 0.6 + 0.4 * math.sin(now * 2 + i)
                if rnd.random() < stars * tw:
                    r = 0.8 + rnd.random()
                    c.create_oval(p(sx - r), p(sy - r), p(sx + r), p(sy + r), fill="#FFFFFF", outline="")
        horizon = SCENE_H - 26
        ox, oy = bx * WIDTH, horizon + 14 - bup * (horizon - 10)
        if body == "sun":
            for k, a in ((26, "#FFF3C4"), (18, "#FFE9A0")):
                c.create_oval(p(ox - k), p(oy - k), p(ox + k), p(oy + k), fill=_hex(_mix(_rgb(a), B, 0.55 if k == 26 else 0.0)), outline="")
        else:
            c.create_oval(p(ox - 12), p(oy - 12), p(ox + 12), p(oy + 12), fill="#EEF2FF", outline="")
            c.create_oval(p(ox - 5), p(oy - 16), p(ox + 17), p(oy + 6), fill=_hex(_mix(T, B, (oy - 6) / SCENE_H)), outline="")
        # rolling grass
        g = _rgb(grass)
        pts = [0, p(SCENE_H)]
        for i in range(25):
            x = WIDTH * i / 24
            pts += [p(x), p(horizon + 4 * math.sin(i * 0.9))]
        pts += [p(WIDTH), p(SCENE_H)]
        c.create_polygon(pts, fill=_hex(g), outline="", smooth=True)
        c.create_rectangle(0, p(horizon + 8), p(WIDTH), p(SCENE_H), fill=_hex(_mix(g, (0, 0, 0), 0.25)), outline="")
        # the pets
        md = mood(state, players, approving)
        if md != getattr(self, "last_mood", md):               # something happened: one of them says so, once
            if md == "excited":
                self._say("larry", "hello")
            elif md == "happy" and getattr(self, "last_mood", None) == "asleep":
                self._say("stiffles", "happy")
        self.last_mood = md
        t = now - self.t0
        for who, x in (("stiffles", 92), ("larry", WIDTH - 92)):
            since = now - self.hop[who]
            frame, dy = "stand", 0.0
            if since < 0.6:                                     # a hop: squash, up, land
                u = since / 0.6
                dy = -46 * math.sin(math.pi * u)
                frame = "squash" if u < 0.12 or u > 0.9 else "stretch"
            elif md == "asleep" and who == "stiffles":
                frame, dy = ("squash" if math.sin(t * 1.3) > 0.6 else "stand"), 3      # dozing: slow, deep breaths
            elif md == "excited":
                if (t * 1.7 + (0.5 if who == "larry" else 0)) % 1.6 < 0.02:
                    self.hop[who] = now
                dy = -3 * abs(math.sin(t * 6 + (1 if who == "larry" else 0)))
            elif md == "happy":
                dy = -5 * abs(math.sin(t * 3.2 + (1.4 if who == "larry" else 0)))
                if random.random() < 0.0015:                     # now and then (every ~20 s), not all the time
                    self.hop[who] = now
            else:
                dy = 1.5 * math.sin(t * 1.4)                    # Larry, keeping watch, breathing
            if who not in self.art:
                continue
            img = self.art[who][frame]
            c.create_image(p(x), p(SCENE_H - 6 + dy), image=img, anchor="s")
            w2 = img.width() / self.s / 2
            self._hit(x - w2, SCENE_H - 120, x + w2, SCENE_H, lambda w=who: self._poke(w))
        if md == "asleep":                                       # z z z
            for i in range(3):
                u = (t * 0.35 + i / 3) % 1
                zx, zy = 128 + 26 * u + 4 * math.sin(u * 9), SCENE_H - 112 - 60 * u
                c.create_text(p(zx), p(zy), text="z", font=self.f_title, fill=_hex(_mix((255, 255, 255), T, u)))
        if md == "excited":
            c.create_text(p(92), p(SCENE_H - 138 + 3 * math.sin(t * 9)), text="!", font=self.f_head, fill=AMBER)
        # the speech bubble
        who, said = speech(state, status_text, players, approving)
        if self.quip and now < self.quip[2]:
            who, said = self.quip[0], self.quip[1]
        lines = wrap(said, 30)
        bw = min(236, 16 + max(self.f_bubble.measure(l) for l in lines) / self.s)
        bh = 12 + 16 * len(lines)
        bx0 = (WIDTH - bw) / 2 + (-34 if who == "stiffles" else 34)
        by0 = 12
        self._rrect(bx0, by0, bx0 + bw, by0 + bh, 12, "#FFFFFF")
        tx = 120 if who == "stiffles" else WIDTH - 120                      # the tail points at whoever's talking
        tail_x = max(bx0 + 18, min(bx0 + bw - 18, tx))
        c.create_polygon(p(tail_x - 7), p(by0 + bh - 1), p(tail_x + 7), p(by0 + bh - 1), p(tx + (-6 if who == "stiffles" else 6)), p(by0 + bh + 12),
                         fill="#FFFFFF", outline="")
        for i, l in enumerate(lines):
            self._text(bx0 + bw / 2, by0 + 7 + 16 * i, l, self.f_bubble, "#1A1C22", anchor="n")
        return SCENE_H

    def _poke(self, who):
        now = time.time()
        self.hop[who] = now
        self.quip = (who, random.choice(QUIPS[who]), now + 2.2)
        self._say(who, random.choice(["tap", "laugh", "hey"]))

    def _say(self, who, what):
        say = getattr(self.model, "sound", None)          # (off unless Pet sounds is on: see the model)
        if say is not None:
            say(who, what)

    # --- input ---
    def _click(self, e):
        for x0, y0, x1, y1, act in reversed(self.hits):
            if x0 <= e.x <= x1 and y0 <= e.y <= y1:
                act()
                return

    def _hover(self, e):
        self.hover = next((k for x0, y0, x1, y1, k in reversed(self.hit_keys) if x0 <= e.x <= x1 and y0 <= e.y <= y1), None)
        over = any(x0 <= e.x <= x1 and y0 <= e.y <= y1 for x0, y0, x1, y1, _a in self.hits)
        self.canvas.configure(cursor="hand2" if over else "")
