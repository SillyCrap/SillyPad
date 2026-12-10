"""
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

Usage:  PhonePadBridge.exe            run the bridge
        PhonePadBridge.exe --list     show HID devices (troubleshooting)
        PhonePadBridge.exe --no-rumble
"""
import argparse
import struct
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
        print(f'{d["vendor_id"]:04X}:{d["product_id"]:04X}  page={d["usage_page"]:04X} usage={d["usage"]:04X}  '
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
            print("Virtual Xbox 360 controller created.")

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
        print("PhonePad Bridge - waiting for the phone (open PhonePad and connect it to this PC)...")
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
                print(f"Found PhonePad but couldn't open it ({e}); retrying...")
                time.sleep(2)
                continue
            with self.lock:
                self.rumble_dev = rdev
            self.ensure_pad()
            print("Connected to PhonePad. Games now see an Xbox controller."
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
                print("Phone disconnected. Waiting for it to come back...")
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


def main():
    ap = argparse.ArgumentParser(description="PhonePad Bridge: Xbox controller + in-game rumble for PhonePad")
    ap.add_argument("--list", action="store_true", help="list HID devices and exit")
    ap.add_argument("--no-rumble", action="store_true", help="don't send rumble to the phone")
    args = ap.parse_args()

    import hid  # pip package "hidapi"
    if args.list:
        list_devices(hid)
        return
    try:
        import vgamepad as vg
    except Exception as e:  # ViGEmBus missing or failed to load
        print("Couldn't start the virtual Xbox controller.\n"
              "Install the ViGEmBus driver: https://github.com/nefarius/ViGEmBus/releases\n"
              f"(details: {e})")
        input("Press Enter to exit.")
        sys.exit(1)
    try:
        Bridge(hid, vg, rumble=not args.no_rumble).run()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
