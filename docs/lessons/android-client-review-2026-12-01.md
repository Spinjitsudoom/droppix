# L-2026-12-01-android-client-review: findings from reading the whole Android client

- **ID:** `L-2026-12-01-android-client-review`
- **Tags:** `android`, `transport`, `input`, `silent-failure`, `medium`
- **Date:** 2026-12-01

- **A PC that vanished froze the picture for good.** A USB accessory read has no timeout, and
  nothing watched for silence. `runOverChannel(silenceTimeoutMs)`: after CONFIG, 6 s without a
  byte ends the session (a watchdog thread closes the input to wake a blocked read). Verified by
  freezing the adb tunnel: "nothing from the PC for 6000 ms", then reconnect.
- **A dialog-style activity over the stream stopped it for good.** The surface dedupe was not
  reset when the listener was removed on pause, so resume never re-delivered the surface.
- **Drags ended short of, or past, the finger.** The lift carries no position for the lifting
  finger, and the last MOVE sent isn't where it lifted (80 Hz throttle; Android resamples MOVEs,
  extrapolating). Every lift now sends all positions first. Verified exact on a Redmi 9.
- **`MessageParser.feed` was O(n²)** (re-copied all pending bytes per read); now amortised linear.
- **Any `IllegalStateException` was read as "not paired"** and closed the stream; now
  `NotPairedException`.
- Numpad keys mapped; Reconnect row refreshed on resume; no dialog on a finishing screen.

**Test-tool gotcha:** on Android 5.1, `input swipe` delivers its ACTION_UP at the last MOVE's
position, not the end point, so a "short" drag there is the tool, not droppix (Android 10 is
exact).
