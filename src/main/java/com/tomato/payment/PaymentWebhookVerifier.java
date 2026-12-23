package com.tomato.payment;

import com.tomato.common.ApiException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Pattern;

@Component
public class PaymentWebhookVerifier {

    private static final long TOLERANCE_SECONDS = 300;

    private static final Pattern SIGNATURE_PATTERN =
            Pattern.compile(
                    "^\\s*t=(\\d{1,19})\\s*,\\s*v1=([a-fA-F0-9]{64})\\s*$"
            );

    private final String secret;

    public PaymentWebhookVerifier(
            @Value("${app.payment.webhook-secret:}")
            String secret
    ) {
        this.secret = secret;
    }

    public void verify(String header, byte[] rawBody) {

        // 1. Fail closed if no secret is configured.
        if (secret == null || secret.isBlank()) {
            throw unauthorized();
        }

        // 2. Reject a missing signature.
        if (header == null) {
            throw unauthorized();
        }

        // 3. Extract timestamp and signature.
        var matcher = SIGNATURE_PATTERN.matcher(header);

        if (!matcher.matches()) {
            throw unauthorized();
        }

        String timestampText = matcher.group(1);
        String signatureHex = matcher.group(2);

        long timestamp;

        try {
            timestamp = Long.parseLong(timestampText);
        } catch (NumberFormatException e) {
            throw unauthorized();
        }

        // 4. Reject stale or excessively future timestamps.
        long now = Instant.now().getEpochSecond();

        if (timestamp < now - TOLERANCE_SECONDS
                || timestamp > now + TOLERANCE_SECONDS) {

            throw unauthorized();
        }

        // 5. Calculate HMAC using the original body bytes.
        byte[] expected = calculateHmac(
                timestampText,
                rawBody
        );

        byte[] supplied = HexFormat.of()
                .parseHex(signatureHex);

        // 6. Compare the signatures.
        if (!MessageDigest.isEqual(expected, supplied)) {
            throw unauthorized();
        }
    }

    private byte[] calculateHmac(
            String timestamp,
            byte[] rawBody
    ) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");

            SecretKeySpec key = new SecretKeySpec(
                    secret.getBytes(StandardCharsets.UTF_8),
                    "HmacSHA256"
            );

            mac.init(key);

            mac.update(
                    (timestamp + ".")
                            .getBytes(StandardCharsets.UTF_8)
            );

            return mac.doFinal(rawBody);

        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(
                    "Unable to verify payment signature", e
            );
        }
    }

    private ApiException unauthorized() {
        return new ApiException(
                HttpStatus.UNAUTHORIZED,
                "INVALID_SIGNATURE",
                "Invalid payment webhook signature"
        );
    }
}