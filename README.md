# Virtual threads need a concurrency limit, and the limit needs a deadline

> Virtual threads don't remove the concurrency limit. They change who sets it: you, or the `OutOfMemoryError`.

A small payments service (Java 25, Spring Boot 4.2) load-tested with k6 to measure how a virtual-thread
service should limit concurrency: where requests should wait, for how long, and why each dependency
needs its own bulkhead. Every claim below comes from a measured run.

**Stack:** Java 25 · Spring Boot 4.2 (Tomcat, virtual threads) · Spring `@ConcurrencyLimit` · PostgreSQL ·
WireMock · k6 (open model) · Docker Compose

## Results

<p align="center"><img src="docs/img/sustained.svg" alt="Sustained overload: useful responses per second and wasted work per variant"></p>
<p align="center"><img src="docs/img/slow-provider.svg" alt="Requests in flight per second while the payment provider slows down"></p>

1. **Without a limit, a slow dependency kills the service.** The provider went from 150 ms to 4 s with
   no change in traffic. Requests in flight went from ~50 to 1,366 (Little's Law: in flight = rate × latency),
   and the JVM died with `OutOfMemoryError`.
2. **A limit without a deadline is a thread pool again.** Under sustained overload, the reference design
   (semaphore that waits forever) behaved exactly like 200 platform threads: the queue grew past the
   client timeout, 88% of requests timed out, and the server spent its capacity on **29,190 responses
   nobody received**.
3. **A 500 ms deadline with a fast `503` delivered 5× more useful responses** (253/s vs 50/s) with zero
   wasted work, under the same load.
4. **Where the request waits matters in proportion to the queue.** With a deadline, waiting on Tomcat's
   executor and in a servlet filter performed the same in every scenario. Without one, a request waiting
   in the filter costs ~105 KB of heap against ~18 KB on the executor; the filter ran out of memory in
   3 of 3 runs, the executor in 0 of 3.
5. **The bulkhead protects the endpoints that don't use the slow dependency.** With the provider at 4 s,
   reads went from **41.7% rejected** (inbound limit only) to **0%**, with a p99 of 118 ms.
6. **Retries don't create capacity.** With a deadline they only delayed the final answer; without one they
   made the collapse worse (2.6 requests per user action).
7. **Near CPU saturation, one run lies.** One run showed a 2.8× difference between two designs; over five
   runs the medians were equal (953 vs 923 payments/s). The system is metastable: with the CPU at 100%,
   connection holders get descheduled, the database pool runs out, and some runs spiral.

## Design

```mermaid
flowchart LR
    k6[k6, open model] --> conn

    subgraph app [payments service · 2 vCPU · 512 MB]
        conn[Tomcat connector<br/>max 2,000 connections] --> exec{{Inbound limit<br/>200, wait ≤ 500 ms → 503}}
        exec --> mvc[Spring MVC] --> svc[PaymentService]
        svc --> bh{{Provider bulkhead<br/>@ConcurrencyLimit 150 → 503}} --> client[PaymentProviderClient]
        svc --> repo[PaymentRepository] --> pool[(Hikari pool, 20)]
    end

    client -->|~150 ms| provider[Payment provider<br/>WireMock]
    pool --> pg[(PostgreSQL)]
```

| Layer | Protects | Where | Measured cost / effect |
|---|---|---|---|
| Connector limit | heap: each open connection costs ~17 KB, even idle | `server.tomcat.max-connections` | excess waits in the kernel, off-heap |
| Inbound limit + deadline | heap and latency: bounds requests in progress and the queue | semaphore on Tomcat's virtual thread executor ([`ExecutorInboundLimit`](app/src/main/java/io/github/emersonrt/lab/concurrency/ExecutorInboundLimit.java)) | ~18 KB per waiting request; 503 after 500 ms |
| Bulkhead per dependency | isolation: a slow provider can't take every slot | `@ConcurrencyLimit` on [`PaymentProviderClient`](app/src/main/java/io/github/emersonrt/lab/payment/PaymentProviderClient.java) | reads 41.7% → 0% rejected |
| Short transactions | the database pool | provider call outside the transaction ([`PaymentService`](app/src/main/java/io/github/emersonrt/lab/payment/PaymentService.java)) | a connection is held for the insert (~ms), not the 150 ms call |

Endpoints: `POST /payments` calls the provider and inserts a row; `GET /payments/{id}` only reads.

The servlet-filter mode ([`concurrency/comparison`](app/src/main/java/io/github/emersonrt/lab/concurrency/comparison))
exists only for the benchmark: it backs the filter variants, and with the limit off it counts requests in flight
for the `platform` and `virtual` baselines. With the default configuration it is not loaded.

**Sizing (Little's Law).** The limit is the smallest of what the heap, the CPU and the dependencies allow.
Here 2 vCPU process ~900 req/s at ~0.16 s each, so ~150 requests in flight keep the CPU busy: the inbound
limit is 200. Bulkhead: 300 payments/s × 0.19 s (provider p99) ≈ 57 calls, ×2.5 headroom = 150. Deadline: a
small fraction of the client's timeout (500 ms vs 5 s).

## Scenarios

All scenarios use k6's **open model** (`*-arrival-rate`): requests arrive at a fixed rate whatever the
service does, like real traffic. A closed model ("N users in a loop") caps the queue at N and hides the
failure modes above. Client timeout 5 s. Each variant runs on a fresh container after 60 s of unmeasured
JIT warm-up.

| Scenario | Load | Bottleneck | Question |
|---|---|---|---|
| [`slow-provider`](k6/scenarios/slow-provider.js) | 300 + 300 req/s; provider 150 ms → 4 s for 60 s | dependency | isolation, OOM |
| [`sustained`](k6/scenarios/sustained.js) | 300 payments/s vs capacity 200/s (provider 1 s), 90 s | inbound limit | queue vs reject |
| [`burst`](k6/scenarios/burst.js) | 100/s with three 3 s spikes to 280/s (provider 1 s) | inbound limit | can a queue absorb a burst? |
| [`cpu-overload`](k6/scenarios/cpu-overload.js) | 1,400 req/s, provider 150 ms | CPU | what does rejecting cost? |

**Variants** (same image, only environment variables change, see [`docker-compose.yml`](docker-compose.yml)):
`platform` (200 platform threads) · `virtual` (no limit) · `virtual-executor` (**chosen design**) ·
`virtual-bulkhead` (chosen design + bulkhead) · comparison: `virtual-filter`, `virtual-executor-unbounded`
(the reference POC's design), `virtual-filter-unbounded`.

<details>
<summary><b>All results</b></summary>

**Slow provider** (300 payments/s + 300 reads/s, provider at 4 s from ~30 s to ~90 s)

| Variant | Payments | Reads | Peak in flight | OOM |
|---|---|---|--:|---|
| platform | 78% timed out | 77% timed out | 200 | no |
| virtual | 63% failed | 52% failed | 1,366 | **yes** |
| virtual-filter | 41% rejected (503) | 41.6% rejected | 200 | no |
| virtual-executor | 41% rejected (503) | 41.7% rejected, p99 500 ms | 200 | no |
| virtual-bulkhead | 44% rejected (503) | **0% rejected, p99 118 ms** | 194 | no |

**Sustained overload** (300 payments/s + 100 reads/s, capacity 200/s)

| Variant | Useful responses/s | Payments p99 | Rejected (503) | Timed out | Served after client gave up |
|---|--:|--:|--:|--:|--:|
| virtual-executor | 253 | 1.6 s | 33% | 0% | 0 |
| virtual-filter | 253 | 1.6 s | 33% | 0% | 0 |
| platform | 50 | 4.9 s | 0% | 88% | 28,778 |
| virtual-executor-unbounded | 50 | 5.0 s | 0% | 88% | 29,190 |
| virtual-filter-unbounded | 45 | 4.9 s | 0% | 89% | n/a (OOM in 3 of 3 runs) |

**Sustained overload with client retries** (2 retries, exponential backoff + jitter, honoring `Retry-After`)

| Variant | Useful responses/s | Requests per user action | Payments p99 | Served after client gave up |
|---|--:|--:|--:|--:|
| virtual-executor | 254 | 2.07 | 5.2 s | 0 |
| virtual-executor-unbounded | 45 | 2.61 | 4.9 s | 24,394 (and 11,464 actions k6 could not send) |

**Unbounded queue, where it lives** (sustained overload, live heap after a full GC, 3 runs each)

| Variant | ~1,100 waiting | ~2,900 waiting | Queue at the end | OOM |
|---|--:|--:|---|---|
| virtual-filter-unbounded | 163–194 MB | 353 MB | dies at 2,000–3,000 | 3 of 3 |
| virtual-executor-unbounded | 80–86 MB | ~100 MB | ~8,000 (connector limit), ~200 MB | 0 of 3 |

**Burst** (three 3 s spikes the CPU could drain before the client timeout)

| Variant | Payments rejected | Payments p99 | Reads p99 |
|---|--:|--:|--:|
| virtual-executor | 5.1% | 1.5 s | 500 ms |
| virtual-filter | 4.9% | 1.5 s | 500 ms |
| virtual-executor-unbounded | 0% | 2.6 s | 1.5 s |
| platform | 0% | 3.5 s | 2.1 s |

The one case where a queue without a deadline wins: a burst short enough to drain before clients give up.
It pays in latency, and reads wait in the same queue as payments.

**CPU overload** (1,400 req/s, 5 runs per variant, payments/s): virtual-executor 883, 748, 953, 996, 1,057
(median 953) · virtual-filter 309, 923, 965, 915, 1,018 (median 923). Every run saturated the database pool;
the low runs are the ones that spiraled.

</details>

## Run it

Requirements: Docker (~6 GB of memory for its VM), `curl`, `jq`. Java and k6 run in containers.

```bash
scripts/benchmark.sh slow-provider                                  # default variants
scripts/benchmark.sh sustained virtual-executor virtual-executor-unbounded
RETRIES=2 RESULTS_SUFFIX=-retries scripts/benchmark.sh sustained     # client retries
python3 scripts/charts.py                                           # redraw docs/img
```

Each run writes `results/<scenario>/`: a summary table, the k6 summary per variant, and a per-second CSV
(heap, CPU, requests in flight, connections waiting for the pool). By hand:

```bash
docker compose up -d app-virtual-bulkhead        # API on :8081, actuator on :9091
curl -X POST localhost:8081/payments -H 'Content-Type: application/json' -d '{"amount": 12.50, "currency": "BRL"}'
curl 'localhost:9091/actuator/metrics/lab.concurrency.in_flight?tag=limiter:inbound'
```

## Design decisions

- [ADR 0001](docs/adr/0001-inbound-limit-on-the-executor-with-a-deadline.md): inbound limit on Tomcat's executor, with a deadline
- [ADR 0002](docs/adr/0002-bulkhead-per-dependency.md): bulkhead per dependency, with Spring's `@ConcurrencyLimit`
- [ADR 0003](docs/adr/0003-static-limits-adaptive-later.md): static limits now, adaptive limits (Netflix `concurrency-limits`, Envoy) next
- [ADR 0004](docs/adr/0004-timeouts-and-retries-across-layers.md): timeouts and retries across layers

## Limitations

- Local benchmark: the app (2 vCPU, 512 MB, 384 MB heap, SerialGC by JVM ergonomics), Postgres, WireMock and
  k6 share one machine. The numbers show the method and the relative differences, not production capacity.
- One run per variant, except where stated. Differences near CPU saturation need repeated runs (finding 7).
- `POST /payments` is not idempotent, so client retries can create duplicates. A real service needs an
  `Idempotency-Key` ([ADR 0004](docs/adr/0004-timeouts-and-retries-across-layers.md)).

## Credits

Built on [simaoramos/poc-virtual-threads-webflux](https://github.com/simaoramos/poc-virtual-threads-webflux),
which showed the `OutOfMemoryError` with unlimited virtual threads and limited concurrency on Tomcat's
executor. This project adds the deadline, the bulkhead, a database, open-model load and the measurements
comparing where and how long requests wait.
