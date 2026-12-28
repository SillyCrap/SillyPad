r"""
SillyPad Bridge (Windows) - optional helper for real in-game rumble.

Two ways the phone can connect
  Wi-Fi mode (works with every phone): SillyPad finds this PC on your network; the bridge
  creates the keyboard, mouse and Xbox controller. A new phone is approved once (pop-up).
  Bluetooth mode (phones that support it): the phone is a Bluetooth keyboard/mouse/gamepad
  and the bridge adds the Xbox controller + rumble on top.

What it does
  1. Finds the phone (SillyPad) over Wi-Fi or among your Bluetooth HID devices.
  2. Creates a virtual Xbox 360 controller (needs the free ViGEmBus driver) and
     mirrors the phone's gamepad into it, so every game sees a normal Xbox pad.
  3. When a game rumbles that Xbox pad, sends the rumble back to the phone,
     which glows and vibrates your controller.

Bonus: games that only support Xbox controllers now work without Steam.

Latency: the read loop blocks on the phone's input and forwards each report the
moment it arrives (no polling interval, no batching).

Starting with Windows
  Double-click SillyPadBridge.exe once: it installs itself for your user, adds itself to
  Windows startup and runs silently in the background from then on (every sign-in).
  Nothing to configure, no console window, only one copy ever runs.

Usage:  SillyPadBridge.exe              first run: install + start; afterwards: start (background)
        SillyPadBridge.exe --uninstall  remove from startup and stop it
        SillyPadBridge.exe --console    run in a console window with live output (troubleshooting)
        SillyPadBridge.exe --list       write all HID devices to the log (troubleshooting)
        SillyPadBridge.exe --no-rumble  don't send rumble to the phone
Log file: %LOCALAPPDATA%\SillyPad\bridge.log
"""
import argparse
import os
import shutil
import struct
import subprocess
import sys
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import sillypad_net as net  # noqa: E402  (shared Wi-Fi protocol)
import sillypad_install as inst  # noqa: E402  (install, update, one copy at a time, uninstall)
import sillypad_screen as screen  # noqa: E402  (second screen)

VENDOR_PAGE, VENDOR_USAGE = 0xFF00, 0x0001     # SillyPad's rumble collection
DESKTOP_PAGE, GAMEPAD_USAGE = 0x0001, 0x0005   # SillyPad's gamepad collection
ID_GAMEPAD, ID_RUMBLE = 3, 4

# XInput (XUSB) button bits
XB = dict(UP=0x0001, DOWN=0x0002, LEFT=0x0004, RIGHT=0x0008, START=0x0010, BACK=0x0020,
          L3=0x0040, R3=0x0080, LB=0x0100, RB=0x0200, GUIDE=0x0400, A=0x1000, B=0x2000, X=0x4000, Y=0x8000)

# SillyPad HID button bit -> XInput bit (see HidDescriptor.kt / Pad.BIT in the app)
HID_TO_XB = [XB["A"], XB["B"], XB["X"], XB["Y"], XB["LB"], XB["RB"], XB["BACK"], XB["START"],
             XB["L3"], XB["R3"], XB["GUIDE"]]

# Hat switch value (0=up, clockwise, 8=centered) -> d-pad bits
HAT_TO_XB = [XB["UP"], XB["UP"] | XB["RIGHT"], XB["RIGHT"], XB["DOWN"] | XB["RIGHT"], XB["DOWN"],
             XB["DOWN"] | XB["LEFT"], XB["LEFT"], XB["UP"] | XB["LEFT"], 0]


def parse_gamepad(report):
    """SillyPad gamepad input report (with or without leading report ID) -> XInput state dict.
    Returns None if this isn't a gamepad report."""
    data = bytes(report)
    if len(data) == 14 and data[0] == ID_GAMEPAD:
        data = data[1:]
    if len(data) != 13:
        return None
    buttons = data[0] | (data[1] << 8)
    hat = data[2] & 0x0F
    lx, ly, rx, ry = struct.unpack_from("<hhhh", data, 3)
    lt, rt = data[11], data[12]
    w = 0
    for bit, xb in enumerate(HID_TO_XB):
        if buttons & (1 << bit):
            w |= xb
    w |= HAT_TO_XB[hat] if hat < len(HAT_TO_XB) else 0
    flip = lambda v: max(-32768, min(32767, -v))   # Android: down = +Y, XInput: up = +Y
    return dict(buttons=w, lt=lt, rt=rt, lx=lx, ly=flip(ly), rx=rx, ry=flip(ry))


def rumble_report(large, small):
    """Output report the phone listens for: [report id, big motor, small motor]."""
    return [ID_RUMBLE, max(0, min(255, int(large))), max(0, min(255, int(small)))]



# ---------------------------------------------------------------------------------- logging & Windows integration

APP_NAME = "SillyPadBridge"
RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"


def app_dir():
    """Where the bridge installs itself (per user, no admin needed)."""
    base = os.environ.get("SILLYPAD_HOME") or os.path.join(
        os.environ.get("LOCALAPPDATA") or os.path.expanduser("~"), "SillyPad")
    os.makedirs(base, exist_ok=True)
    return base


_console = False


def log(msg):
    """Log to %LOCALAPPDATA%\\SillyPad\\bridge.log (and the console with --console). Keeps the file small."""
    line = time.strftime("%Y-%m-%d %H:%M:%S ") + msg
    if _console:
        print(line, flush=True)
    try:
        path = os.path.join(app_dir(), "bridge.log")
        if os.path.exists(path) and os.path.getsize(path) > 512 * 1024:
            os.replace(path, path + ".old")
        with open(path, "a", encoding="utf-8") as f:
            f.write(line + "\n")
    except OSError:
        pass


def message(text, title="SillyPad Bridge", error=False):
    """A Windows message box (the background exe has no console to print to)."""
    log(text)
    if sys.platform == "win32" and not _console:
        import ctypes
        ctypes.windll.user32.MessageBoxW(None, text, title, 0x10 if error else 0x40)
    else:
        print(text)


