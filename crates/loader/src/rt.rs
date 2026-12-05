//! The minimum runtime a freestanding binary needs: a panic handler and the C memory and
//! string functions the compiler and `core` may call. The copy and fill functions are
//! assembly (see below); the rest are byte-wise volatile loops, which LLVM cannot turn back
//! into calls to themselves, used only on short strings.

use core::ffi::{c_char, c_int, c_void};
use core::panic::PanicInfo;

#[panic_handler]
fn panic(info: &PanicInfo) -> ! {
    let _ = syscall_abi::write_all(2, b"gloader: internal error (panic)");
    // Where, for a report: file and line.
    if let Some(l) = info.location() {
        let _ = syscall_abi::write_all(2, b" at ");
        let _ = syscall_abi::write_all(2, l.file().as_bytes());
        let mut d = [0u8; 10];
        let mut k = d.len();
        let mut v = l.line();
        loop {
            k -= 1;
            d[k] = b'0' + (v % 10) as u8;
            v /= 10;
            if v == 0 {
                break;
            }
        }
        let _ = syscall_abi::write_all(2, b":");
        let _ = syscall_abi::write_all(2, &d[k..]);
    }
    let _ = syscall_abi::write_all(2, b"\n");
    syscall_abi::exit_group(134)
}

/// `core` is precompiled with unwind tables that name this symbol. The loader is built with
/// `panic = "abort"` and never unwinds, so it is never called.
#[no_mangle]
pub extern "C" fn rust_eh_personality() {}

// memcpy, memmove and memset run on every trapped path call: the runtime builds paths in
// 4 KiB buffers (zeroed, copied, moved). Byte-wise loops made that the dominant cost of a
// trap (~5 µs of a 7.8 µs stat). They are written in assembly, so LLVM cannot recognise them
// as copy loops and turn them back into calls to themselves: x86_64 uses the string
// instructions (fast on every CPU since Ivy Bridge, ERMS); arm64 moves 16 bytes per step.

/// # Safety
/// Standard `memcpy` contract: valid, non-overlapping ranges of `n` bytes.
#[no_mangle]
pub unsafe extern "C" fn memcpy(dst: *mut c_void, src: *const c_void, n: usize) -> *mut c_void {
    // SAFETY: caller guarantees both ranges are valid for n bytes and do not overlap.
    unsafe { copy_forward(dst as *mut u8, src as *const u8, n) };
    dst
}

/// # Safety
/// Standard `memmove` contract: valid ranges of `n` bytes, overlap allowed.
#[no_mangle]
pub unsafe extern "C" fn memmove(dst: *mut c_void, src: *const c_void, n: usize) -> *mut c_void {
    let (d, s) = (dst as *mut u8, src as *const u8);
    // A forward copy is correct unless dst starts inside src's range.
    if (d as usize).wrapping_sub(s as usize) >= n {
        // SAFETY: caller guarantees both ranges are valid; no harmful overlap.
        unsafe { copy_forward(d, s, n) };
    } else {
        // SAFETY: as above, copied from the end.
        unsafe { copy_backward(d, s, n) };
    }
    dst
}

/// # Safety
/// Standard `memset` contract: `dst` valid for `n` bytes.
#[no_mangle]
pub unsafe extern "C" fn memset(dst: *mut c_void, c: c_int, n: usize) -> *mut c_void {
    // SAFETY: caller guarantees dst is valid for n bytes.
    unsafe { fill(dst as *mut u8, c as u8, n) };
    dst
}

#[cfg(target_arch = "x86_64")]
unsafe fn copy_forward(d: *mut u8, s: *const u8, n: usize) {
    // SAFETY: rep movsb copies rcx bytes from rsi to rdi; the direction flag is clear (ABI).
    unsafe {
        core::arch::asm!("rep movsb", inout("rcx") n => _, inout("rdi") d => _, inout("rsi") s => _,
            options(nostack, preserves_flags));
    }
}

#[cfg(target_arch = "x86_64")]
unsafe fn copy_backward(d: *mut u8, s: *const u8, n: usize) {
    if n == 0 {
        return;
    }
    // SAFETY: with the direction flag set, rep movsb walks down from the last byte; it is
    // cleared again, as the ABI requires.
    unsafe {
        core::arch::asm!("std", "rep movsb", "cld", inout("rcx") n => _,
            inout("rdi") d.add(n - 1) => _, inout("rsi") s.add(n - 1) => _, options(nostack));
    }
}

