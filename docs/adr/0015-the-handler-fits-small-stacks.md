# ADR-0015: The SIGSYS handler fits small stacks

Date: 2026-11-28. Status: accepted.

## Context

The handler runs on whatever stack the trapping thread is on. glibc's `posix_spawn`, used by
make and many build tools, runs the child with CLONE_VM|CLONE_VFORK on a private stack of
32 KiB plus room for argv. That child's `execve` traps, so the handler runs on that small stack.

The exec path needed about 36 KiB, while natively 8 KiB is plenty: 4 KiB path buffers on the
stack, copied as they were passed between functions, and a dispatch function whose frame held
every inlined handler's buffers. make's recipes died with SIGSEGV, found by the package
campaign's C/C++ build case.

## Decision

- **Exec scratch in its mapping.** The exec path keeps its paths and the new argv in the private
  mapping it already made for argv (`ExecScratch`), filled in place (`PathBuf::load_guest`,
  `clear`).
- **Exec bypasses dispatch.** `on_sigsys` routes exec before `dispatch`, and `dispatch`, exec
  and `shebang` are `#[inline(never)]`, so the exec path doesn't carry other handlers' frames.
- **Leftover mappings are freed.** A CLONE_VM child's successful exec leaves its mapping in the
  parent's address space, as the argv block always did. Mappings are recorded, and later
  execs free those older than a second, long after the kernel copied the arguments.
- **The path walker splices in place.** It splices symlink targets into the remaining path
  instead of using a second path buffer; its frame drops from 13.6 KiB to about 9 KiB.

## Consequences

Measured with `spikes/regress/spawn_stack.c` (a CLONE_VM|CLONE_VFORK child that execs on a
stack of the given size), release build:

| Route | Before | After |
|---|---|---|
| Fast (openat2) | 36 KiB | under 5 KiB, the size of musl's spawn stack |
| Fallback (kernels before 5.6, e.g. the phone's 5.4) | 36 KiB | 16 KiB |

- glibc's 32 KiB spawn stack fits with margin.
- The desktop suite checks exec on a 32 KiB spawn stack in all three modes (the debug build
  needs 24 KiB on the fallback route).
- make builds C and C++ under the phone-like filter.
