// Burst: short spikes over the inbound limit that a queue could drain before the client times out.
// Question: does a queue (executor, unbounded) absorb a burst that a fast-reject limit turns into 503s?
//
// The provider answers in PROVIDER_MS (default 1,000 ms) for the whole run, so the inbound limit,
// not the CPU, is the bottleneck. By Little's Law: 200 slots / 1 s = 200 payments/s of capacity.
//
//   Time          POST /payments                 GET /payments/{id}
//   0s  → 20s     100 req/s                      100 req/s (constant, whole run)
//   20s → 21s     ramp to SPIKE_RATE             ┐
//   21s → 24s     SPIKE_RATE req/s               │ spike 1
//   24s → 25s     back to 100 req/s              ┘
//   25s → 50s     100 req/s
//   50s → 55s     spike 2 (same shape)
//   55s → 80s     100 req/s
//   80s → 85s     spike 3 (same shape)
//   85s → 100s    100 req/s
//
// Default SPIKE_RATE=280. Each spike leaves a backlog of about (280 − 200) × 4 s ≈ 320 payments,
// drained at (200 − 100) = 100/s in ~3 s. Worst wait ≈ 3 s + 1 s of service: inside the 5 s timeout.

import { baseOptions, createPayment, readPayment, providerLatencyFromEnv, restoreProviderLatency, summary } from '../lib/payments.js';

const BASE = 100;
const SPIKE_RATE = Number(__ENV.SPIKE_RATE || 280);

const spike = [
  { duration: '1s', target: SPIKE_RATE },
  { duration: '3s', target: SPIKE_RATE },
  { duration: '1s', target: BASE },
];
const calm = (duration) => ({ duration, target: BASE });

export const options = {
  ...baseOptions,
  scenarios: {
    create: {
      executor: 'ramping-arrival-rate',
      exec: 'create',
      startRate: BASE,
      timeUnit: '1s',
      stages: [calm('20s'), ...spike, calm('25s'), ...spike, calm('25s'), ...spike, calm('15s')],
      preAllocatedVUs: 1000,
      maxVUs: 3000,
    },
    read: {
      executor: 'constant-arrival-rate',
      exec: 'read',
      rate: BASE,
      timeUnit: '1s',
      duration: '100s',
      preAllocatedVUs: 100,
      maxVUs: 1000,
    },
  },
};

export function setup() {
  return { providerMs: providerLatencyFromEnv(1000) };
}

export const create = createPayment;
export const read = readPayment;

export function teardown() {
  restoreProviderLatency();
}

export function handleSummary(data) {
  return summary(data, `burst: ${BASE} create/s with 3 spikes of 3 s to ${SPIKE_RATE} create/s, read ${BASE}/s, provider ${__ENV.PROVIDER_MS || 1000} ms`);
}
