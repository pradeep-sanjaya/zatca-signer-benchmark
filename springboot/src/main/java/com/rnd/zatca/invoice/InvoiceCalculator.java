package com.rnd.zatca.invoice;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Validates the request (spec/API.md "Validation") and computes all amounts (spec "Calculation"). */
public final class InvoiceCalculator {

    private static final java.util.regex.Pattern VAT = java.util.regex.Pattern.compile("^3[0-9]{13}3$");
    private static final java.util.regex.Pattern UUID = java.util.regex.Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$");
    private static final java.util.regex.Pattern DATE = java.util.regex.Pattern.compile("^[0-9]{4}-[0-9]{2}-[0-9]{2}$");
    private static final java.util.regex.Pattern TIME = java.util.regex.Pattern.compile("^([01][0-9]|2[0-3]):[0-5][0-9]:[0-5][0-9]$");
    private static final java.util.regex.Pattern PAYMENT = java.util.regex.Pattern.compile("^[0-9A-Za-z]{1,10}$");
    private static final java.util.regex.Pattern ID_VALUE = java.util.regex.Pattern.compile("^[0-9A-Za-z]{1,40}$");
    private static final java.util.regex.Pattern BUILDING = java.util.regex.Pattern.compile("^[0-9]{4}$");
    private static final java.util.regex.Pattern POSTAL = java.util.regex.Pattern.compile("^[0-9]{5}$");
    private static final java.util.regex.Pattern QTY = java.util.regex.Pattern.compile("^[0-9]{1,12}(\\.[0-9]{1,6})?$");
    private static final java.util.regex.Pattern PRICE = java.util.regex.Pattern.compile("^[0-9]{1,12}(\\.[0-9]{1,2})?$");
    private static final java.util.regex.Pattern RATE = java.util.regex.Pattern.compile("^[0-9]{1,3}(\\.[0-9]{1,2})?$");
    private static final java.util.Set<String> SCHEMES = java.util.Set.of("CRN", "MOM", "MLS", "700", "SAG", "OTH");
    private static final java.util.Set<String> CATEGORIES = java.util.Set.of("S", "Z", "E", "O");
    private static final BigDecimal HUNDRED = BigDecimal.valueOf(100);
    private static final BigDecimal STANDARD_RATE = BigDecimal.valueOf(15);
    private static final int MAX_LINES = 1000;

    private InvoiceCalculator() {}

    public static CalculatedInvoice calculate(SignRequest r) {
        List<FieldError> errors = new ArrayList<>();
        if (r == null) {
            throw ApiException.badRequest("request body is required");
        }
        if (r.deviceId() != null && r.deviceId().isBlank()) {
            errors.add(new FieldError("deviceId", "must not be blank (omit it to use the auto pool)"));
        }
        if (required(errors, "uuid", r.uuid()) && !UUID.matcher(r.uuid()).matches()) {
            errors.add(new FieldError("uuid", "must be a UUID"));
        }
        if (required(errors, "invoiceNumber", r.invoiceNumber()) && r.invoiceNumber().length() > 127) {
            errors.add(new FieldError("invoiceNumber", "must be at most 127 characters"));
        }
        xmlSafe(errors, "invoiceNumber", r.invoiceNumber());

        DocumentType type = DocumentType.INVOICE;
        if (r.documentType() != null) {
            try {
                type = DocumentType.valueOf(r.documentType());
            } catch (IllegalArgumentException e) {
                errors.add(new FieldError("documentType", "must be INVOICE, CREDIT_NOTE or DEBIT_NOTE"));
            }
        }
        if (required(errors, "issueDate", r.issueDate()) && !validDate(r.issueDate())) {
            errors.add(new FieldError("issueDate", "must be a valid date YYYY-MM-DD"));
        }
        if (required(errors, "issueTime", r.issueTime()) && !TIME.matcher(r.issueTime()).matches()) {
            errors.add(new FieldError("issueTime", "must be HH:mm:ss"));
        }
        if (r.currency() != null && !"SAR".equals(r.currency())) {
            errors.add(new FieldError("currency", "only SAR is supported"));
        }
        String paymentMeans = r.paymentMeansCode() == null ? "10" : r.paymentMeansCode();
        if (!PAYMENT.matcher(paymentMeans).matches()) {
            errors.add(new FieldError("paymentMeansCode", "must match ^[0-9A-Za-z]{1,10}$"));
        }
        String billingRef = r.billingReference() == null ? null : r.billingReference().invoiceNumber();
        if (type.isNote()) {
            required(errors, "billingReference.invoiceNumber", billingRef);
            required(errors, "noteReason", r.noteReason());
        }
        xmlSafe(errors, "billingReference.invoiceNumber", billingRef);
        xmlSafe(errors, "noteReason", r.noteReason());

        validateSeller(errors, r.seller());
        validateBuyer(errors, r.buyer());

        List<SignRequest.Line> lines = r.lines();
        if (lines == null || lines.isEmpty() || lines.size() > MAX_LINES) {
            errors.add(new FieldError("lines", "must contain 1 to " + MAX_LINES + " lines"));
            lines = List.of();
        }
        for (int i = 0; i < lines.size(); i++) {
            validateLine(errors, "lines[" + i + "]", lines.get(i));
        }
        if (!errors.isEmpty()) {
            throw ApiException.validation(errors);
        }
        return compute(r, type, paymentMeans, billingRef, lines);
    }

