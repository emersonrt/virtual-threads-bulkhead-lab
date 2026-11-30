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

Same limit (200), same 2 vCPU / 512 MB container, open-model load (see the README for the scenarios).

| | Executor, 500 ms | Filter, 500 ms | Executor, no deadline | Filter, no deadline |
|---|--:|--:|--:|--:|
| Sustained overload: useful responses/s | **253** | **253** | 50 | 45 |
| Sustained overload: work served after the client gave up | **0** | **0** | 29,190 | n/a (OOM) |
| Heap per waiting request (live, after full GC) | ~18 KB | ~105 KB | ~18 KB | ~105 KB |
| Unbounded queue, 3 runs each | — | — | 0/3 OOM (queue stops at ~8,000 = connector limit, ~200 MB) | **3/3 OOM** at 2,000–3,000 waiting |
| CPU overload, median of 5 runs (payments/s) | 953 | 923 | — | — |

- **The deadline decides the outcome.** Without one, the queue grows past the client timeout and the
  server spends its capacity on requests nobody is waiting for: 5× fewer useful responses.
- **Where the request waits matters in proportion to the queue.** With a 500 ms deadline only ~100
  requests wait (Little's Law: excess rate × wait), the difference is a few MB, and both places
  performed the same in every scenario. Without a deadline the queue reaches thousands, and the filter's
  ~6× higher cost per waiting request is the difference between surviving and `OutOfMemoryError`.

## Decision

- Limit on **Tomcat's virtual thread executor** (`ExecutorInboundLimit`): the cheapest place to wait.
- **Deadline of 500 ms** (`lab.inbound-limit.max-wait`), then `503` with `Retry-After: 1`. The executor has
  no HTTP response to write, so it marks the thread and lets Tomcat parse the request; a minimal
  filter answers 503 for marked requests.
- **Connector capped at 2,000 connections** (`server.tomcat.max-connections`): each open connection
  costs ~17 KB of heap even when idle; excess connections wait in the kernel's accept queue, off-heap.
- The filter mode stays available (`lab.inbound-limit.mode=filter`, package `concurrency.comparison`) as a
  comparison variant; it is not loaded by default.

Sizing: the limit is the smallest of what the heap, the CPU and the dependencies allow. Here the CPU
processes ~900 req/s at ~0.16 s each, so ~150 requests in flight keep it busy; 200 leaves headroom.
The deadline is a small fraction of the client's timeout (500 ms vs 5 s).

## Consequences

- Overload produces fast, retryable `503`s and bounded latency instead of a growing queue.
- The executor hook depends on Tomcat internals (`VirtualThreadExecutor`, customizer order) and on
  Tomcat processing a request on the thread that ran the task. A Tomcat or Spring Boot upgrade must be
  checked against it. The filter mode is the fallback if that ever breaks.
- A queue absorbs short bursts better: in the burst scenario the unbounded queue served 100% (p99
  2.6 s) while the deadline rejected ~5% (p99 1.5 s). That is the trade-off accepted here.
- The limit does not cover work that does not arrive through HTTP (Kafka listeners, `@Async`, jobs).
