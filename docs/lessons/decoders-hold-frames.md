# L-2026-12-01-decoders-hold-frames: a still screen left the tablet up to 3 updates behind

- **ID:** `L-2026-12-01-decoders-hold-frames`
- **Tags:** `host`, `android`, `encoder`, `wrong-answer`, `high`
- **Date:** 2026-12-01

## Symptom

On a Redmi 9 (MediaTek), a window that turned from red to green and then stayed still was
still red on the phone seconds later. In general: the last click or keystroke didn't show until
something else on the PC screen changed.

## Root cause

The PC only sends frames when the screen changes. NVENC declares `max_dec_frame_buffering=3`
(with `max_num_reorder_frames=0`; even `-refs 1` gives 2), and many hardware decoders hold output
until that buffer fills. Logged on the Redmi: the last 3 frames in were not out 4 s later.
Collecting decoder output on its own thread (done too) can't help: the frames never leave the
codec. Vendor low-latency keys (`vdec-lowlatency` etc.) made no difference on the Redmi.

## Fix

`IdleRefresh` (host): 50 ms after the last real frame, the stream loop re-encodes the last
picture 3 times, 10 ms apart. An unchanged picture costs almost nothing, works for every client
and decoder, and nothing happens while the screen keeps changing.

## Takeaway

Test "change once, then nothing" on real decoders; continuous motion hides held frames.
