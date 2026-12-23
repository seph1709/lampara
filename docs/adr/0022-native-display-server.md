# ADR-0022: A native display server for Linux desktops

Date: 2026-11-29. Status: accepted.

## Context

Users want graphical Linux programs and whole desktops, not only a terminal. The usual way on
Android is a VNC server inside Linux viewed by a separate VNC app: it adds an encoder, a
network hop and a second app. Termux:X11 instead embeds a full X.Org server in an Android app.
An X11 server is large, decades of extensions that GTK and Qt each depend on differently.

## Decision

Lampara has its own display server: a **Wayland compositor** in the app's process
(`app/src/main/cpp/display/display.c`, plain C, libc only), listening inside the distribution
at `/tmp/.lampara-display/wayland-0`. The runtime already translates Unix socket paths on
`bind`/`connect`, so programs reach it as a local socket.

- **Protocol:** opcodes and argument signatures come from the official XML through a
  generator (`spikes/display/gen.py` → `protocol.h`), so the wire format can't drift by hand.
  Implemented: `wl_compositor`, `wl_subcompositor`, `wl_shm`, `wl_output`, `wl_seat` (pointer,
  keyboard), `wl_data_device_manager` (accepted, no clipboard yet), `xdg_wm_base`,
  `wp_viewporter`, `zxdg_output_manager_v1`.
- **Pixels:** clients share their buffers (`wl_shm`); the server composes them straight into
  the Android Surface's buffer (`ANativeWindow`, RGBA). The buffer is the desktop's own
  resolution and the system scales it to the screen in hardware.
- **Windows:** a kiosk, as a phone screen wants. The focused window fills the output, its
  popups and subsurfaces are composed over it. (ADR-0026 adds minimized and restored windows,
  for the terminal's programs.)
- **Desktops:** X11 desktops run on **rootful Xwayland** (`assets/desktop.sh`): one Wayland
  window holding the whole X screen, inside which XFCE manages its own windows. Xwayland runs
  with `-shm` (Android gives Linux programs no GPU). Only Xwayland sees `WAYLAND_DISPLAY`; the
  desktop's programs are X11 clients of it.
- **Input:** touch as a touch screen (tap clicks, drag drags, long press right-clicks, two
  fingers scroll); mouse and hardware keyboard as on a computer; the on-screen keyboard as key
  presses on the US layout that the server's XKB keymap (`assets/keymap.xkb`) describes.
  A surface takes the pointer only inside its input region (`wl_surface.set_input_region`).
  Firefox needs this: it draws its page in a subsurface with an empty input region, and while
  the server ignored regions, every tap went to that subsurface and Firefox dropped it.

The runtime gained one piece: `sendmsg` with `SCM_CREDENTIALS` is sent with the app's real ids
(GLib's D-Bus sends the guest's, root, which the kernel refuses). XFCE could not reach its
settings without it.

Found on the first phone: the desktop stayed black. Android's app filter has no `accept` on any
architecture (bionic implements it with `accept4`), glibc's X servers call it, and Xwayland
retried the refused accept a million times in six seconds. The runtime now answers `accept`
with `accept4(…, 0)` (legacy.rs). The desktop's Android-like filter
(`spikes/platform-filter/android_like.c`) is now Android's real allowlist, generated from
bionic's own lists (`gen_allowlist.py`). The hand-picked one it replaced let `accept` through,
so every desktop test had passed. Under the real list, a full XFCE session's refused calls are
all translated (`poll`, `dup2`, `accept`, ...), or fall back by design (`rseq`, `openat2`, ...).
SysV shared memory (`shmget`) falls back too: X programs draw without MIT-SHM, which is slower.

## Consequences

- Native Wayland programs (foot, GTK and Qt with Wayland backends) and full X11 desktops run
  without a VNC hop or a second app. Checked on the desktop through the runtime under the
  Android-like filter: foot draws and takes typing; XFCE's panel, desktop, menus and clicks
  work (`spikes/display/headless.c` is the same server drawing into memory).
- Graphics are drawn by the CPU (no GPU acceleration): office programs, browsers and IDEs are
  fine; 3D and heavy video aren't.
- Not yet: clipboard between Android and Linux, cursor images (a touch screen needs none), the
  `sync` mode of subsurfaces (treated as desync), damage tracking (each frame is redrawn whole).
