package com.tomato.tracking;

import com.tomato.common.ApiException;
import com.tomato.order.OrderService;
import com.tomato.rider.RiderLocationService;
import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class TrackingService {

    private static final Logger log =
            LoggerFactory.getLogger(TrackingService.class);

    private final OrderService orderService;
    private final RiderLocationService locationService;

    private final long pollIntervalMs;
    private final long heartbeatIntervalMs;
    private final long streamTimeoutMs;

    private final ExecutorService executor =
            Executors.newVirtualThreadPerTaskExecutor();

    public TrackingService(
            OrderService orderService,
            RiderLocationService locationService,

            @Value("${app.tracking.poll-interval-ms:2000}")
            long pollIntervalMs,

            @Value("${app.tracking.heartbeat-interval-ms:15000}")
            long heartbeatIntervalMs,

            @Value("${app.tracking.stream-timeout-ms:300000}")
            long streamTimeoutMs
    ) {

        if (pollIntervalMs <= 0
                || heartbeatIntervalMs <= 0
                || streamTimeoutMs <= 0) {

            throw new IllegalArgumentException(
                    "Tracking intervals must be positive"
            );
        }

        this.orderService = orderService;
        this.locationService = locationService;
        this.pollIntervalMs = pollIntervalMs;
        this.heartbeatIntervalMs = heartbeatIntervalMs;
        this.streamTimeoutMs = streamTimeoutMs;
    }

    // --------------------------------------------------
    // BUILD CURRENT TRACKING SNAPSHOT
    // --------------------------------------------------

    public TrackingSnapshot snapshot(
            UUID orderId,
            Authentication auth
    ) {

        // Existing service validates role and ownership.
        var order = orderService.get(orderId, auth);

        RiderLocationService.RiderLocation location = null;

        // Do not expose the rider's future movements
        // after the delivery relationship has ended.
        if (order.riderId() != null
                && !isTerminal(order.status())) {

            location = locationService
                    .getLocation(order.riderId())
                    .orElse(null);
        }

        TrackingSnapshot.Location position =
                location == null
                        ? null
                        : new TrackingSnapshot.Location(
                        location.lat(),
                        location.lng(),
                        location.timestamp(),
                        location.online()
                );

        Long eta = EtaCalculator.estimate(
                order,
                location
        );

        return new TrackingSnapshot(
                order.id(),
                order.status(),
                order.paymentStatus(),
                order.riderId(),
                position,
                eta
        );
    }

    // --------------------------------------------------
    // OPEN AN SSE CONNECTION
    // --------------------------------------------------

    public SseEmitter subscribe(
            UUID orderId,
            Authentication auth
    ) {

        // Authorization happens BEFORE opening the stream.
        TrackingSnapshot initial =
                snapshot(orderId, auth);

        SseEmitter emitter =
                new SseEmitter(streamTimeoutMs);

        Session session = new Session();

        emitter.onCompletion(session::stop);

        emitter.onTimeout(() -> {
            session.stop();
            emitter.complete();
        });

        emitter.onError(error -> session.stop());

        // Always send the current state immediately.
        try {
            sendSnapshot(emitter, initial);
        } catch (IOException e) {
            session.stop();

            throw new IllegalStateException(
                    "Unable to open tracking stream", e
            );
        }

        // No background task is needed for completed orders.
        if (isTerminal(initial.status())) {

            emitter.complete();

            return emitter;
        }

        Future<?> task = executor.submit(() ->
                streamUpdates(
                        orderId,
                        auth,
                        emitter,
                        session,
                        initial
                )
        );

        session.attach(task);

        return emitter;
    }

    // --------------------------------------------------
    // BACKGROUND TRACKING LOOP
    // --------------------------------------------------

    private void streamUpdates(
            UUID orderId,
            Authentication auth,
            SseEmitter emitter,
            Session session,
            TrackingSnapshot previous
    ) {

        long lastHeartbeat = System.nanoTime();

        try {

            while (!session.stopped.get()) {

                Thread.sleep(pollIntervalMs);

                if (session.stopped.get()) {
                    return;
                }

                // Short DB read followed by Redis read.
                TrackingSnapshot current =
                        snapshot(orderId, auth);

                if (session.stopped.get()) {
                    return;
                }

                // Send an event only when something changes.
                if (!current.equals(previous)) {

                    sendSnapshot(emitter, current);

                    previous = current;
                }

                // Send final state and close the connection.
                if (isTerminal(current.status())) {

                    emitter.complete();

                    return;
                }

                long elapsedMs =
                        TimeUnit.NANOSECONDS.toMillis(
                                System.nanoTime()
                                        - lastHeartbeat
                        );

                if (elapsedMs >= heartbeatIntervalMs) {

                    emitter.send(
                            SseEmitter.event()
                                    .comment("heartbeat")
                    );

                    lastHeartbeat = System.nanoTime();
                }
            }

        } catch (InterruptedException e) {

            Thread.currentThread().interrupt();

        } catch (IOException e) {

            // Client disconnected or network write failed.
            // The servlet container handles the I/O error.
            log.debug(
                    "Tracking client disconnected: {}",
                    orderId
            );

        } catch (ApiException e) {

            // Order no longer accessible to this actor.
            emitter.complete();

        } catch (RuntimeException e) {

            if (!session.stopped.get()) {

                log.warn(
                        "Tracking stream failed: {}",
                        orderId,
                        e
                );

                emitter.complete();
            }

        } finally {

            session.stopped.set(true);
        }
    }

    private void sendSnapshot(
            SseEmitter emitter,
            TrackingSnapshot snapshot
    ) throws IOException {

        emitter.send(
                SseEmitter.event()
                        .name("tracking")
                        .reconnectTime(2000)
                        .data(
                                snapshot,
                                MediaType.APPLICATION_JSON
                        )
        );
    }

    private boolean isTerminal(String status) {

        return "DELIVERED".equals(status)
                || "CANCELLED".equals(status);
    }

    @PreDestroy
    public void shutdown() {

        executor.shutdownNow();
    }

    // --------------------------------------------------
    // CONNECTION LIFECYCLE MANAGEMENT
    // --------------------------------------------------

    private static class Session {

        private final AtomicBoolean stopped =
                new AtomicBoolean(false);

        private volatile Future<?> task;

        void attach(Future<?> task) {

            this.task = task;

            if (stopped.get()) {
                task.cancel(true);
            }
        }

        void stop() {

            stopped.set(true);

            Future<?> current = task;

            if (current != null) {
                current.cancel(true);
            }
        }
    }
}