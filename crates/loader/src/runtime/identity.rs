//! Fake identity (fakeroot-style). Guests start as root, which `dpkg` and `apt` expect, but run
//! with the app's real uid. The `set*id` calls succeed and are remembered per process; the
//! `get*id` calls return what was remembered. Android's app filter refuses the real `setuid`
//! and `setgid` (ADR-0006); our filter is installed after it, so our tagged trap wins.
//!
//! State is per process: `fork` copies it with the address space; `execve` passes it to the
//! next loader as `--ids ruid:euid:suid:rgid:egid:sgid[:g1,g2,...]`, supplementary groups
//! included: dropped, `id` showed only the primary group, and a user's `sudo` and `docker`
//! groups were "not active in this terminal".

use core::sync::atomic::{AtomicU32, AtomicUsize, Ordering};

use syscall_abi::Errno;

/// ruid, euid, suid, rgid, egid, sgid; fsuid and fsgid follow euid and egid.
static IDS: [AtomicU32; 6] = [const { AtomicU32::new(0) }; 6];
static FSUID: AtomicU32 = AtomicU32::new(0);
static FSGID: AtomicU32 = AtomicU32::new(0);
const MAX_GROUPS: usize = 32;
static GROUPS: [AtomicU32; MAX_GROUPS] = [const { AtomicU32::new(0) }; MAX_GROUPS];
static NGROUPS: AtomicUsize = AtomicUsize::new(1);

const R: usize = 0;
const E: usize = 1;
const S: usize = 2;
const UID: usize = 0;
const GID: usize = 3;
/// "-1: leave unchanged", as the kernel reads it.
const KEEP: u32 = u32::MAX;

fn get(i: usize) -> u32 {
    IDS[i].load(Ordering::Relaxed)
}
fn set(i: usize, v: u32) {
    if v != KEEP {
        IDS[i].store(v, Ordering::Relaxed);
    }
}

/// Restores ids passed by the parent loader (`a:b:c:d:e:f[:g1,g2,...]`, decimal). Without
/// the group list, the groups are the effective gid alone.
pub fn restore(spec: &[u8]) -> Result<(), Errno> {
    fn number(part: &[u8]) -> Result<u32, Errno> {
        if part.is_empty() || part.len() > 10 || !part.iter().all(u8::is_ascii_digit) {
            return Err(Errno::EINVAL);
        }
        let v = part.iter().fold(0u64, |v, &b| v * 10 + (b - b'0') as u64);
        u32::try_from(v).map_err(|_| Errno::EINVAL)
    }
    let mut vals = [0u32; 6];
    let mut n = 0;
    let mut groups: Option<&[u8]> = None;
    for part in spec.split(|&b| b == b':') {
        if n == 6 {
            if groups.is_some() {
                return Err(Errno::EINVAL);
            }
            groups = Some(part);
            continue;
        }
        vals[n] = number(part)?;
        n += 1;
    }
    if n != 6 {
        return Err(Errno::EINVAL);
    }
    let mut list = [0u32; MAX_GROUPS];
    let mut count = 0;
    match groups {
        Some(g) if !g.is_empty() => {
            for part in g.split(|&b| b == b',') {
                if count == MAX_GROUPS {
                    return Err(Errno::EINVAL);
                }
                list[count] = number(part)?;
                count += 1;
            }
        }
        Some(_) => {} // an empty list: setgroups(0, NULL) before the exec
        None => {
            list[0] = vals[GID + E];
            count = 1;
        }
    }
    for (i, v) in vals.iter().enumerate() {
        IDS[i].store(*v, Ordering::Relaxed);
    }
    FSUID.store(vals[UID + E], Ordering::Relaxed);
    FSGID.store(vals[GID + E], Ordering::Relaxed);
    for (i, g) in list.iter().take(count).enumerate() {
        GROUPS[i].store(*g, Ordering::Relaxed);
    }
    NGROUPS.store(count, Ordering::Relaxed);
    Ok(())
}

