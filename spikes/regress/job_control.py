#!/usr/bin/env python3
"""Interactive bash on a real pty under the loader: 40 commands, none may be Stopped (a lost
SIGTTOU block made jobs stop when they ran before bash handed them the terminal).
usage: job_control.py <loader> <rootfs>"""
import os, pty, select, sys, time
loader, root = sys.argv[1], sys.argv[2]
pid, fd = pty.fork()
if pid == 0:
    os.execve(loader, [loader, "--root", root, "/bin/bash", "-i"], {"PATH": "/usr/bin:/bin", "HOME": "/root", "TERM": "xterm-256color"})
out = bytearray()
def drain(t):
    end = time.time() + t
    while time.time() < end:
        r, _, _ = select.select([fd], [], [], 0.05)
        if r:
            try: out.extend(os.read(fd, 65536))
            except OSError: return
drain(1.0)
for i in range(40):
    os.write(fd, b"id >/dev/null; head -1 /etc/hostname >/dev/null\r")
    drain(0.08)
os.write(fd, b"echo JOBS-DONE; exit\r")
drain(2.0)
text = out.decode("utf-8", "replace")
print("stopped jobs:", text.count("Stopped"), "| finished:", "JOBS-DONE" in text)
