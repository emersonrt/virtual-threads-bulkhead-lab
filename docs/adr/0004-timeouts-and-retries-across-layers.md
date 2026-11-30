# ADR 0004: Timeouts and retries across layers

## Status

Accepted (guidance; this lab implements the service side and simulates the client).

## Context

The service sits behind other layers (frontend, gateway or load balancer, maybe a service mesh), each
with its own timeout and, often, retries. The load tests showed how these interact with the inbound
limit:

- Without a deadline, a queued request can be served after the client gave up: work nobody receives
  (29,190 responses in one 100 s run).
- With client retries (2 retries, backoff + jitter, honoring `Retry-After`), retries did not add useful
  throughput. With a deadline they cost cheap 503s and delayed the final answer (p99 5.2 s). Without a
  deadline they made the collapse worse: 2.6 requests per user action.

## Decision

1. **Timeouts shrink from the outside in:** client > gateway > service (wait + processing) > provider
   (5 s) > connection pool (2 s). The inbound wait (500 ms) is a small fraction of the client timeout,
   so the service answers before anyone in front of it gives up.
2. **One layer retries**, usually the outermost: exponential backoff with jitter, honoring
   `Retry-After`, within a retry budget (for example, at most 10% extra requests). Retries at every
   layer multiply: 3 × 3 × 3 = 27 calls for one user action.
3. **Overload answers `503` + `Retry-After`**, a signal gateways and meshes understand (for example,
   retry on another instance). Overload must not mark the instance unhealthy: readiness stays up
   (actuator runs on a separate port, outside the limit), or shedding load to the other instances
   starts a cascade.
4. **Scale on the right signal.** In the sustained scenario the CPU sat at 25–40% while requests were
   rejected; scaling on CPU would not react. Requests in flight or the 503 rate are better signals.

## Consequences

- `POST /payments` is not idempotent. A client that retries after a timeout can create a duplicate
  payment. A real service needs an `Idempotency-Key` header with stored results. Out of scope here.
- Deadline propagation (a request carrying its own deadline, dropped if already expired) and
  queue-aware policies (CoDel, adaptive LIFO) are the next steps beyond a fixed wait.
