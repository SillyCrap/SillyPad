"""
PhonePad Bridge for Windows: taskbar (tray) icon, settings, and per-game rules.

Tray icon colour:  grey = waiting for the phone, amber = a new phone is waiting for your OK,
                   green = connected.
Right-click menu:  status, controller type (Xbox 360 / DualShock 4), game rules, approved phones,
                   rumble, start with Windows, open log, quit.

Game rules: "when <game.exe> is in front, act as <controller type> and switch the phone to
<layout>". Leaving the game puts everything back.
"""
import json
import os
import sys
import threading
import time

# ----------------------------------------------------------------------------- settings

# Xbox 360 is the default and what PC games and Steam support best. DualShock 4 is an opt-in extra
# for the occasional game that only shows PlayStation buttons (many PC games don't support it natively).
PAD_TYPES = {"x360": "Xbox 360 controller (recommended)", "ds4": "DualShock 4 (only for games that need PlayStation buttons)"}


class Settings:
    """Small JSON settings file next to the bridge's log."""

    DEFAULTS = {"pad_type": "x360", "rumble": True, "rules": {}}

    def __init__(self, path):
        self.path = path
        self.lock = threading.Lock()
        try:
            with open(path, encoding="utf-8") as f:
                data = json.load(f)
        except (OSError, ValueError):
            data = {}
        self.data = {**self.DEFAULTS, **{k: v for k, v in data.items() if k in self.DEFAULTS}}
        if self.data["pad_type"] not in PAD_TYPES:
            self.data["pad_type"] = "x360"
        if not isinstance(self.data["rules"], dict):
            self.data["rules"] = {}

    def __getitem__(self, k):
        return self.data[k]

    def set(self, k, v):
        with self.lock:
            self.data[k] = v
            self.save()

    def set_rule(self, exe, pad_type="", layout=""):
        with self.lock:
            self.data["rules"][exe.lower()] = {"pad": pad_type if pad_type in PAD_TYPES else "", "layout": layout}
            self.save()

    def remove_rule(self, exe):
        with self.lock:
            self.data["rules"].pop(exe.lower(), None)
            self.save()

    def save(self):
        try:
            os.makedirs(os.path.dirname(self.path) or ".", exist_ok=True)
            tmp = self.path + ".tmp"
            with open(tmp, "w", encoding="utf-8") as f:
                json.dump(self.data, f, indent=1)
            os.replace(tmp, self.path)
        except OSError:
            pass


# ----------------------------------------------------------------------------- rules

class RuleEngine:
    """Decides what to do when the program in front changes. Pure logic (tested)."""

    def __init__(self, settings):
        self.settings = settings
        self.active_exe = None          # exe whose rule is currently applied (None = defaults)

    def on_foreground(self, exe):
        """Returns (pad_type, layout) to apply, or None if nothing changes.
        layout "" means 'switch the phone back to what it had before'."""
        exe = (exe or "").lower()
        rule = self.settings["rules"].get(exe)
        if rule:
            if exe == self.active_exe:
                return None
            self.active_exe = exe
            return (rule.get("pad") or self.settings["pad_type"], rule.get("layout", ""))
        if self.active_exe is None or exe in IGNORED_FOREGROUND:
            return None                 # no rule was active (or just the taskbar/menu): leave things alone
        self.active_exe = None
        return (self.settings["pad_type"], "")


# Windows' own UI that briefly takes focus (taskbar, tray menu, alt-tab): never counts as leaving a game.
IGNORED_FOREGROUND = {"", "explorer.exe", "shellexperiencehost.exe", "searchhost.exe", "startmenuexperiencehost.exe",
                      "phonepadbridge.exe", "python.exe", "pythonw.exe", "taskmgr.exe", "lockapp.exe"}


# ----------------------------------------------------------------------------- DualShock 4

# XInput button bits (see phonepad_bridge.XB) -> DualShock 4 button bits (vgamepad DS4_BUTTONS)
_XB_TO_DS4 = {0x1000: 1 << 5, 0x2000: 1 << 6, 0x4000: 1 << 4, 0x8000: 1 << 7,      # A×  B○  X□  Y△
              0x0100: 1 << 8, 0x0200: 1 << 9, 0x0020: 1 << 12, 0x0010: 1 << 13,     # LB RB Back=Share Start=Options
              0x0040: 1 << 14, 0x0080: 1 << 15}                                     # L3 R3
