package dev.lampara.spike;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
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
            throw new IOException("unexpected fetch " + url);
        }

        @Override
        public byte[] bytes(String url) throws IOException {
            if (url.equals(Distro.ARCH_ARM_IMAGE + ".sig")) return resource("/distros/archarm-latest.tar.gz.sig");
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

    @Test
    public void archArmIsSignedByItsBuildKey() throws IOException {
        Distro.Image i = Distro.ARCH.resolver.resolve("arm64", SAVED);
        assertNull("verified by signature, not checksum", i.sha256);
        assertTrue(Distro.ARCH_ARM_KEY.fingerprint.endsWith(i.signature.issuer));
        assertFalse("no Arch image for x86_64", Distro.ARCH.supports("amd64"));
    }

    /** Optional: the whole Arch Linux ARM image (830 MB), when a copy is at hand. */
    @Test
    public void archArmImageVerifies() throws Exception {
        String path = System.getenv("LAMPARA_ARCH_IMAGE");
        if (path == null) return;
        PgpSignature sig = PgpSignature.parse(resource("/distros/archarm-latest.tar.gz.sig"));
        Signature s = sig.start(Distro.ARCH_ARM_KEY);
        try (InputStream in = new FileInputStream(new File(path))) {
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) s.update(buf, 0, n);
        }
        assertTrue("the real Arch Linux ARM image verifies", sig.finish(s, Distro.ARCH_ARM_KEY));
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
            verify(resource("/pgp/data.txt"), resource("/pgp/data.sig"), Distro.ARCH_ARM_KEY);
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
