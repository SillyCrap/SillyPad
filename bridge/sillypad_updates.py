"""
SillyPad Bridge: the update hub. Your PC keeps the newest builds of everything SillyPad (the phone app, the
handheld app, The Grand Adventures game) and hands them to your own devices over the home Wi-Fi, so nothing
needs a public download link and nothing goes through Google Drive.

  - The Bridge signs in to GitHub with a token that stays on this PC (SILLYPAD_GITHUB_TOKEN, the GitHub CLI's
    login ("gh auth token"), or a token file in the Bridge's settings folder). It reads the newest release of
    each repo (the game's repo is private: that's what the token is for), and downloads the files it hands out.
  - A device asks over the Bridge's own connection, on its first line:  UPDATE 1 <device id> <app> <version>
    Only devices you've allowed (the same list as the controllers, and the same pop-up for a new one) get an
    answer:  HAVE <version> <size> <sha256>  (newer than theirs)  or  NONE.  They send GET and the file follows.
  - The token is never sent anywhere but to GitHub.

Apps: handheld-deck, handheld-win, phone, game-win, game-linux, game-android (see SOURCES).
"""
import hashlib
import json
import os
import shutil
import subprocess
import threading
import time
import urllib.request

API = "https://api.github.com"
# app -> (repo, the release file's name)
SOURCES = {
    "handheld-deck": ("SillyCrap/SillyPad", "SillyPadHandheld-SteamDeck.tar.gz"),
    "handheld-win": ("SillyCrap/SillyPad", "SillyPadHandheld.exe"),
    "phone": ("SillyCrap/SillyPad", "SillyPad.apk"),
    "game-win": ("SillyCrap/SillyCrap-GrandAdventures", "GrandAdventures-Windows.zip"),
    "game-linux": ("SillyCrap/SillyCrap-GrandAdventures", "GrandAdventures-SteamDeck.tar.gz"),
    "game-android": ("SillyCrap/SillyCrap-GrandAdventures", "GrandAdventures.apk"),
}
CHECK_EVERY = 3 * 60 * 60          # seconds between looks at GitHub
CHUNK = 64 * 1024


def parse_version(tag):
    """'v2.4.1' / '2.4.1' -> (2, 4, 1); anything odd -> (0,)."""
    t = (tag or "").strip().lstrip("vV")
    try:
        return tuple(int(p) for p in t.split(".") if p != "")
    except ValueError:
        return (0,)


def find_token(settings_dir):
    """The GitHub token, from this PC only: the environment, a token file, or the GitHub CLI's login."""
    t = os.environ.get("SILLYPAD_GITHUB_TOKEN", "").strip()
    if t:
        return t
    path = os.path.join(settings_dir, "github_token.txt")
    try:
        with open(path, encoding="utf-8") as f:
            t = f.read().strip()
        if t:
            return t
    except OSError:
        pass
    gh = shutil.which("gh")
    if gh:
        try:
            r = subprocess.run([gh, "auth", "token"], capture_output=True, text=True, timeout=10)
            if r.returncode == 0 and r.stdout.strip():
                return r.stdout.strip()
        except (OSError, subprocess.SubprocessError):
            pass
    return None


def save_token(settings_dir, token):
    """Keep a token in the Bridge's settings folder (readable by this user only, where the OS allows)."""
    os.makedirs(settings_dir, exist_ok=True)
    path = os.path.join(settings_dir, "github_token.txt")
    with open(path, "w", encoding="utf-8") as f:
        f.write(token.strip())
    try:
        os.chmod(path, 0o600)
    except OSError:
        pass


def _http(url, token, accept="application/vnd.github+json", timeout=20):
    headers = {"User-Agent": "SillyPadBridge", "Accept": accept}
    if token:
        headers["Authorization"] = f"Bearer {token}"
    return urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=timeout)


