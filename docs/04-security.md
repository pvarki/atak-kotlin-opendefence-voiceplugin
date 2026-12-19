---
title: Security
nav_order: 5
---

# Security

What ODVoice protects, how an attacker could come at it, and what stops them. The assets are the crown jewels J1 to J6
of AGENTS.md. The attack paths carry the plan's P numbers, which code comments cite.

## What is protected

| Asset | What                                    | Guard                                                                                                                                                                                                                                                                                                                                                                   |
| ----- | --------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| J1    | The TAK client key and the p12 password | Read inside the `dial` supplier before every dial, into an in-memory key store. The p12 bytes and ODVoice's copy of the password are zeroed after loading, which ATAK's own password String cannot be. Never held in an `:app` field, logged or sent over the binder. A new runtime dependency in `:core` or `:app` is a crown-jewel change                             |
| J2    | The microphone and every frame          | `CallerGate`, the two input ids, bounded calls, and capture only while the net can be talked on and the service is armed. Frames outside a burst reach the VOX detector and nothing else, but for VOX's 40 ms onset ring, which only the burst it opens may send                                                                                                        |
| J3    | Voice confidentiality and attribution   | PKIX over the explicit anchor set, never the system's, the host name before any Mumble message, TLS 1.3 only. Speaker names come only from Murmur. Talk goes only into the net the user joined                                                                                                                                                                          |
| J4    | Data that others act on                 | ODVoice sends no CoT, chat or channel edits: it only moves its own session and listeners. The only receiver on ATAK's bus is the thumb bar's, and it can only send its own bus messages and open the pane                                                                                                                                                               |
| J5    | The release path                        | The TPP zip comes from `git archive` of a tag on reviewed `main`. The README requires a ruleset on `v*` tags that blocks updates and deletions. A release stays a pre-release until Signed build has checked each line's APK against TPP's certificate, the package, the version and the line                                                                           |
| J6    | The build supply chain                  | The wrapper's sha256, strict dependency verification, each ATAK line's takdev and main.jar pins, osv-scanner by sha256, the APK's dependency lock, exact versions, the build fences, and the repository's own workflow steps pinned by SHA. Some steps inside config-ci-library's shared workflows still run by tag, and the fix belongs upstream, in config-ci-library |

## What CallerGate checks

The service is exported, so that ATAK's UID can bind it. ATAK and ODVoice have different signers, so no signature
permission fits. `CallerGate` is the check instead, in `onTransact` in front of every call.

- **At `attach`:** the caller's UID holds one of the allowed ATAK packages (`ATAK_PACKAGES`), a package of it is
  signed with one of the pinned certificates (`ATAK_SIGNERS`, as SHA-256 digests: the current signer or one in its
  rotation history), and no other UID is attached. A package signed by several certificates never passes.
- **Why the package too:** TAK.gov's pipeline is believed to sign partners' plugins with ATAK's key. The signer alone
  would then admit any such app that runs in a process of its own.
- **Every later call:** the caller's UID is the attached UID.
- **Fail closed:** empty pins, empty packages or an unreadable package list refuse the caller.
- **The refusal:** a `SecurityException` before the call's arguments are read. A refused one-way call is dropped,
  since its caller could not receive the exception. Refusals write AUDIT `caller_rejected`, rate-limited.
- **Every code:** the binder's own codes, dump and shell among them, are refused too, apart from the interface query.
  `queryLocalInterface` returns nothing, so no caller gets the local object.
- **No half attach:** `attach` is checked without side effects before its arguments are read, and committed after, so a
  malformed one starts no generation. Each attach gets a generation, so a death or unbind of an older attach detaches
  nothing.

After the gate, the service still bounds what a caller can ask:

- `pttDown` and `pttUp` take only `screen` and `key`. Any other id is dropped with a rate-limited warning that never
  echoes the caller's string. The BLE, VOX, volume and headset inputs are ids the binder can never send.
