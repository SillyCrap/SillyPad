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


def manual_bridge(*args, **kwargs):
    b = Bridge(*args, **kwargs)
    b.pad_type = "x360"
    return b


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
    b = manual_bridge(None, None, rumble=False)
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
    b = manual_bridge(None, None, rumble=False)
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
    b = manual_bridge(None, None, rumble=False)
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
    b = manual_bridge(None, None, rumble=False)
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


# Real bridge input/callback paths with only the Windows driver mocked.
from unittest.mock import patch
import weakref
import struct
import sillypad_bridge as bridge
import sillypad_net as net


class XReport:
    __slots__ = ("wButtons", "bLeftTrigger", "bRightTrigger", "sThumbLX", "sThumbLY", "sThumbRX", "sThumbRY")


class DReport:
    __slots__ = ("wButtons", "bSpecial", "bThumbLX", "bThumbLY", "bThumbRX", "bThumbRY", "bTriggerL", "bTriggerR")


class LivePad:
    def __init__(self, kind, index, events):
        self.kind, self.index = kind, index
        self.events = events
        self._busp, self._devicep = 500, id(self)
        self.report = XReport() if kind == "x360" else DReport()
        self.updates = 0
        self.callback = None
        self.reset()

    def register_notification(self, callback_function):
        self.callback = callback_function

    def unregister_notification(self):
        self.callback = None

    def reset(self):
        for name in self.report.__slots__:
            setattr(self.report, name, 0)

    def update(self):
        self.updates += 1
        self.events.append(("report", self.kind, self._devicep, self.report.wButtons,
                            self.report.bTriggerL if self.kind=="ds4" else self.report.bLeftTrigger))


class OccupiedViGEm:
    def __init__(self, physical=0):
        self.physical = set(range(physical))
        self.live = weakref.WeakSet()
        self.calls = []
        self.events = []
        self.fail_x = None
        self.fail_d = None

    def indices(self):
        return self.physical | {p.index for p in self.live if p.kind == "x360"}

    def state(self, index, _):
        return 0 if index in self.indices() else 1167

    def create(self, kind):
        self.calls.append(kind)
        error = self.fail_x if kind == "x360" else self.fail_d
        if error:
            raise RuntimeError("Error: " + error)
        index = next((i for i in range(4) if i not in self.indices()), None) if kind == "x360" else None
        if kind == "x360" and index is None:
            raise RuntimeError("Error: VIGEM_ERROR_NO_FREE_SLOT")
        p = LivePad(kind, index, self.events)
        weakref.finalize(p, self.events.append, ("detach", kind, p._devicep))
        self.live.add(p)
        return p

    def VX360Gamepad(self):
        return self.create("x360")

    def VDS4Gamepad(self):
        return self.create("ds4")

    def query(self, bus_ptr, pad_ptr, out):
        assert bus_ptr == 500
        p = next(p for p in self.live if p._devicep == pad_ptr)
        assert p.kind == "x360"
        ctypes.cast(out, ctypes.POINTER(ctypes.c_ulong))[0] = p.index
        return VIGEM_ERROR_NONE


def report():
    return struct.pack("<HBhhhhBB", 1, 8, 1234, -567, 345, -678, 200, 55)


def phone_input(b, player):
    b.on_net_events([("pad", report())], player)


def test_mixed_five_virtual_and_actual_type_map():
    vg = OccupiedViGEm()
    b = manual_bridge(None, vg); b.server = FakeOwners(range(1, 6))
    b.on_no_driver = lambda: (_ for _ in ()).throw(AssertionError("unexpected driver prompt"))
    with patch.object(bridge, "log"), patch.object(bridge, "xinput_slots_full", lambda: _real_xinput_capacity(vg.state)):
        for player in range(1, 6):
            phone_input(b, player)
    assert sorted(b.pads) == list(range(1, 6))
    assert vg.calls == ["x360"] * 4 + ["ds4"]
    assert b.pad_kinds == {1:"x360", 2:"x360", 3:"x360", 4:"x360", 5:"ds4"}
    assert [x["xinput_index"] for x in b.padmap(vg.query)["pads"]] == list(range(4))
    assert b.pads[5].report.bTriggerL == -56
    assert b.pads[1].report.bLeftTrigger == 200


