package dev.lampara.spike;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The Linux distributions Lampara installs, side by side: where each one's official image comes
 * from, how it is verified, how it is packed, and the little each needs to work under the
 * runtime. The runtime itself is the same for all of them.
 */
final class Distro {
    /** Reads a small text file from the network (SHA256SUMS, release lists, signatures). */
    interface Fetch {
        String text(String url) throws IOException;

        byte[] bytes(String url) throws IOException;
    }

    /** One image to download, with what proves it genuine. */
    static final class Image {
        final String url, name;
        /** Expected SHA-256 (hex), from a list fetched over HTTPS; or null when signed. */
        final String sha256;
        /** A detached OpenPGP signature by {@link Distro#signer}; or null. */
        final PgpSignature signature;

        Image(String url, String name, String sha256, PgpSignature signature) {
            this.url = url;
            this.name = name;
            this.sha256 = sha256;
            this.signature = signature;
        }
    }

    interface Resolver {
        Image resolve(String arch, Fetch fetch) throws IOException;
    }

    final String id, name, about, size;
    /** Folder under the app's files: Ubuntu keeps the one it always had. */
    final String dir;
    /** A folder the archive wraps everything in ({arch} replaced), lifted out after unpacking. */
    final String wrapper;
    /** Run inside the new distro once, after unpacking (network available), as root. */
    final String firstRun;
    /** "Update packages" in the menu. */
    final String update;
    /** Architectures with an image (Debian names: arm64, amd64). */
    final String[] arches;
    final Resolver resolver;
    final PgpSignature.Key signer;

    private Distro(String id, String name, String about, String size, String dir, String wrapper,
            String firstRun, String update, String[] arches, Resolver resolver, PgpSignature.Key signer) {
        this.id = id;
        this.name = name;
        this.about = about;
        this.size = size;
        this.dir = dir;
        this.wrapper = wrapper;
        this.firstRun = firstRun;
        this.update = update;
        this.arches = arches;
        this.resolver = resolver;
        this.signer = signer;
    }

    boolean supports(String arch) {
        for (String a : arches) if (a.equals(arch)) return true;
        return false;
    }

    /** The Debian name of this device's architecture. */
    static String deviceArch(String abi) {
        return abi.equals("x86_64") ? "amd64" : "arm64";
    }

    // ------------------------------------------------------------------ the catalog

    static final String UBUNTU_RELEASES = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04/release/";
    static final String ALPINE_RELEASES = "https://dl-cdn.alpinelinux.org/alpine/latest-stable/releases/";
    static final String KALI_ROOTFS = "https://kali.download/nethunter-images/current/rootfs/";
    /**
     * linuxcontainers.org: the official system-container images of many distributions, built
     * daily for arm64 and amd64 from each one's own repositories, with no kernel or firmware
     * (a container uses its host's). Its index and checksums are served over HTTPS.
     */
    static final String LXC = "https://images.linuxcontainers.org";
    static final String CHIMERA_LIVE = "https://repo.chimera-linux.org/live/latest/";
    static final String MANJARO_ARM_IMAGE = "https://github.com/manjaro-arm/rootfs/releases/latest/download/Manjaro-ARM-aarch64-latest.tar.gz";
    static final String[] BOTH = {"arm64", "amd64"};

    private static final String PACMAN_KEYS = "pacman-key --init && pacman-key --populate";
    private static final String PACMAN_UPDATE = "pacman -Syu --noconfirm";

    static final Distro UBUNTU = new Distro("ubuntu", "Ubuntu 24.04 LTS",
            "The most used Linux; the most guides and packages", "30 MB", "ubuntu", null,
            null, "apt-get update && apt-get upgrade -y", BOTH, Distro::ubuntu, null);

    static final Distro DEBIAN = new Distro("debian", "Debian 13",
            "Stable and lean; apt, as Ubuntu", "90 MB", "distros/debian", null,
            null, "apt-get update && apt-get upgrade -y", BOTH, lxc("debian", "trixie"), null);

    static final Distro ALPINE = new Distro("alpine", "Alpine Linux",
            "Tiny and fast; packages with apk", "4 MB", "distros/alpine", null,
            // bash for Lampara's prompt integration; the rest of Alpine stays as it is.
            "apk update && apk add bash bash-completion", "apk update && apk upgrade",
            BOTH, Distro::alpine, null);

    static final Distro FEDORA = new Distro("fedora", "Fedora",
            "New packages from Red Hat's community; dnf", "90 MB", "distros/fedora", null,
            null, "dnf upgrade -y", BOTH, lxc("fedora", null), null);

    static final Distro ARCH = new Distro("arch", "Arch Linux",
            "Rolling release, the newest packages; pacman", "175 MB", "distros/arch", null,
            PACMAN_KEYS, PACMAN_UPDATE, BOTH, lxc("archlinux", "current"), null);

    static final Distro KALI = new Distro("kali", "Kali Linux",
            "Security and penetration-testing tools", "130 MB", "distros/kali", "kali-{arch}",
            null, "apt-get update && apt-get full-upgrade -y", BOTH, Distro::kali, null);

