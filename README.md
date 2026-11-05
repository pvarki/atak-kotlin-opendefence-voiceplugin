# OpenDefence Voice (ATAK plugin)

Push-to-talk voice for ATAK on the OpenDefence voice server (Murmur with the Deploy App integration). The design
is `VOICE-PLUGIN-PLAN.md` in the planning repo. The developer docs are the site in [docs/](docs/00-overview.md),
published with GitHub Pages from that folder as in the other OpenDefence plugins.

- `:core` is plain Kotlin with no SDK: the Mumble protocol, TLS, identity and nets. Public CI builds and tests it.
- `:audio` is the Android edge: audio, Bluetooth and PTT in the plugin APK's own process. It needs the Android SDK
  but not the ATAK SDK, so public CI builds and tests it too.
- `:app` is the ATAK edge. It needs the ATAK SDK, which may not be redistributed.
- Every module compiles at ATAK's Kotlin level (2.2) and bundles nothing ATAK ships. The one exception is
  `:audio`'s kotlin-stdlib 2.2.0, for the APK's own process, where ATAK's copy does not exist. It ships in the
  APK at its own package, `kotlin`, where ATAK's copy wins inside ATAK's process.

With ODMain in the same ATAK, Voice also has a button on ODMain's thumb bar that opens its pane; without ODMain
nothing visible changes.

## Prerequisites

