# ADR-0018: Where Android differs from the desktop, and emulation side effects

Date: 2026-11-29. Status: accepted (living list).

Two patterns have hidden most bugs:

1. **Emulation side effects.** The runtime emulates what Android refuses, and the main effect is
   right while a side effect programs check is wrong: the link count of a copied hard link,
   the owner of files, the saved signal mask, `/proc/self/exe` through symlinks.
2. **The desktop is not Android.** `/dev`, `/proc` and `/sys` pass through to the real
   system, and their contents differ. A desktop test can pass for the wrong reason.

## Closed

| What | Fix |
|---|---|
| `/dev/shm` is absent on Android (POSIX shared memory and semaphores: Python multiprocessing, Chromium) | `/dev/shm` is Ubuntu's own (`rootfs/dev/shm`, 1777, created by the app) |
| Copied hard links had 1 link (lock files: groupadd, useradd) | link counts remembered (ADR-0009 addendum) |
| Files looked owned by a stranger | ownership view (ADR-0011 addendum) |
| Root's permission override | emulated for app-owned files (ADR-0013) |
| Signal masks lost on sigreturn | the saved mask is edited |
| `/proc/self/exe` unresolved | resolved like the kernel's |
| Set-user-ID programs ran as their caller (sudo by a normal user: "no new privileges") | a setuid program's exec gets effective and saved uid 0 (every setuid file Ubuntu ships is root's) |
| Ownership looked like the viewer's group (sudo: "owned by gid 1000, should be 0") | a root viewer sees the app's files as root:root |
| Ports below 1024 refused (nginx on 80, sshd on 22) | a refused bind moves to port + 8000 with a notice; a TCP connect to such a local port with no listener goes to the moved port |

## To confirm on a phone (diagnose.sh probes them)

- **Network interface listing** (Node `os.networkInterfaces()`, `ip addr`, psutil): Android
  11+ restricts netlink for apps. Probed with Ubuntu's glibc busybox `ip -o addr`.
- **`/proc/net/*`** (netstat, ifconfig), reported as INFO.
- **ICMP ping**, reported as INFO.

## Android limits (not emulated; workarounds)

- **Ports below 1024.** Apps can't bind them. Lampara moves them up by 8000 (80 → 8080,
  443 → 8443, 22 → 8022). Clients outside Ubuntu, such as the phone's browser, use the moved
  port.
- **Namespaces and containers.** Unprivileged user namespaces are disabled: no Docker
  daemon, bubblewrap, or Chromium sandbox. Chromium-based tools need `--no-sandbox`.
- **`/dev/log`.** There is no syslog socket, and `logger` prints "send message failed"
  (harmless).

## The app in the background

Android freezes the processes of background apps (cached app freezer) and, from Android 12,
kills child processes beyond a limit (phantom process killer). A long `apt`/`npm install` or
build stopped when the user switched apps, and downloads broke ("Software caused connection
abort"). `SessionService` is a foreground service (special use: terminal), with an ongoing
notification and a partial wake lock, started with the shell. It keeps the app's processes
running. It also holds a Wi-Fi lock, and the app asks once to be left out of Android's battery
limits. Terminal output is applied by a timer when the screen gives no frames, so a program that
asks the terminal something is answered while the phone is locked.

Not covered by an app:

- **The phantom process limit on Android 12–13.** Turned off with
  `adb shell device_config put activity_manager max_phantom_processes 2147483647`. On Android
  14+, Developer options has "Disable child process restrictions".
- **Vendor battery managers** (Huawei, Xiaomi, Samsung). Allow Lampara to run in the
  background in the phone's battery settings.

## Known side effects still open

- **Shared content.** A copied hard link doesn't share later writes with its original
  (`rsync -H` and backup tools).
- **Bypass routes.** The two in ADR-0016: `/proc/self/{root,cwd,fd}/...` and path-addressed
  unix datagrams.
