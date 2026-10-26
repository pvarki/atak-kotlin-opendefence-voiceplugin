# Maintaining OpenDefence Voice

The ATAK lines and how the second one is released. [docs/RUNBOOK.md](docs/RUNBOOK.md) holds the release itself,
the README the build, versioning and rulesets, and [AGENTS.md](AGENTS.md#commands) every command.

## ATAK lines

Voice ships one APK per ATAK line (major.minor), from one source tree. TPP builds the line that `atakVersion` in
`gradle.properties` names.

| Line | Branch     | `atakVersion` | Release tag          |
| ---- | ---------- | ------------- | -------------------- |
| 5.6  | `main`     | `5.6.0`       | `v<version>`         |
| 5.8  | `atak-5.8` | `5.8.0`       | `v<version>-atak5.8` |

5.6 is the main line because Google Play ships it. `atak-5.8` differs from `main` in `atakVersion=5.8.0` alone and
never gets a change of its own: every change lands on `main` first. A maintainer with admin rights on the repository
creates `atak-5.8` once, from `main`, with the commit that sets `atakVersion=5.8.0`. The line table in
`app/build.gradle.kts` pins each line's SDK release, its `main.jar` and its takdev, so no other setting differs.

A line's first release tag waits for a reviewed sweep of its main.jar ([AGENTS.md](AGENTS.md), Interim Kotlin
rules), and for release signer pins that admit the ATAK its users run: both release pins hold Play Store
ATAK-CIV 5.6's signer ([RUNBOOK](docs/RUNBOOK.md#build-the-tpp-zip), step 5), and Play does not ship 5.8. Neither is
done for 5.8, so `atak-5.8` gets no tag yet.

## Release of the 5.8 line

After `main`'s release (RUNBOOK, steps 1 and 2):

1. Open a pull request from `main` into `atak-5.8` and merge it with a merge commit. Run
   `git fetch origin atak-5.8 --tags` and check that `git diff v<version> origin/atak-5.8` shows only the
   `atakVersion` line, then tag `origin/atak-5.8` as `v<version>-atak5.8` and push the tag, once 5.8's first-tag
   conditions are met ([ATAK lines](#atak-lines)).
2. CI archives only `main`'s tags. Archive this one, never the working tree, and only a tag on reviewed `atak-5.8`,
   with the same root folder and point-of-contact file as CI:

   ```sh
   git fetch origin atak-5.8 --tags && git merge-base --is-ancestor v<version>-atak5.8 origin/atak-5.8 && git archive --format=zip --prefix=OpenDefenceVoice/ --add-virtual-file=OpenDefenceVoice/POINT_OF_CONTACT.txt:contact@opendefence.fi -o <scratch>/OpenDefenceVoice-<version>-atak5.8.zip v<version>-atak5.8
   ```

3. Run RUNBOOK steps 3 to 5 on it, with the 5.8 SDK as `sdk.path` in the unpacked zip's `local.properties`, and
   compare against a fresh archive of `v<version>-atak5.8`. The named TAK.gov account holder submits it as a
   release of its own.
