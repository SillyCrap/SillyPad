#!/usr/bin/env python3
"""
SillyPad Bridge for Linux and Steam Deck (no extra packages needed).

What it does
  1. Finds the phone (SillyPad) among the Bluetooth HID devices.
  2. Creates a virtual Xbox 360 controller and mirrors the phone's gamepad into it,
     so Steam sees a real Xbox pad: Steam button, chords (Steam+A, Steam+X…), everything.
  3. Hides the phone's own generic gamepad from games, so there's no double input.
  4. When a game rumbles the Xbox pad, sends it back to the phone, which glows and
     vibrates the controller in your hands.

Latency: one select() loop that forwards each report the instant it arrives.

Needs root (or access to /dev/uinput and /dev/hidraw*). The installer sets it up as a
system service so it runs automatically, including in Steam Deck Gaming Mode.

Usage:  sudo python3 sillypad_bridge_linux.py          run
        sudo python3 sillypad_bridge_linux.py --list   show what it detects
"""
import argparse
import errno
import fcntl
import glob
import os
import select
import struct
import subprocess
import sys
import threading
import time

_here = os.path.dirname(os.path.abspath(__file__))
sys.path[:0] = [_here, os.path.dirname(_here)]   # installed: same folder; in the repo: bridge/
import sillypad_net as net  # noqa: E402  (shared Wi-Fi protocol; installed next to this file)
import sillypad_install as inst  # noqa: E402  (one bridge at a time: the version check and take-over)

# ----------------------------------------------------------------------------- kernel constants

def _IOC(direction, typ, nr, size):
    return (direction << 30) | (size << 16) | (ord(typ) << 8) | nr

def _IO(t, nr): return _IOC(0, t, nr, 0)
def _IOW(t, nr, size): return _IOC(1, t, nr, size)
def _IOWR(t, nr, size): return _IOC(3, t, nr, size)

EV_SYN, EV_KEY, EV_ABS, EV_FF, EV_UINPUT = 0x00, 0x01, 0x03, 0x15, 0x0101
SYN_REPORT = 0
UI_FF_UPLOAD, UI_FF_ERASE = 1, 2
FF_RUMBLE, FF_GAIN = 0x50, 0x60
BUS_USB = 0x03

# struct input_event {struct timeval; __u16 type; __u16 code; __s32 value}
EVENT_FMT = "llHHi"
EVENT_SIZE = struct.calcsize(EVENT_FMT)                 # 24 on 64-bit
# struct uinput_user_dev {char name[80]; struct input_id; __u32 ff_effects_max; __s32 abs*[64] x4}
USER_DEV_FMT = "80sHHHHI" + "64i" * 4
# struct ff_effect is 48 bytes on 64-bit (union is 8-byte aligned, starts at offset 16)
FF_EFFECT_SIZE = 48
FF_UPLOAD_SIZE = 8 + 2 * FF_EFFECT_SIZE                 # request_id, retval, effect, old
FF_ERASE_SIZE = 12                                      # request_id, retval, effect_id

UI_DEV_CREATE, UI_DEV_DESTROY = _IO("U", 1), _IO("U", 2)
UI_SET_EVBIT, UI_SET_KEYBIT = _IOW("U", 100, 4), _IOW("U", 101, 4)
UI_SET_ABSBIT, UI_SET_FFBIT = _IOW("U", 103, 4), _IOW("U", 107, 4)
UI_BEGIN_FF_UPLOAD, UI_END_FF_UPLOAD = _IOWR("U", 200, FF_UPLOAD_SIZE), _IOW("U", 201, FF_UPLOAD_SIZE)
UI_BEGIN_FF_ERASE, UI_END_FF_ERASE = _IOWR("U", 202, FF_ERASE_SIZE), _IOW("U", 203, FF_ERASE_SIZE)
EVIOCGRAB = _IOW("E", 0x90, 4)

