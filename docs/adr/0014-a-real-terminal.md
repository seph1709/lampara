# ADR-0014: The console is a real terminal

Date: 2026-11-28. Status: accepted. Replaces the pipe console (M1).

## Context

The console fed bash through pipes and drew its output as text. That ruled out everything
that needs a terminal:

- full-screen programs: vim, nano, less, htop, top, tmux, the interactive Claude Code;
- Ctrl-C delivered by the terminal, job control and line editing (history, Tab completion);
- programs that check `isatty`, for colour or for progress output.

## Decision

- **Pseudo-terminal.** `cpp/pty.c` (JNI, `liblampara_pty.so`, built per ABI by
  `build-apk.sh`) opens `/dev/ptmx` and starts the loader running bash on the slave side as a
  session leader with a controlling terminal. Resizes go to the program by `TIOCSWINSZ`
  (SIGWINCH).
- **Emulator.** `TerminalEmulator` is pure Java and xterm-compatible:
  - UTF-8 with wide and combining characters;
  - cursor movement and addressing, erase, insert/delete of characters and lines, scroll
    regions;
  - the alternate screen, SGR with 16/256/24-bit colour, DEC line drawing, tab stops, autowrap
    with pending wrap, origin mode, application cursor keys, bracketed paste;
  - answers to device status, attribute, mode and colour queries;
  - OSC 0/2 (title), OSC 7 (directory) and OSC 133 (command marks).
- **View.** `TerminalView` draws the grid in Lampara's palette and translates keys, including
  the CTRL and ALT extra keys. Drags read scrollback, or send arrow or wheel events in
  full-screen programs; new output follows unless a finger holds the screen. Pinch zooms;
  long press copies or pastes.
- **Shell integration.** `assets/bashrc` emits OSC 133;C, OSC 133;D;status and OSC 7, from
  which the top bar's code strip and directory are drawn. Ubuntu's own prompt is kept.

## Verification

- **Differential tests.** vim, less, nano, top, htop, bash and a colour/Unicode/cursor script
  were recorded on a real pty under the loader (`spikes/terminal/record.py`). tmux replayed
  the same bytes for reference screens (`reference.sh`, with tmux itself running under
  Lampara). `TerminalEmulatorTest` requires the same screen for all of them, with input split
  at arbitrary points.
- **Native path on the desktop.** `pty.c` compiled for Linux and driven from Java runs the
  real loader and bash. Checked: tty, TERM and size; Ctrl-C (status 130); Tab completion;
  history; resize to 30x100; the OSC marks; the exit status.
- **Renders** of the recorded programs (`ConsoleTest`, `build/console-shots/`).

## Found on the way

`tmux` refused its own client ("access not allowed"): `SO_PEERCRED` showed the app's real uid
to a server that believed it was root. `getsockopt(SO_PEERCRED)` now traps by argument and
reports peers with the guest's identity. That also covers D-Bus, PostgreSQL peer
authentication and screen (handler `peer_credentials`).