    /**
     * Parrot publishes no root filesystem for arm64 (only ISOs and VM images): Debian 13, which
     * Parrot 7 ("echo") is built on, moved onto Parrot's own repositories and upgraded, as a
     * Parrot install is. Its keyring comes from Parrot's pool over HTTPS; apt then checks every
     * package against it.
     */
    static final Distro PARROT = new Distro("parrot", "Parrot Security",
            "Debian-based, privacy and security tools; apt", "90 MB + upgrade", "distros/parrot", null,
            "export DEBIAN_FRONTEND=noninteractive"
                    + " && apt-get update && apt-get install -y --no-install-recommends curl ca-certificates gpgv"
                    + " && pool=https://deb.parrot.sh/parrot/pool/main/p/parrot-archive-keyring/"
                    + " && k=$(curl -fsSL $pool | grep -o 'parrot-archive-keyring_[0-9.]*_all\\.deb' | sort -uV | tail -1)"
                    + " && curl -fsSLo /tmp/parrot-keyring.deb \"$pool$k\" && dpkg -i /tmp/parrot-keyring.deb && rm /tmp/parrot-keyring.deb"
                    + " && rm -f /etc/apt/sources.list /etc/apt/sources.list.d/*"
                    + " && for s in echo echo-security echo-updates; do echo \"deb [signed-by=/usr/share/keyrings/parrot-archive-keyring.gpg]"
                    + " https://deb.parrot.sh/parrot $s main contrib non-free non-free-firmware\"; done > /etc/apt/sources.list.d/parrot.list"
                    + " && apt-get update && apt-get full-upgrade -y -o Dpkg::Options::=--force-confdef -o Dpkg::Options::=--force-confold",
            "apt-get update && apt-get full-upgrade -y", BOTH, lxc("debian", "trixie"), null);

    /** Arch with BlackArch's repository, added by its own strap.sh (which checks its keyring's signature). */
    static final Distro BLACKARCH = new Distro("blackarch", "BlackArch",
            "Arch with 2,800+ security tools in its repository", "175 MB", "distros/blackarch", null,
            PACMAN_KEYS + " && curl -fsSLo /tmp/strap.sh https://blackarch.org/strap.sh && bash /tmp/strap.sh && rm /tmp/strap.sh",
            PACMAN_UPDATE, BOTH, lxc("archlinux", "current"), null);

    static final Distro OPENSUSE = new Distro("opensuse", "openSUSE Tumbleweed",
            "Rolling release, tested snapshots; zypper", "45 MB", "distros/opensuse", null,
            null, "zypper --non-interactive dup", BOTH, lxc("opensuse", "tumbleweed"), null);

    static final Distro VOID = new Distro("void", "Void Linux",
            "Independent, fast, no systemd; xbps", "125 MB", "distros/void", null,
            // xbps updates itself before anything else, as Void asks.
            null, "xbps-install -Suy xbps && xbps-install -Suy", BOTH, lxc("voidlinux", "current"), null);

    static final Distro ROCKY = new Distro("rocky", "Rocky Linux 9",
            "Enterprise Linux, compatible with RHEL; dnf", "100 MB", "distros/rocky", null,
            null, "dnf upgrade -y", BOTH, lxc("rockylinux", "9"), null);

    /** Manjaro publishes no checksum for its rootfs: trusted as served over HTTPS by its GitHub releases. */
    static final Distro MANJARO = new Distro("manjaro", "Manjaro ARM",
            "Arch made friendly, with tested updates; pacman", "200 MB", "distros/manjaro", null,
            PACMAN_KEYS, PACMAN_UPDATE, new String[] {"arm64"},
            (arch, fetch) -> new Image(MANJARO_ARM_IMAGE, "Manjaro-ARM-aarch64-latest.tar.gz", null, null), null);

    static final Distro CHIMERA = new Distro("chimera", "Chimera Linux",
            "Modern and minimal: musl, LLVM, BSD tools; apk", "7 MB", "distros/chimera", null,
            "apk update && apk add bash", "apk update && apk upgrade", BOTH, Distro::chimera, null);

    static final Distro[] ALL = {UBUNTU, DEBIAN, ALPINE, FEDORA, ARCH, KALI, PARROT, BLACKARCH, OPENSUSE, VOID, ROCKY, MANJARO, CHIMERA};

    static Distro byId(String id) {
        for (Distro d : ALL) if (d.id.equals(id)) return d;
        return null;
    }

    static List<Distro> available(String arch) {
        List<Distro> out = new ArrayList<>();
        for (Distro d : ALL) if (d.supports(arch)) out.add(d);
        return out;
    }

    // ------------------------------------------------------------------ resolvers

