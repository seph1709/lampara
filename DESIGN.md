# Design

The Lampara console (`spikes/android-harness/.../UbuntuActivity.java`). Mode: Operate. Look:
a modern developer tool lit by a lamp: neutral surfaces, subtle borders, one accent (the
lamp's amber), plain type. Light by default; dark in Settings (Appearance, Dark theme), which
recreates the screen while the sessions run on.

## Brand

- **Mark:** an oil lamp seen from the side, its flame the one warm light on a dark body
  (`res/drawable/ic_launcher_foreground.xml`, `lamp_mark.xml`, `ic_notification.xml`; the
  launcher background is the lamp's night, `#191714`). The name is written `lampara`,
  lowercase, system sans medium.
- **Distributions** are shown by their own marks in their own colours (`Brand.java`,
  `res/drawable/logo_*.xml` from the Simple Icons collection, BlackArch's and Chimera's from
  their sites), never recoloured: on a pale wash of their colour (light theme) or a light
  badge (dark theme); marks too light for those (Parrot, BlackArch) sit on the lamp's night.
  Path data keeps every number and arc flag separated (Android's parser needs it).

## Tokens (`Theme.java`, set by `Theme.apply(light)` before the screen is built)

| Token | Light | Dark | Use |
|---|---|---|---|
| GROUND | `#FFFFFF` | `#12110F` | terminal background |
| SURFACE | `#F6F7F9` | `#1A1815` | top bar, Home, extra keys, system bars |
| RAISED | `#FFFFFF` | `#23201C` | menus, dialogs, Home's cards |
| HAIRLINE | `#DEE1E6` | `#2F2B26` | dividers |
| HAIRLINE_STRONG | `#C4C9D0` | `#48423A` | panel borders, outlined buttons |
| INK | `#1F2328` | `#EEE8DF` | commands, labels, icons |
| OUTPUT | `#24292F` | `#D3CCC1` | program output |
| DIM | `#616972` | `#9A9287` | details, cwd, headings (4.5:1 or more) |
| CODE_RUNNING | `#0969DA` | `#4C9BFF` | running |
| CODE_OK | `#1A7F37` | `#3FB950` | done, exit 0 |
| CODE_FAILED | `#CF222E` | `#F85149` | failed, destructive actions |
| CODE_SYSTEM | `#F5A524` | `#F5A524` | the lamp: Lampara's accent (its messages, primary buttons, selection, the armed key); as text `#9A5800` on light |

Each code colour means one thing everywhere. Don't use them for decoration.

## Type

- The system sans for the interface: the wordmark (15sp medium), panel titles (16sp medium),
  rows (15sp, details 12.5sp), group headings (12sp medium, DIM). Plain case, no tracking.
- JetBrains Mono (bundled in `assets/fonts`, OFL) for everything a terminal shows and for the
  extra keys: made for code, with distinct 0/O and 1/l/I.

## Panels (`Sheet.java`)

Menus and dialogs are one component: a raised panel with a 1px border, 10dp radius and a
soft shadow. The menu drops from its button (288dp wide); everything else is a dialog centred
over a light scrim. They appear and go at once: no slide, no fade. Rows are 48dp touch
targets; groups are set off by a divider and a small heading.

## Home (`HomeView.java`)

The app opens on Home, which lies over the console; Back from a terminal returns to it (the
sessions run on). Under a 56dp bar (the lamp mark, `lampara`, the menu):

1. **Your systems:** a card per installed system: its mark on a 44dp tile, its name, whether it
   runs (a blue dot, its sessions) and its size; Open terminal (or Start) in amber, Desktop, and
   more (back up, remove).
2. **Docker**, where a system has it: a night card that opens that system's terminal.
3. **Add a system:** a grid of four per row, each a mark and a short name; a tap installs it in
   a session of its own while the others run on.
4. Restore a system from a backup.

## Structure

The top bar (56dp) holds Back (to Home), the system's mark on a 28dp tile, its name, the
current directory (with the code strip) and the menu. Below it,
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
