package com.rnd.zatca.xml;

import com.rnd.zatca.invoice.CalculatedInvoice;
import com.rnd.zatca.invoice.SignRequest;

/**
 * Builds the UBL 2.1 simplified invoice in canonical form (spec/API.md "XML generation rules").
 *
 * <p>The document is split so the chain-independent parts are built before the device lock is taken:
 * {@code head} (ProfileID … BillingReference) and {@code partB} (supplier … invoice lines). Only the
 * ICV/PIH references are added under the lock.
 */
public final class InvoiceXmlWriter {

    public static final String XML_DECLARATION = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n";
    public static final String ROOT_START = "<Invoice"
            + " xmlns=\"urn:oasis:names:specification:ubl:schema:xsd:Invoice-2\""
            + " xmlns:cac=\"urn:oasis:names:specification:ubl:schema:xsd:CommonAggregateComponents-2\""
            + " xmlns:cbc=\"urn:oasis:names:specification:ubl:schema:xsd:CommonBasicComponents-2\""
            + " xmlns:ext=\"urn:oasis:names:specification:ubl:schema:xsd:CommonExtensionComponents-2\">";
    public static final String ROOT_END = "</Invoice>";
    private static final String SAR = "SAR";
    private static final String[] CUR = {"currencyID", SAR};

    private InvoiceXmlWriter() {}

    /** Parts of the invoice that do not depend on the device chain. */
    public record Parts(String head, String partB) {}

    public static Parts build(CalculatedInvoice inv) {
        return new Parts(head(inv), partB(inv));
    }

    /** ICV + PIH additional document references (the only chain-dependent part of the hash view). */
    public static String chainReferences(long icv, String previousHash) {
        return new Xml(400)
                .open("cac:AdditionalDocumentReference").leaf("cbc:ID", "ICV").leaf("cbc:UUID", Long.toString(icv))
                .close("cac:AdditionalDocumentReference")
                .open("cac:AdditionalDocumentReference").leaf("cbc:ID", "PIH")
                .open("cac:Attachment").leaf("cbc:EmbeddedDocumentBinaryObject", previousHash, "mimeCode", "text/plain")
                .close("cac:Attachment").close("cac:AdditionalDocumentReference")
                .toString();
    }

    /** QR reference plus the cac:Signature marker: both excluded from the invoice hash. */
    public static String qrAndSignatureMarker(String qrBase64) {
        return new Xml(1200)
                .open("cac:AdditionalDocumentReference").leaf("cbc:ID", "QR")
                .open("cac:Attachment").leaf("cbc:EmbeddedDocumentBinaryObject", qrBase64, "mimeCode", "text/plain")
                .close("cac:Attachment").close("cac:AdditionalDocumentReference")
                .open("cac:Signature")
                .leaf("cbc:ID", "urn:oasis:names:specification:ubl:signature:Invoice")
                .leaf("cbc:SignatureMethod", "urn:oasis:names:specification:ubl:dsig:enveloped:xades")
                .close("cac:Signature")
                .toString();
    }

    private static String head(CalculatedInvoice inv) {
        Xml x = new Xml(800)
                .leaf("cbc:ProfileID", "reporting:1.0")
                .leaf("cbc:ID", inv.invoiceNumber())
                .leaf("cbc:UUID", inv.uuid())
                .leaf("cbc:IssueDate", inv.issueDate())
                .leaf("cbc:IssueTime", inv.issueTime())
                .leaf("cbc:InvoiceTypeCode", inv.documentType().code, "name", "0200000")
                .leaf("cbc:DocumentCurrencyCode", SAR)
                .leaf("cbc:TaxCurrencyCode", SAR);
        if (inv.documentType().isNote()) {
            x.open("cac:BillingReference").open("cac:InvoiceDocumentReference")
                    .leaf("cbc:ID", inv.billingReference())
                    .close("cac:InvoiceDocumentReference").close("cac:BillingReference");
        }
        return x.toString();
    }

