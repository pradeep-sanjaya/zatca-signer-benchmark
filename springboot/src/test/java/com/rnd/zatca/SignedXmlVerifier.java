package com.rnd.zatca;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.apache.xml.security.Init;
import org.apache.xml.security.c14n.Canonicalizer;
import org.bouncycastle.asn1.ASN1Integer;
import org.bouncycastle.asn1.ASN1Sequence;
import org.bouncycastle.cert.X509CertificateHolder;
import org.bouncycastle.crypto.params.ECPublicKeyParameters;
import org.bouncycastle.crypto.signers.ECDSASigner;
import org.bouncycastle.crypto.util.PublicKeyFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;

/**
 * Re-derives every cryptographic value of a signed invoice WITHOUT using production code, the way a
 * validator would: DOM parse, remove the three excluded elements, Santuario C14N 1.1, etc.
 */
public final class SignedXmlVerifier {
    static final String CBC = "urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2";
    static final String CAC = "urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2";
    static final String EXT = "urn:oasis:names:specification:ubl:schema:xsd:CommonExtensionComponents-2";
    static final String DS = "http://www.w3.org/2000/09/xmldsig#";

    static {
        Init.init();
    }

    public record Verified(String invoiceHash, Map<Integer, byte[]> qr, Document document) {}

    public static Verified verify(String xml) throws Exception {
        Document doc = parse(xml);

        // 1. invoice hash = sha256(C14N11(doc minus UBLExtensions, cac:Signature, QR reference))
        Document view = parse(xml);
        remove(view.getElementsByTagNameNS(EXT, "UBLExtensions"));
        remove(view.getElementsByTagNameNS(CAC, "Signature"));
        NodeList refs = view.getElementsByTagNameNS(CAC, "AdditionalDocumentReference");
        for (int i = refs.getLength() - 1; i >= 0; i--) {
            Element ref = (Element) refs.item(i);
            if ("QR".equals(ref.getElementsByTagNameNS(CBC, "ID").item(0).getTextContent())) {
                ref.getParentNode().removeChild(ref);
            }
        }
        ByteArrayOutputStream c14n = new ByteArrayOutputStream();
        Canonicalizer.getInstance(Canonicalizer.ALGO_ID_C14N11_OMIT_COMMENTS).canonicalizeSubtree(view, c14n);
        byte[] hash = sha256(c14n.toByteArray());
        String invoiceHash = Base64.getEncoder().encodeToString(hash);

        NodeList digests = doc.getElementsByTagNameNS(DS, "DigestValue");
        assertThat(digests.item(0).getTextContent()).as("invoice DigestValue").isEqualTo(invoiceHash);

        // 2. ECDSA signature over sha256(invoice hash bytes), key from the embedded certificate
        String certB64 = doc.getElementsByTagNameNS(DS, "X509Certificate").item(0).getTextContent();
        X509CertificateHolder cert = new X509CertificateHolder(Base64.getDecoder().decode(certB64));
        byte[] sig = Base64.getDecoder().decode(doc.getElementsByTagNameNS(DS, "SignatureValue").item(0).getTextContent());
        ASN1Sequence seq = ASN1Sequence.getInstance(sig);
        ECDSASigner verifier = new ECDSASigner();
        verifier.init(false, (ECPublicKeyParameters) PublicKeyFactory.createKey(cert.getSubjectPublicKeyInfo()));
        assertThat(verifier.verifySignature(sha256(hash),
                ASN1Integer.getInstance(seq.getObjectAt(0)).getValue(),
                ASN1Integer.getInstance(seq.getObjectAt(1)).getValue())).as("ECDSA signature").isTrue();

        // 3. signed-properties digest = base64(hex(sha256(SignedProperties text as embedded)))
        int start = xml.indexOf("<xades:SignedProperties");
        int end = xml.indexOf("</xades:SignedProperties>") + "</xades:SignedProperties>".length();
        String signedProps = xml.substring(start, end);
        assertThat(digests.item(1).getTextContent()).as("SignedProperties DigestValue")
                .isEqualTo(b64hex(signedProps.getBytes(StandardCharsets.UTF_8)));
        // 4. certificate digest
        assertThat(digests.item(2).getTextContent()).as("CertDigest")
                .isEqualTo(b64hex(certB64.getBytes(StandardCharsets.US_ASCII)));

        // 5. QR
        Map<Integer, byte[]> qr = new LinkedHashMap<>();
        String qrB64 = null;
        NodeList docRefs = doc.getElementsByTagNameNS(CAC, "AdditionalDocumentReference");
        for (int i = 0; i < docRefs.getLength(); i++) {
            Element ref = (Element) docRefs.item(i);
            if ("QR".equals(ref.getElementsByTagNameNS(CBC, "ID").item(0).getTextContent())) {
                qrB64 = ref.getElementsByTagNameNS(CBC, "EmbeddedDocumentBinaryObject").item(0).getTextContent();
            }
        }
        byte[] tlv = Base64.getDecoder().decode(qrB64);
        for (int p = 0; p < tlv.length; ) {
            int tag = tlv[p] & 0xff;
            int len = tlv[p + 1] & 0xff;
            byte[] v = new byte[len];
            System.arraycopy(tlv, p + 2, v, 0, len);
            qr.put(tag, v);
            p += 2 + len;
        }
        assertThat(qr.keySet()).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9);
        assertThat(new String(qr.get(6), StandardCharsets.US_ASCII)).isEqualTo(invoiceHash);
        assertThat(qr.get(7)).isEqualTo(Base64.getEncoder().encodeToString(sig).getBytes(StandardCharsets.US_ASCII));
        assertThat(qr.get(8)).isEqualTo(cert.getSubjectPublicKeyInfo().getEncoded());
        assertThat(qr.get(9)).isEqualTo(cert.getSignature());
        assertThat(new String(qr.get(4), StandardCharsets.UTF_8)).isEqualTo(text(doc, CBC, "TaxInclusiveAmount"));
        assertThat(new String(qr.get(3), StandardCharsets.UTF_8))
                .isEqualTo(text(doc, CBC, "IssueDate") + "T" + text(doc, CBC, "IssueTime"));
        return new Verified(invoiceHash, qr, doc);
    }

    static String text(Document doc, String ns, String local) {
        return doc.getElementsByTagNameNS(ns, local).item(0).getTextContent();
    }

    private static Document parse(String xml) throws Exception {
        DocumentBuilderFactory f = DocumentBuilderFactory.newInstance();
        f.setNamespaceAware(true);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        return f.newDocumentBuilder().parse(new ByteArrayInputStream(xml.getBytes(StandardCharsets.UTF_8)));
    }

    private static void remove(NodeList nodes) {
        for (int i = nodes.getLength() - 1; i >= 0; i--) {
            Node n = nodes.item(i);
            n.getParentNode().removeChild(n);
        }
    }

    private static byte[] sha256(byte[] b) throws Exception {
        return MessageDigest.getInstance("SHA-256").digest(b);
    }

    private static String b64hex(byte[] b) throws Exception {
        return Base64.getEncoder().encodeToString(HexFormat.of().formatHex(sha256(b)).getBytes(StandardCharsets.US_ASCII));
    }
}