def test_mixed_four_physical_plus_phone_sparse_slots():
    for slot in (1, 3, 5):
        vg = OccupiedViGEm(physical=4)
        b = manual_bridge(None, vg); b.server = FakeOwners([slot])
        with patch.object(bridge, "log"), patch.object(bridge, "xinput_slots_full", lambda: _real_xinput_capacity(vg.state)):
            phone_input(b, slot)
        assert vg.calls == ["ds4"] and list(b.pads) == [slot]
        assert b.actual_kind(slot) == "ds4"
        assert b.pads[slot].report.bTriggerL == -56
        assert b.padmap(vg.query)["pads"] == []
        assert not b.driver_missing and not b.warned_no_vigem


def test_mixed_capacity_race_no_latch_and_explicit_ds4_recovery():
    vg=OccupiedViGEm(physical=4)
    b=manual_bridge(None,vg); warnings=[]; b.on_no_driver=lambda: warnings.append(True)
    # Unknown probe and native no-slot exception: DS4 succeeds.
    with patch.object(bridge,"log"), patch.object(bridge,"xinput_slots_full",return_value=None):
        phone_input(b,1)
        assert vg.calls == ["x360","ds4"] and b.actual_kind(1)=="ds4" and not warnings
        # Explicit change must release the old target, retain exact active slots.
        b.set_pad_type("ds4")
        assert vg.calls==["x360","ds4"] and list(b.pads)==[1]
        assert len(vg.live)==1
    # Both targets unavailable on first report: cooldown prevents per-frame retries.
    vg=OccupiedViGEm(physical=4);vg.fail_d="VIGEM_ERROR_NO_FREE_SLOT"
    b=manual_bridge(None,vg);b.on_no_driver=lambda: warnings.append(True)
    with patch.object(bridge,"log"), patch.object(bridge,"xinput_slots_full",return_value=None):
        phone_input(b,3)
        for _ in range(200): phone_input(b,3)
        assert vg.calls==["x360","ds4"] and not b.pads and not warnings
        vg.fail_d=None
        b.set_pad_type("ds4");phone_input(b,3)
        assert vg.calls==["x360","ds4","ds4"] and list(b.pads)==[3]
        assert not b.warned_no_vigem
    # A genuinely missing driver prompts once; a different logical slot is not
    # permanently disabled and explicit preference clears previous retry state.
    vg=OccupiedViGEm();vg.fail_x="VIGEM_ERROR_BUS_NOT_FOUND"
    b=manual_bridge(None,vg);b.on_no_driver=lambda: warnings.append(True)
    with patch.object(bridge,"log"), patch.object(bridge,"xinput_slots_full",return_value=False):
        phone_input(b,1);phone_input(b,1)
        assert vg.calls==["x360"] and warnings==[True] and b.driver_missing
        vg.fail_x=None
        b.set_pad_type("ds4");phone_input(b,1)
        assert vg.calls==["x360","ds4"] and not b.driver_missing


