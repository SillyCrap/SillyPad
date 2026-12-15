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
    assert n.parse_hello("HELLO 1 abc123 OnePlus 12\n") == ("abc123", "OnePlus 12", "")     # older app
    assert n.parse_hello("HELLO 1 abc123 v=1.6.0 OnePlus 12\n") == ("abc123", "OnePlus 12", "1.6.0")
    assert n.parse_hello("HELLO 2 abc x") is None
    assert n.parse_hello("GET / HTTP/1.1") is None


# ---- full round trip over real sockets ----

class Phone:
    """A fake SillyPad app."""
    def __init__(self, port, phone_id="phone1", name="Test Phone", version="1.6.0"):
        self.s = socket.create_connection(("127.0.0.1", port), timeout=5)
        v = f"v={version} " if version else ""
        self.s.sendall(f"HELLO 1 {phone_id} {v}{name}\n".encode())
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
    events, logs, routed = [], [], []
    lock = threading.Lock()

    def on_events(ev, player=1):
        with lock:
            events.extend(ev)
            routed.extend((e, player) for e in ev)
    trust = n.TrustStore(os.path.join(tempfile.mkdtemp(), "trust.json"))
    srv = n.NetServer("TestPC", trust, on_events, approve, log=logs.append, port=0, host="127.0.0.1").start()
    srv.routed = routed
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
        assert p.line() == "WAIT" and p.line().startswith("OK TestPC")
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
        assert q.line().startswith("OK TestPC")                              # no WAIT: already trusted
    finally:
        srv.stop()


def test_reconnecting_phone_replaces_old_connection():
    srv, events, logs, trust = make_server()
    try:
        a = Phone(srv.port)
        a.line(); a.line()
        assert wait_for(lambda: srv.connected)
        b = Phone(srv.port)
        assert b.line().startswith("OK TestPC")                              # trusted now: straight OK
        assert wait_for(lambda: srv.connected)
        b.send(kb(0, 0x04))
        assert wait_for(lambda: ("key", 0x04, True) in events)
    finally:
        srv.stop()


