"""Tests for the Windows tray's logic: settings, game rules, DualShock 4 conversion, foreground watcher.
(run: python3 bridge/test_tray.py; the tray UI itself needs Windows)"""
import os
import sys
import tempfile

sys.path.insert(0, os.path.dirname(__file__))
import sillypad_tray as t  # noqa: E402
from sillypad_bridge import parse_gamepad  # noqa: E402
import struct  # noqa: E402


def settings():
    return t.Settings(os.path.join(tempfile.mkdtemp(), "settings.json"))


def test_settings_defaults_persist_and_bad_values():
    s = settings()
    assert s["pad_type"] == "auto" and s["rumble"] is True and s["rules"] == {}
    s.set("pad_type", "ds4"); s.set_rule("EldenRing.exe", "ds4", "Souls")
    s2 = t.Settings(s.path)
    assert s2["pad_type"] == "ds4" and s2["rules"]["eldenring.exe"] == {"pad": "ds4", "layout": "Souls"}
    with open(s.path, "w") as f:
        f.write('{"pad_type": "n64", "rules": [1, 2]}')
    s3 = t.Settings(s.path)
    assert s3["pad_type"] == "auto" and s3["rules"] == {}


def test_rules_switch_in_and_back_out():
    s = settings()
    s.set_rule("forza.exe", "", "Racing")             # keep default controller, switch phone layout
    s.set_rule("eldenring.exe", "ds4", "")            # act as DualShock 4, keep the phone's layout
    r = t.RuleEngine(s)
    assert r.on_foreground("chrome.exe") is None                       # no rule active: nothing happens
    assert r.on_foreground("Forza.exe") == ("auto", "Racing")          # case-insensitive
    assert r.on_foreground("forza.exe") is None                        # still the same game
    assert r.on_foreground("explorer.exe") is None                     # taskbar/tray click: not "leaving"
    assert r.on_foreground("eldenring.exe") == ("ds4", "")
    assert r.on_foreground("chrome.exe") == ("auto", "")               # left the game: back to defaults
    assert r.on_foreground("chrome.exe") is None


def gp(buttons=0, hat=8, lx=0, ly=0, rx=0, ry=0, lt=0, rt=0):
    return parse_gamepad(struct.pack("<HB", buttons, hat) + struct.pack("<hhhh", lx, ly, rx, ry) + bytes([lt, rt]))


def test_ds4_buttons_dpad_sticks_triggers():
    d = t.xinput_to_ds4(gp(buttons=(1 << 0) | (1 << 3) | (1 << 7) | (1 << 10)))      # A, Y, Start, Guide
    assert d["buttons"] & (1 << 5) and d["buttons"] & (1 << 7) and d["buttons"] & (1 << 13)   # ✕ △ Options
    assert d["special"] == 1                                                         # PS button
    assert d["buttons"] & 0xF == 8                                                   # d-pad centred
    assert t.xinput_to_ds4(gp(hat=3))["buttons"] & 0xF == 3                          # down-right
    c = t.xinput_to_ds4(gp())
    assert (c["lx"], c["ly"], c["rx"], c["ry"]) == (128, 127, 128, 127)              # centred sticks
    up = t.xinput_to_ds4(gp(ly=-32767))           # phone: stick pushed up (Android Y up = negative)
    assert up["ly"] == 0                           # DS4: up = 0
    down = t.xinput_to_ds4(gp(ly=32767))
    assert down["ly"] == 255
    tr = t.xinput_to_ds4(gp(lt=200, rt=10))
    assert tr["lt"] == 200 and tr["buttons"] & (1 << 10) and not tr["buttons"] & (1 << 11)


def test_foreground_watcher_reports_changes_and_last_game():
    seen, seq = [], iter(["game.exe", "game.exe", "explorer.exe", "SillyPadBridge.exe"])
    w = t.ForegroundWatcher(seen.append, get_exe=lambda: next(seq))
    for _ in range(4):
        w.poll()
    assert seen == ["game.exe", "explorer.exe", "SillyPadBridge.exe"]
    assert w.last_game == "game.exe"               # Windows' own UI and the bridge don't count