def test_mixed_sparse_owner_rumble_disconnect_reconnect_real_protocol():
    from test_net import Phone, wait_for
    import tempfile, os
    vg=OccupiedViGEm(physical=3)
    b=manual_bridge(None,vg)
    trust=net.TrustStore(os.path.join(tempfile.mkdtemp(),"trust.json"))
    trust.trust("a","Alice");trust.trust("b","Bob")
    srv=net.NetServer("TestPC",trust,b.on_net_events,lambda *_: True,log=lambda *_:None,port=0,host="127.0.0.1").start()
    b.server=srv
    ctrl=ControlServer("2.4.5",lambda:None,lambda:None,port=0,on_padmap=lambda:b.padmap(vg.query)).start()
    a=other=None
    try:
        with patch.object(bridge,"log"), patch.object(bridge,"xinput_slots_full",lambda: _real_xinput_capacity(vg.state)):
            a=Phone(srv.port,"a","Alice"); assert a.line().startswith("OK ")
            assert bytes([10,1]) in a.frames(.3)
            # Actual PAD frame traverses the real decoder and Bridge callback.
            a.send(bytes([3])+report())
            assert wait_for(lambda: 1 in b.pads)
            assert b.actual_kind(1)=="x360" and b.pads[1].index==3
            assert json.loads(read_command(ctrl.port,b"PADMAP\n"))["pads"]==[dict(slot=1,kind="x360",xinput_index=3,connected=True)]
            other=Phone(srv.port,"b","Bob");assert other.line().startswith("OK ")
            assert bytes([10,2]) in other.frames(.3)
            other.send(bytes([14,0,5]));assert bytes([10,5]) in other.frames(.5)
            other.send(bytes([3])+report())
            assert wait_for(lambda: 5 in b.pads)
            assert sorted(b.pads)==[1,5] and b.actual_kind(5)=="ds4"
            b.pads[5].callback(None,None,200,55,None,None)
            assert bytes([4,200,55]) in other.frames(.5)
            a.s.close();a=None
            assert wait_for(lambda: not any(row["connected"] for row in b.padmap(vg.query)["pads"]))
            assert 1 in b.pads  # same neutral identity retained
            assert b.pads[1].report.wButtons==0
            a=Phone(srv.port,"a","Alice");assert a.line().startswith("OK ")
            assert bytes([10,1]) in a.frames(.3)
            a.send(bytes([3])+report())
            assert wait_for(lambda: b.pads[1].report.wButtons!=0)
            assert vg.calls==["x360","ds4"]
    finally:
        if a is not None:a.s.close()
        if other is not None:other.s.close()
        ctrl.stop();srv.stop()


def test_native_xinput_capacity_api_statuses():
    assert _real_xinput_capacity(lambda ix,ptr: 0) is True
    assert _real_xinput_capacity(lambda ix,ptr: 1167 if ix==2 else 0) is False
    assert _real_xinput_capacity(lambda ix,ptr: 5) is None
    seen=[]
    assert _real_xinput_capacity(lambda ix,ptr: seen.append(ix) or 0) is True and seen==[0,1,2,3]


# Keep the original helper when replacing only the native probe during tests.
_real_xinput_capacity = bridge.xinput_slots_full


def test_auto_phone_first_or_physical_first_frees_xinput_when_full():
    for physical_first in (False, True):
        vg = OccupiedViGEm(physical=4 if physical_first else 0)
        b = Bridge(None, vg)
        with patch.object(bridge, "log"), patch.object(bridge,"xinput_slots_full",lambda: _real_xinput_capacity(vg.state)):
            phone_input(b, 1)
            assert b.pad_type == "auto"
            if physical_first:
                assert b.actual_kind(1)=="ds4" and vg.calls==["ds4"]
            else:
                assert b.actual_kind(1)=="x360" and vg.calls==["x360"]
                old_id=id(b.pads[1])
                assert not b.maintain_auto(now=1.)
                vg.physical={1,2,3}   # phone has index0, three physical fill others
                assert not b.maintain_auto(now=1.5)  # bounded check
                assert b.maintain_auto(now=2.)
                assert id(b.pads[1])!=old_id and vg.calls==["x360","ds4"]
                assert b.pads[1].report.bTriggerL==0
                phone_input(b,1)
                assert b.pads[1].report.bTriggerL==-56
                assert vg.indices()=={1,2,3}
                vg.physical.add(0)  # fourth Xbox can now take freed XInput index
            target_id=id(b.pads[1]);calls=list(vg.calls)
            assert b.actual_kind(1)=="ds4" and b.padmap(vg.query)["pads"]==[]
            assert vg.indices()=={0,1,2,3}
            vg.physical.clear()
            assert not b.maintain_auto(now=9.) and id(b.pads[1])==target_id
            phone_input(b,1)
            assert vg.calls==calls and id(b.pads[1])==target_id
            b.set_pad_type("ds4")
            assert id(b.pads[1])==target_id and vg.calls==calls
            assert "PlayStation" in b.controller_status()


