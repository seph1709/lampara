# Design

The Lampara console (`spikes/android-harness/.../UbuntuActivity.java`). Mode: Operate. Look:
a modern developer tool (VS Code, Warp): neutral surfaces, subtle borders, one accent, plain
type. Light by default; dark in Settings (Appearance, Dark theme), which recreates the screen
while the sessions run on.

## Tokens (`Theme.java`, set by `Theme.apply(light)` before the screen is built)

| Token | Light | Dark | Use |
|---|---|---|---|
| GROUND | `#FFFFFF` | `#111214` | terminal background |
| SURFACE | `#F6F7F9` | `#18191C` | top bar, extra keys, system bars |
| RAISED | `#FFFFFF` | `#202125` | menus and dialogs |
| HAIRLINE | `#DEE1E6` | `#2E3035` | dividers |
| HAIRLINE_STRONG | `#C4C9D0` | `#484B52` | panel borders, floating controls |
| INK | `#1F2328` | `#E6E8EB` | commands, labels, icons |
| OUTPUT | `#24292F` | `#CCCFD4` | program output |
| DIM | `#616972` | `#8E949D` | details, cwd, headings (4.5:1 or more) |
| CODE_RUNNING | `#D4A72C` | `#E3B341` | running |
| CODE_OK | `#1A7F37` | `#3FB950` | done, exit 0 |
| CODE_FAILED | `#CF222E` | `#F85149` | failed, destructive actions |
| CODE_SYSTEM | `#0969DA` | `#388BFD` | the accent: Lampara's messages, selection, switches |

Each code colour means one thing everywhere. Don't use them for decoration.

## Type

- The system sans for the interface: the wordmark (15sp medium), panel titles (16sp medium),
  rows (15sp, details 12.5sp), group headings (12sp medium, DIM). Plain case, no tracking.
- System monospace for everything a terminal shows and for the extra keys.

## Panels (`Sheet.java`)

Menus and dialogs are one component: a raised panel with a 1px border, 10dp radius and a
soft shadow. The menu drops from its button (288dp wide); everything else is a dialog centred
over a light scrim. They appear and go at once: no slide, no fade. Rows are 48dp touch
targets; groups are set off by a divider and a small heading.

## Structure

The top bar (56dp) holds the Lampara wordmark, the current directory and the menu. Below it,
in order:

1. a hairline;
2. the output, which fills the rest of the screen;
3. a hairline;
4. the input row (`#` prompt, field, send);
5. a hairline;
6. the extra keys (48dp): `^C`, history ↑↓, cursor ←→ and the symbols.

All actions other than typing live in the one menu.

## Terminal

The console is a real terminal (ADR-0014): bash runs on a pseudo-terminal, drawn by an
xterm-compatible emulator.

- **Grid:** system monospace, 13sp by default, pinch to change. Default text is OUTPUT on
  GROUND.
- **Palette:**
  - The 16 ANSI colours come from the theme (`Theme.ANSI`): GitHub's light and dark
    terminal palettes, each readable on its own ground.
  - 256-colour and 24-bit colours are drawn as given.
- **Cursor:** a solid INK block with its character in GROUND.
- **Top bar:** the five-block code strip shows the last command's state from the shell's
  OSC 133 marks: a yellow block travels while it runs, green means done, red means failed. The
  directory comes from OSC 7. The pulse stops when the system animator scale is 0.
- **Extra keys** (two 44dp rows): Esc, Ctrl and Alt (armed for the next key and filled in
  the accent while armed), Tab, drawn arrows, the shell symbols, Home, End, PgUp and PgDn,
  all in monospace.

## Scrolling

- A drag reads back through scrollback (5000 lines). In full-screen programs it sends arrow
  keys, or wheel events when the program asked for the mouse.
- Reading back shows the jump button: a 48dp outlined square with an arrow-to-baseline.
- New output returns to the newest line unless a finger is on the screen. There's a grace
  after lifting so a fling isn't cut short (up to 1.5 s).
- A two-finger drag scrolls 4× as far.
- Long press offers Copy screen and Paste (bracketed when the program asked for it).

## Icons

Drawn paths on a 24-unit grid with a 1.5dp square-capped stroke (`Icons.java`). No glyphs or
emoji stand in for icons.

## Verification

`ConsoleTest` renders the key states to `app/build/console-shots/` (Robolectric native
graphics, 393×852dp xxhdpi) and checks the marker parser, including a marker split across
reads. `build-apk.sh` gates the APK on lint and these tests.
