import argparse
import hashlib
import hmac
import json
import math
import os
import random
import threading
import time
import uuid

from collections import Counter, defaultdict
from concurrent.futures import ThreadPoolExecutor

import requests


# --------------------------------------------------
# HTTP CLIENT
# --------------------------------------------------

class ApiError(Exception):

    def __init__(self, status, message):
        self.status = status
        super().__init__(f"HTTP {status}: {message}")


class TomatoApi:

    def __init__(self, base_url, payment_secret):

        self.base_url = base_url.rstrip("/")
        self.payment_secret = payment_secret

        # Each thread gets its own reusable HTTP session
        self.local = threading.local()

    def session(self):

        if not hasattr(self.local, "session"):
            self.local.session = requests.Session()

        return self.local.session

    def request(
        self,
        method,
        path,
        token=None,
        body=None,
        raw=None,
        headers=None
    ):

        request_headers = dict(headers or {})

        if token:
            request_headers["Authorization"] = f"Bearer {token}"

        kwargs = {
            "headers": request_headers,
            "timeout": (3, 10)
        }

        if raw is not None:

            request_headers["Content-Type"] = "application/json"
            kwargs["data"] = raw

        elif body is not None:

            kwargs["json"] = body

        response = self.session().request(
            method,
            self.base_url + path,
            **kwargs
        )

        if not response.ok:

            raise ApiError(
                response.status_code,
                response.text[:250]
            )

        return response.json() if response.content else {}

    def create_actors(self, args):

        return self.request(
            "POST",
            "/api/eval/actors",
            body={
                "riders": args.riders,
                "restaurants": args.restaurants,
                "customers": args.customers,
                "near": {
                    "lat": args.lat,
                    "lng": args.lng
                },
                "rider_capacity": args.capacity
            }
        )

    def create_order(self, customer, restaurant, args):

        return self.request(
            "POST",
            "/api/orders",
            token=customer["token"],
            headers={
                "Idempotency-Key": str(uuid.uuid4())
            },
            body={
                "restaurant_id": restaurant["id"],
                "total": 250,

                "pickup_lat": args.lat,
                "pickup_lng": args.lng,

                "dropoff_lat": args.lat + random.uniform(
                    -0.003, 0.003
                ),

                "dropoff_lng": args.lng + random.uniform(
                    -0.003, 0.003
                ),

                "items": [
                    {
                        "name": "Simulator Meal",
                        "quantity": 1,
                        "price": 250
                    }
                ]
            }
        )

    def pay(self, order_id, amount):

        event = {
            "id": str(uuid.uuid4()),
            "type": "payment.succeeded",
            "data": {
                "order_id": order_id,
                "amount": amount
            }
        }

        # Sign the exact bytes that will be sent.
        raw_body = json.dumps(
            event,
            separators=(",", ":")
        ).encode("utf-8")

        timestamp = str(int(time.time()))

        signed_payload = (
            timestamp.encode("utf-8")
            + b"."
            + raw_body
        )

        signature = hmac.new(
            self.payment_secret.encode("utf-8"),
            signed_payload,
            hashlib.sha256
        ).hexdigest()

        return self.request(
            "POST",
            "/api/payments/webhook",
            raw=raw_body,
            headers={
                "X-Signature":
                    f"t={timestamp},v1={signature}"
            }
        )

    def update_status(self, order_id, token, status):

        return self.request(
            "POST",
            f"/api/orders/{order_id}/status",
            token=token,
            body={
                "status": status
            }
        )

    def location(self, rider, lat, lng):

        return self.request(
            "POST",
            f"/api/riders/{rider['id']}/location",
            token=rider["token"],
            body={
                "lat": lat,
                "lng": lng
            }
        )

    def offers(self, rider):

        result = self.request(
            "GET",
            f"/api/riders/{rider['id']}/offers",
            token=rider["token"]
        )

        return result.get("offers", [])

    def accept(self, rider, offer_id):

        return self.request(
            "POST",
            f"/api/riders/{rider['id']}/offers/{offer_id}/accept",
            token=rider["token"]
        )

    def get_order(self, order_id, token):

        return self.request(
            "GET",
            f"/api/orders/{order_id}",
            token=token
        )


# --------------------------------------------------
# THREAD-SAFE METRICS
# --------------------------------------------------

