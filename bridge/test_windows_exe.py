"""Windows CI, with the built SillyPadBridge.exe: the update that used to fail.

An old bridge is running from the install folder (its file locked). Running the new exe must stop it,
really replace the file, start the new one (answering with its version), add the Start menu and Apps
entries; launching it again must show the running one, not start a second; Uninstall removes it all.
Run:  python bridge/test_windows_exe.py dist/SillyPadBridge.exe"""
import os
import shutil
import subprocess
import sys
import tempfile
import time

if sys.platform != "win32":
    print("skipped (Windows only)")
    sys.exit(0)

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import sillypad_install as inst  # noqa: E402
import sillypad_net as net  # noqa: E402

new_exe = os.path.abspath(sys.argv[1])
home = tempfile.mkdtemp()
os.environ["SILLYPAD_HOME"] = home
installed = os.path.join(home, "SillyPadBridge.exe")


def wait(cond, secs, what):
    end = time.time() + secs
    while time.time() < end:
        if cond():
            return
        time.sleep(0.5)
    raise AssertionError(f"timed out: {what}")


# an "old bridge": a long-running program with the bridge's name, in the install folder (so its file is locked)
shutil.copy2(os.path.join(os.environ["SystemRoot"], "System32", "PING.EXE"), installed)
old = subprocess.Popen([installed, "-n", "600", "127.0.0.1"], stdout=subprocess.DEVNULL)
wait(lambda: any(pid == old.pid for pid, _, _ in inst.find_bridges()), 20, "the old bridge is seen")
print("ok an old bridge is running from", installed)

subprocess.run([new_exe], timeout=120)                                 # what double-clicking the download does
wait(lambda: old.poll() is not None, 30, "the old bridge stopped")
print("ok the old bridge was stopped")
wait(lambda: inst.running_version() == net.VERSION, 60, "the new bridge answers with its version")
print("ok the new bridge is running:", inst.running_version())
assert inst.file_digest(installed) == inst.file_digest(new_exe), "the installed exe wasn't replaced"
print("ok the installed file is the new one")

import winreg  # noqa: E402
with winreg.OpenKey(winreg.HKEY_CURRENT_USER, inst.UNINSTALL_KEY) as k:
    assert winreg.QueryValueEx(k, "DisplayVersion")[0] == net.VERSION
    assert "--uninstall" in winreg.QueryValueEx(k, "UninstallString")[0]
print("ok listed in Settings > Apps with Uninstall")
assert os.path.exists(inst.start_menu_shortcut()), "no Start menu entry"
print("ok Start menu entry")

pids_before = sorted(p for p, _, _ in inst.find_bridges(me=-1))
r = subprocess.run([installed], timeout=60)                           # opened again from the Start menu
time.sleep(2)
assert sorted(p for p, _, _ in inst.find_bridges(me=-1)) == pids_before, "a second bridge started"
assert inst.running_version() == net.VERSION
print("ok opening it again shows the running bridge (no second copy)")

subprocess.run([installed, "--uninstall", "--quiet"], timeout=120)    # Settings → Apps → Uninstall
wait(lambda: inst.running_version() is None and not inst.find_bridges(me=-1), 30, "the bridge stopped")
wait(lambda: not os.path.exists(home), 120, "the folder was removed")   # removed a moment after the bridge exits; CI machines can be slow
try:
    winreg.OpenKey(winreg.HKEY_CURRENT_USER, inst.UNINSTALL_KEY)
    raise AssertionError("still listed in Apps")
except FileNotFoundError:
    pass
assert not os.path.exists(inst.start_menu_shortcut())
import sillypad_bridge as b  # noqa: E402
assert b.startup_entry() is None
print("ok uninstalled: stopped, folder, Apps entry, Start menu entry and startup all gone")
