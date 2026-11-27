# Voice pane in the Matrix look: implementation plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or
> superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Restyle the voice pane's four pages to OD Matrix's look, without changing what the pane does.

**Architecture:** Approach A of the spec. The colours, icons, shapes and styles are copied from Matrix into
`app/src/main/res`. `pane.xml` is split into one included layout per page, with every view id kept. The rows that
`VoicePane` builds in code are restyled in place. Pure helpers (dot colours, initials, avatar fill) stay in
`PaneState.kt`, where the JVM tests reach them.

**Tech Stack:** Kotlin, Android XML views, the ATAK plugin pane, JUnit 4 and kotlin-test. No new dependencies.

**Spec:** `docs/superpowers/specs/2026-11-27-matrix-look-design.md`. Read it first: it holds every token value,
size and per-page rule this plan refers to.

**Reference plugin:** `../atak-kotlin-opendefence-matrix-plugin`. Copy from its `app/src/main/res` and
`RoomAdapter.kt:143-167` by value. They are our own files, so they need no licence header.

## Global Constraints

- **Work tree:** branch `feat/matrix-look` in `../atak-kotlin-opendefence-voiceplugin-matrix-look`. Never touch the
  main checkout, which holds the owner's uncommitted work.
- **Gradle flags:** add `--gradle-user-home .gradle-home --no-daemon` to every Gradle run (agent sandbox).
- **Commits:** subjects of 50 characters or fewer, Conventional Commit types, and **no Claude co-author or "Generated
  with" lines** (owner's rule).
- **No new dependencies:** no Material components and no AndroidX widgets. Use platform views only.
- **Lint and warnings:** Android Lint runs with `warningsAsErrors`, and there are no baselines. The only allowed
  `tools:ignore` is the existing `Overdraw`; do not add `TooManyViews`.
- **Strings:** every string a user sees is in both `values/strings.xml` and `values-fi/strings.xml`. A removed string
  is removed from both.
- **Colours:** no `od_*` colour remains once Task 1 is done. Colours come from resources, never from hex values in
  Kotlin, apart from the avatar fills Matrix itself keeps in code.
- **Callbacks:** `object :` callbacks, never SAM lambdas, in listeners.
- **Code-line budget:** the owner accepts some growth. Record the count before Task 1 and after Task 7 with the
  command in AGENTS.md, Commands (it is 10,524 at 9a27e4c).
- **PTT:** the PTT keeps its 96 dp row, outside any ScrollView, and `PttFace`'s states and labels stay as they are.
- **Local gate:** `./gradlew --gradle-user-home .gradle-home --no-daemon check :app:assembleCivDebug
:app:assembleCivRelease`, which builds the 5.8 line from this checkout. The 5.6 and 5.7 gates need their SDKs, so
  the owner runs them before the PR.

## Review Focus

1. **Finnish at large font scale.** The labels of the Finnish tabs, Join/Liity, Leave/Poistu, Listen and the
   settings rows must fit at font scale 1.3 without clipping. Expect ellipsis or wrapping, never overlap. Task 6
   checks this in the layout preview with locale `fi` and font scale 1.3.
2. **TalkBack.** Every icon-only `ImageButton` (back, gear, chevrons) has a contentDescription. The Listen chip still
   announces itself as a checkbox with its state, and a talker is still announced with `talking_desc`.
3. **A PTT hold that drifts.** No view added under the PTT card takes the gesture. The fault strip's button sits
   below the card, inside the scroll, as today.
4. **Long net paths and callsigns.** The net name is ellipsized at the start. Member and net rows ellipsize at the
   end and keep the 48 dp Join and Listen targets whole.
5. **The disabled PTT and Joined pill.** Their text stays readable at 4.5:1 or better. Use `muted` on `field` and on
   `accent_dim`; Task 1 checks the contrast numbers.

---

### Task 1: Tokens, icons and shapes

**Files:**

- Modify: `app/src/main/res/values/colors.xml`, `app/src/main/res/values/styles.xml`,
  `app/src/main/res/color/od_text_states.xml` (rename it `text_states.xml`), every `app/src/main/res/drawable/od_*.xml`
- Create: `drawable/ic_back.xml`, `ic_close.xml`, `ic_settings.xml` and `ic_mic.xml`, copied from Matrix unchanged.
  Also create `drawable/ic_chevron_end.xml`, a `<rotate>` of `ic_back` by 180°. The fold chevrons rotate the same
  drawable by ±90° the same way: `ic_chevron_down.xml` and `ic_chevron_up.xml`.
