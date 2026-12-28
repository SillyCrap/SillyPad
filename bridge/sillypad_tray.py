"""
SillyPad Bridge for Windows: taskbar (tray) icon, settings, and per-game rules.

Tray icon colour:  grey = waiting for the phone, amber = a new phone is waiting for your OK,
                   green = connected.
Right-click menu:  status, controller type (Auto / Xbox 360 / DualShock 4), game rules, approved phones,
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

# Auto starts Xbox and moves an owned virtual target to DS4 only if all four
# XInput slots are occupied, without changing physical controller types.
PAD_TYPES = {"auto": "Auto (Xbox until slots fill; recommended)",
             "x360": "Xbox 360 (for XInput-only games)",
             "ds4": "PlayStation DualShock 4"}


class Settings:
    """Small JSON settings file next to the bridge's log."""

    DEFAULTS = {"pad_type": "auto", "rumble": True, "rules": {}, "update_check": True,
                "pet_sounds": False}       # Stiffles and Larry stay quiet on the PC unless you turn them on

    def __init__(self, path):
        self.path = path
        self.lock = threading.Lock()
        try:
            with open(path, encoding="utf-8") as f:
                data = json.load(f)
        except (OSError, ValueError):
            data = {}
        if not isinstance(data, dict):
            data = {}
        self.data = {**self.DEFAULTS, **{k: v for k, v in data.items() if k in self.DEFAULTS}}
        if self.data["pad_type"] not in tuple(PAD_TYPES):
            self.data["pad_type"] = "auto"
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
                      "sillypadbridge.exe", "python.exe", "pythonw.exe", "taskmgr.exe", "lockapp.exe"}


# ----------------------------------------------------------------------------- DualShock 4

# XInput button bits (see sillypad_bridge.XB) -> DualShock 4 button bits (vgamepad DS4_BUTTONS)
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


# ----------------------------------------------------------------------------- updates

RELEASES_API = "https://api.github.com/repos/SillyCrap/SillyPad/releases/latest"


def latest_release(fetch=None):
    """(version tag, release page URL) of the newest SillyPad release on GitHub, or None."""
    def default_fetch(url):
        import urllib.request
        req = urllib.request.Request(url, headers={"User-Agent": "SillyPad-Bridge", "Accept": "application/vnd.github+json"})
        with urllib.request.urlopen(req, timeout=15) as r:
            return r.read()
    try:
        data = json.loads((fetch or default_fetch)(RELEASES_API))
        return data["tag_name"], data["html_url"]
    except Exception:  # noqa: BLE001  (offline, rate-limited… try again tomorrow)
        return None


def newer_than(tag, current):
    import sillypad_net as net
    return net.version_tuple(tag) > net.version_tuple(current)


def phone_is_outdated(app_version, bridge_version):
    """Apps before 1.6 don't report a version at all: those are outdated too."""
    import sillypad_net as net
    return not app_version or net.version_tuple(app_version) < net.version_tuple(bridge_version)


# ----------------------------------------------------------------------------- tray icon

def make_icon(color):
    """The taskbar icon: SillyPad's own (Stiffles and Larry) with a status dot in the corner. Without the
    picture (a bare script), a gamepad glyph in the status colour."""
    from PIL import Image, ImageDraw
    try:
        import sillypad_panel
        img = Image.open(sillypad_panel.asset_path("icon.png")).convert("RGBA").resize((64, 64), Image.LANCZOS)
        d = ImageDraw.Draw(img)
        d.ellipse((38, 38, 63, 63), fill=(18, 20, 24, 255))                # a ring so the dot reads on any taskbar
        d.ellipse((42, 42, 59, 59), fill=color)
        return img
    except Exception:  # noqa: BLE001
        pass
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


def player_order_entries(players, max_players=5):
    """[(player, name, extra controller number)] -> [(label, [(menu text, from, to)])] for the Player order menu."""
    out = []
    for p, name, sub in players:
        label = f"Player {p}: {name}" + (f" (controller {sub + 1})" if sub else "")
        out.append((label, [(f"Make player {n}", p, n) for n in range(1, max_players + 1) if n != p]))
    return out


