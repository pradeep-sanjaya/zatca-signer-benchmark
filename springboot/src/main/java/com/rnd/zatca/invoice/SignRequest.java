package com.rnd.zatca.invoice;

import java.util.List;

/** Request body of POST /v1/invoices/simplified/sign. Amounts are strings: no binary floating point. */
public record SignRequest(
        String deviceId,
        String uuid,
        String invoiceNumber,
        String documentType,
        String issueDate,
        String issueTime,
        String currency,
        String paymentMeansCode,
        BillingReference billingReference,
        String noteReason,
        Seller seller,
        Buyer buyer,
        List<Line> lines,
        ExpectedTotals expectedTotals) {

    public record BillingReference(String invoiceNumber) {}

    public record Seller(String name, String vatNumber, Identification identification, Address address) {}

    public record Identification(String scheme, String value) {}

    public record Address(String street, String buildingNumber, String additionalNumber, String district, String city, String postalZone) {}

    public record Buyer(String name, String vatNumber) {}

    public record Line(String name, String quantity, String unitPrice, String vatCategory, String vatRate,
                       String exemptionReasonCode, String exemptionReason) {}

    public record ExpectedTotals(String taxExclusive, String vatTotal, String taxInclusive) {}
}
