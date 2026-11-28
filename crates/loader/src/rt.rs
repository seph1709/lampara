//! The minimum runtime a freestanding binary needs: a panic handler and the C memory and
//! string functions the compiler and `core` may call. Byte-wise volatile accesses stop LLVM
//! from recognising the loops and turning them back into calls to themselves. These run only
//! on small buffers in the loader (segment data is copied by the kernel through `pread`).

use core::ffi::{c_char, c_int, c_void};
use core::panic::PanicInfo;

#[panic_handler]
fn panic(_: &PanicInfo) -> ! {
    let _ = syscall_abi::write_all(2, b"gloader: internal error (panic)\n");
    syscall_abi::exit_group(134)
}

/// `core` is precompiled with unwind tables that name this symbol. The loader is built with
/// `panic = "abort"` and never unwinds, so it is never called.
#[no_mangle]
pub extern "C" fn rust_eh_personality() {}

/// # Safety
/// Standard `memcpy` contract: valid, non-overlapping ranges of `n` bytes.
#[no_mangle]
pub unsafe extern "C" fn memcpy(dst: *mut c_void, src: *const c_void, n: usize) -> *mut c_void {
    let (d, s) = (dst as *mut u8, src as *const u8);
    for i in 0..n {
        // SAFETY: caller guarantees both ranges are valid for n bytes.
        unsafe { d.add(i).write_volatile(s.add(i).read_volatile()) };
    }
    dst
}

/// # Safety
/// Standard `memmove` contract: valid ranges of `n` bytes, overlap allowed.
#[no_mangle]
pub unsafe extern "C" fn memmove(dst: *mut c_void, src: *const c_void, n: usize) -> *mut c_void {
    let (d, s) = (dst as *mut u8, src as *const u8);
    if (d as usize) <= (s as usize) {
        for i in 0..n {
            // SAFETY: a forward copy is correct when dst precedes src.
            unsafe { d.add(i).write_volatile(s.add(i).read_volatile()) };
        }
    } else {
        for i in (0..n).rev() {
            // SAFETY: a backward copy is correct when dst follows src.
            unsafe { d.add(i).write_volatile(s.add(i).read_volatile()) };
        }
    }
    dst
}

/// # Safety
/// Standard `memset` contract: `dst` valid for `n` bytes.
#[no_mangle]
pub unsafe extern "C" fn memset(dst: *mut c_void, c: c_int, n: usize) -> *mut c_void {
    let d = dst as *mut u8;
    for i in 0..n {
        // SAFETY: caller guarantees dst is valid for n bytes.
        unsafe { d.add(i).write_volatile(c as u8) };
    }
    dst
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
