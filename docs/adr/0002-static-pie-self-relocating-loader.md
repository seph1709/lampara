# ADR-0002: The loader is a freestanding static PIE that relocates itself

- Status: accepted
- Date: 2026-11-28

## Context

The loader runs before any guest code and must not depend on Android's bionic or its dynamic
linker (it would then share the process with a second C library). Options: a non-PIE static
executable at a fixed address, or a static PIE.

## Decision

Build `no_std`, `no_main`, linked with `-nostdlib -static-pie --no-dynamic-linker` and plain
RELA relocations. `_start` (assembly) takes `__ehdr_start` and `_DYNAMIC` PC-relative and calls a
relocator that applies `R_*_RELATIVE` entries before any Rust code reads relocated data. Any
other relocation kind stops the process with a message.

## Consequences

- The kernel loads the loader at a random address (ASLR), and it never collides with guests
  linked at fixed addresses.
- The relocator must stay free of panics, statics holding pointers and slice indexing.
- One architecture-specific file per piece of assembly (`start.rs`, `stack.rs::jump`,
  `syscall-abi/src/arch.rs`); everything else is shared by aarch64 and x86_64.
