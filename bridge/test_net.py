"""Tests for SillyPad Wi-Fi mode, over real local sockets (run: python3 bridge/test_net.py)."""
import os
import socket
import struct
import sys
import tempfile
import threading
import time

sys.path.insert(0, os.path.dirname(__file__))
import sillypad_net as n  # noqa: E402


# ---- tables ----

def test_scan_codes_and_linux_keycodes():
    assert n.HID_TO_SCAN[0x04] == (0x1E, False)                         # a
    assert n.HID_TO_SCAN[0x1A] == (0x11, False)                         # w
    assert n.HID_TO_SCAN[0x27] == (0x0B, False)                         # 0
    assert n.HID_TO_SCAN[0x52] == (0x48, True)                          # Up (extended)
    assert n.HID_TO_SCAN[0xE3] == (0x5B, True)                          # Win
    assert n.HID_TO_SCAN[0x45] == (0x58, False)                         # F12
    assert n.linux_keycode(0x04) == 30 and n.linux_keycode(0x1D) == 44  # KEY_A, KEY_Z
    assert n.linux_keycode(0x2C) == 57 and n.linux_keycode(0x28) == 28  # space, enter
    assert n.linux_keycode(0x52) == 103 and n.linux_keycode(0x50) == 105  # up, left
    assert n.linux_keycode(0xE0) == 29 and n.linux_keycode(0xE3) == 125   # left ctrl, left meta
    assert n.linux_keycode(0x44) == 87 and n.linux_keycode(0x68) == 183   # F11, F13
    assert n.linux_keycode(0x48) == 119                                   # pause
    # every key the phone app can send has a mapping on both systems
    for usage in list(range(0x04, 0x53)) + [0x65] + list(range(0x68, 0x74)) + list(range(0xE0, 0xE8)):
        if usage == 0x32:
            continue
        assert usage == n.HID_PAUSE or usage in n.HID_TO_SCAN, hex(usage)
        assert n.linux_keycode(usage) is not None, hex(usage)


# ---- decoding ----

def kb(mods=0, *keys):
    k = list(keys) + [0] * (6 - len(keys))
    return bytes([1, mods, 0] + k)


def test_keyboard_diffs_into_presses_and_releases():
    d = n.InputDecoder()
    assert d.decode(kb(0x02, 0x04)) == [("key", 0x04, True), ("key", 0xE1, True)]    # Shift+A down
    assert d.decode(kb(0x02, 0x04, 0x05)) == [("key", 0x05, True)]                  # + B
    assert d.decode(kb(0, 0x05)) == [("key", 0x04, False), ("key", 0xE1, False)]
    assert d.release_all() == [("key", 0x05, False)]


def test_mouse_buttons_move_wheel():
    d = n.InputDecoder()
    rep = lambda b, x, y, w, p: bytes([2, b]) + struct.pack("bbbb", x, y, w, p)
    assert d.decode(rep(1, 5, -3, 0, 0)) == [("button", 0, True), ("move", 5, -3)]
    assert d.decode(rep(1, 0, 0, -1, 2)) == [("wheel", -1, 2)]
    assert d.decode(rep(0, 0, 0, 0, 0)) == [("button", 0, False)]


def test_gamepad_and_bad_reports():
    d = n.InputDecoder()
    pad = bytes([3]) + bytes(13)
    assert d.decode(pad) == [("pad", bytes(13))]
    assert d.decode(bytes([3, 1, 2])) == []               # wrong length
    assert d.decode(bytes([42, 1])) == []                 # unknown id
    assert d.decode(b"") == []


def test_layout_list_and_switch_frames():
    d = n.InputDecoder()
    assert d.decode(bytes([7])) == [("layouts_clear",)]
    assert d.decode(bytes([6]) + "Racing 🏎".encode()) == [("layout_name", "Racing 🏎")]
    assert d.decode(bytes([6])) == []


def test_frames_split_across_packets():
    r = n.FrameReader()
    data = n.frame(kb(0, 4)) + n.frame(bytes([0])) + n.frame(bytes([3]) + bytes(13))
    assert r.feed(data[:5]) == []
    out = r.feed(data[5:12]) + r.feed(data[12:])
    assert out == [kb(0, 4), bytes([0]), bytes([3]) + bytes(13)]


def test_parse_hello():
    assert n.parse_hello("HELLO 1 abc123 OnePlus 12\n") == ("abc123", "OnePlus 12")
    assert n.parse_hello("HELLO 2 abc x") is None
    assert n.parse_hello("GET / HTTP/1.1") is None


# ---- full round trip over real sockets ----

