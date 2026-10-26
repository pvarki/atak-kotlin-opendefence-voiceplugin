# OpenDefence Voice (ATAK plugin)

Push-to-talk voice for ATAK on the OpenDefence voice server. The design and its slices are VOICE-PLUGIN-PLAN.md
in the planning repo; the build conventions come from OpenDefence's ATAK Kotlin template.

TODO(owner): the pvarki agent standard block arrives with harness 1.0.0 (template plan, D8). Nothing is copied
from the unreleased harness branch.

## Commands

- Setup: a JDK 17 to 24, and `local.properties` with `sdk.dir`, `sdk.path` and the four `takDebugKey*` settings
  (README). Settings come from `-P` or `local.properties` only, never the committed `gradle.properties`.
- Test without the SDK: `./gradlew -PsdkFree=true check` (coverage floors, fail-closed, instructions and branches:
  `core/build.gradle.kts` and `audio/build.gradle.kts` hold the numbers).
- Full local gate: `./gradlew check :app:assembleCivDebug :app:assembleCivRelease`, then
  `! aapt2 dump permissions app/build/outputs/apk/civ/debug/*.apk | grep -q permission.INTERNET`.
- Instrumented tests, run by the owner on a handset or emulator in five runs (README, Device tests): with the
  `takDebugKey*` settings, again with `-PforeignTestSigner=true`, the cases without `RECORD_AUDIO` with `noMic=true`
  on a fresh install, N19 on its own, and before a release once more against the release build type:
  `./gradlew -PsdkFree=true -PreleaseCandidateTest=true :audio:connectedReleaseAndroidTest`. Each run skips the
  other runs' cases and still passes; the capture cases grant `RECORD_AUDIO` themselves. Agents only compile them,
  both test APKs: `./gradlew -PsdkFree=true :audio:assembleDebugAndroidTest` and
  `./gradlew -PsdkFree=true -PreleaseCandidateTest=true :audio:assembleReleaseAndroidTest`.
- Lint and format: `prek run --all-files`; `./gradlew ktlintFormat`.
- Version bump, once per PR, last: `bump-my-version bump patch|minor|major`.
- Hooks, once per clone, with prek installed per user (`uv tool install prek`):
  `prek install --hook-type pre-commit --hook-type commit-msg`.
- Dependency change: empty `<components>` in `gradle/verification-metadata.xml` (Gradle never prunes, and the
  build refuses a missing file). From an empty `GRADLE_USER_HOME`, run
  `./gradlew --write-verification-metadata sha256 --rerun-tasks -PsdkFree=true check`, then the full gate the
  same way. Add the other OS's hash by hand for each OS-specific artifact (aapt2, protoc), after checking its sha1
  against the repository's published one. Review the diff.
- TPP zip: CI attaches it to each release, from the tag it made; take it only from a tag on reviewed `main` (the
  whole release: `docs/RUNBOOK.md`):

  ```sh
  git fetch origin main --tags && git merge-base --is-ancestor v<version> origin/main && gh release download v<version> -p 'OpenDefenceVoice-*.zip' -D <scratch>
  ```

- Product names stay in `devices/`: `git grep -n -i -E -e 'aina|pryme|samsung' --and --not -e '^// Derived from TAK-XVoice ' -- audio/src/main ':(exclude)audio/src/main/**/devices/**'`
  prints nothing. The provenance headers keep XVoice's paths, its `aina` package among them.
- Code lines (budget about 9,500, raised by the owner on 2026-10-14): `git ls-files -z -- ':(glob)**/src/main/**/*.kt' | xargs -0 cat | grep -c -v -E '^[[:space:]]*($|//|/?\*)'`.
- Agent sandbox: add `--gradle-user-home .gradle-home --no-daemon` to Gradle runs.

## Architecture & boundaries

