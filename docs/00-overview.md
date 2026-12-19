---
title: Overview
nav_order: 1
permalink: /
---

# OpenDefence Voice

ODVoice is an ATAK plugin for push-to-talk (PTT) voice. It puts the OpenDefence platform's voice server inside ATAK:
hold a button, talk to your net, and hear the others, with the map still in front of you.

> TAK.gov's Third-Party Pipeline signs each release, which carries one APK per ATAK line. The support table in the
> README lists the ATAK lines, the PTT devices and the codec.

## The problem

ATAK is built to share positions and marks, and push-to-talk voice is a plugin's job. A separate voice app would bring a
second sign-in and a second set of settings for every user.

## What ODVoice does

ODVoice reuses what ATAK already holds: the TAK server's address and the client certificate from the TAK data package.
The certificate is the credential. There is no password and no separate sign-in.

- **Talk:** hold the PTT on the screen, press a Bluetooth LE (BLE) PTT button or, if you turn it on, hold volume up.
  Or turn on VOX and just speak into a headset.
- **Nets:** a net is a channel on the voice server. Join one to talk in it, and listen to others. ODVoice follows
  Guard, the missions, your team and your role by itself, but following only listens: it joins only the net you
  picked.
- **See who is there:** who is in your net, and who is talking now, in your net and in the nets you listen to.
- **Hear everyone:** the nets you follow are mixed and played on one output: a Bluetooth headset, a wired headset or the
  speaker.

ODVoice's own content is voice: it sends no CoT, no chat and no channel edits. Joining a net moves only its own
session.

## How it fits together

ODVoice is one APK. Its code in `:app` and `:core` runs inside ATAK's process, where the TAK client key lives and the one
network connection is made. Its code in `:audio` runs in the APK's own process, which owns the microphone, the speaker
and Bluetooth, and has no `INTERNET` permission. The two talk over one binder, and the service takes calls only from
ATAK.

```mermaid
flowchart LR
  subgraph atak["ATAK's process, on the phone"]
    app[":app<br/>pane, PTT, identity"]
    core[":core<br/>Mumble client, TLS, nets"]
    odmain["ODMain<br/>thumb bar"]
  end
  subgraph apk["ODVoice's own process, in the same APK"]
    audio[":audio<br/>voice service<br/>microphone, speaker, Bluetooth"]
  end
  murmur["Voice server<br/>Murmur, TCP 64738"]
  deploy["Deploy App<br/>enrolment"]

  app <--> core
  app <-->|binder, behind CallerGate| audio
  core <-->|TLS 1.3, client certificate| murmur
  odmain <-->|ATAK's bus| app
  deploy -->|data package, certificate| atak
```

| Module   | What                                                                                                    | Runs in               |
| -------- | ------------------------------------------------------------------------------------------------------- | --------------------- |
| `:core`  | Plain Kotlin: the Mumble protocol, TLS, identity, nets and `VoiceClient`, the one API to the link       | ATAK's process        |
| `:audio` | The Android edge: audio, Bluetooth, the BLE PTT, VOX and the voice service                              | The APK's own process |
| `:app`   | The ATAK edge: the plugin entry, the pane and hold keys, identity from ATAK's stores, the binder client | ATAK's process        |

The binder is `IVoicePlant` (calls from ATAK to the service) and `IVoiceListener` (callbacks the other way). Every
call passes `CallerGate`, which admits only ATAK, checked by its signer and package. ATAK's side loads only the `ipc`
package of `:audio`: the binder stubs and intents. The service never sees the TAK key or the network, and the plugin's
code in ATAK's process never touches the microphone, the speaker or Bluetooth. [Architecture](03-architecture.md) has
the details.

## ODVoice on ODMain's thumb bar

ODVoice works alone. With ODMain in the same ATAK, ODVoice also has a button on ODMain's thumb bar that opens its pane.
This is ODMain's in-ATAK API, version 1. Without ODMain nothing visible changes. See the
[integration guide](02-integration-guide.md#odmains-thumb-bar).

## Next

- [Features](01-features.md): what ODVoice does today, feature by feature.
- [Integration guide](02-integration-guide.md): what ODVoice expects of the voice server and ATAK, the thumb bar and how
  to add a PTT device.
- [Architecture](03-architecture.md): processes, modules, the binder and the data flow.
- [Security](04-security.md): crown jewels, `CallerGate`, AUDIT lines and accepted risks.
- [Licensing](05-licensing.md): the licence and the third-party notices.
- [Development](06-development.md): build, test and release.
- [Roadmap](07-roadmap.md): what is not built yet.

## Words used here

| Word          | Meaning                                                                                                |
| ------------- | ------------------------------------------------------------------------------------------------------ |
| ATAK          | The Android TAK client. ODVoice targets ATAK-CIV 5.6 to 5.9.                                           |
| TAK Server    | The server ATAK connects to. ODVoice reads its address from ATAK.                                      |
| Data package  | What sets ATAK up for a deployment. It carries the client certificate and the CA.                      |
| Deploy App    | OpenDefence's enrolment service: it issues certificates and decides who is an admin.                   |
| Murmur        | The Mumble server. The platform runs one for voice, with an agent that applies Deploy App's state.     |
| Net           | A channel on the voice server, addressed by its full path, such as `Teams/Red`.                        |
| Guard         | The net ODVoice listens to by default, `Missions/Guard`.                                               |
| Callsign      | The CN of the client certificate. It is how others see you in a net.                                   |
| PTT           | Push to talk: you talk while you hold the input.                                                       |
| BLE PTT       | A Bluetooth LE button that acts as a PTT.                                                              |
| VOX           | Voice activation: the headset's microphone opens the channel when you speak. Off until you turn it on. |
| Binder        | Android's way for two processes to call each other. ODVoice has one, between ATAK and its service.     |
| CallerGate    | The check in front of every binder call: who may drive the microphone.                                 |
| SCO           | The call audio link a Bluetooth headset uses for its microphone.                                       |
| TPP           | TAK.gov's Third-Party Pipeline, which builds and signs plugin releases.                                |
| ODMain        | The OpenDefence Main plugin. It hosts the family plugins and has a thumb bar at the bottom of the map. |
| Family plugin | Another OpenDefence ATAK plugin, such as ODMatrix.                                                     |