- `play` drops a packet over 1,000 bytes, and one that arrives while the playback queue is full.
- `selectPtt` takes only a Bluetooth address in the platform's form, and `setVoxSensitivity` only 0 to 100.
- `prepare` passes on about one key-up per 500 ms, for all callers together.
- Only the plugin's one bind intent gets the binder. A start of the service must carry the attach's token, 128 random
  bits compared in constant time. Any other start is foreign: logged as AUDIT `foreign_start_ignored` and undone.

The plugin checks the other direction too. `PlantClient` binds only after the service package's signer matched a pin,
by explicit component, and writes AUDIT `service_signer_rejected` when it did not.

## The manifest surface

`check` verifies the merged manifest of every build, and fails when it shows anything else than this:

- **Exported:** the voice service (signer-gated), the permission activity (it reads no extras and asks only for a fixed
  set of permissions) and the discovery stub (in its own process, `:atakstub`).
- **Permissions:** exactly eight, all in the APK's UID: microphone, modify audio settings, foreground service,
  foreground service for the microphone, Bluetooth connect, Bluetooth scan (declared never for location), foreground
  service for a connected device and notifications. Never `INTERNET`.
- **Service types:** microphone and connected device, never a phone call.
- **Set in the manifest, but not part of that check:** backup and device transfer are off for the APK, and
  `allowAudioPlaybackCapture` is false.

## Attack paths

| #   | Attack                                                                                   | Mitigation                                                                                                                                                                                                                                     |
| --- | ---------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| P1  | An app squats ATAK's package name and binds the exported service                         | `CallerGate` checks the signer and the package at attach, and the UID on every call. The plugin checks the service's signer before it binds                                                                                                    |
| P2  | Someone gets a public certificate for the voice server and sits between phone and server | ODVoice trusts only a CA that is named as the issuer of the device's own certificate, so no public CA can vouch for the server                                                                                                                 |
| P3  | A passive observer reads the client certificate in the handshake                         | TLS 1.3 only, with no fallback                                                                                                                                                                                                                 |
| P5  | An app launches the discovery stub to crash the plugin                                   | The stub runs in `:atakstub`, a process of its own                                                                                                                                                                                             |
| P6  | An app starts the service to keep it alive                                               | The service is bound-only. A foreign start is logged and undone, and nothing is restarted                                                                                                                                                      |
| P7  | Hostile net names or kick reasons shown as markup                                        | Plain text only, no HTML or WebView (a build fence). Reject and kick reasons are also cleaned: control, format and separator characters and lone surrogates are escaped, and the text is cut to 200 characters                                 |
| P8  | Malformed frames from the server reach the parser in ATAK's process                      | A 256 KiB cap on a control frame, a 1,024-byte cap on a voice packet, length checks, protobuf-javalite and only a verified server                                                                                                              |
| P9  | A debug build with the public SDK key ends up on an operational device                   | The SDK key is pinned in debug builds only, and releases come only through TPP                                                                                                                                                                 |
| P10 | The permit tone plays after a drop, so the operator thinks the voice went out            | Every transition out of SYNCED publishes `canSpeak = false` first. A burst that gets no microphone frame within 0.5 s (1.5 s on a cold Bluetooth link) is denied, and with tones on a permit tone that reached no playing track ends the burst |
| P11 | Many speakers exhaust the decoders                                                       | At most 32 decoders, closed after 30 s idle, and a queue of 256 packets                                                                                                                                                                        |
| P12 | Someone in radio range spoofs the BLE PTT                                                | Only the address the user picked is opened. The scan filter can be spoofed, so it only keeps unrelated devices out of the list. The microphone indicator, the PTT face and the 30 s cap remain                                                 |
| P15 | VOX sends sound that was not meant for the net: a bystander, a TV, a headset not worn    | VOX is off until the user turns it on. It needs a headset's own microphone, has a sensitivity slider, and the notification says it is on and offers Pause. PTT remains for noisy places                                                        |
| P17 | Someone with a locked phone connects a headset and talks as its user                     | A headset arms VOX only if it was listed while the phone was unlocked, and a USB headset's open is refused while the phone is locked                                                                                                           |
| P26 | A server move puts the session in a net the user never chose                             | Talk needs the session in the net the user joined. A move the client did not ask for ends the standing join, and nothing is sent until the user joins a net again                                                                              |

