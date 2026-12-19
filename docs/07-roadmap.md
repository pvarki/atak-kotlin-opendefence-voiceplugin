---
title: Roadmap
nav_order: 8
---

# Roadmap

Where ODVoice stands, and what is open. What is built is in [features](01-features.md).

## Status

TAK.gov's Third-Party Pipeline signs each release, which carries one APK per ATAK line. The README's support table
lists no verified handset yet. The milestone numbers come from `VOICE-ROADMAP.md` in pvarki/markdown-opendefence-pm.

Built on `main`: constant-bitrate Opus (M1), the timing lines (M2), the transmit and receive latency trims (M3 and M4),
VOX in three steps (M6a to M6c), and volume-up PTT, in ATAK and outside it (M10 and M11).

## Before production

1. **Device tests.** On the handsets in the support table, a maintainer runs the five
   [device test runs](06-development.md#device-tests) and the device checks for what changed, and records the result
   there.
2. **The car-kit and speakerphone check for VOX.** VOX arms on Bluetooth in every build, so no release ships before
   each such device's logged verdict (`VOX headset check`) is `Other`, or the allow-list changes first.
3. **The update server.** The platform side adds the TPP-signed APK under `update/<baseline>/` and bumps the image in
   `k8s/app-tak`. Confirm how ATAK picks that folder, and run the exit test: a clean Play ATAK imports the data
   package, installs from the update server and joins voice with no other step.
4. **The server contract.** ODVoice follows the platform's `feat/voice-murmur` at commit 841f2da. Check it again when
   that reaches the platform's main.
5. **ODMain's contract.** Version 1 is unreleased. Check ODVoice against it when ODMain releases it.
6. **ATAK's role key.** `atakRoleType` and the default team and role are provisional until a device step confirms them
   ([features](01-features.md#nets)).
7. **Open decisions.** The risk rows P16, P18, P19, P22 and P28 await sign-off, and D4's battery limits stay undecided
   until the battery hours have run. Two device checks are open: whether ATAK's own preference import and export can
   write the plugin's file, and the lock read with a work profile.

## Not built yet

Everything in this table is planned work, not built.

| ID  | What                                                                                                                 | State                                                                                                                                     |
| --- | -------------------------------------------------------------------------------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------- |
| M7  | Haptic PTT feedback with the screen off or the pane hidden, and a Settings switch to turn it off                     | The on-screen PTT ticks as its face changes, only while the pane is shown                                                                 |
| M8  | Bandwidth profiles from the server: read `max_bandwidth`, take the highest profile that fits, and say when none does | The encoder is fixed at 32 kbit/s. A server limit under 40 kbit/s is only logged. The platform must set Murmur's bandwidth per deployment |
| M9  | 60 ms packets in the two lowest profiles, for voice on links down to about 19 to 27 kbit/s per talker                | Follows M8. Those two profiles would gain about 100 ms of delay                                                                           |
| M12 | The Samsung Active Key with the screen locked, through Knox                                                          | Parked until an XCover7 or Tab Active5, a Knox licence and a device-management server exist                                               |
| M13 | A bounded send backlog: drop late voice when the link cannot keep up                                                 | Gated: only if latency still grows after M8 and M9 on a link that nominally fits the profile                                              |

- **M7, the cues:** a tick when you go on the air, a double buzz when a press is refused or VOX pauses, a double buzz
  when VOX waits for the net or is not armed, and a long buzz 5 s before the cap.
- **M8, the choice:** the highest profile whose Murmur count is at most 90 % of the server's limit. If even the lowest
  does not fit, ODVoice would use it and show a flag that transmissions are cut.
- **M13, the control:** measure the backlog in the stream with a Mumble Ping about every 0.5 s while talking, and drop
  voice frames while the echo is late.

## Possible, not decided

- **A locked volume key that cannot be forged.** An accessibility service with key-event filtering would see only real
  input, which would fix the forged volume press ([accepted risks](04-security.md#accepted-risks)). The costs: Android
  13's restricted-settings step for sideloaded apps, screen-off delivery that is uncertain, and a powerful capability in
  the APK that holds the microphone. An accessibility service is ruled out for now, so this needs a decision and a
  one-day check on a device first.
- **A second net to talk in,** as an option.
- **Voice commands.** AGENTS.md sets their guard-rails: the assistant must be on, the audio must be the local
  microphone's while nothing plays, a wake word must come first, the grammar is closed with every value checked, a
  read-back must be confirmed within 10 s, and the action is dispatched as the user through ATAK. Nothing that wipes,
  changes settings, imports or deletes is reachable by voice.

## Other ATAK versions

One build serves one ATAK major and minor. A newer ATAK is a new build, and a new release from its own tag. The
README's support table is the one list of supported baselines.
