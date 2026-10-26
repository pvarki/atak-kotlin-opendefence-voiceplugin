# Maintaining OpenDefence Voice

The ATAK lines and how each one is released. [docs/RUNBOOK.md](docs/RUNBOOK.md) holds the release itself, the
README the build, versioning and rulesets, and [AGENTS.md](AGENTS.md#commands) every command.

## ATAK lines

Voice ships one APK per ATAK line (major.minor), all from `main`. TPP builds the line that `atakVersion` in
`gradle.properties` names, so each release bakes one TPP zip per supported line (`LINES` in `push_to_main.yml`):
`git archive` of the release tag with only `atakVersion` set to the line.

| Line | `atakVersion` | TPP zip                                  | In `LINES` |
| ---- | ------------- | ---------------------------------------- | ---------- |
| 5.6  | `5.6.0`       | `OpenDefenceVoice-<version>-atak5.6.zip` | yes        |
| 5.8  | `5.8.0`       | `OpenDefenceVoice-<version>-atak5.8.zip` | not yet    |

`main` names 5.6.0, the line Google Play ships. The line table in `app/build.gradle.kts` pins each line's SDK
release, its `main.jar` and its takdev, so no other setting differs.

A line joins `LINES` in a reviewed commit of its own, once it has its line-table pins, a reviewed sweep of its
main.jar ([AGENTS.md](AGENTS.md), Interim Kotlin rules), and release signer pins that admit the ATAK its users run
([RUNBOOK](docs/RUNBOOK.md#build-the-tpp-zip), step 5). 5.8.0 joins `LINES` after the review of its sweep.
