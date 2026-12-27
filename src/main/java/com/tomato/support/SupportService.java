package com.tomato.support;

import com.tomato.common.ApiException;
import com.tomato.tracking.TrackingService;
import com.tomato.tracking.TrackingSnapshot;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

import static com.tomato.support.SupportDtos.*;

@Service
public class SupportService {

    private static final Logger log =
            LoggerFactory.getLogger(SupportService.class);

    private final TrackingService trackingService;
    private final OrderTimingRepository timingRepository;
    private final DelayClassifier classifier;
    private final GroqSupportClient llm;

    public SupportService(
            TrackingService trackingService,
            OrderTimingRepository timingRepository,
            DelayClassifier classifier,
            GroqSupportClient llm
    ) {
        this.trackingService = trackingService;
        this.timingRepository = timingRepository;
        this.classifier = classifier;
        this.llm = llm;
    }

    public Response ask(
            Request request,
            Authentication auth
    ) {

        if (!hasRole(auth, "CUSTOMER")
                && !hasRole(auth, "ADMIN")) {

            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "You cannot access customer support"
            );
        }

        if (request == null
                || request.orderId() == null
                || request.question() == null
                || request.question().isBlank()
                || request.question().length() > 500) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_SUPPORT_REQUEST",
                    "Provide an order ID and a question of up to 500 characters"
            );
        }

        // Reuses existing ownership checks.
        // Unauthorized users cannot continue past this line.
        TrackingSnapshot snapshot = trackingService.snapshot(
                request.orderId(),
                auth
        );

        DelayReason delayReason = timingRepository
                .find(request.orderId())
                .map(order -> {

                    // Guard against concurrent order state changes
                    if (!Objects.equals(
                            order.status(), snapshot.status()
                    ) || !Objects.equals(
                            order.paymentStatus(),
                            snapshot.paymentStatus()
                    ) || !Objects.equals(
                            order.riderId(), snapshot.riderId()
                    )) {

                        return DelayReason.UNKNOWN;
                    }

                    return classifier.classify(
                            order,
                            Instant.now()
                    );
                })
                .orElse(DelayReason.UNKNOWN);

        Facts facts = new Facts(
                snapshot.status(),
                snapshot.paymentStatus(),
                snapshot.riderId() != null,

                snapshot.riderLocation() == null
                        ? null
                        : snapshot.riderLocation().online(),

                snapshot.etaSeconds(),
                delayReason
        );

        Intent intent;

        String source;

        try {

            intent = llm.chooseIntent(
                    request.question().strip(),
                    facts
            );

            source = "LLM_TOOL_CALLS";

        } catch (InterruptedException e) {

            Thread.currentThread().interrupt();

            intent = fallbackIntent(request.question());

            source = "DATABASE_FALLBACK";

        } catch (Exception e) {

            // Do not log provider response bodies or API keys.
            log.warn(
                    "LLM support unavailable; using grounded fallback"
            );

            intent = fallbackIntent(request.question());

            source = "DATABASE_FALLBACK";
        }

        return new Response(
                request.orderId(),
                render(intent, facts),
                facts.status(),
                facts.paymentStatus(),
                facts.etaSeconds(),
                facts.delayReason(),
                source
        );
    }

    private Intent fallbackIntent(String question) {

        String q = question.toLowerCase(Locale.ROOT);

        if (q.contains("late")
                || q.contains("delay")
                || q.contains("taking so long")) {

            return Intent.DELAY;
        }

        if (q.contains("payment")
                || q.contains("paid")
                || q.contains("charged")) {

            return Intent.PAYMENT;
        }

        if (q.contains("where")
                || q.contains("rider")
                || q.contains("eta")
                || q.contains("how long")
                || q.contains("arrive")) {

            return Intent.TRACKING;
        }

        return Intent.STATUS;
    }

    private String render(
            Intent intent,
            Facts facts
    ) {

        return switch (intent) {

            case STATUS -> statusMessage(facts);

            case PAYMENT -> paymentMessage(facts);

            case TRACKING -> trackingMessage(facts);

            case DELAY -> delayMessage(facts);

            case ALL -> String.join(
                    " ",
                    statusMessage(facts),
                    paymentMessage(facts),
                    trackingMessage(facts),
                    delayMessage(facts)
            );

            case UNSUPPORTED ->
                    "I can help with the status, payment, "
                            + "tracking and delays of your order.";
        };
    }

    private String statusMessage(Facts facts) {

        return switch (facts.status()) {

            case "PLACED" ->
                    "Your order has been placed.";

            case "ACCEPTED" ->
                    "The restaurant has accepted your order.";

            case "READY" ->
                    "Your order is ready for pickup.";

            case "PICKED_UP" ->
                    "Your order has been picked up.";

            case "DELIVERED" ->
                    "Your order has been delivered.";

            case "CANCELLED" ->
                    "Your order has been cancelled.";

            default ->
                    "The current order status is unavailable.";
        };
    }

    private String paymentMessage(Facts facts) {

        return switch (facts.paymentStatus()) {

            case "SUCCEEDED" ->
                    "Your payment was successful.";

            case "PENDING" ->
                    "Your payment is currently pending.";

            case "FAILED" ->
                    "Your payment was unsuccessful.";

            default ->
                    "The payment status is unavailable.";
        };
    }

    private String trackingMessage(Facts facts) {

        if ("DELIVERED".equals(facts.status())
                || "CANCELLED".equals(facts.status())) {

            return statusMessage(facts);
        }

        if (!facts.riderAssigned()) {

            return statusMessage(facts)
                    + " A delivery rider has not been assigned yet.";
        }

        if (Boolean.FALSE.equals(facts.riderOnline())) {

            return "A rider has been assigned, but their "
                    + "live location is currently unavailable.";
        }

        if (facts.etaSeconds() == null) {

            return "A rider has been assigned, but the "
                    + "estimated delivery time is currently unavailable.";
        }

        long minutes = Math.max(
                1,
                (facts.etaSeconds() + 59) / 60
        );

        return statusMessage(facts)
                + " Estimated delivery time is about "
                + minutes + " minute(s).";
    }

    private String delayMessage(Facts facts) {

        return switch (facts.delayReason()) {

            case PAYMENT_PENDING ->
                    "Your order is delayed because payment "
                            + "confirmation is still pending.";

            case RESTAURANT_SLOW ->
                    "The restaurant is taking longer than "
                            + "expected to prepare your order.";

            case NO_RIDER_FOUND ->
                    "Your order is ready, but a delivery "
                            + "rider has not been assigned yet.";

            case RIDER_SLOW ->
                    "The delivery has exceeded its expected "
                            + "travel-time threshold.";

            case NONE ->
                    "No configured delay threshold has "
                            + "currently been exceeded.";

            case UNKNOWN ->
                    "The exact reason for a delay cannot "
                            + "be determined from the available information.";
        };
    }

    private boolean hasRole(
            Authentication auth,
            String role
    ) {

        return auth != null
                && auth.isAuthenticated()
                && auth.getAuthorities()
                .stream()
                .anyMatch(authority ->
                        authority.getAuthority()
                                .equals("ROLE_" + role)
                );
    }

    public List<DelayView> delays(
            int limit,
            int offset,
            Authentication auth
    ) {

        if (!hasRole(auth, "ADMIN")) {

            throw new ApiException(
                    HttpStatus.FORBIDDEN,
                    "FORBIDDEN",
                    "Only administrators can view operational delays"
            );
        }

        int safeLimit = Math.min(Math.max(limit, 1), 100);

        int safeOffset = Math.max(offset, 0);

        Instant now = Instant.now();

        return timingRepository
                .findActive(safeLimit, safeOffset)
                .stream()
                .map(order -> new DelayView(
                        order.orderId(),
                        order.status(),
                        classifier.classify(order, now)
                ))
                .toList();
    }
}