- Layers:
  - core `core/`: plain Kotlin with no Android or ATAK types. The Mumble protocol, TLS, identity, nets and
    `VoiceClient`, the single API to the voice link.
  - edge `audio/`: Android audio, Bluetooth, PTT and the voice service, in the plugin APK's own process. No
    `INTERNET`. It never depends on `:core`; the on-device TLS test alone uses `:core`'s test fixtures.
  - edge `app/`: ATAK. The identity, the pane, and the binder client in ATAK's process.
  - adapters `audio/.../devices/` and `app/.../devices/`: one file per PTT device family; `Devices.kt` is the only
    list.
  - composition: `VoicePlugin` (root A, ATAK's process) and `VoiceService` (root B, the APK process).
- Allowed directions: `:app` → `:core`, and `:audio` only through `<pkg>.audio.ipc`; `:audio` → nothing of ours.
- Contracts: the binder `IVoicePlant`/`IVoiceListener` (plan §2.4; one APK, so no AIDL versioning);
  `VoiceClient` (plan §2.5); the plugin entry `IPlugin` with a pane and a toolbar item; ODMain's in-ATAK API
  version 1, the thumb bar only (ODMain's `contract/IN-ATAK.md`; `OdMainBar`, carried by `OdMainLink`). Never
  `AbstractPlugin`, `DropDownMapComponent` or `DropDownReceiver`.
- Seam rules (plan §2.6): only `:audio` touches the microphone, speaker, SCO, audio focus or Bluetooth; exactly
  one routing decision, `TxController.deliver()`; the binder is signer-pinned both ways; the APK UID has no
  `INTERNET`.
- ATAK's bus (AtakBroadcast) is untrusted input: any app can put a message on it through `ATAKActivity`'s
  `internalIntent`. Voice's one receiver there is `OdMainLink`'s, and its messages reach only `OdMainBar`, whose
  only effects are its own bus messages and the pane (`::showPane`): never the binder (so no press or capture),
  the voice client, settings or map data. Widening that is a crown-jewel change (J2, J4).
- Voice-command guard-rails (Phase 3, not v1): an action needs the assistant on, local microphone audio while
  nothing plays, the `<wake word>` first, a closed grammar with every value checked, a read-back confirmed within
  10 s, and dispatch as the user through ATAK. Nothing that wipes, changes settings, imports or deletes is
  reachable by voice.
- Do not copy: the ATAK SDK samples (SDK licence section 6), the GPL-3.0 atak-civ examples, or XVoice code other
  than the files plan §3.1 ports, each with its `Derived from` header and the NOTICE entry.
- Tripwire: `git grep -nE '^import (androidx?|dalvik|com\.atak|com\.atakmap|gov\.tak)\.' -- core/` prints nothing.

## Crown jewels

TODO(owner): confirm with `pvarki-crown-jewels`.

- J1, the TAK client key and p12 password, in ATAK's store: read inside the `dial` supplier before every dial into
  an in-memory KeyStore, zeroed after loading, never held in an `:app` field, logged or sent over the binder. Any
  new runtime dependency in `:core` or `:app` is a crown-jewel change.
- J2, the microphone and every frame: `CallerGate` in `onTransact` (signer and package pins at `attach`, UID on every call),
  input ids `INPUT_SCREEN`/`INPUT_KEY` only, size- and queue-checked `play`; capture only with can-talk and in the
  foreground, during a burst or while VOX is armed; frames outside a burst reach the VOX detector and nothing else,
  except VOX's 40 ms onset ring (the two frames that open its gate), which only the burst they open may send.
- J3, voice confidentiality and attribution: PKIX over the explicit anchor set (never the system anchors), the
  hostname before any Mumble message, TLS 1.3 only. Speaker names come only from Murmur. Talk goes only into the net
  the user joined: can-talk needs the session there, and a move not ours out of it, or the loss of its channel, ends
  the standing join until the user joins again (P26).
- J4, data others act on: v1 sends no CoT, chat or channel changes.
- J5, the release path: the TPP zip from `git archive` of a tag on reviewed `main`; `v*` tags cannot move.
- J6, the build supply chain: wrapper sha256, strict dependency verification, the takdev pin, exact versions, the
  fences, actions pinned by SHA.

## Gotchas

- The ATAK SDK may not be redistributed: never in git, CI caches, artifacts or zips.
- One build per ATAK major.minor. `atakVersion`, `atakSdkVersion`, the catalog's `kotlinStdlib`, the ATAK-ships list
  and the SDK development key's digest (`sdkKeySha256`) in the root `build.gradle.kts`, and takdev's version and sha256
  pin in `app/build.gradle.kts` move together, from the new SDK's `docs/dependencies.txt`, its debug key and its
  `atak-gradle-takdev.jar`. Re-check the first part of `proguard-rules.pro`, `minSdk` and the README support
  table against the new SDK.
- Code in ATAK's process never bundles a library ATAK ships. `:audio` runs in the plugin's own process: its
  bundled stdlib is the one owner-approved exception (plan N13). It reaches `:app`'s runtime classpaths through
  the dependency on `:audio`, by exact coordinates only; `:app` excludes the JetBrains annotations it pulls in.
  `-keep class kotlin.**` keeps the stdlib at `kotlin`; only R8's own `$$ExternalSynthetic*` helpers land in
  `atakplugin`.
- takdev 3.5.3 blocks Gradle 9 and AGP 9, and the configuration cache. Gradle stays on 8.14.x patches, which run
  on JDK 17 to 24 only.
- No coroutines: one single-thread executor per role (`odvoice-core`, `odvoice-audio`), plus the session,
  capture, playback and output threads (plan §11.3). `odvoice-audio`, `odvoice-capture`, `odvoice-play` and
  `odvoice-out` run at `THREAD_PRIORITY_URGENT_AUDIO`: each blocks between turns, a turn waits only with a bound, and
  nothing re-posts itself without a delay. `odvoice-out` lives from the first track open to the attach's teardown;
  it writes 10 ms at a time with a blocking write, so the device paces it, and parks while no track plays and after
  a write that did not block. One exception to §11.3's one owner per state: the speakers' queues, the tone and the
  link's jitter cushion, which `odvoice-play` and `odvoice-out` both write under one short lock (no allocation,
  logging, IPC or blocking inside).
- Gradle never verifies `files()`, `fileTree()` or `apply(from)`; the fences refuse them, apart from takdev's
  hash-checked jar.
- Use `object :`, never SAM lambdas, in ATAK callbacks. Never add `proguard-android-optimize.txt`.
- The plugin description is one line. Versions come from `gradle.properties`, never takdev's git-based ones.
- takdev's lint runs in release builds only, and its repackage check never fires for this layout.
- `:core` is bounded to the JDK 17 API, but no lint checks Android's API level there: review `:core` changes
  against minSdk.
- Never set `takrepo.requireMavenLocal` or `requireMavenLocal`; the build refuses both.
- TPP builds in devkit mode (`-Ptakrepo.force`, `.url`, `.user`, `.password`): takdev and the SDK
  (`com.atakmap.app.civ.common:api` and `:javadoc`, `com.atakmap.app.civ.odk:coreRules`) come from
  artifacts.tak.gov, pinned to `atakSdkVersion` and from that repo only. Dependency verification has no hashes for
  them yet, so a TPP build fails until they are recorded (owner decision). The build in RUNBOOK step 3 runs in local
  mode, so it does not show this failure.
- The server contract (usernames, slots, the channel tree, Guard, listeners) lives on the platform's
  `feat/voice-murmur` at 841f2da (`identity.py`, `tickets.py`, `channels.py`). Re-check it when that reaches main.
- ODMain's in-ATAK contract (`contract/IN-ATAK.md`, version 1, unreleased) and its bar fixtures (`BarApiTest.kt`,
  `BarRegistryTest.kt`) live on ODMain's main at 49b67ce5. Re-check them when ODMain releases version 1.
