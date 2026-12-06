//! The game controller (ADR-0025): `/dev/input/event200`, a Linux input device that games
//! read as a gamepad (SDL's GameController, the joystick interface of engines and Wine).
//!
//! Android gives apps no input devices and no uinput. Opening the path connects a Unix socket
//! to lampara's display server (`/tmp/.lampara-display/gamepad` in the rootfs), which writes
//! `struct input_event` records into it: the on-screen controller and any Bluetooth gamepad.
//! Reads, polls and closes are the kernel's own on that socket (nothing traps per event, so
//! input costs a game nothing per frame). Only the device's setup requests (`ioctl` type
//! 'E': capabilities, axis ranges, name, ids) trap; the descriptor is moved into
//! [`PAD_FD_LO`, `PAD_FD_HI`) so the filter can tell it from every other descriptor, as for
//! emulated netlink sockets. `stat` and `access` see a character device.
//!
//! The device describes itself as an Xbox 360 pad (USB 045e:028e, the evdev codes of Linux's
//! xpad driver), the layout every game and SDL's controller database already know.

use syscall_abi::{nr, syscall6, Errno};

use super::filter::{PAD_FD_HI, PAD_FD_LO};

/// The device's path.
pub const PATH: &[u8] = b"/dev/input/event200";
/// The display server's end, inside the rootfs.
const SOCKET: &[u8] = b"/tmp/.lampara-display/gamepad";
/// Where `stat` and `access` on [`PATH`] are answered from: a character device every app
/// may open.
pub const STAT_AS: &[u8] = b"/dev/null\0";
/// The device number shown for it: input major 13, minor 64 + 200.
const MAJOR: u32 = 13;
const MINOR: u32 = 264;

const NAME: &[u8] = b"Lampara Gamepad";

// Linux input codes (linux/input-event-codes.h).
const EV_SYN: usize = 0x00;
const EV_KEY: usize = 0x01;
const EV_ABS: usize = 0x03;
const BUTTONS: [usize; 11] = [
    0x130, // BTN_A
    0x131, // BTN_B
    0x133, // BTN_X
    0x134, // BTN_Y
    0x136, // BTN_TL
    0x137, // BTN_TR
    0x13a, // BTN_SELECT
    0x13b, // BTN_START
    0x13c, // BTN_MODE
    0x13d, // BTN_THUMBL
    0x13e, // BTN_THUMBR
];
/// ABS_X, ABS_Y, ABS_Z (left trigger), ABS_RX, ABS_RY, ABS_RZ (right trigger), ABS_HAT0X,
/// ABS_HAT0Y, with their ranges: value, minimum, maximum, fuzz, flat, resolution.
const AXES: [(usize, [i32; 6]); 8] = [
    (0x00, [0, -32768, 32767, 16, 128, 0]),
    (0x01, [0, -32768, 32767, 16, 128, 0]),
    (0x02, [0, 0, 255, 0, 0, 0]),
    (0x03, [0, -32768, 32767, 16, 128, 0]),
    (0x04, [0, -32768, 32767, 16, 128, 0]),
    (0x05, [0, 0, 255, 0, 0, 0]),
    (0x10, [0, -1, 1, 0, 0, 0]),
    (0x11, [0, -1, 1, 0, 0, 0]),
];

fn sys6(n: usize, a: [usize; 6]) -> isize {
    // SAFETY: plain syscalls with our own buffers or the guest's arguments.
    unsafe { syscall6(n, a[0], a[1], a[2], a[3], a[4], a[5]) }
}

fn err(e: Errno) -> isize {
    -(e.0 as isize)
}

/// Whether the NUL-terminated guest string at `ptr` is [`PATH`] (no allocation, at most its
/// length plus one byte read).
///
/// # Safety
/// `ptr` is a path argument of a trapped call (NULL or a readable C string).
pub unsafe fn is_path(ptr: usize) -> bool {
    if ptr == 0 {
        return false;
    }
    for (i, &b) in PATH.iter().enumerate() {
        // SAFETY: read up to the first difference or NUL, inside the guest's string.
        if unsafe { *((ptr + i) as *const u8) } != b {
            return false;
        }
    }
    // SAFETY: as above; the byte after a full match.
    unsafe { *((ptr + PATH.len()) as *const u8) == 0 }
}

