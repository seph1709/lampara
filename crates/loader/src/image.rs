//! Maps a guest ELF into anonymous memory.
//!
//! Steps: reserve the whole address span read-write, copy each `PT_LOAD` segment's file bytes
//! to its address (the rest stays zero, which is `.bss`), make the span inaccessible, then
//! give each segment its final protection. Copying instead of file mapping is what lets code
//! from the app's data folder run, and it makes segment alignment irrelevant, so binaries
//! linked for 4 KB pages load correctly on 16 KB-page devices.

use core::sync::atomic::{AtomicBool, Ordering};
use core::ffi::CStr;

use syscall_abi::consts::*;
use syscall_abi::{self as sys, Errno};

use crate::elf::{self, Header, Phdr};

/// Where guest paths are resolved.
#[derive(Clone, Copy, Debug)]
pub enum Opener {
    /// Paths are host paths (desktop testing without a rootfs).
    Host,
    /// Paths are resolved inside this directory fd as `/`: `..` and absolute symlinks cannot
    /// leave it (`openat2` with `RESOLVE_IN_ROOT`).
    InRoot(i32),
}

impl Opener {
    pub fn open(self, path: &CStr) -> Result<i32, Errno> {
        match self {
            Opener::Host => sys::openat(AT_FDCWD, path, O_RDONLY | O_CLOEXEC, 0),
            Opener::InRoot(root) => {
                crate::runtime::open_in_root(root, path, O_RDONLY | O_CLOEXEC, 0)
            }
        }
    }
}

/// Longest interpreter path accepted (glibc's is about 30 bytes).
pub const MAX_INTERP: usize = 256;

/// The `PT_INTERP` path of a program, NUL-terminated.
#[derive(Debug)]
pub struct InterpPath {
    buf: [u8; MAX_INTERP],
}

impl InterpPath {
    pub fn as_cstr(&self) -> &CStr {
        // The buffer always holds a NUL inside it (checked when read).
        CStr::from_bytes_until_nul(&self.buf).unwrap_or(c"")
    }
}

/// A loaded ELF: its image and, for a dynamic program, the interpreter it asks for.
#[derive(Debug)]
pub struct Loaded {
    pub image: Image,
    pub interp: Option<InterpPath>,
}

/// A guest image ready to run.
#[derive(Debug)]
pub struct Image {
    /// Load bias: address of the ELF header for a PIE or shared object, 0 for `ET_EXEC`
    /// (`AT_BASE` when this image is the interpreter).
    pub base: usize,
    /// Absolute address of the entry point.
    pub entry: usize,
    /// Absolute address of the program headers in memory (`AT_PHDR`).
    pub phdr: usize,
    pub phnum: usize,
}

