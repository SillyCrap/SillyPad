# Virtual stick clicks

On Gaming (including saved layouts using the full virtual controller), tap the center of the left or right joystick once, then touch its center again promptly and keep that thumb down. L3/R3 is pressed on the second touch; moving the thumb keeps both the analog axis and stick-click live until the thumb lifts. This enables sprint while steering.

A single tap has no stick-click output. An ordinary drag, even when ending back at center, is not a first tap. Each stick owns its own pointer and timing; the second thumb can independently operate other controls. The original built-in L3/R3 side buttons are removed. Explicitly added custom buttons and physical remaps are unchanged, and their existing output reference counts do not conflict with stick clicks. Cancelling, editing, rebuilding, rotating, detaching or leaving a layout clears held/primed gestures.

Gesture windows: first centered touch no longer than 220ms and second centered touch within 320ms of first release. A highlighted ring on the stick confirms the click while held. The button and axes follow the existing HID and Wi-Fi gamepad report format unchanged.
