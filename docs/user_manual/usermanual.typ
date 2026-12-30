// OpenDefence Voice user manual. Only its content is in this repo: formatting.typ, the logo and the fonts are
// OpenDefence's template in python-tpp-preflight, which its tpp-manual action adds when the release builds the PDF
// into each TPP zip (MAINTAINING.md, User manual; docs/user_manual/README.md says how to write it).
#import "formatting.typ": *

// Screenshots (images/) sit beside the text they belong to, as in the ATAK plugin manuals: text on the left, cropped
// captures stacked on the right in a column of the given width share, each scaled to fit its share of the height.
#let with-shots(body, width: 34%, height: 72%, ..paths) = layout(size => {
  let paths = paths.pos()
  let h = (size.height * height - 0.8em * (paths.len() - 1)) / paths.len()
  let shots = paths.map(path => box(
    width: 100%,
    height: h,
    align(center + horizon, image(path, fit: "contain", width: 100%, height: 100%)),
  ))
  grid(
    columns: (1fr, size.width * width),
    column-gutter: 1.5em,
    body, stack(spacing: 0.8em, ..shots),
  )
})

#show: userguide.with(
  plugin-name: "OD Voice",
  plugin-version: "0.0.0",
  platform: "ATAK",
  platform-version: "0.0.0",
)

#tak-slide[
  = Overview

  #with-shots(
    [
      OpenDefence Voice (OD Voice) is OpenDefence's push-to-talk voice for ATAK. It connects to your unit's voice
      server with ATAK's own certificate, so there is nothing to sign in to: once ATAK is connected to the TAK server,
      voice connects by itself.

      - Talk in one net at a time, the net you joined, and listen to other nets at the same time.
      - Talk with the on-screen PTT, a Bluetooth PTT button, the volume-up key, the Samsung Active Key, a headset's
        talk button, or by voice activation (VOX) on a headset.
      - Voice keeps working with ATAK in the background and with the device locked.

      Open OD Voice from ATAK's toolbar, or from the *Voice* button on OD Main's thumb bar. The first time, tap *Allow
      microphone*: Android asks for OpenDefence Voice's microphone, nearby devices and notifications permissions.
      Allow them all.
    ],
    "images/v1-main.png",
  )
]

#tak-slide[
  == The Status Line

  #with-shots(
    [
      Beside the OD Voice title, the status says how voice is connected. A green dot and *Connected to \<server\>*
      mean voice is connected. Amber shows *Connecting…* (voice has not connected to this server before),
      *Reconnecting…* (it has) or a refusal that is retried. Red shows a refusal that needs you. Grey shows *Not
      connected* or *Voice off*. *Connect ATAK to the TAK server first* means ATAK is not connected to a TAK server
      yet. *No service in connected TAK server* means the TAK server has no Deploy App Voice service, which OD Voice
      requires.

      OD Voice uses one of the Deploy App TAK servers ATAK is connected to. When you import a new TAK server
      connection, OD Voice asks which one to use for voice (*Choose the TAK server for voice*) once that server and
      another Deploy App TAK server are both connected. Change it later in the pane's *Settings → Server* (*TAK server
      for voice*, *Change*), or in _Settings → Tool Preferences → Specific Tool Preferences → OD Voice Preferences_.
    ],
    width: 40%,
    height: 30%,
    "images/v1-status.png",
  )
]

#tak-slide[
  = Nets

  #with-shots(
    [
      A net is a voice channel on the server, such as `Teams/Red`: the net Red in the Teams group. Nets are grouped
      under Units, Missions, Teams and Roles.

      == Join a Net

      + Tap the *NET* header on the main page. The net list opens.
      + Tap *Join* on the net you want (open its group first). OD Voice returns to the main page.
      When you open the net list again, the net's button shows *Joined*. The net is remembered and joined again after a reconnect or an ATAK restart.
      You can talk only in the net you joined.
    ],
    "images/v3-nets.png",
  )
]