def exe_path():
    return sys.executable if getattr(sys, "frozen", False) else os.path.abspath(__file__)


def installed_path():
    return os.path.join(app_dir(), APP_NAME + (".exe" if getattr(sys, "frozen", False) else ".py"))


def startup_command(path):
    if getattr(sys, "frozen", False):
        return f'"{path}" --background'
    pyw = os.path.join(os.path.dirname(sys.executable), "pythonw.exe")   # no console when run as a script
    return f'"{pyw if os.path.exists(pyw) else sys.executable}" "{path}" --background'


def set_startup(enabled, run_name=APP_NAME):
    """Add/remove the bridge from Windows startup (current user's Run key)."""
    import winreg
    # CreateKeyEx opens the Run key, or creates it on a fresh account where it doesn't exist yet.
    with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE | winreg.KEY_QUERY_VALUE) as k:
        if enabled:
            winreg.SetValueEx(k, run_name, 0, winreg.REG_SZ, startup_command(installed_path()))
        else:
            try:
                winreg.DeleteValue(k, run_name)
            except FileNotFoundError:
                pass


def startup_entry(run_name=APP_NAME):
    import winreg
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY) as k:
            return winreg.QueryValueEx(k, run_name)[0]
    except FileNotFoundError:
        return None


# The app was called PhonePad before; remove that older bridge so it can't hold the network port.
LEGACY_NAME = "PhonePadBridge"


def remove_legacy_bridge():
    if sys.platform != "win32":
        return
    try:
        set_startup(False, run_name=LEGACY_NAME)
    except OSError:
        pass
    subprocess.run(["taskkill", "/F", "/IM", LEGACY_NAME + ".exe"],
                   stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)


def install_self():
    """Put this exe in the app folder (replacing any older one, even a running one), start it with Windows,
    give it a Start menu entry and an Uninstall in Settings → Apps. Returns the installed path, or None
    when the old file couldn't be replaced (then the user is told, rather than left with the old one)."""
    remove_legacy_bridge()
    src, dst = exe_path(), installed_path()
    if not inst.replace_file(src, dst, log=log):
        return None
    set_startup(True)
    register_extras(dst)
    return dst


def register_extras(exe):
    """Start menu entry + Settings → Apps entry, kept up to date with the running version."""
    if sys.platform != "win32" or not getattr(sys, "frozen", False):
        return
    try:
        inst.register_uninstall(exe, net.VERSION, app_dir())
    except OSError as e:
        log(f"Couldn't add the Apps list entry: {e}")
    try:
        if not os.path.exists(inst.start_menu_shortcut()):
            inst.make_shortcut(exe)
    except Exception as e:  # noqa: BLE001
        log(f"Couldn't add the Start menu entry: {e}")


def uninstall(quiet=False):
    """Everything goes: the running bridge, startup, the Start menu entry, the Apps entry, the folder."""
    if sys.platform == "win32":
        inst.stop_bridges(log=log)
        for name in (APP_NAME, LEGACY_NAME):
            try:
                set_startup(False, run_name=name)
            except OSError:
                pass
        inst.unregister_uninstall()
        try:
            os.remove(inst.start_menu_shortcut())
        except OSError:
            pass
    folder = app_dir()
    if not quiet:
        message("SillyPad Bridge has been removed from this PC.\n\n"
                "Your phone keeps the SillyPad app; reinstall the bridge any time from the SillyPad releases page.")
    if sys.platform == "win32":
        inst.remove_folder_after_exit(folder)


_mutex = None


def already_running(hold=True):
    """Single instance: a named mutex exists while one bridge is running.
    hold=True keeps the mutex (this process becomes the running bridge); hold=False only checks."""
    global _mutex
    if sys.platform != "win32":
        return False
    import ctypes
    k32 = ctypes.windll.kernel32
    h = k32.CreateMutexW(None, False, "Local\\SillyPadBridgeSingleInstance")
    exists = k32.GetLastError() == 183   # ERROR_ALREADY_EXISTS
    if hold and not exists:
        _mutex = h
    elif h:
        k32.CloseHandle(h)
    return exists


def stop_other_copies():
    """Every other bridge (any name, any version, even a Python one), waited for until it's gone."""
    if sys.platform == "win32":
        return inst.stop_bridges(log=log)
    return True


# ---------------------------------------------------------------------------------- device discovery

def find_sillypad(hid):
    """Return (gamepad_path, rumble_path) for the connected phone, or (None, None).
    Matches on SillyPad's unique vendor collection, then picks the gamepad collection
    of the same Bluetooth device (same VID/PID/serial)."""
    devs = hid.enumerate()
    for v in devs:
        if v["usage_page"] == VENDOR_PAGE and v["usage"] == VENDOR_USAGE:
            for g in devs:
                if (g["usage_page"] == DESKTOP_PAGE and g["usage"] == GAMEPAD_USAGE
                        and g["vendor_id"] == v["vendor_id"] and g["product_id"] == v["product_id"]
                        and g.get("serial_number") == v.get("serial_number")):
                    return g["path"], v["path"]
    return None, None


def list_devices(hid):
    for d in hid.enumerate():
        log(f'{d["vendor_id"]:04X}:{d["product_id"]:04X}  page={d["usage_page"]:04X} usage={d["usage"]:04X}  '
              f'{d.get("product_string") or ""!s:30}  {d["path"]!r}')


# ---------------------------------------------------------------------------------- bridge

# ---------------------------------------------------------------------------------- Windows keyboard & mouse