def test_auto_five_phones_and_manual_override():
    vg=OccupiedViGEm();b=Bridge(None,vg)
    with patch.object(bridge,"log"),patch.object(bridge,"xinput_slots_full",lambda: _real_xinput_capacity(vg.state)):
        for p in range(1,6):phone_input(b,p)
        assert vg.calls==["x360"]*4+["ds4"] and len(b.pads)==5
        assert b.maintain_auto(now=2.) and len(vg.indices())==3
        assert b.actual_kind(4)=="ds4" and b.actual_kind(5)=="ds4"
        fifth_id=id(b.pads[5]); fourth_id=id(b.pads[4])
        b.set_pad_type("ds4")
        assert id(b.pads[5])==fifth_id and id(b.pads[4])==fourth_id
        assert not vg.indices() and all(b.actual_kind(p)=="ds4" for p in b.pads)
        b.set_pad_type("x360")
        assert id(b.pads[5])==fifth_id
        assert [b.actual_kind(p) for p in range(1,6)]==["x360"]*4+["ds4"]
        assert not b.maintain_auto(now=99.)  # manual does not auto-migrate
        assert "Xbox + PlayStation" in b.controller_status()


def test_auto_failed_migration_retains_report_throttle_and_neutral_owner():
    vg=OccupiedViGEm();b=Bridge(None,vg)
    with patch.object(bridge,"log"),patch.object(bridge,"xinput_slots_full",lambda:_real_xinput_capacity(vg.state)):
        phone_input(b,1);phone_input(b,2);b.neutral(1)
        vg.physical={2,3}
        vg.fail_d="VIGEM_ERROR_NO_FREE_SLOT"
        old1=id(b.pads[1]);old2=id(b.pads[2])
        assert not b.maintain_auto(now=1.) and id(b.pads[1])==old1
        assert not b.maintain_auto(now=4.) and vg.calls==["x360","x360","ds4"]
        vg.fail_d=None
        assert b.maintain_auto(now=6.)
        assert b.actual_kind(1)=="ds4" and b.actual_kind(2)=="x360"
        assert id(b.pads[2])==old2 and b.pads[1].report.bTriggerL==0
        assert b.pads[2].report.bLeftTrigger==200 and not b.driver_missing


def test_auto_real_network_phone_first_then_saturation_replay_rumble():
    from test_net import Phone, wait_for
    import tempfile, os
    vg=OccupiedViGEm();b=Bridge(None,vg)
    trust=net.TrustStore(os.path.join(tempfile.mkdtemp(),"trust.json"));trust.trust("a","Alice")
    srv=net.NetServer("TestPC",trust,b.on_net_events,lambda *_:True,log=lambda *_:None,port=0,host="127.0.0.1").start()
    b.server=srv
    ctrl=ControlServer("2.4.5",lambda:None,lambda:None,port=0,on_padmap=lambda:b.padmap(vg.query)).start()
    a=None
    try:
        with patch.object(bridge,"log"),patch.object(bridge,"xinput_slots_full",lambda:_real_xinput_capacity(vg.state)):
            a=Phone(srv.port,"a","Alice");assert a.line().startswith("OK ")
            assert bytes([10,1]) in a.frames(.3)
            a.send(bytes([3])+report());assert wait_for(lambda:1 in b.pads)
            assert b.actual_kind(1)=="x360" and b.pads[1].index==0
            assert json.loads(read_command(ctrl.port,b"PADMAP\n"))["pads"]==[dict(slot=1,kind="x360",xinput_index=0,connected=True)]
            vg.physical={1,2,3}
            assert b.maintain_auto(now=2.)
            assert b.actual_kind(1)=="ds4" and vg.indices()=={1,2,3}
            assert b.pads[1].report.bTriggerL==0
            a.send(bytes([3])+report())
            assert wait_for(lambda:b.pads[1].report.bTriggerL==-56)
            assert b.pads[1].report.wButtons & (1<<5)==0 # held A must not become Cross/join
            assert json.loads(read_command(ctrl.port,b"PADMAP\n"))["pads"]==[]
            vg.physical.add(0)
            target_id=id(b.pads[1]);b.set_pad_type("x360")
            assert id(b.pads[1])==target_id and vg.calls==["x360","ds4"]
            assert "PlayStation fallback" in b.status()[1]
            b.pads[1].callback(None,None,140,20,None,None)
            assert bytes([4,140,20]) in a.frames(.5)
            b.set_pad_type("auto")
            assert id(b.pads[1])==target_id and vg.calls==["x360","ds4"]
            a.s.close();a=None
            assert wait_for(lambda:b.pads[1].report.wButtons==0)
    finally:
        if a is not None:a.s.close()
        ctrl.stop();srv.stop()


