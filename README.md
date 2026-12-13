# URL Shortener (Bitly) — System Design, Built for Real

![Java](https://img.shields.io/badge/Java-26-orange)
![Spring Boot](https://img.shields.io/badge/Spring%20Boot-4.1-brightgreen)
![Cassandra](https://img.shields.io/badge/Cassandra-5.0-1287B1)
![Redis](https://img.shields.io/badge/Redis-7.4-red)
![Caffeine](https://img.shields.io/badge/Caffeine-L1%20cache-yellow)
![Kafka](https://img.shields.io/badge/Kafka-4.4%20KRaft-black)
![ClickHouse](https://img.shields.io/badge/ClickHouse-25.8-FFCC01)

A URL shortener sized for **10M new links and 1B redirects a day** (~116 creates/s, ~11.6K redirects/s on
average, p95 redirect < 50 ms). The classic interview design — unique short codes, a key-value store, multi-level
caching, cache invalidation, click analytics — is not just drawn here but **implemented, broken on purpose and
measured** against real Cassandra, Redis, Kafka and ClickHouse, with two app instances side by side.

The design follows `docs/reference/07_URL_Shortener_Detailed_Explanation.pdf`, one section per iteration.

---

## Highlights

- **Snowflake ids → Base62 codes** — the long URL is never compressed; a unique 64-bit id is written in Base62.
  Unique by construction: no lookup-before-insert, no retry loop.
- **Worker ids leased from Redis** with timestamp fencing — a pod waking up from a GC pause stops issuing ids
  instead of colliding with the new owner of its worker id.
- **Cassandra, query-first** — `urls` partitioned by `short_code`; `urls_by_user` for "my links";
  `IF NOT EXISTS` for custom aliases, `IF version = ?` for concurrent edits, `USING TTL` for expiry.
- **Three-level read path** — Caffeine (L1) → Redis (L2) → Cassandra, with request coalescing for hot keys,
  negative caching and a Redis circuit breaker. Redirects keep working with Redis down.
- **Versioned cache invalidation** — write-through "only if newer" in Redis (Lua) plus a Pub/Sub broadcast to every
  instance's L1; a slow reader can never put an old mapping back.
- **Click analytics off the request path** — redirect → in-memory buffer → Kafka → batch consumer (5K / 1 s) →
  ClickHouse. Kafka down: redirects still 302, clicks wait in the buffer.

---

## Architecture

```mermaid
flowchart LR
    U[Browser] -->|GET /code| R
    C[Client] -->|POST/PATCH/DELETE /api/v1/urls| A

    subgraph APP["App instances (N)"]
        direction TB
        R[Redirect] --> L1[(Caffeine L1)]
        A[URL API] --> ID[Snowflake + Base62]
        R --> BUF[Click buffer]
        CON[Batch consumer]
    end

    L1 -.miss.-> REDIS[(Redis L2)]
    REDIS -.miss.-> CAS[(Cassandra)]
    A --> CAS
    A -->|write-through + Pub/Sub| REDIS
    ID -->|worker-id lease| REDIS
    BUF --> K[[Kafka]]
    K --> CON
    CON -->|batch INSERT| CH[(ClickHouse)]
    A -->|stats| CH
```

| Path | Flow |
|---|---|
| Create | validate → Snowflake id → Base62 → Cassandra (`INSERT`, or `IF NOT EXISTS` for an alias) → 201 |
| Redirect | L1 → Redis → Cassandra → `302 Found` + `Location`; click event to the buffer |
| Change | Cassandra `IF version = ?` → Redis "set if newer" → own L1 evict → Pub/Sub to all instances |
| Analytics | buffer → Kafka (no key) → batch consumer → one ClickHouse INSERT per poll → offsets committed |

---

## API

The caller is identified by the `X-User-Id` header (a UUID) until real authentication exists.

| Method | Path | What |
|---|---|---|
| `POST` | `/api/v1/urls` | Create. Body: `longUrl`, optional `customAlias`, `expiresAt`. `201`, `Location` = short link; `409` alias taken |
| `GET` | `/{code}` | `302` to the long URL, `Cache-Control: no-store`; `404` unknown, deleted or expired |
| `GET` | `/api/v1/urls?limit=20&cursor=` | The caller's links, newest first (Cassandra paging state as cursor) |
| `PATCH` | `/api/v1/urls/{code}` | New target. Owner only (`403`); `409` if changed concurrently |
| `DELETE` | `/api/v1/urls/{code}` | Owner only; the link answers `404` at once on every instance |
| `GET` | `/api/v1/urls/{code}/stats?days=30&exact=false` | Clicks by day, country, device. Owner only |
| `GET` | `/actuator/metrics/url.clicks.{published,dropped,buffered}` | Analytics pipeline health |

```bash
curl -i -X POST localhost:8081/api/v1/urls -H 'Content-Type: application/json' \
     -H 'X-User-Id: 6f1c1a3e-0000-4000-8000-000000000001' \
     -d '{"longUrl":"https://example.com/article","customAlias":"spring-sale","expiresAt":"2027-01-01T00:00:00Z"}'

curl -i localhost:8081/spring-sale          # 302 Found, Location: https://example.com/article
```

---

## Design decisions

**Synchronous creation, no queue.** The caller needs the short link in the response; ~116 creates/s is far too
little to justify Kafka there (it would force polling or webhooks). The response is sent only after Cassandra
accepted the write. Kafka is used where it pays off: 11.6K clicks/s that the redirect must not wait for.

**Snowflake + Base62, not random codes.** Random codes collide (birthday paradox) and need check-and-retry.
`1 sign | 41 ms | 10 worker | 12 sequence` bits are unique as long as no two instances share a worker id.
Trade-off: today's codes are 10 characters (11 from ~2032); a range allocator would give 7.

**Worker id leases** (`SET key token NX PX 30000`, renewed every 10 s, Lua compare-on-token). Ids are issued only
while the lease is valid on the *monotonic* clock, and only with timestamps past the previous owner's bound stored
in Redis — so even a paused pod that wakes up cannot reuse the same id. `generated-code-lwt=true` adds
`IF NOT EXISTS` as a last line of defence (a Paxos round per create).

**Why Cassandra.** The access pattern is pure key-value (`short_code` → row), the data grows by billions of rows a
year, and redirects must survive node failures without failover — leaderless replication with tunable consistency
(`LOCAL_QUORUM`) fits. Custom aliases 10–11 Base62 characters long are reserved, so a generated code can never
overwrite one.

**302, not 301.** A 301 is cached by browsers and CDNs forever: later clicks never reach us (no analytics) and the
target could never change.

**Caching.** L1 absorbs hot keys (a viral link is answered from each instance's RAM); concurrent misses for one
code load it once; unknown codes are cached briefly (5 s / 30 s) so scanners do not reach Cassandra; no entry
outlives the link's `expiresAt`. Redis behind a circuit breaker: when it dies, redirects fall back to Cassandra in
milliseconds instead of waiting for timeouts, and Redis is excluded from the health check.

**Invalidation.** A plain `DEL` on update loses a race: a reader that loaded the old row puts it back right after.
Every row has a version (`max(old + 1, now_ms)`); Redis accepts a copy only if it is newer; invalidating L1 also
drops a load in flight. Pub/Sub is not durable, so each instance pings itself every second — while the channel is
silent, L1 is bypassed; when it comes back, L1 is cleared first.

**Kafka down → redirect anyway.** A broken short link is worse than a gap in the counts. Redirects only enqueue the
event; a background thread sends it; events Kafka refuses go back to the front of the queue and are retried. Clicks
are dropped (and counted) only when the 100K buffer is full. Not durable across a crash — where clicks are billed,
use a disk-backed buffer or CDN logs.

**Why ClickHouse.** Counting billions of clicks by country, device and day is an analytical scan, not a key lookup.
A columnar store reads only the needed columns, compressed. Writes are batched (one INSERT per 5K events — ClickHouse
wants few large inserts). `ReplacingMergeTree` + `FINAL` removes events redelivered after a consumer crash.

**Daily summary.** A materialized view (an insert trigger, no cron) aggregates every inserted batch into
`clicks_daily` (`SummingMergeTree`). Stats read it by default — a few rows per day. It cannot see redeliveries, so it
may rarely overcount; `exact=true` reads the raw table with `FINAL`.

---

## Iterations

| Branch | PDF section | What was built |
|---|---|---|
| `URL-1` | 1–2 | Synchronous create API, Snowflake ids, Base62, Cassandra `urls` |
| `URL-2` | 3–4 | Redis worker-id leases with fencing; custom aliases (LWT), expiry (TTL), `urls_by_user` |
| `URL-3` | 5–6 | `302` redirect; Caffeine → Redis → Cassandra, negative cache, coalescing, circuit breaker |
| `URL-4` | 7 | Update/delete with optimistic locking; versioned write-through; Pub/Sub L1 invalidation |
| `URL-5` | 8–9 | Click events → Kafka → batch consumer → ClickHouse; stats; Kafka-outage buffer |
| `URL-6` | 8 | Daily summary materialized view; `exact` stats; this README |

### Measured

- Redirect from cache: p95 ≈ 4 ms over 200 requests (target 50 ms).
- Redis stopped: redirects still `302`, health `UP`.
- Two instances: a `PATCH` on one is served by the other's previously cached L1 at once; a `DELETE` → `404` at once.
- Kafka stopped for 20 clicks: all `302` (max 15 ms), 0 clicks lost after it came back.

---

## Running locally

Requirements: Docker, and a JDK 26 for Gradle's toolchain.

```bash
docker compose -f docker/docker-compose.yml up -d   # Cassandra, Redis, Kafka, ClickHouse + schema init (~1 min)
./gradlew bootRun                                   # http://localhost:8081
```

| Service | Port | Notes |
|---|---|---|
| App | 8081 | second instance: `--server.port=8082` |
| Cassandra | 9042 | keyspaces `url_shortener`, `url_shortener_test` |
| Redis | 6381 | |
| Kafka | 9094 | topic `url-clicks` (created by the app) |
| ClickHouse | 8124 (HTTP) | user `default`, no password (local only); `http://localhost:8124/play` |

Schemas live in `docker/cassandra/schema/*.cql` and `docker/clickhouse/schema/*.sql`; the init containers apply them
on every `up` (all statements are idempotent). Add a new numbered file for a change instead of editing an old one.

### Tests

```bash
./gradlew test               # unit tests, no infrastructure
./gradlew integrationTest    # *IT classes against the Docker services (own keyspace, topic and database)
```

138 tests, among them: concurrent alias claims (exactly one winner), concurrent updates (no silent overwrite),
the stale-reader cache race, 32 concurrent misses loading once, worker-id lease loss, Kafka-outage buffering,
ClickHouse redelivery deduplication.

---

## Not built (deliberately)

- **CDN / edge caching** and **Redis read replicas** — infrastructure, not code.
- **Outbox for cache invalidation** — if Redis is down during an update, it may serve the old target until its
  TTL (logged as an error).
- **Durable click buffer** — buffered clicks are lost if an instance crashes.
- **Authentication** — `X-User-Id` stands in for it.