class WinInput:
    """Types keys and moves the mouse with SendInput (scan codes, so games see real key presses)."""

    KEYUP, EXTENDED, SCANCODE = 0x0002, 0x0001, 0x0008
    M_MOVE, M_WHEEL, M_HWHEEL, M_XDOWN, M_XUP = 0x0001, 0x0800, 0x1000, 0x0080, 0x0100
    BUTTONS = [(0x0002, 0x0004, 0), (0x0008, 0x0010, 0), (0x0020, 0x0040, 0), (0x0080, 0x0100, 1), (0x0080, 0x0100, 2)]

    def __init__(self):
        import ctypes
        from ctypes import wintypes
        ULONG_PTR = ctypes.c_size_t

        class MOUSEINPUT(ctypes.Structure):
            _fields_ = [("dx", wintypes.LONG), ("dy", wintypes.LONG), ("mouseData", wintypes.DWORD),
                        ("dwFlags", wintypes.DWORD), ("time", wintypes.DWORD), ("dwExtraInfo", ULONG_PTR)]

        class KEYBDINPUT(ctypes.Structure):
            _fields_ = [("wVk", wintypes.WORD), ("wScan", wintypes.WORD), ("dwFlags", wintypes.DWORD),
                        ("time", wintypes.DWORD), ("dwExtraInfo", ULONG_PTR)]

        class HARDWAREINPUT(ctypes.Structure):
            _fields_ = [("uMsg", wintypes.DWORD), ("wParamL", wintypes.WORD), ("wParamH", wintypes.WORD)]

        class _U(ctypes.Union):
            _fields_ = [("mi", MOUSEINPUT), ("ki", KEYBDINPUT), ("hi", HARDWAREINPUT)]

        class INPUT(ctypes.Structure):
            _fields_ = [("type", wintypes.DWORD), ("u", _U)]

        self.ctypes, self.INPUT = ctypes, INPUT
        self.send = ctypes.windll.user32.SendInput

    def _push(self, items):
        arr = (self.INPUT * len(items))(*items)
        self.send(len(items), arr, self.ctypes.sizeof(self.INPUT))

    def key(self, usage, down):
        i = self.INPUT(type=1)
        if usage == net.HID_PAUSE:
            i.u.ki.wVk, i.u.ki.dwFlags = 0x13, (0 if down else self.KEYUP)
        else:
            sc = net.HID_TO_SCAN.get(usage)
            if sc is None:
                return
            i.u.ki.wScan = sc[0]
            i.u.ki.dwFlags = self.SCANCODE | (self.EXTENDED if sc[1] else 0) | (0 if down else self.KEYUP)
        self._push([i])

    def button(self, index, down):
        if index >= len(self.BUTTONS):
            return
        dn, up, x = self.BUTTONS[index]
        i = self.INPUT(type=0)
        i.u.mi.dwFlags = dn if down else up
        if x:
            i.u.mi.dwFlags = self.M_XDOWN if down else self.M_XUP
            i.u.mi.mouseData = x
        self._push([i])

    def move(self, dx, dy):
        i = self.INPUT(type=0)
        i.u.mi.dx, i.u.mi.dy, i.u.mi.dwFlags = dx, dy, self.M_MOVE
        self._push([i])

    def wheel(self, v, h):
        items = []
        if v:
            i = self.INPUT(type=0); i.u.mi.dwFlags = self.M_WHEEL
            i.u.mi.mouseData = (v * 120) & 0xFFFFFFFF
            items.append(i)
        if h:
            i = self.INPUT(type=0); i.u.mi.dwFlags = self.M_HWHEEL
            i.u.mi.mouseData = (h * 120) & 0xFFFFFFFF
            items.append(i)
        if items:
            self._push(items)


def open_wasapi_loopback():
    """What the PC is playing, from the default speakers' loopback (Windows). Raises if unavailable."""
    import pyaudiowpatch as pyaudio
    p = pyaudio.PyAudio()
    try:
        wasapi = p.get_host_api_info_by_type(pyaudio.paWASAPI)
        spk = p.get_device_info_by_index(wasapi["defaultOutputDevice"])
        if not spk.get("isLoopbackDevice"):
            for lb in p.get_loopback_device_info_generator():
                if spk["name"] in lb["name"]:
                    spk = lb
                    break
            else:
                raise OSError(f"no loopback for {spk['name']}")
        rate = int(spk["defaultSampleRate"])
        channels = int(spk["maxInputChannels"]) or 2
        frames = rate // 100                                   # 10 ms per read
        stream = p.open(format=pyaudio.paInt16, channels=channels, rate=rate, input=True,
                        input_device_index=spk["index"], frames_per_buffer=frames)
    except Exception:
        p.terminate()
        raise

    def close():
        try:
            stream.stop_stream(); stream.close()
        finally:
            p.terminate()
    return (lambda: stream.read(frames, exception_on_overflow=False)), rate, channels, close



# ViGEm's target index is NOT its XInput user index. Only the explicit user
# index call is suitable for matching Godot Input.get_joy_info().
VIGEM_ERROR_NONE = 0x20000000


def xinput_user_index(pad, query=None):
    """Actual XInput user index (0..3) for a live VX360Gamepad, or None.

    vgamepad wraps this API but doesn't surface it as a pad method. Its
    _busp and _devicep are the pointers to the attached ViGEm client/target.
    An old/missing driver, a detached target or unknown result is unresolved.
    query is the native function, replaceable by an injected mock in tests.
    """
    import ctypes
    try:
        if query is None:
            from vgamepad.win.vigem_client import vigem_target_x360_get_user_index as query
        index = ctypes.c_ulong(0xFFFFFFFF)
        status = query(pad._busp, pad._devicep, ctypes.byref(index))
        if status == VIGEM_ERROR_NONE and 0 <= index.value <= 3:
            return int(index.value)
    except Exception:
        pass
    return None

