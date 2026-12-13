---
title: Release runbook
nav_order: 8
---

# Release and support runbook

One release is one TPP zip per supported ATAK line, all from the same tag on `main`: each is `git archive` of the
tag with only `atakVersion` in `gradle.properties` set to its line, and each is a TPP submission of its own
([MAINTAINING.md](../MAINTAINING.md#atak-lines)).

## Before the merge

- The owner runs `:audio`'s instrumented tests on a test handset, runs 1 to 5 in
  [README, Device tests](../README.md#device-tests). Run 2 keeps the platform debug key and must be refused on every
  call. Run 4 (N19) is expected to kill the test process; record its result for the owner's §4.4 row. Run 5 tests
  the release build type: it fails, rather than skips, unless the test APK is SDK-signed and the release pins refuse
  it.
- The owner runs the device steps of the slices that changed (plan §7), and records the result in the support table.
- VOX arms on Bluetooth in every build (D4, 2026-10-23), so no release ships before VOICE-ROADMAP M6a's car-kit and
  speakerphone check has run: each device's logged class (`VOX headset check`) is OTHER, or the allow-list changes first.
- Run `tpp-sbom-trust` and then `tpp-check` (python-atak-tpp-preflight 0.6.0 or later) on the release PR's checkout,
  in the preflight checkout:

  ```sh
  uv run tpp-sbom-trust <this checkout>
  uv run tpp-check <this checkout>
  ```

  After the build, TPP runs a second Gradle build for the SBOM and the dependency-check report, which looks up the
  CycloneDX launcher's classpath and every dependency's POM. `tpp-sbom-trust` adds the files that
  `gradle/verification-metadata.xml` does not yet list, each with its sha256, for every line in
  `gradle/atak-lines.txt`, and checks that the step then verifies (`ATAK <line>: TPP's SBOM step verifies`). Without
  it TPP still builds and signs the APK, but its SBOM and dependency-check steps fail. Commit the metadata change in
  the release PR; `tpp-check` must then find no missing trust lines.

## Build the TPP zip

TPP builds in devkit mode (AGENTS.md, TPP gotcha): takdev and the ATAK SDK come from artifacts.tak.gov. Nobody
here can hash them, so `gradle/verification-metadata.xml` trusts takdev at its pinned version and the SDK at the line's
patch releases, as takdev takes the newest patch there (owner decisions 2026-10-26; the plugin template's README, "TPP
and dependency verification"). TPP needs no other access.

1. Merge to `main`. CI tags `v<version>` and writes the release notes. If the run warns that the version was
   already released, stop: CI did not make the tag.
2. CI archives the tag it made, never a working tree, and attaches one `OpenDefenceVoice-<version>-atak<line>.zip`
   per line in the tag's `gradle/atak-lines.txt` (`push_to_main.yml`) to its release, with
   `OpenDefenceVoice/POINT_OF_CONTACT.txt` (contact@opendefence.fi) at the root. It also attaches
   `OpenDefenceVoice-<version>-sbom.cdx.json`, a CycloneDX list of the libraries the APK ships (`app/gradle.lockfile`),
   and marks the release a pre-release: it has no signed APK yet. Take only a tag on reviewed `main` (AGENTS.md,
   Commands), and download its zips:

   ```sh
   git fetch origin main --tags && git merge-base --is-ancestor v<version> origin/main && gh release download v<version> -p 'OpenDefenceVoice-<version>-atak*.zip' -D <scratch>
   ```

3. Run steps 3 to 5 for each zip. Unpack it in its own `<scratch>`, outside any git work tree
   (`git -C <scratch> rev-parse` fails), and copy in `local.properties` with its line's SDK as `sdk.path`. TPP
   builds with no `.git`, so build with a `git` trap first on `PATH` (template plan R6), a script that logs its
   arguments and exits 127:

   ```sh
   mkdir -p <scratch>/bin && printf '#!/bin/sh\necho "git $*" >> <scratch>/git-trap.log\nexit 127\n' > <scratch>/bin/git && chmod +x <scratch>/bin/git
   cd <scratch>/OpenDefenceVoice && PATH=<scratch>/bin:$PATH ./gradlew --no-daemon check :app:assembleCivRelease
   ```

   `<scratch>/git-trap.log` must stay absent: if takdev calls `git`, stop and raise it with the owner. `check` fails
   on the release APK's manifest surface, licence texts and protobuf schemas. Check by hand what it does not cover:
   - kotlin at its own package: `apkanalyzer dex packages --defined-only app/build/outputs/apk/civ/release/*.apk`
     lists `kotlin`, and
     `grep -E '^(kotlin|org\.jetbrains|org\.intellij)\.[^ ]+ -> atakplugin' app/build/outputs/mapping/civRelease/mapping.txt | grep -v '\$\$ExternalSynthetic'`
     prints nothing;
   - the code-line budget (AGENTS.md, Commands) stays near 7,000.

4. CI has added the user manual to each zip ([MAINTAINING.md](../MAINTAINING.md#user-manual)). Just before the
   submission, compare the zip with a fresh archive of the tag, names and contents; CI added the point-of-contact file,
   `OpenDefenceVoice/POINT_OF_CONTACT.txt`, which holds only contact@opendefence.fi, and the manual:

   ```sh
   mkdir <scratch>/tag <scratch>/submit && git archive --format=zip --prefix=OpenDefenceVoice/ -o <scratch>/tag.zip v<version>
   unzip -q <scratch>/tag.zip -d <scratch>/tag && unzip -q <scratch>/OpenDefenceVoice-<version>-atak<line>.zip -d <scratch>/submit
   diff -r <scratch>/tag <scratch>/submit
   ```

   It prints `Only in <scratch>/submit/OpenDefenceVoice: POINT_OF_CONTACT.txt`,
   `Only in <scratch>/submit/OpenDefenceVoice/app/src/main/assets: usermanual.pdf` and, for a line other than the one
   `main` names, the `atakVersion` line of `gradle.properties`; any other line stops the release. Then `tpp-check`
   (python-atak-tpp-preflight 0.5.0 or later) on the checkout must list no POM trust line TPP would miss, and its
   Fortify hints are read. The named TAK.gov account holder then submits each zip to the Third-Party Pipeline as it is,
   which builds and signs it.

5. `tpp-result` (0.5.0 or later) reads TPP's downloads: each line's build, the APK's signer, Fortify's findings and
   dependency-check's CVEs. Then check the TPP-signed APK, the one that ships, before the E2 PR. The lists live in
   `app/build.gradle.kts`:
   - `apksigner verify --print-certs <apk>` names TPP's signer, which `:app`'s `SERVICE_SIGNERS_SHA256` pins: TAK
     Product Center's "ATAK Untrusted Plugin Release" key, `f24a3805…bb8c17` (read from TPP's 1.15.4 on 2026-10-27).
     A different digest here means that pin is wrong: correct it, or the release binds no service. `:audio`'s
     `ATAK_SIGNERS`, with `ATAK_PACKAGES` `com.atakmap.app.civ`, admits ATAK-CIV signed with `94cf4bac…8961da`, as
     Play's 5.6.0.12 (read 2026-10-26) and TAK.gov's 5.6.0.24, 5.7.0.17 and 5.8.0.10 (read 2026-11-19) and 5.7.0.18,
     5.8.0.12 and 5.9.0.4 (read 2026-12-13) are; check each new TAK.gov release (plan Q10, N5);
   - `aapt2 dump permissions <apk>` requests exactly `surfacePermissions`, so never `INTERNET`;
   - `apkanalyzer manifest print <apk> | grep -B4 'android:exported="true"'` shows exactly `surfaceExported`;
   - `apkanalyzer manifest print <apk> | grep -E 'android:(process|foregroundServiceType)='` shows exactly
     `surfaceProcesses`, the discovery stub in `:atakstub` and every other component in the default process, and
     exactly `surfaceServiceTypes`, so never `phoneCall`;
   - `unzip -l <apk>` lists `requiredLicences` under `assets/licenses/`, and no `.proto` entry.

6. Attach each line's APK to the same release as `OpenDefenceVoice-<version>-atak<line>.apk`, then run the Signed
   build workflow for the tag. `tpp-upload` (python-atak-tpp-preflight) does both from TPP's downloads, naming each
   APK from its manifest. By hand:

   ```sh
   gh release upload v<version> OpenDefenceVoice-<version>-atak5.6.apk OpenDefenceVoice-<version>-atak5.7.apk \
     OpenDefenceVoice-<version>-atak5.8.apk OpenDefenceVoice-<version>-atak5.9.apk
   gh workflow run signed_build.yml -f tag=v<version>
   ```

   It checks each APK against the tag and removes one that fails. Once every line's APK has passed, it
   publishes the release (python-atak-tpp-preflight's `docs/ci.md`, Signed build). Testers take the APKs from
   the latest release.

## Publish (E2, platform side)

The plugin repo puts nothing on the update server. `pvarki/docker-atak-server` adds the TPP-signed APK and a regenerated
`product.infz` under `update/<baseline>/`, behind CODEOWNERS on `update/`, and bumps its version (plan §5.6, E2).
The platform then bumps the image in `k8s/app-tak`. Before the first release, confirm how ATAK picks the
`update/<baseline>/` folder, and run the plan's Phase 2 exit test: a clean Play ATAK imports the data package,
installs from the update server and joins voice with no other step.

## Support

The [support table](../README.md#support) in the README is the one list of supported ATAK baselines, minSdk,
handsets, PTT devices and the codec. Each row records when it was last verified, and by whom. Drop a row when its
hardware, tester or vendor support is gone (plan §6).

## Never

- Debug builds carry the SDK development key, whose private half is public, and the debug signer pins. They go on
  test handsets only, never on an operational device.
- No zip from a working tree, a branch or an unreviewed tag; no APK from anywhere but TPP on an update server.
