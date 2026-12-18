package com.rnd.zatca.chain;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;

/** ICV/PIH chain per device plus the signed invoices (the audit copy and idempotency record). */
@Repository
public class InvoiceStore {
    public static final String GENESIS_PIH =
            "NWZlY2ViNjZmZmM4NmYzOGQ5NTI3ODZjNmQ2OTZjNzljMmRiYzIzOWRkNGU5MWI0NjcyOWQ3M2EyN2ZiNTdlOQ==";

    private final JdbcClient jdbc;

    public InvoiceStore(JdbcClient jdbc) {
        this.jdbc = jdbc;
    }

    public record ChainState(String deviceId, long lastIcv, String lastHash) {}

    public void ensureDevice(String deviceId) {
        boolean exists = jdbc.sql("SELECT 1 FROM egs_chain WHERE device_id = ?").param(deviceId)
                .query(Integer.class).optional().isPresent();
        if (!exists) {
            try {
                jdbc.sql("INSERT INTO egs_chain (device_id, last_icv, last_invoice_hash, updated_at) VALUES (?, 0, ?, ?)")
                        .params(deviceId, GENESIS_PIH, OffsetDateTime.now()).update();
            } catch (DuplicateKeyException ignored) {
                // another instance created it first
            }
        }
    }

    /** Must run inside a transaction: the row lock serialises signing per device. */
    public ChainState lockChain(String deviceId) {
        return jdbc.sql("SELECT device_id, last_icv, last_invoice_hash FROM egs_chain WHERE device_id = ? FOR UPDATE")
                .param(deviceId)
                .query((rs, n) -> new ChainState(rs.getString(1), rs.getLong(2), rs.getString(3)))
                .single();
    }

    /**
     * Auto pool: locks the least recently used device of {@code pool} that no other transaction (from any
     * instance) holds. Empty if every pool device is currently locked. Must run inside a transaction.
     */
    public Optional<ChainState> lockFreeDevice(List<String> pool) {
        String in = String.join(", ", java.util.Collections.nCopies(pool.size(), "?"));
        return jdbc.sql("SELECT device_id, last_icv, last_invoice_hash FROM egs_chain WHERE device_id IN (" + in + ")"
                        + " ORDER BY updated_at, device_id LIMIT 1 FOR UPDATE SKIP LOCKED")
                .params(pool)
                .query((rs, n) -> new ChainState(rs.getString(1), rs.getLong(2), rs.getString(3)))
                .optional();
    }

    public void advanceChain(String deviceId, long icv, String invoiceHash) {
        jdbc.sql("UPDATE egs_chain SET last_icv = ?, last_invoice_hash = ?, updated_at = ? WHERE device_id = ?")
                .params(icv, invoiceHash, OffsetDateTime.now(), deviceId).update();
    }

    public void insert(StoredInvoice i) {
        jdbc.sql("""
                INSERT INTO signed_invoice (uuid, device_id, invoice_number, icv, invoice_hash, previous_invoice_hash,
                  signing_time, qr_code, line_extension, tax_exclusive, vat_total, tax_inclusive, payable, signed_xml,
                  request_fingerprint, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""")
                .params(i.uuid(), i.deviceId(), i.invoiceNumber(), i.icv(), i.invoiceHash(), i.previousInvoiceHash(),
                        i.signingTime(), i.qrCode(), i.lineExtension(), i.taxExclusive(), i.vatTotal(),
                        i.taxInclusive(), i.payable(), i.signedXml(), i.requestFingerprint(), OffsetDateTime.now())
                .update();
    }

    public Optional<StoredInvoice> find(String uuid) {
        return jdbc.sql("""
                SELECT uuid, device_id, invoice_number, icv, invoice_hash, previous_invoice_hash, signing_time, qr_code,
                  line_extension, tax_exclusive, vat_total, tax_inclusive, payable, signed_xml, request_fingerprint
                FROM signed_invoice WHERE uuid = ?""")
                .param(uuid)
                .query((rs, n) -> new StoredInvoice(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4),
                        rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9),
                        rs.getString(10), rs.getString(11), rs.getString(12), rs.getString(13), rs.getString(14),
                        rs.getString(15)))
                .optional();
    }
}
