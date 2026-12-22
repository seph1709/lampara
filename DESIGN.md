# Design

The Lampara console (`spikes/android-harness/.../UbuntuActivity.java`). Mode: Operate. Look:
quiet and neutral, a developer tool without a brand colour (the "Quiet dark" direction of the
Lampara UI directions canvas): zinc greys, cards one step lighter than the ground, the primary
button in the ink colour, plain type. Dark by default; light in Settings (Appearance, Dark
theme), which recreates the screen while the sessions run on.

## Identity

- The name is written `Lampara`, system sans medium, as plain text.
- Systems are named in words, never by logos. The launcher and notification icons keep the
  lamp (`ic_launcher_foreground.xml`, `ic_notification.xml`).

## Tokens (`Theme.java`, set by `Theme.apply(light)` before the screen is built)

| Token | Dark | Light | Use |
|---|---|---|---|
| GROUND | `#0F0F10` | `#FFFFFF` | terminal and Home background, bars |
| RAISED | `#18181B` | `#F4F4F5` | cards, menus, dialogs, the keys' row |
| KEY | `#27272A` | `#E4E4E7` | keycaps, secondary buttons, the shown session's chip |
| HAIRLINE | `#27272A` | `#E4E4E7` | dividers |
| HAIRLINE_STRONG | `#3F3F46` | `#D4D4D8` | panel borders, the dashed Add a system |
| INK | `#EDEDEF` | `#18181B` | labels, icons; the primary button's fill (ACCENT_FILL) |
| OUTPUT | `#D4D4D8` | `#27272A` | program output |
| DIM | `#A1A1AA` | `#52525B` | details, cwd, headings (4.5:1 or more) |
| RUNNING_TEXT / _FILL | `#4ADE80` on `#14281C` | `#15803D` on `#DCFCE7` | the Running pill |
| CODE_FAILED_TEXT | `#FCA5A5` | `#B91C1C` | destructive actions |
| CODE_SYSTEM | `#93C5FD` | `#2563EB` | links, Lampara's own lines, selection handles |

Green means running; red means failed or destructive. Don't use them for decoration.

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
sessions run on). Under a 56dp bar (`Lampara`, and the sliders button for Settings and more):

1. **The system in use** as a large card (14dp radius): its name (20sp), whether it runs, its
   sessions and size, a Running pill; while it runs, the last two lines its terminal printed;
   Open terminal (primary) and Desktop. A tap on its name opens its actions (back up, remove).
2. **One card of rows** (60dp each): every other system (Start, or Open while it runs; a tap on
   the row opens its actions), Docker in each system that has it (opens that system's
   terminal), and any install in progress (Show).
3. **Add a system** at the foot: a dashed 52dp button opening the list of systems to install
   (each in a session of its own while the others run on) and Restore from a backup.

Home's menu holds only the app's own actions (Sessions, Phone storage, Settings, Exit): a
command typed from Home would go to a terminal nobody sees.

## Structure

The top bar (52dp) holds Back (to Home), the system's name over the current directory, New
session (+) and More (the menu). Below it, in order:

1. a hairline;
2. the session chips (40dp, `1 · bash`, `2 · npm`), once there are two or more: a tap shows
   one, a long press lists them;
3. the output, which fills the rest of the screen;
4. the extra keys: two rows of eight keycaps.

The menu shows only what works now: no command rows unless the shell runs, no session rows
while the system is missing or installing.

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
- **Top bar:** the directory comes from OSC 7; a running command (OSC 133) names its chip.
- **Extra keys** (44dp keycaps, 6dp radius, on RAISED): `esc tab shift ctrl alt / | -`
  over `← ↓ ↑ → home end del ~`, lowercase monospace. Shift, Ctrl and Alt stay armed for the
  next key, filled in INK while armed; the arrows and del repeat while held.

## Scrolling

- A drag reads back through scrollback (5000 lines). In full-screen programs it sends arrow
  keys, or wheel events when the program asked for the mouse.
- Reading back shows the jump button: a 48dp outlined square with an arrow-to-baseline.
- New output returns to the newest line unless a finger is on the screen. There's a grace
  after lifting so a fling isn't cut short (up to 1.5 s).
- A two-finger drag scrolls 4× as far.
- Long press offers Copy screen and Paste (bracketed when the program asked for it).

## Icons

Drawn paths on a 24-unit grid with a 2dp round-capped stroke (`Icons.java`). No glyphs or
emoji stand in for icons.

## Verification

`ConsoleTest` renders the key states to `app/build/console-shots/` (Robolectric native
graphics, 393×852dp xxhdpi) and checks the marker parser, including a marker split across
reads. `build-apk.sh` gates the APK on lint and these tests.