    private static CalculatedInvoice compute(SignRequest r, DocumentType type, String paymentMeans,
                                             String billingRef, List<SignRequest.Line> lines) {
        List<CalculatedInvoice.Line> out = new ArrayList<>(lines.size());
        Map<String, BigDecimal> taxable = new LinkedHashMap<>();
        Map<String, SignRequest.Line> firstOfGroup = new LinkedHashMap<>();
        BigDecimal sumNet = BigDecimal.ZERO;

        for (int i = 0; i < lines.size(); i++) {
            SignRequest.Line l = lines.get(i);
            BigDecimal rate = new BigDecimal(l.vatRate());
            BigDecimal net = round2(new BigDecimal(l.quantity()).multiply(new BigDecimal(l.unitPrice())));
            BigDecimal vat = round2(net.multiply(rate).divide(HUNDRED));
            String rate2 = fmt2(rate);
            String key = l.vatCategory() + "|" + rate2;
            taxable.merge(key, net, BigDecimal::add);
            firstOfGroup.putIfAbsent(key, l);
            sumNet = sumNet.add(net);
            out.add(new CalculatedInvoice.Line(i + 1, l.name(),
                    new BigDecimal(l.quantity()).setScale(6, RoundingMode.UNNECESSARY).toPlainString(),
                    fmt2(new BigDecimal(l.unitPrice())), fmt2(net), fmt2(vat), fmt2(net.add(vat)),
                    l.vatCategory(), rate2));
        }

        List<CalculatedInvoice.Subtotal> subtotals = new ArrayList<>();
        BigDecimal vatTotal = BigDecimal.ZERO;
        for (Map.Entry<String, BigDecimal> e : taxable.entrySet()) {
            SignRequest.Line first = firstOfGroup.get(e.getKey());
            BigDecimal rate = new BigDecimal(first.vatRate());
            BigDecimal tax = round2(e.getValue().multiply(rate).divide(HUNDRED));
            vatTotal = vatTotal.add(tax);
            boolean exempt = !"S".equals(first.vatCategory());
            subtotals.add(new CalculatedInvoice.Subtotal(first.vatCategory(), fmt2(rate), fmt2(e.getValue()),
                    fmt2(tax), exempt ? first.exemptionReasonCode() : null, exempt ? first.exemptionReason() : null));
        }
        BigDecimal inclusive = sumNet.add(vatTotal);
        CalculatedInvoice.Totals totals = new CalculatedInvoice.Totals(
                fmt2(sumNet), fmt2(sumNet), fmt2(vatTotal), fmt2(inclusive), fmt2(inclusive));
        checkExpected(r.expectedTotals(), totals);

        return new CalculatedInvoice(r.deviceId(), r.uuid().toLowerCase(Locale.ROOT), r.invoiceNumber(), type,
                r.issueDate(), r.issueTime(), paymentMeans, billingRef, type.isNote() ? r.noteReason() : null,
                r.seller(), r.buyer(), out, subtotals, totals);
    }

