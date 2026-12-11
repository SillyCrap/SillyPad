"""Tests for the Linux / Steam Deck bridge (run: python3 bridge/linux/test_bridge_linux.py)."""
import os
import struct
import sys
import tempfile

sys.path.insert(0, os.path.dirname(__file__))
import phonepad_bridge_linux as b  # noqa: E402


def report(buttons=0, hat=8, lx=0, ly=0, rx=0, ry=0, lt=0, rt=0):
    return bytes([3]) + struct.pack("<HB", buttons, hat) + struct.pack("<hhhh", lx, ly, rx, ry) + bytes([lt, rt])


# ---- kernel ABI: sizes and ioctl numbers must match <linux/uinput.h> on 64-bit ----

def test_struct_sizes_and_ioctls():
    assert b.EVENT_SIZE == 24
    assert struct.calcsize(b.USER_DEV_FMT) == 1116 == len(b.user_dev_struct())
    assert b.UI_DEV_CREATE == 0x5501 and b.UI_DEV_DESTROY == 0x5502
    assert b.UI_SET_EVBIT == 0x40045564 and b.UI_SET_KEYBIT == 0x40045565
    assert b.UI_SET_ABSBIT == 0x40045567 and b.UI_SET_FFBIT == 0x4004556B
    assert b.UI_BEGIN_FF_UPLOAD == 0xC06855C8 and b.UI_END_FF_UPLOAD == 0x406855C9
    assert b.UI_BEGIN_FF_ERASE == 0xC00C55CA and b.UI_END_FF_ERASE == 0x400C55CB
    assert b.EVIOCGRAB == 0x40044590


def test_user_dev_identifies_as_xbox_360():
    data = b.user_dev_struct()
    name = data[:80].rstrip(b"\0")
    bus, vid, pid, _ver = struct.unpack_from("HHHH", data, 80)
    assert name == b"Microsoft X-Box 360 pad" and (bus, vid, pid) == (0x03, 0x045E, 0x028E)
    absmax = struct.unpack_from("64i", data, 92)
    absmin = struct.unpack_from("64i", data, 92 + 256)
    assert (absmin[b.ABS_X], absmax[b.ABS_X]) == (-32768, 32767)
    assert (absmin[b.ABS_Z], absmax[b.ABS_Z]) == (0, 255)
    assert (absmin[b.ABS_HAT0Y], absmax[b.ABS_HAT0Y]) == (-1, 1)


# ---- report translation ----

def test_parse_buttons_axes_triggers_hat():
    s = b.parse_gamepad(report(buttons=(1 << 0) | (1 << 10), hat=3, lx=-100, ly=200, rx=5, ry=-6, lt=7, rt=255))
    assert s[(b.EV_KEY, b.BTN_A)] == 1 and s[(b.EV_KEY, b.BTN_MODE)] == 1 and s[(b.EV_KEY, b.BTN_B)] == 0
    assert (s[(b.EV_ABS, b.ABS_X)], s[(b.EV_ABS, b.ABS_Y)]) == (-100, 200)      # no Y flip on Linux
    assert (s[(b.EV_ABS, b.ABS_RX)], s[(b.EV_ABS, b.ABS_RY)]) == (5, -6)
    assert (s[(b.EV_ABS, b.ABS_Z)], s[(b.EV_ABS, b.ABS_RZ)]) == (7, 255)
    assert (s[(b.EV_ABS, b.ABS_HAT0X)], s[(b.EV_ABS, b.ABS_HAT0Y)]) == (1, 1)    # down-right


def test_parse_ignores_other_reports():
    assert b.parse_gamepad(bytes([1, 0, 0, 0, 0, 0, 0, 0, 0])) is None          # keyboard report
    assert b.parse_gamepad(bytes([2, 0, 5, 0, 0, 0])) is None                    # mouse report
    assert b.parse_gamepad(report(hat=8))[(b.EV_ABS, b.ABS_HAT0X)] == 0


def test_rumble_report():
    assert b.rumble_report(0xFFFF, 0x8000) == bytes([4, 255, 128])
    assert b.rumble_report(0, 0) == bytes([4, 0, 0])


# ---- finding the phone in sysfs ----

