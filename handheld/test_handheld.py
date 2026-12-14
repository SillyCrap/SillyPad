"""SillyPad Handheld against the real bridge server: run with  python3 handheld/test_handheld.py"""
import os
import sys
import tempfile
import threading
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.path.insert(0, os.path.join(HERE, "..", "bridge"))
import handheld_core as h  # noqa: E402
import sillypad_net as n  # noqa: E402
import sillypad_bridge as b  # noqa: E402  (only its gamepad report decoding)


def wait_for(cond, timeout=5):
    end = time.time() + timeout
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.02)
    return False


def server(approve=lambda pid, name: True):
    routed = []
    trust = n.TrustStore(os.path.join(tempfile.mkdtemp(), "t.json"))
    srv = n.NetServer("TestPC", trust, lambda ev, player=1: routed.extend((e, player) for e in ev), approve,
                      log=lambda *a: None, port=0, host="127.0.0.1").start()
    return srv, routed, trust


def test_report_matches_what_the_bridge_reads():
    r = h.pad_report(dict(buttons={"a", "rb", "guide"}, dpad={"up", "right"}, lx=1.0, ly=-0.5, rx=0, ry=1.0, lt=1.0, rt=0.5))
    assert len(r) == 13
    s = b.parse_gamepad(r)
    x = b.XB
    assert s["buttons"] == x["A"] | x["RB"] | x["GUIDE"] | x["UP"] | x["RIGHT"]
    assert s["lx"] == 32767 and s["ly"] == 16384 and s["ry"] == -32767     # down is +y on the handheld, up on Xbox
    assert s["lt"] == 255 and s["rt"] == 128
    assert b.parse_gamepad(h.pad_report({})) == dict(buttons=0, lt=0, rt=0, lx=0, ly=0, rx=0, ry=0)


def test_found_approved_plays_and_rumbles():
    asked = threading.Event()
    def approve(pid, name):
        asked.set(); time.sleep(0.5); return True                        # the PC's "allow this device?" question
    srv, routed, trust = server(approve)
    try:
        found = h.discover(timeout=1.0, port=srv.port)
        assert any(f[1] == srv.port and f[3] == "TestPC" for f in found), found
        status, players, rumbles = [], [], []
        link = h.Link("127.0.0.1", srv.port, on_status=lambda t, c: status.append((t, c)), on_player=players.append,
                      on_rumble=lambda bg, sm: rumbles.append((bg, sm)), dev_id="hhtest", name="Kid's Deck").start()
        assert wait_for(lambda: players == [1]), (status, players)
        assert asked.is_set() and any("Allow" in t for t, _ in status) and status[-1] == ("Connected to TestPC", True)
        rep = h.pad_report(dict(buttons={"b"}, lx=0.5))
        link.send_pad(rep)
        assert wait_for(lambda: (("pad", rep), 1) in routed)
        srv.send_rumble(255, 51, player=1)
        assert wait_for(lambda: rumbles and abs(rumbles[-1][0] - 1.0) < 0.01 and abs(rumbles[-1][1] - 0.2) < 0.01)
        assert srv.phones()[0][0] == "Kid's Deck"
        # the PC goes away and comes back: the handheld reconnects by itself, same player, no new question
        port = srv.port
        srv.stop(); asked.clear()
        assert wait_for(lambda: status[-1][1] is False)
        srv2 = None
        for _ in range(50):                                   # the old socket takes a moment to let go of the port
            try:
                srv2 = n.NetServer("TestPC", trust, lambda ev, player=1: routed.extend((e, player) for e in ev), approve,
                                   log=lambda *a: None, port=port, host="127.0.0.1").start()
                break
            except OSError:
                time.sleep(0.2)
        assert srv2 is not None
        try:
            assert wait_for(lambda: status[-1] == ("Connected to TestPC", True), timeout=10), status[-3:]
            assert not asked.is_set()
        finally:
            link.stop(); srv2.stop()
    finally:
        srv.stop()


def test_the_trackpad_is_the_pcs_mouse():
    srv, routed, trust = server()
    try:
        players = []
        link = h.Link("127.0.0.1", srv.port, on_player=players.append, dev_id="deckm", name="Deck").start()
        assert wait_for(lambda: players == [1])
        link.send_mouse(0, 300, -20)                                            # a big swipe: split into steps
        link.send_mouse(1)                                                      # click (trackpad press)
        link.send_mouse(0, wheel=2)                                             # release, and a scroll
        assert wait_for(lambda: sum(e[1] for e, _ in routed if e[0] == "move") == 300)
        assert sum(e[2] for e, _ in routed if e[0] == "move") == -20
        assert wait_for(lambda: (("button", 0, True), 1) in routed and (("button", 0, False), 1) in routed)
        assert wait_for(lambda: any(e[0] == "wheel" and e[1] == 2 for e, _ in routed))
        link.stop()
    finally:
        srv.stop()


def test_a_deck_and_a_phone_are_players_1_and_2_and_can_swap():
    srv, routed, trust = server()
    try:
        deck_players, phone_players = [], []
        deck = h.Link("127.0.0.1", srv.port, on_player=deck_players.append, dev_id="deck1", name="Deck 1").start()
        assert wait_for(lambda: deck_players == [1])
        phone = h.Link("127.0.0.1", srv.port, on_player=phone_players.append, dev_id="deck2", name="Deck 2").start()
        assert wait_for(lambda: phone_players == [2])
        srv.swap_players(1, 2)
        assert wait_for(lambda: deck_players[-1] == 2 and phone_players[-1] == 1)
        deck.stop(); phone.stop()
    finally:
        srv.stop()


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
