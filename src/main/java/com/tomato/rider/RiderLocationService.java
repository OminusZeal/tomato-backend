package com.tomato.rider;

import com.tomato.common.ApiException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class RiderLocationService {

    private static final String GEO_KEY = "riders:geo";
    private static final String ONLINE_PREFIX = "rider:online:";
    private static final String LOCATION_PREFIX = "rider:loc:";

    private final StringRedisTemplate redis;
    private final long offlineTtlSeconds;

    public RiderLocationService(
            StringRedisTemplate redis,
            @Value("${app.rider.offline-ttl-seconds:60}")
            long offlineTtlSeconds
    ) {
        if (offlineTtlSeconds <= 0) {
            throw new IllegalArgumentException(
                    "Rider offline TTL must be positive"
            );
        }

        this.redis = redis;
        this.offlineTtlSeconds = offlineTtlSeconds;
    }

    public record NearbyRider(
            UUID riderId,
            double distanceMeters
    ) {}

    public record RiderLocation(
            double lat,
            double lng,
            long timestamp,
            boolean online
    ) {}

    private static final DefaultRedisScript<Long> UPDATE_SCRIPT =
            new DefaultRedisScript<>("""
                    local time = redis.call('TIME')
                    local ts = time[1] * 1000
                             + math.floor(time[2] / 1000)

                    redis.call(
                        'GEOADD', KEYS[1],
                        ARGV[1], ARGV[2], ARGV[3]
                    )

                    redis.call(
                        'HSET', KEYS[3],
                        'lat', ARGV[2],
                        'lng', ARGV[1],
                        'ts', string.format('%.0f', ts)
                    )

                    redis.call(
                        'SET', KEYS[2], '1',
                        'EX', ARGV[4]
                    )

                    return ts
                    """, Long.class);

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> SEARCH_SCRIPT =
            new DefaultRedisScript<>("""
                    local candidates = redis.call(
                        'GEOSEARCH', KEYS[1],
                        'FROMLONLAT', ARGV[1], ARGV[2],
                        'BYRADIUS', ARGV[3], 'm',
                        'ASC', 'WITHDIST'
                    )

                    local result = {}

                    for _, candidate in ipairs(candidates) do
                        local riderId = candidate[1]
                        local distance = candidate[2]

                        local online = redis.call(
                            'EXISTS', ARGV[4] .. riderId
                        )

                        if online == 1 then
                            table.insert(result, riderId)
                            table.insert(result, distance)
                        else
                            redis.call(
                                'ZREM', KEYS[1], riderId
                            )
                        end
                    end

                    return result
                    """, List.class);

    @SuppressWarnings("rawtypes")
    private static final DefaultRedisScript<List> READ_SCRIPT =
            new DefaultRedisScript<>("""
                    local position = redis.call(
                        'HMGET', KEYS[1],
                        'lat', 'lng', 'ts'
                    )

                    if not position[1]
                       or not position[2]
                       or not position[3] then
                        return {}
                    end

                    local online = redis.call(
                        'EXISTS', KEYS[2]
                    )

                    return {
                        position[1],
                        position[2],
                        position[3],
                        tostring(online)
                    }
                    """, List.class);

    public long updateLocation(
            UUID riderId,
            double lat,
            double lng
    ) {
        validateCoordinates(lat, lng);

        Long timestamp = redis.execute(
                UPDATE_SCRIPT,
                List.of(
                        GEO_KEY,
                        ONLINE_PREFIX + riderId,
                        LOCATION_PREFIX + riderId
                ),
                Double.toString(lng),
                Double.toString(lat),
                riderId.toString(),
                Long.toString(offlineTtlSeconds)
        );

        if (timestamp == null) {
            throw new IllegalStateException(
                    "Redis location update returned no result"
            );
        }

        return timestamp;
    }

    public boolean isOnline(UUID riderId) {

        return Boolean.TRUE.equals(
                redis.hasKey(ONLINE_PREFIX + riderId)
        );
    }

    public Optional<RiderLocation> getLocation(UUID riderId) {

        List<?> values = redis.execute(
                READ_SCRIPT,
                List.of(
                        LOCATION_PREFIX + riderId,
                        ONLINE_PREFIX + riderId
                )
        );

        if (values == null || values.isEmpty()) {
            return Optional.empty();
        }

        return Optional.of(new RiderLocation(
                Double.parseDouble(values.get(0).toString()),
                Double.parseDouble(values.get(1).toString()),
                Long.parseLong(values.get(2).toString()),
                "1".equals(values.get(3).toString())
        ));
    }

    public List<NearbyRider> nearestOnline(
            double lat,
            double lng,
            double radiusMeters
    ) {
        validateCoordinates(lat, lng);

        if (!Double.isFinite(radiusMeters)
                || radiusMeters <= 0) {

            throw new IllegalArgumentException(
                    "Search radius must be positive and finite"
            );
        }

        List<?> values = redis.execute(
                SEARCH_SCRIPT,
                List.of(GEO_KEY),
                Double.toString(lng),
                Double.toString(lat),
                Double.toString(radiusMeters),
                ONLINE_PREFIX
        );

        List<NearbyRider> riders = new ArrayList<>();

        if (values == null) {
            return riders;
        }

        for (int i = 0; i < values.size(); i += 2) {

            UUID riderId = UUID.fromString(
                    values.get(i).toString()
            );

            double distance = Double.parseDouble(
                    values.get(i + 1).toString()
            );

            riders.add(new NearbyRider(
                    riderId,
                    distance
            ));
        }

        return riders;
    }

    private void validateCoordinates(double lat, double lng) {

        if (!Double.isFinite(lat)
                || !Double.isFinite(lng)
                || lat < -85.05112878
                || lat > 85.05112878
                || lng < -180
                || lng > 180) {

            throw new ApiException(
                    HttpStatus.BAD_REQUEST,
                    "INVALID_COORDINATES",
                    "Invalid latitude or longitude"
            );
        }
    }
}