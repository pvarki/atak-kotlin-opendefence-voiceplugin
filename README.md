# OpenDefence Voice (ATAK plugin)

[![Release](https://github.com/pvarki/atak-kotlin-opendefence-voiceplugin/actions/workflows/push_to_main.yml/badge.svg)](https://github.com/pvarki/atak-kotlin-opendefence-voiceplugin/actions/workflows/push_to_main.yml)
[![Vulnerabilities](https://github.com/pvarki/atak-kotlin-opendefence-voiceplugin/actions/workflows/vulnerabilities.yml/badge.svg)](https://github.com/pvarki/atak-kotlin-opendefence-voiceplugin/actions/workflows/vulnerabilities.yml)
[![Version 1.25.0+261220](https://img.shields.io/badge/version-1.25.0+261220-0969da?labelColor=24292e)](https://github.com/pvarki/atak-kotlin-opendefence-voiceplugin/releases)
[![ATAK 5.6 to 5.9](https://img.shields.io/badge/ATAK-5.6%20to%205.9-5b6b2e?labelColor=24292e)](#support)
[![TAK.gov TPP signed releases](https://img.shields.io/badge/TAK.gov%20TPP-signed%20releases-2da44e?labelColor=24292e)](https://github.com/pvarki/atak-kotlin-opendefence-voiceplugin/releases/latest)
[![Licence MPL 2.0](https://img.shields.io/badge/licence-MPL%202.0-6e7781?labelColor=24292e)](LICENSE)

An ATAK plugin that puts push-to-talk voice beside the map, on the OpenDefence platform's voice server.

<img src="docs/images/odvoice-net.png" alt="OD Voice under the ATAK map, connected to a server, on the Missions/Guard net with one member and the HOLD TO TX button." width="360">

### Features

- push-to-talk from the on-screen button, a Bluetooth PTT button, the volume-up key, the Samsung Active Key or a
  headset's talk button
- voice activation (VOX) on a wired, USB-C or Bluetooth headset, off until you turn it on
- one net to talk in, and other nets to listen to at the same time
- automatic listening to `Missions/Guard`, the mission nets open to you, and your ATAK team and role nets
- who is in your net and who is talking
- voice with ATAK in the background and the device locked
- playback on a Bluetooth headset, a wired headset or the speaker
- settings in the pane and in ATAK's Tool Preferences
- texts in English and Finnish
- a Voice button on ODMain's thumb bar, with ODMain in the same ATAK

### Availability

OD Voice is built for the OpenDefence platform. The platform runs a TAK server and a voice server side by side: Murmur,
the Mumble server, with the Deploy App integration. OD Voice connects to the voice server with the client certificate
ATAK already holds for the TAK server, so there is no password and no separate sign-in.

It needs the platform's Deploy App voice service. With a TAK server that has none, the pane says "No service in
connected TAK server".

There is no connection to configure. The voice server's address comes from the TAK server ATAK is connected to, and the
certificate comes from ATAK. When more than one Deploy App TAK server is connected, OD Voice asks which server's voice
to use.

### If you're looking for configurable voice plugin for TAK, check out [the XVoice plugin](https://github.com/TX-TAK/TAK-XVoice).

We appreciate the XVoice plugin as a model for ours.

### Built upon

- ATAK: OD Voice uses the ATAK SDK's current plugin pattern (`IPlugin`, `IHostUIService`, `Pane`, `ToolbarItem`).
- Mumble: a client of its own in plain Kotlin, over TLS 1.3, with its messages from
  [protobuf-javalite](https://github.com/protocolbuffers/protobuf). Android's MediaCodec encodes the Opus voice.
- TAK-XVoice: parts of the audio and PTT code derive from it (Apache License 2.0, see [NOTICE](NOTICE)).

## Documentation

The developer docs are the site in [docs/](docs/00-overview.md), published with GitHub Pages from that folder.

## Modules

- `:core` is plain Kotlin with no SDK: the Mumble protocol, TLS, identity and nets. Public CI builds and tests it.
- `:audio` is the Android edge: audio, Bluetooth and PTT in the plugin APK's own process. It needs the Android SDK
  but not the ATAK SDK, so public CI builds and tests it too.
- `:app` is the ATAK edge. It needs the ATAK SDK, which may not be redistributed.
- Every module compiles at ATAK's Kotlin level (2.2) and bundles nothing ATAK ships. The one exception is
  `:audio`'s kotlin-stdlib 2.2.0, for the APK's own process, where ATAK's copy does not exist. It ships in the
  APK at its own package, `kotlin`, where ATAK's copy wins inside ATAK's process.
- [ATAK-NOTES.md](ATAK-NOTES.md) lists what ATAK and TAK.gov's Third-Party Pipeline do that a plugin has to work around.

## Prerequisites

- A JDK 17 to 24: Gradle 8.14 does not run on JDK 25. Android Studio's bundled JDK 21 works; CI uses Temurin 17.
- The Android SDK with `platforms;android-36` and `build-tools;35.0.0` (AGP 8.13's default). AGP installs a missing
  one from Google, as on TPP's build hosts; only Maven dependencies are hash-verified.
- The ATAK CIV (civilian) SDK from TAK.gov for each ATAK line you build: 5.6.0.26 for 5.6, 5.7.0.17 for 5.7,
  5.8.0.10 for 5.8 and 5.9.0.3 for 5.9 are the reviewed releases ([MAINTAINING.md](MAINTAINING.md#atak-lines)). It may not be redistributed, so it is never in this
  repo.
- No `gradlew.bat`: CRLF conflicts with the `forbid-crlf` hook. On Windows, build in WSL2.
- prek and bump-my-version, per user (`uv tool install prek`, `uv tool install bump-my-version`), and for the
  release checks the SDK's `cmdline-tools;latest` (apkanalyzer).
- `local.properties` (gitignored), with the SDK's own development key for debug builds:

  ```properties
  sdk.dir=<Android SDK>
  sdk.path=<ATAK SDK folder>
  takDebugKeyFile=<ATAK SDK folder>/android_keystore
  takDebugKeyFilePassword=<signingConfigs.debug in the SDK's samples/helloworld/app/build.gradle>
  takDebugKeyAlias=<the same place>
  takDebugKeyPassword=<the same place>
  ```

  To build every line from one checkout, replace `sdk.path` with one `sdk.path.<line>=<that line's SDK folder>` per
  line (`sdk.path.5.7=…`): takdev reads a plain `sdk.path` before anything else, so it would build every line against
  that SDK, and the build refuses that. Every line's SDK ships the same development key.

  A build uses one SDK folder for takdev and `main.jar`, and fails unless that folder holds an SDK of the line.
  `gradle/atak-lines.txt` names the reviewed release: another patch release of the line builds with a warning that
  names its hashes, so check that such an SDK is TAK.gov's. With no `sdk.path` set, a checkout in an SDK's `samples/`
  folder uses that SDK. A checkout inside another SDK or an ATAK source tree fails, because takdev would take that
  `main.jar`.

  Do not copy the SDK guide's `local.properties`. Its `takrepo.*` settings switch takdev to devkit mode, TPP's build
  from artifacts.tak.gov (AGENTS.md, Gotchas), and the build refuses its `takdev.plugin`: takdev comes from the SDK
  folder.

## Commands

See [AGENTS.md](AGENTS.md#commands). The full gate builds the line that `atakVersion` in `gradle.properties` names,
5.8 on `main`. Another line from the same checkout, here 5.6, with `sdk.path.5.6` in `local.properties` or
`-Psdk.path=<5.6 SDK folder>`: `./gradlew -PatakVersion=5.6.0 check :app:assembleCivDebug :app:assembleCivRelease`.
A plugin loads only in the ATAK line it was built for: install the developer ATAK of that line (`atak.apk` in its
SDK folder).

## Device tests

`:audio`'s instrumented tests run by hand on a test handset or emulator. The test APK carries the shipped APK's
targetSdk (the catalog's `targetSdk`), so the platform applies the same rules to both. Each run skips the cases that
belong to another run, with a message that says which, and still reports success, so a full pass takes all five
runs, and run 5 tests the release build type:

1. With the four `takDebugKey*` settings, the test APK carries the debug pin, and the service cases attach as
   developer ATAK: `./gradlew -PsdkFree=true :audio:connectedDebugAndroidTest`. AGP installs the test APK without
   runtime permissions, so every case that attaches grants `RECORD_AUDIO` itself (UiAutomation, as the shell would).
   It includes the two BLE-hold cases of `VoiceServiceTest` (a binder release of the BLE id changes nothing; after
   ATAK's teardown with a second client bound, a BLE down gives the deny tone and never captures). They act as the
   selected device's reader through the in-process Plant, so they need no BLE device and pass with Bluetooth on or off.
2. With `-PforeignTestSigner=true` added, the test APK keeps the platform debug key, and the service must refuse it
   on every call (J2's foreign-signed caller).
3. The cases without `RECORD_AUDIO`, with the `takDebugKey*` settings, on a fresh install (a revoke kills the test
   process, so they cannot share run 1; they fail if the grant is still there):
   `./gradlew -PsdkFree=true :audio:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.noMic=true '-Pandroid.testInstrumentationRunnerArguments.class=fi.opendefence.atak.voice.audio.capture.AudioCaptureTest,fi.opendefence.atak.voice.audio.service.VoiceServiceTest#attachWithoutRecordAudioReportsTheFaultAndDoesNotCrash'`.
4. N19 on its own, which is expected to crash the test process about 10 s after the start on Android 12 and 12L,
   and about 40 s after on 13 and later (`ForeignForegroundStartTest` says why; the test waits 15 s or 60 s). Where
   `adb shell dumpsys activity settings` shows a non-default `service_start_foreground_timeout_ms` or
   `service_start_foreground_anr_delay_ms`, pass their sum plus a margin as
   `-Pandroid.testInstrumentationRunnerArguments.n19WaitMs=<ms>`:
   `./gradlew -PsdkFree=true :audio:connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=fi.opendefence.atak.voice.audio.service.ForeignForegroundStartTest -Pandroid.testInstrumentationRunnerArguments.n19=true`.
   On a Samsung S21 (Android 15) and S23 (Android 17) with the default timeouts (read 2026-11-19), the bound process
   outlived the timeout: the test fails at 60 s with "N19 did not reproduce", and the process crashes at the unbind
   that follows, with `ForegroundServiceDidNotStartInTimeException`. A handset shows one of the two.
5. Against the release build type, whose `ATAK_SIGNERS` and `ATAK_PACKAGES` admit only Play
   ATAK, with the `takDebugKey*` settings:
   `./gradlew -PsdkFree=true -PreleaseCandidateTest=true :audio:connectedReleaseAndroidTest`. The switch
   passes the SDK development key's digest to the test run, and `theReleaseBuildRefusesTheSdkSignedTestApk` and
   `aCallerSignedWithAnotherKeyIsRefusedOnEveryCall` fail, rather than skip, when the test APK is not SDK-signed or
   the release pins accept it. The service refuses every call (`adb logcat -s ODVoice` shows AUDIT
   `caller_rejected`), `TlsOnDeviceTest` passes, and the cases that need a pinned caller skip. This run adds two
   checks to the JVM tests, that the test APK is SDK-signed and that the release build as built, on the device's
   package manager, admits neither its package nor its signer.

## Release

[docs/RUNBOOK.md](docs/RUNBOOK.md) holds the release: the device tests before the merge, the TPP zip from a tag on
reviewed `main`, the release checks, the TPP-signed APKs and the Signed build workflow, publishing on the update
server, and support.

Debug builds carry the SDK development key and load only in developer ATAK. Never put one on an operational
device. TPP's signed APKs load only in Play or TAK.gov ATAK, so test a release there.

## Vulnerabilities

`vulnerabilities.yml` runs python-tpp-preflight's shared scan daily, on pull requests that change dependencies, and
by hand (that repository's `docs/ci.md`). A known vulnerability in what the APK ships, `app/gradle.lockfile`, fails the
run. Update the library, or accept the advisory in `osv-scanner.toml` with an end date and a reason; either way it is a
pull request, so a release.

## TPP preflight

Each pull request from a branch of this repository replays TPP's build of every ATAK line (`tpp_preflight.yml`), with
python-tpp-preflight's action (that repository's `docs/ci.md`). The job reads the ATAK SDKs from the organisation's
internal packages, `ghcr.io/pvarki/atak-civ-sdk-<line>`, which every member of the organisation can pull, and everyone
who can push a branch here can read them through the job: membership and write access are only for people who may hold
the SDK. Dependabot's pull requests are skipped: run the workflow by hand on that branch, after reading the change. A
fork's pull request would run its own copy of the workflow, so "Run workflows from fork pull requests" stays off
(Settings, Actions, General). The check is not required.

## Support

| ATAK        | minSdk | Active Key models                                                       | PTT                                                                                                                                                                                                            | Codec                                       | Swept SDK release     |
| ----------- | ------ | ----------------------------------------------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------- | ------------------------------------------- | --------------------- |
| 5.6.0 (CIV) | 31     | Samsung XCover6 Pro, XCover7, Tab Active3, Tab Active4 Pro, Tab Active5 | on-screen; Samsung Active Key; opt-in volume up and headset talk key (in ATAK, other apps or locked); Pryme PTT-Z mini, Aina Smart Button; headset talk key tested with FalconClaw FC-PTT, Killets B01 and IOS | Opus 48 kHz mono, the platform's MediaCodec | 5.6.0.26 (`main.jar`) |
| 5.7.0 (CIV) | 31     | Samsung XCover6 Pro, XCover7, Tab Active3, Tab Active4 Pro, Tab Active5 | on-screen; Samsung Active Key; opt-in volume up and headset talk key (in ATAK, other apps or locked); Pryme PTT-Z mini, Aina Smart Button; headset talk key tested with FalconClaw FC-PTT, Killets B01 and IOS | Opus 48 kHz mono, the platform's MediaCodec | 5.7.0.17 (`main.jar`) |
| 5.8.0 (CIV) | 31     | Samsung XCover6 Pro, XCover7, Tab Active3, Tab Active4 Pro, Tab Active5 | on-screen; Samsung Active Key; opt-in volume up and headset talk key (in ATAK, other apps or locked); Pryme PTT-Z mini, Aina Smart Button; headset talk key tested with FalconClaw FC-PTT, Killets B01 and IOS | Opus 48 kHz mono, the platform's MediaCodec | 5.8.0.10 (`main.jar`) |
| 5.9.0 (CIV) | 31     | Samsung XCover6 Pro, XCover7, Tab Active3, Tab Active4 Pro, Tab Active5 | on-screen; Samsung Active Key; opt-in volume up and headset talk key (in ATAK, other apps or locked); Pryme PTT-Z mini, Aina Smart Button; headset talk key tested with FalconClaw FC-PTT, Killets B01 and IOS | Opus 48 kHz mono, the platform's MediaCodec | 5.9.0.3 (`main.jar`)  |

The last column is the SDK release that local and preflight builds use and that the deny rules are swept against. TPP
builds each line against the newest patch release of it on artifacts.tak.gov.

Origin: template v1.4.0+261118 (37bff02)

## Versioning

`X.Y.Z+YYMMDD` in `.bumpversion.toml`, written into `gradle.properties` by `bump-my-version`. It also moves the
version badge at the top of this README. The Android versionCode puts the ATAK baseline first (ATAK 5.6 with 1.2.3
gives `506010203`, ATAK 5.7 `507010203`, ATAK 5.8 `508010203`, ATAK 5.9 `509010203`), so moving to a newer ATAK always
upgrades. Every line carries the same version.

## Rulesets (set by hand in the repository settings)

- `main`: a PR with one approval and last-push approval, linear history, rebase as the only allowed merge method
  (turn off squash merging in the repo settings), no force-push, deletion or bypass, and these required checks:
  `general-check / Run Pre-Commit Checks using Prek`, `general-check / Validate .bumpversion.toml` and
  `sdk-free`.
- `refs/tags/v*`: block updates and deletions, with no bypass. Creation stays open, so the release job can tag.

## Licence

OpenDefence Voice is licensed under the Mozilla Public License 2.0 ([LICENSE](LICENSE)). The parts that
[NOTICE](NOTICE) lists are open-source software under their own licences, and their texts are the `LICENSE-*.txt`
files. The APK carries LICENSE, NOTICE and those texts under `assets/licenses/`.

<sub>Map in the screenshot © National Land Survey of Finland (MML), [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/).</sub>
