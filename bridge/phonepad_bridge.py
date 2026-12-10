r"""
PhonePad Bridge (Windows) - optional helper for real in-game rumble.

What it does
  1. Finds the phone (PhonePad) among your Bluetooth HID devices.
  2. Creates a virtual Xbox 360 controller (needs the free ViGEmBus driver) and
     mirrors the phone's gamepad into it, so every game sees a normal Xbox pad.
  3. When a game rumbles that Xbox pad, sends the rumble back to the phone,
     which glows and vibrates your controller.

Bonus: games that only support Xbox controllers now work without Steam.

Latency: the read loop blocks on the phone's input and forwards each report the
moment it arrives (no polling interval, no batching).

Starting with Windows
  Double-click PhonePadBridge.exe once: it installs itself for your user, adds itself to
  Windows startup and runs silently in the background from then on (every sign-in).
  Nothing to configure, no console window, only one copy ever runs.

Usage:  PhonePadBridge.exe              first run: install + start; afterwards: start (background)
        PhonePadBridge.exe --uninstall  remove from startup and stop it
        PhonePadBridge.exe --console    run in a console window with live output (troubleshooting)
        PhonePadBridge.exe --list       write all HID devices to the log (troubleshooting)
        PhonePadBridge.exe --no-rumble  don't send rumble to the phone
Log file: %LOCALAPPDATA%\PhonePad\bridge.log
"""
import argparse
import os
import shutil
import struct
import subprocess
import sys
import threading
import time

VENDOR_PAGE, VENDOR_USAGE = 0xFF00, 0x0001     # PhonePad's rumble collection
DESKTOP_PAGE, GAMEPAD_USAGE = 0x0001, 0x0005   # PhonePad's gamepad collection
ID_GAMEPAD, ID_RUMBLE = 3, 4

# XInput (XUSB) button bits
XB = dict(UP=0x0001, DOWN=0x0002, LEFT=0x0004, RIGHT=0x0008, START=0x0010, BACK=0x0020,
          L3=0x0040, R3=0x0080, LB=0x0100, RB=0x0200, GUIDE=0x0400, A=0x1000, B=0x2000, X=0x4000, Y=0x8000)

# PhonePad HID button bit -> XInput bit (see HidDescriptor.kt / Pad.BIT in the app)
HID_TO_XB = [XB["A"], XB["B"], XB["X"], XB["Y"], XB["LB"], XB["RB"], XB["BACK"], XB["START"],
             XB["L3"], XB["R3"], XB["GUIDE"]]

# Hat switch value (0=up, clockwise, 8=centered) -> d-pad bits
HAT_TO_XB = [XB["UP"], XB["UP"] | XB["RIGHT"], XB["RIGHT"], XB["DOWN"] | XB["RIGHT"], XB["DOWN"],
             XB["DOWN"] | XB["LEFT"], XB["LEFT"], XB["UP"] | XB["LEFT"], 0]


def parse_gamepad(report):
    """PhonePad gamepad input report (with or without leading report ID) -> XInput state dict.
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

APP_NAME = "PhonePadBridge"
RUN_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"


def app_dir():
    """Where the bridge installs itself (per user, no admin needed)."""
    base = os.environ.get("PHONEPAD_HOME") or os.path.join(
        os.environ.get("LOCALAPPDATA") or os.path.expanduser("~"), "PhonePad")
    os.makedirs(base, exist_ok=True)
    return base


_console = False


def log(msg):
    """Log to %LOCALAPPDATA%\\PhonePad\\bridge.log (and the console with --console). Keeps the file small."""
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


def message(text, title="PhonePad Bridge", error=False):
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
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_KEY, 0, winreg.KEY_SET_VALUE | winreg.KEY_QUERY_VALUE) as k:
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


def install_self():
    """Copy this exe into the app folder and register it to start with Windows."""
    src, dst = exe_path(), installed_path()
    if os.path.normcase(os.path.abspath(src)) != os.path.normcase(os.path.abspath(dst)):
        try:
            shutil.copy2(src, dst)
        except PermissionError:
            pass   # the installed copy is running right now; it's already there
    set_startup(True)
    return dst


_mutex = None


def already_running(hold=True):
    """Single instance: a named mutex exists while one bridge is running.
    hold=True keeps the mutex (this process becomes the running bridge); hold=False only checks."""
    global _mutex
    if sys.platform != "win32":
        return False
    import ctypes
    k32 = ctypes.windll.kernel32
    h = k32.CreateMutexW(None, False, "Local\\PhonePadBridgeSingleInstance")
    exists = k32.GetLastError() == 183   # ERROR_ALREADY_EXISTS
    if hold and not exists:
        _mutex = h
    elif h:
        k32.CloseHandle(h)
    return exists


def stop_other_copies():
    if sys.platform == "win32":
        subprocess.run(["taskkill", "/F", "/IM", APP_NAME + ".exe", "/FI", f"PID ne {os.getpid()}"],
                       stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=False)


# ---------------------------------------------------------------------------------- device discovery

def find_phonepad(hid):
    """Return (gamepad_path, rumble_path) for the connected phone, or (None, None).
    Matches on PhonePad's unique vendor collection, then picks the gamepad collection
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

