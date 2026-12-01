//! Reads the loader's initial stack and builds the guest's, exactly as the kernel would have
//! for the guest: `argc`, `argv`, `envp` and the auxiliary vector with the guest's own
//! program headers, entry point and file name.
//!
//! The guest's frame is written just below the loader's live frames on the same (kernel
//! created) stack, so the guest runs on the real process stack: it grows on demand and shows
//! as `[stack]` in `/proc/self/maps`. The argument and environment strings stay where the
//! kernel put them, above the new frame.

use core::ffi::{c_char, CStr};

use syscall_abi::consts::auxv::*;

use crate::elf::PHDR_SIZE;
use crate::image::Image;

/// The kernel-built stack the loader started with.
#[derive(Debug)]
pub struct InitialStack {
    argc: usize,
    argv: *const *const c_char,
    envp: *const *const c_char,
    envc: usize,
    auxv: *const usize,
    /// Number of (key, value) pairs before `AT_NULL`.
    auxc: usize,
}

impl InitialStack {
    /// # Safety
    /// `sp` must point at `argc` of the initial process stack.
    pub unsafe fn parse(sp: *const usize) -> InitialStack {
        // SAFETY: the kernel's layout: argc, argv[argc], NULL, envp..., NULL, auxv pairs, AT_NULL.
        unsafe {
            let argc = *sp;
            let argv = sp.add(1) as *const *const c_char;
            let envp = argv.add(argc + 1);
            let mut envc = 0;
            while !(*envp.add(envc)).is_null() {
                envc += 1;
            }
            let auxv = envp.add(envc + 1) as *const usize;
            let mut auxc = 0;
            while *auxv.add(auxc * 2) != AT_NULL {
                auxc += 1;
            }
            InitialStack {
                argc,
                argv,
                envp,
                envc,
                auxv,
                auxc,
            }
        }
    }

    pub fn arg(&self, i: usize) -> Option<&CStr> {
        if i >= self.argc {
            return None;
        }
        // SAFETY: argv[i] for i < argc is a valid NUL-terminated string for the process lifetime.
        Some(unsafe { CStr::from_ptr(*self.argv.add(i)) })
    }

    fn aux_pair(&self, i: usize) -> (usize, usize) {
        // SAFETY: i < auxc, inside the auxiliary vector.
        unsafe { (*self.auxv.add(i * 2), *self.auxv.add(i * 2 + 1)) }
    }

    fn aux(&self, key: usize) -> Option<usize> {
        (0..self.auxc)
            .map(|i| self.aux_pair(i))
            .find(|&(k, _)| k == key)
            .map(|(_, v)| v)
    }

    /// Whether the environment holds `name=value` exactly.
    pub fn env_is(&self, name: &[u8], value: &[u8]) -> bool {
        (0..self.envc).any(|i| {
            // SAFETY: envp[i] for i < envc is a valid NUL-terminated string.
            let e = unsafe { CStr::from_ptr(*self.envp.add(i)) }.to_bytes();
            e.len() == name.len() + 1 + value.len()
                && e.starts_with(name)
                && e[name.len()] == b'='
                && e.ends_with(value)
        })
    }

    /// The value of `name` in the environment, if set.
    pub fn env(&self, name: &[u8]) -> Option<&[u8]> {
        (0..self.envc).find_map(|i| {
            // SAFETY: envp[i] for i < envc is a valid NUL-terminated string.
            let e = unsafe { CStr::from_ptr(*self.envp.add(i)) }.to_bytes();
            (e.len() > name.len() && e.starts_with(name) && e[name.len()] == b'=').then(|| &e[name.len() + 1..])
        })
    }

    /// Eight random bytes from the kernel (`AT_RANDOM`), for choosing session addresses.
    pub fn random(&self) -> u64 {
        const AT_RANDOM: usize = 25;
        match self.aux(AT_RANDOM) {
            // SAFETY: AT_RANDOM points at 16 random bytes on the initial stack.
            Some(p) if p != 0 => unsafe { (p as *const u64).read_unaligned() },
            _ => 0x6c61_6d70_6172_6121,
        }
    }

