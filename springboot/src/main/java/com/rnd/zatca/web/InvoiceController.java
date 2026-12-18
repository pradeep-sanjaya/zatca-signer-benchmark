package com.rnd.zatca.web;

import com.rnd.zatca.invoice.SigningService;
import java.util.Map;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class InvoiceController {
    private final SigningService service;

    public InvoiceController(SigningService service) {
        this.service = service;
    }

    /** Takes the raw body so the idempotency fingerprint is computed over exactly what the client sent. */
    @PostMapping(path = "/v1/invoices/simplified/sign", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<SignResponse> sign(@RequestBody byte[] body) {
        SigningService.Result r = service.sign(body);
        return ResponseEntity.status(r.created() ? HttpStatus.CREATED : HttpStatus.OK).body(SignResponse.of(r.invoice()));
    }

    @GetMapping(path = "/v1/invoices/{uuid}", produces = MediaType.APPLICATION_JSON_VALUE)
    public SignResponse get(@PathVariable String uuid) {
        return SignResponse.of(service.get(uuid));
    }

    @GetMapping(path = "/healthz", produces = MediaType.APPLICATION_JSON_VALUE)
    public Map<String, String> health() {
        return Map.of("status", "UP");
    }
}
