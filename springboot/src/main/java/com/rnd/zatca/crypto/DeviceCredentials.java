package com.rnd.zatca.crypto;

import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;

/**
 * Everything derived from a device's CSID certificate and private key, computed once at startup.
 *
 * @param certificateBase64    DER certificate, base64 without line breaks (ds:X509Certificate)
 * @param certificateHash      base64(hex(sha256(certificateBase64)))  (xades:CertDigest)
 * @param issuerName           reversed RDNs joined by ", "            (ds:X509IssuerName)
 * @param serialNumber         decimal                                  (ds:X509SerialNumber)
 * @param publicKeyDer         SubjectPublicKeyInfo DER                 (QR tag 8)
 * @param certificateSignature issuer CA's signature bytes              (QR tag 9)
 */
public record DeviceCredentials(
        String deviceId,
        ECPrivateKeyParameters privateKey,
        ECPublicKeyParameters publicKey,
        String certificateBase64,
        String certificateHash,
        String issuerName,
        String serialNumber,
        byte[] publicKeyDer,
        byte[] certificateSignature) {}
