//! The process entry point. The kernel jumps here with the initial stack pointer pointing at
//! `argc`. Before any Rust code that may touch relocated data runs, the loader applies its own
//! relocations; addresses are taken PC-relative in assembly so nothing is read through an
//! unrelocated GOT.

use crate::{loader_main, reloc::relocate};

#[cfg(target_arch = "x86_64")]
core::arch::global_asm!(
    ".globl _start",
    ".weak _DYNAMIC",
    ".type _start, @function",
    "_start:",
    "xor ebp, ebp",
    "mov r12, rsp",              // keep the initial stack pointer (callee-saved)
    "and rsp, -16",
    "lea rdi, [rip + __ehdr_start]",
    "lea rsi, [rip + _DYNAMIC]",
    "call {relocate}",
    "mov rdi, r12",
    "call {main}",
    "ud2",
    relocate = sym relocate,
    main = sym loader_main,
);

#[cfg(target_arch = "aarch64")]
core::arch::global_asm!(
    ".globl _start",
    ".weak _DYNAMIC",
    ".type _start, %function",
    "_start:",
    "mov x29, xzr",
    "mov x30, xzr",
    "mov x19, sp",               // keep the initial stack pointer (callee-saved)
    "mov x9, sp",
    "and x9, x9, #-16",
    "mov sp, x9",
    "adrp x0, __ehdr_start",
    "add x0, x0, :lo12:__ehdr_start",
    "adrp x1, _DYNAMIC",
    "add x1, x1, :lo12:_DYNAMIC",
    "bl {relocate}",
    "mov x0, x19",
    "bl {main}",
    "brk #0",
    relocate = sym relocate,
    main = sym loader_main,
);