class Phone:
    """A fake SillyPad app."""
    def __init__(self, port, phone_id="phone1", name="Test Phone"):
        self.s = socket.create_connection(("127.0.0.1", port), timeout=5)
        self.s.sendall(f"HELLO 1 {phone_id} {name}\n".encode())
        self.buf = b""

    def line(self):
        while b"\n" not in self.buf:
            self.buf += self.s.recv(64)
        l, self.buf = self.buf.split(b"\n", 1)
        return l.decode()

    def send(self, payload):
        self.s.sendall(n.frame(payload))

    def frames(self, wait=1.5):
        r = n.FrameReader()
        out = r.feed(self.buf)
        self.s.settimeout(wait)
        end = time.time() + wait
        while time.time() < end:
            try:
                data = self.s.recv(1024)
            except socket.timeout:
                break
            if not data:
                break
            out += r.feed(data)
        return out


def make_server(approve=lambda pid, name: True):
    events, logs = [], []
    lock = threading.Lock()

    def on_events(ev):
        with lock:
            events.extend(ev)
    trust = n.TrustStore(os.path.join(tempfile.mkdtemp(), "trust.json"))
    srv = n.NetServer("TestPC", trust, on_events, approve, log=logs.append, port=0, host="127.0.0.1").start()
    return srv, events, logs, trust


def wait_for(cond, timeout=3):
    end = time.time() + timeout
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.01)
    return False


def test_discovery_reply():
    srv, *_ = make_server()
    try:
        c = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        c.settimeout(2)
        c.sendto(n.DISCOVER, ("127.0.0.1", srv.udp.getsockname()[1]))
        reply = c.recv(256).decode().split(" ", 4)
        assert reply[:2] == ["SILLYPAD_BRIDGE", "1"] and int(reply[2]) == srv.port
        assert reply[3] == srv.trust.bridge_id and reply[4] == "TestPC"
    finally:
        srv.stop()


def test_new_phone_approved_then_input_and_rumble_flow():
    asked = []
    srv, events, logs, trust = make_server(approve=lambda pid, name: asked.append((pid, name)) or True)
    try:
        p = Phone(srv.port)
        assert p.line() == "WAIT" and p.line() == "OK TestPC"
        assert asked == [("phone1", "Test Phone")] and trust.trusted("phone1")
        p.send(kb(0, 0x1A))                                        # W down
        p.send(bytes([2, 0]) + struct.pack("bbbb", 10, -4, 0, 0))   # mouse move
        assert wait_for(lambda: ("move", 10, -4) in events)
        assert ("key", 0x1A, True) in events
        assert wait_for(lambda: srv.connected)
        srv.send_rumble(200, 50)
        srv.send_switch_layout("Racing", "forza.exe")
        got = p.frames(1.5)
        assert bytes([4, 200, 50]) in got and bytes([0]) in got     # rumble + ping from bridge
        assert bytes([5]) + b"Racing\nforza.exe" in got             # layout switch request
        p.s.close()                                                 # phone disappears while W is held
        assert wait_for(lambda: ("key", 0x1A, False) in events)     # bridge lets go of W
        assert wait_for(lambda: not srv.connected)
    finally:
        srv.stop()


def test_trusted_phone_skips_approval_and_refused_phone_is_denied():
    srv, events, logs, trust = make_server(approve=lambda pid, name: False)
    try:
        p = Phone(srv.port, phone_id="stranger")
        assert p.line() == "WAIT" and p.line().startswith("DENIED")
        assert not trust.trusted("stranger")
        trust.trust("friend", "Friend's phone")
        q = Phone(srv.port, phone_id="friend")
        assert q.line() == "OK TestPC"                              # no WAIT: already trusted
    finally:
        srv.stop()


def test_reconnecting_phone_replaces_old_connection():
    srv, events, logs, trust = make_server()
    try:
        a = Phone(srv.port)
        a.line(); a.line()
        assert wait_for(lambda: srv.connected)
        b = Phone(srv.port)
        assert b.line() == "OK TestPC"                              # trusted now: straight OK
        assert wait_for(lambda: srv.client is not None)
        b.send(kb(0, 0x04))
        assert wait_for(lambda: ("key", 0x04, True) in events)
    finally:
        srv.stop()


def test_input_errors_never_drop_the_connection():
    """Regression: an exception while applying input (e.g. controller driver missing) used to
    end the connection, so the phone kept disconnecting and reconnecting."""
    calls = []

    def flaky(ev):
        calls.append(ev)
        if any(e[0] == "pad" for e in ev):
            raise RuntimeError("VIGEM_ERROR_BUS_NOT_FOUND")
    trust = n.TrustStore(os.path.join(tempfile.mkdtemp(), "trust.json"))
    trust.trust("phone1", "Test Phone")
    logs = []
    srv = n.NetServer("TestPC", trust, flaky, lambda *a: True, log=logs.append, port=0, host="127.0.0.1").start()
    try:
        p = Phone(srv.port)
        assert p.line() == "OK TestPC"
        for _ in range(5):
            p.send(bytes([3]) + bytes(13))                        # gamepad reports that fail to apply
        p.send(kb(0, 0x04))                                        # then a key press
        assert wait_for(lambda: [("key", 0x04, True)] in calls)    # still delivered: connection survived
        assert srv.connected
        assert sum("Couldn't apply" in l for l in logs) == 1       # reported once, not per report
    finally:
        srv.stop()


