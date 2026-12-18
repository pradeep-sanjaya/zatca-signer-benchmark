package com.rnd.zatca.invoice;

import java.util.List;

/** The validated request with every derived value already formatted exactly as it goes into the XML. */
public record CalculatedInvoice(
        String deviceId,
        String uuid,
        String invoiceNumber,
        DocumentType documentType,
        String issueDate,
        String issueTime,
        String paymentMeansCode,
        String billingReference,
        String noteReason,
        SignRequest.Seller seller,
        SignRequest.Buyer buyer,
        List<Line> lines,
        List<Subtotal> subtotals,
        Totals totals) {

    public record Line(int id, String name, String quantity, String unitPrice, String net, String vat,
                       String gross, String category, String rate) {}

    public record Subtotal(String category, String rate, String taxable, String tax,
                           String exemptionReasonCode, String exemptionReason) {}

    public record Totals(String lineExtension, String taxExclusive, String vatTotal, String taxInclusive,
                         String payable) {}
}
