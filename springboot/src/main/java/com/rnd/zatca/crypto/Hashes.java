package com.rnd.zatca.crypto;

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;

public final class Hashes {
    private static final ThreadLocal<MessageDigest> SHA256 = ThreadLocal.withInitial(() -> {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    });
    private static final HexFormat HEX = HexFormat.of();

    private Hashes() {}

    public static byte[] sha256(byte[] data) {
        MessageDigest md = SHA256.get();
        md.reset();
        return md.digest(data);
    }

    public static String base64(byte[] data) {
        return Base64.getEncoder().encodeToString(data);
    }

    public static String hex(byte[] data) {
        return HEX.formatHex(data);
    }

    /** ZATCA's quirk for certificate and signed-properties digests: base64 of the lower-case hex text. */
    public static String base64OfHexSha256(byte[] data) {
        return base64(hex(sha256(data)).getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }
}
