"""Installing over an old bridge, one bridge at a time, finding old ones: run with  python3 bridge/test_install.py"""
import os
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import sillypad_install as inst  # noqa: E402


def test_a_second_launch_shows_the_same_version_and_replaces_an_older_one():
    assert inst.decide("2.3.1", "2.3.1") == "show"
    assert inst.decide("2.3.1", "2.4.0") == "show"          # never downgrade a newer running bridge
    assert inst.decide("2.3.1", "2.3.0") == "replace"
    assert inst.decide("2.3.1", "1.5") == "replace"
    assert inst.decide("2.3.1", None) == "replace"           # too old to answer at all


def test_old_bridges_are_recognised_whatever_they_are_called():
    yes = [("SillyPadBridge.exe", "", r"C:\Users\k\AppData\Local\SillyPad\SillyPadBridge.exe"),
           ("SillyPadBridge (1).exe", "", r"C:\Users\k\Downloads\SillyPadBridge (1).exe"),
           ("PhonePadBridge.exe", "", r"C:\Users\k\AppData\Local\PhonePad\PhonePadBridge.exe"),
           ("pythonw.exe", r'"C:\Python\pythonw.exe" "C:\src\bridge\sillypad_bridge.py" --background', r"C:\Python\pythonw.exe")]
    no = [("bridge.exe", "", r"C:\Games\bridge.exe"), ("python.exe", "python game.py", r"C:\Python\python.exe"),
          ("SillyPadHandheld.exe", "", r"C:\Users\k\Downloads\SillyPadHandheld.exe"), ("BridgeConstructor.exe", "", r"D:\Steam\BridgeConstructor.exe")]
    for n, c, p in yes:
        assert inst.is_bridge_process(n, c, p), n
    for n, c, p in no:
        assert not inst.is_bridge_process(n, c, p), n


def test_the_installed_file_is_really_replaced_and_checked():
    d = tempfile.mkdtemp()
    src, dst = os.path.join(d, "new.exe"), os.path.join(d, "SillyPadBridge.exe")
    open(src, "wb").write(b"new bridge " * 1000)
    open(dst, "wb").write(b"old bridge")
    assert inst.replace_file(src, dst, log=lambda *a: None)
    assert open(dst, "rb").read() == open(src, "rb").read()
    assert os.path.exists(dst + ".old")                       # moved aside (a running exe can't be overwritten)
    inst.clean_old_copies(dst)
    assert not os.path.exists(dst + ".old") and os.path.exists(dst)


def test_the_running_bridge_answers_a_second_launch():
    shown, quit_ = [], []
    srv = inst.ControlServer("2.3.1", on_show=lambda: shown.append(1), on_quit=lambda: quit_.append(1), port=0).start()
    old = inst.CONTROL_PORT
    inst.CONTROL_PORT = srv.port
    try:
        assert inst.running_version() == "2.3.1"
        assert inst.ask_running("SHOW") == "OK"
        time.sleep(0.1)
        assert shown == [1]
        assert inst.ask_running("QUIT") == "OK"
        time.sleep(0.1)
        assert quit_ == [1]
        assert inst.running_version() is None                 # gone: nothing answers
    finally:
        inst.CONTROL_PORT = old
        srv.stop()


def test_versions_compare_as_numbers():
    assert inst.version_tuple("v2.10.0") > inst.version_tuple("2.9.9")
    assert inst.version_tuple("2.3") == (2, 3, 0)


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
