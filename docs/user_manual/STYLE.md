# Manual style

How OpenDefence plugin manuals read and look, so that the family's manuals match. English, British spelling
(favourite, armoured, licence, enrol, colour). The README in this folder covers the file, the build and the
screenshots' privacy rules.

## Structure

1. **Overview**, always first. The first sentence is `OpenDefence <Plugin> (OD <Plugin>) ...` and says what it does
   in one line. Then a short list of what it offers, how to open it (the toolbar icon), and, when it needs something,
   a `Before you start:` list.
2. **Getting started**: sign-in, setup, role, first-time permissions.
3. **Feature sections**, in the order a user meets them.
4. **Settings**: the ATAK Settings page, then any settings in the pane.
5. **Privacy**, optional: what is stored and how to remove it.
6. **Messages**, always last when the plugin shows messages: a two-column table with no header row, the message as it
   appears on screen (no quotes, no bold) and what to do. One lead line before the table if needed. It replaces
   "Troubleshooting"; a problem that is not a message goes in the first column as a short plain description.

The cover title is the short name, `OD <Plugin>` (`plugin-name` in `usermanual.typ`); the title page shows it as
"OpenDefence" over "<Plugin>".

## Headings

- `=` section and `==` subheadings in Title Case, as in the TAK.gov plugin manuals: "Getting Started", "A New
  Route". Small words stay lower case (a, and, of, the, to, in, on, for). An on-screen label keeps its own case.
- One `=` per section. A slide that continues a section starts with its `==` or with text, never a repeated `=`.

## Words

| Use                                                                                 | Not                                            |
| ----------------------------------------------------------------------------------- | ---------------------------------------------- |
| OD <Plugin> in prose                                                                | the plugin's code name                         |
| OpenDefence <Plugin>                                                                | anywhere but the overview's first sentence     |
| tap, hold, swipe, drag                                                              | click, press (except a hardware button: press) |
| the pane                                                                            | the panel, the window, the drop-down           |
| ATAK's toolbar                                                                      | the action bar                                 |
| radial menu                                                                         | context menu, ring                             |
| the device                                                                          | this phone (ATAK also runs on tablets)         |
| your administrator                                                                  | the maintainer                                 |
| _User manual_: opens this guide.                                                    | opens this manual                              |
| TAK server                                                                          | Tak server, TAK Server                         |
| _Settings → Tool Preferences → Specific Tool Preferences → OD <Plugin> Preferences_ | other separators, such as ›                    |

- Bold marks only words on screen: buttons, menu items, setting names, tabs. Messages in the Messages table are not
  bold. Code style only for paths, feed names and typed values (`0600`).
- Numbered lists for steps the user takes in order, bullets for options.
- Address the user as "you". Present tense, short sentences, no "simply", "just" or "please".
- Units with a space (500 m, 1 GB, 30 km/h); times in 24 h as typed (`0600`).
- No organisation or service names, server names, URLs, usernames or internal hosts. One invented callsign throughout
  text and screenshots.

## Screenshots

- From a real device in portrait, cropped to the part that matters (the pane, a sheet, the bottom bar), without the
  status bar unless it matters.
- No captions: each shot sits beside its text, and the text says what it shows.
- PNG for the UI, JPG only for map-heavy shots. Keep at least about half of the slide's width for the text.
- Keep a shot's file name once it is committed: a new name loses its history.
