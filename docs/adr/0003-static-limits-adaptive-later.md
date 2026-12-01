# ADR 0003: Static limits now, adaptive limits as the next step

## Status

Accepted

## Context

Both limits in this project are fixed numbers chosen from a load test. A fixed limit is a guess
frozen at deploy time: it does not follow a new instance size, a heavier payload, a slower
database, or a dependency that degrades slowly over weeks.

Adaptive concurrency limits (Netflix
[`concurrency-limits`](https://github.com/Netflix/concurrency-limits), Envoy's adaptive
concurrency filter) adjust the limit at runtime, in the spirit of TCP congestion control. They
watch latency: when it rises above the no-load baseline, a queue is forming somewhere, so they
lower the limit; when it is stable, they raise it.

## Decision

Keep static limits in this lab, so the effect of each layer can be measured and explained.

When moving to adaptive limits, keep a static ceiling under them:

- **Inbound limit:** adaptive inside `[min, max]`, where `max` is the heap ceiling measured in
  the load test. Latency-based algorithms infer saturation from latency, but running out of heap
  is a memory problem. The heap can run out before latency gives a clear signal.
- **Bulkhead:** this is where adaptive limits fit best. A slow dependency shows up exactly as
  rising latency, which is the signal the algorithm reads. It also fixes a scaling problem of static
  limits: a fixed per-pod limit multiplies with the number of replicas, while adaptive limits shrink
  in every pod as the dependency slows down.

## Consequences

- The limits must be revisited after changes that affect memory per request or latency.
- The load tests in `k6/` are the way to re-measure them.