## What ODVoice adds to the handset

Compared with ATAK without the plugin:

- an exported, signer-gated service, an exported permission activity and a stub in a process of its own;
- the permissions above, in the APK's UID: the microphone, Bluetooth and notifications, and no network;
- one TLS 1.3 connection from ATAK's process to the voice server, `mumble.<domain>`, on port 64738;
- a foreground service with a notification while the service is armed, and a partial wake lock in ATAK's process while
  the link needs one;
- with Volume-up PTT on, ATAK's own volume-key handling turned off in ATAK, and a media session that takes the volume
  keys outside it;
- with Headset PTT on, a receiver for the Bluetooth app's headset vendor event while the service is armed;
- with VOX on, a microphone that stays open on the headset while VOX is armed, and on Bluetooth a call that stays up;
- protobuf-javalite in ATAK's process, and kotlin-stdlib bundled in the APK's own.

## Rules that hold everywhere

- Never log keys, passwords, audio, positions or full MAC addresses. No AUDIT line carries a username or a callsign.
- Every text is plain text. HTML is never rendered.
- ATAK's bus is untrusted input. Any app can put a message on it, so every message is checked before use.
- TLS uses the platform's PKIX with explicit anchors, never a custom trust manager or host name verifier.
- Code in ATAK's process uses no process execution, class loader or reflection. The fences catch the usual spellings,
  and review covers the rest.
- Debug builds carry the SDK's public development key and belong on test handsets only.

## AUDIT lines

Security events are written at a level above the usual ones, so that no filter drops them. `:core` uses a
`java.util.logging` level named `AUDIT` that logcat shows as an error, and the edges use
`Log.e("ODVoice", "AUDIT ...")`. Read them with `adb logcat -s ODVoice`.

| Line                                           | When                                                                                                                                                                                                              | Written by | Limited |
| ---------------------------------------------- | ----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ---------- | ------- |
| `caller_attached uid=<n>`                      | A caller attached                                                                                                                                                                                                 | Service    | No      |
| `caller_rejected uid=<n>`                      | A caller was refused                                                                                                                                                                                              | Service    | Yes     |
| `foreign_start_ignored`                        | A start of the service without the current attach's token                                                                                                                                                         | Service    | Yes     |
| `vox_switch on`, `vox_switch off`              | VOX's switch changed. Never a replay of the same value                                                                                                                                                            | Service    | Yes     |
| `vox_pause_lifted reason=<reason> by=<lifter>` | A press or the switch lifted a VOX pause. The reason is MIC or USER, and the lifter is press or switch                                                                                                            | Service    | Yes     |
| `vox_sensitivity position=<p>`                 | VOX's sensitivity changed                                                                                                                                                                                         | Service    | Yes     |
| `vox_locked_connect`                           | A headset was first listed while the phone was locked, and VOX refused it                                                                                                                                         | Service    | Yes     |
| `vox_locked_usb`                               | The first VOX open refused on a USB headset after each lock                                                                                                                                                       | Service    | Yes     |
| `volume_key_foreign uid=<n>`                   | A volume key reached the session from a caller that is not the system                                                                                                                                             | Service    | Yes     |
| `service_signer_rejected`                      | The APK's signer matched no pin, so nothing was bound                                                                                                                                                             | Plugin     | No      |
| `service_refused`                              | The service refused ATAK                                                                                                                                                                                          | Plugin     | No      |
| `service_record_held`                          | A new bind got the old binder back, which still holds the service record                                                                                                                                          | Plugin     | No      |
| `vox_stray_corrected`                          | The service reported VOX on while the stored setting is off, and the plugin switched it off                                                                                                                       | Plugin     | Yes     |
| `tls_rejected reason=<reason>`                 | TLS failed. The reason is anchor (the chain reaches no anchor, or is expired), host (it names another host or use, or the host cannot be a server name), protocol (not TLS 1.3) or no_anchor (no anchor was left) | Core       | No      |
| `server_refused type=<Reject type>`            | The server rejected the login                                                                                                                                                                                     | Core       | No      |
| `kicked`                                       | The server removed ODVoice's session. Its reason, free text, is never in an AUDIT line                                                                                                                            | Core       | No      |

