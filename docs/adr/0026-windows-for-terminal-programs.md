# ADR-0026: Windows for the terminal's programs

Date: 2026-12-18. Status: accepted.

## Context

Developers run browsers from the terminal: Playwright, Selenium and Puppeteer scripts, and
Chromium or Firefox themselves. Headless runs worked. A headed run failed with "Missing X server
or $DISPLAY": the terminal had no display. The only display was the desktop (ADR-0022), and the
desktop needs XFCE installed and opened first. A window opened from the terminal should come
up on the phone's screen the way it does on a computer, with no flags or setup, and the user
should be able to minimize it, maximize it, bring it back or close it.

Chromium 140 and later choose Wayland by themselves in a Wayland session (`XDG_SESSION_TYPE`
is `wayland`, `WAYLAND_DISPLAY` is set). Playwright's and Selenium's Chromium are Chrome for
Testing builds, which are current. Firefox (121 and later) and GTK do the same. Lampara's
display server is already a Wayland compositor, so no X server is needed for these programs.

## Decision

- **The display for every terminal.** The terminal's environment has
  `WAYLAND_DISPLAY=/tmp/.lampara-display/wayland-0`, `XDG_SESSION_TYPE=wayland` and
  `ELECTRON_OZONE_PLATFORM_HINT=auto` (Electron before 38). `/etc/profile.d/lampara-display.sh`
  sets the same values in login shells (ssh, `su -`) when no display is set. The app starts
  the display server with the first shell (`Display.serveIdle`). Until a program connects, the
  server is only a socket and a waiting thread. A desktop already open in another system keeps
  the server. Headless programs never connect, so they run as before.
- **The screen opens by itself.** While the terminal is on screen, it checks twice a second
  for a window that is on screen and that the user has not seen yet. When there is one, it opens
  the window screen (`DisplayActivity`). The screen closes when no window is left on it.
- **Window states in the compositor** (`display.c`). Every toplevel has an id that is never
  reused. A toplevel is either **maximized** (it fills the output, the default) or
  **restored** (three quarters of the output, centred). It can also be **minimized**: hidden,
  but still running. Only the top window that is not minimized is shown. Popups are placed
  relative to where their window is. The program's own requests (`set_minimized`,
  `set_maximized`, `unset_maximized`, `set_fullscreen`) change the same states. So Selenium's
  `minimize_window()` and `maximize_window()`, and the program's own title bar buttons, work.
  A new window always opens maximized: Chromium asks to be "not maximized" before its first
  frame, and that request is ignored.
- **Buttons.** The window screen's corner has these buttons: the windows (a list to bring one
  back), the keyboard, minimize, maximize or restore, and close. Close asks the program to
  close its window (`xdg_toplevel.close`). On the desktop's own window it is "Close the
  desktop", as before. The terminal's menu shows "Windows" while any are open.
- **Automation.** The control channel (`/tmp/.lampara-display/control`, Control.java) gains
  `windows` and `window ID show|minimize|maximize|restore|close`. `lampara-ctl`
  (`/.lampara/bin`) sends one command and prints the answer:
  `lampara-ctl windows` prints one window a line (`ID FLAGS TITLE`; the FLAGS are `s` on
  screen, `h` minimized, `m` maximized). The browsers' own automation (CDP, WebDriver) is
  untouched.

## Addendum (2026-12-22): control without the screen

Agents drive these windows while the phone is locked or another app is in front.

- **Windows stay in the background** unless "Show programs' windows when they open" is on
  (Settings). The menu's "Windows" opens them.
- **`shot [ID]` draws the window in the compositor** (`ld_capture`), minimized or with no screen.
  It used to capture the phone's screen, which needed the window screen open and the user's
  permission. Windows drawn into hardware buffers still need that.
- **A command is answered once it is done** (`ld_sync`), or with an error. `lampara-ctl` gives up
  after `LAMPARA_TIMEOUT` seconds (30) with exit code 3.

## Addendum (2026-12-22): a normal browser, and a hand's input

A browser an agent drives should be the browser a person would use: started plainly, with the
phone's own fonts, time zone and connection, and moved by a pointer that travels.

