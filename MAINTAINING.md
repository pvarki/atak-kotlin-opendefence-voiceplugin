# Maintaining OpenDefence Voice

The ATAK lines and how each one is released. [docs/RUNBOOK.md](docs/RUNBOOK.md) holds the release itself, the
README the build, versioning and rulesets, and [AGENTS.md](AGENTS.md#commands) every command.

## ATAK lines

Voice ships one APK per ATAK line (major.minor), all from `main`. TPP builds the line that `atakVersion` in
`gradle.properties` names, so each release bakes one TPP zip per supported line (`LINES` in `push_to_main.yml`):
`git archive` of the release tag with only `atakVersion` set to the line. The release stays a pre-release until
`signed_build.yml` has checked each line's TPP-signed APK ([RUNBOOK](docs/RUNBOOK.md#build-the-tpp-zip)).

| Line | `atakVersion` | TPP zip                                  | In `LINES` |
| ---- | ------------- | ---------------------------------------- | ---------- |
| 5.6  | `5.6.0`       | `OpenDefenceVoice-<version>-atak5.6.zip` | yes        |
| 5.8  | `5.8.0`       | `OpenDefenceVoice-<version>-atak5.8.zip` | yes        |

`main` names 5.6.0, the line Google Play ships. The line table in `app/build.gradle.kts` pins each line's SDK
release, its `main.jar` and its takdev, so no other setting differs.

A line joins `LINES` in a reviewed commit of its own, once it has its line-table pins, a reviewed sweep of its
main.jar ([AGENTS.md](AGENTS.md), Interim Kotlin rules), and release signer pins that admit the ATAK its users run
([RUNBOOK](docs/RUNBOOK.md#build-the-tpp-zip), step 5). 5.8.0 joined on 2026-10-26. The sweep of main.jar 5.8.0.7
against the plugin template's deny list found no use of what 5.8 added: Voice's one hit on a rule added for 5.8,
`java.security.KeyStore`, is in-memory PKCS12 only, never `AndroidKeyStore`. TAK.gov's ATAK-CIV 5.8.0.8 carries the
release pins' signer. The sweep's other findings hold for 5.6 as well and are tracked on their own.