# Xbox 360 controller as the Linux xpad driver presents it
BTN_A, BTN_B, BTN_X, BTN_Y = 0x130, 0x131, 0x133, 0x134
BTN_TL, BTN_TR, BTN_SELECT, BTN_START = 0x136, 0x137, 0x13A, 0x13B
BTN_MODE, BTN_THUMBL, BTN_THUMBR = 0x13C, 0x13D, 0x13E
ABS_X, ABS_Y, ABS_Z, ABS_RX, ABS_RY, ABS_RZ = 0x00, 0x01, 0x02, 0x03, 0x04, 0x05
ABS_HAT0X, ABS_HAT0Y = 0x10, 0x11

# SillyPad HID button bit -> Linux key (see HidDescriptor.kt / Pad.BIT in the app)
HID_BUTTONS = [BTN_A, BTN_B, BTN_X, BTN_Y, BTN_TL, BTN_TR, BTN_SELECT, BTN_START,
               BTN_THUMBL, BTN_THUMBR, BTN_MODE]
# Hat (0 = up, clockwise, 8 = centered) -> (x, y)
HAT = [(0, -1), (1, -1), (1, 0), (1, 1), (0, 1), (-1, 1), (-1, 0), (-1, -1), (0, 0)]

STICK = (-32768, 32767, 16, 128)    # min, max, fuzz, flat
TRIGGER = (0, 255, 0, 0)
DPAD = (-1, 1, 0, 0)
AXES = {ABS_X: STICK, ABS_Y: STICK, ABS_RX: STICK, ABS_RY: STICK,
        ABS_Z: TRIGGER, ABS_RZ: TRIGGER, ABS_HAT0X: DPAD, ABS_HAT0Y: DPAD}

ID_GAMEPAD, ID_RUMBLE = 3, 4
# SillyPad's rumble collection; it only exists on SillyPad, so it identifies the phone.
SILLYPAD_SIGNATURE = bytes([0x06, 0x00, 0xFF, 0x09, 0x01, 0xA1, 0x01, 0x85, ID_RUMBLE])


# ----------------------------------------------------------------------------- pure logic (tested)

def parse_gamepad(report):
    """SillyPad gamepad report (leading report ID 3) -> {(type, code): value}, or None."""
    data = bytes(report)
    if len(data) < 14 or data[0] != ID_GAMEPAD:
        return None
    buttons = data[1] | (data[2] << 8)
    hat = data[3] & 0x0F
    lx, ly, rx, ry = struct.unpack_from("<hhhh", data, 4)
    state = {(EV_KEY, key): 1 if buttons & (1 << bit) else 0 for bit, key in enumerate(HID_BUTTONS)}
    hx, hy = HAT[hat] if hat < len(HAT) else (0, 0)
    # Both Android and evdev use "down = positive" for Y, so sticks pass straight through.
    state.update({(EV_ABS, ABS_X): lx, (EV_ABS, ABS_Y): ly, (EV_ABS, ABS_RX): rx, (EV_ABS, ABS_RY): ry,
                  (EV_ABS, ABS_Z): data[12], (EV_ABS, ABS_RZ): data[13],
                  (EV_ABS, ABS_HAT0X): hx, (EV_ABS, ABS_HAT0Y): hy})
    return state


def neutral_state():
    s = {(EV_KEY, k): 0 for k in HID_BUTTONS}
    s.update({(EV_ABS, a): 0 for a in AXES})
    return s


def rumble_report(strong, weak):
    """Kernel rumble magnitudes (0-65535) -> SillyPad output report [4, big, small]."""
    return bytes([ID_RUMBLE, max(0, min(255, strong >> 8)), max(0, min(255, weak >> 8))])


def pack_events(events):
    return b"".join(struct.pack(EVENT_FMT, 0, 0, t, c, v) for t, c, v in events)