def test_second_bridge_cannot_share_the_port():
    srv, *_ = make_server()
    try:
        port = srv.port
        second = n.NetServer("Other", srv.trust, lambda e: None, lambda *a: True, log=lambda m: None,
                             port=port, host="127.0.0.1")
        try:
            second.start()
            raise AssertionError("a second bridge started on the same port")
        except OSError:
            pass
        c = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)        # the first one still answers discovery
        c.settimeout(2)
        c.sendto(n.DISCOVER, ("127.0.0.1", port))
        assert c.recv(256).split()[3].decode() == srv.trust.bridge_id
    finally:
        srv.stop()


# ---- bass rumble ----

def tone(freq, seconds, amp=0.5, rate=48000, channels=2):
    import math
    from array import array
    a = array("h")
    for i in range(int(rate * seconds)):
        v = int(amp * 32767 * math.sin(2 * math.pi * freq * i / rate))
        a.extend([v] * channels)
    return a.tobytes()


def test_bass_meter_hears_bass_not_treble_or_silence():
    m = n.BassMeter()
    bass = m.feed(tone(55, 1.0))
    assert len(bass) == 50                                   # 50 levels a second
    assert sum(bass[-10:]) / 10 > 0.8, bass[-10:]            # steady bass reads high
    m2 = n.BassMeter()
    treble = m2.feed(tone(2000, 1.0))
    assert max(treble[1:]) == 0.0, max(treble[1:])           # a loud 2 kHz tone reads 0 (after the filter
    assert treble[0] < 0.1                                   # settles: a tiny blip at the very first 20 ms)
    m3 = n.BassMeter()
    assert max(m3.feed(bytes(48000 * 4))) == 0.0             # silence is exactly 0


def test_bass_meter_follows_a_bass_hit_in_music():
    m = n.BassMeter()
    m.feed(tone(5000, 0.5, amp=0.6))                         # music without bass
    quiet = m.feed(tone(5000, 0.2, amp=0.6))
    hit = m.feed(tone(40, 0.2, amp=0.6))                     # an explosion / kick drum
    assert max(quiet) < 0.05 and max(hit) > 0.8, (max(quiet), max(hit))


def test_bass_meter_adapts_to_volume_and_handles_odd_chunks():
    m = n.BassMeter()
    loud = m.feed(tone(60, 0.5, amp=0.8))
    soft = m.feed(tone(60, 0.5, amp=0.2))
    assert soft[-1] < loud[-1]                               # quieter bass right after loud bass reads lower
    data = tone(60, 0.1)
    m2 = n.BassMeter()
    out = []
    for i in range(0, len(data), 333):                       # chunks that split samples and frames
        out += m2.feed(data[i:i + 333])
    assert len(out) == 5


def test_bass_meter_hears_the_subwoofer_channel_in_5_1():
    import math
    from array import array
    a = array("h")
    for i in range(48000):                                    # 5.1: FL FR FC LFE SL SR; bass only on LFE
        lfe = int(0.6 * 32767 * math.sin(2 * math.pi * 45 * i / 48000))
        a.extend([0, 0, 0, lfe, 0, 0])
    lv = n.BassMeter(channels=6).feed(a.tobytes())
    assert sum(lv[-10:]) / 10 > 0.8, lv[-10:]


def test_bass_wanted_message_and_capture_lifecycle():
    d = n.InputDecoder()
    assert d.decode(bytes([9, 1])) == [("bass_wanted", True)]
    assert d.decode(bytes([9, 0])) == [("bass_wanted", False)]
    sent, chunks = [], [tone(50, 0.1)] * 3
    def source():
        it = iter(chunks)
        return (lambda: next(it, b""), 48000, 2, lambda: None)
    cap = n.BassCapture(source, sent.append, log=lambda m: None)
    cap.set_wanted(True)
    assert wait_for(lambda: any(v > 0.5 for v in sent))    # bass is reported (only changes are sent)
    cap.set_wanted(False)
    assert wait_for(lambda: sent and sent[-1] == 0.0)        # stopping sends a final 0 (glow off)


def test_trust_store_persists():
    path = os.path.join(tempfile.mkdtemp(), "t.json")
    t1 = n.TrustStore(path)
    t1.trust("p", "Phone")
    t2 = n.TrustStore(path)
    assert t2.bridge_id == t1.bridge_id and t2.trusted("p")


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