- **`lampara-ctl --natural COMMAND`** (or `LAMPARA_NATURAL=1`) taps, moves, drags, scrolls, holds
  keys and types as a hand does (`Hand.java`). The default stays immediate: scripts and games rely
  on it. Natural typing takes about 0.15 s a character, and other commands wait for it.
- **`lampara-browser open`** starts the installed browser with no automation in it; `lampara-ctl`
  drives it from outside through the display server. `lampara-browser check` opens a local page
  that lists what websites see and what to fix, with the result in the window's title.
- **`lampara-browser chrome`** installs Google Chrome from Google (arm64 and x86_64). Playwright's
  Chromium is a "for testing" build and names itself Chromium to websites.
- **`lampara-browser setup`** installs fonts and tzdata. Without tzdata `TZ` is an offset, and
  Chromium guesses a city from it: Asia/Singapore on a phone in Manila.
- **`lampara-browser camoucat`** installs Camoucat, for Playwright scripts. It is optional and not
  part of the APK.
- **`lampara-ctl ask MESSAGE`** hands a step to the person at the phone: signing in, a code, a
  website's check for humans. A notification opens the window, a bar over it says what to do, and
  the script goes on after Done (`Handoff.java`).
- **What `--natural` is not:** a way past behaviour checks. Cloudflare's Precursor judges a whole
  session and names curves with added noise as a sign of bots. It is for pages that react to
  movement; where a site checks for a human, `ask` for one.
- **Not included:** solving CAPTCHAs, and signing requests as a bot (Web Bot Auth). Cloudflare asks
  that signing keys stay on servers the operator runs, so a key does not belong in the app.
- **Checked** on desktop Linux in the test harness, not on a phone: Chromium 161 opened this way
  passed deviceandbrowserinfo.com and BrowserScan's bot tests. bot.sannysoft.com flagged only the
  missing WebGL, and CreepJS gave 0% headless, 0% stealth and 50% "like headless".
- **Cloudflare's Turnstile Troubleshooter** (debug.challenges.cloudflare.com) passed on the same PC
  with Chrome 159 and with Playwright's Chromium 161, both opened by `lampara-browser open`.
- **Still open:** no GPU for browsers (ADR-0022). Chromium reports no WebGL and Firefox llvmpipe,
  which sites can see.

## Addendum (2026-12-22): fingers on a program's window

Found on a phone: a browser a script had opened was small, and one finger could only tap.

- **A script cannot make a window small.** `unset_maximized` counts only within a second of a press
  (the program's own title bar) or on a window that is already restored. Setting a window's size over
  CDP or WebDriver used to leave it at three quarters of the screen. Lampara's button and
  `lampara-ctl window ID restore` still do that.
- **One finger scrolls, two pinch to zoom**, a long press is a right click, and moving after a long
  press drags. The desktop's own window keeps its drags.
- Both are sent as a touchpad's (`wl_pointer` finger scrolling, `zwp_pointer_gestures_v1`), not as
  `wl_touch`: browsers go on reporting no touch screen, as on a computer.
- **Checked** with Chromium 161 in the test harness: scrolling, gliding on, zooming in and out.
  Playwright's Firefox took no input at all there, before this change too, so it is not checked.

## Consequences

- Checked on desktop Linux with the compositor in the test harness (`spikes/display/headless.c`,
  new commands `list` and `window ID ACTION`). Playwright 1.66's Chromium 161 opened a window
  with no flags. Minimize, show, restore and maximize worked from the harness, and through CDP
  `Browser.setWindowBounds` (the call Selenium makes). Clicks landed on the restored and the
  maximized window. A `<select>` dropdown opened under its box on the restored window. Close
  closed the page. Headless Chromium ran with no window. Playwright's Firefox opened, minimized
  and came back.
- Chromium's own title bar shows only its close button, because GTK's default layout is
  `menu:close`. Lampara's buttons provide minimize and maximize.
- Not covered: X11-only programs (Chromium before 140, Java Swing, Tk) still need a display
  of their own, such as the desktop (`DISPLAY=:1` while it runs). Chromium's sandbox cannot run
  on Android (ADR-0018): Playwright turns it off by itself, but Selenium and Puppeteer with
  Chrome still need `--no-sandbox`.
- One display server per app: the terminals' windows and the desktop share it, and closing
  the desktop closes the terminals' windows too. The server starts again when the terminal
  comes back.