def user_dev_struct():
    absmax, absmin, absfuzz, absflat = [0] * 64, [0] * 64, [0] * 64, [0] * 64
    for code, (lo, hi, fuzz, flat) in AXES.items():
        absmin[code], absmax[code], absfuzz[code], absflat[code] = lo, hi, fuzz, flat
    # Microsoft's IDs: Steam and SDL recognise this as a genuine Xbox 360 pad.
    return struct.pack(USER_DEV_FMT, b"Microsoft X-Box 360 pad", BUS_USB, 0x045E, 0x028E, 0x0114, 16,
                       *absmax, *absmin, *absfuzz, *absflat)


def find_phone(sys_root="/sys/class/hidraw"):
    """Return (hidraw_dev_path, sysfs_dir) for the connected phone, or (None, None)."""
    for d in sorted(glob.glob(os.path.join(sys_root, "hidraw*"))):
        try:
            with open(os.path.join(d, "device", "report_descriptor"), "rb") as f:
                if SILLYPAD_SIGNATURE in f.read():
                    return "/dev/" + os.path.basename(d), d
        except OSError:
            continue
    return None, None


def phone_gamepad_event_nodes(sysfs_dir):
    """The phone's own evdev gamepad node(s): the input device(s) that report absolute axes."""
    nodes = []
    for inp in sorted(glob.glob(os.path.join(sysfs_dir, "device", "input", "input*"))):
        try:
            with open(os.path.join(inp, "capabilities", "abs")) as f:
                if f.read().strip() in ("", "0"):
                    continue          # keyboard or mouse part of the phone
        except OSError:
            continue
        nodes += ["/dev/input/" + os.path.basename(e) for e in sorted(glob.glob(os.path.join(inp, "event*")))]
    return nodes


# ----------------------------------------------------------------------------- virtual Xbox pad

class VirtualPad:
    """A uinput Xbox 360 controller with rumble support."""

    def __init__(self, on_rumble, ioctl=fcntl.ioctl, opener=None):
        self.ioctl = ioctl
        self.on_rumble = on_rumble          # called with (strong, weak) 0-65535, (0, 0) = stop
        self.effects = {}                   # effect id -> (strong, weak, length_ms)
        self.stop_at = None
        self.state = {}
        self.write_lock = threading.Lock()
        self.fd = (opener or (lambda: os.open("/dev/uinput", os.O_RDWR | os.O_NONBLOCK)))()
        for ev in (EV_KEY, EV_ABS, EV_FF):
            self.ioctl(self.fd, UI_SET_EVBIT, ev)
        for key in HID_BUTTONS:
            self.ioctl(self.fd, UI_SET_KEYBIT, key)
        for axis in AXES:
            self.ioctl(self.fd, UI_SET_ABSBIT, axis)
        for ff in (FF_RUMBLE, FF_GAIN):
            self.ioctl(self.fd, UI_SET_FFBIT, ff)
        os.write(self.fd, user_dev_struct())
        self.ioctl(self.fd, UI_DEV_CREATE)

    def apply(self, state):
        """Write only what changed, then one SYN: the game sees the whole update at once.
        Thread-safe: Bluetooth and Wi-Fi input may both arrive."""
        with self.write_lock:
            changes = [(t, c, v) for (t, c), v in state.items() if self.state.get((t, c)) != v]
            if not changes:
                return
            self.state.update(state)
            os.write(self.fd, pack_events(changes + [(EV_SYN, SYN_REPORT, 0)]))

    # --- rumble requests from games ---

    def handle_events(self):
        """Read requests games sent to the pad (effect uploads, play/stop)."""
        while True:
            try:
                buf = os.read(self.fd, EVENT_SIZE * 16)
            except BlockingIOError:
                return
            if not buf:
                return
            for off in range(0, len(buf) - EVENT_SIZE + 1, EVENT_SIZE):
                _, _, typ, code, value = struct.unpack_from(EVENT_FMT, buf, off)
                self.handle_event(typ, code, value)

    def handle_event(self, typ, code, value):
        if typ == EV_UINPUT and code == UI_FF_UPLOAD:
            req = bytearray(FF_UPLOAD_SIZE)
            struct.pack_into("I", req, 0, value)
            self.ioctl(self.fd, UI_BEGIN_FF_UPLOAD, req, True)
            eff_type, eff_id = struct.unpack_from("Hh", req, 8)
            length = struct.unpack_from("H", req, 8 + 10)[0]
            if eff_type == FF_RUMBLE:
                strong, weak = struct.unpack_from("HH", req, 8 + 16)
                self.effects[eff_id] = (strong, weak, length)
            struct.pack_into("i", req, 4, 0)                      # retval = success
            self.ioctl(self.fd, UI_END_FF_UPLOAD, req)
        elif typ == EV_UINPUT and code == UI_FF_ERASE:
            req = bytearray(FF_ERASE_SIZE)
            struct.pack_into("I", req, 0, value)
            self.ioctl(self.fd, UI_BEGIN_FF_ERASE, req, True)
            self.effects.pop(struct.unpack_from("I", req, 8)[0], None)
            struct.pack_into("i", req, 4, 0)
            self.ioctl(self.fd, UI_END_FF_ERASE, req)
        elif typ == EV_FF and code != FF_GAIN:
            eff = self.effects.get(code)
            if eff and value > 0:
                strong, weak, length = eff
                self.on_rumble(strong, weak)
                self.stop_at = time.monotonic() + length / 1000.0 if length else None
            else:
                self.on_rumble(0, 0)
                self.stop_at = None

    def tick(self):
        """Stop a timed rumble once its length has passed."""
        if self.stop_at is not None and time.monotonic() >= self.stop_at:
            self.stop_at = None
            self.on_rumble(0, 0)

    def close(self):
        try:
            self.ioctl(self.fd, UI_DEV_DESTROY)
        finally:
            os.close(self.fd)