class TrayApp:
    """The taskbar icon and its menu. `bridge` is a sillypad_bridge.Bridge."""

    def __init__(self, bridge, settings, helpers, welcome=False):
        import pystray
        self.pystray = pystray
        self.welcome = welcome
        self.panel = None                  # sillypad_panel.Panel once running
        self.pending = None                # name of a phone waiting for an answer in the panel
        self.driver_state = "missing" if getattr(bridge, "driver_missing", False) else "ok"   # ok / missing / installing / restart / failed
        bridge.on_no_driver = self.driver_needed
        self._answer = None
        self._answered = threading.Event()
        self.bridge, self.settings, self.h = bridge, settings, helpers
        self.rules = RuleEngine(settings)
        self.watcher = ForegroundWatcher(self.on_foreground)
        self.state = None
        self.update = None                 # (tag, url) when a newer bridge is out
        self.told_outdated = set()         # phones already told about an outdated app
        self.announced = set()             # phones already announced (connected toasts)
        self.last_toast = 0.0
        self.icon = pystray.Icon("SillyPadBridge", make_icon(COLORS["waiting"]), "SillyPad Bridge", self.menu())

    # --- menu ---
    def menu(self):
        P = self.pystray
        def pad_item(key):
            return P.MenuItem(PAD_TYPES[key], lambda: self.set_default_pad(key),
                              checked=lambda item: self.settings["pad_type"] == key, radio=True)
        return P.Menu(
            P.MenuItem("Open SillyPad Bridge", lambda: self.panel and self.panel.toggle(), default=True),   # left click
            P.MenuItem(lambda item: self.status_text(), None, enabled=False),
            P.Menu.SEPARATOR,
            P.MenuItem("Player order", P.Menu(lambda: self.player_order_items())),
            P.MenuItem("Game rules…", lambda: self.open_window(self.rules_window)),
            P.MenuItem("Approved phones…", lambda: self.open_window(self.phones_window)),
            P.MenuItem(lambda item: f"Get update {self.update[0]}…" if self.update else "Up to date",
                       self.open_update, visible=lambda item: self.update is not None),
            P.MenuItem("Settings", P.Menu(                 # (the panel has these too; here for keyboard users)
                P.MenuItem("Controller type", P.Menu(*(pad_item(key) for key in PAD_TYPES))),
                P.MenuItem("Rumble on the phone", self.toggle_rumble, checked=lambda item: self.settings["rumble"]),
                P.MenuItem("Start with Windows", self.toggle_startup, checked=lambda item: self.h["startup_entry"]() is not None),
                P.MenuItem("Check for updates", self.toggle_update_check, checked=lambda item: self.settings["update_check"]),
            )),
            P.Menu.SEPARATOR,
            P.MenuItem("Open log", lambda: os.startfile(self.h["log_path"]())),
            P.MenuItem("Uninstall SillyPad Bridge…", self.uninstall),
            P.MenuItem("Quit SillyPad Bridge", self.quit),
        )

    def player_order_items(self):
        """The Player order menu: each connected controller, with "Make player N" to swap places."""
        P = self.pystray
        server = self.bridge.server
        entries = player_order_entries(server.players() if server is not None else [])
        if not entries:
            return [P.MenuItem("Nobody connected yet", None, enabled=False)]
        def swap(a, b):
            return lambda: server.swap_players(a, b)
        return [P.MenuItem(label, P.Menu(*[P.MenuItem(text, swap(a, b)) for text, a, b in moves])) for label, moves in entries]

    def status_text(self):
        st, text = self.bridge.status()
        return text

    def set_default_pad(self, key):
        if key not in PAD_TYPES:
            return
        self.settings.set("pad_type", key)
        if self.rules.active_exe is None:
            self.bridge.set_pad_type(key)

    def toggle_rumble(self):
        self.settings.set("rumble", not self.settings["rumble"])
        self.bridge.rumble_on = self.settings["rumble"]

    def toggle_update_check(self):
        self.settings.set("update_check", not self.settings["update_check"])

    def open_update(self):
        if self.update:
            import webbrowser
            webbrowser.open(self.update[1])

    def update_loop(self):
        """Once a day: is there a newer SillyPad on GitHub? (Only the version number is fetched.)"""
        import sillypad_net as net
        time.sleep(60)
        while True:
            if self.settings["update_check"]:
                rel = latest_release()
                if rel and newer_than(rel[0], net.VERSION) and (self.update is None or self.update[0] != rel[0]):
                    self.update = rel
                    self.notify(f"SillyPad {rel[0]} is available. Right-click the SillyPad icon → Get update.")
                    try:
                        self.icon.update_menu()
                    except Exception:  # noqa: BLE001
                        pass
            time.sleep(24 * 3600)

    def toggle_startup(self):
        self.h["set_startup"](self.h["startup_entry"]() is None)

    def uninstall(self):
        import ctypes
        if ctypes.windll.user32.MessageBoxW(None, "Remove SillyPad Bridge from this PC?\n\nIt stops, won't start with Windows any more, "
                                            "and its folder and Start menu entry are deleted.", "SillyPad Bridge", 0x4 | 0x30 | 0x40000) != 6:
            return
        import subprocess
        subprocess.Popen([sys.executable, "--uninstall"] if getattr(sys, "frozen", False) else [sys.executable, sys.argv[0], "--uninstall"],
                         close_fds=True, creationflags=0x00000008)
        self.quit()

    # --- a new phone: asked in the panel (Allow / Not now) ---
    def ask_approval(self, phone_id, phone_name, timeout=120):
        """Called from the network thread. Shows the question in the panel and waits for the answer."""
        if self.panel is None:
            return self.h["approve_fallback"](phone_id, phone_name)
        self._answered.clear(); self._answer = False
        self.pending = phone_name
        self.notify(f"\"{phone_name}\" wants to connect: click the SillyPad icon to allow it.")
        self.panel.show()
        self._answered.wait(timeout)
        self.pending = None
        return bool(self._answer)

    def answer(self, ok):
        self._answer = ok
        self._answered.set()

    # --- the controller driver (ViGEmBus): installed from the popup in one click ---
    def driver_needed(self):
        if self.driver_state == "ok":
            self.driver_state = "missing"
        self.notify("Controllers need a driver: click the SillyPad icon, then Install.")

    def install_driver(self):
        if self.driver_state == "installing":
            return

        def work():
            import sillypad_install as inst
            self.driver_state = "installing"
            ok = inst.install_vigem(log=self.h["log"]) and inst.driver_works(log=self.h["log"])
            if not ok:
                if inst.driver_installed_needs_restart():
                    self.driver_state = "restart"
                    self.notify("Controller driver installed. Restart the PC to finish.")
                else:
                    self.driver_state = "failed"
                return
            self.driver_state = "ok"
            self.h["log"]("Controller driver installed: restarting the bridge so controllers work.")
            self.notify("Controller driver installed. SillyPad Bridge is restarting...")
            exe = sys.executable if getattr(sys, "frozen", False) else f'"{sys.executable}" "{os.path.abspath(sys.argv[0])}"'
            inst.relaunch_later(f'"{exe}" --background --welcome' if getattr(sys, "frozen", False) else f"{exe} --background --welcome")
            time.sleep(0.5)
            self.quit()
        threading.Thread(target=work, daemon=True).start()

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
                if st == "connected" and self.state is not None and self.worth_telling(text):
                    self.notify(text)
                elif st == "approve":
                    self.notify("A new phone wants to connect: answer the SillyPad Bridge question.")
                self.state = st
                self.icon.icon = make_icon(COLORS.get(st, COLORS["waiting"]))
            self.icon.title = ("SillyPad Bridge: " + text)[:127]
            self.check_phone_versions()
            time.sleep(1)

    def worth_telling(self, text, quiet=30 * 60):
        """Connected toasts: for a phone seen for the first time, or after a long quiet spell; never for
        every Wi-Fi blip (a phone dropping and rejoining in a minute is nothing to announce)."""
        server = self.bridge.server
        names = {n for n, _p, _v, _x in server.phones()} if server is not None else set()
        new = names - self.announced
        self.announced |= names
        now = time.time()
        tell = bool(new) or now - self.last_toast > quiet
        if tell:
            self.last_toast = now
        return tell

    def check_phone_versions(self):
        """Tell the user (once per phone) when a phone's SillyPad app is older than this bridge."""
        import sillypad_net as net
        server = self.bridge.server
        if server is None:
            return
        for name, _player, version, _extra in server.phones():
            if name not in self.told_outdated and phone_is_outdated(version, net.VERSION):
                self.told_outdated.add(name)
                self.notify(f"SillyPad on \"{name}\" is out of date (this PC has {net.VERSION}). "
                            "Update it from Google Play or the GitHub release page.")

    def notify(self, text):
        try:
            self.icon.notify(text, "SillyPad Bridge")
        except Exception:
            pass

    # --- small windows: on the panel's Tk thread when it's running, else their own ---
    def open_window(self, builder):
        if self.panel is not None and self.panel.root is not None:
            self.panel.call(builder, self.panel.root)
        else:
            threading.Thread(target=builder, daemon=True).start()

    @staticmethod
    def theme(win):
        """The small windows match the panel: dark, roomy, Segoe UI."""
        from tkinter import ttk
        bg, surf, hi, txt, acc = "#121418", "#1E2128", "#2C3039", "#E8EAF0", "#5A9CFF"
        win.configure(bg=bg, padx=6, pady=6)
        for opt, val in (("*Background", bg), ("*Foreground", txt), ("*Font", "{Segoe UI} 10"),
                         ("*Button.Background", hi), ("*Button.activeBackground", "#3A3F4A"), ("*Button.activeForeground", txt),
                         ("*Button.relief", "flat"), ("*Button.padX", 12), ("*Button.padY", 5), ("*Button.borderWidth", 0),
                         ("*Entry.Background", surf), ("*Entry.insertBackground", txt), ("*Entry.relief", "flat"),
                         ("*Listbox.Background", surf), ("*Listbox.selectBackground", acc), ("*Listbox.relief", "flat"),
                         ("*Listbox.highlightThickness", 0)):
            win.option_add(opt, val)
        st = ttk.Style(win)
        try:
            st.theme_use("clam")
        except Exception:  # noqa: BLE001
            pass
        st.configure("Treeview", background=surf, fieldbackground=surf, foreground=txt, rowheight=26, borderwidth=0)
        st.configure("Treeview.Heading", background=hi, foreground=txt, relief="flat")
        st.map("Treeview", background=[("selected", acc)], foreground=[("selected", "#0B1020")])
        st.configure("TCombobox", fieldbackground=surf, background=hi, foreground=txt, arrowcolor=txt)
        st.map("TCombobox", fieldbackground=[("readonly", surf)], foreground=[("readonly", txt)],
               selectbackground=[("readonly", surf)], selectforeground=[("readonly", txt)])
        for opt, val in (("*TCombobox*Listbox.background", surf), ("*TCombobox*Listbox.foreground", txt),
                         ("*TCombobox*Listbox.selectBackground", acc)):
            win.option_add(opt, val)

    def rules_window(self, parent=None):
        import tkinter as tk
        from tkinter import ttk
        win = tk.Toplevel(parent) if parent is not None else tk.Tk()
        self.theme(win)
        win.title("SillyPad Bridge: game rules")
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
        if parent is None:
            win.mainloop()

    def phones_window(self, parent=None):
        import tkinter as tk
        trust = self.bridge.trust
        win = tk.Toplevel(parent) if parent is not None else tk.Tk()
        self.theme(win)
        win.title("SillyPad Bridge: approved phones")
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

        # Updates: the GitHub sign-in this PC uses to fetch new builds for your devices (it stays on this PC)
        up = tk.LabelFrame(win, text="Updates for your devices", padx=8, pady=6)
        up.pack(padx=12, pady=(0, 12), fill="x")
        hub = getattr(self.bridge, "hub", None)
        tk.Label(up, justify="left", wraplength=420, text=(
            "Paste a GitHub token (read-only access to your SillyPad and game repos) and this PC will fetch new "
            "builds and offer them to your phone, handhelds and game over Wi-Fi. It never leaves this PC.")).pack(anchor="w")
        row = tk.Frame(up); row.pack(fill="x", pady=4)
        tok = tk.StringVar()
        tk.Entry(row, textvariable=tok, show="•", width=40).pack(side="left", fill="x", expand=True)
        status = tk.StringVar()

        def show_status():
            import sillypad_updates as updates
            have = ", ".join(f"{a} {v['version']}" for a, v in sorted(hub.have.items())) if hub and hub.have else "nothing yet"
            signed = "signed in" if updates.find_token(hub.settings_dir if hub else "") else "not signed in"
            status.set(f"GitHub: {signed}.  On hand: {have}.")

        def save():
            import threading
            import sillypad_updates as updates
            t = tok.get().strip()
            if not t or hub is None:
                return
            updates.save_token(hub.settings_dir, t)
            tok.set("")
            status.set("Saved. Checking GitHub now…")
            threading.Thread(target=lambda: (hub.refresh(), win.after(0, show_status)), daemon=True).start()

        tk.Button(row, text="Save", command=save).pack(side="left", padx=6)
        tk.Label(up, textvariable=status, fg="gray", wraplength=420, justify="left").pack(anchor="w")
        if hub is None:
            status.set("The update hub isn't running (see the log).")
        else:
            show_status()
        if parent is None:
            win.mainloop()

    # --- run ---
    def start_panel(self):
        try:
            import sillypad_panel
            self.panel = sillypad_panel.Panel(PanelModel(self)).start()
            if self.panel.root is None:
                self.panel = None
        except Exception as e:  # noqa: BLE001 - the menu still works without it
            self.h["log"](f"Panel unavailable ({e!r}); the right-click menu still works.")
            self.panel = None

    def run(self):
        import sillypad_install as inst
        import sillypad_net as net
        self.start_panel()
        try:
            inst.ControlServer(net.VERSION, on_show=lambda: self.panel and self.panel.show(),
                               on_quit=self.quit, on_padmap=self.bridge.padmap).start()
        except OSError as e:
            self.h["log"](f"Control port busy ({e}); a second launch can't find this bridge.")
        if self.welcome and self.panel:
            self.panel.show()
            self.notify("SillyPad Bridge is installed. It starts with Windows; click its icon any time.")
        self.watcher.start()
        threading.Thread(target=self.refresh_loop, daemon=True).start()
        threading.Thread(target=self.update_loop, daemon=True).start()
        self.icon.run()


