//! Self-relocation for the static-PIE loader.
//!
//! Runs before anything else, so it must not read any data that needs relocating: no
//! statics holding pointers, no panics (their locations are relocated data), no slice
//! indexing. It walks `_DYNAMIC`, applies `R_*_RELATIVE` entries from `DT_RELA`, and stops the
//! process on anything else rather than run with half-applied relocations.

use syscall_abi::{nr, syscall3};

const DT_NULL: usize = 0;
const DT_RELA: usize = 7;
const DT_RELASZ: usize = 8;
const DT_RELAENT: usize = 9;
const DT_REL: usize = 17;
const DT_JMPREL: usize = 23;
const DT_RELR: usize = 36;

#[cfg(target_arch = "x86_64")]
const R_RELATIVE: u32 = 8; // R_X86_64_RELATIVE
#[cfg(target_arch = "aarch64")]
const R_RELATIVE: u32 = 1027; // R_AARCH64_RELATIVE

const RELA_SIZE: usize = 24;

/// Applies the loader's own relocations.
///
/// # Safety
/// `base` must be the load address of this executable (its ELF header) and `dynamic` its
/// `_DYNAMIC` array; called exactly once, before any relocated data is read.
pub unsafe extern "C" fn relocate(base: usize, dynamic: *const usize) {
    // No dynamic section: the linker found nothing to relocate.
    if dynamic.is_null() {
        return;
    }
    let mut rela = 0usize;
    let mut rela_size = 0usize;
    let mut rela_ent = RELA_SIZE;

    let mut entry = dynamic;
    loop {
        // SAFETY: `_DYNAMIC` is an array of (tag, value) pairs ending with DT_NULL.
        let (tag, value) = unsafe { (*entry, *entry.add(1)) };
        match tag {
            DT_NULL => break,
            DT_RELA => rela = base + value,
            DT_RELASZ => rela_size = value,
            DT_RELAENT => rela_ent = value,
            DT_REL | DT_JMPREL | DT_RELR if value != 0 => {
                die(b"gloader: unsupported relocation table\n")
            }
            _ => {}
        }
        // SAFETY: still inside the DT_NULL-terminated array.
        entry = unsafe { entry.add(2) };
    }

    if rela_ent != RELA_SIZE {
        die(b"gloader: unexpected RELA entry size\n");
    }

    let mut at = rela;
    let end = rela + rela_size;
    while at < end {
        // SAFETY: `at` walks the RELA table the linker wrote, one 24-byte entry at a time.
        let (offset, info, addend) = unsafe {
            let p = at as *const usize;
            (*p, *p.add(1), *p.add(2))
        };
        if info as u32 != R_RELATIVE {
            die(b"gloader: unsupported relocation type\n");
        }
        // SAFETY: the target lies inside this executable's writable image.
        unsafe { *((base + offset) as *mut usize) = base.wrapping_add(addend) };
        at += RELA_SIZE;
    }
}

/// Writes a fixed message and exits. Byte-string literals are addressed PC-relative, so this
/// is safe to call before relocation.
fn die(msg: &[u8]) -> ! {
    // SAFETY: writes `msg` to stderr; exit_group never returns.
    unsafe {
        syscall3(nr::WRITE, 2, msg.as_ptr() as usize, msg.len());
    }
    syscall_abi::exit_group(127)
}