- Modify: `app/src/main/kotlin/fi/opendefence/atak/voice/PaneState.kt:14-20` (`colorOf`) and every `R.color.od_*` in
  `VoicePane.kt`
- Test: `app/src/test/kotlin/fi/opendefence/atak/voice/PaneStateTest.kt`

**Interfaces:**

- Produces:
  - Colour names (spec, Tokens): `pane`, `line`, `text`, `muted`, `accent`, `accent_dim`, `on_accent`, `danger`,
    `danger_fill`, `danger_text`, `warn_fill`, `warn_text`, `warn_button`, `field`, `chip`, `track`, `ok`, `tx`.
  - New styles, added beside the old ones. `OdSection`, `OdText` and `OdDim` are restyled in place. `OdButton`,
    `OdAction`, `OdBack` and `OdTitle` stay until the task that stops using them deletes them; lint's
    UnusedResources catches any left over:
    - `OdIconButton`: 48×48, transparent background.
    - `OdHeaderTitle`: 17 sp `text`, single line, accessibility heading.
    - `OdSection`: 12 sp `muted`, all caps, letterSpacing 0.08, heading.
    - `OdText`: 15 sp `text`.
    - `OdDim`: 13 sp `muted`.
    - `OdTextButton`: transparent, `accent` text, minHeight 48 dp.
    - `OdDangerButton`: transparent, `danger` text, minHeight 48 dp.
    - `OdPill`: `od_pill_bg`, which is `accent` with 18 dp corners and `accent_dim` when disabled; text
      `on_accent`, or `muted` when disabled; minHeight 48 dp.
    - `OdChip`: `od_chip_bg`, a selector over `state_checked` and `state_selected` between `chip` and `accent`;
      18 dp corners; text from a colour selector, `text` or `on_accent`; no button drawable; minHeight 48 dp.
  - Drawables:
    - `od_card_bg`: `field`, 1 dp `line` stroke, 14 dp corners.
    - The PTT faces, as the spec's Main page section gives them, keeping their file names so `PttFace` is untouched:
      - `od_ptt_bg`: rest, held and disabled.
      - `od_button_tx_bg`: on air.
      - `od_ptt_warn_bg`: time limit.
      - `od_ptt_denied_bg`: denied.
    - `od_strip_danger`: a `danger_fill` rectangle.
    - `od_switch_thumb` and `od_switch_track`: the spec's Settings page section.

- [ ] **Step 1: Record the code-line count** with the command in AGENTS.md. Write the number down for the PR.
- [ ] **Step 2: Write the failing test** in `PaneStateTest`:

```kotlin
@Test fun `dot colours come from the Matrix palette`() {
    assertEquals(R.color.ok, colorOf(Dot.OK))
    assertEquals(R.color.warn_button, colorOf(Dot.BUSY))
    assertEquals(R.color.danger, colorOf(Dot.BAD))
    assertEquals(R.color.muted, colorOf(Dot.OFF))
}
```

- [ ] **Step 3: Run it and check that it fails.** Run `./gradlew --gradle-user-home .gradle-home --no-daemon
:app:testCivDebugUnitTest --tests '*PaneStateTest*'`. Expected: FAIL to compile, with `R.color.ok` unresolved.
- [ ] **Step 4: Write the resources and remap the Kotlin.**
  - Write the colours, styles and drawables above. Remap every `R.color.od_*`:
    - `od_bg` becomes `on_accent`, the dark text on the time-limit fill.
    - `od_err` becomes `danger`, `od_warn` becomes `warn_button`, `od_text_dim` becomes `muted`, and `od_text`
      becomes `text`.
  - Check contrast with any WCAG calculator: `muted` on `field`, `muted` on `accent_dim`, `text` on `tx`, and
    `on_accent` on `warn_button` must each be 4.5:1 or better. If a pair fails, darken the fill, not the text, and
    note it in the commit body.
- [ ] **Step 5: Run the tests and lint.** Run `./gradlew --gradle-user-home .gradle-home --no-daemon
:app:testCivDebugUnitTest :app:lintCivDebug`. Expected: PASS, with no lint warnings. Delete any old drawable or
      colour that is no longer used.
- [ ] **Step 6: Commit** with the message `feat(pane): take Matrix's palette and icons`.

### Task 2: One layout per page

**Files:**

