// Sustained overload of the inbound limit: more requests than the limit can hold, for a long time.
// Question: does a queue keep growing until it turns into timeouts and wasted work?
//
// The provider answers in PROVIDER_MS (default 1,000 ms) for the whole run, so the inbound limit,
// not the CPU, is the bottleneck. By Little's Law: 200 slots / 1 s = 200 payments/s of capacity.
//
//   Time          POST /payments                 GET /payments/{id}
//   0s  → 10s     ramp 100 → CREATE_RATE         100 req/s (constant, whole run)
//   10s → 100s    CREATE_RATE req/s              100 req/s
//
// Default CREATE_RATE=300: 100 payments/s more than the limit can hold. A queue grows by ~100/s and
// passes the 5 s client timeout after ~15 s; from then on, a queued request is likely to be served
// after its client gave up. A fast-reject limit answers the excess with 503 instead.
// RETRIES=2 adds client retries (backoff + jitter, honoring Retry-After).

import { baseOptions, createPayment, readPayment, providerLatencyFromEnv, restoreProviderLatency, summary } from '../lib/payments.js';

const CREATE_RATE = Number(__ENV.CREATE_RATE || 300);
const READ_RATE = 100;

export const options = {
  ...baseOptions,
  scenarios: {
    create: {
      executor: 'ramping-arrival-rate',
      exec: 'create',
      startRate: 100,
      timeUnit: '1s',
      stages: [
        { duration: '10s', target: CREATE_RATE },
        { duration: '90s', target: CREATE_RATE },
      ],
      preAllocatedVUs: 1000,
      maxVUs: 4000,
    },
    read: {
      executor: 'constant-arrival-rate',
      exec: 'read',
      rate: READ_RATE,
      timeUnit: '1s',
      duration: '100s',
      preAllocatedVUs: 100,
      maxVUs: 1500,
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
  const retries = Number(__ENV.RETRIES || 0);
  return summary(data, `sustained: ${CREATE_RATE} create/s + ${READ_RATE} read/s for 90 s, provider ${__ENV.PROVIDER_MS || 1000} ms, client retries: ${retries}`);
}
