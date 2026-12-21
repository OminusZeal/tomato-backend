package com.tomato.eval;

import com.tomato.security.JwtService;
import com.tomato.security.Role;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.geo.Point;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
@ConditionalOnProperty(name = "app.eval.enabled", havingValue = "true")
public class EvalActorsService {

    private static final String RIDERS_GEO_KEY = "riders:geo";
    private static final Duration ONLINE_TTL = Duration.ofSeconds(60);

    private final JdbcClient jdbc;
    private final TransactionTemplate tx;
    private final StringRedisTemplate redis;
    private final JwtService jwtService;

    public EvalActorsService(
            JdbcClient jdbc,
            TransactionTemplate tx,
            StringRedisTemplate redis,
            JwtService jwtService
    ) {
        this.jdbc = jdbc;
        this.tx = tx;
        this.redis = redis;
        this.jwtService = jwtService;
    }

    public record SeededRider(UUID id, double lat, double lng, int capacity) {}

    public EvalActorsController.EvalActorsResponse seed(EvalActorsController.EvalActorsRequest req) {
        int capacity = req.riderCapacity() != null ? req.riderCapacity() : 2;
        double baseLat = req.near().lat();
        double baseLng = req.near().lng();
        String runTag = UUID.randomUUID().toString().substring(0, 8);

        List<SeededRider> ridersToSeed = new ArrayList<>();
        List<EvalActorsController.RiderActor> riderActors = new ArrayList<>();
        List<EvalActorsController.Actor> restaurantActors = new ArrayList<>();
        List<EvalActorsController.Actor> customerActors = new ArrayList<>();

        // Commit all Postgres rows atomically before touching Redis
        tx.executeWithoutResult(status -> {
            for (int i = 0; i < req.riders(); i++) {
                UUID id = UUID.randomUUID();
                double lat = offsetCoord(baseLat, i, req.riders(), 0.0004);
                double lng = offsetCoord(baseLng, i + 7, req.riders(), 0.0004);

                jdbc.sql("INSERT INTO users (id, role, name, email) VALUES (:id, 'RIDER', :name, :email)")
                        .param("id", id)
                        .param("name", "Eval Rider " + i)
                        .param("email", "rider-" + runTag + "-" + i + "@eval.local")
                        .update();

                jdbc.sql("INSERT INTO riders (user_id, capacity, active_orders) VALUES (:id, :cap, 0)")
                        .param("id", id)
                        .param("cap", capacity)
                        .update();

                ridersToSeed.add(new SeededRider(id, lat, lng, capacity));
                riderActors.add(new EvalActorsController.RiderActor(id, jwtService.issueToken(id, Role.RIDER), capacity));
            }

            for (int i = 0; i < req.restaurants(); i++) {
                UUID id = UUID.randomUUID();
                jdbc.sql("INSERT INTO users (id, role, name, email, lat, lng) VALUES (:id, 'RESTAURANT', :name, :email, :lat, :lng)")
                        .param("id", id)
                        .param("name", "Eval Restaurant " + i)
                        .param("email", "rest-" + runTag + "-" + i + "@eval.local")
                        .param("lat", baseLat)
                        .param("lng", baseLng)
                        .update();
                restaurantActors.add(new EvalActorsController.Actor(id, jwtService.issueToken(id, Role.RESTAURANT)));
            }

            for (int i = 0; i < req.customers(); i++) {
                UUID id = UUID.randomUUID();
                jdbc.sql("INSERT INTO users (id, role, name, email) VALUES (:id, 'CUSTOMER', :name, :email)")
                        .param("id", id)
                        .param("name", "Eval Customer " + i)
                        .param("email", "cust-" + runTag + "-" + i + "@eval.local")
                        .update();
                customerActors.add(new EvalActorsController.Actor(id, jwtService.issueToken(id, Role.CUSTOMER)));
            }
        });

        long nowMs = System.currentTimeMillis();
        for (SeededRider r : ridersToSeed) {
            // Spring Redis GEO Point takes (longitude, latitude)
            redis.opsForGeo().add(RIDERS_GEO_KEY, new Point(r.lng(), r.lat()), r.id().toString());
            redis.opsForValue().set("rider:online:" + r.id(), "1", ONLINE_TTL);
            redis.opsForHash().putAll("rider:loc:" + r.id(), Map.of(
                    "lat", String.valueOf(r.lat()),
                    "lng", String.valueOf(r.lng()),
                    "ts", String.valueOf(nowMs)
            ));
        }

        return new EvalActorsController.EvalActorsResponse(riderActors, restaurantActors, customerActors);
    }

    private double offsetCoord(double base, int index, int count, double maxDelta) {
        if (count <= 1) return base;
        double normalized = ((index % 11) - 5) / 5.0; // -1.0 to +1.0 (~45m spread)
        return base + normalized * maxDelta;
    }
}