- A JDK 17 to 24: Gradle 8.14 does not run on JDK 25. Android Studio's bundled JDK 21 works; CI uses Temurin 17.
- The Android SDK with `platforms;android-36` and `build-tools;35.0.0` (AGP 8.13's default). AGP installs a missing
  one from Google, as on TPP's build hosts; only Maven dependencies are hash-verified.
- The ATAK CIV (civilian) SDK from TAK.gov for each ATAK line you build: 5.6.0.18 for 5.6 and 5.8.0.7 for 5.8
  ([MAINTAINING.md](MAINTAINING.md#atak-lines)). It may not be redistributed, so it is never in this repo.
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

  To build both lines from one checkout, replace `sdk.path` with `sdk.path.5.6=<5.6 SDK folder>` and
  `sdk.path.5.8=<5.8 SDK folder>`: takdev reads a plain `sdk.path` before anything else, so it would build every line
  against that SDK, and the build refuses that. Both SDKs ship the same development key.

  A build uses one SDK folder for takdev and `main.jar`, and fails unless that folder holds the line's SDK release
  (the line table in `app/build.gradle.kts`). With no `sdk.path` set, a checkout in an SDK's `samples/` folder uses
  that SDK. A checkout inside another SDK or an ATAK source tree fails, because takdev would take that `main.jar`.

  Do not copy the SDK guide's `local.properties`. Its `takrepo.*` settings switch takdev to devkit mode, which
  fails dependency verification until its hashes are recorded (template plan, D7), and the build refuses its
  `takdev.plugin`: takdev comes from the SDK folder.

## Commands

See [AGENTS.md](AGENTS.md#commands). The full gate builds the line that `atakVersion` in `gradle.properties` names,
5.6 on `main`. The 5.8 line from the same checkout, with `sdk.path.5.8` in `local.properties` or
`-Psdk.path=<5.8 SDK folder>`: `./gradlew -PatakVersion=5.8.0 check :app:assembleCivDebug :app:assembleCivRelease`.
A plugin loads only in the ATAK line it was built for: install the developer ATAK of that line (`atak.apk` in its
SDK folder).

## Device tests

The owner runs `:audio`'s instrumented tests on a test handset or emulator, at S9, at S11 and before every release.
Agents only compile them. The test APK carries the shipped APK's targetSdk (the catalog's `targetSdk`), so the platform
applies the same rules to both. Each run skips the cases that belong to another run, with a message that says which,
and still reports success, so it takes runs 1 to 4, and before every release run 5 as well:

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
5. Before every release, against the release build type, whose `ATAK_SIGNERS` and `ATAK_PACKAGES` admit only Play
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
device.

## Vulnerabilities

`.github/workflows/vulnerabilities.yml` runs daily, on pull requests that change dependencies, and by hand. It checks
two lists against OSV's database, which it downloads whole, so no package name leaves the run:

- What the APK ships, `app/gradle.lockfile`. A known vulnerability fails the run, and GitHub mails whoever last
  changed the workflow's schedule. Update the library, or accept the advisory in `osv-scanner.toml` with an end date
  and a reason; either way it is a pull request, so a release.
- What the build runs, `gradle/verification-metadata.xml`. AGP, lint and the compilers bring their own libraries, none
  of them in the APK. Their findings are listed in the run's summary and never fail it.

## TPP preflight

Each pull request from a branch of this repository replays TPP's build of every ATAK line (`tpp_preflight.yml`) on a
GitHub-hosted runner (`ubuntu-24.04`), with the python-atak-tpp-preflight action. The job reads each line's ATAK SDK
from the private package `ghcr.io/pvarki/atak-civ-sdk` with its own `GITHUB_TOKEN` (`packages: read`), and the action
checks every file against the hashes it keeps. The SDK is in that package only, never in git, caches, artifacts or zips.

So everyone who can push a branch here can read the SDK through this job, and the pull request's build code runs
beside it: write access is only for people who may hold the ATAK SDK. Dependabot's pull requests are skipped, whoever
pushes to them: run the workflow by hand on that branch, after reading the change. A fork's pull request would run its
own copy of the workflow, so "Run workflows from fork pull requests" stays off (Settings, Actions, General); to replay
one, push its head to a branch here after reading it. The check is not required.

The repository needs read access to the package (the package's Manage Actions access), and the action's repository must
be accessible from here. The package, the hashes and a new SDK release are in python-atak-tpp-preflight's `docs/ci.md`.
If a build runs out of memory on the standard runner (2 vCPU, 8 GB), `runs-on` moves to a 4-core larger runner.

## Support

| ATAK        | minSdk | Handsets                    | PTT                                                                                                | Codec                                       | Verified | By         |
| ----------- | ------ | --------------------------- | -------------------------------------------------------------------------------------------------- | ------------------------------------------- | -------- | ---------- |
| 5.6.0 (CIV) | 31     | Samsung XCover, Tab Active5 | on-screen; Samsung Active Key and opt-in volume up (in ATAK, other apps or locked); Pryme BT-PTT-Z | Opus 48 kHz mono, the platform's MediaCodec | not yet  | maintainer |
| 5.8.0 (CIV) | 31     | Samsung XCover, Tab Active5 | on-screen; Samsung Active Key and opt-in volume up (in ATAK, other apps or locked); Pryme BT-PTT-Z | Opus 48 kHz mono, the platform's MediaCodec | not yet  | maintainer |

Origin: template v1.0.0+261011 (25b9598).

## Versioning

`X.Y.Z+YYMMDD` in `.bumpversion.toml`, written into `gradle.properties` by `bump-my-version`. The Android
versionCode puts the ATAK baseline first (ATAK 5.6 with 1.2.3 gives `506010203`, ATAK 5.8 `508010203`), so moving
to a newer ATAK always upgrades. Both lines carry the same version.

## Rulesets (set by hand; templates do not copy them)

- `main`: a PR with one approval and last-push approval, linear history, rebase as the only allowed merge method
  (turn off squash merging in the repo settings), no force-push, deletion or bypass, and these required checks:
  `general-check / Run Pre-Commit Checks using Prek`, `general-check / Validate .bumpversion.toml` and
  `sdk-free`. Require code-owner review once CODEOWNERS exists.
- `refs/tags/v*`: block updates and deletions, with no bypass. Creation stays open, so the release job can tag.

## Cut on purpose, and when to add it

| Cut                                                  | Add when                                                             |
| ---------------------------------------------------- | -------------------------------------------------------------------- |
| `gradlew.bat`                                        | Never: CRLF conflicts with `forbid-crlf`; Windows works through WSL2 |
| build-logic, convention plugins                      | Four or more modules                                                 |
| detekt, Spotless, Kover, JUnit 5, MockK, Robolectric | Not in the template; a plugin adds one only with a proof it can fail |
| androidx.test, Espresso in ATAK                      | Android logic that unit tests cannot reach                           |
| Compose, more styles or widgets                      | The first custom widget, or an owner decision on Compose             |
| Native code, mil or gov flavors, App Bundle files    | The first native library, a mil or gov order, AAB distribution       |
| CI cache, PGP verification                           | CI time hurts, or TPP or a customer asks                             |
| CODEOWNERS                                           | Harness adoption, with real names; then require code-owner review    |
| A styles repository                                  | Two shipped plugins share real UI code beyond one theme              |

## Licence

OpenDefence Voice is proprietary software. Copyright 2026 OpenDefence. All rights reserved ([LICENSE](LICENSE)). The
parts that [NOTICE](NOTICE) lists are open-source software under their own licences, and their texts are the
`LICENSE-*.txt` files. The APK carries LICENSE, NOTICE and those texts under `assets/licenses/`.