- Create: `app/src/main/res/layout/pane_main.xml`, `pane_nets.xml`, `pane_members.xml`, `pane_settings.xml`
- Modify: `app/src/main/res/layout/pane.xml`. It becomes the FrameLayout with four `<include>`s, each carrying the
  page's id (`page_main`, `page_nets`, `page_members`, `page_settings`). The main page's include starts visible and
  the others start `gone`.

**Interfaces:**

- Produces: the same view ids as today. `VoicePane.kt` does not change in this task.

- [ ] **Step 1: Move each page's subtree** into its file unchanged. Each file starts with its own root, the
      `<LinearLayout>` that is the page today. Keep the XVoice provenance comment in `pane.xml`, and add a one-line
      `Derived from` note to each new file, since each carries part of the derived layout.
- [ ] **Step 2: Build and lint.** Run `./gradlew --gradle-user-home .gradle-home --no-daemon :app:lintCivDebug
:app:assembleCivDebug`. Expected: PASS. TooManyViews no longer counts across the pages.
- [ ] **Step 3: Commit** with the message `refactor(pane): one layout per page`.

### Task 3: Main page

**Files:**

- Modify: `app/src/main/res/layout/pane_main.xml`, `VoicePane.kt` (wiring of `R.id.settings`, the fault row, and
  the PTT text colour), `values/strings.xml` and `values-fi/strings.xml`

**Interfaces:**

- Consumes: Task 1's styles and drawables.
- Produces: the `R.id.settings` view becomes an `ImageButton`. Its click wiring stays.

- [ ] **Step 1: Restyle the header.**
  - The header is "OD Voice" (`@string/brand`) at 18 sp `text`, then `R.id.settings` as an `OdIconButton` with
    `ic_settings`, then a 1 dp `line` divider.
  - The gear's contentDescription is a new string `settings_desc`: "Settings" / "Asetukset". The `settings` string
    ("⚙ Settings") goes from both locales.
  - The side padding is 18 dp.
- [ ] **Step 2: Restyle the status line.** It keeps its 10 dp dot, with the text in `OdDim`.
- [ ] **Step 3: Restyle the PTT card.**
  - `od_card_bg`.
  - The NET label is 12 sp `accent`, all caps.
  - `net_name` is 17 sp `text`, monospace, ellipsized at the start.
  - An `ImageView` with `ic_chevron_end` (`importantForAccessibility="no"`) replaces the `pick_mark` TextView, and
    `pick_mark` goes from `values/`.
  - `members` uses a `chip` fill with 14 dp corners. Add an `od_members_bg` drawable for it.
  - The 96 dp row and its 0.18/0.82 weights stay.
- [ ] **Step 4: Make the fault row Matrix's danger strip.** It gets `od_strip_danger`, min 44 dp and 12 dp padding.
      `fault_text` is in `danger_text`. `allow_microphone` is an `OdTextButton`. The row stays inside the ScrollView.
- [ ] **Step 5: Set the PTT text colour in `VoicePane.showPtt`.**
  - Dark text is `R.color.on_accent`; otherwise it is `R.color.text_states`, renamed in Task 1.
  - The disabled state uses `muted`, through `text_states`.
- [ ] **Step 6: Build and lint.** Run `./gradlew --gradle-user-home .gradle-home --no-daemon :app:lintCivDebug
:app:assembleCivDebug :app:testCivDebugUnitTest`. Expected: PASS.
- [ ] **Step 7: Commit** with the message `feat(pane): the main page in the Matrix look`.

### Task 4: Nets page

**Files:**

- Modify: `app/src/main/res/layout/pane_nets.xml`, `VoicePane.kt` (`drawNets`, `foldHeading`, `joinButton`,
  `listenToggle`, `showCurrent`, `leaveOrUndo` at :445-600), and the strings in both locales

**Interfaces:**

- Consumes: Task 1's `OdIconButton`, `OdHeaderTitle`, `OdSection`, `OdPill`, `OdChip`, `OdDangerButton`,
  `OdTextButton` and `ic_chevron_*`.

- [ ] **Step 1: The three sub-page headers.**
  - `nets_back`, `members_back` and `settings_back` each become an `ImageButton` in `OdIconButton`, with `ic_back`
    and contentDescription `@string/back_desc`.
  - Then the title in `OdHeaderTitle`, and a 1 dp `line` divider under the header.
  - The `back` string and the `OdBack` style go.
  - Tasks 5 and 6 assume these headers are done.
- [ ] **Step 2: Current-net card.**
  - `net_current_row` keeps `od_card_bg`.
  - Leave is `OdDangerButton`. Undo is `OdTextButton`, swapped in code where `showCurrent` now sets
    `od_button_bg` or `od_button_leave_bg`: set the text colour and background from the two styles' values.