    private static String partB(CalculatedInvoice inv) {
        Xml x = new Xml(2000 + inv.lines().size() * 900);
        SignRequest.Seller s = inv.seller();
        x.open("cac:AccountingSupplierParty").open("cac:Party")
                .open("cac:PartyIdentification")
                .leaf("cbc:ID", s.identification().value(), "schemeID", s.identification().scheme())
                .close("cac:PartyIdentification")
                .open("cac:PostalAddress")
                .leaf("cbc:StreetName", s.address().street())
                .leaf("cbc:BuildingNumber", s.address().buildingNumber())
                .leaf("cbc:PlotIdentification", s.address().additionalNumber())
                .leaf("cbc:CitySubdivisionName", s.address().district())
                .leaf("cbc:CityName", s.address().city())
                .leaf("cbc:PostalZone", s.address().postalZone())
                .open("cac:Country").leaf("cbc:IdentificationCode", "SA").close("cac:Country")
                .close("cac:PostalAddress")
                .open("cac:PartyTaxScheme").leaf("cbc:CompanyID", s.vatNumber())
                .open("cac:TaxScheme").leaf("cbc:ID", "VAT").close("cac:TaxScheme").close("cac:PartyTaxScheme")
                .open("cac:PartyLegalEntity").leaf("cbc:RegistrationName", s.name()).close("cac:PartyLegalEntity")
                .close("cac:Party").close("cac:AccountingSupplierParty");

        x.open("cac:AccountingCustomerParty");
        SignRequest.Buyer b = inv.buyer();
        if (b != null) {
            x.open("cac:Party");
            if (b.vatNumber() != null) {
                x.open("cac:PartyTaxScheme").leaf("cbc:CompanyID", b.vatNumber())
                        .open("cac:TaxScheme").leaf("cbc:ID", "VAT").close("cac:TaxScheme").close("cac:PartyTaxScheme");
            }
            x.open("cac:PartyLegalEntity").leaf("cbc:RegistrationName", b.name()).close("cac:PartyLegalEntity")
                    .close("cac:Party");
        }
        x.close("cac:AccountingCustomerParty");

        x.open("cac:PaymentMeans").leaf("cbc:PaymentMeansCode", inv.paymentMeansCode());
        if (inv.noteReason() != null) {
            x.leaf("cbc:InstructionNote", inv.noteReason());
        }
        x.close("cac:PaymentMeans");

        CalculatedInvoice.Totals t = inv.totals();
        x.open("cac:TaxTotal").leaf("cbc:TaxAmount", t.vatTotal(), CUR).close("cac:TaxTotal");
        x.open("cac:TaxTotal").leaf("cbc:TaxAmount", t.vatTotal(), CUR);
        for (CalculatedInvoice.Subtotal st : inv.subtotals()) {
            x.open("cac:TaxSubtotal")
                    .leaf("cbc:TaxableAmount", st.taxable(), CUR)
                    .leaf("cbc:TaxAmount", st.tax(), CUR)
                    .open("cac:TaxCategory")
                    .leaf("cbc:ID", st.category(), "schemeAgencyID", "6", "schemeID", "UN/ECE 5305")
                    .leaf("cbc:Percent", st.rate());
            if (st.exemptionReasonCode() != null) {
                x.leaf("cbc:TaxExemptionReasonCode", st.exemptionReasonCode())
                        .leaf("cbc:TaxExemptionReason", st.exemptionReason());
            }
            x.open("cac:TaxScheme").leaf("cbc:ID", "VAT", "schemeAgencyID", "6", "schemeID", "UN/ECE 5153")
                    .close("cac:TaxScheme").close("cac:TaxCategory").close("cac:TaxSubtotal");
        }
        x.close("cac:TaxTotal");

        x.open("cac:LegalMonetaryTotal")
                .leaf("cbc:LineExtensionAmount", t.lineExtension(), CUR)
                .leaf("cbc:TaxExclusiveAmount", t.taxExclusive(), CUR)
                .leaf("cbc:TaxInclusiveAmount", t.taxInclusive(), CUR)
                .leaf("cbc:AllowanceTotalAmount", "0.00", CUR)
                .leaf("cbc:PrepaidAmount", "0.00", CUR)
                .leaf("cbc:PayableAmount", t.payable(), CUR)
                .close("cac:LegalMonetaryTotal");

        for (CalculatedInvoice.Line l : inv.lines()) {
            x.open("cac:InvoiceLine")
                    .leaf("cbc:ID", Integer.toString(l.id()))
                    .leaf("cbc:InvoicedQuantity", l.quantity(), "unitCode", "PCE")
                    .leaf("cbc:LineExtensionAmount", l.net(), CUR)
                    .open("cac:TaxTotal")
                    .leaf("cbc:TaxAmount", l.vat(), CUR)
                    .leaf("cbc:RoundingAmount", l.gross(), CUR)
                    .close("cac:TaxTotal")
                    .open("cac:Item").leaf("cbc:Name", l.name())
                    .open("cac:ClassifiedTaxCategory").leaf("cbc:ID", l.category()).leaf("cbc:Percent", l.rate())
                    .open("cac:TaxScheme").leaf("cbc:ID", "VAT").close("cac:TaxScheme")
                    .close("cac:ClassifiedTaxCategory").close("cac:Item")
                    .open("cac:Price").leaf("cbc:PriceAmount", l.unitPrice(), CUR).close("cac:Price")
                    .close("cac:InvoiceLine");
        }
        return x.toString();
    }
}
