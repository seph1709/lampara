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
    /** busybox tar's decompression flag: z (gzip) or J (xz). */
    final char compression;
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

    private Distro(String id, String name, String about, String size, String dir, char compression, String wrapper,
            String firstRun, String update, String[] arches, Resolver resolver, PgpSignature.Key signer) {
        this.id = id;
        this.name = name;
        this.about = about;
        this.size = size;
        this.dir = dir;
        this.compression = compression;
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
    static final String ARCH_ARM_IMAGE = "http://os.archlinuxarm.org/os/ArchLinuxARM-aarch64-latest.tar.gz";

    /**
     * Arch Linux ARM's build key, which signs its images ("Arch Linux ARM Build System
     * <builder@archlinuxarm.org>"). The mirrors serve plain HTTP and an MD5 file; the signature
     * is what proves an image genuine.
     */
    static final PgpSignature.Key ARCH_ARM_KEY = new PgpSignature.Key(
            "68B3 537F 39A3 13B3 E574 D067 7719 3F15 2BDB E6A6",
            "cd0765c2849429950c1b01c97cc2486c3d93a8cc68715183be055105e6f2a3c5c373791e7b7238f5bde4b0e1a32612fd"
            + "373240478bd2b2ca4db02949051ee4f1e030396719d3b7ed927047b31057261282ec45889d790df9b5859a163a636432"
            + "db4786e9d04ba60a2f33bf1c10857975cb899166d0425fccf8a2d7605e4f1d05448926c1e026c991a1bccdac10c612be"
            + "799cd6d3f3c07155c1b7f627446ff54e3aa4b6e2ba20349be4414751c26bbc0466d2588fc868b07459cddc30431809fe"
            + "538c4c12f47b12bd43a675613a45689ba67690a7dfc20b63c78cfd509d76f2ddbd6d0389cd9b72243fc1eac29788ad22"
            + "f785748628c9f7afc0ff4a297591f5355399e5974ca4d6116801f54ae00584bdc5c7ab2dc1c0361ad62ca28aa1b198d4"
            + "7288aebc11995cdb4b868c6fc6b0d271fbfb40a964ce5bcb0926ba7e6064ffd3bb87da244f8af8d601eb608a1eb19666"
            + "db92c90a9b885023eb28cd614e6d0ccf7bd47594d2df9dc197c71396924bc695b7595576273d229fe9d17e1fe9592e34"
            + "af851ce74e5cfe8ccfcebbff5b9b37f492f26de9f388e1a47c65eb1e5c425fc6903405d6f16ab8cf52b3e3f5754bbbbe"
            + "5b1573337912045b7ccb77d3a21c09f17cb966fd60f0734cd88c923253457f295858c7b2aa98d943e73a60e20221fa7e"
            + "773a94993ec2c25b1c1aff9cbcc3c1cb384a59441fcdea8726cc84928aa59497",
            "010001");

    static final Distro UBUNTU = new Distro("ubuntu", "Ubuntu 24.04 LTS",
            "The most used Linux; the most guides and packages", "30 MB", "ubuntu", 'z', null,
            null, "apt-get update && apt-get upgrade -y", new String[] {"arm64", "amd64"},
            Distro::ubuntu, null);

    static final Distro ALPINE = new Distro("alpine", "Alpine Linux",
            "Tiny and fast; packages with apk", "4 MB", "distros/alpine", 'z', null,
            // bash for Lampara's prompt integration; the rest of Alpine stays as it is.
            "apk update && apk add bash bash-completion", "apk update && apk upgrade",
            new String[] {"arm64", "amd64"}, Distro::alpine, null);

    static final Distro KALI = new Distro("kali", "Kali Linux",
            "Security and penetration-testing tools", "130 MB", "distros/kali", 'J', "kali-{arch}",
            null, "apt-get update && apt-get full-upgrade -y", new String[] {"arm64", "amd64"},
            Distro::kali, null);

    static final Distro ARCH = new Distro("arch", "Arch Linux ARM",
            "Rolling release, the newest packages", "830 MB", "distros/arch", 'z', null,
            "pacman-key --init && pacman-key --populate archlinuxarm", "pacman -Syu --noconfirm",
            new String[] {"arm64"}, Distro::archArm, ARCH_ARM_KEY);

    static final Distro[] ALL = {UBUNTU, ALPINE, KALI, ARCH};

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

    /** Arch Linux ARM's generic aarch64 image and its signature by the build key. */
    static Image archArm(String arch, Fetch fetch) throws IOException {
        PgpSignature sig = PgpSignature.parse(fetch.bytes(ARCH_ARM_IMAGE + ".sig"));
        return new Image(ARCH_ARM_IMAGE, "ArchLinuxARM-aarch64-latest.tar.gz", null, sig);
    }
}
