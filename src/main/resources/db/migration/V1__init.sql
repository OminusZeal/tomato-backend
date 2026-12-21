CREATE TABLE users (
                       id            UUID PRIMARY KEY,
                       role          TEXT NOT NULL CHECK (role IN ('CUSTOMER', 'RESTAURANT', 'RIDER', 'ADMIN')),
                       name          TEXT NOT NULL,
                       email         TEXT UNIQUE,
                       password_hash TEXT,
                       lat           DOUBLE PRECISION,
                       lng           DOUBLE PRECISION,
                       created_at    TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE TABLE riders (
                        user_id       UUID PRIMARY KEY REFERENCES users(id),
                        capacity      INT NOT NULL CHECK (capacity > 0),
                        active_orders INT NOT NULL DEFAULT 0,
                        updated_at    TIMESTAMPTZ NOT NULL DEFAULT now(),
                        CONSTRAINT chk_rider_capacity CHECK (active_orders >= 0 AND active_orders <= capacity)
);

CREATE TABLE orders (
                        id              UUID PRIMARY KEY,
                        idempotency_key TEXT NOT NULL,
                        request_hash    TEXT NOT NULL,
                        customer_id     UUID NOT NULL REFERENCES users(id),
                        restaurant_id   UUID NOT NULL REFERENCES users(id),
                        rider_id        UUID REFERENCES riders(user_id),
                        status          TEXT NOT NULL CHECK (status IN (
                                                                        'PLACED', 'ACCEPTED', 'READY', 'PICKED_UP', 'DELIVERED', 'CANCELLED'
                            )),
                        payment_status  TEXT NOT NULL DEFAULT 'PENDING' CHECK (payment_status IN (
                                                                                                  'PENDING', 'SUCCEEDED', 'FAILED'
                            )),
                        total           NUMERIC(10, 2) NOT NULL CHECK (total >= 0),
                        pickup_lat      DOUBLE PRECISION NOT NULL,
                        pickup_lng      DOUBLE PRECISION NOT NULL,
                        dropoff_lat     DOUBLE PRECISION NOT NULL,
                        dropoff_lng     DOUBLE PRECISION NOT NULL,
                        items           JSONB NOT NULL DEFAULT '[]'::jsonb,
                        delay_reason    TEXT,
                        placed_at       TIMESTAMPTZ NOT NULL DEFAULT now(),
                        accepted_at     TIMESTAMPTZ,
                        ready_at        TIMESTAMPTZ,
                        picked_up_at    TIMESTAMPTZ,
                        delivered_at    TIMESTAMPTZ,
                        cancelled_at    TIMESTAMPTZ,
                        updated_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
                        CONSTRAINT uq_order_idempotency UNIQUE (customer_id, idempotency_key)
);

CREATE INDEX idx_orders_customer ON orders (customer_id, placed_at DESC);
CREATE INDEX idx_orders_restaurant ON orders (restaurant_id, status);
CREATE INDEX idx_orders_rider_active ON orders (rider_id)
    WHERE rider_id IS NOT NULL AND status IN ('READY', 'PICKED_UP');

CREATE TABLE rider_offers (
                              id              UUID PRIMARY KEY,
                              order_id        UUID NOT NULL REFERENCES orders(id),
                              rider_id        UUID NOT NULL REFERENCES riders(user_id),
                              status          TEXT NOT NULL CHECK (status IN (
                                                                              'PENDING', 'ACCEPTED', 'EXPIRED', 'DECLINED', 'CANCELLED'
                                  )),
                              distance_meters DOUBLE PRECISION,
                              created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
                              expires_at      TIMESTAMPTZ NOT NULL,
                              responded_at    TIMESTAMPTZ
);

CREATE UNIQUE INDEX uq_one_pending_offer_per_order
    ON rider_offers (order_id) WHERE status = 'PENDING';
CREATE UNIQUE INDEX uq_one_accepted_offer_per_order
    ON rider_offers (order_id) WHERE status = 'ACCEPTED';

CREATE INDEX idx_offers_rider_pending
    ON rider_offers (rider_id, expires_at) WHERE status = 'PENDING';
CREATE INDEX idx_offers_expiry
    ON rider_offers (expires_at) WHERE status = 'PENDING';
CREATE INDEX idx_offers_order_rider
    ON rider_offers (order_id, rider_id);

CREATE TABLE dispatch_jobs (
                               id              BIGSERIAL PRIMARY KEY,
                               order_id        UUID NOT NULL UNIQUE REFERENCES orders(id),
                               status          TEXT NOT NULL CHECK (status IN ('PENDING', 'LOCKED', 'DONE', 'CANCELLED')),
                               attempts        INT NOT NULL DEFAULT 0,
                               next_attempt_at TIMESTAMPTZ NOT NULL DEFAULT now(),
                               locked_until    TIMESTAMPTZ,
                               locked_by       TEXT,
                               last_error      TEXT,
                               created_at      TIMESTAMPTZ NOT NULL DEFAULT now(),
                               updated_at      TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE INDEX idx_dispatch_jobs_runnable
    ON dispatch_jobs (next_attempt_at) WHERE status IN ('PENDING', 'LOCKED');

CREATE TABLE processed_webhooks (
                                    event_id    TEXT PRIMARY KEY,
                                    event_type  TEXT NOT NULL,
                                    order_id    UUID REFERENCES orders(id),
                                    received_at TIMESTAMPTZ NOT NULL DEFAULT now()
);