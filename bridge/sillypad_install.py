"""
Installing, updating, finding and removing SillyPad Bridge on Windows: one copy, always the newest.

Running a downloaded SillyPadBridge.exe installs it to %LOCALAPPDATA%\\SillyPad and starts that copy.
Updating used to fail quietly when the old bridge was still running (Windows locks a running exe), so the
old version kept coming back. Now:

  * every older bridge is found, whatever it's called ("SillyPadBridge (1).exe", PhonePadBridge.exe, the
    Python script), stopped, and waited for;
  * a file that's still locked is renamed out of the way (Windows allows renaming a running exe), then the
    new one is copied in and checked;
  * the running bridge answers on a local control port: a second launch asks it for its version, and
    either shows its panel (same version) or replaces it (older, or too old to answer);
  * a Start menu entry opens it, and Windows' Apps list can uninstall it (startup, shortcut, folder, all).

The decisions are plain functions (tested on any OS in test_install.py); the Windows calls are thin.
"""
import hashlib
import json
import os
import socket
import subprocess
import sys
import time

CONTROL_PORT = 47809             # 127.0.0.1 only: "VERSION", "SHOW", "QUIT", "PADMAP"
UNINSTALL_KEY = r"Software\Microsoft\Windows\CurrentVersion\Uninstall\SillyPadBridge"
NO_WINDOW = 0x08000000


def version_tuple(v):
    out = []
    for part in str(v).lstrip("vV").split("."):
        digits = "".join(ch for ch in part if ch.isdigit())
        out.append(int(digits) if digits else 0)
    return tuple(out + [0] * (3 - len(out)))[:3]


def decide(mine, running):
    """A bridge is already running: what should a newly started one do?
    running = its version, or None when it didn't answer (a bridge from before 2.3.1 can't).
    'show' (it's this version or newer: open its panel and leave), or 'replace' (stop it, take over)."""
    if running is None:
        return "replace"
    return "show" if version_tuple(running) >= version_tuple(mine) else "replace"


def is_bridge_process(name, cmdline, exe_path=""):
    """Is this a SillyPad (or older PhonePad) bridge? By exe name, script name, or where it lives."""
    n = (name or "").lower()
    c = (cmdline or "").lower()
    p = (exe_path or "").lower()
    if n.endswith(".exe") and ("bridge" in n) and (n.startswith("sillypad") or n.startswith("phonepad")):
        return True                                       # SillyPadBridge.exe, "SillyPadBridge (1).exe", PhonePadBridge.exe
    if "sillypad_bridge" in c or "phonepad_bridge" in c:   # run as a Python script
        return True
    return ("\\sillypad\\" in p or "\\phonepad\\" in p) and "bridge" in n


