package com.rnd.zatca.chain;

public record StoredInvoice(
        String uuid,
        String deviceId,
        String invoiceNumber,
        long icv,
        String invoiceHash,
        String previousInvoiceHash,
        String signingTime,
        String qrCode,
        String lineExtension,
        String taxExclusive,
        String vatTotal,
        String taxInclusive,
        String payable,
        String signedXml,
        String requestFingerprint) {}
