"""Steam Deck / Linux: one bridge at a time, the newest. Run:  python3 bridge/linux/test_takeover_linux.py"""
import os
import subprocess
import sys
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path[:0] = [HERE, os.path.dirname(HERE)]
import sillypad_install as inst  # noqa: E402
import sillypad_net as net  # noqa: E402


def fake_bridge(body):
    """A process that looks like a bridge (its script is called sillypad_bridge_linux.py)."""
    d = tempfile.mkdtemp()
    path = os.path.join(d, "sillypad_bridge_linux.py")
    open(path, "w").write(f"import sys, time\nsys.path.insert(0, {os.path.dirname(HERE)!r})\n{body}\n")
    return subprocess.Popen([sys.executable, path])


def wait(cond, secs=10):
    end = time.time() + secs
    while time.time() < end:
        if cond():
            return True
        time.sleep(0.1)
    return False


def test_an_old_bridge_started_by_hand_is_found_and_stopped():
    old = fake_bridge("time.sleep(600)")                       # too old to answer: just holds on
    try:
        assert wait(lambda: any(p == old.pid for p, _, _ in inst.find_bridges_linux()))
        assert inst.running_version() is None
        assert inst.stop_linux_bridges(log=lambda *a: None)
        assert wait(lambda: old.poll() is not None)
    finally:
        old.kill()


def test_a_newer_running_bridge_is_left_alone_and_a_new_one_leaves_politely():
    newer = fake_bridge("import sillypad_install as i, os\n"
                        "i.ControlServer('9.9.9', on_show=lambda: None, on_quit=lambda: os._exit(0)).start()\n"
                        "time.sleep(600)")
    try:
        assert wait(lambda: inst.running_version() == "9.9.9")
        assert inst.decide(net.VERSION, inst.running_version()) == "show"      # don't downgrade it
        assert inst.stop_linux_bridges(log=lambda *a: None)                     # asked to QUIT: it goes
        assert wait(lambda: newer.poll() is not None)
        assert inst.running_version() is None
    finally:
        newer.kill()


def test_the_bridge_is_recognised_by_its_command_line():
    assert inst.is_linux_bridge("/usr/bin/python3 /home/deck/.local/share/sillypad/sillypad_bridge_linux.py")
    assert inst.is_linux_bridge("python3 phonepad_bridge_linux.py")
    assert not inst.is_linux_bridge("python3 sillypad_handheld.py")
    assert not inst.is_linux_bridge("steam -gamepadui")


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_"):
            fn()
            print("ok", name)
