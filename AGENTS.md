# OpenDefence ATAK plugin template

This repo is the plugin template that OpenDefence ATAK plugins in Kotlin are created from. It is itself a working
ATAK 5.6 plugin: a toolbar icon that opens a plain-text pane. Every rule here is copied into every plugin, so keep
it small. A plugin made from it rewrites this paragraph.

TODO(owner): the pvarki agent standard block arrives with harness 1.0.0 (template plan, D8). Nothing is copied
from the unreleased harness branch.

## Commands

- Setup: a JDK 17 to 24, and `local.properties` with `sdk.dir`, `sdk.path` and the four `takDebugKey*` settings
  (README). Settings come from `-P` or `local.properties` only, never the committed `gradle.properties`.
- Test without the SDK: `./gradlew -PsdkFree=true check` (coverage floor: `:core` 75% instructions and branches,
  fail-closed).
- Full local gate: `./gradlew check :app:assembleCivDebug :app:assembleCivRelease`.
- Lint and format: `prek run --all-files`; `./gradlew ktlintFormat`.
- Version bump, once per PR, last: `bump-my-version bump patch|minor|major`.
- Hooks, once per clone, with prek installed per user (`uv tool install prek`):
  `prek install --hook-type pre-commit --hook-type commit-msg`.
- Dependency change: empty `<components>` in `gradle/verification-metadata.xml` (Gradle never prunes, and the
  build refuses a missing file). From an empty `GRADLE_USER_HOME`, run
  `./gradlew --write-verification-metadata sha256 --rerun-tasks -PsdkFree=true check`, then the full gate the
  same way. Add the other OS's `aapt2-<version>-{linux,osx}.jar` sha256 by hand, after checking its sha1 against
  Google Maven's. Review the diff.
- TPP zip, only from a tag on reviewed `main`:

  ```sh
  git fetch origin main --tags && git merge-base --is-ancestor v<version> origin/main && git archive --format=zip --prefix=<repo>/ -o <scratch>/<repo>-<version>.zip v<version>
  ```

- Agent sandbox: add `--gradle-user-home .gradle-home --no-daemon` to Gradle runs.

## Architecture & boundaries

- Layers: core `core/` (plain Kotlin, no Android or ATAK types; today `PluginLog`); edge `app/` (the ATAK
  plugin; ATAK's `main.jar` is compileOnly); composition `TemplatePlugin`, the single root, entered only through
  `app/src/main/assets/plugin.xml`.
- Allowed directions: `:app` → `:core` only.
- Contracts: the SDK's current pattern, `IPlugin` with `IHostUIService`, `Pane` and `ToolbarItem`. Never
  `AbstractPlugin`, `DropDownMapComponent` or `DropDownReceiver`: the SDK keeps them for migration only.
- Do not copy: the ATAK SDK samples (SDK licence section 6), the GPL-3.0 atak-civ examples, or XVoice build files.
- Tripwire: `git grep -nE '^import (androidx?|dalvik|com\.atak|com\.atakmap|gov\.tak)\.' -- core/` prints nothing.

## Crown jewels

TODO(owner): confirm with `pvarki-crown-jewels`.

- J0, this plugin template: every plugin copies it; a plugin deletes this line. Guarded by the rulesets, review,
  the TPP smoke submission, and CODEOWNERS at harness adoption.
- J1, ATAK's process (TAK credentials, certificates, positions): plugin code runs there. Guarded by no runtime
  dependencies, the compileOnly stdlib, `kotlin-forbidden-apis`, `no-java-sources` and the ATAK-ships guard.
- J2, release and signing: release builds are unsigned and TPP signs them; the debug key loads only in developer
  ATAK; the TPP zip comes from `git archive` of a tag on reviewed `main`, and `v*` tags cannot move.
- J3, the build supply chain: wrapper sha256, strict dependency verification, the takdev sha256 pin, exact
  versions, the `gradle-*` and `no-groovy-scripts` fences and actions pinned by SHA.
- J4, SDK licence material: the `no-binaries` and `ci-sealed` fences and the ignored `espresso/`; every file here
  is written fresh.

## Gotchas

- The ATAK SDK may not be redistributed: never in git, CI caches, artifacts or zips.
- One build per ATAK major.minor. `atakVersion`, the catalog's `kotlinStdlib`, the ATAK-ships list in the root
  `build.gradle.kts` and takdev's version and sha256 pin in `app/build.gradle.kts` move together, from the new
  SDK's `docs/dependencies.txt` and its `atak-gradle-takdev.jar`. Re-check the first part of
  `proguard-rules.pro`, `minSdk` and the README support table against the new SDK.
- Code in ATAK's process never bundles a library ATAK ships; declare it compileOnly. A module that runs in the
  plugin's own process is the one exception, and it needs an owner-approved allowlist.
- takdev 3.5.3 blocks Gradle 9 and AGP 9, and the configuration cache. Gradle stays on 8.14.x patches, which run
  on JDK 17 to 24 only: JDK 25 fails with a bare version number.
- Gradle never verifies `files()`, `fileTree()` or `apply(from)`; the fences refuse them, apart from takdev's
  hash-checked jar.
- Use `object :`, never SAM lambdas, in ATAK callbacks. Never add `proguard-android-optimize.txt`.
- Never use `android.R.style.Theme_Holo` in code: it is deprecated and fails the build. Use `R.style.PluginTheme`.
- The plugin description is one line. Versions come from `gradle.properties`, never takdev's git-based ones,
  because TPP builds have no `.git`.
- takdev's lint runs in release builds only, and its repackage check never fires for this layout: only the
  rename check in the template's README catches a template name left behind.
- `:core` is bounded to the JDK 17 API, but no lint checks Android's API level there: review `:core` changes
  against the plugin's minSdk.
- Never set `takrepo.requireMavenLocal` or `requireMavenLocal`; the build refuses both.
- Debug (SDK-key) builds go on test handsets only. A signer change needs an uninstall.
- Dispatch the PR workflow from a branch: on `main` it fails `no-commit-to-branch`.
- A Dependabot PR needs a version-bump commit before it can merge.
- Logging: JUL in `:core`, the AUDIT level for security events. Never log keys, credentials, positions or
  message content.
- Deliberate deviations from the pvarki standards: no Dockerfile (the ATAK SDK cannot go in an image; the
  SDK-free build is pinned by the wrapper and dependency verification); logcat lines are not ECS JSON (the AUDIT
  level stays); and config-ci-library's `general-check` still runs its own actions by tag and
  `validate-bumpversion@main`, and its `release-notes` runs `docker/login-action` by tag. Those two are fixed
  upstream, not here.
- Commit subjects of 50 characters or fewer are checked in review; the commit-msg hook checks the type only.

## Interim Kotlin rules (until the best-practices Kotlin guide lands)

- ktlint's official style through `.editorconfig`. Android Lint and `allWarningsAsErrors` are gates, with no
  baselines.
- JUnit 4, kotlin-test and hand-written fakes; no mocking framework.
- The owner approves every dependency.
- Sources are Kotlin and build scripts `.kts` only. Plugin code is fenced by `kotlin-forbidden-apis`: no process
  execution, class loaders, reflection, custom trust managers or hostname verifiers, WebViews or HTML rendering.

## Related repos

- pvarki/config-ci-library: the pre-commit config, `general-check`, `tag-release` and `release-notes`.
- pvarki/markdown-pvarki-best_practises: the standards and the agent harness.
