package com.rnd.zatca.crypto;

import java.io.IOException;
import java.io.Reader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.ASN1String;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.x500.AttributeTypeAndValue;
import org.bouncycastle.asn1.x500.RDN;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.crypto.params.ECPrivateKeyParameters;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.util.PrivateKeyFactory;
import org.bouncycastle.crypto.util.PublicKeyFactory;
import org.bouncycastle.openssl.PEMKeyPair;
import org.bouncycastle.openssl.PEMParser;

/** Parses a PEM certificate + PEM EC private key (SEC1 or PKCS#8) into {@link DeviceCredentials}. */
public final class CredentialLoader {

    private static final Map<String, String> RDN_NAMES = Map.of(
            "2.5.4.3", "CN",
            "2.5.4.6", "C",
            "2.5.4.10", "O",
            "2.5.4.11", "OU",
            "2.5.4.7", "L",
            "2.5.4.8", "ST",
            "0.9.2342.19200300.100.1.25", "DC",
            "1.2.840.113549.1.9.1", "E");

    private CredentialLoader() {}

    public static DeviceCredentials load(String deviceId, String certificatePem, String privateKeyPem) {
        try {
            X509CertificateHolder cert = readCertificate(certificatePem);
            ECPrivateKeyParameters privateKey = readPrivateKey(privateKeyPem);
            ECPublicKeyParameters publicKey =
                    (ECPublicKeyParameters) PublicKeyFactory.createKey(cert.getSubjectPublicKeyInfo());

            if (!privateKey.getParameters().getG().multiply(privateKey.getD()).normalize()
                    .equals(publicKey.getQ().normalize())) {
                throw new IllegalArgumentException("private key does not match the certificate of device " + deviceId);
            }
            String certBase64 = Hashes.base64(cert.getEncoded());
            return new DeviceCredentials(
                    deviceId,
                    privateKey,
                    publicKey,
                    certBase64,
                    Hashes.base64OfHexSha256(certBase64.getBytes(StandardCharsets.US_ASCII)),
                    issuerName(cert.getIssuer()),
                    cert.getSerialNumber().toString(),
                    cert.getSubjectPublicKeyInfo().getEncoded(),
                    cert.getSignature());
        } catch (IOException e) {
            throw new IllegalArgumentException("cannot load credentials of device " + deviceId + ": " + e.getMessage(), e);
        }
    }

    private static X509CertificateHolder readCertificate(String pem) throws IOException {
        Object o = readPem(pem);
        if (o instanceof X509CertificateHolder h) {
            return h;
        }
        throw new IllegalArgumentException("not a PEM certificate");
    }

    private static ECPrivateKeyParameters readPrivateKey(String pem) throws IOException {
        Object o = readPem(pem);
        PrivateKeyInfo info;
        if (o instanceof PEMKeyPair kp) {
            info = kp.getPrivateKeyInfo();
        } else if (o instanceof PrivateKeyInfo pki) {
            info = pki;
        } else {
            throw new IllegalArgumentException("not a PEM EC private key");
        }
        if (PrivateKeyFactory.createKey(info) instanceof ECPrivateKeyParameters ec) {
            return ec;
        }
        throw new IllegalArgumentException("private key is not an EC key");
    }

    private static Object readPem(String pem) throws IOException {
        try (Reader r = new StringReader(pem); PEMParser parser = new PEMParser(r)) {
            Object o = parser.readObject();
            if (o == null) {
                throw new IllegalArgumentException("empty PEM");
            }
            return o;
        }
    }

    /** RFC 4514 style: RDNs in reverse encoding order, joined by ", " (what ZATCA expects). */
    static String issuerName(X500Name name) {
        List<String> parts = new ArrayList<>();
        for (RDN rdn : name.getRDNs()) {
            List<String> values = new ArrayList<>();
            for (AttributeTypeAndValue atv : rdn.getTypesAndValues()) {
                ASN1ObjectIdentifier type = atv.getType();
                String key = RDN_NAMES.getOrDefault(type.getId(), type.getId());
                String value = atv.getValue() instanceof ASN1String s ? s.getString() : atv.getValue().toString();
                values.add(key + "=" + escape(value));
            }
            parts.add(String.join("+", values));
        }
        Collections.reverse(parts);
        return String.join(", ", parts);
    }

    private static String escape(String v) {
        StringBuilder sb = new StringBuilder(v.length());
        for (int i = 0; i < v.length(); i++) {
            char c = v.charAt(i);
            if (",+\"\\<>;".indexOf(c) >= 0
                    || (i == 0 && (c == '#' || c == ' '))
                    || (i == v.length() - 1 && c == ' ')) {
                sb.append('\\');
            }
            sb.append(c);
        }
        return sb.toString();
    }
}
