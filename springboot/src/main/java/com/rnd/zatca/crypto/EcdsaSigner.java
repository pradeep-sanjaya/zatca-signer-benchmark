package com.rnd.zatca.crypto;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.crypto.digests.SHA256Digest;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.crypto.signers.HMacDSAKCalculator;
import org.bouncycastle.asn1.ASN1Sequence;

/**
 * ECDSA over secp256k1 with RFC 6979 deterministic nonces and low-S normalisation, DER encoded.
 * Deterministic signing makes every implementation of the spec produce byte-identical output.
 */
public final class EcdsaSigner {
    private EcdsaSigner() {}

    /** @param digest32 the 32-byte SHA-256 digest of the message */
    public static byte[] sign(ECPrivateKeyParameters key, byte[] digest32) {
        ECDSASigner signer = new ECDSASigner(new HMacDSAKCalculator(new SHA256Digest()));
        signer.init(true, key);
        BigInteger[] rs = signer.generateSignature(digest32);
        BigInteger n = key.getParameters().getN();
        BigInteger s = rs[1];
        if (s.compareTo(n.shiftRight(1)) > 0) {
            s = n.subtract(s);
        }
        try {
            return new DERSequence(new ASN1Integer[] {new ASN1Integer(rs[0]), new ASN1Integer(s)}).getEncoded();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public static boolean verify(ECPublicKeyParameters key, byte[] digest32, byte[] derSignature) {
        ASN1Sequence seq = ASN1Sequence.getInstance(derSignature);
        BigInteger r = ASN1Integer.getInstance(seq.getObjectAt(0)).getValue();
        BigInteger s = ASN1Integer.getInstance(seq.getObjectAt(1)).getValue();
        ECDSASigner signer = new ECDSASigner();
        signer.init(false, key);
        return signer.verifySignature(digest32, r, s);
    }
}