# ----------------------------------------------------------------------------- virtual keyboard & mouse (Wi-Fi mode)

EV_REL = 0x02
REL_X, REL_Y, REL_HWHEEL, REL_WHEEL = 0x00, 0x01, 0x06, 0x08
MOUSE_BUTTONS = [0x110, 0x111, 0x112, 0x113, 0x114]     # BTN_LEFT, RIGHT, MIDDLE, SIDE, EXTRA


def keyboard_mouse_events(ev):
    """One decoded Wi-Fi event -> evdev events (without the SYN)."""
    kind = ev[0]
    if kind == "key":
        code = net.linux_keycode(ev[1])
        return [] if code is None else [(EV_KEY, code, 1 if ev[2] else 0)]
    if kind == "button":
        return [(EV_KEY, MOUSE_BUTTONS[ev[1]], 1 if ev[2] else 0)] if ev[1] < len(MOUSE_BUTTONS) else []
    if kind == "move":
        return [(EV_REL, REL_X, ev[1]), (EV_REL, REL_Y, ev[2])]
    if kind == "wheel":
        out = []
        if ev[1]:
            out.append((EV_REL, REL_WHEEL, ev[1]))
        if ev[2]:
            out.append((EV_REL, REL_HWHEEL, ev[2]))
        return out
    return []