def make_sysfs(root, name, descriptor, inputs):
    d = os.path.join(root, name)
    os.makedirs(os.path.join(d, "device"))
    with open(os.path.join(d, "device", "report_descriptor"), "wb") as f:
        f.write(descriptor)
    for inp, abs_caps, event in inputs:
        p = os.path.join(d, "device", "input", inp)
        os.makedirs(os.path.join(p, "capabilities"))
        os.makedirs(os.path.join(p, event))
        with open(os.path.join(p, "capabilities", "abs"), "w") as f:
            f.write(abs_caps + "\n")


def test_find_phone_and_its_gamepad_node():
    with tempfile.TemporaryDirectory() as root:
        make_sysfs(root, "hidraw0", bytes([0x05, 0x01, 0x09, 0x06]), [])            # some keyboard
        phone_desc = bytes([0x05, 0x01, 0x09, 0x05, 0xC0]) + b.PHONEPAD_SIGNATURE + bytes([0xC0])
        make_sysfs(root, "hidraw3", phone_desc, [
            ("input20", "0", "event7"),              # phone keyboard
            ("input21", "0", "event8"),              # phone mouse
            ("input22", "3003f", "event9"),          # phone gamepad
        ])
        path, sysdir = b.find_phone(root)
        assert path == "/dev/hidraw3"
        assert b.phone_gamepad_event_nodes(sysdir) == ["/dev/input/event9"]
    with tempfile.TemporaryDirectory() as root:
        make_sysfs(root, "hidraw0", bytes([0x05, 0x01]), [])
        assert b.find_phone(root) == (None, None)


# ---- virtual pad: event writing and the rumble protocol, against a fake kernel ----

class FakeKernel:
    """Plays the kernel's side of uinput ioctls, including filling in FF upload requests."""
    def __init__(self):
        self.calls = []
        self.pending_effect = None   # (type, id, length, strong, weak) for the next BEGIN_FF_UPLOAD
        self.pending_erase = None
        self.results = []

    def ioctl(self, fd, req, arg=0, mutate=False):
        self.calls.append(req)
        if req == b.UI_BEGIN_FF_UPLOAD:
            t, i, length, strong, weak = self.pending_effect
            struct.pack_into("Hh", arg, 8, t, i)
            struct.pack_into("H", arg, 8 + 10, length)
            struct.pack_into("HH", arg, 8 + 16, strong, weak)
        elif req == b.UI_BEGIN_FF_ERASE:
            struct.pack_into("I", arg, 8, self.pending_erase)
        elif req in (b.UI_END_FF_UPLOAD, b.UI_END_FF_ERASE):
            self.results.append(struct.unpack_from("Ii", arg, 0))
        return 0


def make_pad():
    k = FakeKernel()
    rumbles = []
    tmp = tempfile.TemporaryFile()
    pad = b.VirtualPad(lambda s, w: rumbles.append((s, w)), ioctl=k.ioctl, opener=lambda: os.dup(tmp.fileno()))
    return pad, k, rumbles, tmp


def test_pad_setup_and_only_changed_events_written():
    pad, k, _, tmp = make_pad()
    assert k.calls[-1] == b.UI_DEV_CREATE
    assert k.calls.count(b.UI_SET_KEYBIT) == len(b.HID_BUTTONS)
    start = os.lseek(pad.fd, 0, os.SEEK_CUR)
    pad.apply(b.parse_gamepad(report(buttons=1)))
    first = os.lseek(pad.fd, 0, os.SEEK_CUR) - start
    pad.apply(b.parse_gamepad(report(buttons=1)))                      # identical: nothing written
    assert os.lseek(pad.fd, 0, os.SEEK_CUR) - start == first
    pad.apply(b.parse_gamepad(report(buttons=0)))                      # one change + SYN
    assert os.lseek(pad.fd, 0, os.SEEK_CUR) - start - first == 2 * b.EVENT_SIZE
    tmp.close()