class Metrics:

    def __init__(self):

        self.lock = threading.Lock()

        self.created = {}
        self.ready_at = {}
        self.ready = set()

        self.assignments = defaultdict(set)
        self.first_accept = {}

        self.delivered = set()

        self.peak_active = defaultdict(int)

        self.initial_online = set()

        self.location_pings = 0

        self.errors = Counter()

        self.offer_conflicts = 0
        self.offer_expired = 0

    def error(self, stage, error):

        with self.lock:

            self.errors[stage] += 1

            count = self.errors[stage]

        if count <= 3:
            print(f"[ERROR] {stage}: {error}")

    def progress(self):

        with self.lock:

            return (
                len(self.created),
                len(self.ready),
                len(self.assignments),
                len(self.delivered)
            )


# --------------------------------------------------
# SIMULATE CUSTOMERS AND RESTAURANTS
# --------------------------------------------------

def create_order_task(
    api,
    metrics,
    customer,
    restaurant,
    args,
    deadline
):

    if time.monotonic() >= deadline:
        return

    try:

        order = api.create_order(
            customer,
            restaurant,
            args
        )

        order_id = order["id"]

        with metrics.lock:

            metrics.created[order_id] = customer["token"]

    except Exception as error:

        metrics.error("create_order", error)
        return

    try:

        api.pay(
            order_id,
            order["total"]
        )

    except Exception as error:

        metrics.error("payment", error)
        return

    try:

        api.update_status(
            order_id,
            restaurant["token"],
            "ACCEPTED"
        )

        # Start measuring dispatch latency immediately
        # before requesting the READY transition.

        with metrics.lock:

            metrics.ready_at[order_id] = time.monotonic()

        api.update_status(
            order_id,
            restaurant["token"],
            "READY"
        )

        with metrics.lock:

            metrics.ready.add(order_id)

    except Exception as error:

        metrics.error("restaurant_status", error)


# --------------------------------------------------
# SIMULATE MOVING RIDERS
# --------------------------------------------------

def rider_worker(
    api,
    metrics,
    rider,
    args,
    stop,
    initial_ping_done,
    index
):

    rider_id = rider["id"]

    token = rider["token"]

    # Synthetic movement around the test area.
    rng = random.Random(index)

    angle = rng.uniform(0, 2 * math.pi)

    radius = rng.uniform(0.0005, 0.0025)

    # order_id -> (next status, due time)
    active = {}

    def send_location():

        nonlocal angle

        angle += 0.15

        lat = args.lat + radius * math.cos(angle)

        lng = args.lng + radius * math.sin(angle)

        api.location(rider, lat, lng)

        with metrics.lock:

            metrics.location_pings += 1

    # Every rider must send an initial location.

    try:

        send_location()

        with metrics.lock:

            metrics.initial_online.add(rider_id)

    except Exception as error:

        metrics.error("initial_location", error)
        return

    finally:

        initial_ping_done.set()

    next_ping = time.monotonic() + 5

    next_poll = time.monotonic()

    while not stop.is_set():

        now = time.monotonic()

        # 1. Rider sends a location ping every 5 seconds

        if now >= next_ping:

            try:

                send_location()

            except Exception as error:

                metrics.error("location", error)

            next_ping = time.monotonic() + 5

        # 2. Progress currently assigned orders

        for order_id, (target, due) in list(active.items()):

            if time.monotonic() < due:
                continue

            try:

                api.update_status(
                    order_id,
                    token,
                    target
                )

                if target == "PICKED_UP":

                    active[order_id] = (
                        "DELIVERED",
                        time.monotonic() + args.delivery_delay
                    )

                else:

                    del active[order_id]

                    with metrics.lock:

                        metrics.delivered.add(order_id)

            except Exception as error:

                metrics.error("rider_status", error)

                # Retry after a bounded delay.

                active[order_id] = (
                    target,
                    time.monotonic() + 2
                )

        # 3. Poll the rider's available offers

        if time.monotonic() >= next_poll:

            try:

                offers = api.offers(rider)

                for offer in offers:

                    order_id = offer["order_id"]

                    offer_id = offer["offer_id"]

                    # Only interact with orders created
                    # by this simulator run.

                    with metrics.lock:

                        is_simulator_order = (
                            order_id in metrics.created
                        )

                    if not is_simulator_order:
                        continue

                    if order_id in active:
                        continue

                    try:

                        # Do not enforce capacity on the
                        # client. The server must enforce it.

                        accepted = api.accept(
                            rider,
                            offer_id
                        )

                        if (
                            accepted.get("id") != order_id

                            or accepted.get("rider_id") != rider_id
                        ):

                            metrics.error(
                                "accept_contract",
                                f"Unexpected acceptance result "
                                f"for order {order_id}"
                            )

                            continue

                        active[order_id] = (
                            "PICKED_UP",
                            time.monotonic() + args.pickup_delay
                        )

                        with metrics.lock:

                            metrics.assignments[order_id].add(
                                rider_id
                            )

                            metrics.first_accept.setdefault(
                                order_id,
                                time.monotonic()
                            )

                            metrics.peak_active[rider_id] = max(
                                metrics.peak_active[rider_id],
                                len(active)
                            )

                    except ApiError as error:

                        if error.status == 409:

                            with metrics.lock:

                                metrics.offer_conflicts += 1

                        elif error.status == 410:

                            with metrics.lock:

                                metrics.offer_expired += 1

                        else:

                            metrics.error("accept_offer", error)

            except Exception as error:

                metrics.error("poll_offers", error)

            next_poll = (
                time.monotonic() + args.poll_interval
            )

        stop.wait(0.2)


