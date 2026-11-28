# Design

The Lampara console (`spikes/android-harness/.../UbuntuActivity.java`). Mode: Operate. Look:
"catalog sleeve" (seed `fab0842b9905b82b`): every command is a numbered catalog entry whose
state is read from a strip of coded colour blocks.

## Tokens (`Theme.java`)

| Token | Value | Use |
|---|---|---|
| GROUND | `#090909` | screen, status and navigation bars |
| SURFACE | `#111111` | extra-keys row, floating jump button |
| HAIRLINE | white 18% | dividers between bar, output, input, keys |
| HAIRLINE_STRONG | white 43% | outline of floating controls |
| INK | `#F2F2F2` | commands, input, icons |
| OUTPUT | `#CECECE` | program output (one step quieter than what was typed) |
| DIM | `#8C8C8C` | entry numbers, cwd, exit line, hints (6.4:1 on ground) |
| CODE_IDLE | `#404040` | unlit strip blocks |
| CODE_RUNNING | `#E8C21B` | running |
| CODE_OK | INK | done, exit 0 |
| CODE_FAILED | `#DE4030` | failed, non-zero exit line |
| CODE_SYSTEM | `#3462D6` | Lampara's own messages; selection highlight |

Each code colour means one thing everywhere. Don't use them for decoration.

## Type

- Archivo variable (bundled, SIL OFL), `wdth 125, wght 380`, tracked +0.22em caps: the
  wordmark and the entry numbers only.
- System monospace for everything a terminal shows: output 13sp, input 15sp.

## Structure

The top bar (56dp) holds the LAMPARA wordmark, the current directory and the menu. Below it,
in order:

1. a hairline;
2. the output, which fills the rest of the screen;
3. a hairline;
4. the input row (`#` prompt, field, send);
5. a hairline;
6. the extra keys (48dp): `^C`, history ↑↓, cursor ←→ and the symbols.

All actions other than typing live in the one menu.

## Entries

`[strip]   001   command`, then the output, then `exit N · T s` (DIM; red when N ≠ 0).

The strip has five 6dp blocks:

- **Running:** a yellow block travels the strip every 140 ms. This is the signature move. When
  the system animator scale is 0, it doesn't move.
- **Done:** the first block is white.
- **Failed:** the first block is red.
- **System:** the first block is blue, and the label reads LAMPARA.

bash reports each command's status and directory with a marker after each command
(`assets/bashrc`: `RS status US cwd RS`); the app never shows the marker.

## Scrolling

- Output follows the newest line by default.
- Scrolling up with a finger pauses following and shows the jump button: a 48dp square,
  outlined, with a drawn arrow-to-baseline. Tapping it or reaching the bottom resumes following,
  and so does running a command.
- While nothing prints, earlier output stays put to be read.
- New output returns to the newest line unless a finger is on the screen. Holding the screen
  keeps the text still while a command prints. There's a 600 ms grace after lifting so a fling
  isn't cut short.
- A two-finger drag scrolls 4× as far.
- A queued follow re-checks at run time, so a scroll-up always wins.

## Icons

Drawn paths on a 24-unit grid with a 1.5dp square-capped stroke (`Icons.java`). No glyphs or
emoji stand in for icons.

## Verification

`ConsoleTest` renders the key states to `app/build/console-shots/` (Robolectric native
graphics, 393×852dp xxhdpi) and checks the marker parser, including a marker split across
reads. `build-apk.sh` gates the APK on lint and these tests.
