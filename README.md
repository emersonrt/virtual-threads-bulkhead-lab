# Virtual threads need a concurrency limit, and the limit needs a deadline

With platform threads, the pool size (200) also capped how many requests ran at once. Virtual threads
remove that cap. This project measures what should replace it, in a small payments service (Java 25,
Spring Boot 4.2) under k6 load: throughput, p99, CPU and memory.

**Stack:** Java 25 · Spring Boot 4.2 · Spring `@ConcurrencyLimit` · PostgreSQL · WireMock · k6 · Docker Compose

## What is compared

Same app and container (2 vCPU, 512 MB); only configuration changes. The **deadline** is the longest a
request may wait for a free slot.

| Variant | Threads | Requests running at once | A request over the limit... |
|---|---|---|---|
| `platform` | 200 platform threads | ≤ 200 (the pool) | waits in Tomcat's queue, no deadline |
| `virtual` | virtual | unlimited | — |
| **`virtual-executor`** (chosen) | virtual | ≤ 200 | waits ≤ 500 ms *before Tomcat parses the HTTP request*, then gets `503` |
| `virtual-filter` | virtual | ≤ 200 | waits ≤ 500 ms *in a servlet filter*, after parsing, then `503` |
| `virtual-executor-unbounded` | virtual | ≤ 200 | waits forever, before parsing ([reference POC](https://github.com/simaoramos/poc-virtual-threads-webflux)) |
| `virtual-filter-unbounded` | virtual | ≤ 200 | waits forever in a servlet filter |
| `virtual-bulkhead` | virtual | `virtual-executor` + at most 150 calls to the payment provider | provider calls over 150 get `503` at once |

Two questions: does the limit need a deadline, and does it matter **where** the request waits?

**Metrics.** *Responses/s*: successful responses (201/200) the client received; `503`s and timeouts are not
counted. *Answered within 2 s*: share of all requests sent. *Responses per vCPU-s*: responses/s ÷ vCPUs the
app used. Latency percentiles cover successful responses. Client timeout: 5 s everywhere.

## Results

<p align="center"><img src="docs/img/sustained.svg" alt="Sustained overload: responses per second and responses per vCPU-second per variant"></p>

**Sustained overload:** 300 payments/s + 100 reads/s, provider at 1 s. With 200 slots and a 1 s provider,
the service can complete ~200 payments/s (Little's Law: slots ÷ latency), so a third of the load is excess.

| Variant | Runs | Responses/s | Answered within 2 s | Payments p99 | CPU | Responses per vCPU-s |
|---|--:|--:|--:|--:|--:|--:|
| **virtual-executor** | 1 | **253** | **66%** | **1.6 s** | 0.56 vCPU | **450** |
| virtual-filter | 1 | 253 | 66% | 1.6 s | 0.57 vCPU | 441 |
| virtual-executor-unbounded | 4 | 40–50 | 6–8% | ≥ 4.9 s * | 0.52–0.79 vCPU | 51–98 |
| platform | 1 | 50 | 7% | ≥ 4.9 s * | 0.54 vCPU | 93 |

\* A lower bound: 82–88% of requests hit the 5 s client timeout, so the real wait is longer. The unbounded
variant was repeated for the memory test (finding 4); the chart shows one run of each.

**Slow provider:** 300 payments/s + 300 reads/s; the provider goes from 150 ms to 4 s for 60 s (1 run each).

<p align="center"><img src="docs/img/slow-provider.svg" alt="Requests in flight per second while the payment provider slows down"></p>

| Variant | Answered within 2 s | Reads rejected | Reads p99 | Outcome |
|---|--:|--:|--:|---|
| virtual | 35% | 0% (52% timed out or failed) | 3.5 s | `OutOfMemoryError` at 1,366 in flight |
| platform | 15% | 0% (77% timed out) | 2.7 s | timeouts |
| virtual-executor | 49% | 41.7% | 0.5 s | sheds load |
| virtual-filter | 49% | 41.5% | 0.5 s | sheds load |
| **virtual-bulkhead** | **70%** | **0%** | **0.12 s** | reads unaffected |

`platform` was already at 200 in flight and ~100% CPU before the slowdown: at 600 req/s it ran out of CPU
on its own (1 run; not investigated further).

## Findings

1. **The deadline decides the outcome.** Without it, the queue passes the client timeout after ~15 s and
   the server spends the same CPU on responses nobody receives: 253 vs 50 responses/s. With it, p99 =
   service time + at most 500 ms.
2. **Virtual threads alone add nothing at the same limit.** `platform` and `virtual-executor-unbounded`
   are the same 200-slot queue: 50 vs 40–50 responses/s. Virtual threads make a *higher* limit cheap.
3. **Without any limit, the heap runs out.** In flight = rate × latency: 300 payments/s × 4 s ≈ 1,200, plus reads.
4. **Where it waits only matters when the wait is unbounded.** A request waiting after parsing holds
   ~105 KB of heap vs ~18 KB before it (heap histogram after a full GC). With a 500 ms deadline only ~100
   requests wait, and both places performed the same.
5. **A bulkhead per dependency** keeps a slow provider from starving reads, which never call it.

| Other scenarios | Result |
|---|---|
| Unbounded wait, sustained overload (3–4 runs) | `virtual-filter-unbounded` ran out of memory 3 of 3 times; `virtual-executor-unbounded` 0 of 4 |
| CPU overload: 1,400 req/s, provider 150 ms (5 runs each) | `virtual-executor` median 953 payments/s, `virtual-filter` 923: a tie; 2 of 10 runs degraded |
| Burst: three 3 s spikes to 280/s (1 run each) | `virtual-executor-unbounded` 0% rejected, p99 2.6 s; `virtual-executor` 5% rejected, p99 1.5 s. The one case for a queue |

**In production:** size the deadline from the client's budget (wait ≤ client timeout − service time; 500 ms
is conservative). Don't rely on CPU autoscaling: CPU stayed at ~30% during the overload. A per-pod bulkhead
protects the pod, not the provider: with N replicas the provider sees N × 150 calls.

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

The limit wraps Tomcat's virtual-thread executor ([`ExecutorInboundLimit`](app/src/main/java/io/github/emersonrt/lab/concurrency/ExecutorInboundLimit.java));
the bulkhead is Spring's `@ConcurrencyLimit` on [`PaymentProviderClient`](app/src/main/java/io/github/emersonrt/lab/payment/PaymentProviderClient.java).
The servlet-filter mode ([`concurrency/comparison`](app/src/main/java/io/github/emersonrt/lab/concurrency/comparison))
exists only for the comparison and is not loaded by default.

Load uses k6's open model (requests arrive at a fixed rate, like real traffic), 60 s of JIT warm-up and a
fresh container per variant. Scenarios: [`sustained`](k6/scenarios/sustained.js),
[`slow-provider`](k6/scenarios/slow-provider.js), [`burst`](k6/scenarios/burst.js),
[`cpu-overload`](k6/scenarios/cpu-overload.js).

## Run it

Requirements: Docker (~6 GB of memory for its VM), `curl`, `jq`.

```bash
scripts/benchmark.sh sustained virtual-executor virtual-executor-unbounded   # results/sustained/
python3 scripts/charts.py                                                    # redraw docs/img
```

## Decisions and limitations

ADRs: [0001 limit with a deadline](docs/adr/0001-inbound-limit-on-the-executor-with-a-deadline.md) ·
[0002 bulkhead per dependency](docs/adr/0002-bulkhead-per-dependency.md) ·
[0003 static limits, adaptive next](docs/adr/0003-static-limits-adaptive-later.md) ·
[0004 timeouts and retries](docs/adr/0004-timeouts-and-retries-across-layers.md)

- Mostly one run per variant; only large effects are claimed. Latency covers successful responses only.
- One machine: app, Postgres, WireMock and k6 share it. The numbers are relative, not production capacity.
- `POST /payments` is not idempotent; client retries can create duplicates.

## Credits

Built on [simaoramos/poc-virtual-threads-webflux](https://github.com/simaoramos/poc-virtual-threads-webflux),
which showed the `OutOfMemoryError` with unlimited virtual threads and limited concurrency on Tomcat's
executor. This project adds the deadline, the bulkhead, a database and the measurements.