class Bridge:
    def __init__(self, hid, vg, rumble=True):
        self.hid, self.vg, self.rumble_on = hid, vg, rumble
        self.pad = None
        self.rumble_dev = None
        self.lock = threading.Lock()
        self.last_rumble = None

    def _on_rumble(self, client, target, large_motor, small_motor, led_number, user_data):
        # Called by ViGEm on its own thread whenever a game changes the rumble.
        if not self.rumble_on:
            return
        key = (large_motor, small_motor)
        if key == self.last_rumble:
            return
        self.last_rumble = key
        with self.lock:
            if self.rumble_dev is not None:
                try:
                    self.rumble_dev.write(rumble_report(large_motor, small_motor))
                except OSError:
                    pass

    def ensure_pad(self):
        if self.pad is None:
            self.pad = self.vg.VX360Gamepad()
            self.pad.register_notification(callback_function=self._on_rumble)
            log("Virtual Xbox 360 controller created.")

    def apply(self, s):
        r = self.pad.report
        r.wButtons = s["buttons"]
        r.bLeftTrigger, r.bRightTrigger = s["lt"], s["rt"]
        r.sThumbLX, r.sThumbLY, r.sThumbRX, r.sThumbRY = s["lx"], s["ly"], s["rx"], s["ry"]
        self.pad.update()

    def neutral(self):
        if self.pad is not None:
            self.pad.reset()
            self.pad.update()

    def run(self):
        log("PhonePad Bridge - waiting for the phone (open PhonePad and connect it to this PC)...")
        while True:
            gpath, rpath = find_phonepad(self.hid)
            if not gpath:
                time.sleep(2)
                continue
            gdev = self.hid.device()
            try:
                gdev.open_path(gpath)
                rdev = self.hid.device()
                rdev.open_path(rpath)
            except OSError as e:
                log(f"Found PhonePad but couldn't open it ({e}); retrying...")
                time.sleep(2)
                continue
            with self.lock:
                self.rumble_dev = rdev
            self.ensure_pad()
            log("Connected to PhonePad. Games now see an Xbox controller."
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
                self.neutral()
                with self.lock:
                    self.rumble_dev = None
                    self.last_rumble = None
                for d in (gdev, rdev):
                    try:
                        d.close()
                    except Exception:
                        pass
            time.sleep(1)


def run_bridge(rumble):
    import hid  # pip package "hidapi"
    try:
        import vgamepad as vg
    except Exception as e:  # ViGEmBus missing or failed to load
        message("PhonePad Bridge can't create the Xbox controller because the ViGEmBus driver is missing.\n\n"
                "Install it from github.com/nefarius/ViGEmBus/releases, then restart your PC.\n\n"
                f"(details: {e})", error=True)
        sys.exit(1)
    while True:   # never give up: any unexpected error just restarts the loop
        try:
            Bridge(hid, vg, rumble=rumble).run()
        except KeyboardInterrupt:
            return
        except Exception as e:
            log(f"Unexpected error, restarting in 3 s: {e!r}")
            time.sleep(3)


def main():
    global _console
    ap = argparse.ArgumentParser(description="PhonePad Bridge: Xbox controller + in-game rumble for PhonePad")
    ap.add_argument("--list", action="store_true", help="write HID devices to the log and exit")
    ap.add_argument("--no-rumble", action="store_true", help="don't send rumble to the phone")
    ap.add_argument("--console", action="store_true", help="show live output in a console window")
    ap.add_argument("--uninstall", action="store_true", help="remove from Windows startup and stop it")
    ap.add_argument("--background", action="store_true", help=argparse.SUPPRESS)   # used by the startup entry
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
        if sys.platform == "win32":
            set_startup(False)
        stop_other_copies()
        message("PhonePad Bridge was removed from startup and stopped.\n"
                f"You can delete the folder {app_dir()} if you like.")
        return

    if sys.platform == "win32" and not args.console:
        first_run = startup_entry() is None
        running_installed = os.path.normcase(exe_path()) == os.path.normcase(installed_path())
        if first_run or not running_installed:
            # Double-clicked a downloaded copy: install (or update) it, start the installed copy, leave.
            stop_other_copies()                 # an older running copy would lock the file
            time.sleep(0.5)
            dst = install_self()
            subprocess.Popen(startup_command(dst), shell=False, close_fds=True,
                             creationflags=0x00000008 | 0x00000200)   # detached, own process group
            message("PhonePad Bridge is installed and running in the background.\n\n"
                    "It now starts automatically whenever you sign in to Windows; there's nothing else to do.\n"
                    "Connect PhonePad to this PC and games will see an Xbox controller.\n\n"
                    "To remove it later: run PhonePadBridge.exe --uninstall")
            return

    if already_running():
        if args.background:
            log("Another PhonePad Bridge is already running; exiting.")
        else:
            message("PhonePad Bridge is already running in the background.")
        return
    log("PhonePad Bridge started.")
    run_bridge(rumble=not args.no_rumble)


if __name__ == "__main__":
    main()