Any app can repeat what triggers some of these lines, and an unlimited line would rotate the evidence out of logcat.
So the lines marked Limited write their first line at once, then at most one a minute with the count of hits since.
`caller_rejected` also writes at most 8 first lines a minute across UIDs, counts the refusals of further new UIDs as
`caller_rejected uids_over_limit`, and tracks 64 UIDs at a time. The service keeps the time of its last line in a
file, so its limits hold across a process restart too: on Android 12 to 13 (API 31 to 33) any app with
`KILL_BACKGROUND_PROCESSES` may kill a cached process.

## Accepted risks

The maintainers have accepted these risks. The table says what each one leaves, and when it was decided.

| Risk                                                         | What remains                                                                                                                                                                                                                                                                                 | Decided                                   |
| ------------------------------------------------------------ | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ----------------------------------------- |
| A forged volume-key press (P29)                              | Any installed app can hand its own window a volume key, and the framework passes it on as the system's, so the media session cannot tell it from a press. While Volume-up PTT is on and ATAK is not in front, such an app can key the microphone, and repeated presses get past the 30 s cap | 2026-10-25                                |
| VOX levels in the log                                        | The log has numbers, never audio: the level and threshold at each gate open, the time at each close, and a summary each second at DEBUG. Whoever reads the log learns when VOX opened and how loud the sound was                                                                             | 2026-10-24                                |
| VOX has no cap and no duty limit                             | Sound that keeps the gate open keeps the burst on air. A pause, a bounded sensitivity range and the notification's Pause are the limits. PTT keeps its 30 s cap                                                                                                                              | 2026-10-24                                |
| VOX talks over incoming voice on wired and USB headsets      | They are half-duplex, so they miss incoming voice while VOX sends. The Settings hint says so                                                                                                                                                                                                 | 2026-10-24                                |
| Bluetooth VOX holds a call while armed                       | Alarms and notification sounds go to the headset, notifications lose their vibration and other apps' recordings get silence. The Settings hint names the first only                                                                                                                          | 2026-10-23, and 2026-10-24 for the hint   |
| Everyone who may listen to a net hears every VOX burst (P25) | Murmur grants Listen on every net that is not invite-only, and the pane counts members only, so a VOX burst, asides and room sound included, reaches listeners the wearer cannot see. The short Settings hint does not name the audience                                                     | 2026-10-24                                |
| What the wire shows about VOX (P16)                          | An on-path observer sees TLS record timing: that the user runs VOX, roughly when each burst began, and when it ended. Packets have a constant size, and only cover traffic would close the rest                                                                                              | D1, 2026-10-14. The wider text is pending |

On the forged press: it sends only to ODVoice's own server and the user's net. What remains is that anyone in or
listening to that net hears the room, and that repeated presses can fill the net. Android's microphone indicator shows
it. `volume_key_foreign` catches callers that name themselves, not a press forged through an app's own window.
ODVoice has no accessibility service with key-event filtering, which would see only real input. It would need Android
13's restricted-settings step for sideloaded apps, its screen-off delivery is uncertain, and it is a powerful
capability in the APK that holds the microphone.

## Not signed off yet

The plan's risk rows P16 (its wider text), P18, P19, P22 and P28 await sign-off, because the Mumble-style VOX change
touched all five.

- **P22, pocket VOX:** anyone in earshot of an armed headset, or holding the locked phone with its trusted headset
  still connected, can speak or play the wearer's recorded voice. The gate opens on it, and it goes out as plain talk
  under the user's callsign, which listeners cannot tell from a press.
