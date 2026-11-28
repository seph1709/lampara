#!/usr/bin/env python3
"""Records what real programs write to a terminal, for the emulator's differential tests.

Each scene runs a program under Lampara's loader on a real pseudo-terminal (80x24,
TERM=xterm-256color), types its keys with pauses, and saves every byte the program wrote.
The reference screen for those bytes comes from tmux (see reference.sh); the emulator must
produce the same screen (TerminalEmulatorTest).

usage: record.py <loader> <rootfs> <out-dir>
"""
import fcntl
import os
import pty
import select
import struct
import sys
import termios
import time

ROWS, COLS = 24, 80

# name: (argv inside Ubuntu, [(delay seconds, keys to type)], seconds to keep recording)
SCENES = {
    "vim": (["vim", "-u", "/usr/share/vim/vim91/defaults.vim", "-c", "syntax on", "/etc/os-release"],
            [(1.2, b"jj"), (0.3, b"ohello from lampara\x1b"), (0.3, b"G"), (0.3, b":set number\r")], 1.0),
    "less": (["less", "/etc/services"], [(1.0, b" "), (0.3, b"/http\r")], 0.8),
    "nano": (["nano", "/etc/os-release"], [(1.2, b"\x0e\x0e"), (0.3, b"typed")], 0.8),
    "top": (["top", "-d", "5"], [], 1.5),
    "htop": (["htop", "-d", "50"], [], 2.0),
    "colors": (["bash", "--norc", "-c",
                r"""for i in $(seq 0 15); do printf '\e[48;5;%sm  ' $i; done; printf '\e[0m\n';
for i in $(seq 16 51); do printf '\e[38;5;%sm#' $i; done; printf '\e[0m\n';
printf '\e[38;2;255;100;0mtruecolor\e[0m \e[1mbold\e[0m \e[3mitalic\e[0m \e[4munder\e[0m \e[7minverse\e[0m \e[9mstrike\e[0m\n';
printf 'wide: 漢字かな 한국어 emoji: 🚀✅ end\n';
printf '\e(0lqqqqk\nx    x\nmqqqqj\e(B\n';
printf 'tab\there\tand\there\n';
printf 'progress 10%%\rprogress 50%%\rprogress 100%%\n';
printf '%s' "$(printf 'w%.0s' $(seq 1 100))"; printf '\n';
printf 'abc\e[2Dxy\e[K!\n'; printf '\e[5;20Hplaced\e[10;1H';
sleep 0.5"""], [], 1.0),
    "bash": (["bash", "--norc", "-i"],
             [(0.8, b"echo one two three"), (0.2, b"\x7f\x7f\x7f\x7f\x7fFOUR\r"),
              (0.3, b"printf 'line %s\\n' 1 2 3\r"), (0.3, b"\x1b[A\r")], 0.8),
}


def record(loader, rootfs, name, argv, keys, tail, out_dir):
    pid, fd = pty.fork()
    if pid == 0:
        env = {"PATH": "/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin", "HOME": "/root",
               "TERM": "xterm-256color", "LANG": "C.UTF-8", "COLUMNS": str(COLS), "LINES": str(ROWS)}
        prog = argv[0] if argv[0].startswith("/") else "/usr/bin/" + argv[0]
        os.execve(loader, [loader, "--root", rootfs, prog] + argv[1:], env)
    fcntl.ioctl(fd, termios.TIOCSWINSZ, struct.pack("HHHH", ROWS, COLS, 0, 0))
    out = bytearray()

    def drain(seconds):
        end = time.time() + seconds
        while time.time() < end:
            r, _, _ = select.select([fd], [], [], 0.05)
            if r:
                try:
                    chunk = os.read(fd, 65536)
                except OSError:
                    return False
                if not chunk:
                    return False
                out.extend(chunk)
        return True

    for delay, data in keys:
        if not drain(delay):
            break
        os.write(fd, data)
    drain(tail)
    try:
        os.kill(pid, 9)
    except ProcessLookupError:
        pass
    os.waitpid(pid, 0)
    with open(os.path.join(out_dir, name + ".bin"), "wb") as f:
        f.write(out)
    print(f"{name}: {len(out)} bytes")


def main():
    loader, rootfs, out_dir = sys.argv[1:4]
    os.makedirs(out_dir, exist_ok=True)
    only = sys.argv[4:]
    for name, (argv, keys, tail) in SCENES.items():
        if not only or name in only:
            record(loader, rootfs, name, argv, keys, tail, out_dir)


if __name__ == "__main__":
    main()
