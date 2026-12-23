package com.tomato.payment;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.common.ApiException;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.Map;

@RestController
@RequestMapping("/api/payments")
public class PaymentWebhookController {

    private final PaymentWebhookVerifier verifier;
    private final PaymentWebhookService service;
    private final ObjectMapper mapper;

    public PaymentWebhookController(
            PaymentWebhookVerifier verifier,
            PaymentWebhookService service,
            ObjectMapper mapper
    ) {
        this.verifier = verifier;
        this.service = service;
        this.mapper = mapper;
    }

    @PostMapping("/webhook")
    public Map<String, String> webhook(

            @RequestHeader(
                    value = "X-Signature",
                    required = false
            )
            String signature,

            @RequestBody(required = false)
            byte[] rawBody

    ) {

        byte[] body = rawBody == null
                ? new byte[0]
                : rawBody;

        // Always verify BEFORE parsing or accessing the database.
        verifier.verify(signature, body);

        PaymentEvent event;

        try {
            event = mapper.readerFor(PaymentEvent.class)
                    .with(
                            DeserializationFeature
                                    .FAIL_ON_TRAILING_TOKENS
                    )
                    .readValue(body);

        } catch (IOException e) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "BAD_REQUEST",
                    "Invalid payment webhook JSON"
            );
        }

        return service.process(event);
    }
}