class VirtualKeyboardMouse:
    """A uinput keyboard + mouse for input that arrives over Wi-Fi."""

    def __init__(self, ioctl=fcntl.ioctl, opener=None):
        self.ioctl = ioctl
        self.lock = threading.Lock()
        self.fd = (opener or (lambda: os.open("/dev/uinput", os.O_RDWR | os.O_NONBLOCK)))()
        for ev in (EV_KEY, EV_REL):
            self.ioctl(self.fd, UI_SET_EVBIT, ev)
        codes = {net.linux_keycode(u) for u in list(net.HID_TO_SCAN) + [net.HID_PAUSE] + list(range(0x68, 0x74))}
        for code in sorted(c for c in codes if c is not None) + MOUSE_BUTTONS:
            self.ioctl(self.fd, UI_SET_KEYBIT, code)
        for rel in (REL_X, REL_Y, REL_WHEEL, REL_HWHEEL):
            self.ioctl(self.fd, _IOW("U", 102, 4), rel)       # UI_SET_RELBIT
        dev = struct.pack(USER_DEV_FMT, b"SillyPad Keyboard and Mouse", 0x06, 0x1209, 0x5050, 1, 0,
                          *([0] * 256))                       # BUS_VIRTUAL
        os.write(self.fd, dev)
        self.ioctl(self.fd, UI_DEV_CREATE)

    def handle(self, events):
        out = []
        for ev in events:
            out += keyboard_mouse_events(ev)
        if out:
            with self.lock:
                os.write(self.fd, pack_events(out + [(EV_SYN, SYN_REPORT, 0)]))

    def close(self):
        try:
            self.ioctl(self.fd, UI_DEV_DESTROY)
        finally:
            os.close(self.fd)


def phone_bluetooth_address(sysfs_dir):
    """The phone's Bluetooth address (HID_UNIQ in the HID device's uevent), or None."""
    try:
        with open(os.path.join(sysfs_dir, "device", "uevent")) as f:
            for line in f:
                if line.startswith("HID_UNIQ="):
                    addr = line.split("=", 1)[1].strip().upper()
                    if len(addr) == 17 and addr.count(":") == 5:
                        return addr
    except OSError:
        pass
    return None


def trust_phone(addr):
    """Mark the phone as trusted in BlueZ so it can reconnect by itself after a reboot,
    with nobody touching the Deck. Best effort: harmless if bluetoothctl is missing."""
    if not addr:
        return
    try:
        subprocess.run(["bluetoothctl", "trust", addr], stdout=subprocess.DEVNULL,
                       stderr=subprocess.DEVNULL, timeout=5, check=False)
    except (OSError, subprocess.SubprocessError):
        pass


def wait_for_uinput(on_rumble, delay=2.0):
    """At boot the uinput driver may not be ready yet: keep trying instead of giving up."""
    warned = False
    while True:
        try:
            return VirtualPad(on_rumble)
        except OSError as e:
            if not warned:
                log(f"Virtual controller not available yet ({e}); retrying until it is...")
                warned = True
            try:
                subprocess.run(["modprobe", "uinput"], stdout=subprocess.DEVNULL,
                               stderr=subprocess.DEVNULL, timeout=5, check=False)
            except (OSError, subprocess.SubprocessError):
                pass
            time.sleep(delay)


# ----------------------------------------------------------------------------- bridge loop

def log(msg):
    print(msg, flush=True)


def open_pipewire_monitor():
    """What the Deck/PC is playing: PipeWire's monitor of the default speakers, recorded as the
    desktop user (the bridge runs as root, but the audio session belongs to the user)."""
    base = ["pw-record", "-P", "{ stream.capture.sink=true }", "--format", "s16",
            "--rate", "48000", "--channels", "2", "-"]
    if os.geteuid() == 0:
        import pwd
        user = os.environ.get("SILLYPAD_USER") or "deck"
        uid = pwd.getpwnam(user).pw_uid
        cmd = ["runuser", "-u", user, "--", "env", f"XDG_RUNTIME_DIR=/run/user/{uid}"] + base
    else:
        cmd = base
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)

    def close():
        proc.terminate()
        try:
            proc.wait(2)
        except subprocess.TimeoutExpired:
            proc.kill()
    return (lambda: proc.stdout.read(1920)), 48000, 2, close     # 1920 bytes = 10 ms


PAIRING_WINDOW = 600   # seconds after the bridge starts during which a new phone is accepted


def trust_path():
    if os.geteuid() == 0:
        return "/var/lib/sillypad/phones.json"
    return os.path.join(os.path.expanduser("~"), ".local", "share", "sillypad", "phones.json")


