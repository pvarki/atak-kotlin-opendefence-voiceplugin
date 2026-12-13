# Maintaining OpenDefence Voice

The ATAK lines and how each one is released. [docs/RUNBOOK.md](docs/RUNBOOK.md) holds the release itself, the
README the build, versioning and rulesets, and [AGENTS.md](AGENTS.md#commands) every command.

## ATAK lines

Voice ships one APK per ATAK line (major.minor), every line from `main`. `gradle/atak-lines.txt` is the one list of
them, oldest first, with each line's SDK release and the sha256 of its `main.jar` and takdev jar. The build reads its
pins from there, CI bakes one TPP zip per line in the tag's list (`push_to_main.yml`): `git archive` of the release
tag with only `atakVersion` set to the line, without the deny scanner's probes (`.gitattributes`). `checkAtakLines`,
part of `check` and the SDK-free job, fails while a line lacks its trust lines or its sweep record, or a retired line
leaves either behind. TPP builds the line that `atakVersion` in `gradle.properties` names; `main` names 5.8,
the line a checkout builds by default. The release stays a pre-release until `signed_build.yml` has checked each line's
TPP-signed APK ([RUNBOOK](docs/RUNBOOK.md#build-the-tpp-zip)).

| Line | `atakVersion` | TPP zip                                  |
| ---- | ------------- | ---------------------------------------- |
| 5.6  | `5.6.0`       | `OpenDefenceVoice-<version>-atak5.6.zip` |
| 5.7  | `5.7.0`       | `OpenDefenceVoice-<version>-atak5.7.zip` |
| 5.8  | `5.8.0`       | `OpenDefenceVoice-<version>-atak5.8.zip` |
| 5.9  | `5.9.0`       | `OpenDefenceVoice-<version>-atak5.9.zip` |

When TAK.gov publishes a new line, add it in one pull request, with a minor version bump. Retiring the oldest line is a
separate decision and pull request.

Add a line, with its SDK zip unpacked:

1. A row in `gradle/atak-lines.txt`: the SDK release, `sha256sum <SDK>/main.jar`, the takdev version
   (`takdevVersion` in `unzip -p <SDK>/atak-gradle-takdev.jar META-INF/MANIFEST.MF`; the samples name only `3.+`) and
   `sha256sum <SDK>/atak-gradle-takdev.jar`.
2. Its trust lines in `gradle/verification-metadata.xml`, copied from the newest line's block with the line's
   numbers: `atak-connected-test` at the SDK release, the SDK's artifacts at the line's patch releases, and takdev
   when the version is new. `checkAtakLines` names what is missing.
3. Sweep its `main.jar` into `gradle/class-scan-rules.txt` (AGENTS.md, Interim Kotlin rules), and record it in that
   file's header: `# Swept: ATAK <line>, main.jar <SDK release>, security review pending.` Replace "security review
   pending" with who reviewed it and when once someone has; until then the release is blocked.
4. Release signer pins that admit the ATAK its users run: check the line's released ATAK against `:audio`'s
   `ATAK_SIGNERS` ([RUNBOOK](docs/RUNBOOK.md#build-the-tpp-zip), step 5).
5. `kotlinStdlib` and every compileOnly version stay at or below what the oldest line ships (its SDK's
   `docs/dependencies.txt`).
6. `sdk.path.<line>` in `local.properties`, then `./gradlew -PatakVersion=<line>.0 writeClassSurface` and review the
   diff, and the full gate on every line.
7. A row in the table above and in the README support table, and the line in the manual where it names lines.

Retire the oldest line:

1. Its row in `gradle/atak-lines.txt`, its trust lines (`checkAtakLines` names them), its sweep record, and its rows
   in the tables.
2. `atakVersion` in `gradle.properties` to the new oldest line. `app/src/atak<line>/kotlin`, if any, goes too.
3. The deny rules and `kotlinStdlib` may follow the new oldest line; the surface locks may shrink
   (`writeClassSurface`).

5.8.0 joined on 2026-10-26. The sweep of main.jar 5.8.0.7 against the plugin template's deny list found no use of
what 5.8 added: Voice's one hit on a rule added for 5.8, `java.security.KeyStore`, is in-memory PKCS12 only, never
`AndroidKeyStore`. TAK.gov's ATAK-CIV 5.8.0.8 carries the release pins' signer. The sweep's other findings hold for
5.6 as well and are tracked on their own. On 2026-11-18 the lines moved to SDKs 5.6.0.26 and 5.8.0.10, whose
main.jars OD Navigation swept into the template's deny rules, and 5.7.0 joined on SDK 5.7.0.17. Street3r reviewed
the 5.7 and 5.8 sweeps that day. TAK.gov's ATAK-CIV 5.6.0.24, 5.7.0.17 and 5.8.0.10 carry the release pins' signer,
with no rotation lineage (read 2026-11-19). 5.9.0 joined on 2026-12-13 on SDK 5.9.0.3, whose main.jar the plugin
template swept into its deny rules.

## User manual

`docs/user_manual/usermanual.typ` is the manual's content, with portrait screenshots in `docs/user_manual/images/`.
Its layout, title page and fonts are the ATAK SDK's plugin template, which may not be redistributed, so the PDF never
enters git. Before the submission ([RUNBOOK](docs/RUNBOOK.md#build-the-tpp-zip), step 4), add it to each zip with
`tpp-manual` from [python-atak-tpp-preflight](https://github.com/pvarki/python-atak-tpp-preflight) 0.4.0 or later, on a
machine with the SDK and Typst 0.13 (on PATH, or `--typst <typst>`):

```sh
uv run tpp-manual --sdk <5.8 SDK folder> OpenDefenceVoice-<version>-atak5.6.zip OpenDefenceVoice-<version>-atak5.7.zip \
  OpenDefenceVoice-<version>-atak5.8.zip OpenDefenceVoice-<version>-atak5.9.zip
```

Run it in the preflight checkout, giving the zips' full paths. It builds one PDF per zip from that zip's own
`docs/user_manual/`, with its plugin version and ATAK line on the title page, adds it as
`app/src/main/assets/usermanual.pdf`, and prints each zip's new sha256. The submitted zips then differ from the tag's
archive by that one file. Screenshots show no server address, username or place names, and are at most 400 kB each.
Update the manual in the same PR as any change a user sees.