- **P28:** an app that the user enabled as an accessibility service can drive the pane's PTT or the VOX box while the
  screen is on and unlocked, and so send room audio as the user after the screen locks.
- **P19:** other plugins in ATAK's process, under [known limits](#known-limits).
- **Headset PTT:** the vendor event is a protected broadcast that only Android's Bluetooth app can send, so no app can
  forge it. But any connected Bluetooth headset that sends `+XEVENT=TALK,1` can key the microphone while Headset PTT is
  on and the service is armed, the phone locked included. Pairing is the only check: ODVoice does not pin a headset
  address. The 30 s cap holds.

## Known limits

- **Other plugins in ATAK's process (P19):** they share ATAK's UID, so `CallerGate` cannot tell them from ATAK. Such
  code can press the PTT, set VOX and its sensitivity, and already reads the TAK credentials. ODVoice limits it: the
  binder takes only the two input ids and checked values, the sensitivity range is bounded, the pane shows the
  service's state first, and each switch, lift and sensitivity change writes an AUDIT line. Open: such code can also
  write the stored VOX setting in ATAK's data directory, which the plugin then re-sends at every focus, a pause does
  not bind it, and whether ATAK's own preference import and export can write that file is not checked yet.
- **A foreign foreground start (N19):** while the service is not armed, another app's `startForegroundService` can
  crash the APK's process: at once when no client is bound, and after the platform's foreground timeout when ATAK is
  bound but has not armed it. That is an availability loss: the service comes back when ATAK binds it again, but PTT
  waits for the next arm, which needs ATAK's window in front. Once armed, the same start is harmless. There is no
  workaround in code. On a Samsung S21 (Android 15) and S23 (Android 17) with the default timeouts (2026-11-19), the
  bound case did not crash at the timeout: the crash came when the last client unbound.
- **ATAK's bus:** any app can put a message on it. ODVoice's one receiver reads only the thumb bar's messages and can
  only send its own bus messages and open the pane. On Android 12 and 12L the first `getStringExtra` deserializes every
  value in the message, so a slow value can stall ATAK's main thread. ATAK's own receivers have the same exposure.
- **The BLE button:** the link is not bonded, so it is not authenticated. ODVoice opens only the address the user picked.

## Release signers

The APK is built unsigned. TAK.gov's Third-Party Pipeline signs it from a tagged source archive, and the release pins
depend on how it signs.

- **Debug builds** pin the ATAK SDK's development key on both sides of the binder. Its private half is public, so debug
  builds load only in developer ATAK and belong on test handsets only.
- **Release, the service pin:** `:app` binds ODVoice's service only if the plugin package is signed with one of
  `SERVICE_SIGNERS_SHA256`: TPP's plugin signer, TAK Product Center's "ATAK Untrusted Plugin Release" key,
  `f24a3805…bb8c17`, read with `apksigner` from TPP's signed 1.15.4 on 2026-10-27. TPP signs every third-party plugin
  with that key, so the pin proves the service is TPP-signed, not that it is ODVoice's. It refuses a package swapped for
  one signed with another key, a debug build for one, but not another TPP-signed APK under ODVoice's package name. Step
  5 of the [release runbook](RUNBOOK.md) checks every TPP-signed APK against it. A wrong pin fails closed: the release
  binds no service, and the pane says "Audio service not trusted".
- **Release, the caller pin:** `:audio`'s `ATAK_SIGNERS` holds ATAK-CIV's signer, `94cf4bac…8961da` (Play's 5.6.0.12,
  and TAK.gov's 5.6.0.24, 5.7.0.17, 5.7.0.18, 5.8.0.10, 5.8.0.12 and 5.9.0.4), and `ATAK_PACKAGES` is
  `com.atakmap.app.civ`, so only that ATAK may attach.
- **The release candidate run:** device test run 5 uses the release build type and fails, rather than skips, unless the
  test APK is SDK-signed and the release pins refuse it.

## Reporting

Report security issues privately to the maintainers, never in a public issue.
