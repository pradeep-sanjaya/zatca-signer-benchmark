CREATE TABLE IF NOT EXISTS egs_chain (
    device_id          VARCHAR(64)  PRIMARY KEY,
    last_icv           BIGINT       NOT NULL,
    last_invoice_hash  VARCHAR(100) NOT NULL,
    updated_at         TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE TABLE IF NOT EXISTS signed_invoice (
    uuid                   VARCHAR(36)  PRIMARY KEY,
    device_id              VARCHAR(64)  NOT NULL,
    invoice_number         VARCHAR(127) NOT NULL,
    icv                    BIGINT       NOT NULL,
    invoice_hash           VARCHAR(100) NOT NULL,
    previous_invoice_hash  VARCHAR(100) NOT NULL,
    signing_time           VARCHAR(19)  NOT NULL,
    qr_code                VARCHAR(2048) NOT NULL,
    line_extension         VARCHAR(20)  NOT NULL,
    tax_exclusive          VARCHAR(20)  NOT NULL,
    vat_total              VARCHAR(20)  NOT NULL,
    tax_inclusive          VARCHAR(20)  NOT NULL,
    payable                VARCHAR(20)  NOT NULL,
    signed_xml             TEXT         NOT NULL,
    request_fingerprint    VARCHAR(64)  NOT NULL,
    created_at             TIMESTAMP WITH TIME ZONE NOT NULL,
    CONSTRAINT uq_signed_invoice_device_icv UNIQUE (device_id, icv)
);