# --------------------------------------------------
# VERIFY FINAL ORDER STATE
# --------------------------------------------------

def verify_order(api, metrics, item):

    order_id, customer_token = item

    try:

        return api.get_order(
            order_id,
            customer_token
        )

    except Exception as error:

        metrics.error("verify_order", error)

        return None


# --------------------------------------------------
# GENERATE FINAL REPORT
# --------------------------------------------------

def print_report(
    metrics,
    riders,
    verified_orders,
    args,
    start,
    deadline
):

    capacities = {
        rider["id"]: int(rider["capacity"])
        for rider in riders
    }

    double_assignments = [
        order_id

        for order_id, rider_ids
        in metrics.assignments.items()

        if len(rider_ids) > 1
    ]

    capacity_violations = [
        rider_id

        for rider_id, peak
        in metrics.peak_active.items()

        if peak > capacities[rider_id]
    ]

    latencies = sorted(
        accepted_at - metrics.ready_at[order_id]

        for order_id, accepted_at
        in metrics.first_accept.items()

        if order_id in metrics.ready_at
    )

    assigned_within_deadline = sum(
        accepted_at <= deadline

        for accepted_at
        in metrics.first_accept.values()
    )

    verified_delivered = sum(
        order.get("status") == "DELIVERED"

        for order in verified_orders

        if order is not None
    )

    verified_count = sum(
        order is not None
        for order in verified_orders
    )

    # Check whether final rider IDs agree with observed
    # successful acceptance responses.

    inconsistent_assignments = 0

    for order in verified_orders:

        if not order:
            continue

        accepted_riders = metrics.assignments.get(
            order["id"],
            set()
        )

        if (
            accepted_riders
            and order.get("rider_id") is not None
            and order["rider_id"] not in accepted_riders
        ):

            inconsistent_assignments += 1

    print("\n" + "=" * 60)

    print("TOMATO SIMULATOR — FINAL REPORT")

    print("=" * 60)

    print(f"Requested orders          : {args.orders}")
    print(f"Riders                    : {args.riders}")

    print(f"Created orders            : {len(metrics.created)}")

    print(f"Ready orders              : {len(metrics.ready)}")

    print(f"Assigned orders           : {len(metrics.assignments)}")

    print(
        f"Assigned within {args.timeout}s"
        f"      : {assigned_within_deadline}"
    )

    print(f"Verified orders           : {verified_count}")

    print(f"Verified delivered        : {verified_delivered}")

    print(f"Location pings            : {metrics.location_pings}")

    print(f"Offer conflicts (409)     : {metrics.offer_conflicts}")

    print(f"Expired offers (410)      : {metrics.offer_expired}")

    print(f"Double assignments        : {len(double_assignments)}")

    print(f"Capacity violations       : {len(capacity_violations)}")

    print(f"Inconsistent assignments  : {inconsistent_assignments}")

    if latencies:

        p95_index = max(
            0,
            math.ceil(0.95 * len(latencies)) - 1
        )

        print(
            f"Average dispatch latency  : "
            f"{sum(latencies) / len(latencies):.2f}s"
        )

        print(
            f"P95 dispatch latency      : "
            f"{latencies[p95_index]:.2f}s"
        )

    if metrics.first_accept:

        print(
            f"Last observed assignment  : "
            f"{max(metrics.first_accept.values()) - start:.2f}s"
        )

    print("\nUnexpected errors:")

    if metrics.errors:

        for stage, count in metrics.errors.items():

            print(f"  {stage}: {count}")

    else:

        print("  None")

    passed = (

        len(metrics.created) == args.orders

        and len(metrics.ready) == args.orders

        and assigned_within_deadline == args.orders

        and verified_delivered == args.orders

        and not double_assignments

        and not capacity_violations

        and inconsistent_assignments == 0

        and metrics.errors["accept_contract"] == 0
    )

    print("\nRESULT:", "PASS" if passed else "FAIL")

    print("=" * 60)

    return passed


# --------------------------------------------------
# MAIN
# --------------------------------------------------

