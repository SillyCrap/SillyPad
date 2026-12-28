# Game controller identity (Windows Bridge)

The SillyPad phone selects a logical player slot on the Bridge. Windows and
Godot may number physical or virtual controllers differently. In particular,
a ViGEm target's internal index is not necessarily its XInput user index and
a Godot joypad device ID is neither of those.

## Version 1 loopback protocol

Open a TCP socket to **127.0.0.1:47809** and write ASCII **PADMAP\\n**. The
Bridge answers once and closes the connection. A supported answer is a UTF-8
JSON object followed by a newline, for example:

```json
{"schema":1,"platform":"windows","pads":[{"slot":1,"kind":"x360","xinput_index":2,"connected":true},{"slot":2,"kind":"x360","xinput_index":0,"connected":false}]}
```

- `slot` is the SillyPad logical slot (1–4 for XInput).
- `xinput_index` is the actual Windows XInput user index (0–3), returned by
  `vigem_target_x360_get_user_index` for that attached ViGEm target.
- `connected` means a live Wi-Fi client owns the slot, or the Bridge has its
  Bluetooth P1 phone connected. It does not imply a button is held. Forwarded
  pad slots remain reserved while their owning phone stays connected; a
  disconnected forwarded controller goes neutral but is not released by the
  existing phone protocol.
- An idle or preallocated virtual Xbox controller can be present with
  `connected:false`. Clients should not automatically seat it.
- Failed, out-of-range, unsupported DS4 or duplicate XInput index claims are
  omitted, never guessed.
- `pads:[]` means supported but no safely resolved Xbox targets.
- `?\\n` (older Bridge or unsupported platform), timeout, unavailable
  connection or invalid response means the game falls back to ordinary
  deliberate controller ownership; it must not infer a SillyPad seat.

This API is read-only and loopback-only. No phone identity, name, address,
buttons or data beyond logical slot, controller kind, native index and current
ownership is emitted. VERSION, SHOW, QUIT and existing second-screen casting
are unchanged. Linux continues to answer unknown (`?`) for PADMAP.

The game should match each row against the Windows
`Input.get_joy_info(device)["xinput_index"]` (not Godot's arbitrary device
number), reserve mapped connected slots, ignore disconnected dummy pads, and
treat ambiguity as unresolved. Poll off the gameplay/render thread or with
non-blocking I/O, re-read when controllers reconnect, and never cache identity
indefinitely after bridge disconnect. Mapping is a moment-in-time snapshot.
The same logical slot should be used for a SillyPad cast destination.

## Verification and limitations

Run `python bridge/test_padmap.py`. The suite uses a genuine localhost
ControlServer and phone NetServer, with the native ViGEm index call mocked to
arbitrary, invalid, duplicate and failure values. It covers current ownership,
Wi-Fi slot moves, disconnect, split request, old unsupported server, and
existing control commands.

Actual Windows ViGEm/XInput and Godot enumeration with physical mixed
controllers still needs hardware verification, especially Steam Input and
driver versions. DS4 (including fifth player), generic Bluetooth HID devices,
Steam Input remapping without XInput metadata and Linux are intentionally not
claimed by this endpoint; those continue to use normal game fallback. Linux's
current uinput gamepads share the same Microsoft name and VID/PID. A future
verified distinct identity is needed before claiming Linux logical slot
matching.


## Mixed physical Xbox and SillyPad phones

The Windows bridge creates only the actual requested logical virtual pad; it never preallocates inactive lower slots. An Xbox-mode phone can fall back to a real DualShock 4 target when all four Windows XInput slots are occupied or the native attach reports a recognized capacity error. The fifth logical phone slot remains DualShock 4. PADMAP emits only actual XInput targets, never a synthetic XInput identity for a DS4. An unmapped DS4 joins through ordinary gamepad controls. Switching the preferred controller type releases existing targets and resets per-slot retry delays. A broken or absent ViGEm driver still has its normal installation prompt.

For four directly connected Xbox controllers plus one phone, connect the physical Xbox controllers first, then connect the phone; alternatively choose PlayStation/DualShock mode for the phone before connecting the physical pads. Five simultaneous XInput devices are not supported. Software tests exercise real localhost control/network traffic with simulated Windows native capacity and driver errors (63 relevant checks). A physical Windows five-controller retest is still required. Do not claim that five physical XInput controllers can work simultaneously.


### Capacity-aware Auto mode

Auto is the default for new or unset Windows Bridge settings, and existing saved manual Xbox or PlayStation choices remain unchanged. The bridge starts phones as Xbox while XInput has free capacity, monitors the actual four-slot state at a bounded cadence, and switches one of its own virtual Xbox targets to DS4 when all four slots fill. It never changes physically connected controllers. The migrated target stays DS4 for the session, and its logical owner remains unchanged. It opens neutral, verifies the replacement, retires the Xbox target before any active report reaches the DS4, and waits for fresh phone input; inherited A/Start buttons must be released before another join. A game may require deliberate rejoin after Windows reports the new native device ID. Manual Xbox/PlayStation modes remain available. Actual native DS4 targets are not included in PADMAP because there is no verified XInput identity for them; direct physical PlayStation controllers remain native and the phone's forwarded PAD frames do not carry controller VID/PID. A separate physical mixed-device Windows test is still required. The scoped software suite passed 81 checks, including real local transport/mock native capacity and handover ordering.
