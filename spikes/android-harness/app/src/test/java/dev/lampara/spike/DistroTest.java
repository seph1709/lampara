package dev.lampara.spike;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.Signature;

/** The distro catalog's resolvers (on the real release lists) and image signature checks. */
public class DistroTest {
    private static byte[] resource(String name) throws IOException {
        try (InputStream in = DistroTest.class.getResourceAsStream(name)) {
            if (in == null) throw new IOException("missing test resource " + name);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static String text(String name) throws IOException {
        return new String(resource(name), StandardCharsets.UTF_8);
    }

    /** Serves the saved release lists by URL, as the network would. */
    private static final Distro.Fetch SAVED = new Distro.Fetch() {
        @Override
        public String text(String url) throws IOException {
            if (url.equals(Distro.UBUNTU_RELEASES + "SHA256SUMS")) return DistroTest.text("/distros/ubuntu-SHA256SUMS");
            if (url.equals(Distro.ALPINE_RELEASES + "aarch64/latest-releases.yaml")) return DistroTest.text("/distros/alpine-latest-releases.yaml");
            if (url.equals(Distro.KALI_ROOTFS + "SHA256SUMS")) return DistroTest.text("/distros/kali-SHA256SUMS");
            if (url.equals(Distro.LXC + "/meta/1.0/index-system")) return DistroTest.text("/distros/lxc-index-system");
            if (url.startsWith(Distro.LXC + "/images/fedora/") && url.endsWith("/SHA256SUMS")) return DistroTest.text("/distros/lxc-fedora-SHA256SUMS");
            if (url.equals(Distro.CHIMERA_LIVE + "sha256sums.txt")) return DistroTest.text("/distros/chimera-sha256sums.txt");
            throw new IOException("unexpected fetch " + url);
        }

        @Override
        public byte[] bytes(String url) throws IOException {
            throw new IOException("unexpected fetch " + url);
        }
    };

    @Test
    public void ubuntuPicksTheNewestPointRelease() throws IOException {
        Distro.Image i = Distro.UBUNTU.resolver.resolve("arm64", SAVED);
        assertTrue(i.name, i.name.matches("ubuntu-base-24\\.04(\\.\\d+)?-base-arm64\\.tar\\.gz"));
        assertTrue(i.sha256.matches("[0-9a-f]{64}"));
        assertEquals(Distro.UBUNTU_RELEASES + i.name, i.url);
    }

    @Test
    public void alpineFindsTheMinimalRootFilesystem() throws IOException {
        Distro.Image i = Distro.ALPINE.resolver.resolve("arm64", SAVED);
        assertTrue(i.name, i.name.matches("alpine-minirootfs-[0-9.]+-aarch64\\.tar\\.gz"));
        assertTrue(i.sha256.matches("[0-9a-f]{64}"));
        assertTrue(i.url, i.url.endsWith("/aarch64/" + i.name));
    }

    @Test
    public void kaliFindsTheMinimalRootFilesystem() throws IOException {
        Distro.Image i = Distro.KALI.resolver.resolve("arm64", SAVED);
        assertEquals("kali-nethunter-rootfs-minimal-arm64.tar.xz", i.name);
        assertTrue(i.sha256.matches("[0-9a-f]{64}"));
    }

    /** A real RSA project key (Arch Linux ARM's build key): not the key the test data is signed by. */
    private static final PgpSignature.Key OTHER_KEY = new PgpSignature.Key(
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

    @Test
    public void linuxcontainersPicksTheNewestNumberedReleaseAndItsChecksum() throws IOException {
        Distro.Image i = Distro.FEDORA.resolver.resolve("arm64", SAVED);
        assertTrue(i.url, i.url.matches("https://images\\.linuxcontainers\\.org/images/fedora/45/arm64/default/[^/]+/rootfs\\.tar\\.xz"));
        assertTrue(i.name, i.name.startsWith("fedora-45-arm64-") && i.name.endsWith("-rootfs.tar.xz"));
        assertTrue(i.sha256.matches("[0-9a-f]{64}"));
    }

    @Test
    public void everyCatalogImageResolvesFromSavedLists() throws IOException {
        // Each linuxcontainers.org distribution is in the index for both architectures.
        String index = text("/distros/lxc-index-system");
        for (String[] e : new String[][] {{"debian", "trixie"}, {"archlinux", "current"}, {"opensuse", "tumbleweed"},
                {"voidlinux", "current"}, {"rockylinux", "9"}}) {
            for (String arch : Distro.BOTH) {
                assertTrue(e[0] + " " + e[1] + " " + arch, index.contains(e[0] + ";" + e[1] + ";" + arch + ";default;"));
            }
        }
        Distro.Image c = Distro.CHIMERA.resolver.resolve("amd64", SAVED);
        assertTrue(c.name, c.name.matches("chimera-linux-x86_64-ROOTFS-\\d+-bootstrap\\.tar\\.gz"));
        assertTrue(c.sha256.matches("[0-9a-f]{64}"));
        Distro.Image m = Distro.MANJARO.resolver.resolve("arm64", SAVED);
        assertNull("no checksum published: HTTPS only", m.sha256);
        assertFalse("Manjaro ARM has no x86_64 image", Distro.MANJARO.supports("amd64"));
        for (Distro d : Distro.ALL) assertTrue(d.id, Distro.byId(d.id) == d);
    }

    private static PgpSignature.Key testKey() throws IOException {
        return new PgpSignature.Key(text("/pgp/key.fingerprint").trim(), text("/pgp/key.n.hex").trim(), text("/pgp/key.e.hex").trim());
    }

    private static boolean verify(byte[] data, byte[] sigFile, PgpSignature.Key key) throws Exception {
        PgpSignature sig = PgpSignature.parse(sigFile);
        Signature s = sig.start(key);
        s.update(data);
        return sig.finish(s, key);
    }

    @Test
    public void aGenuineSignatureVerifies() throws Exception {
        assertTrue(verify(resource("/pgp/data.txt"), resource("/pgp/data.sig"), testKey()));
    }

    @Test
    public void changedDataFails() throws Exception {
        byte[] data = resource("/pgp/data.txt");
        data[0] ^= 1;
        assertFalse(verify(data, resource("/pgp/data.sig"), testKey()));
    }

    @Test
    public void aSignatureByAnotherKeyIsRefused() throws Exception {
        try {
            verify(resource("/pgp/data.txt"), resource("/pgp/data.sig"), OTHER_KEY);
            fail("accepted a signature by a different key");
        } catch (IOException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("not by the expected key"));
        }
    }

    @Test
    public void garbageIsNotASignature() {
        try {
            PgpSignature.parse("not a signature".getBytes(StandardCharsets.UTF_8));
            fail("parsed garbage");
        } catch (IOException expected) {
            // refused
        }
    }
}
