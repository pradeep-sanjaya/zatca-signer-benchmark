package com.rnd.zatca.web;

import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.rnd.zatca.chain.StoredInvoice;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

@JsonPropertyOrder({"uuid", "deviceId", "invoiceNumber", "icv", "invoiceHash", "previousInvoiceHash",
        "signingTime", "qrCode", "totals", "signedXml"})
public record SignResponse(String uuid, String deviceId, String invoiceNumber, long icv, String invoiceHash,
                           String previousInvoiceHash, String signingTime, String qrCode, Totals totals,
                           String signedXml) {

    @JsonPropertyOrder({"lineExtension", "taxExclusive", "vatTotal", "taxInclusive", "payable"})
    public record Totals(String lineExtension, String taxExclusive, String vatTotal, String taxInclusive,
                         String payable) {}

    static SignResponse of(StoredInvoice i) {
        return new SignResponse(i.uuid(), i.deviceId(), i.invoiceNumber(), i.icv(), i.invoiceHash(),
                i.previousInvoiceHash(), i.signingTime(), i.qrCode(),
                new Totals(i.lineExtension(), i.taxExclusive(), i.vatTotal(), i.taxInclusive(), i.payable()),
                Base64.getEncoder().encodeToString(i.signedXml().getBytes(StandardCharsets.UTF_8)));
    }
}
