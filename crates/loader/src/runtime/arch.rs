//! Architecture-specific pieces of the runtime: the seccomp audit arch value, where the
//! syscall arguments, result and signal mask live in the kernel's `ucontext`, and the signal
//! return trampoline. Offsets are the kernel's UAPI layouts (`asm/sigcontext.h`,
//! `asm/ucontext.h`), which are stable ABI.

#[cfg(target_arch = "x86_64")]
mod imp {
    pub const AUDIT_ARCH: u32 = 0xC000_003E; // AUDIT_ARCH_X86_64

    // uc_flags(8) uc_link(8) uc_stack(24), then struct sigcontext: r8..r15, rdi, rsi, rbp,
    // rbx, rdx, rax, rcx, rsp, rip, ... (32 u64 = 256 bytes), then uc_sigmask.
    const GREGS: usize = 40;
    const R8: usize = 0;
    const R9: usize = 1;
    const R10: usize = 2;
    const RDI: usize = 8;
    const RSI: usize = 9;
    const RDX: usize = 12;
    const RAX: usize = 13;
    /// Syscall arguments in order: rdi, rsi, rdx, r10, r8, r9.
    pub const ARG_REGS: [usize; 6] = [RDI, RSI, RDX, R10, R8, R9];
    pub const RET_REG: usize = RAX;
    pub const REG_BASE: usize = GREGS;
    pub const SIGMASK: usize = GREGS + 256;

    core::arch::global_asm!(
        ".globl lampara_sigreturn",
        ".type lampara_sigreturn, @function",
        "lampara_sigreturn:",
        "mov eax, 15", // rt_sigreturn (never trapped by the filter)
        "syscall",
        "ud2",
        // lampara_on_stack(a, b, c, f, top): calls f(a, b, c) with the stack at `top`
        // (16-byte aligned), then returns on the original stack.
        ".globl lampara_on_stack",
        ".type lampara_on_stack, @function",
        "lampara_on_stack:",
        "push rbp",
        "mov rbp, rsp",
        "mov rsp, r8",
        "call rcx",
        "mov rsp, rbp",
        "pop rbp",
        "ret",
    );

    #[inline(always)]
    pub fn sp() -> usize {
        let v: usize;
        // SAFETY: reads the stack pointer.
        unsafe { core::arch::asm!("mov {}, rsp", out(reg) v, options(nomem, nostack)) };
        v
    }
}

#[cfg(target_arch = "aarch64")]
mod imp {
    pub const AUDIT_ARCH: u32 = 0xC000_00B7; // AUDIT_ARCH_AARCH64

    // uc_flags(8) uc_link(8) uc_stack(24) uc_sigmask(8) padding to 168, then struct
    // sigcontext aligned to 16 (offset 176): fault_address, regs[31], sp, pc, pstate.
    pub const ARG_REGS: [usize; 6] = [0, 1, 2, 3, 4, 5];
    pub const RET_REG: usize = 0;
    pub const REG_BASE: usize = 184;
    pub const SIGMASK: usize = 40;

    core::arch::global_asm!(
        ".globl lampara_sigreturn",
        ".type lampara_sigreturn, %function",
        "lampara_sigreturn:",
        "mov x8, #139", // rt_sigreturn (never trapped by the filter)
        "svc #0",
        "brk #0",
        // lampara_on_stack(a, b, c, f, top): calls f(a, b, c) with the stack at `top`
        // (16-byte aligned), then returns on the original stack.
        ".globl lampara_on_stack",
        ".type lampara_on_stack, %function",
        "lampara_on_stack:",
        "stp x29, x30, [sp, #-16]!",
        "mov x29, sp",
        "mov sp, x4",
        "blr x3",
        "mov sp, x29",
        "ldp x29, x30, [sp], #16",
        "ret",
    );

    #[inline(always)]
    pub fn sp() -> usize {
        let v: usize;
        // SAFETY: reads the stack pointer.
        unsafe { core::arch::asm!("mov {}, sp", out(reg) v, options(nomem, nostack)) };
        v
    }
}

pub use imp::{sp, AUDIT_ARCH};

extern "C" {
    fn lampara_sigreturn();
    fn lampara_on_stack(a: usize, b: usize, c: usize, f: extern "C" fn(usize, usize, usize), top: usize);
}

/// Calls `f(a, b, c)` on the stack whose top is `top` (16-byte aligned).
///
/// # Safety
/// `top` must be the top of a writable stack large enough for `f`, used by nothing else.
pub unsafe fn on_stack(f: extern "C" fn(usize, usize, usize), a: usize, b: usize, c: usize, top: usize) {
    // SAFETY: see contract.
    unsafe { lampara_on_stack(a, b, c, f, top & !15) }
}

/// Address of the `sa_restorer` that returns from the `SIGSYS` handler.
pub fn sigreturn() -> usize {
    lampara_sigreturn as *const () as usize
}

/// The trapped call's six arguments, read from the saved registers.
///
/// # Safety
/// `ctx` must be the `ucontext` the kernel passed to the handler.
pub unsafe fn args(ctx: *mut u8) -> [usize; 6] {
    let regs = ctx.wrapping_add(imp::REG_BASE) as *const usize;
    // SAFETY: the saved general registers are in the ucontext at REG_BASE.
    imp::ARG_REGS.map(|r| unsafe { regs.add(r).read_unaligned() })
}

/// Sets the value the trapped syscall returns when the handler returns.
///
/// # Safety
/// As for [`args`].
pub unsafe fn set_result(ctx: *mut u8, value: isize) {
    let regs = ctx.wrapping_add(imp::REG_BASE) as *mut usize;
    // SAFETY: the saved result register is in the ucontext at REG_BASE.
    unsafe { regs.add(imp::RET_REG).write_unaligned(value as usize) };
}

/// The signal mask the interrupted code had, which is restored when the handler returns.
///
/// # Safety
/// As for [`args`].
pub unsafe fn saved_mask(ctx: *mut u8) -> u64 {
    // SAFETY: uc_sigmask is a 64-bit kernel sigset at SIGMASK.
    unsafe { (ctx.wrapping_add(imp::SIGMASK) as *const u64).read_unaligned() }
}

/// Sets the mask the interrupted code gets back when the handler returns (sigreturn restores
/// uc_sigmask): the only way a trapped `rt_sigprocmask` can change the guest's mask.
///
/// # Safety
/// As for [`args`].
pub unsafe fn set_saved_mask(ctx: *mut u8, mask: u64) {
    // SAFETY: as for `saved_mask`.
    unsafe { (ctx.wrapping_add(imp::SIGMASK) as *mut u64).write_unaligned(mask) }
}
