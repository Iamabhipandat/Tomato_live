#!/usr/bin/env python3
"""
Tomato Live Load Simulator (G2)
-------------------------------
Creates 200 orders and 100 moving riders against a running Tomato Live server,
signs payment webhooks with HMAC-SHA256, accepts offers concurrently, simulates
movement pings every few seconds, completes deliveries, and verifies:
  - Zero double assignments (no order assigned to two riders)
  - Zero capacity overflows (no rider holds more than capacity active orders)

Usage:
  python scripts/simulate.py --url http://localhost:8080 --orders 200 --riders 100
"""

import argparse
import concurrent.futures
import hashlib
import hmac
import json
import random
import threading
import time
import urllib.error
import urllib.request
import uuid
from collections import Counter


def http_json(method, url, body=None, headers=None, timeout=15):
    hdrs = {"Content-Type": "application/json"}
    if headers:
        hdrs.update(headers)
    data = body.encode("utf-8") if isinstance(body, str) else (json.dumps(body).encode("utf-8") if body is not None else None)
    req = urllib.request.Request(url, data=data, headers=hdrs, method=method)
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            raw = resp.read().decode("utf-8")
            return resp.status, (json.loads(raw) if raw else {})
    except urllib.error.HTTPError as exc:
        raw = exc.read().decode("utf-8")
        try:
            parsed = json.loads(raw)
        except Exception:
            parsed = {"raw": raw}
        return exc.code, parsed


def sign_webhook(secret, raw_body):
    ts = int(time.time())
    payload = f"{ts}.{raw_body}".encode("utf-8")
    sig = hmac.new(secret.encode("utf-8"), payload, hashlib.sha256).hexdigest()
    return f"t={ts},v1={sig}"


