# ADR-0001: Our own ELF loader, mapping guests into anonymous memory

- Status: accepted (M0 spike 1 confirms it on desktop Linux; on-device confirmation pending)
- Date: 2026-11-28

## Context

Apps targeting API 29+ may not `execve` files in their data folder, and may not create
executable mappings backed by those files (SELinux denies `execute` on `app_data_file`). The
Ubuntu rootfs is downloaded at run time and must live in the data folder. Executables shipped
in the APK's native library folder (extracted on install) may be executed.

## Decision

Ship one executable, `libgloader.so`, in the APK. It reads a guest ELF with ordinary reads,
copies its `PT_LOAD` segments into anonymous memory at their addresses, sets final page
protections, builds the initial stack (argv, envp, auxv) as the kernel would, and jumps to the
entry point.

Copying instead of mapping also makes segment alignment irrelevant, so binaries linked for
4 KB pages run on 16 KB-page devices; pages shared by two segments get the union of their
protections.

## Consequences

- Guest code pages are private copies: no page-cache sharing between processes running the
  same binary. Memory cost is measured in M4; a later optimization may use `memfd` mappings
  where the platform allows them.
- Every guest `execve` must re-enter the loader (the guest runtime's job).
- `/proc/self/exe` points at the loader, not the guest; programs that re-execute themselves
  (busybox applets) need the runtime's `/proc` handling. Found in spike 1.
- Dynamic programs (`PT_INTERP`) need the runtime to translate the interpreter path and to
  serve `ld.so`'s executable library mappings from anonymous memory (spike 2).