- [ ] **Step 3: Restyle the net rows** in `drawNets`.
  - Rows are at least 56 dp, with a 1 dp `line` view after each row.
  - The name is in `OdText`, monospace, with `ellipsize=END` and one line. The "no access" variant is in `muted`.
- [ ] **Step 4: Restyle the fold headings** in `foldHeading`.
  - The background is flat with `selectableItemBackground`, and the row is at least 56 dp.
  - The name is 15 sp bold, and the summary is in `OdDim`.
  - An `ImageView` with `ic_chevron_up` when open or `ic_chevron_down` when folded replaces the `group_open` and
    `group_folded` text. Remove those two strings. Keep `group_open_desc` and `group_folded_desc`.
- [ ] **Step 5: Restyle Join and Listen.**
  - `joinButton` is `Button(context, null, 0, R.style.OdPill)`. Joined is the same pill disabled.
  - `listenToggle` is `CheckBox(context, null, 0, R.style.OdChip)` with `buttonDrawable = null`. It keeps its
    contentDescription and checked state.
- [ ] **Step 6: Build, lint and test.** Run `./gradlew --gradle-user-home .gradle-home --no-daemon :app:lintCivDebug
:app:assembleCivDebug :app:testCivDebugUnitTest`. Expected: PASS. `NetRowTest` is unchanged.
- [ ] **Step 7: Commit** with the message `feat(pane): the nets page in the Matrix look`.

### Task 5: Members page

**Files:**

- Modify: `app/src/main/res/layout/pane_members.xml`, `VoicePane.kt` (`renderMembers` at :603-628), and
  `PaneState.kt`
- Create: `app/src/main/res/layout/member_row.xml`: a 40 dp avatar TextView, the callsign, and `ic_mic` set to gone.
- Test: `app/src/test/kotlin/fi/opendefence/atak/voice/PaneStateTest.kt`

**Interfaces:**

- Produces, in `PaneState.kt`:
  - `internal fun initials(callsign: String): String`, as Matrix's `initials`.
  - `internal fun avatarFill(key: String): Long`, which picks from `AVATARS`, copied from Matrix's `RoomAdapter.kt:144`
    by value, using `Math.floorMod(key.hashCode(), AVATARS.size)`.

- [ ] **Step 1: Write the failing tests:**

```kotlin
@Test fun `initials take the first two letters or digits, upper-cased`() {
    assertEquals("AL", initials("alpha-1"))
    assertEquals("R2", initials("r2"))
    assertEquals("", initials("--"))
}

@Test fun `a member keeps one avatar fill`() {
    assertEquals(avatarFill("BRAVO"), avatarFill("BRAVO"))
    assertTrue(avatarFill("BRAVO") in listOf(0xFF2C4D55, 0xFF3C4130, 0xFF3A2D4A, 0xFF4A3A2A, 0xFF2D3F5C, 0xFF4A2D36))
}
```

- [ ] **Step 2: Run them and check that they fail.** Run `./gradlew --gradle-user-home .gradle-home --no-daemon
:app:testCivDebugUnitTest --tests '*PaneStateTest*'`. Expected: FAIL to compile, with `initials` unresolved.
- [ ] **Step 3: Implement `initials` and `avatarFill`.** Then rebuild `renderMembers` on `member_row.xml`, inflated
      with `PluginLayoutInflater`:
  - The avatar background is an oval `GradientDrawable` filled with `avatarFill(callsign)`, and its text is
    `initials(callsign)` in `text` at 13 sp.
  - A talker's callsign is in `accent`, and `ic_mic` is visible with `importantForAccessibility="no"`. The row's
    contentDescription is `talking_desc` as today.
  - The rows are at least 56 dp, with a `line` divider between them.
  - The empty state is 15 sp `muted` with 18 dp padding.
- [ ] **Step 4: Run the tests, lint and build.** Run `./gradlew --gradle-user-home .gradle-home --no-daemon
:app:testCivDebugUnitTest :app:lintCivDebug :app:assembleCivDebug`. Expected: PASS.
- [ ] **Step 5: Commit** with the message `feat(pane): the members page in the Matrix look`.

### Task 6: Settings page

**Files:**

- Modify: `app/src/main/res/layout/pane_settings.xml`, and `VoicePane.kt` (`showTab` at :480-494, `renderDevices`
  at :631-658, and the `CheckBox` fields at :113-130)