#tak-slide[
  == Leave a Net

  #with-shots(
    [

      The top of the list shows *Your net* with a *Leave* button, or *No net*. Tap *Leave* to stop talking in the
      net: the PTT shows *JOIN A NET*, and OD Voice asks the server to move you out. The server may keep you in the
      net: the card then shows *In \<net\>, not joined: talk off*. You still hear the net if you listen to it. For five seconds the row shows *You left* and offers *Undo*, which joins the
      same net again and returns to the main page. The nets you listen to stay as they are.
    ],
    "images/v3b-nets-undo.png",
  )
]

#tak-slide[
  == Groups and Listening

  #with-shots(
    [
      Units are always open. Missions, Teams and Roles are bars that fold their nets away. They start closed, except
      the group that holds your net. Tap a bar to open or close it; its arrow points down when closed. Each bar names
      the nets in it that you joined or listen to.

      == Listen to a Net

      Tap *Listen* on a net to hear it without joining; it lights up while you listen. Nets you may not listen to have no *Listen*. The main page
      shows the nets you listen to, and who is talking in each.

      OD Voice also listens by itself to `Missions/Guard`, to every mission net open to you, and to your ATAK team and
      role nets. When you change *My Team* or *My Role* in ATAK, these change at once. Tap *Listen* to
      change this; the choice lasts until ATAK restarts.
    ],
    "images/v3c-nets-teams.png",
  )
]

#tak-slide[
  == What the Card Says

  #with-shots(
    [
      The *NET* header shows the net you are in, or *No net*. The line under it shows who is talking, or one of these.
      Tap the member count for the callsigns in your net.

      #table(
        columns: (auto, 1fr),
        stroke: none,
        [*Joining \<net\>…*], [The join is on its way.],
        [*No access to \<net\>*], [The server does not let you join that net. In the net list, it means you may not
          listen there.],
        [*No longer in \<net\>*], [The server moved you out of your net, or the net was removed or renamed. Join a net
          again to talk.],
        [*In \<net\>, not joined: talk off*], [You are in a net you did not join: the server put you there, or kept
          you there after *Leave*. Join it to talk.],
      )
    ],
    "images/v4-members.png",
  )
]

#tak-slide[
  = Talking

  #with-shots(
    [
      Hold the PTT on the main page and talk once it shows *TRANSMITTING*. Release it to stop. Sliding your finger off
      the button does not release it, but closing the pane or leaving the main page does.

      #table(
        columns: (auto, 1fr),
        stroke: none,
        [*HOLD TO TX*], [Ready. Hold to talk.],
        [*WAIT*], [The microphone is not live yet. Speech before *TRANSMITTING* is not sent.],
        [*TRANSMITTING*], [You are on the air.],
        [*TIME LIMIT*], [A transmission ends after 30 seconds; this shows 5 seconds before the end. VOX has no limit.],
        [*DENIED*], [The press could not go out.],
        [*RELEASE*], [Release the PTT, then press again.],
        [*JOIN A NET*], [Join a net first.],
        [*LISTEN ONLY*], [You may not talk in this net.],
        [*NOT CONNECTED*], [No connection to the voice server.],
        [*NO AUDIO*], [The audio service is not running.],
        [*NO MIC*], [The microphone permission is missing. Tap *Allow microphone*.],
        [*VOICE OFF*], [Voice is turned off in the settings.],
      )
      While the pane is open, the device vibrates briefly when you go on the air, near the time limit and when a press
      is denied.
    ],
    "images/v2-transmitting.png",
  )
]

