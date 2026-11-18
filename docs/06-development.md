---
title: Development
nav_order: 7
---

# Development

Setup and commands are in README.md and AGENTS.md at the root of the repository. This page is the working knowledge for
building, testing and releasing ODVoice.

## What a build needs

- **A JDK 17 to 24.** Gradle 8.14 does not run on JDK 25. Android Studio's bundled JDK 21 works, and CI uses Temurin 17.
- **The Android SDK** with `platforms;android-36` and `build-tools;35.0.0`. AGP installs a missing one from Google, as
  on TPP's build hosts; only Maven dependencies are hash-verified.
- **The ATAK-CIV SDK** from TAK.gov for each ATAK line you build: 5.6.0.26 for 5.6 and 5.8.0.10 for 5.8. It may
  not be redistributed: never in git, a CI cache, an artifact or a zip.
- **prek and bump-my-version,** one per user: `uv tool install prek` and `uv tool install bump-my-version`. The release
  checks also need the SDK's `cmdline-tools;latest`, for `apkanalyzer`.
- **`local.properties`,** which git ignores, with `sdk.dir`, `sdk.path` and the SDK's own development key for debug
  builds: `takDebugKeyFile`, `takDebugKeyFilePassword`, `takDebugKeyAlias` and `takDebugKeyPassword`. Settings come from
  any Gradle property source or `local.properties`, never from a committed `gradle.properties`. A checkout that
  builds both lines names each SDK as `sdk.path.5.6` and `sdk.path.5.8` instead, with no `sdk.path`: takdev reads a
  plain `sdk.path` first, so the build refuses one that is not the line's SDK.

A build uses one SDK folder for takdev and `main.jar`, and fails unless it holds the line's SDK release, which the line
table in `app/build.gradle.kts` pins. Do not copy the SDK guide's `local.properties`. Its `takrepo.*` settings switch
takdev to devkit mode, which fails dependency verification until its hashes are recorded, and the build refuses its
`takdev.plugin`: takdev comes from the SDK folder.

## What builds without the SDK

`:core` and `:audio` need no ATAK SDK, so `-PsdkFree=true` leaves `:app` out and checks the rest. Public CI runs exactly
that, as the job `sdk-free`. `:app` needs the SDK, so its checks run only in the local full gate.

## Commands

| Goal                                | Command                                                                                                                                                  |
| ----------------------------------- | -------------------------------------------------------------------------------------------------------------------------------------------------------- |
| Test without the SDK                | `./gradlew -PsdkFree=true check`                                                                                                                         |
| The full local gate                 | `./gradlew check :app:assembleCivDebug :app:assembleCivRelease`, then the `INTERNET` check below                                                         |
| The other ATAK line's gate          | The same with `-PatakVersion=5.8.0` (or `5.6.0`); run both lines' gates before a PR                                                                      |
| Lint and format                     | `prek run --all-files`, and `./gradlew ktlintFormat`                                                                                                     |
| Hooks, once per clone               | `prek install --hook-type pre-commit --hook-type commit-msg`                                                                                             |
| Bump the version, once per PR, last | `bump-my-version bump <part>`, where the part is `patch`, `minor` or `major`                                                                             |
| Compile the device tests            | `./gradlew -PsdkFree=true :audio:assembleDebugAndroidTest`, and `./gradlew -PsdkFree=true -PreleaseCandidateTest=true :audio:assembleReleaseAndroidTest` |

- **The `INTERNET` check:** the debug APK must not request the permission:
  `! aapt2 dump permissions app/build/outputs/apk/civ/debug/*.apk | grep -q permission.INTERNET`.
- **A dependency change:** empty `<components>` in `gradle/verification-metadata.xml`, because Gradle never prunes it.
  From an empty `GRADLE_USER_HOME`, run
  `./gradlew --write-verification-metadata sha256 --rerun-tasks -PsdkFree=true check`, then each line's full gate the
  same way with `--write-locks` added: the APK's lock refuses a library it does not list, so the lock is written in
  that run, or the run stops there with the metadata half written (`--write-locks` also writes a root
  `settings-gradle.lockfile`, which git ignores).
  Add the other OS's hash by hand for each OS-specific artifact, after checking its sha1 against the repository's
  published one. Review the diff, and `app/gradle.lockfile`: it is what the APK ships, and the vulnerability scan reads
  it.
- **Coverage floors:** `check` fails below them, and a run with no tests counts as 0 %. `:core` needs 75 % of
  instructions and of branches. `:audio` needs 61 % and 67 %. They hold what the JVM tests reach: the Android shells,
  such as the voice service and the BLE scanner's platform calls, run only on a device and count against them.
- **In an agent's sandbox,** add `--gradle-user-home .gradle-home --no-daemon` to Gradle runs.
- **The code stays small on purpose.** AGENTS.md has the command that counts the code lines, and the budget.
- **Product names stay in `devices/`.** AGENTS.md has the `git grep` that prints nothing when they do.

## The hooks

The hooks run at every commit, and CI runs them again. Besides the family's usual ones (conventional commit type, no
commit to `main`, whitespace, CRLF and tabs, detect-secrets and Prettier for Markdown, YAML and JSON), this repository
adds fences, among them:

