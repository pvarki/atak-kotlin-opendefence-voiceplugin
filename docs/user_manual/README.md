# User manual

`usermanual.typ` is OD Voice's user manual, in [Typst](https://typst.app) 0.13. It holds only the content; the
layout, title page and fonts are the ATAK SDK's manual template, which may not be redistributed. The PDF never enters
git: before a TPP submission, `tpp-manual` from python-atak-tpp-preflight builds it from each source zip with the
developer's own SDK and adds it to the zip as `app/src/main/assets/usermanual.pdf` ([MAINTAINING.md](../../MAINTAINING.md#user-manual)).

Update the manual in the same pull request as any change a user sees.

## Writing

- Follow [STYLE.md](STYLE.md): the sections, headings and words the family's manuals share.
- One `#tak-slide[...]` per task, with its heading first. The SDK's template draws headings inline, so a heading that
  text follows needs a blank line after it.
- Put screenshots beside the text they belong to with `with-shots` (in `usermanual.typ`).
- Leave `plugin-version` and `platform-version` as `"0.0.0"`: `tpp-manual` fills them in per zip.
- To check the manual without the SDK, compile it with `preview.typ` as `formatting.typ`, outside the repo, as CI's
  `manual-preview` job does:

  ```sh
  preview="$(mktemp -d)" && cp -r docs/user_manual/. "$preview"
  cp docs/user_manual/preview.typ "$preview/formatting.typ"
  typst compile --ignore-system-fonts "$preview/usermanual.typ" usermanual-preview.pdf
  ```

  The preview only shows that the manual compiles and its images resolve. The layout that ships is the SDK's.

## Screenshots

Screenshots go in `images/`, named by slide and topic (`v1-main.png`, `v3b-nets-undo.png`), and are referenced only
from `usermanual.typ`. They are captures from a real phone, in landscape (as ATAK is used beside the map) since 1.22.0; older ones are
portrait.

- PNG for the plugin's own UI, JPG for map views. Crop to what the text is about.
- At most 400 kB each; the commit hook refuses a larger one.
- No server address, username, real name or real callsign: use an invented callsign.
- No real position: the device's own marker far from any buildings, in the middle of nowhere, and place names on the
  map blurred.
- No metadata: strip EXIF, GPS and XMP before committing (for example `exiftool -all= <file>`); the commit hook refuses
  an image that has them.