- Device steps are proposed, never run unasked. Only SDK-signed debug builds go on test handsets; a signer change
  needs an uninstall.
- Logging is settled: logcat through JUL (logger `ODVoice` in `:core`), with the AUDIT level for security events;
  `Log.e("ODVoice", "AUDIT …")` in the edges. Never log keys, passwords, audio, positions, full MAC addresses, or
  callsigns in AUDIT lines.
- Dispatch the PR workflow from a branch: on `main` it fails `no-commit-to-branch`.
- A Dependabot PR needs a version-bump commit before it can merge.
- Deliberate deviations from the pvarki standards: no Dockerfile (the ATAK SDK cannot go in an image; the
  SDK-free build is pinned by the wrapper and dependency verification); and config-ci-library's `general-check`
  still runs its own actions by tag and `validate-bumpversion@main`, and its `release-notes` runs
  `docker/login-action` by tag. Those two are fixed upstream, not here.
- Commit subjects of 50 characters or fewer are checked in review; the commit-msg hook checks the type only.

## Interim Kotlin rules (until the best-practices Kotlin guide lands)

- ktlint's official style through `.editorconfig`. Android Lint and `allWarningsAsErrors` are gates, with no
  baselines.
- JUnit 4, kotlin-test and hand-written fakes; no mocking framework or Robolectric.
- The owner approves every dependency.
- Our own files carry no licence header. A file derived from an open-source project keeps that project's SPDX
  identifier and a `Derived from <project> <path> at <commit>` header with the copyright and "modified by
  OpenDefence", and NOTICE lists the project. A third-party file taken unchanged keeps its own header.
- Sources are Kotlin and build scripts `.kts` only. `kotlin-forbidden-apis` catches the usual spellings of process
  execution, class loaders, reflection, custom trust managers or hostname verifiers, WebViews and HTML rendering.
  A source pattern cannot close reflection, so review covers the rest. TLS uses the platform's PKIX with explicit
  anchors (plan §4.3), so it needs no exception.

## Related repos

- pvarki/markdown-opendefence-pm: VOICE-PLUGIN-PLAN.md, the design and slices.
- pvarki/opendefence-platform: the voice server (Murmur, murmur-agent, mumblermapi).
- pvarki/config-ci-library and pvarki/markdown-pvarki-best_practises: CI and the standards.
