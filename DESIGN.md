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

## Terminal

The console is a real terminal (ADR-0014): bash runs on a pseudo-terminal, drawn by an
xterm-compatible emulator.

- **Grid:** system monospace, 13sp by default, pinch to change. Default text is OUTPUT on
  GROUND.
- **Palette:**
  - The 16 ANSI colours are tuned to the code colours: red is CODE_FAILED, yellow is
    CODE_RUNNING, white is OUTPUT, and bright white is INK.
  - 256-colour and 24-bit colours are drawn as given.
- **Cursor:** a solid INK block with its character in GROUND.
- **Top bar:** the five-block code strip shows the last command's state from the shell's
  OSC 133 marks: a yellow block travels while it runs, white means done, red means failed. The
  directory comes from OSC 7. The pulse stops when the system animator scale is 0.
- **Extra keys** (48dp): ESC, CTRL and ALT (armed for the next key and shown in
  CODE_RUNNING while armed), TAB, drawn arrows, the shell symbols, HOME, END, PGUP and PGDN.
  Named keys use the wide caps; symbols use mono.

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