/// Writes the ids as `a:b:c:d:e:f` into `buf` (NUL-terminated) for the next loader.
/// The ids for the program an exec starts. A set-user-ID program runs with effective and
/// saved uid root, as the kernel would do for a root-owned setuid file; every setuid program
/// Ubuntu ships is root-owned (sudo, su, passwd, chsh, newgrp, pkexec). The real uid stays,
/// so the program knows who called it.
pub fn encode_exec(buf: &mut [u8; EXEC_IDS_LEN], setuid_root: bool) -> &[u8] {
    let mut n = 0;
    for i in 0..6 {
        if i > 0 {
            buf[n] = b':';
            n += 1;
        }
        let mut digits = [0u8; 10];
        let mut d = 0;
        let mut v = if setuid_root && (i == UID + E || i == UID + S) { 0 } else { get(i) };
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
            buf[n] = digits[d];
            n += 1;
        }
    }
    // The supplementary groups, as the kernel keeps them across an exec.
    buf[n] = b':';
    n += 1;
    for (k, g) in GROUPS.iter().take(NGROUPS.load(Ordering::Relaxed)).enumerate() {
        if k > 0 {
            buf[n] = b',';
            n += 1;
        }
        let mut digits = [0u8; 10];
        let mut d = 0;
        let mut v = g.load(Ordering::Relaxed);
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
            buf[n] = digits[d];
            n += 1;
        }
    }
    buf[n] = 0;
    &buf[..=n]
}

/// Room for the six ids and MAX_GROUPS groups, 10 digits and a separator each, and the NUL.
pub const EXEC_IDS_LEN: usize = (6 + MAX_GROUPS) * 11 + 2;

/// The syscalls this module answers, by kind.
#[derive(Clone, Copy, Debug)]
pub enum Call {
    GetUid,
    GetEuid,
    GetGid,
    GetEgid,
    GetRes { gid: bool },
    SetId { gid: bool },
    SetReId { gid: bool },
    SetResId { gid: bool },
    SetFsId { gid: bool },
    GetGroups,
    SetGroups,
}

/// Answers one identity syscall. Pointers in `a` come from the guest's own call.
///
/// # Safety
/// `getres*id`'s three pointers, and the group lists of `get/setgroups`, must be valid as the
/// kernel would require.
pub unsafe fn answer(call: Call, a: [usize; 6]) -> isize {
    let base = |gid: bool| if gid { GID } else { UID };
    match call {
        Call::GetUid => get(UID + R) as isize,
        Call::GetEuid => get(UID + E) as isize,
        Call::GetGid => get(GID + R) as isize,
        Call::GetEgid => get(GID + E) as isize,
        Call::GetRes { gid } => {
            let b = base(gid);
            for (k, slot) in [R, E, S].iter().enumerate() {
                if a[k] == 0 {
                    return -(Errno::EFAULT.0 as isize);
                }
                // SAFETY: see contract.
                unsafe { (a[k] as *mut u32).write_unaligned(get(b + slot)) };
            }
            0
        }
        Call::SetId { gid } => {
            // As root: real, effective and saved all change.
            let b = base(gid);
            let v = a[0] as u32;
            set(b + R, v);
            set(b + E, v);
            set(b + S, v);
            if gid {
                FSGID.store(v, Ordering::Relaxed)
            } else {
                FSUID.store(v, Ordering::Relaxed)
            }
            0
        }
        Call::SetReId { gid } => {
            let b = base(gid);
            let (r, e) = (a[0] as u32, a[1] as u32);
            if r != KEEP || (e != KEEP && e != get(b + R)) {
                set(b + S, if e != KEEP { e } else { get(b + E) });
            }
            set(b + R, r);
            set(b + E, e);
            0
        }
        Call::SetResId { gid } => {
            let b = base(gid);
            set(b + R, a[0] as u32);
            set(b + E, a[1] as u32);
            set(b + S, a[2] as u32);
            0
        }
        Call::SetFsId { gid } => {
            let cell = if gid { &FSGID } else { &FSUID };
            let old = cell.load(Ordering::Relaxed);
            if a[0] as u32 != KEEP {
                cell.store(a[0] as u32, Ordering::Relaxed);
            }
            old as isize
        }
        Call::GetGroups => {
            let n = NGROUPS.load(Ordering::Relaxed);
            let size = a[0];
            if size == 0 {
                return n as isize;
            }
            if size < n {
                return -(Errno::EINVAL.0 as isize);
            }
            for (i, g) in GROUPS.iter().take(n).enumerate() {
                // SAFETY: the guest's list has room for `size >= n` entries.
                unsafe {
                    (a[1] as *mut u32)
                        .add(i)
                        .write_unaligned(g.load(Ordering::Relaxed))
                };
            }
            n as isize
        }
        Call::SetGroups => {
            let n = a[0].min(MAX_GROUPS);
            for (i, g) in GROUPS.iter().take(n).enumerate() {
                // SAFETY: the guest's list holds `a[0]` entries.
                g.store(
                    unsafe { (a[1] as *const u32).add(i).read_unaligned() },
                    Ordering::Relaxed,
                );
            }
            NGROUPS.store(n, Ordering::Relaxed);
            0
        }
    }
}

