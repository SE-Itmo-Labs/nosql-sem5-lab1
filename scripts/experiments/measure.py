import csv
import random
import socket
import statistics
import sys
import time
import uuid
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timedelta, timezone
from math import ceil
from runpy import run_path

run_path("/opt/cassandra/bin/cqlsh.py")

from cassandra import ConsistencyLevel
from cassandra.cluster import EXEC_PROFILE_DEFAULT, Cluster, ExecutionProfile
from cassandra.concurrent import execute_concurrent_with_args
from cassandra.policies import FallthroughRetryPolicy, WhiteListRoundRobinPolicy

KEYSPACE = "lab3_experiments"
BUCKET_SIZE = 100_000
PAYLOAD = "x" * 128
START = datetime.now(timezone.utc).replace(hour=0, minute=0, second=0, microsecond=0)
SEED_ID = uuid.UUID(int=0)
LEVELS = ("ONE", "QUORUM", "ALL")
INSERT_EVENT = "(kind, day, bucket, occurred_at, event_id, payload) VALUES (?, ?, ?, ?, ?, ?)"
FIELDS = ("scenario", "operation", "consistency", "workers", "run", "requests", "ok", "errors",
          "ops_per_second", "mean_ms", "p95_ms", "error_types")


def prepare(session, cql, level="QUORUM"):
    statement = session.prepare(cql)
    statement.consistency_level = getattr(ConsistencyLevel, level)
    return statement


def setup(session):
    session.execute(f"""CREATE KEYSPACE IF NOT EXISTS {KEYSPACE}
        WITH replication = {{'class': 'NetworkTopologyStrategy', 'datacenter1': 3}}""")
    session.set_keyspace(KEYSPACE)
    session.execute("CREATE TABLE IF NOT EXISTS probe (id uuid PRIMARY KEY, payload text)")
    for table in ("boundary_events", "load_events"):
        session.execute(f"""CREATE TABLE IF NOT EXISTS {table} (
            kind text, day date, bucket bigint, occurred_at timestamp, event_id uuid, payload text,
            PRIMARY KEY ((kind, day, bucket), occurred_at, event_id)
        ) WITH CLUSTERING ORDER BY (occurred_at DESC, event_id ASC)""")
    session.execute(prepare(session, "INSERT INTO probe (id, payload) VALUES (?, ?)", "ALL"),
                    (SEED_ID, PAYLOAD))


def measure(session, writer, scenario, operation, level, workers, run, statement, params, warmup=5):
    def request(args):
        started = time.perf_counter()
        try:
            list(session.execute(statement, args))
        except Exception as error:
            return None, type(error).__name__
        return (time.perf_counter() - started) * 1000, None

    with ThreadPoolExecutor(max_workers=workers) as pool:
        list(pool.map(request, params[:warmup]))
        started = time.perf_counter()
        results = list(pool.map(request, params))
        elapsed = time.perf_counter() - started
    latencies = sorted(ms for ms, error in results if error is None)
    errors = sorted({error for _, error in results if error is not None})
    ok = len(latencies)
    mean = f"{statistics.mean(latencies):.3f}" if ok else ""
    p95 = f"{latencies[ceil(ok * 0.95) - 1]:.3f}" if ok else ""
    writer.writerow([scenario, operation, level, workers, run, len(params), ok, len(params) - ok,
                     f"{ok / elapsed:.2f}", mean, p95, "|".join(errors)])
    sys.stdout.flush()


def consistency(session, nodes, count):
    writer = csv.writer(sys.stdout)
    writer.writerow(FIELDS)
    for level in LEVELS:
        insert = prepare(session, "INSERT INTO probe (id, payload) VALUES (?, ?)", level)
        select = prepare(session, "SELECT payload FROM probe WHERE id = ?", level)
        measure(session, writer, nodes, "write", level, 1, 1, insert,
                [(uuid.uuid4(), PAYLOAD) for _ in range(count)])
        measure(session, writer, nodes, "read", level, 1, 1, select, [(SEED_ID,)] * count)


