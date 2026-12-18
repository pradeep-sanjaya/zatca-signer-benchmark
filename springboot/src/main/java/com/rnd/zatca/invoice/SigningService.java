package com.rnd.zatca.invoice;

import com.rnd.zatca.chain.InvoiceStore;
import com.rnd.zatca.chain.StoredInvoice;
import com.rnd.zatca.config.ZatcaProperties;
import com.rnd.zatca.crypto.CredentialRegistry;
import com.rnd.zatca.crypto.DeviceCredentials;
import com.rnd.zatca.crypto.EcdsaSigner;
import com.rnd.zatca.crypto.Hashes;
import com.rnd.zatca.qr.QrCode;
import com.rnd.zatca.xml.InvoiceXmlWriter;
import com.rnd.zatca.xml.SignatureXmlWriter;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.type.LogicalType;

@Service
public class SigningService {
    private static final DateTimeFormatter SIGNING_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");

    /** Strict reader: amounts must be JSON strings, as in every other implementation of the spec. */
    private static final JsonMapper JSON = JsonMapper.builder()
            .withCoercionConfig(LogicalType.Textual, c -> c
                    .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                    .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail))
            .build();

    private final CredentialRegistry credentials;
    private final InvoiceStore store;
    private final TransactionTemplate tx;
    private final ZoneId zone;
    private final String fixedSigningTime;
    private final List<String> autoPool;
    private final AtomicInteger roundRobin = new AtomicInteger();

    public SigningService(CredentialRegistry credentials, InvoiceStore store, TransactionTemplate tx,
                          ZatcaProperties props) {
        this.credentials = credentials;
        this.store = store;
        this.tx = tx;
        this.zone = ZoneId.of(props.zoneId() == null ? "Asia/Riyadh" : props.zoneId());
        this.fixedSigningTime = props.fixedSigningTime() == null || props.fixedSigningTime().isBlank()
                ? null : props.fixedSigningTime();
        credentials.deviceIds().forEach(store::ensureDevice);
        List<String> pool = props.autoPool() == null ? List.of()
                : props.autoPool().stream().map(String::trim).filter(id -> !id.isEmpty()).toList();
        this.autoPool = pool.isEmpty() ? List.copyOf(credentials.deviceIds()) : pool;
        for (String id : autoPool) {
            if (credentials.find(id).isEmpty()) {
                throw new IllegalStateException("auto pool device " + id + " is not configured");
            }
        }
    }

    public record Result(StoredInvoice invoice, boolean created) {}

    public Result sign(byte[] body) {
        SignRequest request;
        try {
            request = JSON.readValue(body, SignRequest.class);
        } catch (JacksonException e) {
            throw ApiException.badRequest("request body is not valid JSON for this API: " + e.getOriginalMessage());
        }
        CalculatedInvoice inv = InvoiceCalculator.calculate(request);
        if (inv.deviceId() != null && credentials.find(inv.deviceId()).isEmpty()) {
            throw ApiException.notFound("unknown deviceId " + inv.deviceId());
        }
        String fingerprint = Hashes.hex(Hashes.sha256(body));

        var existing = store.find(inv.uuid());
        if (existing.isPresent()) {
            return replay(existing.get(), fingerprint);
        }

        // Everything that does not depend on the chain is built before taking the device lock.
        InvoiceXmlWriter.Parts parts = InvoiceXmlWriter.build(inv);
        try {
            StoredInvoice stored = tx.execute(status -> signLocked(inv, parts, fingerprint));
            return new Result(stored, true);
        } catch (DuplicateKeyException e) {
            // Concurrent request with the same UUID won the race; our transaction (and ICV) was rolled back.
            return replay(store.find(inv.uuid()).orElseThrow(() -> e), fingerprint);
        }
    }

    public StoredInvoice get(String uuid) {
        return store.find(uuid.toLowerCase(java.util.Locale.ROOT))
                .orElseThrow(() -> ApiException.notFound("no invoice with uuid " + uuid));
    }

    private Result replay(StoredInvoice existing, String fingerprint) {
        if (!existing.requestFingerprint().equals(fingerprint)) {
            throw ApiException.conflict("uuid " + existing.uuid() + " was already signed with a different request");
        }
        return new Result(existing, false);
    }

    /** Explicit device: lock it. Auto: lock a free pool device, or wait on the next one round-robin. */
    private InvoiceStore.ChainState lockDevice(String requested) {
        if (requested != null) {
            return store.lockChain(requested);
        }
        return store.lockFreeDevice(autoPool).orElseGet(() ->
                store.lockChain(autoPool.get(Math.floorMod(roundRobin.getAndIncrement(), autoPool.size()))));
    }

    private StoredInvoice signLocked(CalculatedInvoice inv, InvoiceXmlWriter.Parts parts, String fingerprint) {
        InvoiceStore.ChainState chain = lockDevice(inv.deviceId());
        String deviceId = chain.deviceId();
        DeviceCredentials creds = credentials.find(deviceId).orElseThrow();
        long icv = chain.lastIcv() + 1;
        String pih = chain.lastHash();
        String chainRefs = InvoiceXmlWriter.chainReferences(icv, pih);

        // Invoice hash: the document without UBLExtensions, QR reference and cac:Signature, already canonical.
        String hashView = InvoiceXmlWriter.ROOT_START + parts.head() + chainRefs + parts.partB() + InvoiceXmlWriter.ROOT_END;
        byte[] hash = Hashes.sha256(hashView.getBytes(StandardCharsets.UTF_8));
        String invoiceHash = Hashes.base64(hash);

        String signature = Hashes.base64(EcdsaSigner.sign(creds.privateKey(), Hashes.sha256(hash)));
        String signingTime = fixedSigningTime != null ? fixedSigningTime : LocalDateTime.now(zone).format(SIGNING_TIME);
        String signedProps = SignatureXmlWriter.signedProperties(signingTime, creds);
        String signedPropsHash = Hashes.base64OfHexSha256(signedProps.getBytes(StandardCharsets.UTF_8));

        CalculatedInvoice.Totals t = inv.totals();
        String qr = QrCode.encode(new QrCode.Fields(inv.seller().name(), inv.seller().vatNumber(),
                inv.issueDate() + "T" + inv.issueTime(), t.taxInclusive(), t.vatTotal(), invoiceHash, signature,
                creds.publicKeyDer(), creds.certificateSignature()));

        String xml = InvoiceXmlWriter.XML_DECLARATION + InvoiceXmlWriter.ROOT_START
                + SignatureXmlWriter.ublExtensions(invoiceHash, signedPropsHash, signature, creds, signedProps)
                + parts.head() + chainRefs + InvoiceXmlWriter.qrAndSignatureMarker(qr) + parts.partB()
                + InvoiceXmlWriter.ROOT_END;

        StoredInvoice stored = new StoredInvoice(inv.uuid(), deviceId, inv.invoiceNumber(), icv, invoiceHash,
                pih, signingTime, qr, t.lineExtension(), t.taxExclusive(), t.vatTotal(), t.taxInclusive(), t.payable(),
                xml, fingerprint);
        store.insert(stored);
        store.advanceChain(deviceId, icv, invoiceHash);
        return stored;
    }

}
