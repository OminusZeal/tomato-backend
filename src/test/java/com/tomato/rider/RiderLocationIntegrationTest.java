package com.tomato.rider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = {
        "app.eval.enabled=true",
        "app.rider.offline-ttl-seconds=3",
        "spring.datasource.url=jdbc:postgresql://localhost:5432/tomato_test",
        "spring.data.redis.database=15",
        "app.dispatch.enabled=false"
})
@AutoConfigureMockMvc
class RiderLocationIntegrationTest {

    @Autowired
    private MockMvc mvc;

    @Autowired
    private ObjectMapper mapper;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private RiderLocationService locationService;

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {

        String secret = UUID.randomUUID().toString()
                + UUID.randomUUID();

        registry.add("app.jwt.secret", () -> secret);
    }

    private record Fixture(
            UUID riderId,
            UUID secondRiderId,
            String riderToken,
            String customerToken
    ) {}

    private Fixture createActors() throws Exception {

        String result = mvc.perform(
                        post("/api/eval/actors")
                                .contentType("application/json")
                                .content("""
                                {
                                  "riders": 2,
                                  "restaurants": 1,
                                  "customers": 1,
                                  "near": {
                                    "lat": 13.08,
                                    "lng": 80.27
                                  },
                                  "rider_capacity": 2
                                }
                                """)
                )
                .andExpect(status().is2xxSuccessful())
                .andReturn()
                .getResponse()
                .getContentAsString();

        JsonNode actors = mapper.readTree(result);

        return new Fixture(
                UUID.fromString(
                        actors.get("riders")
                                .get(0).get("id").asText()
                ),
                UUID.fromString(
                        actors.get("riders")
                                .get(1).get("id").asText()
                ),
                actors.get("riders")
                        .get(0).get("token").asText(),
                actors.get("customers")
                        .get(0).get("token").asText()
        );
    }

    private ResultActions ping(
            UUID riderId,
            String token,
            String body
    ) throws Exception {

        return mvc.perform(
                post("/api/riders/{id}/location", riderId)
                        .header(
                                "Authorization",
                                "Bearer " + token
                        )
                        .contentType("application/json")
                        .content(body)
        );
    }

    @Test
    void validPingUpdatesLocation() throws Exception {

        Fixture fixture = createActors();

        ping(
                fixture.riderId(),
                fixture.riderToken(),
                """
                {"lat":13.081,"lng":80.271}
                """
        )
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ok"));

        var location = locationService
                .getLocation(fixture.riderId())
                .orElseThrow();

        assertEquals(13.081, location.lat(), 0.000001);
        assertEquals(80.271, location.lng(), 0.000001);
        assertTrue(location.online());
        assertTrue(location.timestamp() > 0);
    }

    @Test
    void riderCannotUpdateAnotherRider() throws Exception {

        Fixture fixture = createActors();

        ping(
                fixture.secondRiderId(),
                fixture.riderToken(),
                """
                {"lat":13.081,"lng":80.271}
                """
        ).andExpect(status().isForbidden());
    }

    @Test
    void customerCannotUpdateRiderLocation() throws Exception {

        Fixture fixture = createActors();

        ping(
                fixture.riderId(),
                fixture.customerToken(),
                """
                {"lat":13.081,"lng":80.271}
                """
        ).andExpect(status().isForbidden());
    }

    @Test
    void invalidCoordinatesAreRejected() throws Exception {

        Fixture fixture = createActors();

        ping(
                fixture.riderId(),
                fixture.riderToken(),
                """
                {"lat":999,"lng":80.271}
                """
        ).andExpect(status().isBadRequest());
    }

    @Test
    void missingCoordinatesAreRejected() throws Exception {

        Fixture fixture = createActors();

        ping(
                fixture.riderId(),
                fixture.riderToken(),
                """
                {"lat":13.081}
                """
        ).andExpect(status().isBadRequest());
    }

    @Test
    void nearbyRidersAreSortedByDistance() throws Exception {

        Fixture fixture = createActors();

        locationService.updateLocation(
                fixture.riderId(),
                13.0801,
                80.2701
        );

        locationService.updateLocation(
                fixture.secondRiderId(),
                13.09,
                80.28
        );

        List<RiderLocationService.NearbyRider> candidates =
                locationService.nearestOnline(
                        13.08,
                        80.27,
                        5000
                );

        // Ignore riders created by other integration tests.
        var ourRiders = candidates.stream()
                .filter(rider ->
                        rider.riderId().equals(fixture.riderId())
                                || rider.riderId().equals(
                                fixture.secondRiderId()
                        )
                )
                .toList();

        assertEquals(2, ourRiders.size());

        assertEquals(
                fixture.riderId(),
                ourRiders.get(0).riderId()
        );

        assertTrue(
                ourRiders.get(0).distanceMeters()
                        < ourRiders.get(1).distanceMeters()
        );
    }

    @Test
    void silentRiderGoesOfflineAndIsRemovedFromGeo()
            throws Exception {

        Fixture fixture = createActors();

        locationService.updateLocation(
                fixture.riderId(),
                13.08,
                80.27
        );

        assertTrue(
                locationService.isOnline(fixture.riderId())
        );

        // Wait for the configured three-second TTL.
        Thread.sleep(3500);

        assertFalse(
                locationService.isOnline(fixture.riderId())
        );

        var candidates = locationService.nearestOnline(
                13.08,
                80.27,
                5000
        );

        assertTrue(
                candidates.stream().noneMatch(
                        rider -> rider.riderId().equals(
                                fixture.riderId()
                        )
                )
        );

        assertNull(
                redis.opsForZSet().score(
                        "riders:geo",
                        fixture.riderId().toString()
                )
        );

        // Last known location is still available.
        assertTrue(
                locationService.getLocation(
                        fixture.riderId()
                ).isPresent()
        );

        assertFalse(
                locationService.getLocation(
                        fixture.riderId()
                ).orElseThrow().online()
        );

        // A new ping makes the rider online again.
        locationService.updateLocation(
                fixture.riderId(),
                13.081,
                80.271
        );

        assertTrue(
                locationService.isOnline(fixture.riderId())
        );

        assertNotNull(
                redis.opsForZSet().score(
                        "riders:geo",
                        fixture.riderId().toString()
                )
        );
    }
}