def file_digest(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def replace_file(src, dst, log=print):
    """Copy src over dst even if dst is a running (locked) exe: move the old one aside first.
    Returns True when dst is now exactly src."""
    import shutil
    if os.path.normcase(os.path.abspath(src)) == os.path.normcase(os.path.abspath(dst)):
        return True
    want = file_digest(src)
    for attempt in range(3):
        try:
            if os.path.exists(dst):
                try:
                    os.replace(dst, dst + ".old")          # a running exe can be renamed, not overwritten
                except OSError:
                    aside = f"{dst}.old{int(time.time() * 1000)}"
                    os.replace(dst, aside)
            shutil.copy2(src, dst)
            if file_digest(dst) == want:
                return True
        except OSError as e:
            log(f"Couldn't replace {dst} (try {attempt + 1}): {e}")
        time.sleep(0.8)
    return False


def clean_old_copies(dst):
    """Delete the moved-aside old exes once nothing is using them."""
    folder, base = os.path.dirname(dst), os.path.basename(dst)
    try:
        for f in os.listdir(folder):
            if f.startswith(base + ".old"):
                try:
                    os.remove(os.path.join(folder, f))
                except OSError:
                    pass
    except OSError:
        pass


# ----------------------------------------------------------------------------- the control port

def ask_running(command, timeout=1.5):
    """Send a command to the running bridge. Its answer, or None if no bridge answers (or it's too old to)."""
    try:
        with socket.create_connection(("127.0.0.1", CONTROL_PORT), timeout=timeout) as s:
            s.sendall((command + "\n").encode())
            s.settimeout(timeout)
            data = b""
            while not data.endswith(b"\n"):
                chunk = s.recv(256)
                if not chunk:
                    break
                data += chunk
            return data.decode(errors="replace").strip() or None
    except OSError:
        return None


def running_version():
    ans = ask_running("VERSION")
    if ans and ans.startswith("SillyPadBridge "):
        return ans.split(" ", 1)[1]
    return None


class ControlServer:
    """Answers VERSION / SHOW / QUIT and optionally the read-only PADMAP on loopback."""

    def __init__(self, version, on_show, on_quit, port=CONTROL_PORT, on_padmap=None):
        self.version, self.on_show, self.on_quit, self.port = version, on_show, on_quit, port
        self.on_padmap = on_padmap
        self.sock = None

    def start(self):
        import threading
        s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        if sys.platform == "win32":
            s.setsockopt(socket.SOL_SOCKET, getattr(socket, "SO_EXCLUSIVEADDRUSE", -5), 1)
        else:   # a quick restart (the Deck's service) can take the port straight back; two still can't share it
            s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        s.bind(("127.0.0.1", self.port))
        s.listen(4)
        self.sock = s
        self.port = s.getsockname()[1]
        threading.Thread(target=self._loop, name="sillypad-control", daemon=True).start()
        return self

    def _loop(self):
        while True:
            try:
                c, _ = self.sock.accept()
            except OSError:
                return
            try:
                c.settimeout(2)
                # The request is a short line. TCP may split it across reads.
                request = bytearray()
                while len(request) < 64 and b"\n" not in request:
                    chunk = c.recv(64 - len(request))
                    if not chunk:
                        break
                    request.extend(chunk)
                    # Older callers may omit the newline on a complete command.
                    if request.strip().upper() in (b"VERSION", b"SHOW", b"QUIT", b"PADMAP"):
                        break
                line = request.decode(errors="replace").strip().upper()
                if line == "VERSION":
                    c.sendall(f"SillyPadBridge {self.version}\n".encode())
                elif line == "PADMAP" and self.on_padmap is not None:
                    # Only controller identity, not phone names/IDs, addresses,
                    # keystrokes or account details. Errors degrade to unsupported.
                    try:
                        result = self.on_padmap()
                        data = json.dumps(result, separators=(",", ":")).encode("utf-8")
                        c.sendall(data + b"\n")
                    except Exception:  # an unavailable driver cannot kill the control server
                        c.sendall(b"?\n")
                elif line == "SHOW":
                    c.sendall(b"OK\n"); self.on_show()
                elif line == "QUIT":
                    c.sendall(b"OK\n"); c.close(); self.on_quit(); return
                else:
                    c.sendall(b"?\n")
            except OSError:
                pass
            finally:
                try:
                    c.close()
                except OSError:
                    pass

    def stop(self):
        if self.sock:
            try:
                self.sock.shutdown(socket.SHUT_RDWR)       # wakes the waiting accept(), so the port is really free
            except OSError:
                pass
            try:
                self.sock.close()
            except OSError:
                pass


# ----------------------------------------------------------------------------- Windows

def _ps(script, timeout=20):
    r = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", script], capture_output=True,
                       text=True, timeout=timeout, creationflags=NO_WINDOW if sys.platform == "win32" else 0)
    return r.stdout


def is_linux_bridge(cmdline):
    """A Linux / Steam Deck bridge, by its command line (the service, or one started by hand)."""
    c = (cmdline or "").lower()
    return "sillypad_bridge_linux" in c or "phonepad_bridge_linux" in c


def find_bridges_linux(me=None, proc="/proc"):
    """[(pid, name, path)] of every Linux bridge process but this one (and the shell that started it)."""
    me = os.getpid() if me is None else me
    mine = {me, os.getppid()}
    out = []
    try:
        pids = [d for d in os.listdir(proc) if d.isdigit()]
    except OSError:
        return out
    for d in pids:
        pid = int(d)
        if pid in mine:
            continue
        try:
            with open(os.path.join(proc, d, "cmdline"), "rb") as f:
                cmd = f.read().replace(b"\0", b" ").decode(errors="replace").strip()
        except OSError:
            continue
        if is_linux_bridge(cmd):
            out.append((pid, cmd.split(" ")[0], cmd))
    return out


def stop_linux_bridges(log=print):
    """Stop every other Linux bridge (asking a 2.3.1+ one to leave first) and wait until they're gone."""
    import signal
    ask_running("QUIT", timeout=1.0)
    for sig in (signal.SIGTERM, signal.SIGKILL):
        found = find_bridges_linux()
        if not found:
            return True
        for pid, _name, cmd in found:
            log(f"Stopping an older bridge (process {pid}: {cmd[:80]})")
            try:
                os.kill(pid, sig)
            except OSError:
                pass
        for _ in range(25):
            time.sleep(0.2)
            if not find_bridges_linux():
                return True
    return not find_bridges_linux()