- Create, only if lint's view count needs them: `pane_settings_devices.xml`, `pane_settings_txrx.xml` and
  `pane_settings_server.xml`, as includes that keep the `section_*` ids.

**Interfaces:**

- Consumes: `OdChip`, `OdPill`, `OdDangerButton`, `OdTextButton`, `od_switch_thumb` and `od_switch_track`.
- Produces: `voice_on`, `power_saving`, `ptt_tones`, `volume_key_ptt`, `headset_ptt` and `vox` become `Switch`
  views. A `Switch` is a `CompoundButton`, so the fields in `VoicePane` change type from `CheckBox` to
  `CompoundButton`, and `isChecked` and `onClick` work as before.

- [ ] **Step 1: Header and tabs.**
  - `tab_devices`, `tab_txrx` and `tab_server` use the `OdChip` style, all the same width.
  - `showTab` sets `isSelected = on` and stops setting backgrounds and colours. Delete `od_tab_active_bg` and
    `od_button_bg` if they are now unused.
- [ ] **Step 2: Settings rows.** Each setting becomes a horizontal row, at least 56 dp tall:
  - A vertical pair: the title in `OdText` from the existing label string, over the summary in `OdDim` from the
    existing `*_hint` string.
  - The `Switch` at the row's end, with the old view's id, `showText=false`, `od_switch_thumb` and
    `od_switch_track`. Its contentDescription is the title string.
  - Groups are divided by `line`.
- [ ] **Step 3: Devices tab.**
  - `ptt_device` becomes the title of a row.
  - `ptt_scan` is `OdPill`, `ptt_forget` is `OdDangerButton`, and Use in `renderDevices` is `OdTextButton`.
  - Rows are at least 56 dp, with `line` dividers.
- [ ] **Step 4: VOX sensitivity.** `vox_default` is `OdTextButton`. The SeekBar gets `progressTint=@color/accent`,
      `progressBackgroundTint=@color/track` and `thumbTint=@color/accent`.
- [ ] **Step 5: Check Finnish at font scale 1.3** (Review Focus 1) in Android Studio's layout preview, with locale
      `fi` and font scale 1.3, for `pane_settings*.xml` and `pane_nets.xml`. A clipped label gets `maxLines="2"`; text
      that overlaps another view is a failure.
- [ ] **Step 6: Build, lint and test.** Run `./gradlew --gradle-user-home .gradle-home --no-daemon :app:lintCivDebug
:app:assembleCivDebug :app:testCivDebugUnitTest`. Expected: PASS.
- [ ] **Step 7: Commit** with the message `feat(pane): the settings page in the Matrix look`.

### Task 7: Manual, locks, gate and version

**Files:**

- Modify: `docs/user_manual/usermanual.typ`, `gradle/class-surface-app.txt`, and the version files through
  `bump-my-version`

- [ ] **Step 1: Update the manual's wording.**
  - The "Settings" button becomes the gear (⚙) at the top right.
  - "Back" becomes the arrow at the top left.
  - The listen box becomes a "Listen" chip ("Kuuntele").
  - Search for `Settings →`, `Back`, `Listen` and `▾` in `usermanual.typ`, and edit only those sentences.
  - The screenshots stay as they are, and the PR says which ones are stale (`v1`–`v7`).
- [ ] **Step 2: Rewrite the surface lock.** Run `./gradlew --gradle-user-home .gradle-home --no-daemon
writeClassSurface`, then review `git diff gradle/class-surface-app.txt`. Expect only view, drawable and tint
      additions (Switch, CompoundButton, ImageButton, GradientDrawable, ColorStateList). Anything else is a stop: report
      it, do not commit it.
- [ ] **Step 3: Run the full gate for 5.8.** Run `./gradlew --gradle-user-home .gradle-home --no-daemon check
:app:assembleCivDebug :app:assembleCivRelease`, then `aapt2 dump permissions
app/build/outputs/apk/civ/debug/*.apk | grep -q permission.INTERNET; echo $?`. Expected: BUILD SUCCESSFUL and
      `1`. `prek run --all-files` passes.
- [ ] **Step 4: Check the product-name rule and the tripwire.** Run both `git grep` commands from AGENTS.md. Both
      print nothing.
- [ ] **Step 5: Record the code-line count again** for the PR, next to Task 1's.
- [ ] **Step 6: Commit** with the message `docs: the manual follows the Matrix look`, together with the surface
      lock.
- [ ] **Step 7: Bump the version.** Run `bump-my-version bump minor`; it commits by itself.
