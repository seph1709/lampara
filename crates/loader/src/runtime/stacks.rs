//! The SIGSYS handler's own stacks.
//!
//! The handler runs where the trapping thread was. That may be a goroutine's few-KiB stack
//! (Go expects signal handlers to use its alternate stack), a small thread stack, or a
//! posix_spawn child's. An `open` needs ~25 KiB (more on the component-walk route), so on such
//! stacks the handler overran neighbouring memory: Go hung, its runtime corrupted. Each thread
//! instead gets a 256 KiB stack (address space; pages used as touched) from this pool, and `on_sigsys` switches to it.
//!
//! Slots are keyed by thread id and allocated on a thread's first trap. A slot is busy only
//! while its thread is inside the handler. A slot is reused only once its thread or process
//! has exited (/proc/<tid> is gone). That covers CLONE_VM children (vfork, posix_spawn, Go's
//! os/exec), which run on their parent's stack and share this memory: exec unmarks the slot
//! right before execve (`unbusy`), since a successful exec never returns to release it, and
//! the slot is reused only after that child process ends.

use core::sync::atomic::{AtomicBool, AtomicU32, AtomicUsize, Ordering::*};

use syscall_abi::consts::*;
use syscall_abi::{self as sys, nr, syscall6};

const SLOTS: usize = 64;
const GUARD: usize = 64 * 1024; // covers 16 KiB pages too
/// Address space only: pages are used as touched (~30 KiB for the deepest release-build
/// path; unoptimised debug builds need far more).
const SIZE: usize = 256 * 1024;

static TID: [AtomicU32; SLOTS] = [const { AtomicU32::new(0) }; SLOTS];
static BASE: [AtomicUsize; SLOTS] = [const { AtomicUsize::new(0) }; SLOTS];
static BUSY: [AtomicBool; SLOTS] = [const { AtomicBool::new(false) }; SLOTS];

/// A thread's handler stack: release it when the handler is done.
pub struct Lease {
    slot: usize,
    pub lo: usize,
    pub top: usize,
}

impl Lease {
    pub fn release(self) {
        BUSY[self.slot].store(false, Release);
    }
}

pub fn gettid() -> u32 {
    // SAFETY: gettid has no arguments.
    unsafe { syscall6(nr::GETTID, 0, 0, 0, 0, 0, 0) as u32 }
}

/// The calling thread's handler stack, marked busy; None if none can be had (then the
/// handler runs where it is, as before).
pub fn lease(tid: u32) -> Option<Lease> {
    for i in 0..SLOTS {
        if TID[i].load(Acquire) == tid {
            return take(i);
        }
    }
    for pass in 0..2 {
        for i in 0..SLOTS {
            if TID[i].compare_exchange(0, tid, AcqRel, Relaxed).is_ok() {
                return take(i);
            }
        }
        if pass == 0 {
            reclaim();
        }
    }
    None
}

fn take(i: usize) -> Option<Lease> {
    let mut base = BASE[i].load(Acquire);
    if base == 0 {
        // SAFETY: a fresh private mapping; the low GUARD bytes become inaccessible.
        let m = unsafe {
            sys::mmap(0, GUARD + SIZE, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0)
        };
        let Ok(m) = m else {
            TID[i].store(0, Release);
            return None;
        };
        // SAFETY: the guard is the bottom of our own mapping.
        let _ = unsafe { sys::mprotect(m, GUARD, PROT_NONE) };
        match BASE[i].compare_exchange(0, m, AcqRel, Acquire) {
            Ok(_) => base = m,
            Err(other) => {
                // SAFETY: our mapping, never published.
                unsafe { syscall6(nr::MUNMAP, m, GUARD + SIZE, 0, 0, 0, 0) };
                base = other;
            }
        }
    }
    BUSY[i].store(true, Release);
    Some(Lease { slot: i, lo: base + GUARD, top: base + GUARD + SIZE })
}

/// Unmarks the calling thread's slot before an `execve` that will not return on success.
pub fn unbusy(tid: u32) {
    for i in 0..SLOTS {
        if TID[i].load(Acquire) == tid {
            BUSY[i].store(false, Release);
        }
    }
}

/// Frees slots whose thread or process has exited and which nobody is using.
fn reclaim() {
    let me = gettid();
    for i in 0..SLOTS {
        let t = TID[i].load(Acquire);
        if t == 0 || t == me || BUSY[i].load(Acquire) || alive(t) {
            continue;
        }
        let _ = TID[i].compare_exchange(t, 0, AcqRel, Relaxed);
    }
}

/// Whether thread or process `tid` still exists (/proc/<tid>).
fn alive(tid: u32) -> bool {
    let mut path = [0u8; 40];
    let prefix = b"/proc/";
    path[..prefix.len()].copy_from_slice(prefix);
    let mut n = prefix.len();
    let mut digits = [0u8; 10];
    let mut d = 0;
    let mut v = tid;
    loop {
        digits[d] = b'0' + (v % 10) as u8;
        d += 1;
        v /= 10;
        if v == 0 {
            break;
        }
    }
    while d > 0 {
        d -= 1;
        path[n] = digits[d];
        n += 1;
    }
    path[n] = 0;
    // SAFETY: faccessat on a NUL-terminated path in our buffer.
    unsafe { syscall6(nr::FACCESSAT, AT_FDCWD as isize as usize, path.as_ptr() as usize, 0, 0, 0, 0) == 0 }
}
