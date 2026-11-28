# ADR-0012: Non-code segments are mapped from the file

Date: 2026-11-28. Status: accepted. Refines ADR-0002 (the loader copies segments).

## Context

The loader copied every `PT_LOAD` segment into anonymous memory, because Android refuses to
execute files from app data. That was right for code, but it made data behave differently from
native:

- **Dropped pages came back as zeros.** After `madvise(MADV_DONTNEED)`, a file-backed private
  page is re-read from the file, while an anonymous page comes back zeroed. Claude Code (a Bun
  binary) drops 73 MB of its embedded app this way. Under Lampara it later read zeros for the
  code of `claude install`, which quietly never ran: the installer said "complete" and there
  was no `claude`.
- **Everything was resident at start.** A copy makes every page resident. Claude Code's
  400 MB binary used 400 MB RSS for `--version`, and took 0.17 s.

## Decision

- Segments without `PF_X` map their whole interior pages from the file (`MAP_PRIVATE`,
  read-write, then given the segment's protection). Only the partial first and last pages are
  copied.
- Code segments are still copied.
- Pages shared between segments are always copies, so a file-backed page can never become
  executable (which Android would refuse).
- A segment whose file offset and address differ modulo the device page size (a 4 KiB-linked
  binary on a 16 KiB device) is copied as before.

## Consequences

- `claude install` works. The one-line installer passes under the phone-like filter.
- Claude Code's `--version` drops from 400 MB to 147 MB peak RSS, and from 0.17 s to 0.06 s.
- Regression program `spikes/regress/dontneed_image.c` runs in all three desktop modes and in
  the on-device diagnose. The previous loader loses both `.data` and `.rodata`.
- **Known gap:** on 16 KiB-page devices, segments that can't be mapped are copied, so the
  MADV_DONTNEED problem remains there. Covering it means emulating `madvise` on copied ranges.
