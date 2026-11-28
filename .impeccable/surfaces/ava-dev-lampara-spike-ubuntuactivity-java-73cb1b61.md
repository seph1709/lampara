---
version: 1
slug: "ava-dev-lampara-spike-ubuntuactivity-java-73cb1b61"
primary_target: "spikes/android-harness/app/src/main/java/dev/lampara/spike/UbuntuActivity.java"
related_targets: []
---

Scope: the Lampara console (UbuntuActivity), the app's only working screen. Mode: Operate.
Audience: developers who know Linux; job: run Ubuntu commands on the phone and read the results.
Constraints: standard Android controls, 48dp targets, sp type; pipes I/O (no terminal emulation yet).

## Direction contract

THESIS: A terminal where every command is a numbered catalog entry whose state is read in coded colour blocks, not words; it refuses the category default of a black screen with one neon accent and a scrolling wall of text.

OWN-WORLD: Matte black ground, white hairline rules and outlines, vast quiet space. Wide light tracked caps (Archivo Expanded) for the wordmark and entry numbers; system mono for terminal text. Five-block code strip in grey, yellow, white, red, blue: running, done, failed, system.

STORY: The developer types a command, sees it become entry 014 with a yellow pulse travelling its strip, reads output that auto-follows, scrolls back without being pulled away, and knows success or failure at a glance from the strip and the exit line.

FIRST VIEWPORT: Top bar: LAMPARA wordmark, current directory, menu button. Below a hairline, the entry list fills the screen. At the bottom, the input row and an extra-keys row. Primary action: the input and send button.

FORM: Catalog sleeve (challenger, catalogId brand-identity-canon-saville-catalog-sleeve), chosen by the user; seed:fab0842b9905b82b. Signature move: the travelling pulse on a running entry's code strip.

FINISH: unreviewed and undocumented is unfinished; this build ends with the finish review, the verdict, DESIGN.md, and every shipping raster carrying its provenance
