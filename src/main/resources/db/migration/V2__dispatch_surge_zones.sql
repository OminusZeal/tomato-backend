CREATE TABLE dispatch_surge_zones (

                                      zone_lat INTEGER NOT NULL,

                                      zone_lng INTEGER NOT NULL,

                                      waiting_orders BIGINT NOT NULL
                                          CHECK (waiting_orders >= 0),

                                      available_slots BIGINT NOT NULL
                                          CHECK (available_slots >= 0),

                                      surge_factor DOUBLE PRECISION NOT NULL
                                          CHECK (surge_factor >= 1),

                                      dispatch_priority DOUBLE PRECISION NOT NULL
                                          CHECK (dispatch_priority >= 0),

                                      calculated_at TIMESTAMPTZ NOT NULL
                                          DEFAULT clock_timestamp(),

                                      PRIMARY KEY (zone_lat, zone_lng)
);