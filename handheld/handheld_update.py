"""
SillyPad Handheld: the Update button. First asks your own SillyPad Bridge (on your PC, over the home Wi-Fi: it
keeps the newest builds, see bridge/sillypad_updates.py); failing that, looks at the newest SillyPad release
on GitHub. If there's a newer one it downloads the handheld's own download (SillyPadHandheld-SteamDeck.tar.gz
on the Deck, SillyPadHandheld.exe on Windows), swaps the program in place and starts it again.
"""
import io
import json
import os
import shutil
import sys
import tarfile
import tempfile
import threading
import urllib.request

import handheld_core as core

API = "https://api.github.com/repos/SillyCrap/SillyPad/releases/latest"
ASSET_DECK = "SillyPadHandheld-SteamDeck.tar.gz"
ASSET_WIN = "SillyPadHandheld.exe"


def parse_version(tag):
    """'v2.4.1' / '2.4.1' -> (2, 4, 1); anything odd -> (0,)."""
    t = (tag or "").strip().lstrip("vV")
    try:
        return tuple(int(p) for p in t.split(".") if p != "")
    except ValueError:
        return (0,)


def is_newer(tag, current=None):
    return parse_version(tag) > parse_version(current or core.VERSION)


def _get(url, timeout=15):
    req = urllib.request.Request(url, headers={"User-Agent": "SillyPadHandheld", "Accept": "application/octet-stream, application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read()


def latest(fetch=_get):
    """(tag, download url for this kind of handheld) of the newest release, or (None, None)."""
    info = json.loads(fetch(API, 8).decode("utf-8"))
    want = ASSET_WIN if sys.platform.startswith("win") else ASSET_DECK
    for a in info.get("assets", []):
        if a.get("name") == want:
            return info.get("tag_name"), a.get("browser_download_url")
    return info.get("tag_name"), None


# ---- from your own Bridge (see bridge/sillypad_updates.py: "UPDATE 1 <device id> <app> <version>")

def my_app():
    return "handheld-win" if sys.platform.startswith("win") else "handheld-deck"


def _bridge_ask(host, port, version, get=False, timeout=6):
    """Ask a Bridge for a newer handheld app: (version, size, sha256, bytes or None) or None."""
    import hashlib
    import socket
    s = socket.create_connection((host, port), timeout=timeout)
    try:
        s.sendall(f"UPDATE 1 {core.device_id()} {my_app()} {version}\n".encode())
        f = s.makefile("rb")
        line = f.readline().decode("utf-8", "replace").strip()
        if line == "WAIT":                         # a new device: the Bridge is asking whether to allow it
            s.settimeout(120)
            line = f.readline().decode("utf-8", "replace").strip()
        if not line.startswith("HAVE "):
            return None
        _, ver, size, digest = line.split(" ")
        if not get:
            return ver, int(size), digest, None
        s.sendall(b"GET\n")
        s.settimeout(60)
        data = f.read(int(size))
        if data is None or len(data) != int(size) or hashlib.sha256(data).hexdigest() != digest:
            raise IOError("the download from the Bridge didn't arrive whole")
        return ver, int(size), digest, data
    finally:
        s.close()


def from_bridges(version, discover=None):
    """The first Bridge on the network that has a newer handheld app: (host, port, version) or None."""
    for host, port, _bid, _name in (discover or core.discover)(1.0):
        try:
            r = _bridge_ask(host, port, version)
        except OSError:
            continue
        if r:
            return host, port, r[0]
    return None


def installed_program():
    """The program file to replace: the ready-made one we're running (PyInstaller), or None (running from source)."""
    if getattr(sys, "frozen", False):
        return sys.executable
    return None


def swap_in_deck(tar_bytes, program):
    """Unpack the Deck download and put its program where [program] is (safe while it's running)."""
    with tarfile.open(fileobj=io.BytesIO(tar_bytes), mode="r:gz") as tf:
        member = next((m for m in tf.getmembers() if m.isfile() and os.path.basename(m.name) == "SillyPadHandheld"), None)
        if member is None:
            raise RuntimeError("the download has no SillyPadHandheld program in it")
        data = tf.extractfile(member).read()
        extras = {os.path.basename(m.name): tf.extractfile(m).read() for m in tf.getmembers()
                  if m.isfile() and os.path.basename(m.name) in ("install_steamdeck.sh", "icon.png")}
    folder = os.path.dirname(program)
    fd, tmp = tempfile.mkstemp(dir=folder, prefix=".update-")
    with os.fdopen(fd, "wb") as f:
        f.write(data)
    os.chmod(tmp, 0o755)
    os.replace(tmp, program)                       # the running copy keeps going; the next start is the new one
    for name, b in extras.items():
        with open(os.path.join(folder, name), "wb") as f:
            f.write(b)


def swap_in_windows(exe_bytes, program):
    """Windows won't overwrite a running .exe, but it will rename one: move ours aside, put the new one in place."""
    old = program + ".old"
    try:
        if os.path.exists(old):
            os.remove(old)
    except OSError:
        pass
    os.replace(program, old)
    with open(program, "wb") as f:
        f.write(exe_bytes)


class Updater:
    """Checks in the background; update() downloads and swaps; then restart() starts the new copy."""

    def __init__(self, on_change=None, fetch=_get, discover=None):
        self.fetch = fetch
        self.discover = discover
        self.bridge = None                  # (host, port) of a Bridge that has the update
        self.on_change = on_change or (lambda: None)
        self.state = "idle"                 # idle, checking, current, available, downloading, ready, failed, source
        self.tag = None
        self.url = None
        self.note = ""

    def _set(self, state, note=""):
        self.state, self.note = state, note
        self.on_change()

    def check(self):
        threading.Thread(target=self._check, daemon=True).start()

    def _check(self):
        self._set("checking", "Checking for updates…")
        try:                                        # your own Bridge first: no internet needed, nothing public
            b = from_bridges(core.VERSION, self.discover)
        except Exception:  # noqa: BLE001
            b = None
        if b:
            self.bridge = (b[0], b[1]); self.tag = b[2]; self.url = None
            self._set("available", f"Update available from your PC: {self.tag} (you have {core.VERSION})")
            return
        self.bridge = None
        try:
            self.tag, self.url = latest(self.fetch)
        except Exception as e:  # noqa: BLE001 - offline, GitHub busy...
            self._set("failed", f"Couldn't check for updates ({type(e).__name__}). Is the handheld online?")
            return
        if self.tag and is_newer(self.tag) and self.url:
            self._set("available", f"Update available: {self.tag} (you have {core.VERSION})")
        else:
            self._set("current", f"Up to date ({core.VERSION})")

    def update(self):
        threading.Thread(target=self._update, daemon=True).start()

    def _update(self):
        program = installed_program()
        if program is None:
            self._set("source", "Running from source: download the new release and run the installer.")
            return
        if not self.url and not self.bridge:
            self._check()
            if not self.url and not self.bridge:
                return
        self._set("downloading", f"Downloading {self.tag}…")
        try:
            if self.bridge:
                r = _bridge_ask(self.bridge[0], self.bridge[1], core.VERSION, get=True, timeout=10)
                if r is None:
                    raise IOError("the Bridge doesn't have it any more")
                data = r[3]
            else:
                data = self.fetch(self.url, 120)
            if sys.platform.startswith("win"):
                swap_in_windows(data, program)
            else:
                swap_in_deck(data, program)
        except Exception as e:  # noqa: BLE001
            self._set("failed", f"Update failed: {e}")
            return
        self._set("ready", f"Updated to {self.tag}. Restarting…")

    def restart(self):
        program = installed_program()
        if program:
            args = [program] + sys.argv[1:]
            if sys.platform.startswith("win"):
                import subprocess
                subprocess.Popen(args, close_fds=True)
                os._exit(0)
            os.execv(program, args)
