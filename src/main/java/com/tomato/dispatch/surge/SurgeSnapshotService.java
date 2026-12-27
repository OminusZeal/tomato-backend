package com.tomato.dispatch.surge;

import com.tomato.rider.RiderLocationService;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicBoolean;

@Service
public class SurgeSnapshotService {

    private static final Logger log =
            LoggerFactory.getLogger(
                    SurgeSnapshotService.class
            );

    private final JdbcClient jdbc;

    private final RiderLocationService locations;

    private final boolean enabled;

    private final boolean dispatchEnabled;

    private final int radiusMeters;

    private final int maxZones;

    private final double maxFactor;

    private final AtomicBoolean running =
            new AtomicBoolean(false);

    /*
     * Dedicated executor so the surge calculation
     * does not block the main dispatch scheduler.
     */

    private final ExecutorService executor =
            Executors.newSingleThreadExecutor(
                    Thread.ofPlatform()
                            .name("surge-monitor")
                            .factory()
            );

    public SurgeSnapshotService(
            JdbcClient jdbc,
            RiderLocationService locations,

            @Value("${app.dispatch.surge.enabled:false}")
            boolean enabled,

            @Value("${app.dispatch.enabled:true}")
            boolean dispatchEnabled,

            @Value("${app.dispatch.radius-meters:5000}")
            int radiusMeters,

            @Value("${app.dispatch.surge.max-zones:25}")
            int maxZones,

            @Value("${app.dispatch.surge.max-factor:5}")
            double maxFactor
    ) {

        this.jdbc = jdbc;
        this.locations = locations;

        this.enabled = enabled;
        this.dispatchEnabled = dispatchEnabled;

        this.radiusMeters = radiusMeters;
        this.maxZones = maxZones;
        this.maxFactor = maxFactor;
    }

    @Scheduled(
            fixedDelayString =
                    "${app.dispatch.surge.refresh-ms:5000}"
    )
    public void scheduleRefresh() {

        if (!enabled || !dispatchEnabled) {
            return;
        }

        // Prevent overlapping calculations.
        if (!running.compareAndSet(false, true)) {
            return;
        }

        try {

            executor.execute(() -> {

                try {

                    refresh();

                } catch (Exception e) {

                    log.warn(
                            "Surge snapshot refresh failed",
                            e
                    );

                } finally {

                    running.set(false);
                }
            });

        } catch (RejectedExecutionException e) {

            running.set(false);
        }
    }

    private void refresh() {

        List<ZoneDemand> zones = jdbc.sql("""
                SELECT
                    FLOOR(o.pickup_lat * 100)::INTEGER
                        AS zone_lat,

                    FLOOR(o.pickup_lng * 100)::INTEGER
                        AS zone_lng,

                    COUNT(*) AS waiting_orders

                FROM orders o

                JOIN dispatch_jobs j
                    ON j.order_id = o.id

                WHERE o.status = 'READY'

                    AND o.rider_id IS NULL

                    AND o.pickup_lat IS NOT NULL
                    AND o.pickup_lng IS NOT NULL

                    AND j.status IN ('PENDING', 'LOCKED')

                    AND NOT EXISTS (

                        SELECT 1

                        FROM rider_offers ro

                        WHERE ro.order_id = o.id

                            AND ro.status = 'PENDING'

                            AND ro.expires_at
                                > clock_timestamp()
                    )

                GROUP BY 1, 2

                ORDER BY waiting_orders DESC,
                         zone_lat,
                         zone_lng

                LIMIT :maxZones
                """)
                .param("maxZones", maxZones)
                .query((rs, rowNum) -> new ZoneDemand(
                        rs.getInt("zone_lat"),
                        rs.getInt("zone_lng"),
                        rs.getLong("waiting_orders")
                ))
                .list();

        for (ZoneDemand zone : zones) {

            try {

                refreshZone(zone);

            } catch (Exception e) {

                log.warn(
                        "Surge calculation failed for zone {}:{}",
                        zone.zoneLat(),
                        zone.zoneLng()
                );
            }
        }

        // Clean up old snapshots automatically.
        jdbc.sql("""
                DELETE FROM dispatch_surge_zones

                WHERE calculated_at
                    < clock_timestamp()
                        - INTERVAL '5 minutes'
                """)
                .update();
    }

