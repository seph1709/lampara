# ADR-0013: Root's privileges are emulated for the app's own files

Date: 2026-11-28. Status: accepted. Extends ADR-0008 (fake identity).

## Context

Guests run as root (ADR-0008), but the kernel sees the app's ordinary uid. Programs that are
really root rely on more than the uid number:

- **Permission override (CAP_DAC_OVERRIDE).** dpkg creates `/etc/sudoers.d/README` with mode
  0440, then reopens it for writing to flush it. Installing `sudo` failed: "unable to open
  '/etc/sudoers.d/README.dpkg-new': Permission denied". The same goes for any root program
  writing read-only files, or changing read-only directories (mkdir, rename, unlink, link).
- **Audit.** PAM (`su`, `sudo`, `login`) logs through the kernel audit socket. Android's
  SELinux refuses it to apps with EACCES. libaudit, seeing root, treats that as a failure:
  `su` said "System error".
- **Ownership** (ADR-0011 addendum): files must look like root's own.

## Decision

- **Override.** For a guest whose filesystem uid is root, an EACCES on an app-owned file or
  directory is retried with the missing owner bits added, and the mode is restored right after.
  This covers `open` (the file itself, or its directory when creating) and every
  path-and-directory call through the shared resolvers (mkdir, mknod, unlink, rmdir, rename,
  link, symlink...). `access`/`faccessat` answer as root: read and write always,
  execute when any execute bit is set or it's a directory.
  - Files the app doesn't own get no override; root's power over them can't be emulated.
- **Audit.** `socket(AF_NETLINK, …)` traps by argument (other sockets stay free), and the
  audit protocol gets EPROTONOSUPPORT. That's how a kernel without audit answers, and libaudit
  and PAM treat it as "no auditing here".
- **Hostname.** The app adds `127.0.1.1 <hostname>` to `/etc/hosts` when missing. sudo looks
  the hostname up.
- The desktop device profile (`android_like.c`) refuses audit sockets as SELinux does, so `su`
  reproduces there.

## Consequences

- `apt install sudo` works, and so do `sudo`, `sudo -u nobody` and `su nobody`.
- File owners are recorded. To the kernel every file is the app's.
  - `chown` stores the owner in a `user.lampara.owner` extended attribute, and `stat` shows it.
  - A file with no record is root's, as a distribution's files are.
  - A normal user's new files and directories are recorded as theirs. `open` tries `O_EXCL`
    first to tell a new file from an existing one.
  - Sockets and FIFOs are recorded on their directory, as `user.lampara.owner.<name>`.
  - As on Linux, a normal user cannot give files away (EPERM), and chown clears set-user-ID.
  - Recording starts with a system's first chown (marker `/.lampara/owners`). Systems from
    before get their user's home recorded once by the app.
  - Before this, a normal user saw every file as their own (`/usr/bin/sudo`: "joseph"), and
    chown changed nothing.
- Supplementary groups pass to every program: `--ids` carries them
  (`r:e:s:rg:eg:sg:g1,g2`), and the app starts a user's shell with their `/etc/group`
  memberships. Before, `id` showed only the primary group, and `sudo` and `docker` groups
  were "not active in this terminal".
- Execute-only programs run for every user. The kernel runs a program its caller may execute
  without reading it, but the loader must read it to load it. Fedora's and Rocky's sudo is
  `---s--x--x`, and a normal user's `sudo` failed with "Permission denied". `open_program`
  opens such a file with the owner's read bit added for the one call, for any identity.
  Nothing else gains read access. A desktop check covers it.
- Before the real sudo is installed, `sudo` still works: the minimal images ship without it,
  and guides assume it. The app puts a small one in `/.lampara/bin` (`assets/sudo`), last in
  PATH. The terminal is already root, so it runs the command, takes sudo's usual options
  (`-E -H -i -s -n -k -v -l -b`), and runs `-u <user>` through `su`. For a non-root caller it
  refuses and points to the real sudo. Once the real sudo is installed, it's found first.
- Root writes and changes its read-only files and directories, and their modes are unchanged
  afterwards.
- Checks run in all three desktop modes. The previous runtime fails them.
- The mode is wider for the duration of one call. That's acceptable inside the app's own
  sandbox, where nothing else runs as this uid.
