"""Real loopback PADMAP requests with a deterministic fake ViGEm user-index API.

No Windows driver or real hardware is required by this suite; the actual
native XInput index is represented by the injected query.
"""
import ctypes
import json
import socket
import time

from sillypad_bridge import Bridge, VIGEM_ERROR_NONE, xinput_user_index
from sillypad_install import ControlServer


class Pad:
    def __init__(self, pointer, irrelevant_target_index=99):
        self._busp, self._devicep = 500, pointer
        self.target_index = irrelevant_target_index

    def get_index(self):
        raise AssertionError("ViGEm target index is not an XInput user index")


class FakeViGEm:
    def __init__(self, indices):
        self.indices = dict(indices)
        self.calls = []

    def query(self, bus_ptr, pad_ptr, out):
        self.calls.append((bus_ptr, pad_ptr))
        assert bus_ptr == 500
        value = self.indices[pad_ptr]
        if isinstance(value, Exception):
            raise value
        if value is None:
            return 0xE0000001  # failure
        ctypes.cast(out, ctypes.POINTER(ctypes.c_ulong))[0] = value
        return VIGEM_ERROR_NONE


class FakeOwners:
    def __init__(self, slots=()):
        self.slots = list(slots)

    def players(self):
        return [(p, "Private phone name", 0) for p in self.slots]


def read_command(port, cmd, split=None):
    with socket.create_connection(("127.0.0.1", port), timeout=2) as s:
        if split:
            s.sendall(cmd[:split])
            time.sleep(0.025)
            s.sendall(cmd[split:])
        else:
            s.sendall(cmd)
        data = bytearray()
        while not data.endswith(b"\n"):
            part = s.recv(1024)
            assert part
            data.extend(part)
        return bytes(data)


def test_real_index_not_target_order_and_owner_state():
    b = Bridge(None, None, rumble=False)
    b.pads = {1: Pad(66), 2: Pad(77), 3: Pad(88), 5: Pad(99)}
    b.server = FakeOwners([1, 3])
    q = FakeViGEm({66: 2, 77: 0, 88: 3})
    snapshot = b.padmap(q.query)
    assert snapshot == dict(schema=1, platform="windows", pads=[
        dict(slot=1, kind="x360", xinput_index=2, connected=True),
        dict(slot=2, kind="x360", xinput_index=0, connected=False),
        dict(slot=3, kind="x360", xinput_index=3, connected=True),
    ])
    assert q.calls == [(500, 66), (500, 77), (500, 88)]  # fifth DS4 never queried
    assert "Private phone name" not in json.dumps(snapshot)
    # Transition of phone ownership is reflected on the next poll, while
    # the preallocated/disconnected target still has the same native index.
    b.server.slots = [2]
    assert [row["connected"] for row in b.padmap(q.query)["pads"]] == [False, True, False]
    b.bt_connected = True
    assert [row["connected"] for row in b.padmap(q.query)["pads"]] == [True, True, False]


def test_native_failures_and_duplicate_indices_never_claim_a_controller():
    b = Bridge(None, None, rumble=False)
    b.pads = {p: Pad(p) for p in range(1, 5)}
    b.server = FakeOwners([1, 2, 3, 4])
    q = FakeViGEm({1: 3, 2: 3, 3: None, 4: 7})
    assert b.padmap(q.query)["pads"] == []   # both collisions omitted, as are failing and invalid values
    q.indices.update({1: 2, 2: OSError("target unplugged"), 3: 0, 4: None})
    assert [row["slot"] for row in b.padmap(q.query)["pads"]] == [1, 3]
    assert xinput_user_index(object(), q.query) is None
    b.pad_type = "ds4"
    q.calls.clear()
    assert b.padmap(q.query)["pads"] == []
    assert not q.calls


def test_loopback_command_and_backwards_compatibility():
    b = Bridge(None, None, rumble=False)
    b.pads = {1: Pad(1), 2: Pad(2)}
    b.server = FakeOwners([1])
    q = FakeViGEm({1: 2, 2: 0})
    shown = []
    srv = ControlServer("2.4.5", lambda: shown.append(True), lambda: None,
                        port=0, on_padmap=lambda: b.padmap(q.query)).start()
    try:
        assert srv.sock.getsockname()[0] == "127.0.0.1"
        assert read_command(srv.port, b"VERSION\n") == b"SillyPadBridge 2.4.5\n"
        assert read_command(srv.port, b"SHOW") == b"OK\n"
        assert shown == [True]
        result = json.loads(read_command(srv.port, b"PADMAP\n", split=3))
        assert result["pads"][0] == dict(slot=1, kind="x360", xinput_index=2, connected=True)
        assert not result["pads"][1]["connected"]
        b.server.slots = [2]
        assert json.loads(read_command(srv.port, b"PADMAP\n"))["pads"][1]["connected"]
        assert read_command(srv.port, b"UNKNOWN\n") == b"?\n"
    finally:
        srv.stop()
    # Old or unsupported bridge never returns misleading identity information.
    old = ControlServer("2.4.4", lambda: None, lambda: None, port=0).start()
    try:
        assert read_command(old.port, b"PADMAP\n") == b"?\n"
    finally:
        old.stop()


def test_network_player_move_updates_map_and_disconnect_preserves_target():
    # Exercise real Wi-Fi phone protocol and real local PADMAP socket
    # together while mocking only the Windows native XInput index lookup.
    from test_net import make_server, Phone, wait_for
    net, *_ = make_server()
    b = Bridge(None, None, rumble=False)
    b.server = net
    b.pads = {1: Pad(1), 2: Pad(2), 3: Pad(3)}
    q = FakeViGEm({1: 3, 2: 1, 3: 2})
    ctrl = ControlServer("2.4.5", lambda: None, lambda: None, port=0,
                         on_padmap=lambda: b.padmap(q.query)).start()
    def connected():
        return [row["slot"] for row in json.loads(read_command(ctrl.port, b"PADMAP\n"))["pads"]
                if row["connected"]]
    a = None
    try:
        net.trust.trust("a", "Alice")
        a = Phone(net.port, "a", "Alice")
        assert a.line().startswith("OK ")
        assert bytes([10, 1]) in a.frames(0.5)
        assert connected() == [1]
        a.send(bytes([14, 0, 3]))  # phone requests free logical slot 3
        assert bytes([10, 3]) in a.frames(0.7)
        assert wait_for(lambda: connected() == [3])
        # Bridge retains all virtual targets; connected owner is now absent.
        a.s.close(); a = None
        assert wait_for(lambda: connected() == [])
        all_rows = json.loads(read_command(ctrl.port, b"PADMAP\n"))["pads"]
        assert [(r["slot"], r["xinput_index"]) for r in all_rows] == [(1, 3), (2, 1), (3, 2)]
    finally:
        if a is not None:
            a.s.close()
        ctrl.stop()
        net.stop()


def test_control_callback_exception_survives_and_omits_map():
    def error():
        raise RuntimeError("driver unavailable")

    srv = ControlServer("2.4.5", lambda: None, lambda: None, port=0, on_padmap=error).start()
    try:
        assert read_command(srv.port, b"PADMAP\n") == b"?\n"
        assert read_command(srv.port, b"VERSION\n") == b"SillyPadBridge 2.4.5\n"
    finally:
        srv.stop()


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_") and callable(fn):
            fn()
            print("PASS", name)
