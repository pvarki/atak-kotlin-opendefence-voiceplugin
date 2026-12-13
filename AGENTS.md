# OpenDefence Voice (ATAK plugin)

Push-to-talk voice for ATAK on the OpenDefence voice server, one APK per ATAK line, all from `main`.
The design and its slices are VOICE-PLUGIN-PLAN.md in the planning repo; the build conventions come from
OpenDefence's ATAK Kotlin template.

TODO(owner): the pvarki agent standard block arrives with harness 1.0.0 (template plan, D8). Nothing is copied
from the unreleased harness branch.

## Commands

- Setup: a JDK 17 to 24, and `local.properties` with `sdk.dir`, `sdk.path` and the four `takDebugKey*` settings
  (README). Settings come from any Gradle property source or `local.properties`, never a committed
  `gradle.properties` (the commit hook refuses one; TPP's build host writes its own there). A checkout that builds
  every ATAK line names each SDK as `sdk.path.<major.minor>`, and sets no `sdk.path`.
- ATAK lines: `gradle/atak-lines.txt` lists them; `./gradlew -PsdkFree=true checkAtakLines`, also part of `check`,
  checks their trust lines and sweep records. Adding or retiring a line: MAINTAINING.md, ATAK lines.
- Test without the SDK: `./gradlew -PsdkFree=true check` (coverage floors, fail-closed, instructions and branches:
  `core/build.gradle.kts` and `audio/build.gradle.kts` hold the numbers).
- Full local gate: `./gradlew check :app:assembleCivDebug :app:assembleCivRelease`, then
  `! aapt2 dump permissions app/build/outputs/apk/civ/debug/*.apk | grep -q permission.INTERNET`. It builds the line
  `atakVersion` in `gradle.properties` names. Another line from the same checkout: add
  `-PatakVersion=<major.minor>.0`, and `-Psdk.path=<that SDK>` unless `local.properties` names it as
  `sdk.path.<major.minor>`. Run every line's gate before a PR.
- Instrumented tests, run by the owner on a handset or emulator in five runs (README, Device tests): with the
  `takDebugKey*` settings, again with `-PforeignTestSigner=true`, the cases without `RECORD_AUDIO` with `noMic=true`
  on a fresh install, N19 on its own, and before a release once more against the release build type:
  `./gradlew -PsdkFree=true -PreleaseCandidateTest=true :audio:connectedReleaseAndroidTest`. Each run skips the
  other runs' cases and still passes; the capture cases grant `RECORD_AUDIO` themselves. Agents only compile them,
  both test APKs: `./gradlew -PsdkFree=true :audio:assembleDebugAndroidTest` and
  `./gradlew -PsdkFree=true -PreleaseCandidateTest=true :audio:assembleReleaseAndroidTest`.
- Deny scan, also part of `check`: `./gradlew scanClasses` (`:core` and `:audio` alone with `-PsdkFree=true`).
  Rules in `gradle/class-scan-rules.txt`, findings in `<module>/build/reports/class-scan/`. `scanProbes`, also part of
  `check`, guards the scanner itself: scanProbes keeps the probe set refused; scanClasses refuses it anywhere it ships.
- Surface lock, also part of `check`: `./gradlew checkClassSurface`. After a reviewed change,
  `./gradlew writeClassSurface` rewrites `gradle/class-surface-*.txt`; review the diff.
- Lint and format: `prek run --all-files`; `./gradlew ktlintFormat`.
- User manual: `docs/user_manual/usermanual.typ` and its `images/`, content only (`docs/user_manual/README.md`); update
  it in the same PR as any change a user sees. CI's `manual-preview` job builds the PDF as the release does, with
  python-atak-tpp-preflight's `tpp-manual` action and OpenDefence's template; the release adds it to the TPP zips
  (MAINTAINING.md, User manual).
- Version bump, once per PR, last: `bump-my-version bump patch|minor|major`.
- Hooks, once per clone, with prek installed per user (`uv tool install prek`):
  `prek install --hook-type pre-commit --hook-type commit-msg`.
- Dependency change: empty `<components>` in `gradle/verification-metadata.xml` (Gradle never prunes, and the
  build refuses a missing file). From an empty `GRADLE_USER_HOME`, run
  `./gradlew --write-verification-metadata sha256 --rerun-tasks -PsdkFree=true check`, then each line's full gate
  the same way with `--write-locks` added: the APK's lock refuses a library it does not list, so the lock is written
  in that run, or the run stops there with the metadata half written (`--write-locks` also writes a root
  `settings-gradle.lockfile`, which git ignores). Add the other OS's hash by hand for each OS-specific artifact
  (aapt2, protoc), after checking its sha1 against the repository's published one. Review the diff, and
  `app/gradle.lockfile`: it is what the APK ships, and the vulnerability scan reads it.
- TPP zip: CI attaches one per line in the tag's `gradle/atak-lines.txt` to the `v<version>` release, `OpenDefenceVoice-<version>-atak<line>.zip`,
  each with the user manual, the newest line's manual as `OpenDefenceVoice-<version>-usermanual.pdf`, and an SBOM, from the tag it makes on `main` (`push_to_main.yml`): `git archive` of the tag with only `atakVersion`
  set to the line, which TPP builds. The release stays a pre-release until `signed_build.yml` has checked each line's
  TPP-signed APK. Take the zips only from a tag on reviewed `main` (the whole release: `docs/RUNBOOK.md` and
  MAINTAINING.md):

  ```sh
  git fetch origin main --tags && git merge-base --is-ancestor v<version> origin/main && gh release download v<version> -p 'OpenDefenceVoice-<version>-atak*.zip' -D <scratch>
  ```

- Vulnerabilities: `vulnerabilities.yml`, daily. A finding in `app/gradle.lockfile` fails it; accept one only in
  `osv-scanner.toml`, with `ignoreUntil` and a reason (README, Vulnerabilities).
- TPP preflight: pull requests from this repository's own branches (not forks, not Dependabot) replay TPP's build
  (`tpp_preflight.yml`; README, TPP preflight). Anyone who can push a branch here can read the ATAK SDK through
  it: write access is only for people who may hold it.
- Shared CI: `signed_build.yml` and `vulnerabilities.yml` only call python-atak-tpp-preflight's reusable workflows,
  pinned by full sha. Change what they do there (that repository's `docs/ci.md`).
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
- J5, the release path: the TPP zips from `git archive` of a tag on reviewed `main`, one per ATAK line; `v*` tags
  cannot move; a release stays a pre-release until `signed_build.yml` has checked every line's APK against TPP's
  pinned certificate, the package, the version and the line.
- J6, the build supply chain: wrapper sha256, strict dependency verification, the sha256 pins of each ATAK line's
  takdev and main.jar (another patch release of the line builds locally with a warning), osv-scanner by sha256, the
  APK's dependency lock, exact versions, the fences, actions pinned by SHA.

## Gotchas

- The ATAK SDK may not be redistributed: never in git, CI caches, artifacts or zips.
- One build per ATAK line (major.minor), from one source tree. `main` names 5.8, the default for a checkout, and CI
  bakes each line's TPP zip from the same tag (MAINTAINING.md). Code compiles and behaves on every line through the
  API their main.jars share: no reflection, no version checks. Code that only one line needs goes in
  `app/src/atak<major.minor>/kotlin`, which only that line compiles; the deny scan reads it, and the full gate runs
  on every line.
- A new line follows the checklist in MAINTAINING.md, ATAK lines: its row in `gradle/atak-lines.txt` (its SDK
  release, the sha256 of that SDK's `main.jar` and `atak-gradle-takdev.jar`, and takdev's version), its `com.atakmap`
  trust lines and its main.jar's sweep record, which `checkAtakLines` checks. The lines share the catalog's `kotlinStdlib`, the
  ATAK-ships list and the SDK development key's digest (`sdkKeySha256`) in the root `build.gradle.kts`, the first part
  of `proguard-rules.pro`, `minSdk` and the release builds' ATAK signer pins: check each against the new SDK's
  `docs/dependencies.txt`, `proguard-release-keep.txt` and debug key, and the new line's released ATAK. Shared
  library versions follow the oldest line: `kotlinStdlib` and every compileOnly version are no newer than any line
  ships (5.6 ships kotlin-stdlib 2.2.0, 5.8 2.2.21 and 5.9 2.3.20). A line that needs other values cannot share `main`.
- takdev reads `sdk.path` from `local.properties` before `-P` or anything the build sets, and takes `main.jar` from an
  ATAK source tree or the SDK two folders up before any `sdk.path`. So the build resolves one SDK folder and takes
  takdev from it. It refuses `takdev.plugin`, and a `local.properties` `sdk.path` or a checkout layout that would give
  takdev another SDK. Every line's SDK ships the same development key.
- Code in ATAK's process never bundles a library ATAK ships. `:audio` runs in the plugin's own process: its
  bundled stdlib is the one owner-approved exception (plan N13). It reaches `:app`'s runtime classpaths through
  the dependency on `:audio`, by exact coordinates only; `:app` excludes the JetBrains annotations it pulls in.
  `-keep class kotlin.**` keeps the stdlib at `kotlin`; only R8's own `$$ExternalSynthetic*` helpers land in
  `atakplugin`.
- takdev blocks Gradle 9 and AGP 9, and the configuration cache. Gradle stays on 8.14.x
  patches, which run on JDK 17 to 24 only.
- takdev 3.6.0, which every line's SDK ships, adds `installRequiredNdk`, which starts the Android SDK's sdkmanager on CI; the build
  turns it off. Voice has no native code.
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
- Release builds move every class but the stdlib into `atakplugin.OdVoice` (`-repackageclasses`), so a relative
  `getResourceAsStream` misses bundled files: use absolute paths (`/…`). Debug builds do not shrink, so a release
  build is the only test of this.
- The plugin description is one line. Versions come from `gradle.properties`, never takdev's git-based ones.
- takdev's lint runs in release builds only, and its repackage check never fires for this layout.
- `:core` is bounded to the JDK 17 API, but no lint checks Android's API level there: review `:core` changes
  against minSdk.
- Never set `takrepo.requireMavenLocal` or `requireMavenLocal`; the build refuses both.
- TPP runs Fortify over the zip's sources. The deny scanner's probes, deliberately unsafe code that never ships,
  stay out of the zip through `.gitattributes`. Fortify reports a string constant whose name says password (a
  preference key's name too) as a hard-coded password, and a `//` comment in Kotlin that says secret
  (`pragma: allowlist secret` included) as a password in a comment: name such constants for what they hold
  (`CREDENTIAL`), and keep detect-secrets' exceptions for Kotlin sources in `.secrets.baseline`. `tpp-check` points
  at both, and finds missing POM trust lines, without a build.
- The SDK's manual template (`formatting.typ`, `titlepage.svg`, its fonts) may not be redistributed either:
  `no-binaries` refuses it. The manual uses OpenDefence's template, which python-atak-tpp-preflight ships.
- TPP builds in devkit mode (`takrepo.force`, `.url`, `.user`, `.password` and `.snapshot`, written into
  gradle.properties): takdev and the SDK (`com.atakmap.app.civ.common:api` and `:javadoc`, and `:coreRules`, `:mapping`
  and `:apk` from `com.atakmap.app.civ.release` in TPP's production builds, `.sdk` for debug, `.odk` otherwise, and
  `com.atakmap.app.civ.release:keystore`, which takdev's `civReleaseKeystore` configuration names and only TPP's SBOM
  step resolves) come from artifacts.tak.gov, and from that repo only: takdev at the version `gradle/atak-lines.txt`
  names, the SDK at the newest patch release of `atakVersion` there, as in the SDK's samples (that repo has not had the
  local SDK's exact release). Nobody here can hash them, so `verification-metadata.xml` trusts takdev's version and the
  line's SDK patch releases (owner decisions 2026-10-26); the fence accepts no other trust. A new line adds its own
  trust lines. The build in RUNBOOK step 3 runs in local mode.
- TPP's init script routes every repository through TAK's mirror first, which serves the Gradle Plugin Portal's
  copies: `also-trust` holds their exact sha256 where the bytes differ from Central's or Google's. After a Kotlin or
  AGP bump, build `:app:assembleCivRelease` from an empty Gradle home with an init script that puts
  `gradlePluginPortal()` first in `pluginManagement` and `dependencyResolutionManagement`, compare each failing
  artifact with its Central or Google copy, and add an exact `also-trust` for it.
  It also strips `<repositories>` and `<pluginRepositories>` from the POMs it serves (Artifactory's "discard active
  references"), so each POM that declares them, at the top or in an `activeByDefault` profile, gets one exact
  `<trust group name version file="<name>-<version>.pom" reason="TPP mirror strips its repositories"/>`; jars stay
  hash-pinned, and the fence accepts only that shape. Recheck the list after any dependency change.
- The server contract (usernames, slots, the channel tree, Guard, listeners) lives on the platform's
  `feat/voice-murmur` at 841f2da (`identity.py`, `tickets.py`, `channels.py`). Re-check it when that reaches main.
- ODMain's in-ATAK contract (`contract/IN-ATAK.md`, version 1, unreleased) and its bar fixtures (`BarApiTest.kt`,
  `BarRegistryTest.kt`) live on ODMain's main at 49b67ce5. Re-check them when ODMain releases version 1.
- Device steps are proposed, never run unasked. Only SDK-signed debug builds go on test handsets; a signer change
  needs an uninstall.
- Logging is settled: logcat through JUL (logger `ODVoice` in `:core`), with the AUDIT level for security events;
  `Log.e("ODVoice", "AUDIT …")` in the edges. Never log keys, passwords, audio, positions, full MAC addresses, or
  callsigns in AUDIT lines.
- What ATAK and TPP do unexpectedly at run time (preference dialogs, Clear Content, signers, class loading) is in
  [ATAK-NOTES.md](ATAK-NOTES.md); add to it what a plugin learns.
- The UI follows the phone's language: English in `values/`, Finnish in `values-fi/`, and no language setting in
  the plugin. ATAK keeps its own language at en-US, so every plugin string goes through the context `PhoneLanguage`
  wraps; never take strings, layouts or pages from ATAK's plugin context or the map's. Format dates, units and
  numbers with that context's locale (`resources.configuration.locales[0]`), not `Locale.getDefault()`, which is
  ATAK's en-US. Every text a user sees comes from a resource, including those built in code: spoken or written cues,
  names of modes and kinds, and text a server sends in a fixed language. A string missing from `values-fi/` shows
  in English, so add both in the same change, and check that the longer Finnish text still fits.
- Prettier formats Markdown tables to their widest cell, so one long row re-pads the whole table and prek fails on
  the reformat. Keep table cells short, or run `prek run --all-files` and commit what it writes.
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
- Sources are Kotlin and build scripts `.kts` only. TLS uses the platform's PKIX with explicit anchors (plan §4.3),
  so it needs no custom trust; its in-memory key stores are the deny scan's reviewed exceptions in `:core`.
- The deny scan is the hard stop over the entry points `gradle/class-scan-rules.txt` (the template's, shared by
  every OpenDefence plugin) enumerates in the JDK, Android, Kotlin and ATAK: reflection, class loading, process
  execution, custom trust, process-wide JVM hooks, web content and the ATAK credential, certificate, key and token
  stores it names. It reads the compiled classes of `:core` and of every `:audio` and `:app` variant, each module
  its own, and also refuses invokedynamic, which the root compiler flags keep Kotlin from emitting. The libraries the
  APK bundles are not scanned: protobuf-javalite (B5), which reads its messages through reflection, and `:audio`'s
  kotlin-stdlib (N13), both owner-approved and locked in `app/gradle.lockfile`. A class rule also matches subtypes,
  and a method or field rule also matches a reference through a subtype, resolved from the scanned classes, the
  compile classpath and the build's JDK (the SDK-free `:core` scan has no android.jar). ATAK's `main.jar` itself is
  not scanned, so an ATAK API the rules do not name passes: review covers the rest. A rule change needs security
  review. A class that needs one rule lifted is listed in `gradle/class-scan-exceptions-<module>.txt` with its
  reason: a security relaxation, reviewed like a rule change. Pinned rules cannot be lifted, and an unused exception
  fails. `kotlin-forbidden-apis` is advisory early feedback on the usual spellings in source.
- The surface lock is the deny scan's reviewed guard: `gradle/class-surface-core.txt` (`:core`) and
  `gradle/class-surface-audio.txt` (`:audio` release), both checked by the SDK-free job, and
  `gradle/class-surface-app.txt` (`:app` civRelease) list every external class, field and method the module's classes
  reference, without descriptors. `check` fails on an added or a stale line and prints both. Known ceiling: a field
  or method a plugin class inherits, used through a plugin-typed receiver (`this` included), has the plugin class as
  its owner and is left out of the lock; review sees only the supertype's class line.
- Every ATAK line checks against one rules file, and a line needs a reviewed sweep of its main.jar into the rules
  before its first tag: 5.8 adds key-carrying equivalents of 5.6 APIs, such as `TakHttpClient2`,
  `CertificateManager.getSockFactory2`, `TLSUtils.createSSLSocketFactory2` and `com/atakmap/comms/authflow/`, and
  code that compiles on 5.6 reaches some 5.8 stores through APIs every line shares. A name that only 5.8 has fails the
  5.6 local gate and the 5.6 release build.

## Related repos

- pvarki/markdown-opendefence-pm: VOICE-PLUGIN-PLAN.md, the design and slices.
- pvarki/opendefence-platform: the voice server (Murmur, murmur-agent, mumblermapi).
- pvarki/config-ci-library and pvarki/markdown-pvarki-best_practises: CI and the standards.
