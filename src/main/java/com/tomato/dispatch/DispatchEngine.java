package com.tomato.dispatch;

import com.tomato.rider.RiderLocationService;
import com.tomato.rider.RiderLocationService.NearbyRider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class DispatchEngine {

    private static final Logger log =
            LoggerFactory.getLogger(DispatchEngine.class);

    private final DispatchQueue queue;
    private final DispatchTransactions transactions;
    private final RiderLocationService locations;
    private final JdbcClient jdbc;
    private final double radiusMeters;

    public DispatchEngine(
            DispatchQueue queue,
            DispatchTransactions transactions,
            RiderLocationService locations,
            JdbcClient jdbc,
            @Value("${app.dispatch.radius-meters:5000}")
            double radiusMeters
    ) {
        this.queue = queue;
        this.transactions = transactions;
        this.locations = locations;
        this.jdbc = jdbc;
        this.radiusMeters = radiusMeters;
    }

    private record AvailableRider(
            UUID id,
            boolean previouslyTried
    ) {}

    // Deliberately NOT @Transactional.
    public void process(DispatchQueue.Lease lease) {

        try {
            var pickup = transactions.prepare(lease);

            if (pickup.isEmpty()) {
                return;
            }

            var point = pickup.get();

            List<NearbyRider> nearby =
                    locations.nearestOnline(
                            point.lat(),
                            point.lng(),
                            radiusMeters
                    );

            List<NearbyRider> candidates =
                    filterCandidates(lease.orderId(), nearby);

            for (NearbyRider candidate : candidates) {

                if (!locations.isOnline(candidate.riderId())) {
                    continue;
                }

                boolean handled = transactions.tryOffer(
                        lease,
                        candidate
                );

                if (handled) {
                    return;
                }
            }

            queue.retry(lease, "NO_AVAILABLE_RIDER");

        } catch (DispatchQueue.LostLeaseException ex) {

            // Another worker owns the job, or it was cancelled.
            log.debug(
                    "Dispatch lease lost for job {}",
                    lease.id()
            );

        } catch (Exception ex) {

            log.error(
                    "Dispatch failed for job {}",
                    lease.id(),
                    ex
            );

            try {
                queue.retry(lease, "DISPATCH_ERROR");
            } catch (DispatchQueue.LostLeaseException ignored) {
                // Nothing to do: the lease is no longer ours.
            }
        }
    }

    private List<NearbyRider> filterCandidates(
            UUID orderId,
            List<NearbyRider> nearby
    ) {
        if (nearby.isEmpty()) {
            return List.of();
        }

        List<UUID> ids = nearby.stream()
                .map(NearbyRider::riderId)
                .toList();

        List<AvailableRider> available = jdbc.sql("""
                SELECT
                    r.user_id,
                    EXISTS (
                        SELECT 1
                        FROM rider_offers previous
                        WHERE previous.order_id = :orderId
                          AND previous.rider_id = r.user_id
                          AND previous.status IN (
                              'DECLINED', 'EXPIRED'
                          )
                    ) AS previously_tried
                FROM riders r
                WHERE r.user_id IN (:ids)
                  AND r.active_orders + (
                      SELECT COUNT(*)
                      FROM rider_offers pending
                      WHERE pending.rider_id = r.user_id
                        AND pending.status = 'PENDING'
                        AND pending.expires_at > clock_timestamp()
                  ) < r.capacity
                """)
                .param("orderId", orderId)
                .param("ids", ids)
                .query((rs, rowNum) -> new AvailableRider(
                        rs.getObject("user_id", UUID.class),
                        rs.getBoolean("previously_tried")
                ))
                .list();

        Map<UUID, Boolean> eligible = new HashMap<>();

        for (AvailableRider rider : available) {
            eligible.put(
                    rider.id(),
                    rider.previouslyTried()
            );
        }

        // Stable sort: untried riders first,
        // previously tried riders only as a fallback.
        return nearby.stream()
                .filter(rider ->
                        eligible.containsKey(rider.riderId())
                )
                .sorted(Comparator.comparing(
                        (NearbyRider rider) ->
                                eligible.get(rider.riderId())
                ))
                .toList();
    }
}