    private void refreshZone(
            ZoneDemand zone
    ) {

        double centerLat =
                (zone.zoneLat() + 0.5) / 100.0;

        double centerLng =
                (zone.zoneLng() + 0.5) / 100.0;

        /*
         * Retrieve nearby ONLINE riders from Redis.
         * Reuse the existing M3 location service.
         */

        List<UUID> riderIds = locations.nearestOnline(
                        centerLat,
                        centerLng,
                        radiusMeters
                )
                .stream()
                .map(rider -> rider.riderId())
                .distinct()
                .toList();

        long availableSlots =
                availableSlots(riderIds);

        SurgePolicy.Score score =
                SurgePolicy.calculate(
                        zone.waitingOrders(),
                        availableSlots,
                        maxFactor
                );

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

                VALUES (
                    :lat,
                    :lng,
                    :waiting,
                    :available,
                    :factor,
                    :priority,
                    clock_timestamp()
                )

                ON CONFLICT (zone_lat, zone_lng)

                DO UPDATE SET

                    waiting_orders =
                        EXCLUDED.waiting_orders,

                    available_slots =
                        EXCLUDED.available_slots,

                    surge_factor =
                        EXCLUDED.surge_factor,

                    dispatch_priority =
                        EXCLUDED.dispatch_priority,

                    calculated_at =
                        EXCLUDED.calculated_at
                """)
                .param("lat", zone.zoneLat())
                .param("lng", zone.zoneLng())
                .param("waiting", zone.waitingOrders())
                .param("available", availableSlots)
                .param("factor", score.surgeFactor())
                .param("priority", score.dispatchPriority())
                .update();
    }

    private long availableSlots(
            List<UUID> riderIds
    ) {

        if (riderIds.isEmpty()) {
            return 0;
        }

        return jdbc.sql("""
                SELECT COALESCE(

                    SUM(

                        GREATEST(

                            0,

                            r.capacity
                            - r.active_orders

                            - (

                                SELECT COUNT(*)

                                FROM rider_offers ro

                                WHERE ro.rider_id = r.user_id

                                    AND ro.status = 'PENDING'

                                    AND ro.expires_at
                                        > clock_timestamp()
                            )
                        )
                    ),

                    0
                )

                FROM riders r

                WHERE r.user_id IN (:riderIds)
                """)
                .param("riderIds", riderIds)
                .query(Long.class)
                .single();
    }

    public boolean enabled() {
        return enabled;
    }

    public List<ZoneSnapshot> currentSnapshots() {

        return jdbc.sql("""
                SELECT
                    zone_lat,
                    zone_lng,
                    waiting_orders,
                    available_slots,
                    surge_factor,
                    dispatch_priority,
                    calculated_at

                FROM dispatch_surge_zones

                WHERE calculated_at
                    >= clock_timestamp()
                        - INTERVAL '20 seconds'

                ORDER BY dispatch_priority DESC,
                         waiting_orders DESC
                """)
                .query((rs, rowNum) -> new ZoneSnapshot(
                        rs.getInt("zone_lat"),
                        rs.getInt("zone_lng"),
                        rs.getLong("waiting_orders"),
                        rs.getLong("available_slots"),
                        rs.getDouble("surge_factor"),
                        rs.getDouble("dispatch_priority"),
                        rs.getTimestamp("calculated_at")
                                .toInstant()
                ))
                .list();
    }

    @PreDestroy
    public void shutdown() {

        executor.shutdownNow();
    }

    private record ZoneDemand(
            int zoneLat,
            int zoneLng,
            long waitingOrders
    ) {
    }

    public record ZoneSnapshot(
            int zoneLat,
            int zoneLng,
            long waitingOrders,
            long availableSlots,
            double surgeFactor,
            double dispatchPriority,
            Instant calculatedAt
    ) {
    }
}