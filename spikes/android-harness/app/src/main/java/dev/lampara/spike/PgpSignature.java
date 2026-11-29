package dev.lampara.spike;

import java.io.IOException;
import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;

/**
 * A detached OpenPGP signature (RFC 4880, version 4, RSA, SHA-256 or SHA-512) over a download,
 * checked against a public key built into the app.
 *
 * <p>Some distributions publish their images with a signature rather than a checksum served over
 * HTTPS (Arch Linux ARM: plain HTTP mirrors, an MD5 file, and a signature by its build key). A
 * signature proves where the image came from however it travelled. Only what that needs is
 * parsed; anything else (another version, algorithm or packet) is refused, never guessed at.
 *
 * <p>Use: {@link #parse} the signature file, {@link #start} with the trusted key, feed the
 * download through {@link Signature#update}, then {@link #finish}.
 */
final class PgpSignature {
    /** A signing key the app trusts: its fingerprint and RSA numbers. */
    static final class Key {
        final String fingerprint;
        final BigInteger modulus, exponent;

        Key(String fingerprint, String modulusHex, String exponentHex) {
            this.fingerprint = fingerprint.replace(" ", "").toUpperCase(java.util.Locale.ROOT);
            this.modulus = new BigInteger(modulusHex, 16);
            this.exponent = new BigInteger(exponentHex, 16);
        }
    }

    final int hashAlgorithm;
    /** Version through the hashed subpackets: hashed after the data, as the standard says. */
    final byte[] hashedPart;
    /** The issuer's fingerprint (subpacket 33), or its 8-byte key ID (16) as hex; may be null. */
    final String issuer;
    final byte[] value;

    private PgpSignature(int hashAlgorithm, byte[] hashedPart, String issuer, byte[] value) {
        this.hashAlgorithm = hashAlgorithm;
        this.hashedPart = hashedPart;
        this.issuer = issuer;
        this.value = value;
    }

    private static final int SHA256 = 8, SHA512 = 10;

    static PgpSignature parse(byte[] file) throws IOException {
        int[] at = {0};
        int tag, length;
        int ctb = u8(file, at);
        if ((ctb & 0x80) == 0) throw new IOException("not an OpenPGP packet");
        if ((ctb & 0x40) != 0) { // new format
            tag = ctb & 0x3f;
            int l = u8(file, at);
            if (l < 192) length = l;
            else if (l < 224) length = ((l - 192) << 8) + u8(file, at) + 192;
            else if (l == 255) length = (int) be(file, at, 4);
            else throw new IOException("partial-length signature packet");
        } else { // old format
            tag = (ctb >> 2) & 0xf;
            int type = ctb & 3;
            if (type == 3) throw new IOException("indeterminate-length signature packet");
            length = (int) be(file, at, 1 << type);
        }
        if (tag != 2) throw new IOException("not a signature packet (tag " + tag + ")");
        int start = at[0];
        if (start + length > file.length) throw new IOException("truncated signature");
        if (u8(file, at) != 4) throw new IOException("only version 4 signatures are supported");
        int type = u8(file, at);
        if (type != 0x00) throw new IOException("not a signature of a binary document");
        if (u8(file, at) != 1) throw new IOException("only RSA signatures are supported");
        int hash = u8(file, at);
        if (hash != SHA256 && hash != SHA512) throw new IOException("unsupported hash algorithm " + hash);
        int hashedLen = (int) be(file, at, 2);
        int hashedStart = at[0];
        String issuer = subpackets(file, hashedStart, hashedLen, null);
        at[0] = hashedStart + hashedLen;
        byte[] hashedPart = Arrays.copyOfRange(file, start, at[0]);
        int unhashedLen = (int) be(file, at, 2);
        issuer = subpackets(file, at[0], unhashedLen, issuer);
        at[0] += unhashedLen + 2; // the hash's first two bytes: a quick check, not needed
        int bits = (int) be(file, at, 2);
        int bytes = (bits + 7) / 8;
        if (at[0] + bytes > start + length) throw new IOException("truncated signature value");
        byte[] value = Arrays.copyOfRange(file, at[0], at[0] + bytes);
        return new PgpSignature(hash, hashedPart, issuer, value);
    }

    /** The issuer from subpackets 33 (fingerprint) or 16 (key ID); `found` if none here. */
    private static String subpackets(byte[] f, int from, int len, String found) throws IOException {
        int[] at = {from};
        int end = from + len;
        if (end > f.length) throw new IOException("truncated subpackets");
        while (at[0] < end) {
            int l = u8(f, at);
            if (l >= 192 && l < 255) l = ((l - 192) << 8) + u8(f, at) + 192;
            else if (l == 255) l = (int) be(f, at, 4);
            if (l < 1 || at[0] + l > end) throw new IOException("bad subpacket");
            int type = f[at[0]] & 0x7f;
            if (type == 33 && l == 22 && f[at[0] + 1] == 4) {
                found = hex(f, at[0] + 2, 20);
            } else if (type == 16 && l == 9 && found == null) {
                found = hex(f, at[0] + 1, 8);
            }
            at[0] += l;
        }
        return found;
    }

    /** A verifier for the signed data, after checking that `key` is the one that signed. */
    Signature start(Key key) throws IOException, GeneralSecurityException {
        if (issuer == null || !key.fingerprint.endsWith(issuer)) {
            throw new IOException("signed by " + issuer + ", not by the expected key " + key.fingerprint);
        }
        PublicKey pub = KeyFactory.getInstance("RSA").generatePublic(new RSAPublicKeySpec(key.modulus, key.exponent));
        Signature s = Signature.getInstance(hashAlgorithm == SHA512 ? "SHA512withRSA" : "SHA256withRSA");
        s.initVerify(pub);
        return s;
    }

    /** Whether the signature holds for everything fed into `s`. */
    boolean finish(Signature s, Key key) throws GeneralSecurityException {
        s.update(hashedPart);
        int n = hashedPart.length;
        s.update(new byte[] {4, (byte) 0xff, (byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n});
        // The value is an MPI (leading zeros dropped); RSA wants it as long as the modulus.
        int size = (key.modulus.bitLength() + 7) / 8;
        if (value.length > size) return false;
        byte[] padded = new byte[size];
        System.arraycopy(value, 0, padded, size - value.length, value.length);
        return s.verify(padded);
    }

    private static int u8(byte[] b, int[] at) throws IOException {
        if (at[0] >= b.length) throw new IOException("truncated signature");
        return b[at[0]++] & 0xff;
    }

    private static long be(byte[] b, int[] at, int n) throws IOException {
        long v = 0;
        for (int i = 0; i < n; i++) v = (v << 8) | u8(b, at);
        return v;
    }

    private static String hex(byte[] b, int from, int n) {
        StringBuilder s = new StringBuilder();
        for (int i = 0; i < n; i++) s.append(String.format(java.util.Locale.ROOT, "%02X", b[from + i]));
        return s.toString();
    }
}