/// Opens the device: a socket connected to the display server, moved into the pad range.
pub fn open(root: &[u8], flags: usize) -> isize {
    const AF_UNIX: usize = 1;
    const SOCK_STREAM: usize = 1;
    const SOCK_CLOEXEC: usize = 0o2_000_000;
    const O_NONBLOCK: usize = 0o4000;
    const O_CLOEXEC: usize = 0o2_000_000;
    // struct sockaddr_un: the family, then the host path of the server's socket.
    let mut addr = [0u8; 110];
    addr[0] = AF_UNIX as u8;
    let len = root.len() + SOCKET.len();
    if len + 1 > addr.len() - 2 {
        return err(Errno::ENAMETOOLONG);
    }
    addr[2..2 + root.len()].copy_from_slice(root);
    addr[2 + root.len()..2 + len].copy_from_slice(SOCKET);
    let fd = sys6(nr::SOCKET, [AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, 0, 0, 0]);
    if fd < 0 {
        return fd;
    }
    let r = sys6(nr::CONNECT, [fd as usize, addr.as_ptr() as usize, 2 + len + 1, 0, 0, 0]);
    if r < 0 {
        let _ = sys6(nr::CLOSE, [fd as usize, 0, 0, 0, 0, 0]);
        // No display server (no game screen): no such device.
        return err(Errno::ENOENT);
    }
    const F_DUPFD: usize = 0;
    const F_DUPFD_CLOEXEC: usize = 1030;
    const F_SETFL: usize = 4;
    let cmd = if flags & O_CLOEXEC != 0 { F_DUPFD_CLOEXEC } else { F_DUPFD };
    let moved = sys6(nr::FCNTL, [fd as usize, cmd, PAD_FD_LO as usize, 0, 0, 0]);
    let _ = sys6(nr::CLOSE, [fd as usize, 0, 0, 0, 0, 0]);
    if moved < 0 {
        return moved;
    }
    if moved as u32 >= PAD_FD_HI {
        let _ = sys6(nr::CLOSE, [moved as usize, 0, 0, 0, 0, 0]);
        return err(Errno(24)); // EMFILE: every pad slot is open
    }
    if flags & O_NONBLOCK != 0 {
        let _ = sys6(nr::FCNTL, [moved as usize, F_SETFL, O_NONBLOCK, 0, 0, 0]);
    }
    moved
}

fn is_pad_fd(fd: usize) -> bool {
    (PAD_FD_LO as usize..PAD_FD_HI as usize).contains(&fd)
}