    private static void checkExpected(SignRequest.ExpectedTotals expected, CalculatedInvoice.Totals totals) {
        if (expected == null) {
            return;
        }
        List<FieldError> errors = new ArrayList<>();
        mismatch(errors, "expectedTotals.taxExclusive", expected.taxExclusive(), totals.taxExclusive());
        mismatch(errors, "expectedTotals.vatTotal", expected.vatTotal(), totals.vatTotal());
        mismatch(errors, "expectedTotals.taxInclusive", expected.taxInclusive(), totals.taxInclusive());
        if (!errors.isEmpty()) {
            throw ApiException.unprocessable("expected totals differ from the computed totals", errors);
        }
    }

    private static void mismatch(List<FieldError> errors, String field, String expected, String actual) {
        if (expected == null) {
            return;
        }
        boolean same;
        try {
            same = new BigDecimal(expected).compareTo(new BigDecimal(actual)) == 0;
        } catch (NumberFormatException e) {
            same = false;
        }
        if (!same) {
            errors.add(new FieldError(field, "expected " + expected + " but computed " + actual));
        }
    }

    private static void validateSeller(List<FieldError> errors, SignRequest.Seller s) {
        if (s == null) {
            errors.add(new FieldError("seller", "is required"));
            return;
        }
        if (required(errors, "seller.name", s.name())
                && s.name().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 255) {
            errors.add(new FieldError("seller.name", "must be at most 255 UTF-8 bytes"));
        }
        xmlSafe(errors, "seller.name", s.name());
        if (required(errors, "seller.vatNumber", s.vatNumber()) && !VAT.matcher(s.vatNumber()).matches()) {
            errors.add(new FieldError("seller.vatNumber", "must be 15 digits starting and ending with 3"));
        }
        SignRequest.Identification id = s.identification();
        if (id == null) {
            errors.add(new FieldError("seller.identification", "is required"));
        } else {
            if (required(errors, "seller.identification.scheme", id.scheme()) && !SCHEMES.contains(id.scheme())) {
                errors.add(new FieldError("seller.identification.scheme", "must be one of CRN MOM MLS 700 SAG OTH"));
            }
            if (required(errors, "seller.identification.value", id.value()) && !ID_VALUE.matcher(id.value()).matches()) {
                errors.add(new FieldError("seller.identification.value", "must match ^[0-9A-Za-z]{1,40}$"));
            }
        }
        SignRequest.Address a = s.address();
        if (a == null) {
            errors.add(new FieldError("seller.address", "is required"));
            return;
        }
        required(errors, "seller.address.street", a.street());
        xmlSafe(errors, "seller.address.street", a.street());
        required(errors, "seller.address.district", a.district());
        xmlSafe(errors, "seller.address.district", a.district());
        required(errors, "seller.address.city", a.city());
        xmlSafe(errors, "seller.address.city", a.city());
        if (required(errors, "seller.address.buildingNumber", a.buildingNumber())
                && !BUILDING.matcher(a.buildingNumber()).matches()) {
            errors.add(new FieldError("seller.address.buildingNumber", "must be 4 digits"));
        }
        if (required(errors, "seller.address.additionalNumber", a.additionalNumber())
                && !BUILDING.matcher(a.additionalNumber()).matches()) {
            errors.add(new FieldError("seller.address.additionalNumber", "must be 4 digits"));
        }
        if (required(errors, "seller.address.postalZone", a.postalZone()) && !POSTAL.matcher(a.postalZone()).matches()) {
            errors.add(new FieldError("seller.address.postalZone", "must be 5 digits"));
        }
    }

