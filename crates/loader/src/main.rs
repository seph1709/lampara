//! `gloader`: Lampara's ELF loader, shipped in the APK as `libgloader.so`.
//!
//! Android forbids `execve` of files in an app's data folder (API 29+), but it does run
//! executables from the APK's native library folder. This loader is that executable:
//!
//! ```text
//! libgloader.so [--root <dir> [--tramp <hex>] [--ids <r:e:s:r:e:s>] [--feat <digits>]] <program> [args...]
//! ```
//!
//! It reads the program (and, for a dynamic program, its interpreter `ld.so`) with ordinary
//! file reads, copies their segments into anonymous memory, applies the final page
//! protections, builds the initial stack (argv, envp, auxv) as the kernel would, and jumps to
//! the interpreter's entry point, or the program's for a static one. No file-backed executable
//! mapping is created by the loader, so the SELinux rule against executing app data never
//! applies to it.
//!
//! With `--root`, `<program>` and the interpreter path are resolved inside `<dir>` as if it
//! were `/` (`openat2` with `RESOLVE_IN_ROOT`), so absolute symlinks in an Ubuntu tree resolve
//! within it and nothing escapes it.
//!
//! With `--root`, the guest also runs under the guest runtime (`runtime/`): its own path
//! syscalls are translated into the rootfs. `--tramp <hex>` is passed by the runtime when it
//! re-enters the loader on `execve`, so the new program joins the existing session.

#![no_std]
#![no_main]

mod diag;
mod elf;
mod image;
mod reloc;
mod rt;
mod runtime;
mod stack;
mod start;

use core::ffi::CStr;

use diag::fail;
use image::{LoadError, Loaded, Opener};
use stack::InitialStack;
use syscall_abi::consts::*;
use syscall_abi::Errno;

/// Called from `_start` (see `start.rs`) after the loader has relocated itself.
///
/// # Safety
/// `sp` must point at the process's initial stack as the kernel laid it out.
unsafe extern "C" fn loader_main(sp: *const usize) -> ! {
    // SAFETY: `_start` passes the untouched initial stack pointer.
    let initial = unsafe { InitialStack::parse(sp) };
    let page = initial.page_size();
    runtime::set_debug(initial.env_is(b"LAMPARA_DEBUG", b"1"));
    // Container ports (ADR-0023): "80:8081,443:8443", inherited by the container's programs.
    if let Some(map) = initial.env(b"LAMPARA_PORTS") {
        runtime::set_port_map(map);
    }
    // A container's own loopback address (ADR-0023), "127.x.y.z".
    if let Some(ip) = initial.env(b"LAMPARA_IP") {
        runtime::set_own_ip(ip);
    }
    // Container mounts (ADR-0023): "target=source;…".
    if let Some(binds) = initial.env(b"LAMPARA_BINDS") {
        runtime::set_binds(binds);
    }
    // Read-only paths (`--read-only`, `-v x:/y:ro`) and the container's hostname (ADR-0023).
    if let Some(ro) = initial.env(b"LAMPARA_RO") {
        runtime::set_read_only(ro);
    }
    if let Some(dir) = initial.env(b"LAMPARA_CGROUP") {
        runtime::set_cgroup(dir);
    }
    if let Some(name) = initial.env(b"LAMPARA_HOSTNAME") {
        runtime::set_hostname(name);
    }
    runtime::netlink_like_android(initial.env_is(b"LAMPARA_NETLINK_LIKE_ANDROID", b"1"));
    runtime::procfs::force(initial.env_is(b"LAMPARA_SHIM_PROC", b"1"));

    // Options come first; the program is the first argument after them.
    let mut first = 1;
    let mut root = None;
    let mut tramp = None;
    let mut features = false;
    // The guest's argv[0] when it is not the program's path (`--argv0`): a login shell's "-bash",
    // busybox's applet names through /proc/self/exe, `exec -a`.
    let mut argv0 = None;
    loop {
        match initial.arg(first).map(CStr::to_bytes) {
            Some(b"--root") => {
                let Some(dir) = initial.arg(first + 1) else {
                    diag::usage()
                };
                root = Some(dir);
                first += 2;
            }
            Some(b"--tramp") => {
                let parsed = initial.arg(first + 1).and_then(|h| parse_hex(h.to_bytes()));
                let Some(addr) = parsed else { diag::usage() };
                tramp = Some(addr);
                first += 2;
            }
            Some(b"--origin") => {
                let Some(dir) = initial.arg(first + 1) else { diag::usage() };
                runtime::set_origin(dir.to_bytes());
                first += 2;
            }
            Some(b"--argv0") => {
                let Some(name) = initial.arg(first + 1) else { diag::usage() };
                argv0 = Some(name);
                first += 2;
            }
            Some(b"--feat") => {
                // Probe results from the program that started this one (see path::probe).
                let Some(text) = initial.arg(first + 1) else { diag::usage() };
                features = runtime::restore_features(text.to_bytes());
                first += 2;
            }
            Some(b"--ids") => {
                let ok = initial
                    .arg(first + 1)
                    .is_some_and(|ids| runtime::identity::restore(ids.to_bytes()).is_ok());
                if !ok {
                    diag::usage();
                }
                first += 2;
            }
            _ => break,
        }
    }

    // Joining a session: the inherited filter traps path syscalls from anywhere but the
    // trampoline, so it must exist before the loader makes any of them.
    if let Some(addr) = tramp {
        if root.is_none() {
            diag::usage();
        }
        if let Err(e) = runtime::join_trampoline(addr, page) {
            fail("cannot map the session trampoline", None, Some(e));
        }
    }

    // After joining (rt_sigaction is a trapped call), before anything Android might refuse.
    // Android's app filter answers some syscalls (rseq, clone3 on Android 12) with SIGSYS
    // instead of ENOSYS; catch those for the loader's own calls and for the guest's.
    if let Err(e) = runtime::install_platform_handler() {
        fail("cannot install the SIGSYS handler", None, Some(e));
    }

    let root_fd = root.map(|dir| {
        let fd = match syscall_abi::openat(AT_FDCWD, dir, O_PATH | O_DIRECTORY | O_CLOEXEC, 0) {
            Ok(fd) => fd,
            Err(e) => fail("cannot open root directory", Some(dir), Some(e)),
        };
        // The runtime keeps this descriptor for the life of the process.
        let fd = match runtime::park_root_fd(fd) {
            Ok(fd) => fd,
            Err(e) => fail("cannot move the root descriptor", Some(dir), Some(e)),
        };
        // Which path-resolution features this kernel (and Android's filter) allow; decided
        // here, outside the signal handler (ADR-0007).
        if !features {
            runtime::probe(fd, initial.env_is(b"LAMPARA_NO_OPENAT2", b"1"));
        }
        fd
    });
    let opener = root_fd.map_or(Opener::Host, Opener::InRoot);

    let Some(program) = initial.arg(first) else {
        diag::usage()
    };
    let main = load_or_fail(opener, program, page);

    let interp = main.interp.as_ref().map(|path| {
        let loaded = load_or_fail(opener, path.as_cstr(), page);
        if loaded.interp.is_some() {
            fail(
                "interpreter itself asks for an interpreter",
                Some(path.as_cstr()),
                Some(Errno::ENOEXEC),
            );
        }
        loaded.image
    });

    // With a root, the guest runs under the runtime: path syscalls are translated.
    if let Some(fd) = root_fd {
        let mut loader_path = runtime::PathBuf::new();
        if let Err(e) = read_self_exe(&mut loader_path) {
            fail("cannot find the loader's own path", None, Some(e));
        }
        let session = match tramp {
            Some(trampoline) => runtime::Session::Joined { trampoline },
            None => runtime::Session::New {
                random: initial.random(),
            },
        };
        // An Android program: its interpreter is Android's linker, a host path (ADR-0024).
        let android = main
            .interp
            .as_ref()
            .is_some_and(|i| runtime::is_host_path(i.as_cstr().to_bytes()));
        if let Err(e) = runtime::start(session, fd, loader_path.as_cstr(), program, android, page) {
            fail("cannot start the guest runtime", Some(program), Some(e));
        }
    }

    name_process(program);

    // SAFETY: every image is fully mapped with final protections; `initial` is still the
    // live kernel stack; nothing here returns.
    unsafe { stack::start_guest(&initial, first, &main.image, interp.as_ref(), program, argv0) }
}

