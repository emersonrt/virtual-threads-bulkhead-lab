# ADR 0001: Inbound limit on Tomcat's executor, with a deadline

## Status

Accepted. Replaces the first version of this decision (a servlet filter), based on the measurements below.

## Context

With `spring.threads.virtual.enabled=true`, Tomcat runs each request on a new virtual thread with no
upper bound. The 200-thread pool used to cap concurrency for free; that cap is gone, and every request
in progress holds heap. The service needs an explicit inbound limit. Two questions:

1. **Where does an over-limit request wait?** On Tomcat's executor, before the request is parsed
   (as in the [reference POC](https://github.com/simaoramos/poc-virtual-threads-webflux)), or in a
   servlet filter, after Tomcat has parsed it.
2. **For how long?** Forever (`acquireUninterruptibly`, as in the reference POC), or up to a deadline,
   then `503` with `Retry-After`.

## Measurements

Same limit (200), same 2 vCPU / 512 MB container, open-model load, client timeout 5 s (see the README
for the scenarios). Sustained overload: 300 payments/s + 100 reads/s against a capacity of ~200/s.

| | Executor, 500 ms | Filter, 500 ms | Executor, no deadline | Filter, no deadline |
|---|--:|--:|--:|--:|
| Sustained overload: runs | 1 | 1 | 4 | 3 |
| Sustained overload: responses/s the client received | **253** | **253** | 40–50 | 42–46 |
| Sustained overload: requests answered within 2 s | **66%** | **66%** | 6–8% | 7% |
| Sustained overload: payments p99 (successes only) | **1.6 s** | **1.6 s** | ≥ 4.9 s (client timeout) | ≥ 4.9 s (client timeout) |
| Sustained overload: responses per vCPU-second | **450** | **441** | 51–98 | — |
| Sustained overload: responses served after the client gave up | **0** | **0** | 28,007–29,190 | n/a |
| Heap per waiting request (live, after full GC) | ~18 KB | ~105 KB | ~18 KB | ~105 KB |
| `OutOfMemoryError` with an unbounded queue | — | — | 0 of 4 (queue stops at ~8,000 = connector limit, ~200 MB) | **3 of 3**, at 2,000–3,000 waiting |
| CPU overload: payments/s, median of 5 runs | 953 | 923 | — | — |

- **The deadline decides the outcome.** Without one, the queue passes the client timeout after ~15 s.
  From then on the server keeps working (same CPU, ~0.55 vCPU) but on requests nobody is waiting for:
  5× fewer responses over a 100 s run, and close to none after the first ~15 s (inferred from counts;
  there is no per-second client series). With the deadline, p99 is service time + at most 500 ms.
- **Where the request waits matters in proportion to the queue.** With a 500 ms deadline only ~100
  requests wait (Little's Law: excess rate × wait), the difference is a few MB, and both places
  performed the same: in 1 run per scenario, and in 5 runs each under CPU overload (medians 953 vs 923,
  a tie given that 2 of the 10 runs degraded). Without a deadline the queue reaches thousands, and the
  filter's ~6× higher cost per waiting request is the difference between surviving and
  `OutOfMemoryError`. The executor survived only because the connector capped its queue; with a larger
  connector it would also run out of heap (not tested).

## Decision

- Limit on **Tomcat's virtual thread executor** (`ExecutorInboundLimit`): the cheapest place to wait.
- **Deadline of 500 ms** (`lab.inbound-limit.max-wait`), then `503` with `Retry-After: 1`. The executor has
  no HTTP response to write, so it marks the thread and lets Tomcat parse the request; a minimal
  filter answers 503 for marked requests.
- **Connector capped at 2,000 connections** (`server.tomcat.max-connections`): each open connection
  costs ~17 KB of heap even when idle; excess connections wait in the kernel's accept queue, off-heap.
- The filter mode stays available (`lab.inbound-limit.mode=filter`, package `concurrency.comparison`) as a
  comparison variant; it is not loaded by default.

Sizing: the limit is the smallest of what the heap, the CPU and the dependencies allow. In the healthy
CPU-overload runs, 2 vCPU served ~1,100 req/s with ~200 in flight (~0.18 s each), so 200 sits near the
CPU's knee; a lower limit is worth testing. The deadline is a small fraction of the client's timeout
(500 ms vs 5 s). The general rule is wait ≤ client timeout − service time − margin; 500 ms is on the
conservative side of it.

## Consequences

- Overload produces fast, retryable `503`s and bounded latency instead of a growing queue.
- The executor hook depends on Tomcat internals (`VirtualThreadExecutor`, customizer order) and on
  Tomcat processing a request on the thread that ran the task. A Tomcat or Spring Boot upgrade must be
  checked against it. The filter mode is the fallback if that ever breaks.
- A queue absorbs short bursts better: in the burst scenario (1 run each) the unbounded queue served
  100% (payments p99 2.6 s) while the deadline rejected ~5% (p99 1.5 s). Against a 5 s SLO the queue
  wins; against a 2 s SLO it does not (90% vs 95% within 2 s). A longer deadline sized from the client's
  budget (around 3 s here) would likely absorb the burst too; not measured.
- The limit does not cover work that does not arrive through HTTP (Kafka listeners, `@Async`, jobs).
