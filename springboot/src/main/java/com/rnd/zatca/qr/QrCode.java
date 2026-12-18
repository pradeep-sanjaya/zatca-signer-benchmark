package com.rnd.zatca.qr;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** ZATCA QR payload: TLV (1-byte tag, 1-byte length) concatenated, then base64. */
public final class QrCode {
    private QrCode() {}

    public record Fields(String sellerName, String vatNumber, String timestamp, String totalWithVat,
                         String vatTotal, String invoiceHash, String signature, byte[] publicKey,
                         byte[] certificateSignature) {}

    public static String encode(Fields f) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(640);
        tlv(out, 1, f.sellerName().getBytes(StandardCharsets.UTF_8));
        tlv(out, 2, f.vatNumber().getBytes(StandardCharsets.UTF_8));
        tlv(out, 3, f.timestamp().getBytes(StandardCharsets.UTF_8));
        tlv(out, 4, f.totalWithVat().getBytes(StandardCharsets.UTF_8));
        tlv(out, 5, f.vatTotal().getBytes(StandardCharsets.UTF_8));
        tlv(out, 6, f.invoiceHash().getBytes(StandardCharsets.US_ASCII));
        tlv(out, 7, f.signature().getBytes(StandardCharsets.US_ASCII));
        tlv(out, 8, f.publicKey());
        tlv(out, 9, f.certificateSignature());
        return Base64.getEncoder().encodeToString(out.toByteArray());
    }

    private static void tlv(ByteArrayOutputStream out, int tag, byte[] value) {
        if (value.length > 255) {
            throw new IllegalArgumentException("QR tag " + tag + " exceeds 255 bytes");
        }
        out.write(tag);
        out.write(value.length);
        out.writeBytes(value);
    }
}