def test_auto_monitor_runs_idle_and_single_worker_only():
    from test_net import wait_for
    vg=OccupiedViGEm();b=Bridge(None,vg)
    with patch.object(bridge,"log"),patch.object(bridge,"xinput_slots_full",lambda:_real_xinput_capacity(vg.state)):
        phone_input(b,1)
        vg.physical={1,2,3}
        b.start_auto_monitor()
        worker=b.auto_monitor
        b.start_auto_monitor()
        assert b.auto_monitor is worker
        try:
            assert wait_for(lambda:b.actual_kind(1)=="ds4",timeout=3)
            assert vg.indices()=={1,2,3} and vg.calls==["x360","ds4"]
        finally:
            b.auto_stop.set();worker.join(2)
        assert not worker.is_alive()


def test_auto_native_detach_before_active_reports_and_inherited_join_edges():
    vg=OccupiedViGEm();b=Bridge(None,vg)
    state=dict(buttons=bridge.XB["A"]|bridge.XB["START"]|bridge.XB["B"],lt=200,rt=22,lx=1234,ly=-567,rx=345,ry=-678)
    with patch.object(bridge,"log"),patch.object(bridge,"xinput_slots_full",lambda:_real_xinput_capacity(vg.state)):
        b.apply(state,1)
        old_id=b.pads[1]._devicep
        vg.physical={1,2,3}
        assert b.maintain_auto(now=2.)
        new_id=b.pads[1]._devicep
        detach=vg.events.index(("detach","x360",old_id))
        before=vg.events[:detach]
        assert all(e[3]==8 and e[4]==0 for e in before if e[:3]==("report","ds4",new_id))
        assert all(e[0]!="report" or e[2]!=new_id for e in vg.events[detach+1:])
        b.apply(state,1)  # fresh report, same inherited buttons still held
        assert vg.events[-1][:3]==("report","ds4",new_id) and vg.events[-1][4]==-56
        assert not b.pads[1].report.wButtons & ((1<<5)|(1<<13)) # neither Cross nor Options
        assert b.pads[1].report.wButtons & (1<<6) # B/Circle retained
        # Release A alone; still-held Start is independently suppressed.
        b.apply(dict(state,buttons=bridge.XB["START"]|bridge.XB["B"]),1)
        b.apply(state,1)
        assert b.pads[1].report.wButtons & (1<<5) and not b.pads[1].report.wButtons & (1<<13)
        b.apply(dict(state,buttons=bridge.XB["A"]),1)
        b.apply(state,1)
        assert b.pads[1].report.wButtons & (1<<13)
        assert 1 not in b.join_suppress
        b.neutral(1)
        assert not b.join_suppress


if __name__ == "__main__":
    for name, fn in list(globals().items()):
        if name.startswith("test_") and callable(fn):
            fn()
            print("PASS", name)