def xinput_slots_full(query=None):
    """True only when all four real Windows XInput user slots are occupied.

    None means the API is unavailable or returned an unexpected status. Do
    not use target serial/order as an identity or probe on other platforms.
    """
    import ctypes
    try:
        if query is None:
            if sys.platform != "win32":
                return None
            for dll in ("xinput1_4.dll", "xinput9_1_0.dll"):
                try:
                    query = ctypes.WinDLL(dll, winmode=0x800).XInputGetState
                    query.argtypes = [ctypes.c_uint32, ctypes.c_void_p]
                    query.restype = ctypes.c_uint32
                    break
                except (OSError, AttributeError):
                    continue
            if query is None:
                return None
        # XINPUT_STATE is DWORD packet + XINPUT_GAMEPAD (12 bytes).
        state = (ctypes.c_uint32 * 4)()
        statuses = [query(index, ctypes.byref(state)) for index in range(4)]
        if all(status == 0 for status in statuses):
            return True
        if 1167 in statuses:  # ERROR_DEVICE_NOT_CONNECTED
            return False
    except Exception:
        pass
    return None


def xinput_capacity_error(error):
    # vgamepad raises RuntimeError with the named ViGEm error; never treat
    # BUS_NOT_FOUND / BUS_VERSION_MISMATCH as XInput exhaustion.
    return str(error) in ("Error: VIGEM_ERROR_NO_FREE_SLOT",
                          "Error: VIGEM_ERROR_XUSB_USERINDEX_OUT_OF_RANGE")


