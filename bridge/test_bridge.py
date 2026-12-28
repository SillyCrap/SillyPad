"""Tests for the bridge's report translation (run: python -m pytest bridge, or python bridge/test_bridge.py)."""
import struct
import sys
import os

sys.path.insert(0, os.path.dirname(__file__))
from sillypad_bridge import XB, find_sillypad, parse_gamepad, rumble_report  # noqa: E402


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


def test_find_sillypad_pairs_collections_of_same_device():
    other_pad = dict(usage_page=1, usage=5, vendor_id=0x045E, product_id=0x02FD, serial_number="x", path=b"xbox")
    pp_pad = dict(usage_page=1, usage=5, vendor_id=0x18D1, product_id=0x0001, serial_number="aa", path=b"pp-col03")
    pp_vendor = dict(usage_page=0xFF00, usage=1, vendor_id=0x18D1, product_id=0x0001, serial_number="aa", path=b"pp-col04")
    assert find_sillypad(FakeHid([other_pad, pp_pad, pp_vendor])) == (b"pp-col03", b"pp-col04")
    assert find_sillypad(FakeHid([other_pad])) == (None, None)


# ---- split-screen: one virtual controller per player (with a fake ViGEm driver) ----

class FakeReport:
    pass


class FakePad:
    plugged = []                                   # creation order, like Windows numbering controllers

    def __init__(self):
        self.report = FakeReport(); self.updates = 0; self.callback = None
        FakePad.plugged.append(self)

    def register_notification(self, callback_function):
        self.callback = callback_function

    def unregister_notification(self):
        self.callback = None

    def update(self):
        self.updates += 1

    def reset(self):
        self.report = FakeReport()


class FakeVG:
    VX360Gamepad = FakePad
    VDS4Gamepad = FakePad


class FakeServer:
    def __init__(self):
        self.rumbles = []

    def send_rumble(self, big, small, player=1):
        self.rumbles.append((big, small, player))


def bridge_with_fakes():
    import sillypad_bridge as sb
    FakePad.plugged = []
    b = sb.Bridge(None, FakeVG(), rumble=True)
    b.pad_type = "x360"  # prior explicit Xbox-mode regression
    b.server = FakeServer()
    return b


def gp_state(**kw):
    s = dict(buttons=0, lt=0, rt=0, lx=0, ly=0, rx=0, ry=0); s.update(kw); return s


def test_each_player_gets_only_their_requested_controller():
    b = bridge_with_fakes()
    b.apply(gp_state(buttons=XB["A"]), player=2)   # player 2 shows up first...
    assert sorted(b.pads) == [2]                  # do not claim any phantom XInput controller
    assert FakePad.plugged == [b.pads[2]]
    assert b.pads[2].report.wButtons == XB["A"]
    b.apply(gp_state(buttons=XB["B"]), player=1)
    assert b.pads[1].report.wButtons == XB["B"] and b.pads[2].report.wButtons == XB["A"]


def test_rumble_goes_to_the_right_players_phone():
    b = bridge_with_fakes()
    b.apply(gp_state(), player=3)
    b.apply(gp_state(), player=2)  # only actual requests get pads
    b.pads[2].callback(None, None, 180, 20, 0, None)   # a game rumbles player 2
    b.pads[2].callback(None, None, 180, 20, 0, None)   # same values again: not resent
    assert b.server.rumbles == [(180, 20, 2)]


def test_phone_leaving_neutralizes_only_its_controller_and_no_slot_is_ignored():
    b = bridge_with_fakes()
    b.on_net_events([("pad", struct.pack("<HB", 1, 8) + bytes(10))], player=1)
    b.on_net_events([("pad", struct.pack("<HB", 2, 8) + bytes(10))], player=2)
    b.on_net_events([("player_gone",)], player=2)
    assert not hasattr(b.pads[2].report, "wButtons") and b.pads[1].report.wButtons == XB["A"]
    b.apply(gp_state(), player=0)                     # no controller slot: nothing is created
    assert sorted(b.pads) == [1, 2]


def test_switching_controller_type_replugs_every_player_in_order():
    b = bridge_with_fakes()
    b.apply(gp_state(), player=2)
    b.apply(gp_state(), player=1)
    old = dict(b.pads)
    b.set_pad_type("ds4")
    assert sorted(b.pads) == [1, 2] and all(b.pads[p] is not old[p] for p in (1, 2))
    assert FakePad.plugged[-2:] == [b.pads[1], b.pads[2]]


def test_a_fifth_player_gets_a_dualshock_4():
    b = bridge_with_fakes()
    b.apply(gp_state(buttons=XB["A"]), player=5)      # players 1-4 Xbox, player 5 a DualShock 4
    assert sorted(b.pads) == [5]  # player five can attach even with four physical Xbox pads
    assert [b.kind_for(p) for p in range(1, 6)] == ["x360", "x360", "x360", "x360", "ds4"]
    assert hasattr(b.pads[5].report, "wButtons") and hasattr(b.pads[5].report, "bThumbLX")   # filled as a DS4 report


def test_the_laser_hides_the_pointer_and_gives_it_back():
    import sillypad_laser as L
    assert callable(L.hide_pointer) and callable(L.restore_pointer)
    assert L.hide_pointer() is False or sys.platform == "win32"         # (off Windows: nothing to hide)
    L.restore_pointer()


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