#[derive(Debug)]
pub enum LoadError {
    Sys(&'static str, Errno),
    NotElf,
    Unsupported(&'static str),
}

pub fn load(opener: Opener, path: &CStr, page: usize) -> Result<Loaded, LoadError> {
    let fd = opener
        .open(path)
        .map_err(|e| LoadError::Sys("cannot open", e))?;
    let result = load_fd(fd, page);
    let _ = sys::close(fd);
    result
}

fn load_fd(fd: i32, page: usize) -> Result<Loaded, LoadError> {
    let mut eh = [0u8; elf::EHDR_SIZE];
    sys::pread_exact(fd, &mut eh, 0).map_err(|_| LoadError::NotElf)?;
    let h = Header::parse(&eh).ok_or(LoadError::NotElf)?;

    if h.machine != elf::EM_HOST {
        return Err(LoadError::Unsupported(
            "built for a different CPU architecture",
        ));
    }
    if h.kind != elf::ET_EXEC && h.kind != elf::ET_DYN {
        return Err(LoadError::Unsupported("not an executable"));
    }
    let phnum = h.phnum as usize;
    if h.phentsize as usize != elf::PHDR_SIZE || phnum == 0 || phnum > elf::MAX_PHDRS {
        return Err(LoadError::Unsupported("bad program header table"));
    }

    let mut raw = [0u8; elf::MAX_PHDRS * elf::PHDR_SIZE];
    let raw = &mut raw[..phnum * elf::PHDR_SIZE];
    sys::pread_exact(fd, raw, h.phoff)
        .map_err(|e| LoadError::Sys("cannot read program headers", e))?;
    let mut phdrs = [Phdr::default(); elf::MAX_PHDRS];
    for (i, chunk) in raw.as_chunks::<{ elf::PHDR_SIZE }>().0.iter().enumerate() {
        phdrs[i] = Phdr::parse(chunk);
    }
    let phdrs = &phdrs[..phnum];

    let interp = match phdrs.iter().find(|p| p.kind == elf::PT_INTERP) {
        Some(p) => Some(read_interp(fd, p)?),
        None => None,
    };

    let (lo, hi) = span(phdrs, page)?;
    let base = reserve(h.kind, lo, hi)?;
    copy_segments(fd, phdrs, base, page)?;
    protect_segments(phdrs, base, lo, hi, page)?;

    let phdr = phdr_address(&h, phdrs).ok_or(LoadError::Unsupported(
        "program headers are not in a loaded segment",
    ))?;
    let image = Image {
        base,
        entry: base
            .checked_add(h.entry as usize)
            .ok_or(LoadError::Unsupported("entry point out of range"))?,
        phdr: base + phdr,
        phnum,
    };
    Ok(Loaded { image, interp })
}

fn read_interp(fd: i32, p: &Phdr) -> Result<InterpPath, LoadError> {
    let len = p.filesz as usize;
    if !(2..=MAX_INTERP).contains(&len) {
        return Err(LoadError::Unsupported("bad interpreter path"));
    }
    let mut out = InterpPath {
        buf: [0u8; MAX_INTERP],
    };
    sys::pread_exact(fd, &mut out.buf[..len], p.offset)
        .map_err(|e| LoadError::Sys("cannot read interpreter path", e))?;
    // The segment holds the path and its terminating NUL; reject anything else.
    if out.buf[len - 1] != 0 || out.buf[..len - 1].contains(&0) {
        return Err(LoadError::Unsupported("bad interpreter path"));
    }
    Ok(out)
}

fn align_down(v: usize, page: usize) -> usize {
    v & !(page - 1)
}
fn align_up(v: usize, page: usize) -> Option<usize> {
    v.checked_add(page - 1).map(|v| v & !(page - 1))
}

/// Page-aligned [lo, hi) covering every `PT_LOAD` segment.
fn span(phdrs: &[Phdr], page: usize) -> Result<(usize, usize), LoadError> {
    let bad = LoadError::Unsupported("bad PT_LOAD segment");
    let mut lo = usize::MAX;
    let mut hi = 0usize;
    for p in phdrs.iter().filter(|p| p.kind == elf::PT_LOAD) {
        if p.filesz > p.memsz {
            return Err(bad);
        }
        let start = p.vaddr as usize;
        let end = start
            .checked_add(p.memsz as usize)
            .ok_or(LoadError::Unsupported("segment overflows"))?;
        lo = lo.min(align_down(start, page));
        hi = hi.max(align_up(end, page).ok_or(LoadError::Unsupported("segment overflows"))?);
    }
    if lo >= hi {
        return Err(LoadError::Unsupported("no PT_LOAD segments"));
    }
    Ok((lo, hi))
}

/// Reserves the span read-write; returns the load bias (0 for `ET_EXEC`).
fn reserve(kind: u16, lo: usize, hi: usize) -> Result<usize, LoadError> {
    let len = hi - lo;
    let flags = MAP_PRIVATE | MAP_ANONYMOUS;
    if kind == elf::ET_EXEC {
        // SAFETY: MAP_FIXED_NOREPLACE never replaces an existing mapping.
        let at = unsafe {
            sys::mmap(
                lo,
                len,
                PROT_READ | PROT_WRITE,
                flags | MAP_FIXED_NOREPLACE,
                -1,
                0,
            )
        }
        .map_err(|e| LoadError::Sys("cannot reserve the program's fixed address range", e))?;
        if at != lo {
            // A kernel older than 4.17 ignores the flag and may place the mapping elsewhere.
            return Err(LoadError::Unsupported("fixed address range unavailable"));
        }
        Ok(0)
    } else {
        // SAFETY: the kernel picks a free range; nothing existing is replaced.
        let at = unsafe { sys::mmap(0, len, PROT_READ | PROT_WRITE, flags, -1, 0) }
            .map_err(|e| LoadError::Sys("cannot reserve memory for the program", e))?;
        Ok(at.wrapping_sub(lo))
    }
}

/// Fills each segment's file bytes into the reserved span.
///
/// Each segment's whole pages are mapped from the file (`MAP_PRIVATE`), as the kernel does;
/// only its partial first and last pages are copied. Code included: Android refuses apps
/// `execve` of their files, not executable mappings of them (ld.so has always mapped libc this
/// way on the phones). Copying code instead cost every program start a private copy of the
/// program and ld.so (~200 KB, faulted in page by page) and kept those pages out of the page
/// cache, so no two processes shared them. Where a device does refuse an executable mapping,
/// that segment is copied as before. Mapped pages behave as they would natively:
/// - they load on demand, so a 400 MB Bun binary is not made resident at start;
/// - after `madvise(MADV_DONTNEED)` they come back from the file. In a copy they came back
///   as zeros: Claude Code drops 73 MB of its embedded app this way, then later read zeros
///   for the code of `claude install`, which quietly never ran.
///
/// A segment whose file offset and address differ modulo the page size (a binary linked for
/// 4 KiB pages on a 16 KiB device) cannot be mapped, and is copied.
fn copy_segments(fd: i32, phdrs: &[Phdr], base: usize, page: usize) -> Result<(), LoadError> {
    for p in phdrs
        .iter()
        .filter(|p| p.kind == elf::PT_LOAD && p.filesz > 0)
    {
        let dst = base + p.vaddr as usize;
        let len = p.filesz as usize;
        let code = p.flags & elf::PF_X != 0;
        let mappable = (p.offset as usize) % page == dst % page && (!code || code_mappable());
        let (head_end, tail_start) = if mappable {
            let first = align_up(dst, page).unwrap_or(usize::MAX);
            let last = align_down(dst + len, page);
            if first < last {
                let off = p.offset as usize + (first - dst);
                // Code is mapped executable from the start, never writable: making written file
                // pages executable later needs `execmod`, which Android refuses apps.
                let prot = if code { PROT_READ | PROT_EXEC } else { PROT_READ | PROT_WRITE };
                // SAFETY: [first, last) lies inside the span reserved above and belongs to this
                // segment alone (whole pages strictly inside it); MAP_FIXED replaces only that.
                let mapped = unsafe { sys::mmap(first, last - first, prot, MAP_PRIVATE | MAP_FIXED, fd, off as u64) };
                match mapped {
                    Ok(_) => (first, last),
                    Err(e) if code && (e == Errno::EACCES || e == Errno::EPERM) => {
                        // This device refuses executable file mappings: copy code from now on.
                        CODE_MAPPABLE.store(false, Ordering::Relaxed);
                        // SAFETY: the failed MAP_FIXED may have unmapped the range; give it back
                        // as writable anonymous memory for the copy below.
                        unsafe {
                            sys::mmap(first, last - first, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0)
                        }
                        .map_err(|e| LoadError::Sys("cannot map a segment", e))?;
                        (dst + len, dst + len)
                    }
                    Err(e) => return Err(LoadError::Sys("cannot map a segment", e)),
                }
            } else {
                (dst + len, dst + len) // no whole page inside: copy it all below
            }
        } else {
            (dst + len, dst + len)
        };
        // Copy what was not mapped: the head [dst, head_end) and the tail [tail_start, end).
        for (from, to) in [(dst, head_end), (tail_start.max(head_end), dst + len)] {
            if to > from {
                // SAFETY: [from, to) lies inside the read-write span reserved above, which
                // nothing else references.
                let buf = unsafe { core::slice::from_raw_parts_mut(from as *mut u8, to - from) };
                sys::pread_exact(fd, buf, p.offset + (from - dst) as u64)
                    .map_err(|e| LoadError::Sys("cannot read a segment", e))?;
            }
        }
    }
    Ok(())
}

/// Whether executable file mappings work here (cleared at the first refusal).
static CODE_MAPPABLE: AtomicBool = AtomicBool::new(true);

fn code_mappable() -> bool {
    CODE_MAPPABLE.load(Ordering::Relaxed)
}

fn prot_of(flags: u32) -> u32 {
    let mut prot = PROT_NONE;
    if flags & elf::PF_R != 0 {
        prot |= PROT_READ;
    }
    if flags & elf::PF_W != 0 {
        prot |= PROT_WRITE;
    }
    if flags & elf::PF_X != 0 {
        prot |= PROT_EXEC;
    }
    prot
}

/// Gives each segment its protection. Where two segments share a page (binaries linked for
/// smaller pages than the device uses), that page gets the union of both, so code is never
/// left non-executable and data never read-only.
fn protect_segments(
    phdrs: &[Phdr],
    base: usize,
    lo: usize,
    hi: usize,
    page: usize,
) -> Result<(), LoadError> {
    // SAFETY: the span belongs to the guest image only; nothing in the loader points into it.
    unsafe { sys::mprotect(base + lo, hi - lo, PROT_NONE) }
        .map_err(|e| LoadError::Sys("mprotect", e))?;

    let mut prev: Option<(usize, usize, u32)> = None; // (start, end, prot) of the last segment
    for p in phdrs.iter().filter(|p| p.kind == elf::PT_LOAD) {
        let start = align_down(base + p.vaddr as usize, page);
        let end = align_up(base + (p.vaddr + p.memsz) as usize, page)
            .ok_or(LoadError::Unsupported("segment overflows"))?;
        let prot = prot_of(p.flags);
        // SAFETY: as above; the range is inside the reserved span.
        unsafe { sys::mprotect(start, end - start, prot) }
            .map_err(|e| LoadError::Sys("cannot set segment protection", e))?;
        if let Some((_, prev_end, prev_prot)) = prev {
            if start < prev_end {
                // SAFETY: as above.
                unsafe { sys::mprotect(start, prev_end.min(end) - start, prot | prev_prot) }
                    .map_err(|e| LoadError::Sys("cannot set shared-page protection", e))?;
            }
        }
        prev = Some((start, end, prot));
    }
    Ok(())
}

/// Virtual address of the program header table: `PT_PHDR` when present, else the loaded
/// segment whose file range contains `e_phoff`.
fn phdr_address(h: &Header, phdrs: &[Phdr]) -> Option<usize> {
    if let Some(p) = phdrs.iter().find(|p| p.kind == elf::PT_PHDR) {
        return Some(p.vaddr as usize);
    }
    let table_end = h.phoff + (h.phnum as u64) * elf::PHDR_SIZE as u64;
    phdrs
        .iter()
        .find(|p| p.kind == elf::PT_LOAD && p.offset <= h.phoff && table_end <= p.offset + p.filesz)
        .map(|p| (p.vaddr + (h.phoff - p.offset)) as usize)
}
