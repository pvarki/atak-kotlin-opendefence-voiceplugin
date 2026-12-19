---
title: Architecture
nav_order: 4
---

# Architecture

Where each part of ODVoice runs and why, and what may cross between the parts. Features are in
[features](01-features.md) and threats in [security](04-security.md). The design is `VOICE-PLUGIN-PLAN.md` in the
planning repository, `pvarki/markdown-opendefence-pm`.

## The platform it runs against

ODVoice is built for the OpenDefence platform. The parts it relies on:

- **TAK Server:** ATAK connects to it, and ODVoice takes the voice server's host from that connection: `mumble.<domain>`
  for `tak.<domain>`.
- **The voice server:** Murmur with the platform's agent, on `mumble.<domain>` at TCP port 64738. The agent applies Deploy
  App's state: it refuses revoked users, places and moves sessions, and removes listeners that a user may not have.
  [The contract](02-integration-guide.md#the-voice-server-contract) says what ODVoice assumes of it.
- **Deploy App and the data package:** they put the client certificate and the CA into ATAK. ODVoice reads both from
  ATAK and adds no sign-in of its own.
- **ODMain:** optional. It hosts ODVoice's button on its thumb bar.

## Processes

ODVoice is one APK whose code runs in two processes, and a third that is a stub.

```mermaid
flowchart LR
  subgraph atak["ATAK's process: ATAK's UID, the network, the TAK credentials"]
    roota["VoicePlugin<br/>root A"]
    ident["AtakIdentity<br/>certificate, server, device UID"]
    ui["VoicePane<br/>PTT card, nets, settings"]
    plantc["PlantClient<br/>binds by signer"]
    core[":core VoiceClient<br/>session, TLS, nets"]
    odl["OdMainLink<br/>thumb bar"]
    odmain["ODMain<br/>another plugin"]
  end
  subgraph apk["The APK's process: ODVoice's UID, no INTERNET"]
    gate["GatedStub, CallerGate<br/>signer, package, UID"]
    plant["Plant<br/>the binder's rules"]
    svc["VoiceService<br/>root B<br/>capture, playback, VOX, SCO, BLE, volume key"]
  end
  stub["Discovery stub<br/>process :atakstub"]
  murmur["Murmur<br/>TCP 64738"]

  roota --> ident
  ident -->|Dial| core
  roota <--> ui
  roota <--> core
  roota --> plantc
  roota --> odl
  core <-->|TLS 1.3, voice and control| murmur
  plantc <-->|IVoicePlant, IVoiceListener| gate
  gate --> plant
  plant --> svc
  odl <-->|ATAK's bus| odmain
```

**The rule:** the TAK key and the network stay in ATAK's process, and the microphone, the speaker and Bluetooth stay in
the APK's own process. The APK's UID has no `INTERNET` permission, so the audio code cannot open a network connection.
The user-facing pieces run in ATAK's process because they need ATAK's pane, window and key events.

| Piece                                        | Process     | Why                                                                                 |
| -------------------------------------------- | ----------- | ----------------------------------------------------------------------------------- |
| The pane and the on-screen PTT               | ATAK        | They need ATAK's pane and window                                                    |
| Hold keys: volume up, the Samsung Active Key | ATAK        | ATAK's window delivers the key events, through the map's key listener               |
| The Mumble client, TLS and nets              | ATAK        | They need the TAK client key, which must not leave ATAK's process                   |
| Microphone capture, Opus encoding            | APK         | Only `:audio` touches the microphone, and the permission is the APK's own           |
| Playback, mixing, routing, audio focus, SCO  | APK         | The same rule: one owner for audio hardware                                         |
| BLE PTT scanner and reader                   | APK         | A BLE press must work with the screen locked, and never crosses the binder          |
| VOX                                          | APK         | It listens on the microphone                                                        |
| The volume-key media session                 | APK         | It is audio's: it takes the volume keys outside ATAK's window                       |
| The headset talk-key receiver                | APK         | It is Bluetooth's: it hears the headset's vendor event in any window                |
| The discovery stub                           | `:atakstub` | ATAK finds the plugin by it. It crashes if launched, so it has a process of its own |

## Modules

| Module   | What                                                                                                                 | Runs in                                                 |
| -------- | -------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------- |
| `:core`  | Plain Kotlin, no Android or ATAK types: the Mumble protocol, TLS, identity, nets and `VoiceClient`                   | ATAK's process                                          |
| `:audio` | An Android library: audio, Bluetooth, the PTT dispatcher and BLE PTT, VOX, the voice service and the binder contract | The APK process. Its `ipc` package also loads in ATAK's |
| `:app`   | The ATAK plugin: the entry, the pane, the identity from ATAK's stores and the binder client                          | ATAK's process                                          |

Allowed directions: `:app` to `:core`, and `:app` to `:audio` only through its `ipc` package (the AIDL stubs, the
intents and `redactMac`). `:audio` depends on nothing of ODVoice's own. Only its on-device TLS test uses `:core`'s test
fixtures. The code in ATAK's process, `:app` and `:core`, never bundles a library that ATAK ships. `:audio` bundles
kotlin-stdlib, because its process has no ATAK copy.

The plugin has two composition roots: `VoicePlugin` (root A, in ATAK's process) and `VoiceService` (root B, in the APK's
process). Key sources are listed in root A, and the BLE device families in `devices/Devices.kt`, the only list.

## The binder

`IVoicePlant` carries calls from ATAK to the service, and `IVoiceListener` carries the callbacks back. The two ship in
one APK, so the interface is never versioned.

| Direction       | What crosses                                                                                                                                                                                                  |
| --------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| ATAK to service | Opus frames to play (at most 1,000 bytes), the PTT inputs `screen` and `key`, can-talk, the settings (tones, VOX, VOX sensitivity, volume key, headset talk), PTT device scan and selection, and a key-up cue |
| Service to ATAK | Encoded frames to send, PTT states, VOX states, faults, and the PTT devices found                                                                                                                             |
| Never           | The TAK key, certificates, passwords, user names and net names. A BLE press never crosses it either                                                                                                           |

**The lifecycle:**

1. ATAK loads the plugin. Root A checks that the APK's signer is one of the pinned service signers, and binds the
   service by explicit component with one intent, from ATAK's context and with `BIND_AUTO_CREATE` alone, so the service
   inherits none of ATAK's capabilities.
2. Root A calls `attach(listener)`. `CallerGate` admits one UID at a time, after checking its package and signer. The
   service links to the listener's death and returns a fresh 128-bit arm token.
3. Root A sends the stored settings and the PTT device, and only now lets the voice client dial.
4. While ATAK's window has focus, root A arms the service with `startForegroundService` carrying the token. The service
   checks the token and enters the foreground with the microphone type, plus connected-device when Bluetooth is granted.
   On Android 14 QPR3 and later a bind alone gives no while-in-use microphone grant, so only that start can do it. The
   first `startForeground` of a service record keeps that grant only while the record is at most 10 s old, so root A
   binds anew when the binding is older than 8 s and was never armed, or after a refused arm, at most once per 8 s.
5. An unbind of the plugin's intent, or the listener's death, ends the attach: transmit stops without a tone, every
   input is released, can-talk goes false, audio is given back and the service leaves the foreground. The next attach
   starts afresh.

Any other start of the service is foreign. It is logged, undone with `stopSelf`, and `onStartCommand` returns
`START_NOT_STICKY`, so no start asks to be restarted.

## The link

`VoiceClient` is the one API to the voice link: one session at a time to one host. Its state belongs to one thread,
`odvoice-core`, a single-thread scheduler: public calls and session events are posted to it, and each dial has a
generation, so an event from an older one is dropped. Only a few volatile fields and the callbacks, `onState`,
`onVoice` and `onKeyUp`, are set or read from other threads, and the callbacks run on `odvoice-core`.

```mermaid
stateDiagram-v2
  [*] --> CLOSED
  CLOSED --> CONNECTING: connect
  CONNECTING --> SYNCED: ServerSync
  CONNECTING --> BACKOFF: failure with a retry timer
  CONNECTING --> REFUSED: failure with no timer
  SYNCED --> BACKOFF: failure with a retry timer
  SYNCED --> REFUSED: failure with no timer
  BACKOFF --> CONNECTING: timer, or connect
  REFUSED --> CONNECTING: connect
```

The diagram shows the main paths. A failure in any state leads to BACKOFF or REFUSED, a dial that finds no identity
included, and `connect` redials from every state but a LONG backoff, which keeps its timer. `disconnect` closes the
link from any state, and after it returns no callback of that client runs. Every transition out of SYNCED publishes
`canSpeak = false` before anything else, so the operator is never told that voice went out after the link dropped. The
wanted net and the wanted listens survive drops, and the client joins and listens again after every sync, permission
answer and flush, one request at a time, at most one UserState a second.

Root A builds a new client when the TAK host or port changes. It feeds the service the client's `canSpeak` through
`CanTalkMirror`, which only `odvoice-core` calls, so the service always ends on the newest value, and the last value
goes again after every attach.

## Transmit

```mermaid
sequenceDiagram
  actor U as Operator
  participant P as Pane or key, in ATAK
  participant C as PlantClient, in ATAK
  participant S as Service, in the APK
  participant V as VoiceClient, in ATAK
  participant M as Murmur
  U->>P: holds the PTT
  P->>C: pttDown(screen)
  C->>S: pttDown over the binder
  Note over S: dispatcher, then transmit: focus, SCO if needed, prime the microphone
  S-->>C: onPtt PERMIT, then TALKING
  loop every 20 ms
    S-->>C: onTx, one Opus frame
    C->>V: sendVoice
    V->>M: voice packet in a UDPTunnel frame, over TLS
  end
  U->>P: releases
  P->>C: pttUp(screen)
  C->>S: pttUp over the binder
  S-->>C: onTx, empty, last
  C->>V: sendVoice, the terminator
  V->>M: terminator
```

- **One routing decision:** captured audio leaves `TxController` in exactly one place, `deliver`. Every input reaches
  transmit through `PttDispatcher`, an OR-gate. The 30 s cap and its lock-out apply to presses, and VOX's burst has
  neither.
- **The states:** IDLE, ACQUIRING_SCO, PRIMING, PERMIT, TALKING, WARNING and DENYING. For a press, captured audio is
  discarded until TALKING and, with tones on, until the permit tone's tail has passed. A VOX open goes straight to
  TALKING, and its frames do not wait for the tone. A fresh Opus encoder serves each burst and is closed at its end.
- **Gates:** the client sends a frame only while `canSpeak` holds, and the service starts a burst only while can-talk is
  true and the service is armed.
- **VOX** uses the same path: its open presses its own input id, `vox`, which the binder can never send.

## Receive

The session thread reads frames and posts them to `odvoice-core`. A voice packet that is not a key-up goes to
`PlantClient.play`, a one-way binder call that never blocks. In the service, `AudioPlayback` decodes it with that
speaker's decoder, mixes the speakers, and `Playout` writes the mix into one track on the thread `odvoice-out`. A
key-up goes to `prepare`, about one per 500 ms from all callers, so the output is ready before the audio arrives.

## Threads

| Thread             | Process | What it owns                                                              |
| ------------------ | ------- | ------------------------------------------------------------------------- |
| ATAK's main thread | ATAK    | Root A's fields, the pane, and the start and stop work                    |
| `odvoice-core`     | ATAK    | The state of `VoiceClient`, each socket write, the Ping and the timers    |
| `odvoice-session`  | ATAK    | One per session: connect, handshake and reads                             |
| `odvoice-audio`    | APK     | Transmit, the dispatcher, routes, SCO, focus, VOX control and the BLE PTT |
| `odvoice-capture`  | APK     | The microphone's read loop                                                |
| `odvoice-play`     | APK     | Playback's decoders and the track's life                                  |
| `odvoice-out`      | APK     | The writer: 10 ms at a time into the track, with a blocking write         |
| Binder threads     | APK     | They check their arguments and post. They never block                     |

The four audio threads run at `THREAD_PRIORITY_URGENT_AUDIO`. There are no coroutines. The speakers' queues, the tone and
the link's jitter cushion are the one state that two threads write, `odvoice-play` and `odvoice-out`, under one short
lock.

## What the build keeps

| Rule                                                                                                                                                                                                 | Kept by                                                                                                                                                                         |
| ---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| `:core` has no Android or ATAK types, and links against the JDK 17 API                                                                                                                               | A kotlin-jvm module with no `android.jar`, `-Xjdk-release=17`, and a tripwire grep in AGENTS.md that is run by hand. Nothing checks Android's API level in `:core`: review does |
| Only `:audio` touches the microphone, speaker, SCO, audio focus or Bluetooth                                                                                                                         | The hook `single-audio-owner`, on every `.kt` file of `:app`                                                                                                                    |
| The APK exports exactly the service, the permission activity and the stub, asks for exactly eight permissions (never `INTERNET`) and declares only the microphone and connected-device service types | `check<Variant>ManifestSurface` in the root build script                                                                                                                        |
| The usual spellings of process execution, class loaders, reflection, custom trust managers or host name verifiers, WebViews and HTML rendering                                                       | The hook `kotlin-forbidden-apis`, and `gradle-no-exec` for `.kts`. A pattern cannot close reflection, so review covers the rest                                                 |
| No library that ATAK ships on a runtime classpath, apart from the kotlin-stdlib that `:audio` bundles and the annotations it declares                                                                | A resolution guard in the root build script, which `checkAtakShips` runs through `check`                                                                                        |
| One Kotlin level for all code: ATAK's 2.2, with warnings as errors                                                                                                                                   | `apiVersion` and `languageVersion` in the root build script                                                                                                                     |
| No other app can capture ODVoice's playback, and only `PcmTrack` builds an `AudioTrack`                                                                                                              | The hooks `playback-capture-policy`, which keeps the policy line in the track builder, and `playback-one-builder`. The manifest attribute has no check of its own               |
| The APK carries every licence text and no protobuf schema                                                                                                                                            | `check<Variant>ApkContents`                                                                                                                                                     |
| Coverage floors for instructions and branches                                                                                                                                                        | JaCoCo in `:core` and `:audio`, fail-closed                                                                                                                                     |

`:app`'s checks, the discovery stub's process and the APK contents among them, need the ATAK SDK. They run in the
local gate and in the build of each TPP zip (step 3 of the runbook), not in public CI, where `-PsdkFree=true` still
checks `:audio`'s manifest. The TPP-signed APK is checked by hand (step 5), and its signer, package, version and line
by the Signed build workflow (step 6).

## Dependencies

- **Runtime:** protobuf-javalite 4.36.2, in `:core`, so in ATAK's process: ATAK ships no protobuf. kotlin-stdlib 2.2.0,
  bundled in `:audio` only. ATAK's process uses ATAK's own copy, and the release build keeps `kotlin.*` where ATAK's
  copy wins.
- **Build and test only:** ktlint, BouncyCastle for the test certificate authority, androidx.test for the instrumented
  tests, and JaCoCo. None reaches a runtime classpath.
- Each runtime dependency is exact, hash-verified and approved by the maintainers. A new one in `:core` or `:app` is a
  crown-jewel change.

## Logging

Everything logs under one tag, `ODVoice`. `:core` uses `java.util.logging`, which Android routes to logcat, with a custom
`AUDIT` level above `SEVERE` that logcat shows as an error. The edges use `Log.e("ODVoice", "AUDIT ...")`. Debug builds
can add `TIMING` lines, numbers only, when `log.tag.ODVoice` is DEBUG. See [security](04-security.md#audit-lines) for
the AUDIT lines.

## Versions and ATAK baselines

One build serves one ATAK line, a major and minor: `atakVersion` in `gradle.properties`, 5.8.0 on `main`, from one
source tree. `gradle/atak-lines.txt` pins each line's SDK release, its `main.jar` and its takdev.
The plugin's version is `X.Y.Z+YYMMDD`, and the Android `versionCode` puts the ATAK baseline
first, so ATAK 5.6 with 1.2.3 gives `506010203`, 5.7 gives `507010203`, 5.8 gives `508010203`,
5.9 gives `509010203`, and a newer ATAK always upgrades. Each release bakes one TPP zip per line from the same tag ([MAINTAINING.md](../MAINTAINING.md#atak-lines)).
