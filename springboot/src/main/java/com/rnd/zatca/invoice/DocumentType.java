package com.rnd.zatca.invoice;

public enum DocumentType {
    INVOICE("388"), CREDIT_NOTE("381"), DEBIT_NOTE("383");

    public final String code;

    DocumentType(String code) {
        this.code = code;
    }

    public boolean isNote() {
        return this != INVOICE;
    }
}
