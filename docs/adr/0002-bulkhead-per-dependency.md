# ADR 0002: Bulkhead per dependency, with Spring's `@ConcurrencyLimit`

## Status

Accepted

## Context

The inbound limit protects the heap, but it is one shared pool of slots. When the payment provider
slows down, `POST /payments` holds its slots longer (Little's Law: 300/s × 4 s = 1,200 wanted), takes
all 200, and `GET /payments/{id}`, which never calls the provider, gets 503s. Measured: **41.7% of reads
rejected** with the inbound limit alone.

A bulkhead can be scoped per endpoint or per dependency. Per endpoint, two endpoints that call the
provider each get a budget and nothing caps the total on the provider. Per dependency, one budget
covers every call to it.

Implementation options: a hand-rolled semaphore, Resilience4j's `@Bulkhead`, or Spring Framework 7's
`@ConcurrencyLimit`. Resilience4j has no Spring Boot 4 starter yet (latest: `resilience4j-spring-boot3`).

## Decision

`@ConcurrencyLimit(limitString = "${lab.provider-bulkhead.max-concurrent}", policy = REJECT)` on the
**class** `PaymentProviderClient`. At class level every method of the bean shares one budget, so the
limit applies to the dependency. `REJECT` (Spring Framework 7.0.3+) fails at once with
`InvocationRejectedException`, mapped to `503` with `Retry-After`.

Size: design peak 300 payments/s × provider p99 ~0.19 s ≈ 57 calls; ×2.5 headroom → 150.

## Consequences

- Measured (1 run): with the provider at 4 s, reads went from 41.7% to **0% rejected** and their p99
  from 500 ms to 118 ms; the provider held at 150 calls in flight (average 148) for the whole slowdown.
  Cost: 175 → 167 payments/s (−5%, within run-to-run noise).
- The bulkhead is also a rate cap: with a healthy provider it allows ~150 / 0.16 s ≈ 940 payments/s.
  Size it against what the provider agreed to handle, not only against your own peak.
- `@ConcurrencyLimit` has no bounded wait queue (it blocks forever or rejects at once) and exposes no
  metrics. This project adds an in-flight gauge (`lab.provider.in_flight`) and a rejection counter
  (`lab.provider.rejected`). Resilience4j would add `maxWaitDuration` and metrics out of the box.
- The limit is per instance. With N replicas the provider sees up to N × 150 calls, so the bulkhead
  protects each pod, not the provider. Protecting the provider as the cluster scales needs adaptive
  limits per pod ([ADR 0003](0003-static-limits-adaptive-later.md)) or a global limit at the egress.
- Unlimited is `-1`; `0` means "reject everything".
