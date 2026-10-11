# OpenDefence ATAK plugin template (Kotlin)

A small, working ATAK 5.6 plugin to start new OpenDefence plugins from. It shows a toolbar icon that opens a
plain-text pane, using the SDK's current plugin pattern (`IPlugin`, `IHostUIService`, `Pane`, `ToolbarItem`).

- `:core` is plain Kotlin with no SDK, so public CI can build, test and measure it.
- `:app` is the ATAK edge. It needs the ATAK SDK, which may not be redistributed.
- Every module compiles at ATAK's Kotlin level (2.2) and bundles nothing ATAK ships.

## Create a plugin

1. Create the repo from this template (an owner action), then set the rulesets below:
   `gh repo create pvarki/<name> --template pvarki/atak-kotlin-opendefence-plugin-template --private`
2. Rename, in the first PR:
   - `rootProject.name`, `android.namespace`, the package folders in both modules, the `impl` in `plugin.xml`;
   - the `TemplatePlugin` class, `-repackageclasses atakplugin.<Name>`, `TAG`;
   - `app_name` and the one-line `app_desc`, and the icon (`ic_plugin.xml`), so plugins differ on the toolbar;
   - this README's title and introduction, and drop this section;
   - in AGENTS.md, the title, the first paragraph and crown jewel J0. Then fill in the crown jewels and gotchas
     for the plugin.
3. These must then print nothing:
   - `git grep -n -i -e plugintemplate -e plugin-template -e 'plugin template' -e TemplatePlugin`
   - `git ls-files | grep -i -e plugintemplate -e templateplugin`
4. Record the origin without the template's name: `Created from the template at v<tag> (<sha>)` in the
   commit body, and the line `Origin: template v<tag> (<sha>)` under the support table.
5. Reset the version: `bump-my-version bump --new-version 1.0.0+<yymmdd>`.

## Prerequisites

- A JDK 17 to 24: Gradle 8.14 does not run on JDK 25. Android Studio's bundled JDK 21 works; CI uses Temurin 17.
- The Android SDK with `platforms;android-36` and `build-tools;35.0.0` (AGP 8.13's default). The build never
  downloads SDK packages.
- The ATAK CIV 5.6.0.18 SDK from TAK.gov.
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

  Do not copy the SDK guide's `local.properties`. Its `takrepo.*` settings switch takdev to devkit mode, which
  fails dependency verification until its hashes are recorded (template plan, D7), and its `takdev.plugin` must
  name the jar, not a folder.

## Commands

See [AGENTS.md](AGENTS.md#commands).

## Release

1. Merge to `main`. CI tags `v<version>` and writes the release notes. If the run warns that the version was
   already released, stop: the tag was not made by CI.
2. Archive the tag, never the working tree, and only a tag on reviewed `main`:
   `git fetch origin main --tags && git merge-base --is-ancestor v<version> origin/main && git archive --format=zip --prefix=<repo>/ -o <scratch>/<repo>-<version>.zip v<version>`
3. Unpack it, add `local.properties`, and build `./gradlew assembleCivRelease`. Check the APK: one exported
   component and no permissions (`apkanalyzer manifest print`), no `kotlin` package
   (`apkanalyzer dex packages --defined-only`).
4. Add the point-of-contact address to the zip only. The named TAK.gov account holder submits it to the
   Third-Party Pipeline, which builds and signs the release.

Debug builds carry the SDK development key and load only in developer ATAK. Never put one on an operational
device.

## Support

| ATAK        | minSdk | Verified                                                                                                                                 | By         |
| ----------- | ------ | ---------------------------------------------------------------------------------------------------------------------------------------- | ---------- |
| 5.6.0 (CIV) | 21     | 2026-10-12, developer ATAK 5.6.0.18 on an emulator (Android 14) and a Samsung A35 (Android 16): civDebug and a civRelease signed locally | maintainer |

## Versioning

`X.Y.Z+YYMMDD` in `.bumpversion.toml`, written into `gradle.properties` by `bump-my-version`. The Android
versionCode puts the ATAK baseline first (ATAK 5.6 with 1.2.3 gives `506010203`), so moving to a newer ATAK
always upgrades.

## Rulesets (set by hand; templates do not copy them)

- `main`: a PR with one approval and last-push approval, linear history, rebase merging only (turn off squash
  and merge commits in the repo settings), no force-push, deletion or bypass, and these required checks:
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
| A plugin CI job with the SDK                         | The SDK-in-CI decision; a skipped job is a check that cannot fail    |
| CI cache, SBOM, PGP verification                     | CI time hurts, or TPP or a customer asks                             |
| CODEOWNERS                                           | Harness adoption, with real names; then require code-owner review    |
| A styles repository                                  | Two shipped plugins share real UI code beyond one theme              |
