"""The app and the bridges must carry the same version, so their update checks agree
(run: python3 bridge/test_versions.py). Bump both together: app/build.gradle.kts and sillypad_net.VERSION."""
import os
import re
import sys

here = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, here)
import sillypad_net as net  # noqa: E402

gradle = open(os.path.join(here, "..", "app", "build.gradle.kts"), encoding="utf-8").read()
app_version = re.search(r'versionName\s*=\s*"([^"]+)"', gradle).group(1)
assert net.version_tuple(app_version) == net.version_tuple(net.VERSION), \
    f"app versionName {app_version} != bridge VERSION {net.VERSION}: bump both together"
print("ok app and bridge versions match:", app_version)
