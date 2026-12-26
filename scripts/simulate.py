#!/usr/bin/env python3
"""
Accio Delivery Load & Mobility Simulator (G2)

Simulates 200 orders and 100 moving riders (configurable via CLI flags) using
only Python standard library modules — no pip installs required.

Example:
    python scripts/simulate.py
    python scripts/simulate.py --base-url http://localhost:8080 --orders 200 --riders 100
"""

import argparse
import concurrent.futures
import hashlib
import hmac
import json
import math
import random
import threading
import time
import urllib.error
import urllib.request
import uuid
from dataclasses import dataclass, field
from typing import Dict, List, Optional, Tuple


@dataclass
class Stats:
    lock: threading.Lock = field(default_factory=threading.Lock)
    orders_created: int = 0
    orders_failed: int = 0
    idempotency_replays_ok: int = 0
    webhooks_ok: int = 0
    orders_ready: int = 0
    offers_accepted: int = 0
    offer_conflicts: int = 0
    orders_picked_up: int = 0
    orders_delivered: int = 0
    location_pings: int = 0
    rate_limited_429: int = 0
    errors: int = 0
    order_latencies_ms: List[float] = field(default_factory=list)
    webhook_latencies_ms: List[float] = field(default_factory=list)
    accept_latencies_ms: List[float] = field(default_factory=list)
    order_assignments: Dict[str, str] = field(default_factory=dict)
    double_assignments: int = 0
    max_rider_load: int = 0
    rider_loads: Dict[str, int] = field(default_factory=dict)

    def inc(self, attr: str, delta: int = 1):
        with self.lock:
            setattr(self, attr, getattr(self, attr) + delta)

    def add_latency(self, bucket: str, ms: float):
        with self.lock:
            getattr(self, bucket).append(ms)

    def record_assignment(self, order_id: str, rider_id: str, reported_load: int):
        with self.lock:
            prev = self.order_assignments.get(order_id)
            if prev is not None and prev != rider_id:
                self.double_assignments += 1
            self.order_assignments[order_id] = rider_id
            self.rider_loads[rider_id] = max(self.rider_loads.get(rider_id, 0), reported_load)
            if reported_load > self.max_rider_load:
                self.max_rider_load = reported_load


def http_json(
    method: str,
    url: str,
    body: Optional[dict] = None,
    raw_body: Optional[bytes] = None,
    headers: Optional[Dict[str, str]] = None,
    timeout: float = 15.0,
) -> Tuple[int, Optional[dict], float]:
    req_headers = {"Accept": "application/json"}
    if headers:
        req_headers.update(headers)
    data = None
    if raw_body is not None:
        data = raw_body
        req_headers.setdefault("Content-Type", "application/json")
    elif body is not None:
        data = json.dumps(body).encode("utf-8")
        req_headers.setdefault("Content-Type", "application/json")

    req = urllib.request.Request(url, data=data, headers=req_headers, method=method)
    t0 = time.perf_counter()
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            elapsed = (time.perf_counter() - t0) * 1000.0
            payload = resp.read()
            return resp.status, (json.loads(payload.decode("utf-8")) if payload else None), elapsed
    except urllib.error.HTTPError as e:
        elapsed = (time.perf_counter() - t0) * 1000.0
        payload = e.read()
        parsed = None
        if payload:
            try:
                parsed = json.loads(payload.decode("utf-8"))
            except ValueError:
                parsed = {"raw": payload.decode("utf-8", errors="ignore")}
        return e.code, parsed, elapsed
    except Exception:
        elapsed = (time.perf_counter() - t0) * 1000.0
        return 0, None, elapsed


def sign_webhook(secret: str, raw_body: bytes) -> str:
    ts = str(int(time.time()))
    signed = f"{ts}.".encode("utf-8") + raw_body
    digest = hmac.new(secret.encode("utf-8"), signed, hashlib.sha256).hexdigest()
    return f"t={ts},v1={digest}"


def step_toward(lat: float, lng: float, target_lat: float, target_lng: float, step: float = 0.004) -> Tuple[float, float]:
    dlat = target_lat - lat
    dlng = target_lng - lng
    dist = math.hypot(dlat, dlng)
    if dist <= step or dist == 0.0:
        return target_lat, target_lng
    ratio = step / dist
    return lat + dlat * ratio, lng + dlng * ratio


def percentile(values: List[float], p: float) -> float:
    if not values:
        return 0.0
    s = sorted(values)
    idx = min(len(s) - 1, max(0, int(math.ceil((p / 100.0) * len(s))) - 1))
    return s[idx]


