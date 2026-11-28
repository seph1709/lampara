# ADR-0003: aarch64 and x86_64 from day one

- Status: accepted
- Date: 2026-11-28

## Context

Phones are aarch64. Day-to-day testing runs on the Android emulator, which on an x86_64
workstation runs x86_64 Android images; ARM images there would run through binary
translation and give misleading results for exactly the low-level behaviour under test.

## Decision

Support both architectures in every component. Architecture-specific code is limited to the
syscall instruction and numbers (`syscall-abi`), entry and jump assembly, and ELF machine
checks. Development and CI run x86_64 Android with Ubuntu amd64; milestone gates also require
aarch64 results on real phones with Ubuntu arm64.

## Consequences

- Every test runs on both architectures; the conformance suite covers both syscall tables.
- The emulator tests the Android rules faithfully (SELinux, seccomp, exec restrictions) while
  the phone tests the CPU architecture we ship to most users.
- x86_64 Android devices (Chromebooks, some tablets) are supported as a side effect.