_DPAD_TO_HAT = {(0, -1): 0, (1, -1): 1, (1, 0): 2, (1, 1): 3, (0, 1): 4, (-1, 1): 5, (-1, 0): 6, (-1, -1): 7, (0, 0): 8}


def xinput_to_ds4(s):
    """XInput-style state (from parse_gamepad) -> DualShock 4 report values."""
    w = 0
    for xb, ds in _XB_TO_DS4.items():
        if s["buttons"] & xb:
            w |= ds
    if s["lt"] > 30:
        w |= 1 << 10                    # DS4 also reports L2/R2 as buttons
    if s["rt"] > 30:
        w |= 1 << 11
    b = s["buttons"]
    dx = (1 if b & 0x0008 else 0) - (1 if b & 0x0004 else 0)
    dy = (1 if b & 0x0002 else 0) - (1 if b & 0x0001 else 0)
    w |= _DPAD_TO_HAT[(dx, dy)]
    to_byte = lambda v: max(0, min(255, 128 + v // 256))
    return dict(buttons=w, special=1 if b & 0x0400 else 0,                         # Guide -> PS button
                lx=to_byte(s["lx"]), ly=to_byte(-s["ly"] - 1),                      # DS4: Y down = bigger
                rx=to_byte(s["rx"]), ry=to_byte(-s["ry"] - 1), lt=s["lt"], rt=s["rt"])


# ----------------------------------------------------------------------------- which program is in front

def foreground_exe():
    """File name of the program that owns the window in front (Windows), e.g. 'eldenring.exe'."""
    import ctypes
    from ctypes import wintypes
    u32, k32 = ctypes.windll.user32, ctypes.windll.kernel32
    hwnd = u32.GetForegroundWindow()
    if not hwnd:
        return ""
    pid = wintypes.DWORD()
    u32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
    h = k32.OpenProcess(0x1000, False, pid.value)          # PROCESS_QUERY_LIMITED_INFORMATION
    if not h:
        return ""
    try:
        buf = ctypes.create_unicode_buffer(1024)
        size = wintypes.DWORD(len(buf))
        if k32.QueryFullProcessImageNameW(h, 0, buf, ctypes.byref(size)):
            return os.path.basename(buf.value)
        return ""
    finally:
        k32.CloseHandle(h)


class ForegroundWatcher(threading.Thread):
    """Checks once a second which program is in front and reports changes."""

    def __init__(self, on_change, get_exe=foreground_exe, interval=1.0):
        super().__init__(daemon=True)
        self.on_change, self.get_exe, self.interval = on_change, get_exe, interval
        self.current = None
        self.last_game = ""            # last program in front that isn't Windows' own UI (for "add rule")

    def poll(self):
        try:
            exe = self.get_exe()
        except Exception:
            return
        if exe.lower() not in IGNORED_FOREGROUND:
            self.last_game = exe
        if exe != self.current:
            self.current = exe
            self.on_change(exe)

    def run(self):
        while True:
            self.poll()
            time.sleep(self.interval)


# ----------------------------------------------------------------------------- tray icon

def make_icon(color):
    """A small gamepad glyph in the given colour (drawn, so no image files are needed)."""
    from PIL import Image, ImageDraw
    img = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle((4, 18, 60, 50), radius=14, fill=color)
    d.ellipse((8, 34, 26, 58), fill=color)
    d.ellipse((38, 34, 56, 58), fill=color)
    d.rectangle((15, 27, 19, 39), fill=(255, 255, 255, 255))          # d-pad
    d.rectangle((11, 31, 23, 35), fill=(255, 255, 255, 255))
    for x, y in ((44, 26), (50, 32), (44, 38), (38, 32)):             # face buttons
        d.ellipse((x - 3, y - 3, x + 3, y + 3), fill=(255, 255, 255, 255))
    return img


COLORS = {"waiting": (128, 128, 140, 255), "approve": (240, 170, 40, 255), "connected": (60, 190, 100, 255)}


class TrayApp:
    """The taskbar icon and its menu. `bridge` is a phonepad_bridge.Bridge."""

    def __init__(self, bridge, settings, helpers):
        import pystray
        self.pystray = pystray
        self.bridge, self.settings, self.h = bridge, settings, helpers
        self.rules = RuleEngine(settings)
        self.watcher = ForegroundWatcher(self.on_foreground)
        self.state = None
        self.icon = pystray.Icon("PhonePadBridge", make_icon(COLORS["waiting"]), "PhonePad Bridge", self.menu())

    # --- menu ---
    def menu(self):
        P = self.pystray
        def pad_item(key):
            return P.MenuItem(PAD_TYPES[key], lambda: self.set_default_pad(key),
                              checked=lambda item: self.settings["pad_type"] == key, radio=True)
        return P.Menu(
            P.MenuItem(lambda item: self.status_text(), None, enabled=False),
            P.Menu.SEPARATOR,
            P.MenuItem("Controller type (default)", P.Menu(pad_item("x360"), pad_item("ds4"))),
            P.MenuItem("Game rules…", lambda: self.open_window(self.rules_window)),
            P.MenuItem("Approved phones…", lambda: self.open_window(self.phones_window)),
            P.MenuItem("Rumble to phone", self.toggle_rumble, checked=lambda item: self.settings["rumble"]),
            P.MenuItem("Start with Windows", self.toggle_startup, checked=lambda item: self.h["startup_entry"]() is not None),
            P.Menu.SEPARATOR,
            P.MenuItem("Open log", lambda: os.startfile(self.h["log_path"]())),
            P.MenuItem("Quit PhonePad Bridge", self.quit),
        )

    def status_text(self):
        st, text = self.bridge.status()
        return text

    def set_default_pad(self, key):
        self.settings.set("pad_type", key)
        if self.rules.active_exe is None:
            self.bridge.set_pad_type(key)

    def toggle_rumble(self):
        self.settings.set("rumble", not self.settings["rumble"])
        self.bridge.rumble_on = self.settings["rumble"]

    def toggle_startup(self):
        self.h["set_startup"](self.h["startup_entry"]() is None)

    def quit(self):
        self.icon.stop()
        os._exit(0)

    # --- game rules in action ---
    def on_foreground(self, exe):
        action = self.rules.on_foreground(exe)
        if action is None:
            return
        pad_type, layout = action
        self.bridge.set_pad_type(pad_type)
        self.bridge.switch_phone_layout(layout, exe if self.rules.active_exe else "")
        if self.rules.active_exe:
            self.h["log"](f"{exe} is in front: {PAD_TYPES[pad_type]}" + (f", phone layout \"{layout}\"" if layout else ""))

    # --- status polling (icon colour + tooltip + notifications) ---
    def refresh_loop(self):
        while True:
            st, text = self.bridge.status()
            if st != self.state:
                if st == "connected" and self.state is not None:
                    self.notify(text)
                elif st == "approve":
                    self.notify("A new phone wants to connect: answer the PhonePad Bridge question.")
                self.state = st
                self.icon.icon = make_icon(COLORS.get(st, COLORS["waiting"]))
            self.icon.title = ("PhonePad Bridge: " + text)[:127]
            time.sleep(1)

    def notify(self, text):
        try:
            self.icon.notify(text, "PhonePad Bridge")
        except Exception:
            pass

    # --- small windows (tkinter, run on their own thread) ---
    def open_window(self, builder):
        threading.Thread(target=builder, daemon=True).start()

    def rules_window(self):
        import tkinter as tk
        from tkinter import ttk
        win = tk.Tk()
        win.title("PhonePad Bridge: game rules")
        win.attributes("-topmost", True)
        tk.Label(win, text="When a program is in front, the controller type and phone layout switch automatically.\n"
                          "Leaving it puts everything back. Keyboard and mouse always keep working, on the desktop\n"
                          "and in every game: rules only change the controller type and the phone's layout.",
                 justify="left").pack(padx=12, pady=(12, 6), anchor="w")
        tree = ttk.Treeview(win, columns=("pad", "layout"), height=7)
        tree.heading("#0", text="Program"); tree.heading("pad", text="Controller"); tree.heading("layout", text="Phone layout")
        tree.column("#0", width=200); tree.column("pad", width=300); tree.column("layout", width=150)
        tree.pack(padx=12, fill="both", expand=True)

        def reload():
            tree.delete(*tree.get_children())
            for exe, r in sorted(self.settings["rules"].items()):
                tree.insert("", "end", iid=exe, text=exe, values=(PAD_TYPES.get(r.get("pad"), "(default)"),
                                                                     r.get("layout") or "(no change)"))
        reload()

        form = tk.Frame(win); form.pack(padx=12, pady=8, fill="x")
        tk.Label(form, text="Program (.exe)").grid(row=0, column=0, sticky="w")
        exe_var = tk.StringVar(value=self.watcher.last_game)
        tk.Entry(form, textvariable=exe_var, width=28).grid(row=0, column=1, sticky="w")
        tk.Button(form, text="Use the last game in front",
                  command=lambda: exe_var.set(self.watcher.last_game)).grid(row=0, column=2, padx=6)
        tk.Label(form, text="Controller").grid(row=1, column=0, sticky="w")
        pad_names = ["(default)"] + list(PAD_TYPES.values())
        pad_var = tk.StringVar(value=pad_names[0])
        ttk.Combobox(form, textvariable=pad_var, values=pad_names, state="readonly", width=52).grid(row=1, column=1, sticky="w")
        tk.Label(form, text="Phone layout").grid(row=2, column=0, sticky="w")
        layouts = ["(no change)"] + self.bridge.phone_layouts
        lay_var = tk.StringVar(value=layouts[0])
        ttk.Combobox(form, textvariable=lay_var, values=layouts, width=26).grid(row=2, column=1, sticky="w")
        if not self.bridge.phone_layouts:
            tk.Label(form, text="(connect the phone over Wi-Fi to pick from its layouts)", fg="gray").grid(row=2, column=2, sticky="w")

        def add():
            exe = exe_var.get().strip()
            if not exe:
                return
            if not exe.lower().endswith(".exe"):
                exe += ".exe"
            pad = next((k for k, v in PAD_TYPES.items() if v == pad_var.get()), "")
            lay = "" if lay_var.get() == "(no change)" else lay_var.get().strip()
            self.settings.set_rule(exe, pad, lay)
            self.rules.active_exe = None if self.rules.active_exe == exe.lower() else self.rules.active_exe
            reload()

        def remove():
            for exe in tree.selection():
                self.settings.remove_rule(exe)
            reload()

        btns = tk.Frame(win); btns.pack(padx=12, pady=(0, 12), fill="x")
        tk.Button(btns, text="Add / update rule", command=add).pack(side="left")
        tk.Button(btns, text="Remove selected", command=remove).pack(side="left", padx=6)
        tk.Button(btns, text="Close", command=win.destroy).pack(side="right")
        win.mainloop()

    def phones_window(self):
        import tkinter as tk
        trust = self.bridge.trust
        win = tk.Tk()
        win.title("PhonePad Bridge: approved phones")
        win.attributes("-topmost", True)
        tk.Label(win, text="These phones may control this PC. Remove one to make it ask again.").pack(padx=12, pady=(12, 6))
        lb = tk.Listbox(win, width=50, height=8)
        lb.pack(padx=12, fill="both", expand=True)
        ids = []

        def reload():
            lb.delete(0, "end"); ids.clear()
            if trust is None:
                return
            for pid, name in trust.data["phones"].items():
                ids.append(pid); lb.insert("end", f"{name}   ({pid[:6]}…)")
        reload()

        def forget():
            for i in lb.curselection():
                with trust.lock:
                    trust.data["phones"].pop(ids[i], None)
                    trust._save()
            reload()

        btns = tk.Frame(win); btns.pack(padx=12, pady=12, fill="x")
        tk.Button(btns, text="Remove selected", command=forget).pack(side="left")
        tk.Button(btns, text="Close", command=win.destroy).pack(side="right")
        win.mainloop()

    # --- run ---
    def run(self):
        self.watcher.start()
        threading.Thread(target=self.refresh_loop, daemon=True).start()
        self.icon.run()
