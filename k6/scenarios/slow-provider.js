// Slow provider: the payment provider goes from ~150 ms to SLOW_MS for one minute.
// Same request rate the whole time; only the dependency's latency changes.
//
//   Time          POST /payments   GET /payments/{id}   Provider latency
//   0s  → 30s     CREATE_RATE/s    READ_RATE/s          ~150 ms
//   30s → 90s     CREATE_RATE/s    READ_RATE/s          SLOW_MS   ← injected via WireMock admin API
//   90s → 120s    CREATE_RATE/s    READ_RATE/s          ~150 ms   (recovery)
//
// Defaults: CREATE_RATE=300, READ_RATE=300, SLOW_MS=4000.
//
// Little's Law: in-flight creates = rate × latency
//   healthy: 300/s × 0.15 s =    45
//   slow:    300/s × 4 s    = 1,200   ← nothing about the traffic changed, concurrency grew 27×
//
// GET /payments/{id} never touches the provider. Whether it stays healthy is the
// question this scenario answers.

import { sleep } from 'k6';
import { baseOptions, createPayment, readPayment, setProviderLatency, restoreProviderLatency, summary } from '../lib/payments.js';

const CREATE_RATE = Number(__ENV.CREATE_RATE || 300);
const READ_RATE = Number(__ENV.READ_RATE || 300);
const SLOW_MS = Number(__ENV.SLOW_MS || 4000);

export const options = {
  ...baseOptions,
  scenarios: {
    create: {
      executor: 'constant-arrival-rate',
      exec: 'create',
      rate: CREATE_RATE,
      timeUnit: '1s',
      duration: '120s',
      preAllocatedVUs: 200,
      maxVUs: 4000,
    },
    read: {
      executor: 'constant-arrival-rate',
      exec: 'read',
      rate: READ_RATE,
      timeUnit: '1s',
      duration: '120s',
      preAllocatedVUs: 50,
      maxVUs: 2000,
    },
    provider: {
      executor: 'per-vu-iterations',
      exec: 'slowDownProvider',
      vus: 1,
      iterations: 1,
      startTime: '30s',
      maxDuration: '70s',
    },
  },
};

export const create = createPayment;
export const read = readPayment;

export function slowDownProvider() {
  setProviderLatency(SLOW_MS);
  sleep(60);
  restoreProviderLatency();
}

export function teardown() {
  restoreProviderLatency(); // in case the run was interrupted
}

export function handleSummary(data) {
  return summary(data, `slow provider: ${CREATE_RATE} create/s + ${READ_RATE} read/s, provider ${SLOW_MS} ms for 60 s`);
}
