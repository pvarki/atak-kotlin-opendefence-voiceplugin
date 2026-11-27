# Voice pane in the Matrix look

## Intent

The OpenDefence plugins are getting one family look. OD Matrix's pane is the finished reference
(`atak-kotlin-opendefence-matrix-plugin`, its `app/src/main/res` and `docs/ux.md`); UAVOPS is converging on it.
OD Voice's pane still has its XVoice-era look: its own palette, text "‹ Back" buttons, Holo checkboxes and boxed
buttons, and no icons. This change makes the voice pane read as a sibling of Matrix's, so a user moving between the
plugins sees one product.

## Goals

- Matrix's palette, shapes, type sizes, icons and header pattern on all four pages (main, nets, members, settings).
- Matrix's row patterns: flat rows split by 1 dp lines, title over a muted summary, pill chips, slim warning and
  danger strips.
- The same behaviour as today, and every security and PTT property kept (below).

## Non-goals

- No change to what the pane does, to `PaneState`'s logic, the binder, `:core` or `:audio`.
- No restructuring into Matrix's one-screen-host model (approach B), and no change to the pane's size or ratios.
- No shared design module across plugins (plugins cannot share classes; each keeps its own copy of the tokens).
- UAVOPS's palette (`Look.kt`, iOS blue) is not used.

## Anti-goals (a failure even if it looks right)

- The PTT moves, resizes or becomes scrollable while held, or any PTT face (rest, held, on air, time limit,
  denied, release) becomes harder to tell apart around a thumb.
- A touch target under 48 dp, or contrast that fails beside the map in daylight.
- A string a user sees that is not in both `values/` and `values-fi/`, or Finnish text that no longer fits.
- A new dependency (Material components included): the owner approves every dependency.

## Constraints

- AGENTS.md applies in full: deny scan, surface lock (`writeClassSurface` after review), Android Lint and
  `allWarningsAsErrors` with no baselines, ktlint, `object :` callbacks, the code-line budget, the full gate on
  each ATAK line (5.6 and 5.8), the user manual in the same PR, one version bump last.
