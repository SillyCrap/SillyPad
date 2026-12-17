"""SillyPad Handheld against the real bridge server: run with  python3 handheld/test_handheld.py"""
import os
os.environ.setdefault("SILLYPAD_NO_UPDATE_CHECK", "1")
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


def test_second_screen_shows_a_window_and_touches_click_there():
    import io
    import handheld_screen as hs
    import sillypad_screen as sc
    from PIL import Image, ImageDraw
    touches = []

    class Fake:                                                     # a fake PC with an emulator window
        def windows(self):
            return [("7", "melonDS 1.0"), ("8", "Notepad")]
        def rect(self, wid):
            return (100, 50, 356, 434) if wid == "7" else None
        def grab(self, rect):
            img = Image.new("RGB", (rect[2] - rect[0], rect[3] - rect[1]), (0, 0, 255) if rect[1] > 50 else (255, 0, 0))
            ImageDraw.Draw(img).rectangle([0, 0, 20, 20], fill=(255, 255, 255))
            return img
        def touch(self, action, x, y):
            touches.append((action, x, y))

    trust = n.TrustStore(os.path.join(tempfile.mkdtemp(), "t.json"))
    trust.trust("deckscreen", "Deck")
    srv = n.NetServer("TestPC", trust, lambda *a: None, lambda *a: True, log=lambda *a: None, port=0, host="127.0.0.1",
                      on_screen=sc.screen_handler(Fake, log=lambda *a: None)).start()
    try:
        frames, lists = [], []
        cl = hs.ScreenClient("127.0.0.1", srv.port, "deckscreen", on_frame=frames.append, on_list=lists.append).start()
        assert wait_for(lambda: lists and ("7", "melonDS 1.0") in lists[-1]), lists
        cl.show("7", "melonDS 1.0", crop="bottom")                      # the DS bottom screen
        assert wait_for(lambda: len(frames) >= 1)
        img = Image.open(io.BytesIO(frames[-1])).convert("RGB")
        assert abs(img.size[0] / img.size[1] - 256 / 192) < 0.05, img.size                         # the bottom half's shape
        assert img.getpixel((img.size[0] // 2, img.size[1] // 2))[2] > 200                       # blue: the bottom half
        for _ in range(3):
            cl.ack()                                                    # shown: keep them coming
        n_before = len(frames)
        assert wait_for(lambda: len(frames) > n_before)
        cl.touch(hs.TOUCH_DOWN, 0.5, 0.5); cl.touch(hs.TOUCH_UP, 0.5, 0.5)
        assert wait_for(lambda: len(touches) >= 2)
        a, x, y = touches[0]
        assert a == hs.TOUCH_DOWN and abs(x - 228) <= 2 and abs(y - 338) <= 2, touches   # middle of the bottom half, on the PC
        cl.stop()
        # a handheld the PC hasn't allowed can't see its screen
        denied = []
        stranger = hs.ScreenClient("127.0.0.1", srv.port, "nobody", on_status=denied.append).start()
        assert wait_for(lambda: denied, timeout=5)
        stranger.stop()
    finally:
        srv.stop()


def test_gyro_mouse_maths():
    import handheld_gyro as g
    m = g.GyroMouse()
    assert m.step(0, 0.5, 0, 0.1)[0] < 0                     # turn left (yaw +): the pointer goes left
    m.reset()
    assert m.step(0.5, 0, 0, 0.1)[1] < 0                     # top tipped back toward you (pitch +): aim up
    m.reset()
    assert m.step(0.01, -0.015, 0.01, 0.5) == (0, 0)         # a still hand: nothing
    m.reset()
    total = [0, 0]
    for _ in range(100):                                      # slow turns add up instead of rounding away
        dx, dy = m.step(0, -0.03, 0, 1 / 120)
        total[0] += dx; total[1] += dy
    assert abs(total[0] - 0.01 * 900 * 100 / 120) <= 1, total
    assert total[1] == 0


def test_no_gyro_is_quietly_nothing():
    import handheld_gyro as g
    os.environ.setdefault("SDL_VIDEODRIVER", "dummy")
    import pygame
    from pygame._sdl2 import controller as sdlc
    pygame.init(); sdlc.init()
    gy = g.SdlGyro(0)                                         # no controller here at all
    assert not gy.ok and gy.read() is None
    gy.close()
    assert not g.SdlGyro(0, sdl=object()).ok                  # an SDL without sensor calls


def test_l3_r3_turns_on_the_gyro_mouse_and_tilting_moves_the_pcs_pointer():
    os.environ["SDL_VIDEODRIVER"] = "dummy"
    import pygame
    import sillypad_handheld as app_mod
    held = set()

    class Pad:                                                # a pretend Deck: the sticks clicked in on request
        def get_button(self, b): return app_mod.SDL_BUTTONS.get(b) in held
        def get_axis(self, a): return 0
        def rumble(self, *a): pass

    class Gyro:
        rate = (0.0, 0.0, 0.0)
        def read(self): return self.rate
        def close(self): pass

    srv, routed, trust = server()
    app = app_mod.App(fullscreen=False)
    try:
        app.pad, app.gyro = Pad(), Gyro()
        app.find_pad = lambda: None
        players = []
        app.link = h.Link("127.0.0.1", srv.port, on_player=players.append, dev_id="deckg", name="Deck").start()
        assert wait_for(lambda: players == [1])

        def run(seconds):
            end = time.time() + seconds
            while time.time() < end:
                app.step(); time.sleep(1 / 120)

        def moved():
            return sum(e[1] for e, _ in routed if e[0] == "move")

        app.gyro.rate = (0.0, -1.0, 0.0)                      # turning right…
        run(0.2)
        assert moved() == 0 and not app.gyro_on              # …does nothing until it's turned on
        held |= {"l3", "r3"}; run(0.05); held.clear(); run(0.05)
        assert app.gyro_on
        run(0.3)
        assert wait_for(lambda: moved() > 100), moved()       # ~1 rad/s for 0.3 s at 900 px/rad
        held |= {"l3", "r3"}; run(0.05); held.clear()
        assert not app.gyro_on
        time.sleep(0.2); before = moved(); run(0.3); time.sleep(0.2)
        assert moved() == before                              # off again: still
        app.link.stop()
    finally:
        app.link = None
        pygame.quit()
        srv.stop()


def test_update_finds_a_newer_release_and_swaps_the_program():
    import io, json, tarfile, tempfile
    import handheld_update as u
    assert u.is_newer("v2.4.1", "2.4.0") and u.is_newer("2.5", "2.4.9") and not u.is_newer("v2.4.0", "2.4.0")
    release = {"tag_name": "v9.9.9", "assets": [{"name": "SillyPadHandheld-SteamDeck.tar.gz", "browser_download_url": "deck"},
                                                {"name": "SillyPadHandheld.exe", "browser_download_url": "win"}]}
    tag, url = u.latest(lambda url_, timeout: json.dumps(release).encode())
    assert tag == "v9.9.9" and url in ("deck", "win")
    buf = io.BytesIO()                                        # a pretend Deck download
    with tarfile.open(fileobj=buf, mode="w:gz") as tf:
        for name, data in (("SillyPadHandheld-SteamDeck/SillyPadHandheld", b"NEW PROGRAM"),
                           ("SillyPadHandheld-SteamDeck/install_steamdeck.sh", b"#!/bin/bash")):
            ti = tarfile.TarInfo(name); ti.size = len(data); tf.addfile(ti, io.BytesIO(data))
    d = tempfile.mkdtemp()
    prog = os.path.join(d, "SillyPadHandheld.bin")
    open(prog, "wb").write(b"OLD")
    u.swap_in_deck(buf.getvalue(), prog)
    assert open(prog, "rb").read() == b"NEW PROGRAM" and os.access(prog, os.X_OK)
    assert open(os.path.join(d, "install_steamdeck.sh"), "rb").read() == b"#!/bin/bash"
    up = u.Updater(fetch=lambda url_, timeout: json.dumps(release).encode() if "api" in url_ else b"", discover=lambda t: [])
    up._check()
    assert up.state == "available" and "9.9.9" in up.note


def test_side_panel_taps_connect_stop_and_quit_and_never_reach_the_pc():
    os.environ["SDL_VIDEODRIVER"] = "dummy"
    import pygame
    import sillypad_handheld as app_mod
    srv, routed, trust = server()
    app = app_mod.App(fullscreen=False)
    try:
        app.find_pad = lambda: None
        app.search = lambda: None
        app.bridges = [("127.0.0.1", srv.port, "pc1", "Living room PC")]
        app.draw()
        assert "connect" in app.panel_hit and "quit" in app.panel_hit and "update" in app.panel_hit
        assert "pc:0" in app.buttons_hit                       # the PC itself is tappable too
        assert not pygame.event.get_grab()                     # (a grab put taps where the hidden pointer was)
        # a tap as Steam's Game Mode sends it: a plain left click where the finger is, through the event loop
        pygame.event.post(pygame.event.Event(pygame.MOUSEBUTTONDOWN, button=1, pos=app.panel_hit["connect"].center))
        assert app.step() and app.controlling
        app.stop_controlling(); app.draw()
        assert app.click_ui(app.panel_hit["connect"].center)
        assert app.controlling
        app.draw()
        assert "stop" in app.panel_hit and "screen" in app.panel_hit and "gyro" in app.panel_hit
        assert app.click_ui(app.panel_hit["gyro"].center) and app.gyro_on
        assert not any(e[0] == "button" for e, _ in routed)    # (taps are for us, not clicks on the PC)
        assert app.click_ui(app.panel_hit["stop"].center)
        assert not app.controlling
        app.draw()
        assert app.click_ui(app.buttons_hit["pc:0"].center) and app.controlling   # tap the PC's name: connect
        app.stop_controlling(); app.draw()
        app.click_ui(app.panel_hit["quit"].center)
        assert app.step() is False
    finally:
        if app.link:
            app.link.stop()
        pygame.quit()
        srv.stop()


def test_the_bridge_hands_out_updates_only_to_its_own_devices():
    import hashlib, json, tempfile
    import sillypad_updates as up
    import handheld_update as u
    build = b"NEW HANDHELD BUILD" * 1000
    app = u.my_app()
    name = up.SOURCES[app][1]
    release = {"tag_name": "v9.9.9", "assets": [{"name": name, "url": "https://api/asset/1"}]}
    fake = lambda url, accept: build if "asset" in url else json.dumps(release).encode()
    d = tempfile.mkdtemp()
    hub = up.UpdateHub(os.path.join(d, "cache"), d, log=lambda *a: None, fetch=fake)
    hub.refresh()
    assert hub.offer(app, "2.4.4")["version"] == "9.9.9" and hub.offer(app, "9.9.9") is None
    asked = []
    trust = n.TrustStore(os.path.join(tempfile.mkdtemp(), "t.json"))
    srv = n.NetServer("TestPC", trust, lambda ev, player=1: None, lambda pid, nm: asked.append(pid) or False,
                      log=lambda *a: None, port=0, host="127.0.0.1", hub=hub).start()
    try:
        port = srv.port
        r = u._bridge_ask("127.0.0.1", port, "2.4.4")              # a stranger: the Bridge asks you, you say no
        assert r is None and asked == [h.device_id()]
        trust.trust(h.device_id(), "Deck")                          # allowed now
        found = u.from_bridges("2.4.4", discover=lambda t: [("127.0.0.1", port, "pc", "TestPC")])
        assert found and found[2] == "9.9.9"
        ver, size, digest, data = u._bridge_ask("127.0.0.1", port, "2.4.4", get=True)
        assert data == build and digest == hashlib.sha256(build).hexdigest()
        assert u._bridge_ask("127.0.0.1", port, "9.9.9") is None    # already up to date
    finally:
        srv.stop()


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
