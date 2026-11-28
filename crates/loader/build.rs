//! Link the loader as a freestanding static PIE: no C library, no dynamic linker, its own
//! `_start`. It applies its own relocations at start-up (see `src/reloc.rs`), so the kernel
//! may load it at a random address like any other PIE.

fn main() {
    let os = std::env::var("CARGO_CFG_TARGET_OS").unwrap_or_default();
    if os != "android" && os != "linux" {
        return;
    }
    for arg in [
        "-nostartfiles",
        "-nostdlib",
        "-static-pie",
        // rustc always passes -pie for Android; -static-pie supersedes it.
        "-Wno-unused-command-line-argument",
        "-Wl,--no-dynamic-linker",
        // Plain RELA relocations only: the self-relocator handles R_*_RELATIVE and nothing else.
        "-Wl,--pack-dyn-relocs=none",
        "-Wl,-z,noexecstack",
        "-Wl,-z,max-page-size=65536",
        "-Wl,--build-id=sha1",
    ] {
        println!("cargo:rustc-link-arg-bins={arg}");
    }
    println!("cargo:rerun-if-changed=build.rs");
}