#tak-slide[
  == Other PTT Inputs

  #table(
    columns: (auto, 1fr),
    stroke: none,
    [*Bluetooth PTT button*], [Works with ATAK in the background and the device locked. Pick it in the pane's
      *Settings → Devices*. Tested with the Pryme PTT-Z mini and the Aina PTT Smart Button.],
    [*Volume up*], [Turn on *Volume-up PTT* in the pane's *Settings → TX/RX*. Volume up then talks in ATAK, in other apps and with
      the device locked, and no longer changes the volume.],
    [*Samsung Active Key*], [On Samsung XCover and Tab Active devices, with ATAK in front.],
    [*Headset PTT*], [Turn on *Headset PTT* in the pane's *Settings → TX/RX*. The talk button of a Bluetooth headset
      or Bluetooth PTT then
      talks in ATAK, in other apps and with the device locked. It works with devices whose talk button sends a talk
      event, such as the FalconClaw FC-PTT, the Killets B01 and the Killets IOS. Android asks for the Bluetooth
      permission when you turn it on.],
  )
  Several inputs can be held at once: the transmission lasts until the last one is released.

  After you open ATAK the first time, the inputs work in the background as well. If the pane says *Open ATAK to restore
  PTT*, bring ATAK to the front once.

  == PTT Tones

  Turn on *PTT tones* in the pane's *Settings → TX/RX* for a tone when you may talk, when a press is denied and before the time
  limit. Without them, wait for *TRANSMITTING*.
]

#tak-slide[
  == PTT Devices

  Pair a headset PTT such as the FC-PTT with one device only: in testing, an FC-PTT paired with two devices once sent a
  press to the other one. A press during a phone call is ignored, and a press held when the headset disconnects ends
  at once.

  The Killets B01 and Killets IOS work through *Headset PTT*. Pair the B01 in Android's Bluetooth settings as *B01*,
  not as *B01\_BLE*. Only their PTT button works: the other buttons send nothing, and the SOS button raises no alarm.

  To pair an Aina PTT Smart Button, hold its three buttons for 3 s, tap *Scan for PTT devices*, tap *Use* on *ASB…*
  and accept Android's pairing prompt. Some devices ask twice. Afterwards the Aina reconnects without asking. Only its
  green button is the PTT; the yellow and red buttons do nothing.

  == Bluetooth Headsets

  With a Bluetooth headset, the first press after a pause takes about a second while the headset's microphone link
  opens. Hold the PTT until *TRANSMITTING*, or, if PTT tones are on, until the tone that says you may talk. If the link does not open in
  time, the PTT shows *DENIED*: press again.
]

#tak-slide[
  = Voice Activation (VOX)

  #with-shots(
    [
      VOX sends your voice without a press when you speak into a headset. It is off until you turn on *Voice
      activation (VOX)* in the pane's *Settings → TX/RX*. Android asks for the Bluetooth permission when you turn it on.

      - It needs a wired, USB-C or Bluetooth headset with a microphone, connected while the device is unlocked. A
        USB-C headset works only while the device stays unlocked. The device's own microphone and speaker never use
        VOX.
      - VOX sends any sound loud enough at the microphone, under your name, even with the device locked.
      - *VOX sensitivity*: slide towards *More* for VOX to open on quieter sound. *Default* restores the middle.
      - Pause VOX from the notification's *Pause* button. VOX also pauses if the microphone fails. A pause lasts
        until your next press, or until you turn VOX off and on.
      - Wired and USB-C headsets miss incoming voice while VOX sends. With Bluetooth, alarms and notifications sound only
        in the headset. VOX uses more battery.
      The main page says what VOX is doing: waiting for a supported headset or for the headset's call, on, sending,
      paused, or waiting for the net. *Voice activation: open ATAK to re-arm* means bring ATAK to the front.
    ],
    "images/v6-settings-txrx.png",
  )
]

#tak-slide[
  = Settings

  #with-shots(
    [
      Tap the gear at the top right of the main page to open *Settings*. The arrow at the top left of a page goes
      back to the main page. Each setting has a switch at its right.

      == Devices

      + Tap *Scan for PTT devices*.
      + Press the button on the PTT device.
      + Tap *Use* on it when it appears.
      The selected device and whether it is connected show at the top. *Forget the PTT device* disconnects it and
      forgets it.

      == TX/RX

      *PTT tones*, *Volume-up PTT*, *Headset PTT*, *Voice activation (VOX)* and *VOX sensitivity*. See
      Talking and Voice Activation.
    ],
    "images/v5-settings-devices.png",
  )
]

