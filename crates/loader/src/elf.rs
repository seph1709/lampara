//! The parts of the ELF64 format the loader reads, decoded field by field from little-endian
//! bytes (no pointer casts, so no alignment or validity assumptions about file contents).

pub const EHDR_SIZE: usize = 64;
pub const PHDR_SIZE: usize = 56;
/// Upper bound on program headers accepted; real programs have about 10-15.
pub const MAX_PHDRS: usize = 64;

pub const ET_EXEC: u16 = 2;
pub const ET_DYN: u16 = 3;

pub const PT_LOAD: u32 = 1;
pub const PT_INTERP: u32 = 3;
pub const PT_PHDR: u32 = 6;

pub const PF_X: u32 = 1;
pub const PF_W: u32 = 2;
pub const PF_R: u32 = 4;

#[cfg(target_arch = "x86_64")]
pub const EM_HOST: u16 = 62; // EM_X86_64
#[cfg(target_arch = "aarch64")]
pub const EM_HOST: u16 = 183; // EM_AARCH64

fn u16_at(b: &[u8], at: usize) -> u16 {
    u16::from_le_bytes([b[at], b[at + 1]])
}
fn u32_at(b: &[u8], at: usize) -> u32 {
    u32::from_le_bytes([b[at], b[at + 1], b[at + 2], b[at + 3]])
}
fn u64_at(b: &[u8], at: usize) -> u64 {
    let mut v = [0u8; 8];
    v.copy_from_slice(&b[at..at + 8]);
    u64::from_le_bytes(v)
}

/// The ELF header fields the loader uses.
#[derive(Clone, Copy, Debug)]
pub struct Header {
    pub kind: u16,
    pub machine: u16,
    pub entry: u64,
    pub phoff: u64,
    pub phentsize: u16,
    pub phnum: u16,
}

impl Header {
    /// Decodes and checks the identification bytes: 64-bit, little-endian, ELF version 1.
    pub fn parse(b: &[u8; EHDR_SIZE]) -> Option<Header> {
        let ident_ok = b[0..4] == *b"\x7fELF" && b[4] == 2 /* ELFCLASS64 */ && b[5] == 1 /* ELFDATA2LSB */ && b[6] == 1;
        if !ident_ok {
            return None;
        }
        Some(Header {
            kind: u16_at(b, 16),
            machine: u16_at(b, 18),
            entry: u64_at(b, 24),
            phoff: u64_at(b, 32),
            phentsize: u16_at(b, 54),
            phnum: u16_at(b, 56),
        })
    }
}

/// One program header.
#[derive(Clone, Copy, Debug, Default)]
pub struct Phdr {
    pub kind: u32,
    pub flags: u32,
    pub offset: u64,
    pub vaddr: u64,
    pub filesz: u64,
    pub memsz: u64,
}

impl Phdr {
    pub fn parse(b: &[u8; PHDR_SIZE]) -> Phdr {
        Phdr {
            kind: u32_at(b, 0),
            flags: u32_at(b, 4),
            offset: u64_at(b, 8),
            vaddr: u64_at(b, 16),
            filesz: u64_at(b, 32),
            memsz: u64_at(b, 40),
        }
    }
}
