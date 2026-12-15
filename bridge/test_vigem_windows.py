"""Windows CI: the controller driver installs from the bridge, in one step, from the installer it ships with.
(CI machines have no ViGEmBus. This runs the bridge's own install, then makes a virtual Xbox controller.)"""
import os
import sys

if sys.platform != "win32":
    print("skipped (Windows only)")
    sys.exit(0)

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import sillypad_install as inst  # noqa: E402

msi = inst.vigem_installer()
assert msi and os.path.exists(msi), "the ViGEmBus installer should ship inside vgamepad"
print("ok the installer ships with the bridge:", msi)
before = inst.driver_works(wait=0, log=print)
print("driver before:", before)
assert inst.install_vigem(log=print), "the install should succeed"
assert inst.driver_works(wait=90, log=print), "after installing, a virtual Xbox controller should work"
print("ok installed: a virtual Xbox controller works")
