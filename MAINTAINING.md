# Maintaining OpenDefence Voice

The ATAK lines and how each one is released. [docs/RUNBOOK.md](docs/RUNBOOK.md) holds the release itself, the
README the build, versioning and rulesets, and [AGENTS.md](AGENTS.md#commands) every command.

## ATAK lines

Voice ships one APK per ATAK line (major.minor), all from `main`. TPP builds the line that `atakVersion` in
`gradle.properties` names, so each release bakes one TPP zip per supported line (`LINES` in `push_to_main.yml`):
`git archive` of the release tag with only `atakVersion` set to the line, without the deny scanner's probes
(`.gitattributes`). The release stays a pre-release until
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
release pins' signer. The sweep's other findings hold for 5.6 as well and are tracked on their own. On 2026-11-18 the
lines moved to SDKs 5.6.0.26 and 5.8.0.10, whose main.jars OD Navigation swept into the template's deny rules
(`gradle/class-scan-rules.txt` records each sweep and its review).

## User manual

`docs/user_manual/usermanual.typ` is the manual's content, with portrait screenshots in `docs/user_manual/images/`.
Its layout, title page and fonts are the ATAK SDK's plugin template, which may not be redistributed, so the PDF never
enters git. Before the submission ([RUNBOOK](docs/RUNBOOK.md#build-the-tpp-zip), step 4), add it to each zip with
`tpp-manual` from [python-atak-tpp-preflight](https://github.com/pvarki/python-atak-tpp-preflight) 0.4.0 or later, on a
machine with the SDK and Typst 0.13 (on PATH, or `--typst <typst>`):

```sh
uv run tpp-manual --sdk <5.8 SDK folder> OpenDefenceVoice-<version>-atak5.6.zip OpenDefenceVoice-<version>-atak5.8.zip
```

Run it in the preflight checkout, giving the zips' full paths. It builds one PDF per zip from that zip's own
`docs/user_manual/`, with its plugin version and ATAK line on the title page, adds it as
`app/src/main/assets/usermanual.pdf`, and prints each zip's new sha256. The submitted zips then differ from the tag's
archive by that one file. Screenshots show no server address, username or place names, and are at most 400 kB each.
Update the manual in the same PR as any change a user sees.