fn parse_hex(s: &[u8]) -> Option<usize> {
    let digits = s.strip_prefix(b"0x")?;
    if digits.is_empty() || digits.len() > 16 {
        return None;
    }
    let mut v = 0usize;
    for &b in digits {
        let d = match b {
            b'0'..=b'9' => b - b'0',
            b'a'..=b'f' => b - b'a' + 10,
            _ => return None,
        };
        v = (v << 4) | d as usize;
    }
    Some(v)
}

fn read_self_exe(out: &mut runtime::PathBuf) -> Result<(), Errno> {
    let mut buf = [0u8; 4096];
    // SAFETY: readlinkat writes at most buf.len() - 1 bytes into `buf`.
    let n = syscall_abi::check(unsafe {
        syscall_abi::syscall6(
            syscall_abi::nr::READLINKAT,
            AT_FDCWD as isize as usize,
            c"/proc/self/exe".as_ptr() as usize,
            buf.as_mut_ptr() as usize,
            buf.len() - 1,
            0,
            0,
        )
    })?;
    out.push(&buf[..n])
}

fn load_or_fail(opener: Opener, path: &CStr, page: usize) -> Loaded {
    match image::load(opener, path, page) {
        Ok(loaded) => loaded,
        Err(LoadError::Sys(what, errno)) => fail(what, Some(path), Some(errno)),
        Err(LoadError::NotElf) => fail("not an ELF file", Some(path), Some(Errno::ENOEXEC)),
        Err(LoadError::Unsupported(why)) => fail(why, Some(path), Some(Errno::ENOEXEC)),
    }
}

/// The process's name (`/proc/self/comm`: `ps`, `top`, `pgrep`, `pidof`, `killall`) is the
/// program's, as after a real exec; otherwise every guest process is named after the loader.
fn name_process(program: &core::ffi::CStr) {
    const PR_SET_NAME: usize = 15;
    let path = program.to_bytes();
    let base = path.rsplit(|&b| b == b'/').next().unwrap_or(path);
    let mut name = [0u8; 16]; // the kernel keeps 15 bytes and a NUL
    let n = base.len().min(15);
    name[..n].copy_from_slice(&base[..n]);
    // SAFETY: prctl reads a NUL-terminated name from our buffer.
    unsafe { syscall_abi::syscall6(syscall_abi::nr::PRCTL, PR_SET_NAME, name.as_ptr() as usize, 0, 0, 0, 0) };
}
