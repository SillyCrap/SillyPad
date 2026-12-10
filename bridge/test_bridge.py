"""Tests for the bridge's report translation (run: python -m pytest bridge, or python bridge/test_bridge.py)."""
import struct
import sys
import os

sys.path.insert(0, os.path.dirname(__file__))
from phonepad_bridge import XB, find_phonepad, parse_gamepad, rumble_report  # noqa: E402


def report(buttons=0, hat=8, lx=0, ly=0, rx=0, ry=0, lt=0, rt=0, with_id=True):
    body = struct.pack("<HB", buttons, hat) + struct.pack("<hhhh", lx, ly, rx, ry) + bytes([lt, rt])
    assert len(body) == 13
    return ([3] if with_id else []) + list(body)


def test_neutral():
    s = parse_gamepad(report())
    assert s == dict(buttons=0, lt=0, rt=0, lx=0, ly=0, rx=0, ry=0)


def test_buttons_map_to_xinput():
    s = parse_gamepad(report(buttons=(1 << 0) | (1 << 3) | (1 << 7) | (1 << 10)))  # A, Y, Start, Guide
    assert s["buttons"] == XB["A"] | XB["Y"] | XB["START"] | XB["GUIDE"]


def test_trigger_digital_bits_ignored_analog_kept():
    s = parse_gamepad(report(buttons=(1 << 11) | (1 << 12), lt=200, rt=55))
    assert s["buttons"] == 0 and s["lt"] == 200 and s["rt"] == 55


def test_hat_diagonal():
    assert parse_gamepad(report(hat=3))["buttons"] == XB["DOWN"] | XB["RIGHT"]
    assert parse_gamepad(report(hat=8))["buttons"] == 0


def test_y_axes_flipped():
    s = parse_gamepad(report(lx=1000, ly=32767, rx=-32767, ry=-500))
    assert (s["lx"], s["ly"], s["rx"], s["ry"]) == (1000, -32767, -32767, 500)


def test_report_without_id_and_wrong_length():
    assert parse_gamepad(report(buttons=1, with_id=False))["buttons"] == XB["A"]
    assert parse_gamepad([3, 0, 0]) is None


def test_rumble_report_clamped():
    assert rumble_report(300, -5) == [4, 255, 0]
    assert rumble_report(128, 64) == [4, 128, 64]


class FakeHid:
    def __init__(self, devs):
        self.devs = devs

    def enumerate(self):
        return self.devs


def test_find_phonepad_pairs_collections_of_same_device():
    other_pad = dict(usage_page=1, usage=5, vendor_id=0x045E, product_id=0x02FD, serial_number="x", path=b"xbox")
    pp_pad = dict(usage_page=1, usage=5, vendor_id=0x18D1, product_id=0x0001, serial_number="aa", path=b"pp-col03")
    pp_vendor = dict(usage_page=0xFF00, usage=1, vendor_id=0x18D1, product_id=0x0001, serial_number="aa", path=b"pp-col04")
    assert find_phonepad(FakeHid([other_pad, pp_pad, pp_vendor])) == (b"pp-col03", b"pp-col04")
    assert find_phonepad(FakeHid([other_pad])) == (None, None)


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