    /** The newest 24.04 point release listed in Canonical's SHA256SUMS. */
    static Image ubuntu(String arch, Fetch fetch) throws IOException {
        String sums = fetch.text(UBUNTU_RELEASES + "SHA256SUMS");
        Matcher m = Pattern.compile("([0-9a-f]{64}) [ *]?(ubuntu-base-24\\.04(\\.\\d+)?-base-" + arch + "\\.tar\\.gz)").matcher(sums);
        String name = null, want = null;
        int best = -1;
        while (m.find()) {
            int point = m.group(3) == null ? 0 : Integer.parseInt(m.group(3).substring(1));
            if (point > best) {
                best = point;
                want = m.group(1);
                name = m.group(2);
            }
        }
        if (name == null) throw new IOException("no " + arch + " image in Ubuntu's SHA256SUMS");
        return new Image(UBUNTU_RELEASES + name, name, want, null);
    }

    /** The minimal root filesystem named in Alpine's latest-releases.yaml. */
    static Image alpine(String arch, Fetch fetch) throws IOException {
        String a = arch.equals("amd64") ? "x86_64" : "aarch64";
        String base = ALPINE_RELEASES + a + "/";
        String yaml = fetch.text(base + "latest-releases.yaml");
        // Entries are "-\n  title: ...\n  flavor: ...\n  file: ...\n  sha256: ...": split on the dashes.
        for (String entry : yaml.split("\n-")) {
            if (!entry.contains("flavor: alpine-minirootfs")) continue;
            Matcher file = Pattern.compile("\\n\\s*file:\\s*(\\S+)").matcher(entry);
            Matcher sha = Pattern.compile("\\n\\s*sha256:\\s*([0-9a-f]{64})").matcher(entry);
            if (file.find() && sha.find()) return new Image(base + file.group(1), file.group(1), sha.group(1), null);
        }
        throw new IOException("no minirootfs in Alpine's latest-releases.yaml");
    }

    /** Kali's minimal root filesystem (the NetHunter rootless image), from its SHA256SUMS. */
    static Image kali(String arch, Fetch fetch) throws IOException {
        String name = "kali-nethunter-rootfs-minimal-" + arch + ".tar.xz";
        String sums = fetch.text(KALI_ROOTFS + "SHA256SUMS");
        Matcher m = Pattern.compile("([0-9a-f]{64}) [ *]?" + Pattern.quote(name)).matcher(sums);
        if (!m.find()) throw new IOException("no " + name + " in Kali's SHA256SUMS");
        return new Image(KALI_ROOTFS + name, name, m.group(1), null);
    }

    /**
     * The newest build of `distro` at `release` (null: the highest numbered release, as Fedora's)
     * in linuxcontainers.org's index ("distro;release;arch;variant;date;path"), and its rootfs's
     * SHA-256 from that build's SHA256SUMS.
     */
    static Resolver lxc(String distro, String release) {
        return (arch, fetch) -> {
            String path = null, chosen = null;
            for (String line : fetch.text(LXC + "/meta/1.0/index-system").split("\n")) {
                String[] f = line.split(";");
                if (f.length < 6 || !f[0].equals(distro) || !f[2].equals(arch) || !f[3].equals("default")) continue;
                if (release != null ? f[1].equals(release) : chosen == null || newer(f[1], chosen)) {
                    chosen = f[1];
                    path = f[5];
                }
            }
            if (path == null) throw new IOException("no " + distro + " image for " + arch + " on linuxcontainers.org");
            String base = LXC + (path.endsWith("/") ? path : path + "/");
            Matcher m = Pattern.compile("([0-9a-f]{64}) [ *]?rootfs\\.tar\\.xz\\b").matcher(fetch.text(base + "SHA256SUMS"));
            if (!m.find()) throw new IOException("no rootfs.tar.xz in " + base + "SHA256SUMS");
            String date = path.replaceAll(".*/([^/]+)/?$", "$1").replace(':', '-');
            return new Image(base + "rootfs.tar.xz", distro + "-" + chosen + "-" + arch + "-" + date + "-rootfs.tar.xz", m.group(1), null);
        };
    }

    /** Release names as numbers where they are (Fedora "45" over "9"), else as text. */
    private static boolean newer(String a, String b) {
        try {
            return Double.parseDouble(a) > Double.parseDouble(b);
        } catch (NumberFormatException e) {
            return a.compareTo(b) > 0;
        }
    }

    /** Chimera's newest bootstrap root filesystem (the minimal one, for containers) in its sha256sums.txt. */
    static Image chimera(String arch, Fetch fetch) throws IOException {
        String a = arch.equals("amd64") ? "x86_64" : "aarch64";
        Matcher m = Pattern.compile("([0-9a-f]{64}) [ *]?(chimera-linux-" + a + "-ROOTFS-(\\d+)-bootstrap\\.tar\\.gz)")
                .matcher(fetch.text(CHIMERA_LIVE + "sha256sums.txt"));
        String name = null, sum = null, date = "";
        while (m.find()) {
            if (m.group(3).compareTo(date) > 0) {
                date = m.group(3);
                name = m.group(2);
                sum = m.group(1);
            }
        }
        if (name == null) throw new IOException("no " + a + " bootstrap image in Chimera's sha256sums.txt");
        return new Image(CHIMERA_LIVE + name, name, sum, null);
    }
}
