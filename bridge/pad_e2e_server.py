"""Test helper: a real bridge server for the app's CoopLinkTest. Prints the port, then 'PAD player hex' for
every controller report it routes to a player. Once players 1, 2 and 3 have all sent something, it rumbles
each of them (player p gets big=10*p, small=20*p) so the app can check the rumble comes back to the right pad."""
import os
import sys
import tempfile
import threading
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import sillypad_net as n  # noqa: E402

seen = set()
lock = threading.Lock()
srv = None


def on_events(events, player=1):
    for e in events:
        if e[0] == "pad":
            print(f"PAD {player} {e[1].hex()}", flush=True)
            with lock:
                first = player not in seen
                seen.add(player)
                if first and {1, 2, 3} <= seen:
                    for p in (1, 2, 3):
                        srv.send_rumble(10 * p, 20 * p, player=p)
        elif e[0] == "player_gone":
            print(f"GONE {player}", flush=True)


trust = n.TrustStore(os.path.join(tempfile.mkdtemp(), "t.json"))
trust.trust("phoneCoop", "Test phone")
srv = n.NetServer("CoopPC", trust, on_events, lambda *a: True, log=lambda *a: None, port=0, host="127.0.0.1").start()
print(f"PORT {srv.port}", flush=True)
time.sleep(float(sys.argv[1]) if len(sys.argv) > 1 else 30)
