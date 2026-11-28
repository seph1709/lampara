#!/usr/bin/env python3
"""Fails if any Linux syscall that takes a path is neither translated nor deliberately refused
by the runtime. The list comes from the kernel's syscall definitions (arguments of type
`const char __user *` naming a file, plus bind/connect, whose Unix-socket address holds one).

Why: an untranslated path call silently uses the host's filesystem. On an Ubuntu desktop the
host has the same paths, so tests pass; on a phone the call fails (apt's statfs did)."""
import pathlib, re, sys

PATH_SYSCALLS = """open openat openat2 creat stat lstat newfstatat statx statfs access faccessat faccessat2
readlink readlinkat chdir chroot execve execveat truncate mkdir mkdirat rmdir rename renameat renameat2
link linkat unlink unlinkat symlink symlinkat mknod mknodat chmod fchmodat fchmodat2 chown lchown fchownat
utime utimes futimesat utimensat getxattr lgetxattr setxattr lsetxattr listxattr llistxattr removexattr
lremovexattr getxattrat setxattrat listxattrat removexattrat file_getattr file_setattr inotify_add_watch
fanotify_mark name_to_handle_at mount umount2 pivot_root swapon swapoff acct quotactl uselib open_tree
move_mount fsconfig mount_setattr open_tree_attr bind connect""".split()

root = pathlib.Path(__file__).resolve().parent.parent
src = (root / "crates/loader/src/runtime/filter.rs").read_text()
trapped = {n.lower() for n in re.findall(r"(?:nr|unified)::([A-Z0-9_]+)", src)}
missing = [n for n in PATH_SYSCALLS if n not in trapped]
if missing:
    print("path syscalls not handled by the runtime:", " ".join(missing))
    sys.exit(1)
print(f"all {len(PATH_SYSCALLS)} path syscalls handled")
