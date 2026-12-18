package com.rnd.zatca.xml;

import com.rnd.zatca.crypto.DeviceCredentials;

/** XAdES enveloped signature block (ext:UBLExtensions) in the layout the ZATCA SDK produces. */
public final class SignatureXmlWriter {
    private SignatureXmlWriter() {}

    private static final String SP_1 = "<xades:SignedProperties xmlns:xades=\"http://uri.etsi.org/01903/v1.3.2#\" Id=\"xadesSignedProperties\">\n"
            + " ".repeat(36) + "<xades:SignedSignatureProperties>\n"
            + " ".repeat(40) + "<xades:SigningTime>";
    private static final String SP_2 = "</xades:SigningTime>\n"
            + " ".repeat(40) + "<xades:SigningCertificate>\n"
            + " ".repeat(44) + "<xades:Cert>\n"
            + " ".repeat(48) + "<xades:CertDigest>\n"
            + " ".repeat(52) + "<ds:DigestMethod xmlns:ds=\"http://www.w3.org/2000/09/xmldsig#\" Algorithm=\"http://www.w3.org/2001/04/xmlenc#sha256\"/>\n"
            + " ".repeat(52) + "<ds:DigestValue xmlns:ds=\"http://www.w3.org/2000/09/xmldsig#\">";
    private static final String SP_3 = "</ds:DigestValue>\n"
            + " ".repeat(48) + "</xades:CertDigest>\n"
            + " ".repeat(48) + "<xades:IssuerSerial>\n"
            + " ".repeat(52) + "<ds:X509IssuerName xmlns:ds=\"http://www.w3.org/2000/09/xmldsig#\">";
    private static final String SP_4 = "</ds:X509IssuerName>\n"
            + " ".repeat(52) + "<ds:X509SerialNumber xmlns:ds=\"http://www.w3.org/2000/09/xmldsig#\">";
    private static final String SP_5 = "</ds:X509SerialNumber>\n"
            + " ".repeat(48) + "</xades:IssuerSerial>\n"
            + " ".repeat(44) + "</xades:Cert>\n"
            + " ".repeat(40) + "</xades:SigningCertificate>\n"
            + " ".repeat(36) + "</xades:SignedSignatureProperties>\n"
            + " ".repeat(32) + "</xades:SignedProperties>";

    /** The exact string that is hashed for the second ds:Reference and embedded verbatim in the document. */
    public static String signedProperties(String signingTime, DeviceCredentials c) {
        return SP_1 + signingTime + SP_2 + c.certificateHash() + SP_3 + Xml.escapeText(c.issuerName())
                + SP_4 + c.serialNumber() + SP_5;
    }

    public static String ublExtensions(String invoiceHash, String signedPropertiesHash, String signatureValue,
                                       DeviceCredentials c, String signedProperties) {
        return "<ext:UBLExtensions>\n"
                + "    <ext:UBLExtension>\n"
                + "        <ext:ExtensionURI>urn:oasis:names:specification:ubl:dsig:enveloped:xades</ext:ExtensionURI>\n"
                + "        <ext:ExtensionContent>\n"
                + "            <sig:UBLDocumentSignatures xmlns:sac=\"urn:oasis:names:specification:ubl:schema:xsd:SignatureAggregateComponents-2\" xmlns:sbc=\"urn:oasis:names:specification:ubl:schema:xsd:SignatureBasicComponents-2\" xmlns:sig=\"urn:oasis:names:specification:ubl:schema:xsd:CommonSignatureComponents-2\">\n"
                + "                <sac:SignatureInformation>\n"
                + "                    <cbc:ID>urn:oasis:names:specification:ubl:signature:1</cbc:ID>\n"
                + "                    <sbc:ReferencedSignatureID>urn:oasis:names:specification:ubl:signature:Invoice</sbc:ReferencedSignatureID>\n"
                + "                    <ds:Signature xmlns:ds=\"http://www.w3.org/2000/09/xmldsig#\" Id=\"signature\">\n"
                + "                        <ds:SignedInfo>\n"
                + "                            <ds:CanonicalizationMethod Algorithm=\"http://www.w3.org/2006/12/xml-c14n11\"/>\n"
                + "                            <ds:SignatureMethod Algorithm=\"http://www.w3.org/2001/04/xmldsig-more#ecdsa-sha256\"/>\n"
                + "                            <ds:Reference Id=\"invoiceSignedData\" URI=\"\">\n"
                + "                                <ds:Transforms>\n"
                + "                                    <ds:Transform Algorithm=\"http://www.w3.org/TR/1999/REC-xpath-19991116\">\n"
                + "                                        <ds:XPath>not(//ancestor-or-self::ext:UBLExtensions)</ds:XPath>\n"
                + "                                    </ds:Transform>\n"
                + "                                    <ds:Transform Algorithm=\"http://www.w3.org/TR/1999/REC-xpath-19991116\">\n"
                + "                                        <ds:XPath>not(//ancestor-or-self::cac:Signature)</ds:XPath>\n"
                + "                                    </ds:Transform>\n"
                + "                                    <ds:Transform Algorithm=\"http://www.w3.org/TR/1999/REC-xpath-19991116\">\n"
                + "                                        <ds:XPath>not(//ancestor-or-self::cac:AdditionalDocumentReference[cbc:ID='QR'])</ds:XPath>\n"
                + "                                    </ds:Transform>\n"
                + "                                    <ds:Transform Algorithm=\"http://www.w3.org/2006/12/xml-c14n11\"/>\n"
                + "                                </ds:Transforms>\n"
                + "                                <ds:DigestMethod Algorithm=\"http://www.w3.org/2001/04/xmlenc#sha256\"/>\n"
                + "                                <ds:DigestValue>" + invoiceHash + "</ds:DigestValue>\n"
                + "                            </ds:Reference>\n"
                + "                            <ds:Reference Type=\"http://www.w3.org/2000/09/xmldsig#SignatureProperties\" URI=\"#xadesSignedProperties\">\n"
                + "                                <ds:DigestMethod Algorithm=\"http://www.w3.org/2001/04/xmlenc#sha256\"/>\n"
                + "                                <ds:DigestValue>" + signedPropertiesHash + "</ds:DigestValue>\n"
                + "                            </ds:Reference>\n"
                + "                        </ds:SignedInfo>\n"
                + "                        <ds:SignatureValue>" + signatureValue + "</ds:SignatureValue>\n"
                + "                        <ds:KeyInfo>\n"
                + "                            <ds:X509Data>\n"
                + "                                <ds:X509Certificate>" + c.certificateBase64() + "</ds:X509Certificate>\n"
                + "                            </ds:X509Data>\n"
                + "                        </ds:KeyInfo>\n"
                + "                        <ds:Object>\n"
                + "                            <xades:QualifyingProperties xmlns:xades=\"http://uri.etsi.org/01903/v1.3.2#\" Target=\"signature\">\n"
                + "                                " + signedProperties + "\n"
                + "                            </xades:QualifyingProperties>\n"
                + "                        </ds:Object>\n"
                + "                    </ds:Signature>\n"
                + "                </sac:SignatureInformation>\n"
                + "            </sig:UBLDocumentSignatures>\n"
                + "        </ext:ExtensionContent>\n"
                + "    </ext:UBLExtension>\n"
                + "</ext:UBLExtensions>";
    }
}
