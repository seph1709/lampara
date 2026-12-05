# ADR-0024: Android's own system trees reach the guest

Status: accepted

## Context

The phone's drivers are Android's: its Vulkan driver (`/vendor/lib64/hw/vulkan.*.so`) and the
libraries it loads live in `/vendor`, `/system` and `/apex`, and Android's linker reads
`/linkerconfig`. A guest path to them resolved inside the rootfs, where they do not exist, so
nothing in a distribution could load the phone's own GPU driver: the only native-speed GPU
path (sulo, PC games on lampara) needs exactly that.

## Decision

`/system`, `/vendor`, `/apex`, `/odm`, `/product`, `/system_ext` and `/linkerconfig` are host
trees, as `/proc` and `/dev` are (ADR-0020): spelled, or reached through a link or `..` at the
rootfs's root, the rest of the path is the host's. No Linux distribution uses these names.
They are read-only on the phone, so the guest can read and load them but not change them.

## Consequences

A program in a distribution can run with Android's linker (`/system/bin/linker64`) and load
the phone's libraries: Android's own tools and NDK programs run inside any distribution, and
sulo's bridge can load the vendor's Vulkan driver. On a desktop these paths do not exist; a
guest sees ENOENT, as before.
