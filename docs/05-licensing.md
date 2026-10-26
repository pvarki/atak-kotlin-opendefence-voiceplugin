---
title: Licensing
nav_order: 6
---

# Licensing

What ODVoice is built from, the licences it honours and the notices it ships. ODVoice is proprietary software: its own
code is "Copyright 2026 OpenDefence. All rights reserved." The parts that come from open-source projects stay under
their own licences, and this page lists them.

## What ODVoice is built from

| Part                                         | Licence                                                      | Use                                                                                                                             |
| -------------------------------------------- | ------------------------------------------------------------ | ------------------------------------------------------------------------------------------------------------------------------- |
| ODVoice's own code                           | Proprietary. Copyright 2026 OpenDefence. All rights reserved | Written for ODVoice                                                                                                             |
| Files derived from TAK-XVoice                | Apache-2.0                                                   | Ported and modified by OpenDefence, each with a `Derived from TAK-XVoice` header                                                |
| `core/src/main/proto/Mumble.proto`           | BSD-3-Clause AND Apache-2.0                                  | A reduced copy of Mumble's protocol schema, also derived from XVoice's copy. The APK carries only the classes generated from it |
| protobuf-javalite 4.36.2                     | BSD-3-Clause                                                 | Bundled, in `:core`                                                                                                             |
| kotlin-stdlib 2.2.0                          | Apache-2.0                                                   | Bundled, in `:audio`                                                                                                            |
| ThreeTenBP, in kotlin-stdlib's `kotlin.time` | BSD-3-Clause                                                 | Comes with the stdlib                                                                                                           |
| The Gradle wrapper                           | Apache-2.0                                                   | Build only, unchanged. The APK does not carry it                                                                                |

The Apache License text ships as its own file, `LICENSE-Apache-2.0.txt`. It is the text for the Apache-licensed parts
above and does not license ODVoice itself.

## Files derived from TAK-XVoice

ODVoice ports the field-debugged parts of TAK-XVoice (https://github.com/TX-RX/TAK-XVoice, an ATAK voice plugin) under
its Apache License 2.0: the Mumble session and wire code, the audio pipeline, Bluetooth and the PTT hardware readers,
and the look of the pane. They were taken at commit f0209df, tag `odvoice-port-base`.

- **Find them:** `git grep -l 'Derived from TAK-XVoice' -- ':!AGENTS.md' ':!NOTICE' ':!docs'`. They are Kotlin sources
  and tests, a few Android resources and `Mumble.proto`.
- **The header** names where each file came from:

  ```kotlin
  // Derived from TAK-XVoice <XVoice path> at odvoice-port-base (f0209df), Copyright 2026 XV contributors; modified by OpenDefence.
  ```

- **They keep Apache-2.0,** and NOTICE keeps XVoice's attribution. `Mumble.proto` is also a reduced copy of Mumble's
  schema, so it keeps Mumble's BSD-3-Clause licence beside it, and its SPDX line reads `BSD-3-Clause AND Apache-2.0`.
- **ODVoice's own files** carry no licence header. A file derived from an open-source project carries a
  `Derived from <project> <path> at <commit>` header with the copyright and "modified by OpenDefence", and a Kotlin or
  proto file also keeps that project's SPDX identifier. NOTICE lists the project. A third-party file taken unchanged
  keeps its own header.

## Third-party notices

NOTICE at the root of the repository is the list. This table is its summary.

| Component                    | Version                   | Licence      | Copyright, as NOTICE gives it                                                              | Licence text                                    |
| ---------------------------- | ------------------------- | ------------ | ------------------------------------------------------------------------------------------ | ----------------------------------------------- |
| TAK-XVoice                   | commit f0209df            | Apache-2.0   | Copyright 2026 XV contributors                                                             | `LICENSE-Apache-2.0.txt`                        |
| Mumble's `Mumble.proto`      | v1.5.915                  | BSD-3-Clause | Copyright (C) 2005-2022 The Mumble Developers                                              | `LICENSE-Mumble.txt`, in `core/src/main/proto/` |
| protobuf-javalite            | 4.36.2, release v36.2     | BSD-3-Clause | Copyright 2008 Google Inc.                                                                 | `LICENSE-protobuf.txt`, in `core/`              |
| kotlin-stdlib                | 2.2.0                     | Apache-2.0   | Kotlin Compiler, Copyright 2010-2024 JetBrains s.r.o and respective authors and developers | `LICENSE-Apache-2.0.txt`                        |
| ThreeTenBP, in `kotlin.time` | as in kotlin-stdlib 2.2.0 | BSD-3-Clause | Copyright (c) 2007-present, Stephen Colebourne & Michael Nascimento Santos                 | `LICENSE-threetenbp.txt`, in `app/`             |
| The Gradle wrapper           | unchanged, not in the APK | Apache-2.0   | Named in the header of `gradlew`                                                           | `LICENSE-Apache-2.0.txt`                        |

**In the APK.** The APK carries these six files under `assets/licenses/`: `LICENSE`, `NOTICE`,
`LICENSE-Apache-2.0.txt`, `LICENSE-Mumble.txt`, `LICENSE-protobuf.txt` and `LICENSE-threetenbp.txt`. `check` fails
when one is missing, and when the APK carries a protobuf schema. The names are fixed in `requiredLicences` in
`app/build.gradle.kts` and not read from the files that are bundled, so dropping a text from the bundle fails the
check too.

**Not in the APK.** Build and test tools never reach it: ktlint, BouncyCastle for the test certificate authority,
androidx.test and JaCoCo. The VOX test recordings are public-domain LibriVox readings, and test resources never ship, so
they need no entry.

## Rules

- **The ATAK SDK may not be redistributed.** Never put it in git, a CI cache, an artifact or a zip.
- **Do not copy** the ATAK SDK samples (the SDK licence, section 6), the GPL-3.0 atak-civ examples, or XVoice code
  beyond the files already ported. A ported file gets its `Derived from` header, and NOTICE covers it.
- **Dependencies:** the owner approves every dependency. NOTICE names each bundled library's version and where its
  licence text comes from, so a change of a library changes NOTICE and the text with it.
