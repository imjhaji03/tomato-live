"""Bounded, public-API-only delivery workload. Reports deliberately omit credentials."""
import argparse
import asyncio
import collections
import concurrent.futures
import dataclasses
import hashlib
import hmac
import http.client
import json
import math
import os
import random
import re
import threading
import time
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

CENTER = (23.2599, 77.4126)
PROFILES = {
    "default": (200, 100, 80, 2, 180),
    "evaluation": (300, 100, 120, 2, 180),
    "smoke": (6, 3, 3, 2, 70),
    "batch": (2, 1, 2, 2, 90),
    "surge": (6, 2, 2, 2, 120),
    "edge": (4, 2, 2, 1, 110),
}


def parse_args():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--profile", choices=PROFILES, default=os.getenv("SIM_PROFILE", "default"))
    parser.add_argument("--base-url", default=os.getenv("SIM_BASE_URL", "http://app:8080"))
    for name, environment, conversion in (
        ("orders", "SIM_ORDERS", int), ("riders", "SIM_RIDERS", int),
        ("duration", "SIM_DURATION", float), ("capacity", "SIM_RIDER_CAPACITY", int),
        ("drain", "SIM_DRAIN_SECONDS", float), ("concurrency", "SIM_CONCURRENCY", int),
        ("seed", "SIM_SEED", int),
    ):
        parser.add_argument("--" + name, type=conversion, default=os.getenv(environment) or None)
    parser.add_argument("--report-dir", default=os.getenv("SIM_REPORT_DIR", "/reports"))
    parser.add_argument("--run-name", default=os.getenv("SIM_RUN_NAME"))
    args = parser.parse_args()
    defaults = PROFILES[args.profile]
    for field, value in zip(("orders", "riders", "duration", "capacity", "drain"), defaults):
        if getattr(args, field) is None:
            setattr(args, field, value)
    args.seed = 42 if args.seed is None else args.seed
    args.concurrency = 24 if args.concurrency is None else args.concurrency
    args.run_name = args.run_name or args.profile
    if (not 1 <= args.orders <= 1000 or not 1 <= args.riders <= 1000
            or args.orders + args.riders + min(10, args.orders) > 1500
            or not 1 <= args.capacity <= 20 or not 1 <= args.concurrency <= 128
            or not math.isfinite(args.duration) or not 0 < args.duration <= 3600
            or not math.isfinite(args.drain) or not 0 < args.drain <= 3600
            or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", args.run_name)):
        parser.error("Invalid workload limits or run name")
    if args.profile == "batch" and (args.riders != 1 or args.orders != 2 or args.capacity != 2):
        parser.error("Batch workload requires two orders and one capacity-two rider")
    if args.profile == "surge" and (args.riders != 2 or args.orders != 6 or args.capacity != 2):
        parser.error("Surge workload requires six orders and two capacity-two riders")
    if args.profile == "edge" and (args.riders < 2 or args.orders <= args.riders * args.capacity):
        parser.error("Edge workload requires at least two riders and more orders than total capacity")
    if not os.environ.get("PAYMENT_WEBHOOK_SECRET"):
        parser.error("PAYMENT_WEBHOOK_SECRET must match the isolated application")
    return args


def write_json(path, value):
    temp = path.with_suffix(".tmp")
    temp.write_text(json.dumps(value, indent=2, sort_keys=True), encoding="utf-8")
    temp.replace(path)


def percentiles(samples):
    if not samples:
        return {"count": 0, "p50": None, "p95": None, "p99": None}
    samples = sorted(samples)
    return {"count": len(samples), **{
        "p" + str(p): round(samples[math.ceil(len(samples) * p / 100) - 1], 3)
        for p in (50, 95, 99)
    }}


class ApiError(Exception):
    def __init__(self, route, status):
        super().__init__(f"{route}: {status}")
        self.status = status


class Api:
    def __init__(self, base, concurrency):
        self.url = urllib.parse.urlsplit(base)
        if self.url.scheme not in ("http", "https") or not self.url.hostname or self.url.username:
            raise ValueError("Base URL must be HTTP(S) without credentials")
        self.base = base.rstrip("/")
        self.pool = concurrent.futures.ThreadPoolExecutor(max_workers=concurrency)
        self.semaphore = asyncio.Semaphore(concurrency)
        self.local = threading.local()
        self.latencies = collections.defaultdict(list)
        self.responses = collections.Counter()
        self.errors = collections.Counter()
        self.retries = collections.Counter()
        self.starts = collections.defaultdict(list)

    def blocking(self, method, path, headers, body):
        start = time.perf_counter()
        request_started = time.monotonic()
        try:
            conn = getattr(self.local, "connection", None)
            if conn is None:
                cls = http.client.HTTPSConnection if self.url.scheme == "https" else http.client.HTTPConnection
                conn = self.local.connection = cls(self.url.hostname, self.url.port, timeout=8)
            conn.request(method, self.url.path.rstrip("/") + path, body=body, headers=headers)
            with conn.getresponse() as response:
                status = response.status
                raw = response.read(2 * 1024 * 1024 + 1)
            if len(raw) > 2 * 1024 * 1024:
                raise ValueError("Response exceeds limit")
            result = json.loads(raw) if raw else None
            return status, result, (time.perf_counter() - start) * 1000, request_started
        except (OSError, http.client.HTTPException, ValueError):
            if getattr(self.local, "connection", None):
                self.local.connection.close()
                self.local.connection = None
            return 0, None, (time.perf_counter() - start) * 1000, request_started

    async def call(self, route, path, *, method="GET", token=None, payload=None, raw=None,
                   headers=None, expect=(200,), retry=True):
        headers = dict(headers or {})
        if token:
            headers["Authorization"] = "Bearer " + token
        if payload is not None:
            raw = json.dumps(payload, separators=(",", ":")).encode()
        if raw is not None:
            headers["Content-Type"] = "application/json"
        for attempt in range(3 if retry else 1):
            async with self.semaphore:
                status, value, ms, started = await asyncio.get_running_loop().run_in_executor(
                    self.pool, self.blocking, method, path, headers, raw)
            if attempt == 0:
                self.starts[route].append(started)
            self.latencies[route].append(ms)
            self.responses[f"{route}:{status}"] += 1
            if status in expect:
                return status, value
            self.errors[f"{route}:{status}"] += 1
            if not retry or status not in (0, 429, 500, 502, 503, 504) or attempt == 2:
                raise ApiError(route, status)
            self.retries[route] += 1
            await asyncio.sleep(0.15 * (2 ** attempt))
        raise AssertionError("Unreachable retry loop")


@dataclasses.dataclass
class Order:
    index: int
    customer: dict
    restaurant: dict
    key: str
    event: str
    pickup: tuple
    dropoff: tuple
    id: str | None = None
    status: str = "PLANNED"
    paid: bool = False
    assigned: str | None = None
    ready_started: float | None = None
    failure: str | None = None


@dataclasses.dataclass
class Work:
    order: Order
    phase: str = "PICKUP"
    ticks: int = 0


def point(position):
    return {"lat": round(position[0], 7), "lng": round(position[1], 7)}


def random_position(rng, span=0.003):
    return tuple(value + rng.uniform(-span, span) for value in CENTER)


def sse_sample(base, order, stop, connected):
    """Separate bounded reader threads keep long streams out of the HTTP request pool."""
    statuses, positions, etas = set(), set(), set()
    count = 0
    reason = None
    started = time.monotonic()
    try:
        request = urllib.request.Request(base + f"/api/orders/{order.id}/track", headers={
            "Authorization": "Bearer " + order.customer["token"], "Accept": "text/event-stream"})
        with urllib.request.urlopen(request, timeout=16) as stream:
            if stream.headers.get_content_type() != "text/event-stream":
                raise ValueError("Unexpected SSE content type")
            for line in stream:
                if stop.is_set():
                    break
                if not line.startswith(b"data:"):
                    continue
                snapshot = json.loads(line[5:])
                if snapshot["order_id"] != order.id:
                    raise ValueError("SSE ownership mismatch")
                count += 1
                statuses.add(snapshot["status"])
                if snapshot["rider_location"] is not None:
                    if not snapshot["rider_id"] or snapshot["status"] not in ("READY", "PICKED_UP"):
                        raise ValueError("SSE assignment privacy violation")
                    location = snapshot["rider_location"]
                    positions.add((location["lat"], location["lng"]))
                if snapshot["eta_seconds"] is not None:
                    etas.add(snapshot["eta_seconds"])
                connected.set()
                if snapshot["status"] == "DELIVERED":
                    if snapshot["rider_id"] is not None or snapshot["rider_location"] is not None or snapshot["eta_seconds"] != 0:
                        raise ValueError("Invalid terminal snapshot")
                    if stream.read().strip():
                        raise ValueError("Unexpected data after terminal snapshot")
                    break
    except (OSError, ValueError, KeyError, http.client.HTTPException) as problem:
        reason = type(problem).__name__
    finally:
        connected.set()
    passed = (reason is None and {"PLACED", "PICKED_UP", "DELIVERED"} <= statuses
              and len(positions) >= 2 and len(etas) >= 2)
    return {"order_id": order.id, "snapshots": count, "statuses": sorted(statuses),
            "distinct_locations": len(positions), "distinct_etas": len(etas),
            "duration_seconds": round(time.monotonic() - started, 3), "passed": passed, "error": reason}


class Simulation:
    def __init__(self, args):
        self.args = args
        self.api = Api(args.base_url, args.concurrency)
        self.rng = random.Random(args.seed)
        self.orders = []
        self.by_id = {}
        self.stop = asyncio.Event()
        self.sse_stop = threading.Event()
        self.sse_pool = concurrent.futures.ThreadPoolExecutor(max_workers=5)
        self.sse_tasks = []
        self.run_id = uuid.uuid4().hex
        self.directory = Path(args.report_dir) / args.run_name
        self.directory.mkdir(parents=True, exist_ok=True)
        self.counters = collections.Counter()
        self.arrivals = []
        self.create_acks = []
        self.dispatch_latencies = []
        self.violations = []
        self.withheld = None
        self.late_checked = False
        self.batching = os.getenv("SIM_BATCHING", "false").lower() == "true"

    async def initialize(self):
        _, actors = await self.api.call("actors", "/api/eval/actors", method="POST", retry=False, payload={
            "riders": self.args.riders, "customers": self.args.orders,
            "restaurants": min(10, self.args.orders), "near": point(CENTER), "rider_capacity": self.args.capacity})
        self.riders = actors["riders"]
        if len(self.riders) != self.args.riders or len(actors["customers"]) != self.args.orders:
            raise ValueError("Actor counts differ from workload")
        for i, customer in enumerate(actors["customers"]):
            self.orders.append(Order(i, customer, actors["restaurants"][i % len(actors["restaurants"])],
                                     f"sim-{self.run_id}-{i}", f"sim-payment-{self.run_id}-{i}",
                                     random_position(self.rng), random_position(self.rng)))
            if self.args.profile == "batch":
                self.orders[-1].pickup = (CENTER[0], CENTER[1] + i * .0003)
                self.orders[-1].dropoff = (CENTER[0] + .003, CENTER[1] + i * .001)
            if self.args.profile == "surge":
                self.orders[-1].pickup = CENTER
                self.orders[-1].dropoff = (CENTER[0] + .003, CENTER[1] + i * .0002)
        write_json(self.directory / "manifest.json", {
            "run_id": self.run_id, "profile": self.args.profile,
            "riders": [{"id": r["id"], "capacity": r["capacity"]} for r in self.riders],
            "orders": [{"customer_id": o.customer["id"], "key": o.key, "event_id": o.event} for o in self.orders]})
        self.positions = [random_position(self.rng) for _ in self.riders]
        if self.args.profile == "surge":
            # One nearby rider, one about 6 km away, both with two slots.
            self.positions = [CENTER, (CENTER[0], CENTER[1] + .06)]
        await asyncio.gather(*(self.ping(r, self.positions[i]) for i, r in enumerate(self.riders)))
        if os.getenv("SIM_RATE_LIMIT_PROBE", "false").lower() == "true":
            await self.probe_rate_limit()

    async def probe_rate_limit(self):
        rider = self.riders[0]
        path = f"/api/riders/{rider['id']}/location"
        for _ in range(8):
            status, reply = await self.api.call("rate_limit_probe", path, method="POST",
                                                token=rider["token"], payload=point(self.positions[0]),
                                                expect=(200, 429), retry=False)
            if status == 429:
                if reply["status"] != 429 or not reply.get("correlationId"):
                    raise ValueError("Unexpected rate limit response format")
                self.counters["expected_rate_limits"] += 1
                await asyncio.sleep(2)
                await self.ping(rider, self.positions[0])
                self.counters["rate_limit_recoveries"] += 1
                return
        raise ValueError("Rate limit probe did not receive HTTP 429")

    async def ping(self, rider, position):
        _, reply = await self.api.call("location", f"/api/riders/{rider['id']}/location", method="POST",
                                       token=rider["token"], payload=point(position))
        if reply["status"] != "accepted":
            raise ValueError("Untimestamped location was not accepted")
        self.counters["location_pings_accepted"] += 1

    async def transition(self, order, status, actor):
        path = f"/api/orders/{order.id}/status"
        try:
            _, reply = await self.api.call("status_" + status, path, method="POST", token=actor["token"],
                                           payload={"status": status}, retry=False)
        except ApiError as error:
            if error.status not in (0, 409, 429, 500, 502, 503, 504):
                raise
            _, reply = await self.api.call("reconcile", f"/api/orders/{order.id}", token=order.customer["token"])
            if reply["status"] != status:
                self.api.retries["status_" + status] += 1
                _, reply = await self.api.call("status_" + status, path, method="POST", token=actor["token"],
                                               payload={"status": status}, retry=False)
        if reply["status"] != status:
            raise ValueError("Status transition mismatch")
        order.status = status

    async def create(self, order, start):
        try:
            self.arrivals.append(time.monotonic() - start)
            body = {"restaurant_id": order.restaurant["id"], "total": 500,
                    "pickup": point(order.pickup), "dropoff": point(order.dropoff)}
            headers = {"Idempotency-Key": order.key}
            _, reply = await self.api.call("create", "/api/orders", method="POST", token=order.customer["token"],
                                           payload=body, headers=headers, expect=(201,))
            order.id, order.status = reply["id"], reply["status"]
            self.by_id[order.id] = order
            self.create_acks.append(time.monotonic() - start)
            if order.status != "PLACED":
                raise ValueError("Unexpected creation status")
            if order.index % 10 == 0:
                self.counters["duplicate_order_requests"] += 1
                _, duplicate = await self.api.call("create_replay", "/api/orders", method="POST",
                                                   token=order.customer["token"], payload=body, headers=headers, expect=(201,))
                if duplicate != reply:
                    self.violations.append("Idempotent creation response differs")
            if order.index in self.sample_indices:
                connected = threading.Event()
                task = asyncio.get_running_loop().run_in_executor(
                    self.sse_pool, sse_sample, self.api.base, order, self.sse_stop, connected)
                self.sse_tasks.append(task)
                # Ensure the initial PLACED snapshot arrives before changing state.
                deadline = time.monotonic() + 8
                while not connected.is_set() and time.monotonic() < deadline:
                    await asyncio.sleep(0.05)
            raw = json.dumps({"id": order.event, "type": "payment.succeeded",
                              "data": {"order_id": order.id, "amount": 500}}, separators=(",", ":")).encode()
            await self.payment(raw, False)
            order.paid = True
            if order.index % 10 == 0:
                self.counters["duplicate_webhook_requests"] += 1
                await self.payment(raw, True)
            await self.transition(order, "ACCEPTED", order.restaurant)
            order.ready_started = time.monotonic()
            await self.transition(order, "READY", order.restaurant)
        except (ApiError, ValueError, KeyError) as problem:
            order.failure = str(problem) if isinstance(problem, ApiError) else type(problem).__name__
            self.counters["order_workflow_failures"] += 1

    async def payment(self, raw, replay):
        timestamp = str(int(time.time()))
        digest = hmac.new(os.environ["PAYMENT_WEBHOOK_SECRET"].encode(), timestamp.encode() + b"." + raw,
                          hashlib.sha256).hexdigest()
        _, reply = await self.api.call("payment_replay" if replay else "payment", "/api/payments/webhook",
                                       method="POST", raw=raw, headers={"X-Signature": f"t={timestamp},v1={digest}"})
        if reply["status"] not in (("duplicate",) if replay else ("applied", "duplicate")):
            raise ValueError("Unexpected payment acknowledgement")

    async def accept_offer(self, rider, offer, work):
        order = self.by_id.get(offer["order_id"])
        if not order:
            self.violations.append("Offer references an order outside this workload")
            return
        if self.args.profile == "edge" and order.index == 0:
            if self.withheld is None:
                self.withheld = (rider, offer, time.monotonic())
                self.counters["withheld_offers"] += 1
            if offer["offer_id"] == self.withheld[1]["offer_id"]:
                return
        path = f"/api/riders/{rider['id']}/offers/{offer['offer_id']}/accept"
        status, reply = await self.api.call("offer_accept", path, method="POST", token=rider["token"], expect=(200, 409))
        if status == 409:
            self.counters["offer_conflicts"] += 1
            return
        if reply != offer:
            self.violations.append("Offer acceptance identity differs")
        if order.assigned is not None:
            if order.assigned != rider["id"]:
                self.violations.append("Order acknowledged by two riders")
            return
        order.assigned = rider["id"]
        work.append(Work(order))
        self.dispatch_latencies.append((time.monotonic() - order.ready_started) * 1000)
        self.counters["offers_accepted"] += 1
        if len(work) > rider["capacity"]:
            self.violations.append("Rider acknowledged above capacity")
        if order.index % 10 == 0:
            self.counters["duplicate_offer_requests"] += 1
            _, duplicate = await self.api.call("offer_replay", path, method="POST", token=rider["token"])
            if duplicate != reply:
                self.violations.append("Idempotent offer response differs")

    async def next_stop(self, rider, work):
        _, route = await self.api.call("route", f"/api/riders/{rider['id']}/route", token=rider["token"])
        stops = route["stops"]
        if len(stops) != sum(2 if w.phase == "PICKUP" else 1 for w in work):
            raise ValueError("Route does not match assignments")
        if len(stops) == 4 and len({s["order_id"] for s in stops}) == 2:
            self.counters["shared_route_reads"] += 1
        stop = stops[0]
        current = next((w for w in work if w.order.id == stop["order_id"]), None)
        if current is None or current.phase != stop["type"]:
            raise ValueError("Invalid route sequence")
        target = current.order.pickup if current.phase == "PICKUP" else current.order.dropoff
        if point(target) != point((stop["lat"], stop["lng"])):
            raise ValueError("Unexpected stop coordinates")
        return current

    async def rider_loop(self, index, rider, start):
        rng = random.Random(self.args.seed + index + 1000)
        position = self.positions[index]
        work = collections.deque()
        next_ping = start + 5 + (index / len(self.riders))
        next_poll = start + index / len(self.riders)
        inbox = f"/api/riders/{rider['id']}/offers"
        ticks_per_leg = 1 if self.args.profile == "edge" else 2
        while not self.stop.is_set():
            now = time.monotonic()
            try:
                if now >= next_ping:
                    current = work[0] if work else None
                    if current and (self.args.profile == "batch" or
                                    (self.args.profile == "evaluation" and len(work) == 2 and self.batching)):
                        current = await self.next_stop(rider, work)
                    if current:
                        target = current.order.pickup if current.phase == "PICKUP" else current.order.dropoff
                        fraction = 1 / max(1, ticks_per_leg - current.ticks)
                        position = tuple(a + (b - a) * fraction for a, b in zip(position, target))
                    else:
                        # Keep the remote rider in its local area until it actually takes a job.
                        anchor = (position if self.args.profile == "surge" else CENTER)
                        position = tuple(max(c - .004, min(c + .004, a + rng.uniform(-.0004, .0004)))
                                         for a, c in zip(position, anchor))
                    await self.ping(rider, position)
                    next_ping += 5
                    if next_ping < time.monotonic():
                        next_ping = time.monotonic() + 5
                        self.counters["missed_ping_intervals"] += 1
                    if current:
                        current.ticks += 1
                        if current.ticks >= ticks_per_leg:
                            if current.phase == "PICKUP":
                                await self.transition(current.order, "PICKED_UP", rider)
                                current.phase, current.ticks = "DELIVERY", 0
                            else:
                                await self.transition(current.order, "DELIVERED", rider)
                                work.remove(current)
                if now >= next_poll:
                    _, pending = await self.api.call("offer_inbox", inbox, token=rider["token"])
                    for offer in pending["offers"]:
                        await self.accept_offer(rider, offer, work)
                    if (self.withheld and not self.late_checked and self.withheld[0]["id"] == rider["id"]
                            and all(o["offer_id"] != self.withheld[1]["offer_id"] for o in pending["offers"])):
                        self.late_checked = True
                        path = inbox + "/" + self.withheld[1]["offer_id"] + "/accept"
                        code, _ = await self.api.call("late_accept", path, method="POST", token=rider["token"], expect=(409,))
                        self.counters["late_accept_rejections"] += int(code == 409)
                    next_poll += 1
                    if next_poll < time.monotonic():
                        next_poll = time.monotonic() + 1
            except (ApiError, ValueError, KeyError) as problem:
                self.counters["rider_workflow_errors"] += 1
                if not isinstance(problem, ApiError):
                    self.violations.append(type(problem).__name__ + " in rider workflow")
                next_poll = time.monotonic() + 1
                next_ping = max(next_ping, time.monotonic() + .2)
            await asyncio.sleep(max(.01, min(next_ping, next_poll) - time.monotonic()))

    async def run(self):
        await self.initialize()
        self.sample_indices = set(range(0, len(self.orders), max(1, math.ceil(len(self.orders) / 5))))
        start = time.monotonic()
        riders = [asyncio.create_task(self.rider_loop(i, rider, start)) for i, rider in enumerate(self.riders)]
        arrivals = []
        try:
            for order in self.orders:
                due = start + order.index * self.args.duration / self.args.orders
                await asyncio.sleep(max(0, due - time.monotonic()))
                arrivals.append(asyncio.create_task(self.create(order, start)))
            await asyncio.gather(*arrivals)
            await asyncio.sleep(max(0, start + self.args.duration - time.monotonic()))
            while time.monotonic() < start + self.args.duration + self.args.drain:
                if all(order.status == "DELIVERED" or order.failure for order in self.orders):
                    break
                await asyncio.sleep(.25)
        finally:
            self.stop.set()
            await asyncio.gather(*riders)
        elapsed = time.monotonic() - start
        if self.sse_tasks:
            await asyncio.wait(self.sse_tasks, timeout=8)
        self.sse_stop.set()
        sse = await asyncio.gather(*self.sse_tasks)
        self.api.pool.shutdown(wait=True)
        self.sse_pool.shutdown(wait=True)
        report = {
            "profile": self.args.profile, "batching": self.batching, "run_id": self.run_id, "seed": self.args.seed,
            "requested_orders": self.args.orders, "riders": self.args.riders, "capacity": self.args.capacity,
            "arrival_window_seconds": self.args.duration, "last_arrival_seconds": round(max(self.arrivals), 3),
            "last_create_http_start_seconds": round(max(self.api.starts["create"], default=start) - start, 3),
            "last_create_ack_seconds": round(max(self.create_acks, default=0), 3),
            "total_seconds": round(elapsed, 3), "drain_seconds": round(max(0, elapsed - self.args.duration), 3),
            "created": len(self.by_id), "paid": sum(o.paid for o in self.orders),
            "assigned": sum(o.assigned is not None for o in self.orders),
            "delivered": sum(o.status == "DELIVERED" for o in self.orders),
            "waiting": sum(o.id is not None and o.status != "DELIVERED" for o in self.orders),
            "failed_workflows": sum(o.failure is not None for o in self.orders),
            "status_counts": collections.Counter(o.status for o in self.orders),
            "counters": self.counters, "http_responses": self.api.responses, "http_errors": self.api.errors,
            "http_retries": self.api.retries,
            "http_latency_ms": percentiles([ms for values in self.api.latencies.values() for ms in values]),
            "http_by_route_ms": {route: percentiles(values) for route, values in self.api.latencies.items()},
            "client_ready_request_to_accept_ms": percentiles(self.dispatch_latencies),
            "sse": sse, "client_invariant_violations": self.violations,
        }
        write_json(self.directory / "simulator.json", report)
        print(json.dumps({k: report[k] for k in ("profile", "requested_orders", "riders", "created", "paid",
              "assigned", "delivered", "waiting", "failed_workflows", "arrival_window_seconds",
              "last_arrival_seconds", "last_create_http_start_seconds", "last_create_ack_seconds", "drain_seconds", "counters", "http_latency_ms",
              "http_errors", "http_retries", "client_invariant_violations")}, indent=2), flush=True)
        return (not self.violations and report["delivered"] == self.args.orders
                and not any(key.endswith(":429") for key in self.api.errors)
                and report["failed_workflows"] == 0 and all(item["passed"] for item in sse)
                and report["last_create_http_start_seconds"] <= self.args.duration
                and (self.args.profile != "batch" or self.counters["shared_route_reads"] > 0)
                and (self.args.profile != "edge" or self.counters["late_accept_rejections"] == 1))


if __name__ == "__main__":
    raise SystemExit(0 if asyncio.run(Simulation(parse_args()).run()) else 1)
