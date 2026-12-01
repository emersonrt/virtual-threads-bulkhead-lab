# ADR 0004: Timeouts and retries across layers

## Status

Accepted (guidance; this lab implements the service side and simulates the client).

## Context

The service sits behind other layers (frontend, gateway or load balancer, maybe a service mesh), each
with its own timeout and, often, retries. The load tests showed how these interact with the inbound
limit:

- Without a deadline, a queued request can be served after the client gave up: work nobody receives
  (28,000–29,000 responses per 100 s run, 4 runs), while the client received 40–50 responses/s instead
  of 253.
- With client retries (2 retries, backoff + jitter, honoring `Retry-After`; 1 run each), retries did not
  add throughput (253/s with or without them). With a deadline they cost cheap 503s and delayed the
  final answer (payments p99 5.2 s; requests answered within 2 s fell from 66% to 41%). Without a
  deadline they made the collapse worse: 2.6 requests per user action.

## Decision

1. **Timeouts shrink from the outside in:** client > gateway > service (wait + processing) > provider
   (5 s) > connection pool (2 s). The inbound wait must fit the client's budget (wait ≤ client timeout
   − service time − margin) so the service answers before anyone in front of it gives up; 500 ms is a
   conservative choice.
2. **One layer retries**, usually the outermost: exponential backoff with jitter, honoring
   `Retry-After`, within a retry budget (for example, at most 10% extra requests). Retries at every
   layer multiply: 3 × 3 × 3 = 27 calls for one user action.
3. **Overload answers `503` + `Retry-After`**, a signal gateways and meshes understand (for example,
   retry on another instance). Overload must not mark the instance unhealthy: readiness stays up
   (actuator runs on a separate port, outside the limit), or shedding load to the other instances
   starts a cascade.
4. **Scale on the right signal.** In the sustained scenario the CPU averaged ~30% (about 0.55 of 2
   vCPU) while requests were rejected or timing out; scaling on CPU would not react. Requests in flight
   or the 503 rate are better signals. Scaling also takes longer than the ~15 s an unbounded queue
   needed to pass the client timeout, so the deadline still has to protect each instance meanwhile.

## Consequences

- `POST /payments` is not idempotent. A client that retries after a timeout can create a duplicate
  payment. A real service needs an `Idempotency-Key` header with stored results. Out of scope here.
- Deadline propagation (a request carrying its own deadline, dropped if already expired) and
  queue-aware policies (CoDel, adaptive LIFO) are the next steps beyond a fixed wait.