def run(rumble_on=True, wifi=True):
    started = time.monotonic()
    bt = {"fd": None, "last": None}
    server = [None]
    bass = [None]

    last_rumble = {}

    def rumble_for(player):
        """A game rumbled this player's controller: tell that player's phone."""
        def send(strong, weak):
            if not rumble_on:
                return
            report = rumble_report(strong, weak)
            if last_rumble.get(player) == report:
                return
            last_rumble[player] = report
            if player == 1 and bt["fd"] is not None:      # Bluetooth-mode phone is player 1
                try:
                    os.write(bt["fd"], report)
                except OSError:
                    pass
            if server[0] is not None:
                server[0].send_rumble(report[1], report[2], player)
        return send

    if os.geteuid() != 0 and not os.access("/dev/uinput", os.W_OK):
        log("Needs root to create the virtual controller: run with sudo, or use install.sh.")
        sys.exit(1)
    # One virtual Xbox 360 controller per player; player 1's exists from the start.
    pads = {1: wait_for_uinput(rumble_for(1))}
    pads_lock = threading.Lock()
    pad = pads[1]
    log("Virtual Xbox 360 controller ready (player 1).")

    def pad_for(player):
        """That player's controller, creating it (and any lower-numbered ones first, so Steam
        numbers the controllers like the phones do)."""
        with pads_lock:
            for p in range(1, player + 1):
                if p not in pads:
                    pads[p] = VirtualPad(rumble_for(p))
                    log(f"Player {p}: virtual Xbox 360 controller created.")
            return pads[player]

    kbm = None
    if wifi:
        kbm = VirtualKeyboardMouse()

        def on_events(events, player=1):
            for e in events:
                if e[0] == "bass_wanted" and bass[0] is not None:
                    bass[0].set_wanted(e[1])
                elif e[0] == "player_gone" and player in pads:
                    pads[player].apply(neutral_state())   # stays plugged in while the phone reconnects
            pad_events = [e for e in events if e[0] == "pad"]
            if pad_events and player >= 1:
                target = pad_for(player)
                for e in pad_events:
                    st = parse_gamepad(bytes([ID_GAMEPAD]) + e[1])
                    if st is not None:
                        target.apply(st)
            rest = [e for e in events if e[0] in ("key", "button", "move", "wheel")]
            if rest:
                kbm.handle(rest)

        def approve(phone_id, name):
            ok = time.monotonic() - started < PAIRING_WINDOW
            log(f"New phone \"{name}\": " + ("accepted (pairing window open)." if ok else
                "refused: new phones are accepted only in the first 10 minutes after the bridge starts. "
                "Reboot the Deck (or restart the bridge) and connect within 10 minutes."))
            return ok

        try:
            name = os.uname().nodename or "Steam Deck"
            server[0] = net.NetServer(name, net.TrustStore(trust_path()), on_events, approve, log=log).start()
            bass[0] = net.BassCapture(open_pipewire_monitor,
                                      lambda lvl: server[0] and server[0].send_bass(lvl), log=log)
        except OSError as e:
            log(f"Wi-Fi mode couldn't start ({e}).")
    log("Waiting for SillyPad (Wi-Fi, or Bluetooth if the phone supports it)...")

    grabbed = []

    def drop_bluetooth(reason):
        nonlocal grabbed
        if bt["fd"] is None:
            return
        log(reason)
        pad.apply(neutral_state())                # never leave a button held down
        for fd in grabbed + [bt["fd"]]:
            try:
                os.close(fd)
            except OSError:
                pass
        grabbed, bt["fd"], bt["last"] = [], None, None

    next_scan = 0.0
    try:
        while True:
            now = time.monotonic()
            if bt["fd"] is None and now >= next_scan:     # look for a Bluetooth-mode phone every 2 s
                next_scan = now + 2.0
                path, sysdir = find_phone()
                if path:
                    try:
                        bt["fd"] = os.open(path, os.O_RDWR | os.O_NONBLOCK)
                        # Hide the phone's generic gamepad from Steam/games: only the Xbox pad remains.
                        for node in phone_gamepad_event_nodes(sysdir):
                            try:
                                fd = os.open(node, os.O_RDONLY | os.O_NONBLOCK)
                                fcntl.ioctl(fd, EVIOCGRAB, 1)
                                grabbed.append(fd)
                            except OSError:
                                pass
                        trust_phone(phone_bluetooth_address(sysdir))   # auto-reconnect after reboots
                        log(f"Connected to SillyPad over Bluetooth ({path}).")
                    except OSError:
                        bt["fd"] = None

            # Always service every player's virtual pad, so games' rumble requests are answered
            # promptly whether phones are on Bluetooth, Wi-Fi, or not connected at all.
            with pads_lock:
                all_pads = list(pads.values())
            waits = [vp.fd for vp in all_pads] + ([bt["fd"]] if bt["fd"] is not None else [])
            timeouts = [0.5]                                # pick up newly created pads quickly
            if bt["fd"] is None:
                timeouts.append(max(0.0, next_scan - time.monotonic()))
            timeouts += [max(0.0, vp.stop_at - time.monotonic()) for vp in all_pads if vp.stop_at is not None]
            ready, _, _ = select.select(waits, [], [], min(timeouts))
            if bt["fd"] is not None and bt["fd"] in ready:
                try:
                    while True:
                        try:
                            report = os.read(bt["fd"], 64)
                        except BlockingIOError:
                            break
                        if not report:
                            raise OSError(errno.ENODEV, "phone disconnected")
                        state = parse_gamepad(report)
                        if state is not None:
                            pad.apply(state)
                except OSError:
                    drop_bluetooth("Bluetooth phone disconnected. Waiting for it to come back...")
            for vp in all_pads:
                if vp.fd in ready:
                    vp.handle_events()
                vp.tick()
    except KeyboardInterrupt:
        pass
    finally:
        drop_bluetooth("Stopping.")
        if server[0] is not None:
            server[0].stop()
        if kbm is not None:
            kbm.close()
        for vp in pads.values():
            vp.close()