def test_rumble_upload_play_stop_erase():
    pad, k, rumbles, tmp = make_pad()
    k.pending_effect = (b.FF_RUMBLE, 0, 0, 0xFFFF, 0x4000)
    pad.handle_event(b.EV_UINPUT, b.UI_FF_UPLOAD, 7)                   # request id 7
    assert k.results[-1] == (7, 0) and pad.effects[0] == (0xFFFF, 0x4000, 0)
    pad.handle_event(b.EV_FF, 0, 1)                                    # play
    pad.handle_event(b.EV_FF, 0, 0)                                    # stop
    assert rumbles == [(0xFFFF, 0x4000), (0, 0)]
    k.pending_erase = 0
    pad.handle_event(b.EV_UINPUT, b.UI_FF_ERASE, 8)
    assert k.results[-1] == (8, 0) and 0 not in pad.effects
    tmp.close()


def test_timed_rumble_stops_by_itself():
    pad, k, rumbles, tmp = make_pad()
    k.pending_effect = (b.FF_RUMBLE, 2, 1, 1000, 2000)                 # 1 ms long
    pad.handle_event(b.EV_UINPUT, b.UI_FF_UPLOAD, 1)
    pad.handle_event(b.EV_FF, 2, 1)
    import time
    time.sleep(0.01)
    pad.tick()
    assert rumbles == [(1000, 2000), (0, 0)] and pad.stop_at is None
    tmp.close()


def test_phone_bluetooth_address_from_uevent():
    with tempfile.TemporaryDirectory() as d:
        os.makedirs(os.path.join(d, "device"))
        with open(os.path.join(d, "device", "uevent"), "w") as f:
            f.write("DRIVER=hid-generic\nHID_ID=0005:000018D1:00000001\nHID_NAME=Pixel\n"
                    "HID_PHYS=aa:bb:cc:dd:ee:ff\nHID_UNIQ=11:22:33:44:55:66\n")
        assert b.phone_bluetooth_address(d) == "11:22:33:44:55:66"
    with tempfile.TemporaryDirectory() as d:
        assert b.phone_bluetooth_address(d) is None          # no uevent: just skip trusting


def test_trust_phone_never_raises_without_bluetoothctl():
    old = os.environ.get("PATH", "")
    os.environ["PATH"] = "/nonexistent"
    try:
        b.trust_phone("11:22:33:44:55:66")
        b.trust_phone(None)
    finally:
        os.environ["PATH"] = old


def test_wifi_keyboard_mouse_events():
    assert b.keyboard_mouse_events(("key", 0x1A, True)) == [(b.EV_KEY, 17, 1)]          # W -> KEY_W
    assert b.keyboard_mouse_events(("key", 0xE1, False)) == [(b.EV_KEY, 42, 0)]         # Left Shift up
    assert b.keyboard_mouse_events(("button", 1, True)) == [(b.EV_KEY, 0x111, 1)]       # right click
    assert b.keyboard_mouse_events(("move", 3, -2)) == [(b.EV_REL, b.REL_X, 3), (b.EV_REL, b.REL_Y, -2)]
    assert b.keyboard_mouse_events(("wheel", -1, 0)) == [(b.EV_REL, b.REL_WHEEL, -1)]
    assert b.keyboard_mouse_events(("button", 9, True)) == []


def test_virtual_keyboard_mouse_device():
    k = FakeKernel()
    tmp = tempfile.TemporaryFile()
    kbm = b.VirtualKeyboardMouse(ioctl=k.ioctl, opener=lambda: os.dup(tmp.fileno()))
    assert k.calls[-1] == b.UI_DEV_CREATE
    assert k.calls.count(b._IOW("U", 102, 4)) == 4                                     # REL_X/Y/WHEEL/HWHEEL
    assert k.calls.count(b.UI_SET_KEYBIT) > 100                                        # full keyboard + 5 buttons
    start = os.lseek(kbm.fd, 0, os.SEEK_CUR)
    kbm.handle([("key", 0x04, True), ("move", 1, 1)])                                  # A down + move, one SYN
    assert os.lseek(kbm.fd, 0, os.SEEK_CUR) - start == 4 * b.EVENT_SIZE
    kbm.handle([("pad", bytes(13))])                                                   # not ours: nothing written
    assert os.lseek(kbm.fd, 0, os.SEEK_CUR) - start == 4 * b.EVENT_SIZE
    tmp.close()


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