def main():
    parser = argparse.ArgumentParser(description="Accio Delivery 200-order / 100-rider simulator")
    parser.add_argument("--base-url", default="http://localhost:8080", help="API base URL")
    parser.add_argument("--webhook-secret", default="whsec_aiopen_r2_test", help="HMAC webhook secret")
    parser.add_argument("--orders", type=int, default=200, help="Total orders to simulate")
    parser.add_argument("--riders", type=int, default=100, help="Total moving riders to simulate")
    parser.add_argument("--restaurants", type=int, default=10, help="Number of restaurants")
    parser.add_argument("--customers", type=int, default=50, help="Number of customers")
    parser.add_argument("--rider-capacity", type=int, default=2, help="Max concurrent orders per rider")
    parser.add_argument("--center-lat", type=float, default=28.6139, help="City center latitude")
    parser.add_argument("--center-lng", type=float, default=77.2090, help="City center longitude")
    parser.add_argument("--concurrency", type=int, default=20, help="Order creation worker threads")
    parser.add_argument("--max-runtime-sec", type=int, default=120, help="Max seconds to wait for deliveries")
    args = parser.parse_args()

    base = args.base_url.rstrip("/")
    stats = Stats()
    rng = random.Random(42)
    stop_event = threading.Event()
    t_start = time.perf_counter()

    print(f"[sim] Provisioning actors: {args.riders} riders, {args.restaurants} restaurants, {args.customers} customers ...")
    # Eval endpoint caps each batch at 100 actors per type
    riders, restaurants, customers = [], [], []
    rem_r, rem_rest, rem_c = args.riders, args.restaurants, args.customers
    while rem_r > 0 or rem_rest > 0 or rem_c > 0:
        batch = {
            "riders": min(100, rem_r),
            "restaurants": min(100, rem_rest),
            "customers": min(100, rem_c),
            "near": {"lat": args.center_lat, "lng": args.center_lng},
            "rider_capacity": args.rider_capacity,
        }
        status, data, _ = http_json("POST", f"{base}/api/eval/actors", body=batch)
        if status != 200 or not data:
            raise RuntimeError(f"Failed to provision actors (HTTP {status}): {data}")
        riders.extend(data["riders"])
        restaurants.extend(data["restaurants"])
        customers.extend(data["customers"])
        rem_r -= batch["riders"]
        rem_rest -= batch["restaurants"]
        rem_c -= batch["customers"]

    # Map restaurants -> tokens & approximate coordinates (matches EvalService jitter)
    rest_tokens = {r["id"]: r["token"] for r in restaurants}
    rest_coords = {
        r["id"]: (args.center_lat + (i % 10) * 0.0003, args.center_lng + (i % 10) * 0.0003)
        for i, r in enumerate(restaurants)
    }

    # Active order tracker for rider simulation
    order_meta_lock = threading.Lock()
    order_meta: Dict[str, dict] = {}
    delivered_event = threading.Event()

    # Shared rider state
    rider_states = [
        {
            "id": r["id"],
            "token": r["token"],
            "capacity": r["capacity"],
            "lat": args.center_lat + rng.uniform(-0.025, 0.025),
            "lng": args.center_lng + rng.uniform(-0.025, 0.025),
            "active_orders": [],
        }
        for r in riders
    ]

    def ping_rider(rs: dict):
        status, _, _ = http_json(
            "POST",
            f"{base}/api/riders/{rs['id']}/location",
            body={"lat": round(rs["lat"], 6), "lng": round(rs["lng"], 6)},
            headers={"Authorization": f"Bearer {rs['token']}"},
            timeout=10.0,
        )
        if status == 200:
            stats.inc("location_pings")
        elif status == 429:
            stats.inc("rate_limited_429")

    # Initial GPS pings so all riders come online in Redis GEO
    print(f"[sim] Bringing {len(rider_states)} riders online with initial GPS pings ...")
    with concurrent.futures.ThreadPoolExecutor(max_workers=25) as pool:
        list(pool.map(ping_rider, rider_states))

    # Start rider movement + offer polling thread pool
    def rider_loop(rs: dict):
        auth = {"Authorization": f"Bearer {rs['token']}"}
        while not stop_event.is_set():
            # 1. Move toward current target (or cruise randomly)
            if rs["active_orders"]:
                head = rs["active_orders"][0]
                if head["phase"] == "TO_PICKUP":
                    tlat, tlng = head["pickup_lat"], head["pickup_lng"]
                else:
                    tlat, tlng = head["dropoff_lat"], head["dropoff_lng"]
                rs["lat"], rs["lng"] = step_toward(rs["lat"], rs["lng"], tlat, tlng, step=0.008)
            else:
                rs["lat"] += rng.uniform(-0.001, 0.001)
                rs["lng"] += rng.uniform(-0.001, 0.001)

            ping_rider(rs)

            # 2. Progress active orders
            remaining = []
            for ao in rs["active_orders"]:
                oid = ao["order_id"]
                if ao["phase"] == "TO_PICKUP":
                    dist = math.hypot(rs["lat"] - ao["pickup_lat"], rs["lng"] - ao["pickup_lng"])
                    if dist < 0.006:
                        st, _, _ = http_json("POST", f"{base}/api/orders/{oid}/status", body={"status": "PICKED_UP"}, headers=auth)
                        if st == 200:
                            ao["phase"] = "TO_DROPOFF"
                            stats.inc("orders_picked_up")
                        elif st == 429:
                            stats.inc("rate_limited_429")
                    remaining.append(ao)
                else:
                    dist = math.hypot(rs["lat"] - ao["dropoff_lat"], rs["lng"] - ao["dropoff_lng"])
                    if dist < 0.006:
                        st, _, _ = http_json("POST", f"{base}/api/orders/{oid}/status", body={"status": "DELIVERED"}, headers=auth)
                        if st == 200:
                            stats.inc("orders_delivered")
                            if stats.orders_delivered >= stats.orders_created and stats.orders_created > 0:
                                delivered_event.set()
                        elif st == 429:
                            stats.inc("rate_limited_429")
                            remaining.append(ao)
                        else:
                            remaining.append(ao)
                    else:
                        remaining.append(ao)
            rs["active_orders"] = remaining

            # 3. Poll & accept pending offers
            if len(rs["active_orders"]) < rs["capacity"]:
                st, offers_data, _ = http_json("GET", f"{base}/api/riders/{rs['id']}/offers", headers=auth)
                if st == 200 and offers_data and offers_data.get("offers"):
                    for off in offers_data["offers"]:
                        off_id = off["offer_id"]
                        oid = off["order_id"]
                        acc_st, acc_data, acc_ms = http_json(
                            "POST",
                            f"{base}/api/riders/{rs['id']}/offers/{off_id}/accept",
                            headers=auth,
                        )
                        stats.add_latency("accept_latencies_ms", acc_ms)
                        if acc_st == 200 and acc_data:
                            stats.inc("offers_accepted")
                            stats.record_assignment(oid, rs["id"], acc_data.get("active_order_count", 1))
                            with order_meta_lock:
                                meta = order_meta.get(oid)
                            if meta:
                                rs["active_orders"].append({
                                    "order_id": oid,
                                    "phase": "TO_PICKUP",
                                    "pickup_lat": meta["pickup_lat"],
                                    "pickup_lng": meta["pickup_lng"],
                                    "dropoff_lat": meta["dropoff_lat"],
                                    "dropoff_lng": meta["dropoff_lng"],
                                })
                        elif acc_st == 409:
                            stats.inc("offer_conflicts")
                        elif acc_st == 429:
                            stats.inc("rate_limited_429")

            time.sleep(0.6)

    rider_threads = []
    for rs in rider_states:
        t = threading.Thread(target=rider_loop, args=(rs,), daemon=True)
        t.start()
        rider_threads.append(t)

    # Create orders -> webhook -> ACCEPTED -> READY
    print(f"[sim] Submitting {args.orders} orders (concurrency={args.concurrency}) ...")

    def run_order(idx: int):
        cust = customers[idx % len(customers)]
        rest = restaurants[idx % len(restaurants)]
        plat, plng = rest_coords[rest["id"]]
        dlat = plat + rng.uniform(-0.02, 0.02)
        dlng = plng + rng.uniform(-0.02, 0.02)
        idem_key = f"sim-{idx}-{uuid.uuid4().hex[:10]}"
        total = round(rng.uniform(120.0, 650.0), 2)
        order_body = {
            "restaurant_id": rest["id"],
            "items": [{"name": f"Sim Dish {idx % 12}", "quantity": 1, "unit_price": total}],
            "dropoff_lat": round(dlat, 6),
            "dropoff_lng": round(dlng, 6),
            "delivery_address": f"Sim Street {idx}",
        }
        cust_headers = {
            "Authorization": f"Bearer {cust['token']}",
            "Idempotency-Key": idem_key,
        }
        st, created, create_ms = http_json("POST", f"{base}/api/orders", body=order_body, headers=cust_headers)
        stats.add_latency("order_latencies_ms", create_ms)
        if st not in (200, 201) or not created:
            if st == 429:
                stats.inc("rate_limited_429")
            stats.inc("orders_failed")
            return

        oid = created["id"]
        stats.inc("orders_created")
        with order_meta_lock:
            order_meta[oid] = {
                "pickup_lat": plat,
                "pickup_lng": plng,
                "dropoff_lat": dlat,
                "dropoff_lng": dlng,
            }

        # Verify idempotency replay on 10% of orders
        if idx % 10 == 0:
            rep_st, rep_data, _ = http_json("POST", f"{base}/api/orders", body=order_body, headers=cust_headers)
            if rep_st == 200 and rep_data and rep_data.get("id") == oid:
                stats.inc("idempotency_replays_ok")

        # Signed payment webhook
        wh_payload = json.dumps({
            "id": f"evt_sim_{uuid.uuid4().hex}",
            "type": "payment.succeeded",
            "data": {"order_id": oid, "amount": created["total"]},
        }).encode("utf-8")
        sig = sign_webhook(args.webhook_secret, wh_payload)
        wh_st, _, wh_ms = http_json("POST", f"{base}/api/payments/webhook", raw_body=wh_payload, headers={"X-Signature": sig})
        stats.add_latency("webhook_latencies_ms", wh_ms)
        if wh_st == 200:
            stats.inc("webhooks_ok")
        elif wh_st == 429:
            stats.inc("rate_limited_429")
            return
        else:
            stats.inc("errors")
            return

        rest_auth = {"Authorization": f"Bearer {rest_tokens[rest['id']]}"}
        st_acc, _, _ = http_json("POST", f"{base}/api/orders/{oid}/status", body={"status": "ACCEPTED"}, headers=rest_auth)
        if st_acc != 200:
            stats.inc("errors")
            return
        st_rdy, _, _ = http_json("POST", f"{base}/api/orders/{oid}/status", body={"status": "READY"}, headers=rest_auth)
        if st_rdy == 200:
            stats.inc("orders_ready")
        else:
            stats.inc("errors")

    with concurrent.futures.ThreadPoolExecutor(max_workers=args.concurrency) as pool:
        list(pool.map(run_order, range(args.orders)))

    print(
        f"[sim] Submitted {stats.orders_created}/{args.orders} orders "
        f"({stats.orders_ready} READY, {stats.webhooks_ok} webhooks OK). Waiting for deliveries ..."
    )

    deadline = time.time() + args.max_runtime_sec
    last_log = 0.0
    while time.time() < deadline and stats.orders_delivered < stats.orders_created:
        now = time.time()
        if now - last_log >= 5.0:
            print(
                f"  progress: accepted={stats.offers_accepted} picked_up={stats.orders_picked_up} "
                f"delivered={stats.orders_delivered}/{stats.orders_created} pings={stats.location_pings} "
                f"429s={stats.rate_limited_429}"
            )
            last_log = now
        if delivered_event.wait(timeout=1.0):
            break

    stop_event.set()
    for t in rider_threads:
        t.join(timeout=1.0)

    total_sec = time.perf_counter() - t_start
    print("\n================ SIMULATION REPORT ================")
    print(f"Duration:               {total_sec:.2f} s")
    print(f"Orders created/failed:  {stats.orders_created} / {stats.orders_failed}")
    print(f"Idempotency replays OK: {stats.idempotency_replays_ok}")
    print(f"Webhooks processed:     {stats.webhooks_ok}")
    print(f"Orders READY:           {stats.orders_ready}")
    print(f"Offers accepted:        {stats.offers_accepted} (409 conflicts: {stats.offer_conflicts})")
    print(f"Orders picked up:       {stats.orders_picked_up}")
    print(f"Orders delivered:       {stats.orders_delivered}")
    print(f"Rider GPS pings sent:   {stats.location_pings}")
    print(f"Rate-limited (429):     {stats.rate_limited_429}")
    print(f"Double assignments:     {stats.double_assignments} (expected 0)")
    print(f"Max rider active load:  {stats.max_rider_load} (capacity limit: {args.rider_capacity})")
    print(
        f"Create order latency:   p50={percentile(stats.order_latencies_ms, 50):.1f}ms "
        f"p95={percentile(stats.order_latencies_ms, 95):.1f}ms p99={percentile(stats.order_latencies_ms, 99):.1f}ms"
    )
    print(
        f"Webhook latency:        p50={percentile(stats.webhook_latencies_ms, 50):.1f}ms "
        f"p95={percentile(stats.webhook_latencies_ms, 95):.1f}ms p99={percentile(stats.webhook_latencies_ms, 99):.1f}ms"
    )
    print(
        f"Offer accept latency:   p50={percentile(stats.accept_latencies_ms, 50):.1f}ms "
        f"p95={percentile(stats.accept_latencies_ms, 95):.1f}ms p99={percentile(stats.accept_latencies_ms, 99):.1f}ms"
    )
    print("===================================================")


if __name__ == "__main__":
    main()