class UpdateHub:
    """The builds this Bridge has on hand, kept fresh from GitHub in the background."""

    def __init__(self, cache_dir, settings_dir, log=print, fetch=None):
        self.cache_dir = cache_dir
        self.settings_dir = settings_dir
        self.log = log
        self.fetch = fetch                    # (tests) fetch(url, accept) -> bytes, instead of GitHub
        self.lock = threading.Lock()
        self.have = {}                        # app -> {"version", "path", "size", "sha256"}
        self.status = "idle"
        self._stop = threading.Event()
        os.makedirs(cache_dir, exist_ok=True)
        self._load()

    # ---- what's on hand
    def _index(self):
        return os.path.join(self.cache_dir, "index.json")

    def _load(self):
        try:
            with open(self._index(), encoding="utf-8") as f:
                have = json.load(f)
            self.have = {a: v for a, v in have.items() if os.path.exists(v.get("path", ""))}
        except (OSError, ValueError):
            self.have = {}

    def _save(self):
        with open(self._index(), "w", encoding="utf-8") as f:
            json.dump(self.have, f, indent=1)

    def offer(self, app, version):
        """What we'd give a device running [app] at [version]: {"version", "size", "sha256", "path"} or None."""
        with self.lock:
            h = self.have.get(app)
        if h and parse_version(h["version"]) > parse_version(version):
            return h
        return None

    # ---- keeping fresh
    def start(self):
        threading.Thread(target=self._loop, daemon=True).start()
        return self

    def stop(self):
        self._stop.set()

    def _loop(self):
        while not self._stop.is_set():
            self.refresh()
            self._stop.wait(CHECK_EVERY)

    def _get(self, url, token, accept="application/vnd.github+json"):
        if self.fetch:
            return self.fetch(url, accept)
        with _http(url, token, accept, timeout=120) as r:
            return r.read()

    def refresh(self):
        """Look at each repo's newest release; download any file that's newer than what we have."""
        token = find_token(self.settings_dir)
        if token is None and self.fetch is None:
            self.status = "no token"
            self.log("Updates: no GitHub sign-in on this PC yet (set one in the Bridge's settings).")
            return
        self.status = "checking"
        releases = {}
        for app, (repo, name) in SOURCES.items():
            try:
                if repo not in releases:
                    releases[repo] = json.loads(self._get(f"{API}/repos/{repo}/releases/latest", token).decode("utf-8"))
                rel = releases[repo]
            except Exception as e:  # noqa: BLE001 - offline, no releases yet, no access...
                self.log(f"Updates: couldn't read {repo}'s releases ({type(e).__name__}).")
                releases[repo] = {}
                continue
            tag = rel.get("tag_name")
            asset = next((a for a in rel.get("assets", []) if a.get("name") == name), None)
            if not tag or asset is None:
                continue
            with self.lock:
                cur = self.have.get(app)
            if cur and parse_version(cur["version"]) >= parse_version(tag):
                continue
            try:
                data = self._get(asset["url"], token, accept="application/octet-stream")
            except Exception as e:  # noqa: BLE001
                self.log(f"Updates: couldn't download {name} ({type(e).__name__}).")
                continue
            path = os.path.join(self.cache_dir, f"{app}-{tag.lstrip('vV')}-{name}")
            tmp = path + ".part"
            with open(tmp, "wb") as f:
                f.write(data)
            os.replace(tmp, path)
            entry = {"version": tag.lstrip("vV"), "path": path, "size": len(data),
                     "sha256": hashlib.sha256(data).hexdigest()}
            with self.lock:
                old = self.have.get(app)
                self.have[app] = entry
                self._save()
            if old and old.get("path") != path:
                try:
                    os.remove(old["path"])
                except OSError:
                    pass
            self.log(f"Updates: {app} {entry['version']} ready to hand out.")
        self.status = "ready"


def serve(sock, line, hub, trusted, ask, log=print):
    """A device's update connection (its first line [line]: 'UPDATE 1 <device id> <app> <version>').
    [trusted](id) says if it's one of ours; [ask](id, name) puts up the allow pop-up for a new one."""
    parts = line.strip().split(" ")
    if len(parts) < 5 or parts[1] != "1":
        sock.sendall(b"DENIED bad request\n")
        return
    dev, app, version = parts[2][:64], parts[3][:32], parts[4][:32]
    if not trusted(dev):
        sock.sendall(b"WAIT\n")
        if not ask(dev, f"{app} update"):
            sock.sendall(b"DENIED not allowed\n")
            return
    if hub is None:
        sock.sendall(b"NONE\n")
        return
    h = hub.offer(app, version)
    if h is None:
        sock.sendall(b"NONE\n")
        return
    sock.sendall(f"HAVE {h['version']} {h['size']} {h['sha256']}\n".encode())
    sock.settimeout(30)
    try:
        want = b""
        while not want.endswith(b"\n") and len(want) < 64:
            b = sock.recv(64)
            if not b:
                return
            want += b
    except OSError:
        return
    if want.strip() != b"GET":
        return
    log(f"Updates: sending {app} {h['version']} to a device.")
    with open(h["path"], "rb") as f:
        while True:
            b = f.read(CHUNK)
            if not b:
                break
            sock.sendall(b)


def fetch_from_bridge(host, port, dev_id, app, version, timeout=10, progress=None):
    """A device's side: ask the Bridge at [host]:[port] for a newer [app] than [version].
    Returns (version, bytes) if it had one (checked against its sha256), or (None, None)."""
    import socket
    s = socket.create_connection((host, port), timeout=timeout)
    try:
        s.sendall(f"UPDATE 1 {dev_id} {app} {version}\n".encode())
        f = s.makefile("rb")
        line = f.readline().decode("utf-8", "replace").strip()
        if line == "WAIT":                       # (a new device: the Bridge is asking whether to allow it)
            s.settimeout(120)
            line = f.readline().decode("utf-8", "replace").strip()
        if not line.startswith("HAVE "):
            return None, None
        _, ver, size, digest = line.split(" ")
        size = int(size)
        s.sendall(b"GET\n")
        s.settimeout(60)
        data = bytearray()
        while len(data) < size:
            chunk = f.read(min(CHUNK, size - len(data)))
            if not chunk:
                break
            data += chunk
            if progress:
                progress(len(data), size)
        if len(data) != size or hashlib.sha256(data).hexdigest() != digest:
            raise IOError("the download from the Bridge didn't arrive whole")
        return ver, bytes(data)
    finally:
        s.close()