/// `ioctl` on a pad descriptor: the input device's requests answered, anything else (FIONREAD,
/// FIONBIO, ...) is the socket's own. None: not a pad.
pub fn ioctl(a: [usize; 6]) -> Option<isize> {
    if !is_pad_fd(a[0]) {
        return None;
    }
    let cmd = a[1] as u32;
    if (cmd >> 8) & 0xff != b'E' as u32 {
        return Some(sys6(nr::IOCTL, a));
    }
    let number = (cmd & 0xff) as usize;
    let size = ((cmd >> 16) & 0x3fff) as usize;
    let out = a[2];
    if out == 0 && number != 0x90 && number != 0xa0 {
        return Some(err(Errno::EFAULT));
    }
    // SAFETY: the guest passed `out` as the request's buffer of `size` bytes (the size is
    // part of the request number, as the kernel trusts it too).
    let fill = |bytes: &[u8]| -> isize {
        let n = bytes.len().min(size);
        unsafe {
            core::ptr::write_bytes(out as *mut u8, 0, size);
            core::ptr::copy_nonoverlapping(bytes.as_ptr(), out as *mut u8, n);
        }
        n as isize
    };
    let r = match number {
        // EVIOCGVERSION
        0x01 => {
            // SAFETY: an int out-parameter.
            unsafe { (out as *mut i32).write_unaligned(0x010001) };
            0
        }
        // EVIOCGID: bus USB, Microsoft, Xbox 360 pad, version 0x0114 (xpad's)
        0x02 => {
            let id: [u16; 4] = [0x03, 0x045e, 0x028e, 0x0114];
            // SAFETY: struct input_id, four u16.
            unsafe { core::ptr::copy_nonoverlapping(id.as_ptr() as *const u8, out as *mut u8, 8) };
            0
        }
        // EVIOCGNAME: the name and its NUL
        0x06 => {
            let mut name = [0u8; 32];
            name[..NAME.len()].copy_from_slice(NAME);
            fill(&name[..NAME.len() + 1])
        }
        // EVIOCGPHYS, EVIOCGUNIQ: none
        0x07 | 0x08 => err(Errno::ENOENT),
        // EVIOCGPROP, EVIOCGKEY, EVIOCGLED, EVIOCGSND, EVIOCGSW: nothing set, nothing held
        0x09 | 0x18 | 0x19 | 0x1a | 0x1b => fill(&[]),
        // EVIOCGBIT(type): the event types, buttons and axes it has
        0x20..=0x3f => {
            let mut bits = [0u8; 96]; // KEY_MAX 0x2ff: 768 bits
            let used = match number - 0x20 {
                0 => {
                    for t in [EV_SYN, EV_KEY, EV_ABS] {
                        bits[t / 8] |= 1 << (t % 8);
                    }
                    8
                }
                EV_KEY => {
                    for b in BUTTONS {
                        bits[b / 8] |= 1 << (b % 8);
                    }
                    96
                }
                EV_ABS => {
                    for (x, _) in AXES {
                        bits[x / 8] |= 1 << (x % 8);
                    }
                    8
                }
                _ => 8,
            };
            fill(&bits[..used])
        }
        // EVIOCGABS(axis): its range (value at rest)
        0x40..=0x7f => match AXES.iter().find(|(x, _)| *x == number - 0x40) {
            Some((_, info)) => {
                let mut b = [0u8; 24];
                for (i, v) in info.iter().enumerate() {
                    b[i * 4..i * 4 + 4].copy_from_slice(&v.to_ne_bytes());
                }
                fill(&b);
                0
            }
            None => err(Errno::EINVAL),
        },
        // EVIOCGEFFECTS: no force feedback
        0x84 => {
            // SAFETY: an int out-parameter.
            unsafe { (out as *mut i32).write_unaligned(0) };
            0
        }
        // EVIOCGRAB, EVIOCREVOKE, EVIOCSCLOCKID: accepted (one reader per socket anyway)
        0x90 | 0x91 | 0xa0 => 0,
        // EVIOCSABS and others that set: accepted and ignored
        0xc0..=0xff => 0,
        _ => err(Errno::EINVAL),
    };
    Some(r)
}

/// After `stat` answered from [`STAT_AS`] (`struct stat` at `buf`): the device's number.
///
/// # Safety
/// `buf` is the guest's `struct stat`, just filled.
pub unsafe fn stat_rdev(buf: usize) {
    #[cfg(target_arch = "x86_64")]
    const RDEV: usize = 40;
    #[cfg(target_arch = "aarch64")]
    const RDEV: usize = 32;
    // glibc's makedev
    let dev = ((MAJOR as u64 & 0xfff) << 8) | ((MINOR as u64 & 0xffff_ff00) << 12) | (MINOR as u64 & 0xff);
    // SAFETY: inside the guest's struct stat.
    unsafe { ((buf + RDEV) as *mut u64).write_unaligned(dev) };
}

/// After `statx` answered from [`STAT_AS`]: the device's number (stx_rdev_major, _minor).
///
/// # Safety
/// `buf` is the guest's `struct statx`, just filled.
pub unsafe fn statx_rdev(buf: usize) {
    // SAFETY: inside the guest's struct statx.
    unsafe {
        ((buf + 128) as *mut u32).write_unaligned(MAJOR);
        ((buf + 132) as *mut u32).write_unaligned(MINOR);
    }
}
