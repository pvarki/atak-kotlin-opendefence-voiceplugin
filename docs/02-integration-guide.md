---
title: Integration guide
nav_order: 3
---

# Integration guide

How ODVoice meets the rest of the OpenDefence stack, and what you can build on it. ODVoice offers no API to other
plugins. It has three meeting points: the platform's voice server, ATAK, and ODMain's thumb bar. A fourth is for
hardware: adding a BLE PTT device family.

## Before you start

- ODVoice is an ATAK plugin, one APK per ATAK line (5.6, 5.7, 5.8 and 5.9). Its code runs in ATAK's process, and its
  voice service runs in the APK's own process.
- It exports no API for other plugins. Its binder is private: `CallerGate` admits only ATAK, after checking ATAK's
  signer and package. Other plugins load into ATAK's process and share its UID, so their code could reach the binder.
  That is a known limit ([security](04-security.md#known-limits)), not an interface to build on.
- Nothing in other plugins needs to change. ODMain's bar is optional, and ODVoice works without it.

## The voice server contract

ODVoice is coded against the platform's voice server: Murmur, its agent and `mumblermapi`. The server side lives in the
platform repository. ODVoice follows `identity.py`, `tickets.py` and `channels.py` of the platform's `feat/voice-murmur`
at commit 841f2da, and the contract is to be checked again when that branch reaches the platform's main.

### Identity

- The certificate is the credential. ODVoice sends no password and no access token.
- The username is `<callsign>---<slot>`. The callsign is the certificate's CN, trimmed, with spaces turned into `_`.
  The server checks it against the certificate's CN again, so a mismatch can only cause a refusal, never a bypass.
- The slot matches `[A-Za-z0-9_-]{1,64}` and never starts with `web-` in any case, which the server keeps for browsers.
  Two devices with one slot would keep kicking each other off. So ODVoice derives the slot from the device UID, and
  refuses to connect without one.
- The server certificate must chain to a CA that is named as the issuer of the device's own client certificate, and
  name the voice server, `mumble.<domain>` for the TAK host `tak.<domain>`. ODVoice accepts no other CA, public ones
  included, and no other name: Murmur has its own so that it never holds a key for TAK's.

### The channel tree and permissions

- The root has four containers: `Units/`, `Missions/` (one channel per mission, and `Guard`), `Teams/` (one per ATAK
  team colour) and `Roles/` (one per ATAK role). A net is a channel below a container, addressed by its full path.
- ODVoice reads the permissions from `PermissionQuery` replies: Enter (0x04), Speak (0x08) and Listen (0x800). It
  queries every channel at sync, each new channel when it appears and every channel again after a flush. It also reads
  `PermissionDenied`, for the type of a refused request.
- A flush makes every answer stale. A stale answer still lists the net and keeps Speak, and only a fresh answer allows a
  join or a listen. Murmur flushes the client on every ACL change anywhere and on each of the client's own moves.
- ODVoice never fights the server's agent. After a refused join (Enter denied, or a full channel), a refused listen or
  a listener the server removed, it does not ask again until the next flush. After a move that is not its own out of
  the net it joined, it joins again only when the user does. The agent only ever removes a listener, and never adds
  one.
- A `Units/` net shows only if it, or a net below it, has Enter. Ancestors stay for context.
- ODVoice sends five kinds of control message: Version, Authenticate, Ping, UserState (to join, to leave for the root
  and to listen) and PermissionQuery. It creates no channels, links or ACLs.

### Voice

- Opus at 48 kHz, mono, 20 ms frames and a constant 32 kbit/s. Any frame duration is accepted when receiving. A voice
  packet over 1,024 bytes is dropped.
- A key-up is an empty voice packet with no terminator. ODVoice sends them while a press waits for its first frame.
  Murmur 1.5 relays them. Receivers that predate them, ODVoice's own earlier parser and the browser client's player
  among them, drop them unplayed, and other clients are untested.
- The fixed encoder needs about 40,000 bit/s of the server's `max_bandwidth` with Mumble's overhead. ODVoice logs a
  warning below that and does not adapt.

### Refusals

Every failure becomes one refusal with one retry schedule. The schedules are SHORT (1, 2, 4, 8 s, then every 10 s),
NORMAL (1, 2, 4, 8, 15, 30 s, then every 60 s) and LONG (30 s, 1 min, 2 min, then every 5 min), plus STOP, which has no
timer: the next network change, server change or plugin reload retries. So no refusal is a dead end. The attempt count
resets at sync and when the schedule changes, and a retry request during a LONG backoff keeps its timer.

| What happened                                                                                 | The pane says                                                                        | Retry  |
| --------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------ | ------ |
| The chain reaches no anchor, names another host, or the handshake is not TLS 1.3              | Voice server not trusted                                                             | STOP   |
| No client certificate in ATAK or none valid now, a refused CN, a blank device UID, no anchor  | Voice setup error: certificate                                                       | STOP   |
| Reject NoCertificate                                                                          | Voice setup error: certificate                                                       | STOP   |
| Reject WrongUserPW: revoked, voice disabled or a CN mismatch                                  | Refused: revoked, voice disabled or certificate mismatch                             | LONG   |
| The server removed our session                                                                | The server's reason, cleaned, else "Removed by the voice server"                     | LONG   |
| Reject AuthenticatorFail: the server cannot check the certificate now                         | Server cannot check the certificate now                                              | SHORT  |
| Reject WrongServerPW: the server's agent is down                                              | Voice server not ready                                                               | NORMAL |
| Reject ServerFull                                                                             | Voice server full                                                                    | NORMAL |
| Any other Reject: None, WrongVersion, InvalidUsername, UsernameInUse                          | Voice server refused                                                                 | NORMAL |
| The TCP connect failed: the name does not resolve, or it is refused, unreachable or times out | Connecting…, Reconnecting… once synced before, or No service in connected TAK server | NORMAL |
| A link error: I/O error, end of stream, timeout, a frame over 256 KiB, any other SSLException | Connecting…, or Reconnecting… once synced before                                     | NORMAL |

Each Reject, removal and TLS failure writes one AUDIT line. A lost link and a failed connect write a warning only.

## What ODVoice reads from ATAK

- **The certificates:** the client certificate and the truststore, from ATAK's certificate store (the entry for that
  server and port first, then ATAK's default). Their passwords come from ATAK's credentials store: for a certificate
  from the per-server entry, the entry for the server's host first, then the default; for ATAK's default certificate,
  the default.
- **The servers:** ATAK's configured TAK servers (`TAKServerListener.getServers`): each one's connect string, name and
  whether it is connected, and a signal when ATAK's outputs change. Voice uses a Deploy App server ATAK is connected
  to: the user's choice while connected, else the first connected one, and it dials by itself when one connects. A
  Deploy App server ODVoice has not seen before, while it has seen others, is an import of a new TAK server
  connection, and the question which server to use shows once it and another Deploy App server are connected.
- **The device UID:** `MapView.getDeviceUid()`, for the slot.
- **Team and role:** `locationTeam` and `atakRoleType` in ATAK's default preferences, to follow `Teams/` and `Roles/`.
  The role key is not confirmed against ATAK yet, and a user who set neither gets `Cyan` and `Team Member`.
- **The window:** ATAK's window focus, to arm the service, and the key events of ATAK's `MapView`, for the hold keys.
- **The volume keys:** while Volume-up PTT and voice are both on, ODVoice disables ATAK's `VolumeSwitchManager`, which
  would cycle the map layers. It enables it again when either goes off and when the plugin stops.
- **The plugin entry:** `IPlugin` from `assets/plugin.xml`, with a pane and a toolbar item. ODVoice never uses
  `AbstractPlugin`, `DropDownMapComponent` or `DropDownReceiver`.
- **Clear content:** ATAK's clear content removes the stored net with its TAK server, the PTT device, the chosen TAK
  server, the known TAK servers, the pending question and the synced voice servers.

It writes none of ATAK's preferences, imports nothing and sends no CoT.

## ODMain's thumb bar

ODVoice is a provider of ODMain's in-ATAK API, version 1, for the thumb bar alone. The contract is
`contract/IN-ATAK.md` in the ODMain repository, and ODVoice's `OdMainBar` is a copy of the protocol written from it,
with no ODMain dependency. If this page and the contract differ, the contract wins. The contract is unreleased, so
ODVoice is to be checked against it again when ODMain releases version 1.

The button: provider `fi.opendefence.atak.voice` (the APK's package), topic `voice`, label `Voice` (`Puhe` in Finnish),
app `ODVoice`, and as its icon the identifier of ODVoice's own toolbar item, which is also the package name. ODMain
draws that picture. ODMain holds at most two family buttons, ordered by provider id, so the bar reads Chat (ODMatrix),
then Voice. A tap opens ODVoice's pane, as its toolbar button does, and sends nothing back.

```mermaid
sequenceDiagram
  participant V as ODVoice
  participant O as ODMain
  actor U as User
  Note over V: start: new key
  V->>O: PING (id)
  O-->>V: PING.result (id, v, vmin, ver, nonce)
  V->>O: BAR_OFFER (nonce, key, label, icon)
  Note over O: later, when the menu opens or after a tap
  O->>V: HANDOFF_DISCOVER (nonce)
  V->>O: BAR_OFFER again
  U->>O: taps Voice on the bar
  O->>V: BAR_TAP (provider, topic, key, call)
  Note over V: opens its pane
  Note over V: stop
  V->>O: BAR_WITHDRAW (nonce)
```

ODVoice sends three messages: `PING` at each start and on a DISCOVER whose nonce it does not hold, `BAR_OFFER` on a good
reply to its latest PING and on every DISCOVER that carries its nonce, and `BAR_WITHDRAW` at stop when it holds a
nonce. It takes three: `PING.result`, `HANDOFF_DISCOVER` and `BAR_TAP`. It never sends `BAR_BADGE` or a hand-off, since
it counts nothing and hands nothing over.

- **The nonce** comes only from the reply to ODVoice's latest PING. The PING's `id` is a fresh 32-character hex token
  that takes one reply. A DISCOVER is only a cue and never gives a nonce.
- **A tap** counts only with ODVoice's own provider and topic, this start's key and a valid `call`.
- **Every extra** read is one the message lists, read by name with `getStringExtra`, equal to ODVoice's own value or
  matching an anchored, bounded pattern. A message with one missing or malformed is dropped whole and unlogged.
- **Versions:** a reply from an ODMain whose versions leave out 1 gives nothing, and ODVoice offers nothing.
- **Reach:** the link's only effects are its own bus messages and opening the pane. It never reaches the binder, so no
  press or capture, nor the voice client, the settings or map data. Widening that is a crown-jewel change.
- **Without ODMain** nothing visible changes. ODVoice registers one receiver and sends one PING at each start.

## Add a BLE PTT device family

A device that signals its button as a notification on one GATT characteristic fits the existing reader. Pryme BT-PTT-Z
is the model.

1. Find the advertised name prefix, the GATT service and the notify characteristic that carries the button state, and
   the mask over the notification's first byte that means pressed (Pryme's is `0xFF`: any non-zero byte).
2. Add `audio/src/main/kotlin/fi/opendefence/atak/voice/audio/devices/<Family>.kt` with a `GattPttConfig` holding those
   four values, as `Pryme.kt` does. Add it to `DEVICES` in `Devices.kt`, the only list of families.
3. Keep the product name inside `devices/`. The `git grep` in AGENTS.md names the known products, so add the new one
   to its pattern in the same change.
4. Test the config and the scan filter, as `PrymeTest` does. The edge logic is the same for every family, and
   `BitmaskGattPttReaderTest` covers it.
5. Check a real device, and record it in the README's support table.

What the reader does: the scan keeps a device that advertises the family's service or a name that starts with its
prefix, either of which can be spoofed, so it only keeps unrelated devices out of the list. The user picks one, and
only that address is opened. The PTT is down while the first byte of a notification has a bit of the mask set, and an
edge fires only when that changes. The edge stays inside the APK: the binder takes only the `screen` and `key` inputs.

A device with another wire format needs a different reader. A key source that needs ATAK's key events goes in
`app/src/main/kotlin/fi/opendefence/atak/voice/devices/` as a `HoldKey`, and root A lists it.

## What other plugins cannot rely on

ODVoice gives another plugin no supported way to press the PTT, play or read audio, join or listen to a net, or read
who is talking. Code in ATAK's process shares ATAK's UID and can reach the binder anyway, which is a known limit
([security](04-security.md#known-limits)), not an interface. If your plugin needs one of these, ask for it as a change
to ODVoice. A new binder method or bus message is a crown-jewel change ([security](04-security.md#what-is-protected))
and gets that review.

## Troubleshooting

| Symptom                                     | Likely cause                                                                                                     |
| ------------------------------------------- | ---------------------------------------------------------------------------------------------------------------- |
| Connect ATAK to the TAK server first        | ATAK is connected to no TAK server. Voice connects by itself once it is                                          |
| No service in connected TAK server          | The TAK server is not named `tak.<domain>`, or nothing answers at `mumble.<domain>`: no Deploy App Voice service |
| Audio service not trusted                   | The APK's signer is not one of the build's pinned service signers. Nothing was bound                             |
| Audio service refused                       | The service refused ATAK: ATAK's signer or package is not pinned in this build                                   |
| Audio service not running, PTT does nothing | The service's process ended, or is not bound yet. Android starts it again                                        |
| NO AUDIO                                    | The audio service is not attached                                                                                |
| NO MIC, Microphone permission needed        | The APK lacks the microphone permission. Tap Allow microphone                                                    |
| Open ATAK to restore PTT                    | The service is not armed. Only ATAK's window in front can arm it                                                 |
| JOIN A NET                                  | The session is not in the net you joined, or you joined none                                                     |
| LISTEN ONLY                                 | You are in the net, but have no Speak there, or the server muted or deafened you                                 |
| `No access to <net>`                        | The net is gone or closed to you, or the server refused the join or the listener                                 |
| `No longer in <net>`                        | The server moved the session out of your net, or the net went away. Join a net again                             |
| Bluetooth is off                            | A scan or a BLE PTT needs Bluetooth                                                                              |