class Bridge:
    def __init__(self, hid, vg, rumble=True, inject=None):
        self.hid, self.vg, self.rumble_on = hid, vg, rumble   # hid / vg may be None (missing)
        self.inject = inject          # WinInput for Wi-Fi mode keyboard & mouse
        self.server = None            # net.NetServer when Wi-Fi mode is running
        self.pads = {}                # player -> virtual controller (each phone is its own player)
        self.join_suppress = {}         # held A / Start must be released after replug
        self.last_pad_states = {}      # most recent raw report; remember inherited join buttons
        self.auto_sticky = set()       # once migrated, never oscillate in this session
        self.auto_next_check = 0.
        self.auto_stop = threading.Event()
        self.auto_monitor = None
        self.pad_kinds = {}           # actual attached type, not the requested preference
        self.pad_retry_after = {}     # failed slots retry at most once per two seconds
        self.pad_lock = threading.Lock()
        self.rumble_dev = None
        self.lock = threading.Lock()
        self.last_rumble = {}         # player -> last (big, small) sent
        self.warned_no_vigem = False
        self.bass = None              # bass rumble: listens to the PC's audio while the phone wants it
        self.pad_type = "auto"        # Xbox while capacity is free, sticky DS4 at saturation
        self.bt_connected = False
        self.awaiting_approval = None # name of a phone waiting for the user's OK
        self.screens = None           # the second screen handler (who is watching which window)
        self.driver_missing = sys.platform == "win32" and vg is None   # no ViGEmBus: keyboard & mouse only
        self.on_no_driver = None      # the tray app: offer to install the driver
        self.phone_layouts = []       # the phone's layout names (Wi-Fi mode), for game rules
        self.laser = None             # the presenter's laser dot (made the first time a phone points)
        self.feed = None              # game casting (sillypad_cast): a player's view on their own device
        self.trust = None

    def _rumble_for(self, player):
        """ViGEm calls this (on its own thread) when a game rumbles that player's controller."""
        def on_rumble(client, target, large_motor, small_motor, led_number, user_data):
            if not self.rumble_on:
                return
            key = (large_motor, small_motor)
            if self.last_rumble.get(player) == key:
                return
            self.last_rumble[player] = key
            if player == 1:
                with self.lock:
                    if self.rumble_dev is not None:          # Bluetooth-mode phone
                        try:
                            self.rumble_dev.write(rumble_report(large_motor, small_motor))
                        except OSError:
                            pass
            if self.server is not None:
                self.server.send_rumble(large_motor, small_motor, player)   # that player's phone
        return on_rumble

    def _warn_no_controller(self, detail=""):
        """Tell the user once, without stopping input: the pop-up runs on its own thread."""
        if self.warned_no_vigem:
            return
        self.warned_no_vigem = True
        self.driver_missing = True
        if self.on_no_driver is not None:              # the taskbar popup offers to install it (one click)
            self.on_no_driver()
            return
        text = ("Keyboard and mouse work, but the controller needs the free ViGEmBus driver.\n\n"
                "Click the SillyPad icon by the clock, then Install controller driver."
                + (f"\n\n(details: {detail})" if detail else ""))
        threading.Thread(target=message, args=(text,), kwargs={"error": True}, daemon=True).start()

    def kind_for(self, player):
        """Preferred type; P5 cannot use XInput even if lower slots are sparse."""
        return "ds4" if self.pad_type == "ds4" or player >= 5 or (self.pad_type == "auto" and player in self.auto_sticky) else "x360"

    def actual_kind(self, player):
        return self.pad_kinds.get(player, self.kind_for(player))

    def padmap(self, query=None):
        """Read-only snapshot for games, matching actual Windows XInput IDs.

        A virtual target can stay plugged in after its owner leaves. The connected
        flag distinguishes neutral targets from phones/forwarded live clients.
        DS4 has no XInput user index and is intentionally absent.
        """
        # Take the network snapshot before acquiring pad_lock. On swap/rejoin
        # the next request will reflect the new owner; do not disclose names.
        owners = {1} if self.bt_connected else set()
        server = self.server
        if server is not None:
            owners.update(p for p, _name, _sub in server.players())
        rows = []
        with self.pad_lock:
            for slot, pad in sorted(self.pads.items()):
                if not 1 <= slot <= 4 or self.actual_kind(slot) != "x360":
                    continue
                index = xinput_user_index(pad, query)
                if index is not None:
                    rows.append(dict(slot=slot, kind="x360", xinput_index=index,
                                     connected=slot in owners))
        # A buggy or stale native result can duplicate an index. Neither
        # result is safe to claim, so omit all ambiguous matches.
        counts = {}
        for row in rows:
            ix = row["xinput_index"]
            counts[ix] = counts.get(ix, 0) + 1
        rows = [row for row in rows if counts[row["xinput_index"]] == 1]
        return dict(schema=1, platform="windows", pads=rows)


    def _create_pad(self, player, kind):
        pad = self.vg.VDS4Gamepad() if kind == "ds4" else self.vg.VX360Gamepad()
        pad.register_notification(callback_function=self._rumble_for(player))
        self.pads[player] = pad
        self.pad_kinds[player] = kind
        if self.pad_type == "auto" and kind == "ds4":
            self.auto_sticky.add(player)
        log(f"Player {player}: virtual " + ("DualShock 4" if kind == "ds4" else "Xbox 360") + " controller created.")

    def ensure_pad(self, player=1):
        """Attach only the requested logical slot (with pad_lock held).

        Numeric logical seats are assigned by the network, not by Windows'
        physical XInput index. Never create phantom P1-P4 targets to reach P5.
        """
        if not 1 <= player <= net.MAX_PLAYERS:
            return False
        if player in self.pads:
            return True
        if self.vg is None:
            self._warn_no_controller()
            return False
        now = time.monotonic()
        if now < self.pad_retry_after.get(player, 0.):
            return False
        kind = self.kind_for(player)
        try:
            if kind == "x360" and xinput_slots_full() is True:
                log(f"Player {player}: all four XInput slots are occupied; using DualShock 4.")
                kind = "ds4"
            try:
                self._create_pad(player, kind)
            except Exception as e:
                if kind != "x360" or not xinput_capacity_error(e):
                    raise
                log(f"Player {player}: Xbox slot unavailable; using DualShock 4.")
                self._create_pad(player, "ds4")
        except Exception as e:
            self.pad_retry_after[player] = time.monotonic() + 2.
            log(f"Couldn't create player {player}'s virtual controller: {e!r}")
            # Capacity is not a missing driver. Keep the installation prompt
            # for a genuinely absent/broken bus; don't latch every player off.
            if not xinput_capacity_error(e):
                self._warn_no_controller(repr(e))
            return False
        self.pad_retry_after.pop(player, None)
        self.driver_missing = False
        return True

    def _write_pad(self, pad, kind, s):
        r = pad.report
        if kind == "ds4":
            from sillypad_tray import xinput_to_ds4
            d = xinput_to_ds4(s)
            to_c = lambda v: v - 256 if v > 127 else v
            r.wButtons, r.bSpecial = d["buttons"], d["special"]
            r.bThumbLX, r.bThumbLY, r.bThumbRX, r.bThumbRY = (to_c(d[k]) for k in ("lx", "ly", "rx", "ry"))
            r.bTriggerL, r.bTriggerR = to_c(d["lt"]), to_c(d["rt"])
        else:
            r.wButtons = s["buttons"]
            r.bLeftTrigger, r.bRightTrigger = s["lt"], s["rt"]
            r.sThumbLX, r.sThumbLY, r.sThumbRX, r.sThumbRY = s["lx"], s["ly"], s["rx"], s["ry"]
        pad.update()

    def apply(self, s, player=1):
        if not 1 <= player <= net.MAX_PLAYERS:
            return
        with self.pad_lock:
            self.last_pad_states[player] = dict(s)
            if not self.ensure_pad(player):
                return
            # A/Start are join edges in Grand Adventures. Inherited presses
            # aren't new intent after a native controller identity changes.
            held = self.join_suppress.get(player, 0) & s["buttons"]
            if held:
                self.join_suppress[player] = held
                s = dict(s, buttons=s["buttons"] & ~held)
            else:
                self.join_suppress.pop(player, None)
            self._write_pad(self.pads[player], self.actual_kind(player), s)

    def maintain_auto(self, now=None):
        """When real XInput fills, free ONE slot using only our own target.

        Sticky DS4 avoids repeated reconnections when devices come and go.
        The new target must attach and accept a report before we release the
        old one; an unsuccessful migration leaves the existing controller intact.
        """
        now = time.monotonic() if now is None else now
        with self.pad_lock:
            if self.pad_type != "auto" or now < self.auto_next_check:
                return False
            self.auto_next_check = now + 1.
            candidates = [p for p in self.pads if self.actual_kind(p) == "x360"]
            if not candidates or xinput_slots_full() is not True:
                return False
            # Prefer an idle/reserved target and then the highest logical slot.
            player = max(candidates, key=lambda p: (p not in self.last_pad_states, p))
            old = self.pads[player]
            new = None
            try:
                new = self.vg.VDS4Gamepad()
                new.register_notification(callback_function=self._rumble_for(player))
                neutral = dict(buttons=0,lt=0,rt=0,lx=0,ly=0,rx=0,ry=0)
                self._write_pad(new, "ds4", neutral)
                # Verify the replacement while neutral, then neutralize the
                # old controller. Never emit a live report before old detach.
                old.reset(); old.update()
            except Exception as e:
                if new is not None:
                    try:
                        new.reset(); new.update(); new.unregister_notification()
                    except Exception:
                        pass
                del new
                try:
                    if player in self.last_pad_states:
                        self._write_pad(old, "x360", self.last_pad_states[player])
                except Exception:
                    pass
                self.auto_next_check = now + 5.
                log(f"Auto: couldn't migrate player {player}; retaining Xbox target ({e!r}).")
                return False
            # Commit the logical mapping only after preflight succeeded.
            # Unregister and release the retired native target before any
            # active report can appear on the new native device.
            self.pads[player] = new
            self.pad_kinds[player] = "ds4"
            self.auto_sticky.add(player)
            self.last_rumble.pop(player, None)
            try:
                old.unregister_notification()
            except Exception:
                pass
            del old
            # Wait for a fresh phone report. A/Start that were already held
            # must be released individually before they can form join edges.
            held = self.last_pad_states.get(player, neutral)["buttons"] & (XB["A"] | XB["START"])
            if held:
                self.join_suppress[player] = held
            else:
                self.join_suppress.pop(player, None)
            log(f"Auto: moved player {player} to PlayStation, freeing one Xbox slot.")
            return True

    def start_auto_monitor(self):
        if self.auto_monitor is not None and self.auto_monitor.is_alive():
            return
        self.auto_stop.clear()
        def work():
            while not self.auto_stop.wait(1.):
                try:
                    self.maintain_auto()
                except Exception as e:
                    log(f"Auto controller monitor: {e!r}")
        self.auto_monitor = threading.Thread(target=work,daemon=True)
        self.auto_monitor.start()

    def set_pad_type(self, pad_type):
        """Change preference; only recreate a target if its effective kind changes."""
        if pad_type not in ("auto", "x360", "ds4") or pad_type == self.pad_type:
            return
        with self.pad_lock:
            players = sorted(set(self.pads) | set(self.pad_retry_after))
            self.pad_type = pad_type
            self.auto_sticky.clear()
            self.auto_next_check = 0.
            self.pad_retry_after.clear()
            self.warned_no_vigem = False
            # Keep existing live identities for slots whose actual target
            # already matches the new effective preference, including P5.
            replace = []
            for player in self.pads:
                desired = self.kind_for(player)
                actual = self.actual_kind(player)
                if desired != actual:
                    # Explicit Xbox can still be impossible if four XInput
                    # devices are occupied. Don't unplug a working DS4 in
                    # order to replace it with another DS4.
                    if desired == "x360" and xinput_slots_full() is True:
                        if pad_type == "auto":self.auto_sticky.add(player)
                        continue
                    replace.append(player)
            for player in replace:
                pad = self.pads.pop(player)
                self.pad_kinds.pop(player, None)
                self.last_rumble.pop(player, None)
                self.join_suppress.pop(player, None)
                try:
                    pad.reset(); pad.update()
                    pad.unregister_notification()
                except Exception:
                    pass
                del pad
            if replace:
                import gc
                gc.collect()
            for player in players:
                self.ensure_pad(player)
        log("Controller preference: " + self.controller_status())

    def controller_status(self):
        """Report preference and actual native targets, never claim a fallback is Xbox."""
        kinds = set(self.pad_kinds.copy().values())
        if self.pad_type == "auto":
            if kinds == {"ds4"}:return "Auto (PlayStation; protects Xbox slots)"
            if kinds == {"x360","ds4"}:return "Auto (Xbox + PlayStation)"
            return "Auto (Xbox while slots available)"
        if self.pad_type == "ds4":
            return "PlayStation DualShock 4"
        if kinds == {"ds4"}:
            return "Xbox preferred; PlayStation fallback"
        if kinds == {"ds4", "x360"}:
            return "Xbox + PlayStation fallback"
        return "Xbox 360"

    def switch_phone_layout(self, layout, program=""):
        if self.server is not None and self.server.connected:
            self.server.send_switch_layout(layout, program)

    def status(self):
        """(state, text) for the tray: state is 'waiting', 'approve' or 'connected'."""
        if self.awaiting_approval:
            return "approve", f"\"{self.awaiting_approval}\" is waiting for your OK"
        ctl = self.controller_status()
        if self.server is not None and self.server.connected:
            phones = self.server.phones()
            who = ", ".join(f"{name} (P{p})" if p else f"{name} (keyboard/mouse only)" for name, p, _, _ in phones)
            return "connected", f"Connected: {who} · {ctl}"
        if self.bt_connected:
            return "connected", f"Connected: phone (Bluetooth) · {ctl}"
        return "waiting", f"Waiting for the phone… · {ctl}"

    def neutral(self, player=None):
        """Let go of everything on one player's controller (or all). The controller stays plugged in,
        so a game doesn't lose track of the player while their phone reconnects."""
        with self.pad_lock:
            if player is None:
                self.pad_retry_after.clear()
                self.last_pad_states.clear()
                self.join_suppress.clear()
            else:
                self.pad_retry_after.pop(player, None)
                self.last_pad_states.pop(player, None)
                self.join_suppress.pop(player, None)
            for p, pad in self.pads.items():
                if player is None or p == player:
                    pad.reset()
                    pad.update()

    # --- Wi-Fi mode ---

    def on_net_events(self, events, player=1):
        """Input from a phone over Wi-Fi (player = that phone's controller slot): applied immediately."""
        for ev in events:
            kind = ev[0]
            if kind == "bass_wanted":
                if self.bass is not None:
                    self.bass.set_wanted(ev[1])
            elif kind == "layouts_clear":
                self.phone_layouts = []
            elif kind == "layout_name":
                self.phone_layouts = self.phone_layouts + [ev[1]]
            elif kind == "pad":
                s = parse_gamepad(ev[1])
                if s is not None:
                    self.apply(s, player)
            elif kind == "player_gone":
                self.neutral(player)
            elif kind == "pointer":                       # presenter: the laser dot over everything
                if self.laser is None:
                    import sillypad_laser
                    self.laser = sillypad_laser.LaserOverlay(log=log)
                self.laser.update(ev[1], ev[2], ev[3])
            elif self.inject is not None:
                if kind == "key":
                    self.inject.key(ev[1], ev[2])
                elif kind == "button":
                    self.inject.button(ev[1], ev[2])
                elif kind == "move":
                    self.inject.move(ev[1], ev[2])
                elif kind == "wheel":
                    self.inject.wheel(ev[1], ev[2])

    def on_cast(self, player, on):
        """The game sent player N's view to their device (or took it back): pre-pick it on that device's second
        screen and have the device switch to it (or back)."""
        import sillypad_cast as cast
        server, screens = self.server, self.screens
        if server is None:
            return
        dev = server.device_of(player)
        if dev is None:
            log(f"Game: player {player} has no phone or handheld connected to show their view on.")
            return
        if on:
            if screens is not None:
                screens.preselect(dev, f"game:{player}", cast.TITLE % player)
            server.send_switch_layout_to(player, "Second screen", "Grand Adventures")
        else:
            if screens is not None:
                screens.forget(dev, f"game:{player}")
            server.send_switch_layout_to(player, "")

    def start_wifi(self, approve):
        trust = self.trust = net.TrustStore(os.path.join(app_dir(), "phones.json"))
        name = os.environ.get("COMPUTERNAME") or __import__("socket").gethostname()

        def tracked_approve(phone_id, phone_name):
            self.awaiting_approval = phone_name            # tray turns amber while we wait
            try:
                return approve(phone_id, phone_name)
            finally:
                self.awaiting_approval = None
        for attempt in (1, 2):
            try:
                import sillypad_cast as cast
                if self.feed is None:
                    try:
                        self.feed = cast.GameFeed(log=log).start()   # a game hands a player's view to their device
                    except OSError as e:
                        log(f"Game casting unavailable ({e!r}).")
                base = screen.WinSource if sys.platform == "win32" else (lambda: None)
                on_screen = screen.screen_handler((lambda: cast.CastSource(self.feed, base())) if self.feed else base,
                                                  log=log) if (self.feed or sys.platform == "win32") else None
                if self.feed is not None:
                    self.feed.on_cast = self.on_cast
                self.screens = on_screen
                try:                                         # the update hub: new builds for our own devices
                    import sillypad_updates as updates
                    self.hub = updates.UpdateHub(os.path.join(app_dir(), "updates"), app_dir(), log=log).start()
                except Exception as e:  # noqa: BLE001
                    self.hub = None
                    log(f"Update hub unavailable ({e!r}).")
                self.server = net.NetServer(name, trust, self.on_net_events, tracked_approve, log=log,
                                            on_screen=on_screen, hub=self.hub).start()
                self.bass = net.BassCapture(open_wasapi_loopback,
                                            lambda lvl: self.server and self.server.send_bass(lvl), log=log)
                return
            except OSError as e:
                self.server = None
                if attempt == 1:
                    log(f"Wi-Fi port busy ({e}); stopping any older bridge and retrying...")
                    remove_legacy_bridge()          # the previously named bridge is the usual culprit
                    time.sleep(1.5)
                else:
                    log(f"Wi-Fi mode couldn't start ({e}).")
                    threading.Thread(target=message, daemon=True, kwargs={"error": True}, args=(
                        f"Another program is using SillyPad's network port ({net.PORT}), so Wi-Fi mode is off.\n\n"
                        "It's usually an older copy of the bridge. Restart your PC, or end it in Task Manager, "
                        "then start SillyPad Bridge again.",)).start()

    def run(self):
        log("SillyPad Bridge - waiting for the phone (open SillyPad and connect it to this PC)...")
        while True:
            if self.hid is None:                 # no Bluetooth support library: Wi-Fi only
                time.sleep(3600)
                continue
            gpath, rpath = find_sillypad(self.hid)
            if not gpath:
                time.sleep(2)
                continue
            gdev = self.hid.device()
            try:
                gdev.open_path(gpath)
                rdev = self.hid.device()
                rdev.open_path(rpath)
            except OSError as e:
                log(f"Found SillyPad but couldn't open it ({e}); retrying...")
                time.sleep(2)
                continue
            with self.lock:
                self.rumble_dev = rdev
            with self.pad_lock:
                attached = self.ensure_pad(1)
            self.bt_connected = True
            log("Connected to SillyPad. " + (self.controller_status() if attached else "Virtual controller unavailable.")
                  + ("" if self.rumble_on else " (rumble off)"))
            try:
                gdev.set_nonblocking(False)
                while True:
                    data = gdev.read(64, 1000)   # blocks until the phone sends something
                    if not data:
                        continue                 # timeout: phone idle, keep waiting
                    s = parse_gamepad(data)
                    if s is not None:
                        self.apply(s)
            except OSError:
                log("Phone disconnected. Waiting for it to come back...")
            finally:
                self.bt_connected = False
                self.neutral(1)
                with self.lock:
                    self.rumble_dev = None
                    self.last_rumble.pop(1, None)
                for d in (gdev, rdev):
                    try:
                        d.close()
                    except Exception:
                        pass
            time.sleep(1)