/// The app's real uid and gid (what the kernel stores as file owners), read once.
static HOST: [AtomicU32; 2] = [const { AtomicU32::new(u32::MAX) }; 2];

fn host(i: usize, number: usize) -> u32 {
    let v = HOST[i].load(Ordering::Relaxed);
    if v != u32::MAX {
        return v;
    }
    // SAFETY: getuid/getgid take no arguments; from the trampoline they reach the kernel.
    let real = unsafe { syscall_abi::syscall6(number, 0, 0, 0, 0, 0, 0) } as u32;
    HOST[i].store(real, Ordering::Relaxed);
    real
}

/// File ownership as the guest's identity sees it. Every file the guest creates is really
/// owned by the app's uid, while the guest believes it is root (or whoever it switched to).
/// Shown as is, a program's own files look like a stranger's, and ownership checks refuse
/// them: Claude Code ("Temp directory /tmp/claude-0 is owned by uid 1000, expected 0"), git
/// ("dubious ownership"), ssh ("bad owner"). The app's ids are shown as the guest's
/// filesystem ids; other owners are shown unchanged.
///
/// A viewer whose filesystem uid is root sees them as root:root, group included. Package files
/// are root's on real Ubuntu, and a setuid-root program keeps its caller's group (sudo run by
/// `dev` refused "/etc/sudoers.d/dev is owned by gid 1000, should be 0").
pub fn view_owner(uid: u32, gid: u32) -> (u32, u32) {
    let fsuid = FSUID.load(Ordering::Relaxed);
    let u = if uid == host(0, syscall_abi::nr::GETUID) { fsuid } else { uid };
    let g = if gid == host(1, syscall_abi::nr::GETGID) {
        if fsuid == 0 { 0 } else { FSGID.load(Ordering::Relaxed) }
    } else {
        gid
    };
    (u, g)
}

/// Whether the guest's filesystem identity is root (it then expects root's permission
/// override on files it owns; see `handler::as_root`).
pub fn fs_root() -> bool {
    FSUID.load(Ordering::Relaxed) == 0
}

/// The guest's filesystem uid and gid: the owner of a file it creates.
pub fn fs_ids() -> (u32, u32) {
    (FSUID.load(Ordering::Relaxed), FSGID.load(Ordering::Relaxed))
}

/// The guest's effective uid.
pub fn euid() -> u32 {
    IDS[1].load(Ordering::Relaxed)
}

/// The app's real uid: the owner of every file the guest created.
pub fn host_uid() -> u32 {
    host(0, syscall_abi::nr::GETUID)
}

/// The app's real gid.
pub fn host_gid() -> u32 {
    host(1, syscall_abi::nr::GETGID)
}