def test_update_check_and_outdated_phones():
    import json as _json
    rel = t.latest_release(fetch=lambda url: _json.dumps({"tag_name": "v1.7.0", "html_url": "https://x/rel"}).encode())
    assert rel == ("v1.7.0", "https://x/rel")
    assert t.newer_than("v1.7.0", "1.6.0") and not t.newer_than("v1.6.0", "1.6.0")
    assert t.latest_release(fetch=lambda url: (_ for _ in ()).throw(OSError("offline"))) is None
    assert t.phone_is_outdated("", "1.6.0")             # apps before 1.6 send no version
    assert t.phone_is_outdated("1.5.0", "1.6.0") and not t.phone_is_outdated("1.6.0", "1.6.0")
    assert t.Settings(os.path.join(tempfile.mkdtemp(), "s.json"))["update_check"] is True


def test_player_order_menu():
    e = t.player_order_entries([(1, "Dad's phone", 0), (2, "Kid's Deck", 0), (3, "Dad's phone", 1)])
    assert [label for label, _ in e] == ["Player 1: Dad's phone", "Player 2: Kid's Deck", "Player 3: Dad's phone (controller 2)"]
    assert e[1][1] == [("Make player 1", 2, 1), ("Make player 3", 2, 3), ("Make player 4", 2, 4), ("Make player 5", 2, 5)]
    assert t.player_order_entries([]) == []



def test_pet_sounds_are_off_unless_turned_on():
    import tempfile, os as _os
    import sillypad_tray as t
    st = t.Settings(_os.path.join(tempfile.mkdtemp(), "settings.json"))
    assert st["pet_sounds"] is False
    for n in ("stiffles_hello", "larry_hello", "stiffles_laugh", "larry_tap"):
        assert _os.path.exists(_os.path.join(_os.path.dirname(_os.path.abspath(t.__file__)), "art", "sounds", n + ".wav")), n

def test_auto_persistence_legacy_manual_and_rule_override():
    import json
    s=settings()
    for pref in ("x360","ds4","auto"):
        with open(s.path,"w") as f:json.dump({"pad_type":pref},f)
        assert t.Settings(s.path)["pad_type"]==pref
    for bad in (None, [], {}, "unknown"):
        with open(s.path,"w") as f:json.dump({"pad_type":bad},f)
        assert t.Settings(s.path)["pad_type"]=="auto"
    with open(s.path,"w") as f:json.dump({"rumble":False},f)
    assert t.Settings(s.path)["pad_type"]=="auto"
    s=t.Settings(s.path);s.set("pad_type","x360");s.set_rule("grand.exe","auto","Game")
    r=t.RuleEngine(s)
    assert r.on_foreground("grand.exe")==("auto","Game")
    assert r.on_foreground("explorer.exe") is None
    assert r.on_foreground("other.exe")==("x360","")
    assert t.Settings(s.path)["rules"]["grand.exe"]["pad"]=="auto"


def test_auto_tray_menu_three_radio_choices_and_manual_change():
    class Item:
        def __init__(self,label,action,**kw):self.label,self.action,self.kw=label,action,kw
    class Menu:
        SEPARATOR=object()
        def __init__(self,*items):self.items=items
    class FakePystray:
        MenuItem=Item
    FakePystray.Menu=Menu
    class Bridge:
        def __init__(self):self.calls=[]
        def set_pad_type(self,value):self.calls.append(value)
    app=t.TrayApp.__new__(t.TrayApp)
    app.pystray,app.settings,app.bridge=FakePystray,settings(),Bridge()
    app.rules=t.RuleEngine(app.settings)
    app.h={}
    menu=app.menu()
    prefs=next(i for i in menu.items if getattr(i,"label",None)=="Settings").action
    selector=next(i for i in prefs.items if getattr(i,"label",None)=="Controller type").action
    assert [i.label for i in selector.items]==list(t.PAD_TYPES.values())
    assert [i.kw["checked"](i) for i in selector.items]==[True,False,False]
    for key,item in zip(t.PAD_TYPES,selector.items):
        item.action()
        assert app.settings["pad_type"]==key and app.bridge.calls[-1]==key
    assert t.Settings(app.settings.path)["pad_type"]=="ds4"


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
