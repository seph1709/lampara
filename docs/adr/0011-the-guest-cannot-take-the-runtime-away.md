# ADR-0011: The guest cannot take the runtime's resources away, and sees itself, not the loader

Date: 2026-11-28. Status: accepted.

## Context

The runtime lives inside every guest process and depends on a few resources there: the
`SIGSYS` signal (it carries every trapped syscall), the rootfs directory descriptor, and the
loader's own identity. Ubuntu programs, written for a normal Linux, change these freely. Phone
reports showed two failures of this kind:

- `ps -e | grep -q bash` was killed with "Bad system call". procps blocks every signal in its
  `SIGPIPE` handler, SIGSYS included, so its next trapped syscall had a blocked SIGSYS and the
  kernel killed it.
- `apt install python3` failed in `py3compile` with `[Errno 9] Bad file descriptor:
  '/usr/bin/dpkg'`. Python's `subprocess` closes every descriptor from 3 up before it runs a
  program, which took away the rootfs descriptor, so the runtime could not find `dpkg`.

A sweep for the same pattern found more:

- `ulimit -n 256` made every later program fail to start.
- Every process was named `libgloader.so`, which broke `pgrep`, `pidof`, `killall` and `top`.
- `/proc/N/cmdline` began with the loader's options.
- `/proc/self/cwd` and `/proc/self/fd/N` showed Android paths.

## Decision

1. **SIGSYS stays deliverable.** `rt_sigprocmask` already removed SIGSYS from new masks; now
   `rt_sigaction` removes it from a handler's `sa_mask` too.
2. **The root descriptor is fixed at 900 and guarded.**
   - Every process parks it at exactly 900, so the filter can guard that number.
   - `close`, `dup2` and `dup3` trap only when their fd argument is 900 (a BPF argument
     check), so ordinary closes stay free. Those calls answer `EBADF`, as if the descriptor
     were not open.
   - `close_range` always traps (it's rare) and is split around 900.
   - A soft `RLIMIT_NOFILE` at or below 900 is raised just for the `dup3` and then put back.
     A hard limit that low makes 900 impossible, so the descriptor goes as high as the limit
     allows, unguarded.
3. **The guest sees its own program.**
   - The loader sets the process name (`PR_SET_NAME`) to the guest program.
   - `/proc/<pid>/cmdline` is shimmed without the loader's arguments. The shim also matches
     relative opens from `/proc`, which is how procps reads it.
   - `readlink` on `/proc/...` links strips the rootfs prefix, and answers `exe` for a loader
     process with its guest program.

## Known gap

Masks passed to `ppoll`, `pselect6`, `epoll_pwait(2)` and `rt_sigsuspend` aren't filtered.
For a kill, such a mask would have to block SIGSYS *and* a signal handler would have to make a
trapped syscall during the wait.

Filtering them would mean running the blocking call inside the SIGSYS handler, where a guest
signal handler would nest inside the runtime's. That trade isn't worth it until a real program
needs it.

## Consequences

- Each case has a desktop regression check (`spikes/desktop-tests.sh`), and each new check fails
  on the previous runtime.
- On-device versions of the checks are in `diagnose.sh`.
- Python `subprocess`, `closefrom`, low `ulimit -n`, `ps`, `pidof`, `pgrep -f` and `lsof`-style
  `/proc` readers work.

## Addendum: platform refusals inside the handler (same day)

Trapping `close_range` (decision 2) meant the runtime re-issued it from inside its SIGSYS
handler. On a phone whose kernel (5.4) predates `close_range`, Android's filter refused it
there. With SIGSYS blocked in the handler, the kernel killed the process:
python3-minimal's postinst died with "Bad system call" (exit 159).

Probing calls one at a time (ADR-0006) only covers the ones someone thought of. So the handler
now runs with SIGSYS deliverable (`SA_NODEFER`, SIGSYS not in its mask). A platform refusal of
any call the handler issues enters the handler again, and the nested entry answers ENOSYS.

The runtime's own calls come from the trampoline, which our filter allows, so a nested entry is
always a platform trap. The handler also ignores SIGSYS signals that aren't seccomp traps
(`kill`).

The desktop "device" profile (`android_like.c`) now refuses `close_range` as that phone does.
The new checks run in all three modes, so this failure reproduces on the desktop.

## Addendum: what Claude Code's installer exposed (same day)

Running Claude Code's installer under the runtime surfaced two more gaps:

- **`openat2` is stricter than `openat`.** The fast path forwarded the guest's flags to
  `openat2`, which rejects what `openat` ignores: unknown bits, and anything beside
  `O_CLOEXEC`, `O_DIRECTORY` and `O_NOFOLLOW` with `O_PATH`. Bun opens files with
  `O_PATH | O_LARGEFILE`, so each such open failed with EINVAL. The flags are now reduced as
  `openat` would reduce them (`path::openat_flags`).
- **Ownership.** Every file is really owned by the app's uid, while the guest believes it is
  root, so its own files looked like a stranger's. Claude Code refused `/tmp/claude-0`, and
  `git` ("dubious ownership") and `ssh` ("bad owner") make the same check. Stat results
  (`newfstatat`, `statx`, and `fstat`, which is now trapped) show the app's ids as the
  guest's filesystem ids (`identity::view_owner`). Measured cost of trapping `fstat`:
  0.24 µs → 1.48 µs per call. Reading 3,000 files was within noise (39–42 ms vs 41–43 ms).

Still open:

- `claude install` exits early under the runtime, and the cause isn't found. The binary runs
  (`--version`, `update`, `-p`), so placing it in `~/.local/bin` by hand works.
- Each program is copied into anonymous memory at start, so a 400 MB Bun binary is fully
  resident (about 390 MB RSS, against 142 MB natively). Mapping non-executable segments from
  the file would make them demand-paged.