def approve_phone(phone_id, phone_name):
    """Ask once whether a new phone may control this PC (Wi-Fi mode)."""
    if sys.platform != "win32":
        return True
    import ctypes
    flags = 0x4 | 0x20 | 0x40000 | 0x10000          # Yes/No, question icon, topmost, foreground
    answer = ctypes.windll.user32.MessageBoxW(
        None, f"\"{phone_name}\" wants to control this PC with SillyPad (keyboard, mouse and controller).\n\n"
              "Allow it? You'll only be asked once for this phone.", "SillyPad Bridge", flags)
    return answer == 6                               # IDYES


def _keep_running(bridge):
    """Bluetooth loop for the tray version: restarts on any unexpected error."""
    while True:
        try:
            bridge.run()
        except Exception as e:
            log(f"Unexpected error, restarting in 3 s: {e!r}")
            time.sleep(3)


def run_bridge(rumble, welcome=False):
    try:
        import hid  # pip package "hidapi": Bluetooth mode
    except Exception as e:
        log(f"Bluetooth mode unavailable ({e}); Wi-Fi mode still works.")
        hid = None
    try:
        import vgamepad as vg
    except Exception as e:  # ViGEmBus missing: keyboard & mouse still work over Wi-Fi
        log(f"ViGEmBus not available ({e}); virtual controllers are off until it's installed.")
        vg = None
    inject = WinInput() if sys.platform == "win32" else None

    if sys.platform == "win32" and not _console:
        # Taskbar icon on the main thread; the bridge runs in the background.
        try:
            import sillypad_tray as tray
            settings = tray.Settings(os.path.join(app_dir(), "settings.json"))
            b = Bridge(hid, vg, rumble=settings["rumble"] and rumble, inject=inject)
            b.pad_type = settings["pad_type"]
            ask = {"fn": approve_phone}                  # the panel asks once it's up; a pop-up until then
            b.start_wifi(lambda pid, name: ask["fn"](pid, name))
            threading.Thread(target=_keep_running, args=(b,), daemon=True).start()
            helpers = dict(log=log, log_path=lambda: os.path.join(app_dir(), "bridge.log"),
                           startup_entry=startup_entry, set_startup=set_startup, approve_fallback=approve_phone)
            app = tray.TrayApp(b, settings, helpers, welcome=welcome)
            ask["fn"] = app.ask_approval
            b.start_auto_monitor()
            try:
                app.run()
            finally:
                b.auto_stop.set()
            return
        except ImportError as e:
            log(f"Taskbar icon unavailable ({e}); running without it.")

    # Console mode may restart its Bridge loop. The control callback must
    # refer to whichever bridge is live, never a stale virtual target.
    current_bridge = [None]
    def console_padmap():
        bridge = current_bridge[0]
        return bridge.padmap() if bridge is not None else dict(schema=1, platform="windows", pads=[])
    try:                                             # a later launch can still find (and replace) this one
        inst.ControlServer(net.VERSION, on_show=lambda: None, on_quit=lambda: os._exit(0),
                           on_padmap=console_padmap if sys.platform == "win32" else None).start()
    except OSError:
        pass
    while True:   # never give up: any unexpected error just restarts the loop
        try:
            b = Bridge(hid, vg, rumble=rumble, inject=inject)
            if sys.platform == "win32":
                from sillypad_tray import Settings
                settings = Settings(os.path.join(app_dir(), "settings.json"))
                b.pad_type = settings["pad_type"]
                b.rumble_on = settings["rumble"] and rumble
            current_bridge[0] = b
            b.start_wifi(approve_phone)
            b.start_auto_monitor()
            b.run()
        except KeyboardInterrupt:
            return
        except Exception as e:
            current_bridge[0] = None
            log(f"Unexpected error, restarting in 3 s: {e!r}")
            time.sleep(3)
        finally:
            if "b" in locals():b.auto_stop.set()
            current_bridge[0] = None


