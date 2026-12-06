# ADR-0025: A game controller for games

Date: 2026-12-06. Status: accepted.

## Context

Games with gamepad support (SDL's GameController, engines' joystick code, later Wine) read a
Linux input device: `/dev/input/eventN`, `struct input_event` records, and `ioctl` requests
for what the device has (EVIOCGBIT, EVIOCGABS, EVIOCGNAME, EVIOCGID). Android gives apps no
input devices and no uinput, so no real device can be made. The controls a gamer has are the
on-screen controller and Bluetooth gamepads, both seen by the app.

Faking the device inside each game's libraries (a preloaded SDL shim) would miss games that
bring their own SDL, x86 games under a translator, and Wine. The runtime already sees every
system call of every Linux program (ADR-0004), whatever its architecture or libraries.

## Decision

The runtime gives Linux programs one input device, **`/dev/input/event200`**
(`crates/loader/src/runtime/gamepad.rs`):

- **open:** a Unix socket connected to the display server's `gamepad` socket, next to its
  Wayland socket (`/tmp/.lampara-display/gamepad`). Without a display server: ENOENT.
- The descriptor is moved into its own range (824..832), like emulated netlink sockets. The
  filter traps `ioctl` on that range only (a condition `RangeOrRange`: terminal requests on
  any descriptor, or any request on a gamepad's); type 'E' requests are answered by the
  runtime, others (FIONREAD, FIONBIO) are the socket's.
- **read, poll, close** are the kernel's own on the socket: **nothing traps per event**; the
  game reads input as cheaply as from a real device.
- **stat, access:** a character device (13:264), answered from /dev/null with the number set.
- The device is an **Xbox 360 pad** (USB 045e:028e, version 0x0114, the codes of Linux's xpad
  driver: BTN_A..BTN_THUMBR, ABS_X/Y/RX/RY sticks, ABS_Z/RZ triggers 0..255, the hat). Every
  game and SDL's controller database know this layout; SDL maps it with no configuration.

The display server (`display.c`) listens on `gamepad`, keeps every connection (SDL opens the
device once to look at it and once to use it), and writes each report (events up to a
SYN_REPORT) to all of them, non-blocking, without SIGPIPE; a reader that stopped reading
misses reports rather than stalling the server. The app sends events through `Display.pad`.

SDL finds the device through `SDL_JOYSTICK_DEVICE=/dev/input/event200` (sulo-run sets it).

## Consequences

- Native, box64 and FEX games and (later) Wine see the same device; nothing per game.
- Per game, lampara's controls are the gamepad's or keyboard and mouse (sulo-games `controls`),
  so a game never gets both at once.
- One controller for now (one device); a second player would be event201.
- Tested on the desktop (spikes/regress/gamepad.c in desktop-tests.sh: stat, open, every
  request SDL makes, reads; and SDL2 itself under the runtime: found, mapped as "X360
  Controller", buttons and sticks received, still attached after its rescans).
