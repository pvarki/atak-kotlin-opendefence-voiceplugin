---
title: Features
nav_order: 2
---

# Features

What ODVoice does, feature by feature, as built on `main`. Each section names the rules that guard it. The
[architecture](03-architecture.md) says where each part runs, [security](04-security.md) covers the threats, and the
[roadmap](07-roadmap.md) lists what is not built yet.

ODVoice runs on ATAK-CIV 5.6, 5.7, 5.8 and 5.9, one APK per line, and Android 12 (API 31) or later. The support table in
the README is the one list of supported baselines, Active Key models, PTT devices and the codec.

## Connection and identity

- **One connection:** from ATAK's process to the voice server, `mumble.<domain>` for the TAK server `tak.<domain>`, on
  TCP port 64738 (Mumble's default). It carries the control messages and the voice, so there is no UDP. ODVoice
  announces Mumble 1.4.0, which gives it listeners while Murmur keeps the legacy voice framing.
- **Which server:** voice uses a Deploy App TAK server, named `tak.<domain>`, that ATAK is connected to: the one the
  user chose, while ATAK is connected to it, else the first connected one in ATAK's order. It asks nothing with one
  server connected or none. With none connected the pane says "Connect ATAK to the TAK server first", and with only
  other TAK servers connected it says "No service in connected TAK server". Voice never waits for a server. It dials
  by itself as soon as ATAK connects to one. The question shows by itself only after a new TAK server connection was
  imported into ATAK, once that server and another Deploy App server are connected, and until the user answers it (a
  server, Cancel or Back). It never shows at the first start or because the pane opens. It offers the connected
  servers and stores the choice. Settings > Server > TAK server for voice and
  Tool Preferences open it too, while two or more are connected. A new server or port gets a new client.
- **The net and its server:** the net you joined is stored with the TAK server you joined it on, and joined only
  there, because `Teams/Red` exists on every deployment.
- **The credential:** ATAK's client certificate, read from ATAK's own stores: the entry for that server first, then
  ATAK's default. It is read again before every connection, so a re-enrolled certificate applies at the next one. The
  p12 bytes and ODVoice's copy of the password are zeroed once loaded, and no field in `:app` holds the key.
- **The username:** `<callsign>---<slot>`. The callsign is the certificate's CN, trimmed, with spaces turned into `_`.
  It is never ATAK's editable callsign. The slot is `<6 hex>VS1`: the first 24 bits of the SHA-256 of ATAK's device
  UID, so a device keeps its slot. A blank CN, a CN that contains `---` or ends in `-`, and a blank device UID are
  refused: there is no fallback name.
- **The trust:** TLS 1.3 only, with no fallback. The server's chain must end at a CA that is named as the issuer of
  the device's own client certificate, and must name the voice server's host. That CA comes from ATAK's truststore, or from the
  client certificate's own chain if it signed the certificate. The system's CAs are never added, and the host name is
  checked before any Mumble message goes out.
- **The link:** Closed, Connecting, Synced, Backoff or Refused. The pane shows it as a status line with a dot: green
  once synced with the audio service attached, amber on the way and while a refusal is retried, red when the link is
  refused with no retry timer or the audio service is untrusted or refused, grey when off. The line reads Connecting…
  until the device has been synced with that voice server once, and Reconnecting… after. When nothing answers at
  `mumble.<domain>` on a server never synced (the name does not resolve or the connect fails), it reads "No service in
  connected TAK server", with "OD Voice requires the Deploy App Voice service." below the PTT card. Offline it reads
  Connecting….
- **Staying connected:** a Ping every 8 s, or every 20 s in power-saving mode, which adds delay but costs less battery.
  A change of ATAK's network redials at once, apart from a long backoff, which keeps its timer. A partial wake lock in
  ATAK's process keeps the Ping and the timeouts on time on a locked phone, and lapses on its own.
- **Refusals:** every failure becomes one refusal, each with its own retry schedule. One with no timer waits for the
  next redial request: a network change, a new server, the power-saving switch, turning Voice off and on, or a plugin
  reload. So none is a dead end. The [integration guide](02-integration-guide.md#refusals) lists them with what the
  pane says.
- **Voice on:** a switch in Settings. Off, nothing is heard or sent, the PTT device is let go and the audio service is
  unbound.

Rules: `Tls` is the one place the link's TLS is built, and `Refusals` the one place a failure becomes a refusal. It
writes the AUDIT line of each refusal that has one, apart from `no_anchor`, which `Tls` writes
([security](04-security.md#audit-lines)). The key never crosses the binder.

## Nets

- **What a net is:** a channel at depth two or more on the voice server, addressed by its full path, such as
  `Teams/Red`. The root and every top-level channel, the platform's four containers `Units/`, `Missions/`, `Teams/`
  and `Roles/` among them, are never nets, and neither is a temporary channel, which any enrolled user can make. The
  root means "no net".
- **Join:** pick a net in the pane: the NET header opens the list. The choice is stored with the TAK server, joined as
  soon as the server allows it, and joined again after a reconnect, on that TAK server only. Talk is allowed only while
  the session is in the net the user last joined.
- **Leave:** the top of the Nets page shows your net with a Leave button. It stops talk at once, forgets the stored
  net, and moves the session to the root ("no net") once the server allows Enter there, so the user no longer shows in
  the net and hears it only through a listen. For five seconds the row then offers Undo, which joins the same net
  again. Where the root stays closed, the session remains in the net without talk, and the card says
  `In <net>, not joined: talk off`. Listened nets stay as they are.
- **Moved out:** if the server moves the session out of that net (an admin's move, or the net is renamed, moved or
  removed), the PTT reads JOIN A NET and the card says `No longer in <net>`. Once the client has read the move,
  nothing more is sent until the user joins a net again. Voice written just before still reaches the new net.
- **Listen:** hear a net without joining it. A toggle shows on each net that allows listening, and the choice lasts
  until the plugin restarts.
- **Followed by itself:** `Missions/Guard` whenever the server has it, every other `Missions/<name>` where Enter or
  Listen is allowed, and `Teams/<team>` and `Roles/<role>` from ATAK's team and role. Following only listens. A net
  the user has not picked is never joined.
- **Members and talkers:** the member count on the PTT card opens the list of callsigns in your net. The card line
  shows who is talking in it, unless it has to say that the net was lost, refused or is being joined. A line below the
  card shows who talks in each net you listen to. Names come only from Murmur, and show as callsigns, the part before
  `---`.
- **Refused:** a join or a listener that the server refuses is blocked until the server's next flush, and shows as
  `No access to <net>`. ODVoice does not fight the server's agent by asking again.

The team comes from ATAK's `locationTeam` preference and the role from `atakRoleType`. A user who set neither gets
`Cyan` and `Team Member`, so a fresh install follows `Teams/Cyan` and `Roles/Team Member`. A blank or non-text value
means no team or role.

Rules: `Nets` holds the tree, the permissions and the blocks, and decides in one place where ODVoice may talk.
`desiredListens` is a pure function of the tree, the team and the role, and never joins anything.

## Transmit

ATAK's window coming to the front arms the audio service, and it stays armed until the plugin unbinds it. Once armed,
BLE, volume-up and headset presses work with ATAK in the background or the phone locked. Without the arm, a press shows
"Open ATAK to restore PTT", or "Microphone permission needed" when the grant is missing.

| Input              | Where it works                                         | Notes                                                                        |
| ------------------ | ------------------------------------------------------ | ---------------------------------------------------------------------------- |
| Screen PTT         | The pane's Main page                                   | Hold to talk. Drifting off the button does not release it.                   |
| BLE PTT button     | ATAK in the background, with the screen locked too     | Scan in Settings > Devices and pick one. The known family is Pryme BT-PTT-Z. |
| Samsung Active Key | ATAK in front, on the XCover and Tab Active models     | The models that XVoice listed.                                               |
| Volume up          | ATAK in front, in other apps and with the phone locked | Off until you turn on Volume-up PTT.                                         |
| Headset talk key   | ATAK in front, in other apps and with the phone locked | Off until you turn on Headset PTT. Known to send it: FalconClaw FC-PTT.      |
| VOX                | Headset only                                           | Off until you turn it on. See [VOX](#vox).                                   |

- **The PTT's face** says whether a press can go out, and if not why: HOLD TO TX, WAIT (held, the microphone not live
  yet: speech before TRANSMITTING is not sent), TRANSMITTING, TIME LIMIT, DENIED, RELEASE, and at rest JOIN A NET,
  LISTEN ONLY, NOT CONNECTED, NO AUDIO, NO MIC and VOICE OFF. WAIT and RELEASE show only while the on-screen PTT is
  held: a press from a key or a BLE button stays on HOLD TO TX until it is on the air or denied. A haptic tick marks
  going on the air, nearing the cap and a denial, while the pane is shown. Lifting the finger, a touch cancel, hiding
  or closing the pane and leaving Main all end a press of the on-screen PTT.
- **BLE PTT buttons:** Settings > Devices scans for 10 s and lists at most 16 finds. You pick one and ODVoice opens
  that address only. ODVoice does not bond the device to Android. A link that was up and is lost is waited for at once
  with autoConnect, which the platform holds. A link that is not up yet, as at the first connection or when Bluetooth
  comes back on, is retried directly after 2, 4, 8 and 16 s, and then with autoConnect, 5 s apart. Names are cut to 32
  characters and shown as plain text, and Bluetooth addresses show and log redacted.
- **Volume-up PTT:** in ATAK, ODVoice turns off ATAK's own volume-key handling, `VolumeSwitchManager`, which cycles
  the map layers, and takes volume up from a key listener on ATAK's `MapView`. Outside ATAK, and with the phone
  locked, a media session takes the volume keys. It exists only while the setting is on, the service is armed, ATAK is
  not in front and no phone call rings or runs. While it exists, the volume keys change no volume in any app: volume
  up is the PTT, and volume down lowers the volume of the stream voice plays on by one step, the media volume on the
  speaker, wired and USB routes and the call volume otherwise.
- **Headset PTT:** a Bluetooth headset or PTT whose talk button sends the hands-free vendor command
  `AT+XEVENT=TALK,1` at the press and `TALK,0` at the release. Android's Bluetooth app passes it on as the headset
  vendor event, and ODVoice listens for it only while the setting is on and the service is armed. A press while a
  phone call rings or runs is ignored, and the headset's link going down releases a held press. It needs the Bluetooth
  permission, which the pane asks for when you turn it on. The headset stays an ordinary audio device: its microphone
  and speaker work as any Bluetooth headset's.
- **One burst, many inputs:** the inputs form an OR-gate. The first input held starts the burst, and it lasts until
  the last is released. Each input id is its own, so releasing one never releases another, with two exceptions. The
  Samsung Active Key and volume up in ATAK share the id `key`: on a phone with both, releasing either releases `key`,
  and the burst ends if nothing else holds it, though the other key is still down. And VOX is outside the OR-gate: it
  never joins a burst, and a press ends VOX's burst first.
- **The cap:** a held press ends after 30 s, with the TIME LIMIT warning 5 s before. At the cap every held input is
  locked out until its own release, so a key still held cannot start talk again.
- **PTT tones:** permit, deny and time-limit tones, off until you turn on PTT tones. Without them, talk once the PTT
  shows TRANSMITTING.
- **Bluetooth headsets:** if the headset needs its call link (SCO) for its microphone, ODVoice brings it up for the
  press. A press whose link does not come up in time is denied.
- **The codec:** Opus at 48 kHz, mono, 20 ms frames and a constant 32 kbit/s, so every packet has the same size. The
  platform's MediaCodec encodes, and a codec that cannot hold a constant bitrate denies the burst.
- **Key-up beacons:** when a press is taken, ODVoice sends an empty voice packet every 50 ms, for at most 5 s, until
  the first audio frame. It tells listeners that audio is on its way, so their output is ready.

Rules: `TxController.deliver` is the one place captured audio goes out, and `PttDispatcher` is the one place inputs
reach it. Capture runs only while the net can be talked on and the service is armed, and a press never takes VOX's
record.

## VOX

VOX opens the channel when you speak into a headset. It is off until you turn it on in Settings > TX/RX, which is your
consent.

- **Detection, as Mumble's clients do it:** each 20 ms frame's level is its RMS in dBFS after a 150 Hz high-pass,
  against absolute thresholds with no adaptive noise floor. Two loud frames in a row open the gate, and the last 10 ms
  of the second must reach the start threshold too, which keeps clicks out. It stays open for 260 ms (13 frames) after
  the last loud one. After each new input (an arm, the end of a press's burst, a route change, a reopen or a headset
  re-check) the gate decides nothing for its first 50 live frames, 1 s.
- **Hysteresis:** a closed gate needs the start threshold, -40 dBFS by default. An open gate stays open on the lower
  continue threshold, 0.9 times the start minus 9.6 dB: -45.6 dBFS by default.
- **Onset ring:** the two frames (40 ms) that opened the gate go out ahead of the burst, so the first syllable is not
  lost. Other frames outside a burst reach the detector and nothing else: never an encoder, a store or the network.
- **Sensitivity:** a slider from Less to More, 0 to 100, with a Default button that restores 50. One slider moves both
  thresholds: the start is -40 dBFS at 50, each step below raises it by 0.5 dB (-15 dBFS at 0), and each step above
  lowers it by 0.14 dB (-47 dBFS at 100). The range is bounded: even the most sensitive start sits above the
  quiet-room noise logged on one headset.
- **Levels are logged,** as numbers: an INFO line at each gate open (the frame's level and the threshold) and at each
  close (the time it was open), and a summary each second when `log.tag.ODVoice` is DEBUG. Never audio.
- **Headsets only:** a wired (3.5 mm) or USB-C headset, or a Bluetooth headset whose class is a wearable headset or
  headphones (AirPods report headphones). Voice must play on that headset too, and the live record must use its
  microphone. The phone's own speaker, earpiece and microphone, headphones without a microphone, A2DP-only devices, LE
  Audio and hearing aids never arm VOX, and neither does a car kit or speakerphone that reports another class. One that
  reports an allowed class arms it, and the log shows the class (`VOX headset check`).
- **Trust:** a headset arms VOX only if it was listed at an evaluation while the phone was unlocked since it connected.
  One that connected while the phone was locked stays refused until such an evaluation sees it. A USB headset's open is
  refused while the phone is locked, because a USB audio interface can stay connected with nothing in its jack.
- **Bluetooth:** VOX holds the call mode and SCO while armed. If SCO does not come up, or drops, VOX is not paused: it
  waits and tries again by itself, after 3 s, doubled after each failure up to 30 s. It tries at once when the devices
  change or SCO changes state without VOX's doing, and the delay starts again at 3 s once SCO has stayed up for 30 s,
  or when the wait ends.
- **No cap, no duty limit:** a VOX burst lasts as long as sound keeps the gate open, and it keeps talking while audio
  plays, as Discord's VOX does. PTT keeps its 30 s cap. Wired and USB-C headsets are half-duplex: they miss incoming
  voice while VOX sends.
- **Pauses:** the notification's Pause button, or a failed microphone record, pauses VOX. Only a press, or turning VOX
  off and on, lifts a pause, and a pause survives restarts.
- **When it sends:** the switch is on, ATAK has armed the service by being in front, the net can be talked on and the
  headset check passes. The pane says which: waiting for a supported headset, on, sending, waiting for the headset's
  call, paused, waiting for the net, or "open ATAK to re-arm".

Rules: `VoxGate` decides on levels only, `HeadsetRoute` decides which headsets qualify, and `Vox` owns arming, trust,
pauses and its own input in the dispatcher. Each switch, lift and sensitivity change writes an AUDIT line,
rate-limited.

## Receive and playback

- **Decode and mix:** one Opus decoder per speaker, at most 32, each closed after 30 s idle. Speakers who talk at once
  are mixed, Guard and your net among them.
- **Smooth playback:** a jitter cushion learned for the link, 20 to 60 ms, at most 60 ms of concealment in a row for a
  missing packet, and catch-up that drains a backlog through the talker's pauses and cuts audio more than 1 s behind.
- **Output:** one fixed order: Bluetooth, wired, speaker, earpiece. A hearing aid or LE Audio device gets no explicit
  route rather than the speaker, so the net never plays aloud next to someone who wears one.
- **Half-duplex:** on the speaker, wired and USB routes ODVoice plays no incoming voice while you transmit.
- **Not capturable:** other apps cannot capture the voice through Android's playback capture: the APK sets
  `allowAudioPlaybackCapture` to false, and the playback track allows no capture. An app that holds the microphone
  still hears the speaker.
- **Limits:** a packet over 1,000 bytes is dropped, and so is one that arrives while 256 are queued.

## The pane and settings

- **Main:** the status line and dot, the PTT card (the NET header, the card line, the member count and the PTT), then the
  faults, VOX's line and the nets you listen to. Nothing above the PTT changes height, so the PTT never moves.
- **Nets and Members:** a heading per container (Units, Missions, Teams, Roles, as the server's web client orders
  them) with its nets, each with a Join where Enter allows it ("Joined" in your net) and a Listen toggle where
  listening is allowed. Above the list, always in the same place, your net and its Leave (then Undo for five seconds),
  or "No net". Join, Leave and Undo buttons share one width. Missions, Teams and Roles fold: each heading is a bar
  with an arrow that names the nets there you listen to or joined (Guard, and your own team and role by default); a
  tap unfolds or folds it, and the one holding your net starts unfolded. Members shows who is in your net.
- **Settings:** Devices (the PTT device picker), TX/RX (PTT tones, Volume-up PTT, Headset PTT, VOX and its
  sensitivity) and Server (TAK server for voice with Change, which works while two or more Deploy App servers are
  connected, then Voice on and power-saving mode).
- **ATAK's Settings > Tool Preferences > OD Voice Preferences:** the same settings, grouped as Connection (TAK server
  for voice, which a tap changes while two or more Deploy App servers are connected, then Voice on and power-saving
  mode), PTT device (a page of its own with the selected device, Forget, Scan and the devices found), Transmit (PTT
  tones, Volume-up PTT, Headset PTT) and Voice activation (VOX and its sensitivity, in a dialog), and Help with the user
  manual where the build carries it. A change there acts as the pane's does. Nothing is stored twice.
- **Faults:** the audio service is not running, not trusted or refused, microphone permission is needed (with an Allow
  microphone button), "Open ATAK to restore PTT", the microphone failed, or Bluetooth is off.
- **Plain text only:** every text goes through `setText`, never HTML. Reject and kick reasons and BLE device names are
  cleaned first. Net and user names from the server show as sent, as plain text.
- **Foreground notification:** "Voice push-to-talk is ready" while the service is armed. While VOX is armed or sending
  it reads "Voice activation on", with a Pause button, and while VOX is paused "Voice activation paused", with none.

## On ODMain's thumb bar

With ODMain in the same ATAK, ODVoice puts a Voice button on ODMain's thumb bar (Puhe in Finnish). A tap opens the
pane, as ODVoice's own toolbar button does. ODVoice speaks ODMain's in-ATAK API version 1 for the bar alone, and the
button carries no badge. The [integration guide](02-integration-guide.md#odmains-thumb-bar) has the protocol.

## What is stored

- **In ATAK's data directory:** the net you joined with its TAK server, the selected PTT device's address, the TAK
  server you chose for voice, the Deploy App TAK servers ATAK has shown ODVoice (to notice a new one), whether a new
  one still has to be asked about, the voice servers this device synced with and the settings (PTT tones, Voice on,
  power saving, VOX, VOX sensitivity, Volume-up PTT and Headset PTT). ATAK's Clear content removes all of them except
  the settings. The listen toggles live in memory only.
- **In the APK's own no-backup directory:** VOX's pause mark and the time of the last AUDIT line, which keeps the AUDIT
  rate limits across a process restart.
- **Never stored:** keys, passwords, audio and positions. The APK's own files are kept out of Android backup and
  device transfer. ATAK's data directory, which holds the net and its TAK server, the device, the chosen TAK server, the
  known TAK servers, the pending question, the synced voice servers and the settings, follows ATAK's own rules.

## Not in ODVoice

- It sends no CoT, no chat and no channel edits, and it creates no channels. It only moves its own session and its own
  listeners.
- It talks in one net at a time, the net you joined. A second net is not built.
- Its bitrate is fixed at 32 kbit/s. The server's `max_bandwidth` is only logged when it is under 40 kbit/s.
- It has no voice commands. AGENTS.md sets the rules for them.
