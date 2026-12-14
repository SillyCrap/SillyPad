"""Windows-only test (runs in CI on a real Windows machine): the bridge installs itself
for the current user and registers itself to start with Windows, then uninstalls cleanly."""
import os
import sys
import tempfile

if sys.platform != "win32":
    print("skipped (Windows only)")
    sys.exit(0)

home = tempfile.mkdtemp()
os.environ["SILLYPAD_HOME"] = home
sys.path.insert(0, os.path.dirname(__file__))
import sillypad_bridge as b  # noqa: E402

TEST_NAME = "SillyPadBridgeCITest"

dst = b.install_self()                                   # copies itself + adds the startup entry
assert os.path.exists(dst), "installed copy missing"
assert os.path.dirname(dst) == home
assert b.startup_entry() is not None and "--background" in b.startup_entry()
print("ok installed:", dst)
print("ok startup entry:", b.startup_entry())

b.set_startup(True, run_name=TEST_NAME)
assert b.startup_entry(TEST_NAME) is not None
b.set_startup(False, run_name=TEST_NAME)
assert b.startup_entry(TEST_NAME) is None
b.set_startup(False)                                     # clean up the real entry too
assert b.startup_entry() is None
print("ok startup entry removed")

assert b.already_running(hold=True) is False             # first instance takes the lock
assert b.already_running(hold=False) is True             # a second one sees it
print("ok single instance")

inj = b.WinInput()
import ctypes
assert ctypes.sizeof(inj.INPUT) == (40 if ctypes.sizeof(ctypes.c_void_p) == 8 else 28), ctypes.sizeof(inj.INPUT)
print("ok SendInput structure size", ctypes.sizeof(inj.INPUT))

import pystray  # noqa: E402,F401  (tray library loads on Windows)
import sillypad_tray as t  # noqa: E402
assert t.make_icon(t.COLORS["connected"]).size == (64, 64)
print("ok tray icon")
exe = t.foreground_exe()
print("ok foreground program:", repr(exe))

import pyaudiowpatch  # noqa: E402,F401  (bass rumble's audio library loads on Windows)
try:
    r = b.open_wasapi_loopback()
    r[3]()
    print("ok audio loopback opened")
except Exception as e:  # build machines often have no sound device; the bridge copes with that
    print("ok audio library loads (no sound device here:", repr(e)[:80], ")")