#tak-slide[
  == Server

  #with-shots(
    [
      - *TAK server for voice*: the TAK server whose voice OD Voice uses. *Change* lists the Deploy App TAK servers
        ATAK is connected to, and is enabled when more than one is connected. OD Voice uses the server you chose while
        ATAK is connected to it. Otherwise it uses another connected Deploy App TAK server, and goes back to yours
        when it connects again. OD Voice remembers your net with the TAK server you joined it on, and joins it only
        there.
      - *Voice on*: turn it off to stop all voice. Nothing is heard or sent, and the PTT device is disconnected. Turn it on to
        connect again.
      - *Enable power-saving mode*: the connection is checked less often. This adds delay but uses less battery.
    ],
    "images/v7-settings-server.png",
  )
]

#tak-slide[
  == In ATAK's Settings

  #with-shots(
    [
      The same settings are also in ATAK: _Settings → Tool Preferences → Specific Tool Preferences → OD Voice Preferences_. A change there works
      as it does in the pane.

      - *Connection*: *TAK server for voice* (tap it to choose another server, when more than one Deploy App TAK
        server is connected), then *Voice on* and *Enable power-saving mode*.
      - *PTT device*: a page of its own with the selected device, *Scan* and the devices found. Tap a device to use
        it.
      - *Transmit*: *PTT tones*, *Volume-up PTT* and *Headset PTT*.
      - *Voice activation*: *Voice activation (VOX)* and *VOX sensitivity*, which opens a slider with *Default*.
      - *Help*: *User manual* opens this guide.

      == Language

      OD Voice shows its texts in the device's language: Finnish on a device set to Finnish, English otherwise. This
      holds even when ATAK itself is in English. A new device language shows after ATAK loads the plugin again.
    ],
    "images/v8-tool-preferences.png",
  )
]

#tak-slide[
  = Privacy

  - OD Voice stores the net you joined with its TAK server, the TAK server you chose, the TAK servers it has seen (to
    notice a new one), the selected PTT device, the voice servers it connected to, and the settings. *Leave* forgets
    the net. ATAK's *Clear Content* removes all of them except the settings.
  - Audio, keys, passwords and positions are never stored.
  - Other apps cannot use Android's playback capture to record the voice you hear, but an app that uses the
    microphone can hear the speaker. Use a headset where others may be recording.
]
#tak-slide[
  = Messages
  #table(
    columns: (auto, 1fr),
    stroke: none,
    table.header([*Message*], [*What to do*]),
    [Connect ATAK to the TAK server first], [Connect ATAK to your TAK server. Voice follows.],
    [No service in connected TAK server], [Your TAK server offers no Deploy App Voice service. OD Voice requires it.
      Ask your administrator.],
    [Voice server not trusted], [The certificate does not match your unit's. Ask your administrator, then turn *Voice on* off and on.],
    [Voice setup error: certificate], [No valid certificate for voice. Check the server connection or enrol again, then turn *Voice on* off and on.],
    [Refused: revoked, voice disabled or certificate mismatch], [Ask your administrator. Voice retries every few
      minutes.],
    [Removed by the voice server], [The server removed you, or shows its own reason. Voice retries every few minutes.],
    [Server cannot check the certificate now], [Voice retries within seconds.],
    [Voice server not ready], [Voice retries by itself.],
    [Voice server full], [Voice retries by itself.],
    [Voice server refused], [Voice retries by itself. If it keeps failing, ask your administrator.],
  )
]

#tak-slide[
  == Audio and PTT

  #table(
    columns: (auto, 1fr),
    stroke: none,
    table.header([*Message*], [*What to do*]),
    [Audio service not running, PTT does nothing], [Turn *Voice on* off and on, or restart ATAK.],
    [Audio service not trusted, Audio service refused], [The plugin is not installed correctly. Reinstall it from
      where your unit gets its plugins, or ask your administrator.],
    [Microphone permission needed], [Tap *Allow microphone*, or allow it in Android's settings.],
    [Open ATAK to restore PTT], [Bring ATAK to the front once.],
    [Microphone failed], [Another app may hold the microphone. Close it and press again.],
    [Bluetooth is off], [Turn Bluetooth on for a Bluetooth PTT button or headset.],
  )
]