def main():
    global _console
    screen.make_dpi_aware()          # before any window exists: real pixels for the second screen
    ap = argparse.ArgumentParser(description="SillyPad Bridge: Xbox controller + in-game rumble for SillyPad")
    ap.add_argument("--list", action="store_true", help="write HID devices to the log and exit")
    ap.add_argument("--no-rumble", action="store_true", help="don't send rumble to the phone")
    ap.add_argument("--console", action="store_true", help="show live output in a console window")
    ap.add_argument("--uninstall", action="store_true", help="remove from Windows startup and stop it")
    ap.add_argument("--background", action="store_true", help=argparse.SUPPRESS)   # used by the startup entry
    ap.add_argument("--welcome", action="store_true", help=argparse.SUPPRESS)      # just installed: open the panel
    ap.add_argument("--quiet", action="store_true", help=argparse.SUPPRESS)        # uninstall without a message
    ap.add_argument("--check-driver", action="store_true", help=argparse.SUPPRESS) # exit 0 if the controller driver works
    args = ap.parse_args()
    _console = args.console
    if args.console and sys.platform == "win32" and getattr(sys, "frozen", False):
        # The exe is built without a console (silent at startup); open one on request.
        import ctypes
        ctypes.windll.kernel32.AllocConsole()
        sys.stdout = open("CONOUT$", "w", buffering=1)

    if args.list:
        import hid
        list_devices(hid)
        message(f"Device list written to {os.path.join(app_dir(), 'bridge.log')}")
        return

    if args.uninstall:
        uninstall(quiet=args.quiet)
        return
    if args.check_driver:
        try:
            import vgamepad as vg
            vg.VX360Gamepad()
        except Exception:  # noqa: BLE001
            sys.exit(1)
        sys.exit(0)

    if sys.platform == "win32" and not args.console:
        running_installed = os.path.normcase(exe_path()) == os.path.normcase(installed_path())
        if not running_installed:
            # A downloaded copy: install (or update) it over whatever is there, start the installed copy, leave.
            if not stop_other_copies():
                message("An older SillyPad Bridge is still running and won't stop.\n\n"
                        "Restart your PC, then run this SillyPadBridge.exe again.", error=True)
                return
            dst = install_self()
            if dst is None:
                message("SillyPad Bridge couldn't replace the old copy in\n" + app_dir() + "\n\n"
                        "Restart your PC, then run this SillyPadBridge.exe again.", error=True)
                return
            subprocess.Popen(startup_command(dst) + " --welcome", shell=False, close_fds=True,
                             creationflags=0x00000008 | 0x00000200)   # detached, own process group
            return

    # The installed copy. Is a bridge running already? Same version: show its panel. Older: take over.
    other = inst.running_version()
    if other is not None or already_running(hold=False):
        if inst.decide(net.VERSION, other) == "show":
            if not args.background:
                inst.ask_running("SHOW")
            log(f"SillyPad Bridge {other} is already running" + ("" if args.background else ": showing its panel"))
            return
        log(f"Replacing a running older bridge ({other or 'before 2.3.1'}) with {net.VERSION}")
        stop_other_copies()
        time.sleep(0.5)
    if already_running():
        log("Another SillyPad Bridge won't stop; exiting.")
        if not args.background:
            message("Another SillyPad Bridge is running and won't stop. Restart your PC and try again.", error=True)
        return
    inst.clean_old_copies(installed_path())
    register_extras(exe_path())
    log(f"SillyPad Bridge {net.VERSION} started.")
    run_bridge(rumble=not args.no_rumble, welcome=args.welcome)


if __name__ == "__main__":
    main()