- no invisible or bidi characters in any text file;
- no process execution, class loader, reflection, custom trust manager or host name verifier, WebView or HTML rendering in
  Kotlin, and no process start in build scripts;
- Gradle scripts in Kotlin only, with no `mavenLocal`, JitPack, dynamic versions or unverified files;
- no SDK files, keys, APKs or `local.properties` in git;
- only `:audio` touches audio hardware, and playback allows no capture;
- Kotlin sources only, no Java, and the Gradle distribution pinned by sha256;
- workflows keep no artifacts or caches, and hand out no secrets.

A commit subject is 50 characters or fewer. Review checks that, and the commit-message hook checks the type only.

## On a device

- **Developer ATAK** (ATAK-CIV from the SDK) is the target for debug builds, which are signed with the SDK's development
  key. Only developer ATAK accepts that key. Never put a debug build on an operational device. Only SDK-signed debug
  builds go on test handsets, and a change of signer needs an uninstall.
- **Logs:** `adb logcat -s ODVoice` shows the plugin, the core and the service under one tag, AUDIT lines among them.
  `adb shell setprop log.tag.ODVoice DEBUG` before the voice service starts adds VOX's levels once a second, and in a
  debug build the `TIMING` lines, numbers only.
- **Gotchas:** use `object :`, never a SAM lambda, in ATAK callbacks, since release builds break lambdas. Never add
  `proguard-android-optimize.txt`. The plugin description is one line. There are no coroutines: one single-thread
  executor per role.

## Device tests

The owner runs `:audio`'s instrumented tests on a test handset or emulator, and agents only compile them. The test APK
carries the shipped APK's `targetSdk`, so the platform applies the same rules to both. Each run skips the cases that
belong to another run, says which, and still reports success. So a pass takes runs 1 to 4, and run 5 as well before a
release. The capture cases grant `RECORD_AUDIO` themselves.

| Run | Command, in short                                                                                  | What it shows                                                                                                                                                |
| --- | -------------------------------------------------------------------------------------------------- | ------------------------------------------------------------------------------------------------------------------------------------------------------------ |
| 1   | `./gradlew -PsdkFree=true :audio:connectedDebugAndroidTest`, with the four `takDebugKey*` settings | The test APK carries the debug pin, so the service cases attach as developer ATAK                                                                            |
| 2   | The same with `-PforeignTestSigner=true`                                                           | The test APK keeps the platform debug key, and the service must refuse it on every call                                                                      |
| 3   | The cases without `RECORD_AUDIO`, with `noMic=true`, on a fresh install                            | The fault is reported and nothing crashes. A revoke kills the test process, so it cannot share run 1                                                         |
| 4   | N19 on its own, `ForeignForegroundStartTest` with `n19=true`                                       | A foreign foreground start. It is expected to crash the test process: about 10 s after the start on Android 12 and 12L, and about 40 s after on 13 and later |
| 5   | `./gradlew -PsdkFree=true -PreleaseCandidateTest=true :audio:connectedReleaseAndroidTest`          | The release build type refuses the SDK-signed test APK on every call, and `TlsOnDeviceTest` passes                                                           |

Runs 3 and 4 have long commands: the README's Device tests section holds all five exactly.

## Tests in the repository

- JUnit 4, kotlin-test and hand-written fakes. There is no mocking framework and no Robolectric.
- `:core`'s test fixtures are an in-memory certificate authority, loopback servers, a scripted Murmur and a manual
  scheduler. `:audio`'s on-device TLS test drives `VoiceClient` against them.
- `testing/src` is a JVM stand-in for logcat that the unit tests of `:audio` and `:app` share.
- The VOX regression set is twelve phrases of public-domain read speech. Noise is generated from seeds and never
  committed.

## Release

One release is one TPP zip per supported ATAK line, all from one tag on reviewed `main`. [The runbook](RUNBOOK.md) holds
the whole of it: the device tests before the merge, the zip, the release checks, the TPP-signed APKs and the Signed
build workflow, publishing on the update server and support. It is not copied here.

- **CI:** a pull request runs `general-check`, `sdk-free` and the TPP preflight (the README's TPP preflight section),
  and Vulnerabilities when it changes dependencies. Vulnerabilities also runs daily. A push to `main` tags
  `v<version>`, writes the release notes, and attaches the TPP zips and the SBOM. The release stays a pre-release until
  Signed build has checked the TPP-signed APKs. Dependabot proposes GitHub Actions monthly, and only releases a week
  old.
- **Versions:** `X.Y.Z+YYMMDD` in `.bumpversion.toml`, written into `gradle.properties` by `bump-my-version`. A Dependabot
  PR needs a version-bump commit before it can merge. Dispatch the PR workflow from a branch, since on `main` it fails the
  `no-commit-to-branch` hook.
- **The rulesets** are set by hand, and the README requires them. `main` takes a PR with one approval and last-push
  approval, linear history and rebase merging only, with no force-push, deletion or bypass. Its required checks are
  `general-check / Run Pre-Commit Checks using Prek`, `general-check / Validate .bumpversion.toml` and `sdk-free`.
  Tags `v*` cannot be updated or deleted, and creating one stays open so that the release job can tag.
- **Never:** a zip from a working tree, a branch or an unreviewed tag, and an APK from anywhere but TPP on an update
  server.
