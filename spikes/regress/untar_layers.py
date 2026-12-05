#!/usr/bin/env python3
# Two image layers for the engine's unpacker (spikes/guest/docker/untar.c): writes
# lower.tar (gzip) and upper.tar (PAX) into the directory given. desktop-tests.sh unpacks
# both in order and checks the result.
import io, os, sys, tarfile

out = sys.argv[1]

def add(t, name, kind="file", data=b"", mode=0o644, uid=0, gid=0, link="", mtime=1700000000):
    i = tarfile.TarInfo(name)
    i.mode, i.uid, i.gid, i.mtime = mode, uid, gid, mtime
    if kind == "dir":
        i.type = tarfile.DIRTYPE
    elif kind == "sym":
        i.type, i.linkname = tarfile.SYMTYPE, link
    elif kind == "hard":
        i.type, i.linkname = tarfile.LNKTYPE, link
    else:
        i.size = len(data)
    t.addfile(i, io.BytesIO(data) if kind == "file" else None)

with tarfile.open(os.path.join(out, "lower.tar"), "w:gz", format=tarfile.GNU_FORMAT) as t:
    add(t, "usr", "dir", mode=0o755)
    add(t, "usr/lib", "dir", mode=0o755)
    add(t, "lib", "sym", link="usr/lib")                  # relative link to a directory
    add(t, "abs", "sym", link="/usr/lib")                 # absolute link to a directory
    add(t, "home", "dir", mode=0o755)
    add(t, "home/app", "dir", mode=0o750, uid=1000, gid=1000)
    add(t, "home/app/owned.txt", data=b"mine\n", mode=0o640, uid=1000, gid=1001)
    add(t, "bin", "dir", mode=0o755)
    add(t, "bin/suid", data=b"#!/bin/sh\n", mode=0o4755)
    add(t, "gone.txt", data=b"x")
    add(t, "gonedir", "dir")
    add(t, "gonedir/inner", data=b"x")
    add(t, "opq", "dir")
    add(t, "opq/old1", data=b"old")
    add(t, "opq/olddir", "dir")
    add(t, "opq/olddir/f", data=b"old")
    add(t, "was-file", data=b"file")
    add(t, "was-dir", "dir")
    add(t, "was-dir/f", data=b"f")
    add(t, "./dot/./slash//name.txt", data=b"dots\n")
    add(t, "../escape.txt", data=b"never")              # refused
    add(t, "d" * 60 + "/" + "e" * 60 + "/" + "gnu-long-name.txt", data=b"gnu\n")
    add(t, "ro", "dir", mode=0o555)                     # read-only, with its own files
    add(t, "ro/inside", data=b"ro\n", mode=0o444)
    add(t, "ro-later", "dir", mode=0o555)               # read-only, written by the next layer
    add(t, "ro-later/old", data=b"old")

with tarfile.open(os.path.join(out, "upper.tar"), "w", format=tarfile.PAX_FORMAT) as t:
    add(t, "lib/through-rel.txt", data=b"rel\n")         # into usr/lib through the link
    add(t, "abs/through-abs.txt", data=b"abs\n")         # into usr/lib, not the host's /usr/lib
    add(t, ".wh.gone.txt")
    add(t, ".wh.gonedir")
    add(t, "opq/new-before", data=b"new")               # this layer's, before the marker: kept
    add(t, "opq/.wh..wh..opq")
    add(t, "opq/new-after", data=b"new")
    add(t, "was-file", "dir", mode=0o700)
    add(t, "was-dir", data=b"now a file\n")
    add(t, "ro-later/new", data=b"new\n")            # into the earlier layer's 0555 directory
    add(t, "ro-later/.wh.old")
    add(t, "hard-target", data=b"same\n", mode=0o600, uid=7, gid=8)
    add(t, "hard-link", "hard", link="hard-target")
    add(t, "p" * 120 + "/" + "q" * 120 + ".txt", data=b"pax\n", uid=123456, gid=654321)