def find_bridges(me=None):
    """[(pid, name, path)] of every bridge process but this one (Windows)."""
    if sys.platform != "win32":
        return []
    me = os.getpid() if me is None else me
    mine = {me, os.getppid()}                              # the single-file exe's own launcher is its parent
    out = []
    try:
        text = _ps("Get-CimInstance Win32_Process | Where-Object { $_.Name -like '*bridge*' -or $_.CommandLine -like '*_bridge*' } "
                   "| ForEach-Object { \"$($_.ProcessId)`t$($_.Name)`t$($_.ExecutablePath)`t$($_.CommandLine)\" }")
    except (OSError, subprocess.SubprocessError):
        return out
    for line in text.splitlines():
        parts = line.split("\t")
        if len(parts) < 4 or not parts[0].strip().isdigit():
            continue
        pid, name, path, cmd = int(parts[0]), parts[1], parts[2], parts[3]
        if pid not in mine and is_bridge_process(name, cmd, path):
            out.append((pid, name, path))
    return out


def stop_bridges(log=print, elevate_if_needed=True):
    """Stop every other bridge and wait until they're gone. Asks Windows for permission (UAC) only if one
    was started as administrator and won't stop otherwise. True when none are left."""
    ask_running("QUIT", timeout=1.0)                    # a 2.3.1+ bridge leaves politely
    for attempt in range(3):
        found = find_bridges()
        if not found:
            return True
        for pid, name, _path in found:
            log(f"Stopping an older SillyPad Bridge ({name}, process {pid})")
            subprocess.run(["taskkill", "/F", "/PID", str(pid)], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                           check=False, creationflags=NO_WINDOW)
        for _ in range(25):
            time.sleep(0.2)
            if not find_bridges():
                return True
        if attempt == 1 and elevate_if_needed:          # still there: it runs as administrator
            import ctypes
            pids = " ".join(f"/PID {p}" for p, _, _ in find_bridges())
            if pids:
                log("An older bridge runs as administrator: asking Windows to stop it")
                ctypes.windll.shell32.ShellExecuteW(None, "runas", "taskkill", f"/F {pids}", None, 0)
                time.sleep(3)
    return not find_bridges()


def start_menu_shortcut():
    return os.path.join(os.environ.get("APPDATA", ""), r"Microsoft\Windows\Start Menu\Programs\SillyPad Bridge.lnk")


def make_shortcut(target, link=None):
    link = link or start_menu_shortcut()
    q = lambda s: s.replace("'", "''")          # noqa: E731
    _ps(f"$s=(New-Object -ComObject WScript.Shell).CreateShortcut('{q(link)}'); $s.TargetPath='{q(target)}'; "
        f"$s.WorkingDirectory='{q(os.path.dirname(target))}'; $s.Description='SillyPad Bridge: open its panel'; $s.Save()")


def register_uninstall(exe, version, folder):
    """List the bridge in Settings → Apps, with Uninstall."""
    import winreg
    with winreg.CreateKeyEx(winreg.HKEY_CURRENT_USER, UNINSTALL_KEY, 0, winreg.KEY_SET_VALUE) as k:
        for name, value in (("DisplayName", "SillyPad Bridge"), ("DisplayVersion", version), ("Publisher", "SillyPad"),
                            ("DisplayIcon", exe), ("InstallLocation", folder),
                            ("UninstallString", f'"{exe}" --uninstall'), ("QuietUninstallString", f'"{exe}" --uninstall --quiet'),
                            ("URLInfoAbout", "https://github.com/SillyCrap/SillyPad")):
            winreg.SetValueEx(k, name, 0, winreg.REG_SZ, value)
        winreg.SetValueEx(k, "NoModify", 0, winreg.REG_DWORD, 1)
        winreg.SetValueEx(k, "NoRepair", 0, winreg.REG_DWORD, 1)
        try:
            size = sum(os.path.getsize(os.path.join(folder, f)) for f in os.listdir(folder)) // 1024
            winreg.SetValueEx(k, "EstimatedSize", 0, winreg.REG_DWORD, size)
        except OSError:
            pass


