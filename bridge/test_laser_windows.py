"""The laser dot window really opens, moves and hides on Windows (run on the Windows CI runner)."""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import sillypad_laser as L  # noqa: E402

if sys.platform != "win32":
    print("skipped (Windows only)")
    sys.exit(0)
logs = []
o = L.LaserOverlay(log=logs.append)
for i in range(30):
    o.update(i / 30, 0.5, True)
    time.sleep(0.02)
o.update(0.5, 0.5, False)
time.sleep(0.5)
assert not o.failed, logs
assert o.thread is not None and o.thread.is_alive()
print("ok laser overlay opens, moves and hides")
