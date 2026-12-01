# L-2026-12-01-adb-tunnel-lost-on-reenumeration: the USB button dialled a dead tunnel forever

- **ID:** `L-2026-12-01-adb-tunnel-lost-on-reenumeration`
- **Tags:** `gui`, `transport`, `silent-failure`, `medium`
- **Date:** 2026-12-01

## Symptom

The Nexus 10 app sat on its stream screen with "ECONNREFUSED 127.0.0.1:27000" every second.
`adb reverse` had no rules, though the PC's server was listening.

## Root cause

Switching the tablet into accessory mode re-enumerates it, and adb drops its reverse rules with
the old connection. The GUI re-applied the tunnel only after a poll saw the serial missing, and
the switch happened between two polls under the same serial.

## Fix

Poll `adb devices -l` and remember each tunnel's `transport_id`, which changes on every
reconnect (`parse_ready_devices`, `devices_needing_tunnel`).

**Gotcha seen while testing:** on Android 5.1, `adb reverse --list` fails with "protocol fault"
though `adb reverse tcp:… tcp:…` works.