def main():
    ap = argparse.ArgumentParser(description="SillyPad Bridge for Linux / Steam Deck")
    ap.add_argument("--list", action="store_true", help="show the detected phone and exit")
    ap.add_argument("--no-rumble", action="store_true", help="don't send rumble to the phone")
    ap.add_argument("--no-wifi", action="store_true", help="Bluetooth mode only (no Wi-Fi server)")
    args = ap.parse_args()
    if args.list:
        path, sysdir = find_phone()
        if not path:
            log("SillyPad not found. Is the phone connected to this computer over Bluetooth?")
        else:
            log(f"SillyPad: {path} ({sysdir})")
            for n in phone_gamepad_event_nodes(sysdir):
                log(f"  phone gamepad input (hidden from games while bridging): {n}")
        return
    take_over()
    try:                                             # a later start (or the installer) can find this one
        inst.ControlServer(net.VERSION, on_show=lambda: None, on_quit=lambda: os._exit(0)).start()
    except OSError as e:
        log(f"Control port busy ({e}).")
    log(f"SillyPad Bridge {net.VERSION} for Linux / Steam Deck.")
    run(rumble_on=not args.no_rumble, wifi=not args.no_wifi)


def take_over():
    """One bridge at a time, the newest: an older one still running (started by hand, or left over from an
    earlier install) would hold the network port, and the phone would keep finding the old version."""
    other = inst.running_version()
    if other is not None and inst.decide(net.VERSION, other) == "show":
        log(f"SillyPad Bridge {other} is already running; this one ({net.VERSION}) leaves it be.")
        sys.exit(0)
    if other is not None or inst.find_bridges_linux():
        log(f"Replacing an older bridge ({other or 'before 2.3.1'}) with {net.VERSION}")
        if not inst.stop_linux_bridges(log=log):
            log("An older bridge won't stop (started by another user?): restart the Deck, or run install.sh again.")


if __name__ == "__main__":
    main()