    /// The page size the kernel reported (4 KB, 16 KB or 64 KB).
    pub fn page_size(&self) -> usize {
        self.aux(AT_PAGESZ)
            .filter(|p| p.is_power_of_two())
            .unwrap_or(4096)
    }
}

/// Builds the guest stack below the current frames and jumps to the guest: to the
/// interpreter's entry for a dynamic program (it finds the program through `AT_PHDR` and
/// `AT_ENTRY`), else to the program's own entry.
///
/// `first` is the index in the loader's argv of the guest program; the guest's argv starts
/// there, so `argv[0]` is the program as it was named.
///
/// # Safety
/// The images must be fully mapped with final protections; `initial` must describe the live
/// initial stack. Never returns: the loader's frames are abandoned.
pub unsafe fn start_guest(
    initial: &InitialStack,
    first: usize,
    program: &Image,
    interp: Option<&Image>,
    program_path: &CStr,
    argv0: Option<&CStr>,
) -> ! {
    let overrides: [(usize, usize); 6] = [
        (AT_PHDR, program.phdr),
        (AT_PHENT, PHDR_SIZE),
        (AT_PHNUM, program.phnum),
        (AT_ENTRY, program.entry),
        (AT_BASE, interp.map_or(0, |i| i.base)),
        (AT_EXECFN, program_path.as_ptr() as usize),
    ];
    let missing = overrides
        .iter()
        .filter(|(k, _)| initial.aux(*k).is_none())
        .count();
    let entry = interp.map_or(program.entry, |i| i.entry);

    let guest_argc = initial.argc - first;
    let words = 1 + guest_argc + 1 + initial.envc + 1 + 2 * (initial.auxc + missing + 1);

    let marker = 0u8;
    let here = core::ptr::addr_of!(marker) as usize;
    // One page of headroom below the live frames, then the frame, 16-byte aligned at argc.
    let sp = (here - 4096 - words * 8) & !15;

    // SAFETY: [sp, sp + words * 8) is unused stack memory below the current frames; the
    // kernel grows the stack mapping on access.
    unsafe {
        let mut w = sp as *mut usize;
        let mut push = |v: usize| {
            *w = v;
            w = w.add(1);
        };
        push(guest_argc);
        for i in first..initial.argc {
            match argv0 {
                Some(name) if i == first => push(name.as_ptr() as usize),
                _ => push(*initial.argv.add(i) as usize),
            }
        }
        push(0);
        for i in 0..initial.envc {
            push(*initial.envp.add(i) as usize);
        }
        push(0);
        for i in 0..initial.auxc {
            let (k, v) = initial.aux_pair(i);
            let v = overrides
                .iter()
                .find(|(ok, _)| *ok == k)
                .map_or(v, |&(_, ov)| ov);
            push(k);
            push(v);
        }
        for &(k, v) in overrides.iter().filter(|(k, _)| initial.aux(*k).is_none()) {
            push(k);
            push(v);
        }
        push(AT_NULL);
        push(0);

        jump(sp, entry)
    }
}

/// Switches to the guest stack and jumps to its entry with the register state the ELF ABI
/// expects at process start: frame pointer and link register cleared, and the "function to
/// register with atexit" argument (rdx / x0) zero, as there is no dynamic linker.
///
/// # Safety
/// `sp` must hold a complete initial stack; `entry` must be the guest's mapped entry point.
#[cfg(target_arch = "x86_64")]
unsafe fn jump(sp: usize, entry: usize) -> ! {
    // SAFETY: see function contract.
    unsafe {
        core::arch::asm!(
            "mov rsp, rdi",
            "xor edx, edx",
            "xor ebp, ebp",
            "jmp rsi",
            in("rdi") sp,
            in("rsi") entry,
            options(noreturn)
        )
    }
}

#[cfg(target_arch = "aarch64")]
unsafe fn jump(sp: usize, entry: usize) -> ! {
    // SAFETY: see function contract.
    unsafe {
        core::arch::asm!(
            "mov sp, x1",
            "mov x0, xzr",
            "mov x29, xzr",
            "mov x30, xzr",
            "br x2",
            in("x1") sp,
            in("x2") entry,
            options(noreturn)
        )
    }
}