- The members button and PTT keep a fixed 96 dp row. Changed by the owner after a device test (2026-11-27): the
  PTT card now scrolls with the lines below it, the fault strip is pinned under the header, and the status sits
  beside the title. A swipe that starts on the PTT presses it rather than scrolls (owner's choice); a held press
  that drifts still never scrolls.
- Code-line budget: the count is already 10,524 against "about 9,500". The owner accepts some growth for this
  change (2026-11-27): follow Matrix's Kotlin patterns (initials avatar, chips, fold headers) where they are the
  natural way, but put what XML can express in XML, and report the count before and after in the PR.
- Matrix's tokens are copied by value; voice keeps its file comments' XVoice provenance where the file stays derived.

## Approaches

- **A. Restyle the four pages in place (chosen).** New tokens, icons and drawables; `pane.xml` reworked page by page;
  the rows `VoicePane` builds in code restyled. View ids and `VoicePane`'s wiring stay. Gets the look with the
  least risk to the PTT.
- B. A plus Matrix's screen-host structure (one layout per screen swapped into a frame) and its pane ratios. Closer
  under the hood, but rewires how `VoicePane` finds views and shows pages, for no visible gain. Rejected.
- C. Colours and styles only. Cheap, but keeps the text Back buttons and Holo controls, so it doesn't read as Matrix.
  Rejected.

The owner picked A (2026-11-27), and Matrix over UAVOPS as the reference.

## Design

### Tokens (`values/colors.xml`)

Replace voice's `od_*` palette with Matrix's names and values: `pane` #15191C, `line` #2E363C, `text` #EEF2F4,
`muted` #A9B4BA, `accent` #3FD6E8, `accent_dim` #1E5F68, `on_accent` #062126, `danger` #F4998C, `danger_fill`
#2B1E1C, `danger_text` #F6DCD6, `warn_fill` #2A2716, `warn_text` #F4E7BF, `warn_button` #E8B93F, `field` #1F2529,
`chip` #2A3237, `track` #66A9B4BA. Voice adds two it needs and Matrix lacks: `ok` (a green for the status dot; keep
#3DDC84 unless contrast on `pane` says otherwise) and `tx` (the on-air fill, deep red under light text at ≥ 4.5:1;
keep #C62828). Every `R.color.od_*` reference (`VoicePane`, `PaneState`, drawables, `od_text_states`) moves to the
new names; no `od_*` colour is left.

Type: system sans-serif; monospace only for net paths and callsigns as today. Sizes: 18 sp main title, 17 sp
sub-page titles, 15 sp row names and body, 13 sp summaries and secondary lines, 12 sp section headings (all caps,
letterSpacing 0.08, `muted`). Spacing: 18 dp side padding, 12 dp gaps, 48 dp targets, rows at least 56 dp.

### Icons (`drawable/`)

Copy from Matrix unchanged: `ic_back` (also, rotated 180°, the "opens" chevron and, rotated ±90°, fold chevrons),
`ic_close`, `ic_settings`, `ic_mic`. Stroke colours as in Matrix (#C7D0D5 header glyphs, accent for `ic_mic`).

### Shared header (all pages)

A 48 dp-high row: on sub-pages a 48×48 transparent `ImageButton` with `ic_back` (contentDescription the existing
back description), then the title (17 sp `text`, weight 1), then any 48 dp icon actions; a 1 dp `line` divider under
it. The main page's header is the title "OD Voice" at 18 sp with `ic_settings` as a 48 dp icon button on the right
(replacing the text Settings button). The `OdBack` style and the `back` text string go; `back_desc` stays.

### Main page

- Under the header: the status line, a 10 dp dot then the link text (13 sp `muted`, up to two lines as the
  uncommitted change on `main` has it).
- The PTT card: `field` fill, 1 dp `line` stroke, 14 dp corners (Matrix's `action_card`). The net header row keeps
  its 44 dp height and tap: "NET" label (12 sp accent, caps), the net name (17 sp `text`, monospace, ellipsized at
  the start), and the `ic_back`-rotated chevron in place of the `pick_mark` text. The card line stays one line,
  always laid out.
- The members button: `chip` fill, 14 dp corners, `text` 13 sp.
- The PTT faces keep their meaning and only change colour and corners (14 dp):
  rest = `chip` fill with a 1 dp `accent` stroke; held, not yet on air = `chip` fill with a 3 dp `warn_button`
  stroke; on air = `tx` fill; time limit = `warn_button` fill with `on_accent`-dark text; denied and release =
  `chip` fill with a 3 dp `danger` stroke; disabled = `field` fill with a 1 dp `line` stroke and `muted` text.
- Faults: the fault row becomes Matrix's strip, `danger_fill` with `danger_text`, min 44 dp, 12 dp padding, the
  Allow microphone action as an accent text button inside it. VOX's and the listening lines stay 13 sp `muted`
  text, never controls; no VOX state gets a strip (that would be new state logic; out of scope). [builder's call]

### Nets page

- Header: back, "Nets", divider.
- The current-net card above the list (never hidden): `field` card as above; the joined net's name, and Leave as a
  danger text button (`danger` text, transparent, min 48 dp); Undo after a leave as an accent text button.
- Section headings (non-foldable containers): 12 sp caps `muted`.
- Foldable container headings: a flat 56 dp row, container name 15 sp bold, the active nets as a 13 sp `muted`
  summary, a fold chevron icon replacing the `group_open`/`group_folded` text marks; contentDescriptions unchanged.
- Net rows: flat, min 56 dp, 1 dp `line` between rows, name 15 sp monospace with the depth indent as today; the
  "listening" and "no access" variants keep their strings, with "no access" in `muted`.
- Join: an accent pill (`accent` fill, `on_accent` text, 18 dp corners, min 48 dp); Joined: the same pill disabled
  (`accent_dim` fill, `muted` text).
- Listen: stays a `CheckBox` for its checked semantics, drawn as a Matrix scope chip (no box: `chip` pill unchecked,
  `accent` pill with `on_accent` text checked, 18 dp corners, min 48 dp).

### Members page

- Header: back, the net path as title, divider.
- Rows: min 56 dp, divider between; a 40 dp round initials avatar (as Matrix's `RoomAdapter` draws one, from the
  callsign, on `chip`), the callsign 15 sp monospace. A talker: the name in `accent` and `ic_mic` at the row's end;
  the "talking" string and its contentDescription unchanged. Empty state: 15 sp `muted`, 18 dp padding.

### Settings page

- Header: back, "Settings", divider.
- Tabs (Devices, TX/RX, Server): Matrix scope chips in a row, chosen = `accent` pill with `on_accent` text, others
  `chip`; min 48 dp; equal widths; check that the Finnish labels fit.
- Each switchable option becomes a settings row: title (15 sp `text`) over its hint as summary (13 sp `muted`), the
  control at the end, min 56 dp, 1 dp `line` between groups. The control is a platform `Switch` with
  `showText=false` and its own XML shape drawables for a round thumb and pill track (`accent` on, `muted` on `chip`
  off), since tinting alone leaves Holo's square thumb; no library. [builder's call] The existing title and hint strings are reused.
- Devices tab: the chosen device as a row (name, connected or not as summary); Scan as an accent pill; Forget as
  a danger text button; each other device a row with Use as an accent text button. Scan status 13 sp `muted`.
- VOX sensitivity: the label row with Default as an accent text button, the SeekBar tinted `accent` over `track`.

### Strings, manual, locks

- Removed strings: `back`, `pick_mark`, `group_open`, `group_folded` (if they only served as glyphs), `settings`
  (if it only labelled the text button; it becomes the icon's contentDescription instead). Each removal in both
  locales. Any new string lands in both.
- `docs/user_manual/usermanual.typ`: update wording that names the old controls (the Settings button becomes the
  gear, "Back" the arrow, the listen box a Listen chip). The screenshots `v1`–`v7` are retaken by the owner on a
  device after merge-ready builds; the PR says they are stale until then.
- `gradle/class-surface-app.txt`: rewrite with `writeClassSurface` and review (Switch, ImageButton, tint and
  GradientDrawable references are expected additions).

### Layout files

`pane.xml` is at lint's TooManyViews limit (79 of 80; warnings are errors, no baselines). Each page moves to its own
layout (`pane_main.xml`, `pane_nets.xml`, `pane_members.xml`, `pane_settings.xml`) pulled into `pane.xml` with
`<include>`, keeping every view id, so `VoicePane`'s `findViewById` wiring and page switching stay as they are. If the
settings page alone passes the limit, each tab's section gets its own include too. This is not approach B: nothing
is swapped or re-inflated. [builder's call]

## Left to the builder

- Exact drawable file names and how styles are split, as long as the token names above are used.
- Whether the initials avatar and chip drawables are XML shapes or `GradientDrawable` in code.
- Small spacing adjustments so two lines below the PTT card still fit an SM-A356B half-height pane at font scale 1.0.

## Work setup

On branch `feat/matrix-look` in the worktree `../atak-kotlin-opendefence-voiceplugin-matrix-look`, from `main` at
9a27e4c, so the uncommitted refusal work on `main`'s checkout stays untouched. The two meet in `pane.xml` (the status
line's `maxLines`) and the strings; whichever lands second rebases.
