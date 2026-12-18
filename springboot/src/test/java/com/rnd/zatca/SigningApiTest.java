package com.rnd.zatca;

import static org.assertj.core.api.Assertions.assertThat;

import com.rnd.zatca.chain.InvoiceStore;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.ActiveProfiles;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
class SigningApiTest {
    static final Path SAMPLES = Path.of("../spec/samples");
    static final JsonMapper JSON = JsonMapper.builder().build();
    final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    int port;

    @Autowired
    JdbcClient jdbc;

    record Resp(int status, JsonNode body) {}

    Resp post(String body) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/v1/invoices/simplified/sign"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Resp(r.statusCode(), JSON.readTree(r.body()));
    }

    Resp get(String path) throws Exception {
        HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).build(),
                HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        return new Resp(r.statusCode(), JSON.readTree(r.body()));
    }

    /** A sample with a fresh UUID and its own device so tests don't share chain state. */
    static String sample(String file, String uuid) throws Exception {
        ObjectNode n = (ObjectNode) JSON.readTree(Files.readString(SAMPLES.resolve(file)));
        n.put("uuid", uuid);
        return JSON.writeValueAsString(n);
    }

    static String xmlOf(Resp r) {
        return new String(Base64.getDecoder().decode(r.body().get("signedXml").asString()), StandardCharsets.UTF_8);
    }

    @Test
    void signsEverySampleAndAnIndependentValidatorAgrees() throws Exception {
        for (String file : List.of("invoice-basic.json", "invoice-mixed-vat.json", "credit-note.json")) {
            Resp r = post(sample(file, UUID.randomUUID().toString()));
            assertThat(r.status()).as(file).isEqualTo(201);
            var v = SignedXmlVerifier.verify(xmlOf(r));
            assertThat(r.body().get("invoiceHash").asString()).isEqualTo(v.invoiceHash());
            assertThat(r.body().get("qrCode").asString())
                    .isEqualTo(SignedXmlVerifier.text(v.document(), SignedXmlVerifier.CBC, "EmbeddedDocumentBinaryObject").isEmpty()
                            ? null : r.body().get("qrCode").asString());
        }
    }

    @Test
    void basicInvoiceHasExpectedTotalsAndQrValues() throws Exception {
        Resp r = post(sample("invoice-basic.json", UUID.randomUUID().toString()));
        assertThat(r.status()).isEqualTo(201);
        JsonNode t = r.body().get("totals");
        assertThat(t.get("taxExclusive").asString()).isEqualTo("100.00");
        assertThat(t.get("vatTotal").asString()).isEqualTo("15.00");
        assertThat(t.get("taxInclusive").asString()).isEqualTo("115.00");
        var v = SignedXmlVerifier.verify(xmlOf(r));
        assertThat(new String(v.qr().get(1), StandardCharsets.UTF_8)).isEqualTo("شركة المثال للتجارة");
        assertThat(v.qr().get(1)).hasSize("شركة المثال للتجارة".getBytes(StandardCharsets.UTF_8).length);
        assertThat(new String(v.qr().get(2), StandardCharsets.UTF_8)).isEqualTo("399999999900003");
        assertThat(new String(v.qr().get(3), StandardCharsets.UTF_8)).isEqualTo("2026-12-18T14:30:05");
        assertThat(new String(v.qr().get(5), StandardCharsets.UTF_8)).isEqualTo("15.00");
    }

    @Test
    void mixedVatRoundingAndEscaping() throws Exception {
        Resp r = post(sample("invoice-mixed-vat.json", UUID.randomUUID().toString()));
        assertThat(r.status()).isEqualTo(201);
        JsonNode t = r.body().get("totals");
        // 45.47 + 0.33 + 80.00 + 200.00 + 1.00 = 326.80 ; S taxable 46.80 -> 7.02
        assertThat(t.get("taxExclusive").asString()).isEqualTo("326.80");
        assertThat(t.get("vatTotal").asString()).isEqualTo("7.02");
        assertThat(t.get("taxInclusive").asString()).isEqualTo("333.82");
        String xml = xmlOf(r);
        assertThat(xml).contains("<cbc:RegistrationName>Dev Trading &lt;Co&gt; &amp; Sons \"KSA\"</cbc:RegistrationName>");
        assertThat(xml).contains("<cbc:StreetName>Prince Sultan St&#xD;\nGate 3</cbc:StreetName>");
        assertThat(xml).contains("<cbc:TaxExemptionReasonCode>VATEX-SA-35</cbc:TaxExemptionReasonCode>");
        SignedXmlVerifier.verify(xml);
    }

    @Test
    void chainLinksInvoicesAndReplayIsIdempotent() throws Exception {
        String uuid1 = UUID.randomUUID().toString();
        Resp first = post(sample("invoice-basic.json", uuid1));
        Resp second = post(sample("credit-note.json", UUID.randomUUID().toString()));
        assertThat(second.body().get("icv").asLong()).isGreaterThan(first.body().get("icv").asLong());
        // replay: same body -> 200, same result, no new ICV
        Resp replay = post(sample("invoice-basic.json", uuid1));
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.body().get("invoiceHash")).isEqualTo(first.body().get("invoiceHash"));
        assertThat(replay.body().get("icv")).isEqualTo(first.body().get("icv"));
        // same uuid, different body -> 409
        ObjectNode changed = (ObjectNode) JSON.readTree(sample("invoice-basic.json", uuid1));
        changed.put("invoiceNumber", "OTHER");
        assertThat(post(JSON.writeValueAsString(changed)).status()).isEqualTo(409);
        // GET returns the stored invoice
        Resp got = get("/v1/invoices/" + uuid1.toUpperCase());
        assertThat(got.status()).isEqualTo(200);
        assertThat(got.body().get("signedXml")).isEqualTo(first.body().get("signedXml"));
        assertThat(get("/v1/invoices/" + UUID.randomUUID()).status()).isEqualTo(404);
    }

    @Test
    void concurrentRequestsProduceAnUnbrokenChain() throws Exception {
        int n = 60;
        ExecutorService pool = Executors.newFixedThreadPool(16);
        List<Future<Resp>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            String body = sample("invoice-basic.json", UUID.randomUUID().toString());
            futures.add(pool.submit(() -> post(body)));
        }
        for (Future<Resp> f : futures) {
            assertThat(f.get().status()).isEqualTo(201);
        }
        pool.shutdown();
        // walk the whole chain of the device from ICV 1: every PIH must be the previous invoice's hash
        List<Map<String, Object>> rows = jdbc.sql(
                "SELECT icv, invoice_hash, previous_invoice_hash FROM signed_invoice WHERE device_id = 'egs-1' ORDER BY icv")
                .query().listOfRows();
        String expectedPih = InvoiceStore.GENESIS_PIH;
        long expectedIcv = 1;
        Set<Object> seen = new HashSet<>();
        for (Map<String, Object> row : rows) {
            assertThat(((Number) row.get("icv")).longValue()).isEqualTo(expectedIcv++);
            assertThat(row.get("previous_invoice_hash")).isEqualTo(expectedPih);
            assertThat(seen.add(row.get("invoice_hash"))).isTrue();
            expectedPih = (String) row.get("invoice_hash");
        }
        assertThat(rows.size()).isGreaterThanOrEqualTo(n);
        assertThat(jdbc.sql("SELECT last_icv FROM egs_chain WHERE device_id = 'egs-1'").query(Long.class).single())
                .isEqualTo(rows.size());
    }

    @Test
    void autoPoolSpreadsLoadAndKeepsEveryChainIntact() throws Exception {
        int n = 48;
        ExecutorService pool = Executors.newFixedThreadPool(12);
        List<Future<Resp>> futures = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            ObjectNode body = (ObjectNode) JSON.readTree(sample("invoice-basic.json", UUID.randomUUID().toString()));
            body.remove("deviceId");
            String json = JSON.writeValueAsString(body);
            futures.add(pool.submit(() -> post(json)));
        }
        Set<String> used = new HashSet<>();
        for (Future<Resp> f : futures) {
            Resp r = f.get();
            assertThat(r.status()).isEqualTo(201);
            used.add(r.body().get("deviceId").asString());
            SignedXmlVerifier.verify(xmlOf(r));
        }
        pool.shutdown();
        assertThat(used).as("devices chosen by the auto pool").hasSizeGreaterThan(1)
                .isSubsetOf("egs-1", "egs-2", "egs-3", "egs-4");
        for (String device : List.of("egs-1", "egs-2", "egs-3", "egs-4")) {
            assertChainIntact(device);
        }

        // replaying an auto-assigned invoice returns the same device and ICV
        ObjectNode body = (ObjectNode) JSON.readTree(sample("invoice-basic.json", UUID.randomUUID().toString()));
        body.remove("deviceId");
        String json = JSON.writeValueAsString(body);
        Resp first = post(json);
        Resp replay = post(json);
        assertThat(replay.status()).isEqualTo(200);
        assertThat(replay.body().get("deviceId")).isEqualTo(first.body().get("deviceId"));
        assertThat(replay.body().get("icv")).isEqualTo(first.body().get("icv"));

        body.put("deviceId", " ");
        Resp blank = post(JSON.writeValueAsString(body));
        assertThat(blank.status()).isEqualTo(400);
        assertThat(blank.body().get("errors").get(0).get("field").asString()).isEqualTo("deviceId");
    }

    void assertChainIntact(String device) {
        List<Map<String, Object>> rows = jdbc.sql(
                "SELECT icv, invoice_hash, previous_invoice_hash FROM signed_invoice WHERE device_id = ? ORDER BY icv")
                .param(device).query().listOfRows();
        String expectedPih = InvoiceStore.GENESIS_PIH;
        long expectedIcv = 1;
        for (Map<String, Object> row : rows) {
            assertThat(((Number) row.get("icv")).longValue()).as(device + " icv").isEqualTo(expectedIcv++);
            assertThat(row.get("previous_invoice_hash")).as(device + " pih").isEqualTo(expectedPih);
            expectedPih = (String) row.get("invoice_hash");
        }
    }

    @Test
    void validationErrorsListEveryField() throws Exception {
        ObjectNode n = (ObjectNode) JSON.readTree(sample("invoice-basic.json", "not-a-uuid"));
        ((ObjectNode) n.get("seller")).put("vatNumber", "123");
        ((ObjectNode) n.get("seller").get("address")).put("postalZone", "12");
        ((ObjectNode) n.get("lines").get(0)).put("quantity", "-1");
        ((ObjectNode) n.get("lines").get(0)).put("vatRate", "5");
        n.put("issueDate", "2026-02-30");
        Resp r = post(JSON.writeValueAsString(n));
        assertThat(r.status()).isEqualTo(400);
        List<String> fields = new ArrayList<>();
        r.body().get("errors").forEach(e -> fields.add(e.get("field").asString()));
        assertThat(fields).containsExactlyInAnyOrder("uuid", "seller.vatNumber", "seller.address.postalZone",
                "lines[0].quantity", "lines[0].vatRate", "issueDate");
    }

    @Test
    void otherErrorStatuses() throws Exception {
        ObjectNode n = (ObjectNode) JSON.readTree(sample("invoice-basic.json", UUID.randomUUID().toString()));
        n.put("deviceId", "nope");
        assertThat(post(JSON.writeValueAsString(n)).status()).isEqualTo(404);

        ObjectNode wrongTotals = (ObjectNode) JSON.readTree(sample("invoice-basic.json", UUID.randomUUID().toString()));
        ((ObjectNode) wrongTotals.get("expectedTotals")).put("vatTotal", "15.01");
        Resp r = post(JSON.writeValueAsString(wrongTotals));
        assertThat(r.status()).isEqualTo(422);
        assertThat(r.body().get("errors").get(0).get("field").asString()).isEqualTo("expectedTotals.vatTotal");

        assertThat(post("{not json").status()).isEqualTo(400);
        ObjectNode numeric = (ObjectNode) JSON.readTree(sample("invoice-basic.json", UUID.randomUUID().toString()));
        ((ObjectNode) numeric.get("lines").get(0)).put("quantity", 2);
        assertThat(post(JSON.writeValueAsString(numeric)).status()).isEqualTo(400);

        ObjectNode note = (ObjectNode) JSON.readTree(sample("credit-note.json", UUID.randomUUID().toString()));
        note.remove("billingReference");
        note.remove("noteReason");
        Resp nr = post(JSON.writeValueAsString(note));
        assertThat(nr.status()).isEqualTo(400);
        assertThat(nr.body().get("errors").size()).isEqualTo(2);
    }
}
