"""The taskbar popup: placement, the sky, what the pets say, and (with a screen) the real panel's buttons.
Run:  python bridge/test_panel.py   (the window parts are skipped where there's no display)"""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import sillypad_panel as sp  # noqa: E402


def test_it_sits_by_the_tray_whichever_edge_the_taskbar_is_on():
    screen, size = (1920, 1080), (384, 500)
    assert sp.place_panel(screen, (0, 0, 1920, 1032), size) == (1920 - 384 - 12, 1032 - 500 - 12)      # bottom
    assert sp.place_panel(screen, (0, 48, 1920, 1080), size) == (1920 - 384 - 12, 48 + 12)             # top
    assert sp.place_panel(screen, (60, 0, 1920, 1080), size) == (60 + 12, 1080 - 500 - 12)             # left
    assert sp.place_panel(screen, (0, 0, 1860, 1080), size) == (1860 - 384 - 12, 1080 - 500 - 12)      # right


def test_the_sky_follows_the_clock():
    noon, night, dusk = sp.sky(12.5), sp.sky(1.0), sp.sky(19.0)
    assert noon[4][0] == "sun" and noon[3] == 0 and night[4][0] == "moon" and night[3] == 1
    assert dusk[4][2] < 0.3                                                   # the sun low at dusk


def test_what_the_pets_say():
    assert "Pixel" in sp.speech("approve", "", [], "Pixel")[1]
    assert sp.speech("connected", "", [(1, "a", 0), (2, "b", 0)], None)[1].startswith("2 players")
    assert "Waiting" in sp.speech("waiting", "", [], None)[1]
    assert all(len(l) <= 30 for l in sp.wrap("Waiting for a phone… open SillyPad on it and pick this PC.", 30))
    rows = sp.player_rows([(2, "Deck", 0), (1, "Pixel", 0), (3, "Pixel", 1)])
    assert [r[0] for r in rows] == [1, 2, 3] and rows[0][3] is False and rows[2][2] == "extra controller 2"


class Model:
    version = "test"
    def __init__(self):
        self.ap, self.answered, self.stopped, self.sh = "Pixel", [], 0, [("Pixel", "melonDS")]
        self.vals = {"pad_type": "auto", "rumble": True, "startup": False, "update_check": True, "pet_sounds": False}
    def status(self): return ("approve" if self.ap else "connected"), ""
    def players(self): return [(1, "Pixel", 0)]
    def swap(self, a, b): pass
    def approving(self): return self.ap
    def answer(self, ok): self.answered.append(ok); self.ap = None
    def update(self): return None
    def get(self, k): return self.vals[k]
    def set(self, k, v): self.vals[k] = v
    def pc_name(self): return "TESTPC"
    def devices(self): return []
    def sharing(self): return self.sh
    def stop_sharing(self): self.stopped += 1; self.sh = []
    def open_rules(self, r): pass
    def open_phones(self, r): pass
    def open_log(self): pass
    def open_update(self): pass
    def quit(self): pass


def test_the_real_panel_asks_shows_sharing_and_closes():
    if sys.platform != "win32" and not os.environ.get("DISPLAY"):
        print("  (no display: skipped)"); return
    m = Model()
    pn = sp.Panel(m).start()
    assert pn.root is not None
    time.sleep(1.0)
    assert pn.visible, "a phone at the door opens the panel by itself"

    def click(label):
        # the button's place, from the panel's own hit list (as a click there would find it)
        done = []
        def go():
            for x0, y0, x1, y1, key in pn.hit_keys:
                if key == label:
                    pn._click(type("E", (), {"x": (x0 + x1) // 2, "y": (y0 + y1) // 2})()); done.append(1); return
        pn.call(go)
        for _ in range(50):
            if done: return True
            time.sleep(0.05)
        return False

    assert click("Allow") and m.answered == [True]
    time.sleep(0.3)
    assert click("Stop") and m.stopped == 1
    pn.hide(); time.sleep(0.5)                                     # (a click right after closing is the same tray click)
    assert not pn.visible
    pn.toggle(); time.sleep(0.6)
    assert pn.visible, "the tray click opens it again"
    pn.call(pn.root.destroy)


def test_auto_controller_picker_hit_regions_and_choices():
    class Recorder:
        f_small=None
        def __init__(self):self.hits=[];self.hit_keys=[];self.labels=[]
        def _rrect(self,*args):pass
        def _text(self,x,y,label,*args,**kwargs):self.labels.append(label)
        def _hit(self,*args):self.hits.append(args)
        def px(self,value):return value
    m=Model();r=Recorder()
    sp.Panel._controller_picker(r,m,20,16)
    assert r.labels==["Auto","Xbox","PlayStation"]
    assert len(r.hits)==3
    assert r.hits[0][2]<r.hits[1][0] and r.hits[1][2]<r.hits[2][0]
    for hit,key in zip(r.hits,("auto","x360","ds4")):
        hit[-1]()
        assert m.get("pad_type")==key


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