def test_input_errors_never_drop_the_connection():
    """Regression: an exception while applying input (e.g. controller driver missing) used to
    end the connection, so the phone kept disconnecting and reconnecting."""
    calls = []

    def flaky(ev, player=1):
        calls.append(ev)
        if any(e[0] == "pad" for e in ev):
            raise RuntimeError("VIGEM_ERROR_BUS_NOT_FOUND")
    trust = n.TrustStore(os.path.join(tempfile.mkdtemp(), "trust.json"))
    trust.trust("phone1", "Test Phone")
    logs = []
    srv = n.NetServer("TestPC", trust, flaky, lambda *a: True, log=logs.append, port=0, host="127.0.0.1").start()
    try:
        p = Phone(srv.port)
        assert p.line().startswith("OK TestPC")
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
        second = n.NetServer("Other", srv.trust, lambda e, p: None, lambda *a: True, log=lambda m: None,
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


# ---- split-screen: several phones, players, extra controllers, versions ----

PAD = bytes([3]) + bytes(13)


def test_each_phone_is_its_own_player_and_gets_its_own_rumble():
    srv, events, logs, trust = make_server()
    try:
        a = Phone(srv.port, "phoneA", "Alice")                            # players are numbered in the
        assert a.line() == "WAIT" and a.line().startswith("OK TestPC")    # order they connect
        b = Phone(srv.port, "phoneB", "Bob")
        assert b.line() == "WAIT" and b.line().startswith("OK TestPC")
        fa, fb = a.frames(0.5), b.frames(0.5)
        assert bytes([10, 1]) in fa and bytes([10, 2]) in fb              # told their player numbers
        a.send(PAD); b.send(PAD)
        assert wait_for(lambda: (("pad", bytes(13)), 1) in srv.routed and (("pad", bytes(13)), 2) in srv.routed)
        b.send(kb(0, 0x04))                                                # keyboard: shared, from any phone
        assert wait_for(lambda: ("key", 0x04, True) in events)
        srv.send_rumble(200, 10, player=2)
        assert bytes([4, 200, 10]) in b.frames(0.6) and bytes([4, 200, 10]) not in a.frames(0.6)
        assert sorted(p for _, p, _, _ in srv.phones()) == [1, 2]
    finally:
        srv.stop()


def test_reconnecting_phone_keeps_its_player_number():
    srv, *_ = make_server()
    try:
        trust = srv.trust
        trust.trust("phoneA", "A"); trust.trust("phoneB", "B")
        a = Phone(srv.port, "phoneA"); a.line()
        b = Phone(srv.port, "phoneB"); b.line()
        assert wait_for(lambda: sorted(p for _, p, _, _ in srv.phones()) == [1, 2])
        a.s.close()                                                        # Alice's Wi-Fi drops
        assert wait_for(lambda: [p for _, p, _, _ in srv.phones()] == [2])
        assert wait_for(lambda: (("player_gone",), 1) in srv.routed)        # her controller went neutral
        a2 = Phone(srv.port, "phoneA"); a2.line()
        assert bytes([10, 1]) in a2.frames(0.5)                            # and she's player 1 again
    finally:
        srv.stop()


def test_two_phones_with_the_same_id_dont_knock_each_other_off():
    """A phone set up by copying another carries the same id: both must stay connected, as two players."""
    srv, events, logs, trust = make_server()
    try:
        trust.trust("same", "Phone")
        a = Phone(srv.port, "same", "Phone A"); a.line()
        assert wait_for(lambda: len(srv.phones()) == 1)
        # the second phone comes from another address (127.0.0.2 is still this machine)
        b_sock = socket.create_connection(("127.0.0.1", srv.port), timeout=5, source_address=("127.0.0.2", 0))
        b = Phone.__new__(Phone); b.s = b_sock; b.buf = b""
        b.s.sendall(b"HELLO 1 same v=2.2.0 Phone B\n"); b.line()
        a.send(bytes([0]))                                              # A is alive
        assert wait_for(lambda: len(srv.phones()) == 2), srv.phones()
        time.sleep(1.5)
        a.send(bytes([0])); b.send(bytes([0]))
        assert sorted(p for _, p, _, _ in srv.phones()) == [1, 2]       # still both there, players 1 and 2
        assert any("share an id" in l for l in logs)
    finally:
        srv.stop()


def test_changing_the_player_order():
    srv, *_ = make_server()
    try:
        srv.trust.trust("a", "A"); srv.trust.trust("b", "B")
        a = Phone(srv.port, "a", "Alice"); a.line(); assert bytes([10, 1]) in a.frames(0.5)
        b = Phone(srv.port, "b", "Bob"); b.line(); assert bytes([10, 2]) in b.frames(0.5)
        assert [(p, name) for p, name, _ in srv.players()] == [(1, "Alice"), (2, "Bob")]
        assert srv.swap_players(1, 2)
        assert bytes([10, 2]) in a.frames(0.6) and bytes([10, 1]) in b.frames(0.6)   # each is told its new number
        assert wait_for(lambda: (("player_gone",), 1) in srv.routed and (("player_gone",), 2) in srv.routed)  # nothing stuck
        b.send(bytes([3]) + bytes(13))
        assert wait_for(lambda: (("pad", bytes(13)), 1) in srv.routed)              # Bob's controller is player 1 now
        a.s.close()
        a2 = Phone(srv.port, "a", "Alice"); a2.line()
        assert bytes([10, 2]) in a2.frames(0.6)                                       # and it sticks across a reconnect
        assert not srv.swap_players(1, 1) and not srv.swap_players(0, 5)
    finally:
        srv.stop()


def test_a_phone_asks_for_a_player_number():
    srv, *_ = make_server()
    try:
        srv.trust.trust("a", "A"); srv.trust.trust("b", "B")
        a = Phone(srv.port, "a", "Alice"); a.line(); assert bytes([10, 1]) in a.frames(0.5)
        b = Phone(srv.port, "b", "Bob"); b.line(); assert bytes([10, 2]) in b.frames(0.5)
        b.send(bytes([14, 0, 1]))                                                   # Bob: "make me player 1"
        assert bytes([10, 1]) in b.frames(0.8) and bytes([10, 2]) in a.frames(0.8)  # they swap, both are told
        assert [(p, name) for p, name, _ in srv.players()] == [(1, "Bob"), (2, "Alice")]
        b.send(bytes([14, 0, 3]))                                                   # a free number: Bob just moves
        assert bytes([10, 3]) in b.frames(0.8)
        b.send(bytes([14, 0, 9])); b.send(bytes([14, 7, 1]))                        # nonsense: ignored
        time.sleep(0.3)
        assert [(p, name) for p, name, _ in srv.players()] == [(2, "Alice"), (3, "Bob")]
    finally:
        srv.stop()


def test_laser_pointer_frames_and_hidden_when_the_phone_leaves():
    d = n.InputDecoder()
    assert d.decode(bytes([13, 0xFF, 0x7F, 0x00, 0x00, 1]))[0][0] == "pointer"
    ev = d.decode(bytes([13, 0xFF, 0xFF, 0xFF, 0x7F, 1]))[0]
    assert ev[1] == 1.0 and abs(ev[2] - 0.5) < 0.001 and ev[3] is True
    assert d.decode(bytes([13, 1, 2])) == []                                      # malformed: ignored
    assert ("pointer", 0.5, 0.5, False) in d.release_all()                         # phone gone mid-presentation
    assert d.release_all() == []
    import sillypad_laser as L
    assert L.place(0.5, 0.5, 1920, 1080) == (960 - 23, 540 - 23)
    assert L.place(-1, 2, 1920, 1080) == (-23, 1079 - 23)                         # clamped to the screen


def test_extra_controllers_on_one_phone_become_more_players():
    srv, *_ = make_server()
    try:
        srv.trust.trust("phoneA", "A")
        a = Phone(srv.port, "phoneA"); a.line()
        a.send(bytes([11, 1]) + bytes(13))                                 # second controller on Alice's phone
        assert wait_for(lambda: (("pad", bytes(13)), 2) in srv.routed)
        assert srv.phones()[0][3] == [2]
        srv.send_rumble(90, 40, player=2)
        assert bytes([12, 1, 90, 40]) in a.frames(0.6)                      # rumble for that controller
    finally:
        srv.stop()


def test_five_players_then_a_sixth_gets_no_controller_but_keyboard_and_mouse_still_work():
    srv, events, logs, trust = make_server()
    try:
        phones = []
        for i in range(6):
            trust.trust(f"p{i}", f"P{i}")
            ph = Phone(srv.port, f"p{i}"); ph.line(); phones.append(ph)
        assert bytes([10, 5]) in phones[4].frames(0.6)                      # the fifth phone: player 5
        assert bytes([10, 0]) in phones[5].frames(0.6)                      # the sixth: no slot, player 0
        phones[5].send(kb(0, 0x05))
        assert wait_for(lambda: ("key", 0x05, True) in events)
        assert any("no controller slot left" in l for l in logs)
    finally:
        srv.stop()


def test_a_layout_switch_can_go_to_just_one_player():
    srv, events, logs, trust = make_server()
    try:
        phones = []
        for i in range(2):
            trust.trust(f"p{i}", f"P{i}")
            ph = Phone(srv.port, f"p{i}"); ph.line(); phones.append(ph)
        assert wait_for(lambda: srv.device_of(2) == "p1")
        assert srv.send_switch_layout_to(2, "Second screen", "Grand Adventures")
        assert bytes([5]) + b"Second screen\nGrand Adventures" in phones[1].frames(0.6)
        assert not any(f.startswith(bytes([5])) for f in phones[0].frames(0.4))
    finally:
        srv.stop()


def test_versions_are_exchanged_and_older_apps_noted():
    srv, events, logs, trust = make_server()
    try:
        trust.trust("old", "Old phone"); trust.trust("noversion", "Very old phone")
        p = Phone(srv.port, "old", "Old phone", version="1.4.0")
        assert p.line().endswith("\tv=" + n.VERSION)                      # the bridge says its version
        assert wait_for(lambda: any("app 1.4.0 is older" in l for l in logs))
        q = Phone(srv.port, "noversion", "Very old phone", version="")    # apps before 1.6 send none
        assert q.line().startswith("OK TestPC")
        assert wait_for(lambda: len(srv.phones()) == 2)
        assert n.version_tuple("1.10.0") > n.version_tuple("1.9.3") and n.version_tuple("junk") == (0,)
    finally:
        srv.stop()


def test_bass_is_wanted_while_any_phone_wants_it():
    srv, *_ = make_server()
    try:
        srv.trust.trust("a", "A"); srv.trust.trust("b", "B")
        a = Phone(srv.port, "a"); a.line(); b = Phone(srv.port, "b"); b.line()
        a.send(bytes([9, 1]))
        assert wait_for(lambda: srv.routed and srv.routed[-1] == (("bass_wanted", True), 0))
        srv.send_bass(1.0)
        assert bytes([8, 255]) in a.frames(0.5) and bytes([8, 255]) not in b.frames(0.5)
        a.s.close()                                                        # the only phone that wanted it left
        assert wait_for(lambda: srv.routed[-1] == (("bass_wanted", False), 0))
    finally:
        srv.stop()


def test_trust_store_persists():
    path = os.path.join(tempfile.mkdtemp(), "t.json")
    t1 = n.TrustStore(path)
    t1.trust("p", "Phone")
    t2 = n.TrustStore(path)
    assert t2.bridge_id == t1.bridge_id and t2.trusted("p")


def test_one_question_per_phone_even_when_it_retries():
    """The phone gives up waiting after a minute and reconnects: that must not open another pop-up."""
    asked = []
    answer = threading.Event()

    def approve(pid, name):
        asked.append(pid)
        answer.wait(5)                     # the question sits on the PC screen
        return True
    srv, events, logs, trust = make_server(approve)
    try:
        socks = []
        for _ in range(3):                 # the first try, then two retries while the question is still up
            c = socket.create_connection(("127.0.0.1", srv.port), timeout=5)
            c.sendall(b"HELLO 1 phoneX v=2.1.0 Pixel\n")
            assert c.recv(5) == b"WAIT\n"
            socks.append(c)
            time.sleep(0.2)
        assert asked == ["phoneX"], asked  # asked once
        answer.set()                       # you click Yes
        for c in socks:
            line = c.recv(100)
            assert line.startswith(b"OK"), line
        assert trust.trusted("phoneX")
        for c in socks:
            c.close()
    finally:
        srv.stop()


def test_retry_after_a_no_asks_again():
    """After "No", a later attempt (you tapped to try again) gets a fresh question."""
    asked = []
    srv, events, logs, trust = make_server(lambda pid, name: asked.append(pid) or False)
    try:
        for _ in range(2):
            c = socket.create_connection(("127.0.0.1", srv.port), timeout=5)
            c.sendall(b"HELLO 1 phoneY Pixel\n")
            assert c.recv(5) == b"WAIT\n"
            assert c.recv(100).startswith(b"DENIED")
            c.close()
        assert asked == ["phoneY", "phoneY"]
    finally:
        srv.stop()


def test_a_batch_of_input_is_merged_but_nothing_that_matters_is_lost():
    pad = lambda buttons, lx: bytes([buttons, 0, 0]) + struct.pack("<hhhh", lx, 0, 0, 0) + bytes(2)
    ev = [("move", 3, 1), ("pad", pad(0, 10)), ("move", 2, -1), ("pad", pad(0, 20)), ("wheel", 1, 0), ("wheel", 1, 0),
          ("pad", pad(1, 30)), ("pad", pad(0, 40)), ("move", 1, 1), ("button", 0, True), ("move", 5, 5), ("button", 0, False),
          ("pad_extra", 1, pad(0, 1)), ("pad_extra", 2, pad(0, 2)), ("pad_extra", 1, pad(0, 3)), ("key", 4, True), ("key", 4, False)]
    out = n.coalesce(ev)
    assert out[0] == ("move", 6, 1)                                      # moves before the click add up
    pads = [e[1] for e in out if e[0] == "pad"]
    assert pads == [pad(0, 20), pad(1, 30), pad(0, 40)]                  # the A tap survives; in-between sticks go
    assert ("wheel", 2, 0) in out
    assert out.index(("button", 0, True)) < out.index(("move", 5, 5)) < out.index(("button", 0, False))   # order kept
    assert [e for e in out if e[0] == "pad_extra"] == [("pad_extra", 1, pad(0, 3)), ("pad_extra", 2, pad(0, 2))]
    assert out[-2:] == [("key", 4, True), ("key", 4, False)]


def test_a_busy_pc_never_falls_behind_two_phones():
    """Two phones streaming the touchpad and sticks to a PC that's slow to apply input: no backlog builds up."""
    calls, moved, lock = [], {}, threading.Lock()

    def slow(ev, player=1):                                                # e.g. a busy controller driver
        time.sleep(0.004)
        with lock:
            calls.append(len(ev))
            for e in ev:
                if e[0] == "move":
                    moved[player] = moved.get(player, 0) + e[1]
    trust = n.TrustStore(os.path.join(tempfile.mkdtemp(), "trust.json"))
    srv = n.NetServer("TestPC", trust, slow, lambda pid, name: True, log=lambda *_: None, port=0, host="127.0.0.1").start()
    try:
        phones = [Phone(srv.port, f"phone{i}") for i in (1, 2)]
        for p in phones:
            p.line()
        pad = bytes(13)
        for _ in range(250):                                               # ~2.5 s of input at 100 Hz, sent as fast as possible
            for p in phones:
                p.send(bytes([n.ID_MOUSE, 0, 2, 0, 0, 0]))
                p.send(bytes([n.ID_GAMEPAD]) + pad)
        sent_at = time.time()
        assert wait_for(lambda: sum(moved.values()) == 2 * 250 * 2, timeout=5), moved
        caught_up = time.time() - sent_at
        assert caught_up < 0.6, f"took {caught_up:.2f} s to catch up"
        assert len(calls) < 400, f"{len(calls)} batches for 1000 reports: not merged"
    finally:
        srv.stop()


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
