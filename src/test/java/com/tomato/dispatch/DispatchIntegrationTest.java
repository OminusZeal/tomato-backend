package com.tomato.dispatch;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomato.rider.RiderLocationService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "app.eval.enabled=true",
        "app.dispatch.enabled=false",
        "app.dispatch.offer-expiry-seconds=30",
        "app.rider.offline-ttl-seconds=60",
        "spring.datasource.url=jdbc:postgresql://localhost:5432/tomato_dispatch_test",
        "spring.data.redis.database=14",
        "app.dispatch.surge.enabled=true"
})
@AutoConfigureMockMvc
class DispatchIntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private JdbcClient jdbc;

    @Autowired
    private DispatchQueue queue;

    @Autowired
    private DispatchEngine engine;

    @Autowired
    private RiderLocationService locations;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {

        String secret = UUID.randomUUID().toString()
                + UUID.randomUUID();

        registry.add("app.jwt.secret", () -> secret);
    }

    @BeforeEach
    void resetDatabase() {

        String database = jdbc.sql(
                        "SELECT current_database()"
                )
                .query(String.class)
                .single();
        jdbc.sql("DELETE FROM dispatch_surge_zones")
                .update();

        // Never truncate the development or production database.
        assertEquals("tomato_dispatch_test", database);

        jdbc.sql("TRUNCATE TABLE users CASCADE")
                .update();
    }

    private record Actors(
            UUID restaurantId,
            String restaurantToken,
            String customerToken,
            List<UUID> riderIds,
            List<String> riderTokens
    ) {}

    private Actors createActors(
            int riderCount,
            int capacity
    ) throws Exception {

        String body = """
                {
                  "riders": %d,
                  "restaurants": 1,
                  "customers": 1,
                  "near": {
                    "lat": 13.08,
                    "lng": 80.27
                  },
                  "rider_capacity": %d
                }
                """.formatted(riderCount, capacity);

        String response = mvc.perform(
                        post("/api/eval/actors")
                                .contentType("application/json")
                                .content(body)
                )
                .andExpect(status().is2xxSuccessful())
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode actors = mapper.readTree(response);

        List<UUID> riderIds = new ArrayList<>();
        List<String> riderTokens = new ArrayList<>();

        for (JsonNode rider : actors.get("riders")) {

            riderIds.add(UUID.fromString(
                    rider.get("id").asText()
            ));

            riderTokens.add(
                    rider.get("token").asText()
            );
        }

        JsonNode restaurant = actors
                .get("restaurants").get(0);

        return new Actors(
                UUID.fromString(restaurant.get("id").asText()),
                restaurant.get("token").asText(),
                actors.get("customers")
                        .get(0).get("token").asText(),
                riderIds,
                riderTokens
        );
    }

    private UUID createReadyOrder(Actors actors)
            throws Exception {

        String body = """
                {
                  "restaurant_id": "%s",
                  "total": 300,
                  "dropoff_lat": 13.085,
                  "dropoff_lng": 80.275,
                  "items": []
                }
                """.formatted(actors.restaurantId());

        String response = mvc.perform(
                        post("/api/orders")
                                .header(
                                        "Authorization",
                                        "Bearer " + actors.customerToken()
                                )
                                .header(
                                        "Idempotency-Key",
                                        UUID.randomUUID().toString()
                                )
                                .contentType("application/json")
                                .content(body)
                )
                .andExpect(status().is2xxSuccessful())
                .andReturn()
                .getResponse()
                .getContentAsString();

        UUID orderId = UUID.fromString(
                mapper.readTree(response).get("id").asText()
        );

        // Test-only setup. Webhook verification is tested separately.
        jdbc.sql("""
                UPDATE orders
                SET payment_status = 'SUCCEEDED'
                WHERE id = :id
                """)
                .param("id", orderId)
                .update();

        changeStatus(orderId, actors, "ACCEPTED");
        changeStatus(orderId, actors, "READY");

        return orderId;
    }

    private void changeStatus(
            UUID orderId,
            Actors actors,
            String target
    ) throws Exception {

        mvc.perform(
                post("/api/orders/{id}/status", orderId)
                        .header(
                                "Authorization",
                                "Bearer " + actors.restaurantToken()
                        )
                        .contentType("application/json")
                        .content("""
                                {"status":"%s"}
                                """.formatted(target))
        ).andExpect(status().isOk());
    }

    private void dispatch() {

        for (var lease : queue.claim(32)) {
            engine.process(lease);
        }
    }

    private UUID pendingOffer(UUID orderId) {

        return jdbc.sql("""
                SELECT id
                FROM rider_offers
                WHERE order_id = :id
                  AND status = 'PENDING'
                """)
                .param("id", orderId)
                .query(UUID.class)
                .single();
    }

    private UUID offerRider(UUID offerId) {

        return jdbc.sql("""
                SELECT rider_id
                FROM rider_offers
                WHERE id = :id
                """)
                .param("id", offerId)
                .query(UUID.class)
                .single();
    }

    private ResultActions accept(
            UUID riderId,
            UUID offerId,
            String token
    ) throws Exception {

        return mvc.perform(
                post(
                        "/api/riders/{id}/offers/{offerId}/accept",
                        riderId,
                        offerId
                )
                        .header(
                                "Authorization",
                                "Bearer " + token
                        )
        );
    }

    private int activeOrders(UUID riderId) {

        return jdbc.sql("""
                SELECT active_orders
                FROM riders
                WHERE user_id = :id
                """)
                .param("id", riderId)
                .query(Integer.class)
                .single();
    }
    @Test
    void oldOrderCannotBeStarvedBySurgePriority()
            throws Exception {

        Actors actors = createActors(1, 1);

        UUID oldOrder = createReadyOrder(actors);

        UUID surgeOrder = createReadyOrder(actors);

        prepareSurgeTestZones(
                oldOrder,
                surgeOrder
        );

        jdbc.sql("""
            UPDATE dispatch_jobs

            SET created_at =
                clock_timestamp() - INTERVAL '90 seconds'

            WHERE order_id = :id
            """)
                .param("id", oldOrder)
                .update();

        var leases = queue.claim(1);

        assertEquals(1, leases.size());

        assertEquals(
                oldOrder,
                leases.get(0).orderId()
        );
    }

    private void prepareSurgeTestZones(
            UUID normalOrder,
            UUID surgeOrder
    ) {

        jdbc.sql("""
            UPDATE orders

            SET pickup_lat = 13.081,
                pickup_lng = 80.271

            WHERE id = :id
            """)
                .param("id", normalOrder)
                .update();

        jdbc.sql("""
            UPDATE orders

            SET pickup_lat = 13.151,
                pickup_lng = 80.341

            WHERE id = :id
            """)
                .param("id", surgeOrder)
                .update();

        jdbc.sql("""
            INSERT INTO dispatch_surge_zones (
                zone_lat,
                zone_lng,
                waiting_orders,
                available_slots,
                surge_factor,
                dispatch_priority,
                calculated_at
            )

            VALUES
                (1308, 8027, 10, 20, 1.0, 1.0,
                    clock_timestamp()),

                (1315, 8034, 40, 8, 5.0, 5.0,
                    clock_timestamp())
            """)
                .update();
    }

    @Test
    void congestedZoneReceivesHigherDispatchPriority()
            throws Exception {

        Actors actors = createActors(1, 1);

        UUID normalOrder = createReadyOrder(actors);

        UUID surgeOrder = createReadyOrder(actors);

        prepareSurgeTestZones(
                normalOrder,
                surgeOrder
        );

        var leases = queue.claim(1);

        assertEquals(1, leases.size());

        assertEquals(
                surgeOrder,
                leases.get(0).orderId()
        );
    }
    @Test
    void nearestAvailableRiderGetsOffer() throws Exception {

        Actors actors = createActors(2, 2);

        UUID nearest = actors.riderIds().get(0);
        UUID farther = actors.riderIds().get(1);

        locations.updateLocation(
                nearest, 13.0801, 80.2701
        );

        locations.updateLocation(
                farther, 13.09, 80.28
        );

        UUID orderId = createReadyOrder(actors);

        dispatch();

        UUID offerId = pendingOffer(orderId);

        assertEquals(nearest, offerRider(offerId));

        mvc.perform(
                        get("/api/riders/{id}/offers", nearest)
                                .header(
                                        "Authorization",
                                        "Bearer " + actors.riderTokens().get(0)
                                )
                )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.offers[0].offer_id")
                        .value(offerId.toString()))
                .andExpect(jsonPath("$.offers[0].order_id")
                        .value(orderId.toString()));
    }

    @Test
    void noAvailableRiderLeavesOrderReady() throws Exception {

        Actors actors = createActors(1, 1);

        UUID riderId = actors.riderIds().getFirst();

        // Simulate a rider already at maximum capacity.
        jdbc.sql("""
                UPDATE riders
                SET active_orders = capacity
                WHERE user_id = :id
                """)
                .param("id", riderId)
                .update();

        UUID orderId = createReadyOrder(actors);

        dispatch();

        String jobStatus = jdbc.sql("""
                SELECT status
                FROM dispatch_jobs
                WHERE order_id = :id
                """)
                .param("id", orderId)
                .query(String.class)
                .single();

        String orderStatus = jdbc.sql("""
                SELECT status
                FROM orders
                WHERE id = :id
                """)
                .param("id", orderId)
                .query(String.class)
                .single();

        long offers = jdbc.sql("""
                SELECT COUNT(*)
                FROM rider_offers
                WHERE order_id = :id
                """)
                .param("id", orderId)
                .query(Long.class)
                .single();

        assertEquals("PENDING", jobStatus);
        assertEquals("READY", orderStatus);
        assertEquals(0L, offers);
    }

    @Test
    void expiredOfferMovesToNextRider() throws Exception {

        Actors actors = createActors(2, 2);

        UUID firstRider = actors.riderIds().get(0);
        UUID secondRider = actors.riderIds().get(1);

        locations.updateLocation(
                firstRider, 13.0801, 80.2701
        );

        locations.updateLocation(
                secondRider, 13.09, 80.28
        );

        UUID orderId = createReadyOrder(actors);

        dispatch();

        UUID firstOffer = pendingOffer(orderId);

        assertEquals(firstRider, offerRider(firstOffer));

        // Force expiration using PostgreSQL's clock.
        jdbc.sql("""
                UPDATE rider_offers
                SET expires_at = clock_timestamp()
                    - interval '1 second'
                WHERE id = :id
                """)
                .param("id", firstOffer)
                .update();

        // Late acceptance is rejected even before the worker runs.
        accept(
                firstRider,
                firstOffer,
                actors.riderTokens().get(0)
        )
                .andExpect(status().isGone())
                .andExpect(jsonPath("$.code")
                        .value("OFFER_EXPIRED"));

        jdbc.sql("""
                UPDATE dispatch_jobs
                SET next_attempt_at = clock_timestamp()
                WHERE order_id = :id
                """)
                .param("id", orderId)
                .update();

        dispatch();

        UUID secondOffer = pendingOffer(orderId);

        assertNotEquals(firstOffer, secondOffer);
        assertEquals(secondRider, offerRider(secondOffer));

        String oldStatus = jdbc.sql("""
                SELECT status
                FROM rider_offers
                WHERE id = :id
                """)
                .param("id", firstOffer)
                .query(String.class)
                .single();

        assertEquals("EXPIRED", oldStatus);

        accept(
                secondRider,
                secondOffer,
                actors.riderTokens().get(1)
        ).andExpect(status().isOk());

        assertEquals(0, activeOrders(firstRider));
        assertEquals(1, activeOrders(secondRider));
    }

    @Test
    void parallelDispatchCannotOverbookRider()
            throws Exception {

        Actors actors = createActors(1, 1);

        UUID riderId = actors.riderIds().getFirst();

        createReadyOrder(actors);
        createReadyOrder(actors);

        var jobs = queue.claim(2);

        assertEquals(2, jobs.size());

        CountDownLatch start = new CountDownLatch(1);

        try (var executor =
                     Executors.newVirtualThreadPerTaskExecutor()) {

            var first = executor.submit(() -> {
                start.await();
                engine.process(jobs.get(0));
                return null;
            });

            var second = executor.submit(() -> {
                start.await();
                engine.process(jobs.get(1));
                return null;
            });

            start.countDown();

            first.get(15, TimeUnit.SECONDS);
            second.get(15, TimeUnit.SECONDS);
        }

        long pending = jdbc.sql("""
                SELECT COUNT(*)
                FROM rider_offers
                WHERE rider_id = :id
                  AND status = 'PENDING'
                  AND expires_at > clock_timestamp()
                """)
                .param("id", riderId)
                .query(Long.class)
                .single();

        assertEquals(1L, pending);
        assertEquals(0, activeOrders(riderId));
    }

    @Test
    void threeHundredConcurrentAcceptsAssignOnlyOnce()
            throws Exception {

        Actors actors = createActors(1, 2);

        UUID riderId = actors.riderIds().getFirst();
        String token = actors.riderTokens().getFirst();

        UUID orderId = createReadyOrder(actors);

        dispatch();

        UUID offerId = pendingOffer(orderId);

        CountDownLatch start = new CountDownLatch(1);

        List<Future<Integer>> responses = new ArrayList<>();

        try (var executor =
                     Executors.newVirtualThreadPerTaskExecutor()) {

            for (int i = 0; i < 300; i++) {

                responses.add(executor.submit(() -> {

                    start.await();

                    return accept(
                            riderId,
                            offerId,
                            token
                    )
                            .andReturn()
                            .getResponse()
                            .getStatus();
                }));
            }

            start.countDown();

            int successes = 0;
            int conflicts = 0;

            for (Future<Integer> response : responses) {

                int httpStatus = response.get(
                        60, TimeUnit.SECONDS
                );

                if (httpStatus == 200) {
                    successes++;
                } else if (httpStatus == 409) {
                    conflicts++;
                } else {
                    fail("Unexpected HTTP status: " + httpStatus);
                }
            }

            assertEquals(1, successes);
            assertEquals(299, conflicts);
        }

        assertEquals(1, activeOrders(riderId));

        UUID assignedRider = jdbc.sql("""
                SELECT rider_id
                FROM orders
                WHERE id = :id
                """)
                .param("id", orderId)
                .query(UUID.class)
                .single();

        assertEquals(riderId, assignedRider);

        long acceptedOffers = jdbc.sql("""
                SELECT COUNT(*)
                FROM rider_offers
                WHERE order_id = :id
                  AND status = 'ACCEPTED'
                """)
                .param("id", orderId)
                .query(Long.class)
                .single();

        assertEquals(1L, acceptedOffers);
    }

    @Test
    void wrongRiderCannotAcceptOffer() throws Exception {

        Actors actors = createActors(2, 2);

        UUID firstRider = actors.riderIds().get(0);
        UUID secondRider = actors.riderIds().get(1);

        locations.updateLocation(
                firstRider, 13.0801, 80.2701
        );

        locations.updateLocation(
                secondRider, 13.09, 80.28
        );

        UUID orderId = createReadyOrder(actors);

        dispatch();

        UUID offerId = pendingOffer(orderId);

        accept(
                secondRider,
                offerId,
                actors.riderTokens().get(1)
        ).andExpect(status().isNotFound());

        accept(
                firstRider,
                offerId,
                actors.riderTokens().get(1)
        ).andExpect(status().isForbidden());
    }

    @Test
    void staleWorkerCannotCommitAfterLeaseIsReclaimed()
            throws Exception {

        Actors actors = createActors(1, 2);

        UUID orderId = createReadyOrder(actors);

        var oldLease = queue.claim(1).getFirst();

        jdbc.sql("""
                UPDATE dispatch_jobs
                SET locked_until = clock_timestamp()
                    - interval '1 second'
                WHERE id = :id
                """)
                .param("id", oldLease.id())
                .update();

        var newLease = queue.claim(1).getFirst();

        assertEquals(oldLease.id(), newLease.id());
        assertNotEquals(oldLease.token(), newLease.token());

        engine.process(oldLease);

        long offers = jdbc.sql("""
                SELECT COUNT(*)
                FROM rider_offers
                WHERE order_id = :id
                """)
                .param("id", orderId)
                .query(Long.class)
                .single();

        assertEquals(0L, offers);

        engine.process(newLease);

        assertNotNull(pendingOffer(orderId));
    }
}