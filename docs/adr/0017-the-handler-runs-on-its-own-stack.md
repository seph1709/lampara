# ADR-0017: The SIGSYS handler runs on its own stack

Date: 2026-11-28. Status: accepted. Supersedes the stack limits of ADR-0015 for everything
but exec's fallback.

## Context

The handler ran on whatever stack the trapping thread was using. Go broke in two ways:

- **Goroutine stacks.** They're a few KiB, and Go expects signals to use the alternate
  signal stack it gives every thread. An `open` in the handler needs ~25 KiB, and more on the
  component-walk route. It overran neighbouring memory, and `go run` hung or crashed in the
  GC.
- **vfork children.** os/exec starts children with vfork on the **parent goroutine's** stack.
  The kernel pushed the SIGSYS frame itself (1–3 KiB of saved registers) below it, corrupting
  the parent before any handler code ran.

## Decision

- **The kernel's frame.** The handler is installed with SA_ONSTACK, so the kernel puts its
  frame on the thread's alternate signal stack when the thread has one (Go, Rust and others
  set one).
- **A per-thread handler stack.** `on_sigsys` switches at once to the thread's own handler
  stack (`stacks.rs`, `lampara_on_stack` in arch.rs): 256 KiB of address space from a pool of
  64 slots keyed by thread id, with a guard below. Pages are used only as touched, about
  30 KiB for the deepest release-build path.
- **Nested traps.** A trap that is already on the handler stack (a platform refusal inside the
  handler) stays where it is.
- **Exec.** A successful execve never returns to release its slot, so exec unmarks it right
  before the call.
- **Reuse.** A slot is reused only when its thread or process no longer exists (`/proc/<tid>`).
  That covers CLONE_VM children, which share the pool's memory.

## Consequences

- `go run` of an HTTPS client works under the phone-like filter, three runs out of three.
- `spikes/regress/small_stack.c` (path calls from an 8 KiB coroutine stack with a guard page)
  passes in all three modes. It segfaults on the previous runtime.
- The handler's stack use no longer depends on the program's stack. The exec-path trimming in
  ADR-0015 still keeps CLONE_VM children cheap.

## Addendum (same day): nested traps and the alternate stack

With SA_ONSTACK the kernel puts the trap's frame on the thread's alternate stack. A nested trap
inside the handler (a call Android refuses, such as close_range on kernel 5.4) found the
thread off that stack, since it was on the handler's own, and put its frame at the top of the
alternate stack again, over the first. Returning then looped forever: Claude Code hung under the
phone profile.

While on its own stack, the handler now disables the thread's alternate stack, and restores it
before returning. That costs one `sigaltstack` call per trap, or three when the thread has an
alternate stack. `spikes/regress/altstack_nested.c` runs in all three modes and in diagnose; the
previous runtime hangs in device mode.