#[cfg(target_arch = "x86_64")]
unsafe fn fill(d: *mut u8, c: u8, n: usize) {
    // SAFETY: rep stosb stores al into rcx bytes at rdi.
    unsafe {
        core::arch::asm!("rep stosb", inout("rcx") n => _, inout("rdi") d => _, in("al") c,
            options(nostack, preserves_flags));
    }
}

#[cfg(target_arch = "aarch64")]
unsafe fn copy_forward(d: *mut u8, s: *const u8, n: usize) {
    // SAFETY: 16 bytes per ldp/stp pair, then single bytes; post-indexed addressing walks
    // both ranges, which the caller guarantees are valid for n bytes.
    unsafe {
        core::arch::asm!(
            "2:",
            "cmp {n}, #16",
            "b.lo 3f",
            "ldp {a}, {b}, [{s}], #16",
            "stp {a}, {b}, [{d}], #16",
            "sub {n}, {n}, #16",
            "b 2b",
            "3:",
            "cbz {n}, 4f",
            "ldrb {a:w}, [{s}], #1",
            "strb {a:w}, [{d}], #1",
            "sub {n}, {n}, #1",
            "b 3b",
            "4:",
            d = inout(reg) d => _, s = inout(reg) s => _, n = inout(reg) n => _,
            a = out(reg) _, b = out(reg) _, options(nostack));
    }
}

#[cfg(target_arch = "aarch64")]
unsafe fn copy_backward(d: *mut u8, s: *const u8, n: usize) {
    // SAFETY: as copy_forward, walking down from the ends with pre-indexed addressing.
    unsafe {
        core::arch::asm!(
            "2:",
            "cmp {n}, #16",
            "b.lo 3f",
            "ldp {a}, {b}, [{s}, #-16]!",
            "stp {a}, {b}, [{d}, #-16]!",
            "sub {n}, {n}, #16",
            "b 2b",
            "3:",
            "cbz {n}, 4f",
            "ldrb {a:w}, [{s}, #-1]!",
            "strb {a:w}, [{d}, #-1]!",
            "sub {n}, {n}, #1",
            "b 3b",
            "4:",
            d = inout(reg) d.add(n) => _, s = inout(reg) s.add(n) => _, n = inout(reg) n => _,
            a = out(reg) _, b = out(reg) _, options(nostack));
    }
}

#[cfg(target_arch = "aarch64")]
unsafe fn fill(d: *mut u8, c: u8, n: usize) {
    let v = (c as u64) * 0x0101_0101_0101_0101;
    // SAFETY: 16 bytes per stp, then single bytes, within the caller's n bytes.
    unsafe {
        core::arch::asm!(
            "2:",
            "cmp {n}, #16",
            "b.lo 3f",
            "stp {v}, {v}, [{d}], #16",
            "sub {n}, {n}, #16",
            "b 2b",
            "3:",
            "cbz {n}, 4f",
            "strb {v:w}, [{d}], #1",
            "sub {n}, {n}, #1",
            "b 3b",
            "4:",
            d = inout(reg) d => _, n = inout(reg) n => _, v = in(reg) v, options(nostack));
    }
}

/// # Safety
/// Standard `memcmp` contract: both ranges valid for `n` bytes.
#[no_mangle]
pub unsafe extern "C" fn memcmp(a: *const c_void, b: *const c_void, n: usize) -> c_int {
    let (a, b) = (a as *const u8, b as *const u8);
    for i in 0..n {
        // SAFETY: caller guarantees both ranges are valid for n bytes.
        let (x, y) = unsafe { (a.add(i).read_volatile(), b.add(i).read_volatile()) };
        if x != y {
            return x as c_int - y as c_int;
        }
    }
    0
}

/// # Safety
/// Same as `memcmp`.
#[no_mangle]
pub unsafe extern "C" fn bcmp(a: *const c_void, b: *const c_void, n: usize) -> c_int {
    // SAFETY: same contract.
    unsafe { memcmp(a, b, n) }
}

/// # Safety
/// `s` must be a valid NUL-terminated string.
#[no_mangle]
pub unsafe extern "C" fn strlen(s: *const c_char) -> usize {
    let mut n = 0;
    // SAFETY: caller guarantees a terminating NUL within the allocation.
    while unsafe { s.add(n).read_volatile() } != 0 {
        n += 1;
    }
    n
}
