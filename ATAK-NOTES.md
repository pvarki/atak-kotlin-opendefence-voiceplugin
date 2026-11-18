# ATAK and TPP notes

Behaviour of ATAK and of TAK.gov's Third-Party Pipeline (TPP) that OpenDefence plugins have had to work around. Each
item says what happens and what to do. Observed on ATAK-CIV 5.6, 5.7 and 5.8.

## TPP

- **The mirror rewrites some POMs.** TPP resolves dependencies through TAK's own mirror, which strips a POM's top-level
  `<repositories>` section. A section that sits only inside `<profiles>` stays. Such a POM's sha256 cannot match Maven
  Central's, and with strict dependency verification the build stops at the first task that resolves it ("Dependency
  verification failed … from repository takArtifactoryVirtual"). Jars are not rewritten.
  - Trust each such POM alone, by exact coordinates and file, under `<trusted-artifacts>` in
    `gradle/verification-metadata.xml`, and keep every jar pinned:
    `<trust group="…" name="…" version="…" file="<name>-<version>.pom" reason="TPP mirror strips its repositories"/>`.
    A POM runs no code, and any dependency it adds or changes still needs its own verified entry. A trusted POM is not
    verified locally either.
  - Before each submission, after a build that resolves every configuration, run `tpp-check`
    (python-atak-tpp-preflight) on the checkout. It prints the trust lines still missing. Without it, each missing
    line costs a TPP round.
  - If a pre-commit hook keeps verification strict, let it accept exactly that form and nothing wider.
  - Once TAK's sha256 for such a POM is known, add it as an `also-trust` under the POM's own entry and remove the trust
    line.
- **The result package lacks the details.** It holds `build.log`, the Fortify results (`fortify_scan.txt`,
  `scan_results.fpr`, a PDF), `dependency-check-report.html` and an `sbom` folder, which is empty on a failed build. The
  log names the artifacts that failed verification, but not their checksums, and the verification report it points to
  is not in the package.
- **artifacts.tak.gov is for US government personnel only.** Its files cannot be fetched from outside, so a
  mirror-rewritten file's checksum can come only from someone with access or from TAK.gov support.
- **TPP takes the newest patch release of the line.** It builds against the newest SDK patch release on its own
  repository, which can be newer than the SDK that TAK.gov offers for download (for example 5.8.0.9 while the download
  was still 5.8.0.8). Trust the line's patch releases by pattern, not one exact version.
- **Fortify runs even when the build fails.** It analyses the sources on its own. OWASP dependency-check scans only
  what the build resolved, so a failed build shows the wrapper and TAK's lint tool but not the plugin's own
  dependencies. It matches CVE-2025-54057 (Apache SkyWalking) to TAK's `takdevlint.aar` with low confidence: a false
  positive, and not in the APK.
- **The APK is signed despite its name.** `app-civ-release-unsigned.apk` in the result carries TPP's signature ("TAK
  Product Center ATAK Untrusted Plugin Release"). Check it with `apksigner verify --print-certs`.
- **One build per line.** TPP builds the line that `atakVersion` in `gradle.properties` names and names the APK after
  the zip's single root folder. Make one zip per line, changing only `atakVersion`.

## ATAK

- **Dialog texts from a plugin's resources show as numbers.** ATAK's `Pan*Preference` classes read
  `android:dialogMessage` and `android:dialogTitle` as plain text, so `@string/…` there shows as a number such as
  `@2130903145`. Titles and summaries resolve. Set dialog texts in code.
- **Dialogs need the settings page's own window.** A dialog built on the MapView's context opens behind ATAK's settings
  and looks like a tap that does nothing. Use the preference fragment's activity.
- **A nested `PreferenceScreen` crashes.** It opens a dialog that a plugin's context cannot show (BadTokenException).
  Open sub-pages through ATAK's `showScreen` instead.
- **A plugin's `values-fi` never shows through ATAK's plugin context.** ATAK builds the plugin's context with ATAK's
  configuration, and ATAK 5.8 keeps its app language at en-US ahead of the phone's (`[en_US, fi_FI]` on a Finnish
  phone), which picks the default resources. From Android 13 that app language also overrides
  `Resources.getSystem()` in ATAK's process, and `Locale.getDefault()` there is en_US; only `LocaleManager`'s system
  locales give the phone's. Wrap the plugin's context in one that swaps only the locale (`PhoneLanguage`), keep ATAK's
  plugin context underneath for its class loader, and keep every language in the App Bundle. Code in the plugin's own
  process already follows the phone.
- **Clear Content ends with ATAK quitting.** ATAK calls each `ClearContentRegistry` listener, clears its own data, then
  calls `System.exit(0)`. Finish the plugin's wipe synchronously in the listener, and stop work still running (a
  download, a background job) first. No later callback comes.
- **A .pref import with unchanged values notifies no one.** `SharedPreferences` listeners hear only keys whose value
  changes, and ATAK's `com.atakmap.app.PREFERENCES_LOADED` broadcast carries no extras. A plugin cannot tell which
  file or keys an import brought.
- **An open settings page does not refresh itself.** A change made elsewhere (Clear Content, an import, the plugin's
  own code) leaves the page's fields and check boxes as they were drawn. Re-read them in a preference listener.
- **`SharedPreferences` keeps listeners weakly.** Hold the listener in a field, or it stops being called.
- **Stopping ATAK while it loads plugins disables them.** A force stop (for example `adb shell am force-stop`) during
  plugin loading leaves `shouldLoad-<package>=false`, and the plugin stays off until it is ticked again in ATAK's
  Plugins. Install over adb, but restart ATAK by hand.
- **ATAK's class loader is parent-first.** `kotlin/` and the other packages ATAK ships come from ATAK's copies in
  ATAK's process, whatever the APK bundles. Code in ATAK's process must not need a newer library than the oldest
  supported line ships; declare those libraries compileOnly.
- **Signers differ by build.** Developer (SDK) ATAK is signed with the public SDK development key, and Play and TAK.gov
  ATAK with the production key. A plugin service that checks its caller's signer needs the right pin per build type,
  and debug builds load only in developer ATAK. A refusal crosses the binder as `SecurityException`, which the calling
  side must catch, or ATAK crashes.
- **TPP's APKs do not load in developer ATAK.** They carry TPP's signature, which developer ATAK does not accept, so
  test a release APK on Play or TAK.gov ATAK, and a debug APK on developer ATAK. Other TAK.gov-signed plugins, such as
  Data Sync, do not load there either: test what needs one (sending a mission to a Data Sync feed) with TAK.gov-signed
  builds on Play or TAK.gov ATAK. Android refuses to update a plugin to an APK with another signer, so going between a
  TAK.gov-signed and a debug build on one phone needs an uninstall, which deletes the plugin's data.
- **A plugin's own process changes the checks.** A component that runs in its own process (`android:process`) is
  outside ATAK's process: it may bundle libraries that ATAK's process must not, so an APK check for "no `kotlin`
  package" no longer holds as such. Scan and lock what ATAK's process can reach from `plugin.xml` separately from that
  process.