class PanelModel:
    """What the panel shows and changes, from the tray app (see sillypad_panel.Panel)."""

    def __init__(self, app):
        import sillypad_net as net
        self.app = app
        self.version = net.VERSION

    def status(self):
        return self.app.bridge.status()

    def players(self):
        server = self.app.bridge.server
        return server.players() if server is not None else []

    def swap(self, a, b):
        server = self.app.bridge.server
        if server is not None:
            server.swap_players(a, b)

    def approving(self):
        return self.app.pending

    def driver(self):
        """The controller driver: "ok", "missing", "installing", "restart" or "failed"."""
        return self.app.driver_state

    def install_driver(self):
        self.app.install_driver()

    def sound(self, who, what):
        """A pet's voice (their real ones, from the phone app), only when Pet sounds is on. Never blocks."""
        if not self.app.settings["pet_sounds"] or sys.platform != "win32":
            return
        try:
            import winsound
            import sillypad_panel
            path = sillypad_panel.asset_path(os.path.join("sounds", f"{who}_{what}.wav"))
            if os.path.exists(path):
                winsound.PlaySound(path, winsound.SND_FILENAME | winsound.SND_ASYNC | winsound.SND_NODEFAULT)
        except Exception:  # noqa: BLE001 - no sound device: stay quiet
            pass

    def pc_name(self):
        server = self.app.bridge.server
        return server.name if server is not None else ""

    def devices(self):
        """[(name, version)] of connected phones that aren't a controller (keyboard & mouse only)."""
        server = self.app.bridge.server
        return [(n, v) for n, p, v, _x in server.phones() if not p] if server is not None else []

    def sharing(self):
        """[(phone name, window title)] being shown on a phone right now."""
        h = self.app.bridge.screens
        if h is None or not hasattr(h, "active"):
            return []
        trust = self.app.bridge.trust
        names = trust.data.get("phones", {}) if trust is not None else {}
        return [(names.get(pid, "a phone"), title) for pid, title in h.active()]

    def stop_sharing(self):
        h = self.app.bridge.screens
        if h is not None and hasattr(h, "stop_all"):
            h.stop_all()

    def answer(self, ok):
        self.app.answer(ok)

    def update(self):
        return self.app.update

    def get(self, key):
        if key == "startup":
            return self.app.h["startup_entry"]() is not None
        return self.app.settings[key]

    def set(self, key, value):
        a = self.app
        if key == "pad_type":
            a.set_default_pad(value)
        elif key == "rumble":
            if bool(value) != bool(a.settings["rumble"]):
                a.toggle_rumble()
        elif key in ("update_check", "pet_sounds"):
            a.settings.set(key, bool(value))
        elif key == "startup":
            a.h["set_startup"](bool(value))

    def open_rules(self, root):
        self.app.rules_window(root)

    def open_phones(self, root):
        self.app.phones_window(root)

    def open_log(self):
        os.startfile(self.app.h["log_path"]())

    def open_update(self):
        self.app.open_update()

    def quit(self):
        self.app.quit()

