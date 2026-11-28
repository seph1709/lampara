//! Error reporting to stderr without allocation or formatting machinery.

use core::ffi::CStr;

use syscall_abi::{write_all, Errno};

const STDERR: i32 = 2;
/// Exit status for "could not start the program", matching shells' "command not executable".
pub const EXIT_LOAD_FAILED: i32 = 126;

fn put(bytes: &[u8]) {
    let _ = write_all(STDERR, bytes);
}

fn put_decimal(mut n: u32) {
    let mut buf = [0u8; 10];
    let mut i = buf.len();
    loop {
        i -= 1;
        buf[i] = b'0' + (n % 10) as u8;
        n /= 10;
        if n == 0 {
            break;
        }
    }
    put(&buf[i..]);
}

/// `gloader: <what>: <path> (errno N)` and exit 126.
pub fn fail(what: &str, path: Option<&CStr>, errno: Option<Errno>) -> ! {
    put(b"gloader: ");
    put(what.as_bytes());
    if let Some(path) = path {
        put(b": ");
        put(path.to_bytes());
    }
    if let Some(Errno(n)) = errno {
        put(b" (errno ");
        put_decimal(n);
        put(b")");
    }
    put(b"\n");
    syscall_abi::exit_group(EXIT_LOAD_FAILED)
}

pub fn usage() -> ! {
    put(b"usage: libgloader.so [--root <dir>] <program> [args...]\n");
    syscall_abi::exit_group(2)
}