def main():
    parser = argparse.ArgumentParser(description="Tomato Live load simulator")
    parser.add_argument("--url", default="http://localhost:8080", help="Base URL of Tomato Live server")
    parser.add_argument("--orders", type=int, default=200, help="Number of orders to create")
    parser.add_argument("--riders", type=int, default=100, help="Number of moving riders")
    parser.add_argument("--restaurants", type=int, default=10, help="Number of restaurants")
    parser.add_argument("--customers", type=int, default=40, help="Number of customers")
    parser.add_argument("--capacity", type=int, default=2, help="Per-rider capacity")
    parser.add_argument("--webhook-secret", default="whsec_aiopen_r2_test", help="Payment webhook secret")
    args = parser.parse_args()

    base = args.url.rstrip("/")
    near = {"lat": 12.9716, "lng": 77.5946}

    print(f"[1/4] Bootstrapping {args.riders} riders, {args.restaurants} restaurants, {args.customers} customers...")
    status, actors = http_json("POST", f"{base}/api/eval/actors", {
        "riders": args.riders,
        "restaurants": args.restaurants,
        "customers": args.customers,
        "near": near,
        "rider_capacity": args.capacity,
    })
    if status != 200:
        raise SystemExit(f"Failed to bootstrap actors (HTTP {status}): {actors}. Is EVAL_ENABLED=true?")

    riders = actors["riders"]
    restaurants = actors["restaurants"]
    customers = actors["customers"]
    print(f"      Ready: {len(riders)} riders, {len(restaurants)} restaurants, {len(customers)} customers")

    stop_event = threading.Event()
    assigned_lock = threading.Lock()
    order_to_rider = {}
    rider_active = Counter()
    max_rider_load = Counter()
    delivered_count = 0
    double_assignments = 0
    capacity_violations = 0
    stats_lock = threading.Lock()

    def rider_loop(idx, rider):
        nonlocal delivered_count, double_assignments, capacity_violations
        rid = rider["id"]
        token = rider["token"]
        cap = rider["capacity"]
        auth = {"Authorization": f"Bearer {token}"}
        lat = near["lat"] + random.uniform(-0.015, 0.015)
        lng = near["lng"] + random.uniform(-0.015, 0.015)
        active_orders = []

        while not stop_event.is_set() or active_orders:
            # Move rider & send location ping
            lat += random.uniform(-0.0005, 0.0005)
            lng += random.uniform(-0.0005, 0.0005)
            http_json("POST", f"{base}/api/riders/{rid}/location", {"lat": lat, "lng": lng}, headers=auth)

            # Check active offers
            if len(active_orders) < cap and not stop_event.is_set():
                st, data = http_json("GET", f"{base}/api/riders/{rid}/offers", headers=auth)
                if st == 200:
                    for offer in data.get("offers", []):
                        oid = offer["offer_id"]
                        order_id = offer["order_id"]
                        ast, aresp = http_json("POST", f"{base}/api/riders/{rid}/offers/{oid}/accept", {}, headers=auth)
                        if ast == 200:
                            with assigned_lock:
                                if order_id in order_to_rider and order_to_rider[order_id] != rid:
                                    double_assignments += 1
                                order_to_rider[order_id] = rid
                                rider_active[rid] += 1
                                if rider_active[rid] > cap:
                                    capacity_violations += 1
                                if rider_active[rid] > max_rider_load[rid]:
                                    max_rider_load[rid] = rider_active[rid]
                            active_orders.append(order_id)
                            http_json("POST", f"{base}/api/orders/{order_id}/status", {"status": "PICKED_UP"}, headers=auth)

            # Progress deliveries
            if active_orders:
                order_id = active_orders.pop(0)
                dst, _ = http_json("POST", f"{base}/api/orders/{order_id}/status", {"status": "DELIVERED"}, headers=auth)
                if dst == 200:
                    with assigned_lock:
                        rider_active[rid] = max(0, rider_active[rid] - 1)
                    with stats_lock:
                        delivered_count += 1

            time.sleep(0.3)

    print(f"[2/4] Starting {len(riders)} moving rider threads...")
    rider_pool = concurrent.futures.ThreadPoolExecutor(max_workers=min(50, len(riders)))
    rider_futures = [rider_pool.submit(rider_loop, i, r) for i, r in enumerate(riders)]

    start = time.time()
    created_orders = []
    create_failures = 0

    def place_pay_ready(i):
        cust = customers[i % len(customers)]
        rest = restaurants[i % len(restaurants)]
        total = round(random.uniform(120.0, 650.0), 2)
        idem = f"sim-{uuid.uuid4()}"

        st, order = http_json("POST", f"{base}/api/orders", {
            "restaurantId": rest["id"],
            "total": total,
            "pickupLat": near["lat"] + random.uniform(-0.01, 0.01),
            "pickupLng": near["lng"] + random.uniform(-0.01, 0.01),
            "dropoffLat": near["lat"] + random.uniform(-0.02, 0.02),
            "dropoffLng": near["lng"] + random.uniform(-0.02, 0.02),
        }, headers={"Authorization": f"Bearer {cust['token']}", "Idempotency-Key": idem})
        if st not in (200, 201):
            return None

        order_id = order["id"]
        raw_webhook = json.dumps({
            "id": f"sim-evt-{uuid.uuid4()}",
            "type": "payment.succeeded",
            "data": {"order_id": order_id, "amount": float(order["total"])},
        })
        sig = sign_webhook(args.webhook_secret, raw_webhook)
        pst, _ = http_json("POST", f"{base}/api/payments/webhook", raw_webhook, headers={"X-Signature": sig})
        if pst != 200:
            return None

        rest_auth = {"Authorization": f"Bearer {rest['token']}"}
        http_json("POST", f"{base}/api/orders/{order_id}/status", {"status": "ACCEPTED"}, headers=rest_auth)
        http_json("POST", f"{base}/api/orders/{order_id}/status", {"status": "READY"}, headers=rest_auth)
        return order_id

    print(f"[3/4] Creating, paying, and marking READY {args.orders} orders...")
    with concurrent.futures.ThreadPoolExecutor(max_workers=16) as order_pool:
        for res in order_pool.map(place_pay_ready, range(args.orders)):
            if res:
                created_orders.append(res)
            else:
                create_failures += 1

    print(f"      Orders READY: {len(created_orders)} (failures: {create_failures})")
    print("[4/4] Waiting for riders to dispatch and deliver...")
    wait_deadline = time.time() + 120
    while time.time() < wait_deadline and delivered_count < len(created_orders):
        time.sleep(1)
        print(f"      assigned={len(order_to_rider)}/{len(created_orders)} delivered={delivered_count}/{len(created_orders)}")

    stop_event.set()
    rider_pool.shutdown(wait=False)
    elapsed = time.time() - start

    print("\n=== Simulation Summary ===")
    print(f"Elapsed time        : {elapsed:.2f}s")
    print(f"Orders created      : {len(created_orders)} / {args.orders}")
    print(f"Orders assigned     : {len(order_to_rider)}")
    print(f"Orders delivered    : {delivered_count}")
    print(f"Max load per rider  : {max(max_rider_load.values(), default=0)} (capacity={args.capacity})")
    print(f"Double assignments  : {double_assignments}")
    print(f"Capacity violations : {capacity_violations}")

    if double_assignments > 0 or capacity_violations > 0:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
