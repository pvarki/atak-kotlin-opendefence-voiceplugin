# User manual

`usermanual.typ` is OD Voice's user manual, in [Typst](https://typst.app) 0.13. It holds only the content; the
layout, title page and fonts are OpenDefence's manual template, which python-tpp-preflight ships. The PDF never
enters git: when CI releases a version, the `tpp-manual` action from python-tpp-preflight builds it from each TPP
zip and adds it to the zip as `app/src/main/assets/usermanual.pdf`, and the release gets the newest line's PDF as a
file of its own ([MAINTAINING.md](../../MAINTAINING.md#user-manual)).

Update the manual in the same pull request as any change a user sees.

## Writing

- Follow [STYLE.md](STYLE.md): the sections, headings, words, page breaks and screenshot sizes that OpenDefence plugin manuals share.
- One `#tak-slide[...]` per task, with its heading first.
- Put screenshots beside the text they belong to with `with-shots` (in `usermanual.typ`).
- Leave `plugin-version` and `platform-version` as `"0.0.0"`: `tpp-manual` fills them in per zip.
- Import only `formatting.typ`: the template brings what the manual needs, and a manual that imports a Typst package
  is refused.
- CI's `manual-preview` job builds the PDF as the release does and gives its page count and sha256 in the job summary.
  To read it, build it the same way from a checkout, with python-tpp-preflight 0.8.0 or later and Typst 0.13:

  ```sh
  git archive --format=zip --prefix=preview/ -o "${TMPDIR:-/tmp}/preview.zip" HEAD
  uv run --directory <python-tpp-preflight> tpp-manual "${TMPDIR:-/tmp}/preview.zip"
  unzip -p "${TMPDIR:-/tmp}/preview.zip" preview/app/src/main/assets/usermanual.pdf > usermanual-preview.pdf
  ```

## Screenshots

Screenshots go in `images/`, named by slide and topic (`v1-main.png`, `v3b-nets-undo.png`), and are referenced only
from `usermanual.typ`. They are captures from a real phone, in landscape as ATAK is used beside the map, apart from the
portrait `v3-nets.png` and `v8-tool-preferences.png`.

- PNG for the plugin's own UI, JPG for map views. Crop to what the text is about.
- At most 400 kB each; the commit hook refuses a larger one.
- No server address, username, real name or real callsign: use an invented callsign.
- No real position: the device's own marker far from any buildings, in the middle of nowhere, and place names on the
  map blurred.
- No metadata: strip EXIF, GPS and XMP before committing (for example `exiftool -all= <file>`); the commit hook refuses
  an image that has them.