def main():

    parser = argparse.ArgumentParser(
        description="Tomato concurrent backend simulator"
    )

    parser.add_argument(
        "--base-url",
        default="http://localhost:8080"
    )

    parser.add_argument("--orders", type=int, default=200)

    parser.add_argument("--riders", type=int, default=100)

    parser.add_argument("--restaurants", type=int, default=10)

    parser.add_argument("--customers", type=int, default=30)

    parser.add_argument("--capacity", type=int, default=2)

    parser.add_argument("--workers", type=int, default=24)

    parser.add_argument("--timeout", type=int, default=120)

    parser.add_argument("--lat", type=float, default=13.0827)

    parser.add_argument("--lng", type=float, default=80.2707)

    parser.add_argument(
        "--poll-interval",
        type=float,
        default=1.5
    )

    parser.add_argument(
        "--pickup-delay",
        type=float,
        default=2
    )

    parser.add_argument(
        "--delivery-delay",
        type=float,
        default=7
    )

    args = parser.parse_args()

    if min(
        args.orders,
        args.riders,
        args.restaurants,
        args.customers,
        args.capacity,
        args.workers,
        args.timeout
    ) <= 0:

        parser.error("Counts and timeout must be positive")

    if (
        args.poll_interval <= 0
        or args.pickup_delay < 0
        or args.delivery_delay < 0
    ):

        parser.error("Invalid interval or delay")

    payment_secret = os.getenv("PAYMENT_WEBHOOK_SECRET")

    if not payment_secret:

        raise RuntimeError(
            "Set PAYMENT_WEBHOOK_SECRET before running"
        )

    api = TomatoApi(
        args.base_url,
        payment_secret
    )

    metrics = Metrics()

    print("Creating test actors...")

    actors = api.create_actors(args)

    riders = actors["riders"]

    restaurants = actors["restaurants"]

    customers = actors["customers"]

    if (
        len(riders) != args.riders
        or len(restaurants) != args.restaurants
        or len(customers) != args.customers
    ):

        raise RuntimeError(
            "Eval endpoint returned unexpected actor counts"
        )

    print(f"Created {len(riders)} riders")

    print(f"Created {len(restaurants)} restaurants")

    print(f"Created {len(customers)} customers")

    stop = threading.Event()

    threads = []
    initial_events = []

    try:

        print("Starting rider workers...")

        for index, rider in enumerate(riders):

            initial_event = threading.Event()

            initial_events.append(initial_event)

            thread = threading.Thread(
                target=rider_worker,
                args=(
                    api,
                    metrics,
                    rider,
                    args,
                    stop,
                    initial_event,
                    index
                ),
                daemon=True
            )

            threads.append(thread)

            thread.start()

        # Wait for riders to publish their initial locations.

        initialization_deadline = time.monotonic() + 45

        for event in initial_events:

            remaining = max(
                0,
                initialization_deadline - time.monotonic()
            )

            event.wait(remaining)

        with metrics.lock:

            online = len(metrics.initial_online)

        if online != args.riders:

            raise RuntimeError(
                f"Only {online}/{args.riders} initial riders online"
            )

        print("All riders online.")

        print("Starting concurrent order generation...")

        start = time.monotonic()

        deadline = start + args.timeout

        with ThreadPoolExecutor(
            max_workers=args.workers
        ) as executor:

            futures = []

            for index in range(args.orders):

                customer = customers[
                    index % len(customers)
                ]

                restaurant = restaurants[
                    index % len(restaurants)
                ]

                futures.append(
                    executor.submit(
                        create_order_task,
                        api,
                        metrics,
                        customer,
                        restaurant,
                        args,
                        deadline
                    )
                )

            for future in futures:

                future.result()

        while time.monotonic() < deadline:

            created, ready, assigned, delivered = (
                metrics.progress()
            )

            elapsed = time.monotonic() - start

            print(
                f"[{elapsed:.1f}s] "
                f"Created={created} "
                f"Ready={ready} "
                f"Assigned={assigned} "
                f"Delivered={delivered}"
            )

            if delivered == args.orders:
                break

            time.sleep(2)

    finally:

        stop.set()

        for thread in threads:

            thread.join()

    print("\nVerifying final database-backed order state...")

    with ThreadPoolExecutor(
        max_workers=args.workers
    ) as executor:

        verified_orders = list(
            executor.map(
                lambda item: verify_order(
                    api,
                    metrics,
                    item
                ),
                metrics.created.items()
            )
        )

    passed = print_report(
        metrics,
        riders,
        verified_orders,
        args,
        start,
        deadline
    )

    raise SystemExit(0 if passed else 1)


if __name__ == "__main__":

    main()