def unregister_uninstall():
    import winreg
    try:
        winreg.DeleteKey(winreg.HKEY_CURRENT_USER, UNINSTALL_KEY)
    except OSError:
        pass


def remove_folder_after_exit(folder):
    """The running exe can't delete itself: a hidden cmd waits a moment, then removes the folder. It keeps trying
    for up to ~40 s: something (Windows Defender scanning the .exe, the exe still letting go) can hold a file for a
    while, and one try then left the folder behind for good."""
    subprocess.Popen(f'cmd /c ping 127.0.0.1 -n 3 >nul & for /l %i in (1,1,20) do '
                     f'@(if exist "{folder}" (rmdir /s /q "{folder}" 2>nul & ping 127.0.0.1 -n 3 >nul))', shell=True,
                     creationflags=NO_WINDOW | 0x00000008, close_fds=True)


# ----------------------------------------------------------------------------- the controller driver (ViGEmBus)

def vigem_installer():
    """The ViGEmBus installer that ships inside the vgamepad library (and so inside SillyPadBridge.exe), or None.
    Found without importing vgamepad: that import fails while the driver is missing."""
    import importlib.util
    arch = "x64" if sys.maxsize > 2 ** 32 else "x86"
    rel = os.path.join("vgamepad", "win", "vigem", "install", arch, f"ViGEmBusSetup_{arch}.msi")
    places = []
    if getattr(sys, "_MEIPASS", None):
        places.append(os.path.join(sys._MEIPASS, rel))
    try:
        spec = importlib.util.find_spec("vgamepad")
        if spec and spec.submodule_search_locations:
            places.append(os.path.join(os.path.dirname(list(spec.submodule_search_locations)[0]), rel))
    except (ImportError, ValueError):
        pass
    return next((p for p in places if os.path.exists(p)), None)


def install_vigem(log=print):
    """Run the ViGEmBus installer (Windows asks for permission: drivers need it). True when it installed."""
    msi = vigem_installer()
    if msi is None:
        log("The controller driver's installer isn't in this build.")
        return False
    q = lambda s: s.replace("'", "''")          # noqa: E731
    script = (f"$p = Start-Process msiexec -ArgumentList '/i \"{q(msi)}\" /passive /norestart' -Verb RunAs -Wait -PassThru; "
              "exit $p.ExitCode")
    try:
        r = subprocess.run(["powershell", "-NoProfile", "-NonInteractive", "-Command", script], capture_output=True, text=True,
                           timeout=600, creationflags=NO_WINDOW if sys.platform == "win32" else 0)
    except (OSError, subprocess.SubprocessError) as e:
        log(f"Controller driver install didn't run: {e}")
        return False
    ok = r.returncode in (0, 3010)                 # 3010: installed, a restart would finish it off
    log(f"Controller driver install: exit {r.returncode}" + ("" if ok else f" {r.stderr.strip()[:200]}"))
    return ok


last_driver_error = ""


def driver_installed_needs_restart():
    """The bus answered but a pad wouldn't plug in: the driver is there, Windows wants a restart to finish."""
    e = last_driver_error
    return bool(e) and "BUS_NOT_FOUND" not in e and "VIGEM_ERROR" in e


def driver_works(wait=45.0, log=None):
    """Can the controller driver be reached? Asked in a fresh process (a failed import sticks in this one), and
    again for a while: a just-installed driver takes a few seconds to start."""
    global last_driver_error
    code = "import vgamepad as v; v.VX360Gamepad()"
    exe = [sys.executable, "--check-driver"] if getattr(sys, "frozen", False) else [sys.executable, "-c", code]
    end = time.time() + wait
    last = ""
    while True:
        try:
            r = subprocess.run(exe, capture_output=True, text=True, timeout=60,
                               creationflags=NO_WINDOW if sys.platform == "win32" else 0)
            if r.returncode == 0:
                return True
            last = (r.stderr or r.stdout).strip().splitlines()[-1:] or [""]
            last = last[0]
        except (OSError, subprocess.SubprocessError) as e:
            last = repr(e)
        last_driver_error = last
        if time.time() >= end:
            if log:
                log(f"The controller driver isn't answering yet: {last[:200]}")
            return False
        time.sleep(3)


def relaunch_later(command, seconds=3):
    """Start [command] again a moment after this process has gone (the new bridge needs the old one's port)."""
    subprocess.Popen(f'cmd /c ping 127.0.0.1 -n {seconds + 1} >nul & start "" {command}', shell=True,
                     creationflags=NO_WINDOW | 0x00000008, close_fds=True)

