"""The laser dot window really opens, moves and hides on Windows (run on the Windows CI runner)."""
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import sillypad_laser as L  # noqa: E402

if sys.platform != "win32":
    print("skipped (Windows only)")
    sys.exit(0)
# as in the real bridge, the taskbar popup's own window thread is running too (two at once must still work)
import sillypad_panel  # noqa: E402
import test_panel  # noqa: E402
panel = sillypad_panel.Panel(test_panel.Model()).start()
assert panel.root is not None
logs = []
o = L.LaserOverlay(log=logs.append)
for i in range(30):
    o.update(i / 30, 0.5, True)
    time.sleep(0.02)
# the dot really shows: hold it in the middle of the screen and look there
o.update(0.5, 0.5, True)
time.sleep(0.8)
from PIL import ImageGrab  # noqa: E402
import ctypes  # noqa: E402
sw, sh = ctypes.windll.user32.GetSystemMetrics(0), ctypes.windll.user32.GetSystemMetrics(1)
shot = ImageGrab.grab()
cx, cy = shot.width // 2, shot.height // 2
reds = [shot.getpixel((cx + dx, cy + dy)) for dx in range(-6, 7, 3) for dy in range(-6, 7, 3)]
red = sum(1 for r, g, b in [p[:3] for p in reds] if r > 150 and g < 110 and b < 110)
print("screen", sw, sh, "shot", shot.size, "pixels at the middle", reds[:3], "red:", red, "of", len(reds))
assert red >= len(reds) // 2, "the laser dot should be on screen, red, where the phone points"
o.update(0.5, 0.5, False)
time.sleep(0.5)

assert not o.failed, logs
assert o.thread is not None and o.thread.is_alive()
print("ok laser overlay opens, moves and hides")