def event(kind, bucket, index, event_id=None):
    return kind, START.date(), bucket, START + timedelta(milliseconds=index), event_id or uuid.uuid4(), PAYLOAD


def boundary(session):
    insert = prepare(session, "INSERT INTO boundary_events " + INSERT_EVENT)
    for start in range(0, BUCKET_SIZE + 1, 1000):
        rows = [event("notification_read", i // BUCKET_SIZE, i, uuid.UUID(int=i + 1))
                for i in range(start, min(start + 1000, BUCKET_SIZE + 1))]
        execute_concurrent_with_args(session, insert, rows, concurrency=24)

    select = prepare(session, "SELECT event_id FROM boundary_events WHERE kind = ? AND day = ? AND bucket = ?")
    for bucket in (0, 1):
        count = sum(1 for _ in session.execute(select, ("notification_read", START.date(), bucket)))
        print(f"День {START.date()}, бакет {bucket}: {count} строк")


def keys_for(scenario, count):
    keys = [f"event_{index:03d}" for index in range(100)]
    if scenario == "uniform":
        chosen = [keys[index % len(keys)] for index in range(count)]
    else:
        hot_count = count * 9 // 10
        chosen = [keys[0]] * hot_count + [keys[1 + index % 20] for index in range(count - hot_count)]
    random.Random(976).shuffle(chosen)
    return chosen


def seed_load(session):
    insert = prepare(session, "INSERT INTO load_events " + INSERT_EVENT)
    rows = [event(key, 0, index, uuid.UUID(int=index + 1))
            for key in keys_for("uniform", 100) for index in range(32)]
    execute_concurrent_with_args(session, insert, rows, concurrency=24)


def load(session, count):
    writer = csv.writer(sys.stdout)
    writer.writerow(FIELDS)
    insert = prepare(session, "INSERT INTO load_events " + INSERT_EVENT)
    select = prepare(session, "SELECT payload FROM load_events WHERE kind = ? AND day = ? AND bucket = ? LIMIT 10")
    for operation, statement in (("read", select), ("write", insert)):
        for workers in (1, 16):
            for run in range(1, 4):
                scenarios = ("uniform", "hot") if run % 2 else ("hot", "uniform")
                for scenario in scenarios:
                    keys = keys_for(scenario, count)
                    if operation == "read":
                        params = [(key, START.date(), 0) for key in keys]
                    else:
                        start = 32 + (workers * 6 + run * 2 + (scenario == "hot")) * count
                        params = [event(key, 0, index, uuid.UUID(int=index + 1))
                                  for index, key in enumerate(keys, start)]
                    measure(session, writer, scenario, operation, "QUORUM", workers, run, statement, params, warmup=20)


def sample(session, scenario):
    select = prepare(session, "SELECT payload FROM load_events WHERE kind = ? AND day = ? AND bucket = ? LIMIT 10")
    params = [(key, START.date(), 0) for key in keys_for(scenario, 200)]
    for _ in range(8):
        started = time.monotonic()
        execute_concurrent_with_args(session, select, params, concurrency=16)
        time.sleep(max(0, 1 - (time.monotonic() - started)))


mode, *args = sys.argv[1:]
host = socket.gethostbyname("cassandra-3")
profile = ExecutionProfile(load_balancing_policy=WhiteListRoundRobinPolicy([host]),
                           retry_policy=FallthroughRetryPolicy(), request_timeout=8)
with Cluster([host], execution_profiles={EXEC_PROFILE_DEFAULT: profile}) as cluster:
    session = cluster.connect()
    if mode == "setup":
        setup(session)
    else:
        session.set_keyspace(KEYSPACE)
        if mode == "consistency":
            consistency(session, args[0], int(args[1]))
        elif mode == "boundary":
            boundary(session)
        elif mode == "seed":
            seed_load(session)
        elif mode == "load":
            load(session, int(args[0]))
        elif mode == "sample":
            sample(session, args[0])