    private static void validateBuyer(List<FieldError> errors, SignRequest.Buyer b) {
        if (b == null) {
            return;
        }
        required(errors, "buyer.name", b.name());
        xmlSafe(errors, "buyer.name", b.name());
        if (b.vatNumber() != null && !VAT.matcher(b.vatNumber()).matches()) {
            errors.add(new FieldError("buyer.vatNumber", "must be 15 digits starting and ending with 3"));
        }
    }

    private static void validateLine(List<FieldError> errors, String p, SignRequest.Line l) {
        if (l == null) {
            errors.add(new FieldError(p, "is required"));
            return;
        }
        required(errors, p + ".name", l.name());
        xmlSafe(errors, p + ".name", l.name());
        if (l.quantity() == null || !QTY.matcher(l.quantity()).matches()
                || new BigDecimal(l.quantity()).signum() <= 0) {
            errors.add(new FieldError(p + ".quantity", "must match ^[0-9]{1,12}(\\.[0-9]{1,6})?$ and be > 0"));
        }
        if (l.unitPrice() == null || !PRICE.matcher(l.unitPrice()).matches()) {
            errors.add(new FieldError(p + ".unitPrice", "must match ^[0-9]{1,12}(\\.[0-9]{1,2})?$"));
        }
        boolean categoryOk = l.vatCategory() != null && CATEGORIES.contains(l.vatCategory());
        if (!categoryOk) {
            errors.add(new FieldError(p + ".vatCategory", "must be S, Z, E or O"));
        }
        if (l.vatRate() == null || !RATE.matcher(l.vatRate()).matches()) {
            errors.add(new FieldError(p + ".vatRate", "must match ^[0-9]{1,3}(\\.[0-9]{1,2})?$"));
        } else if (categoryOk) {
            BigDecimal expected = "S".equals(l.vatCategory()) ? STANDARD_RATE : BigDecimal.ZERO;
            if (new BigDecimal(l.vatRate()).compareTo(expected) != 0) {
                errors.add(new FieldError(p + ".vatRate", "must be " + expected + " for category " + l.vatCategory()));
            }
        }
        if (categoryOk && !"S".equals(l.vatCategory())) {
            required(errors, p + ".exemptionReasonCode", l.exemptionReasonCode());
            required(errors, p + ".exemptionReason", l.exemptionReason());
        }
        xmlSafe(errors, p + ".exemptionReasonCode", l.exemptionReasonCode());
        xmlSafe(errors, p + ".exemptionReason", l.exemptionReason());
    }

    private static boolean required(List<FieldError> errors, String field, String value) {
        if (value == null || value.isBlank()) {
            errors.add(new FieldError(field, "is required"));
            return false;
        }
        return true;
    }

    /** Rejects characters that XML 1.0 cannot carry (they would make the signed document unparseable). */
    private static void xmlSafe(List<FieldError> errors, String field, String value) {
        if (value == null) {
            return;
        }
        for (int i = 0; i < value.length(); ) {
            int c = value.codePointAt(i);
            boolean ok = c == 0x9 || c == 0xA || c == 0xD || (c >= 0x20 && c <= 0xD7FF)
                    || (c >= 0xE000 && c <= 0xFFFD) || (c >= 0x10000 && c <= 0x10FFFF);
            if (!ok) {
                errors.add(new FieldError(field, "contains a character not allowed in XML"));
                return;
            }
            i += Character.charCount(c);
        }
    }

    private static boolean validDate(String s) {
        if (!DATE.matcher(s).matches()) {
            return false;
        }
        try {
            java.time.LocalDate.parse(s);
            return true;
        } catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }

    private static BigDecimal round2(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP);
    }

    private static String fmt2(BigDecimal v) {
        return v.setScale(2, RoundingMode.HALF_UP).toPlainString();
    }
}
