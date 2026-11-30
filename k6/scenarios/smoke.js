// Smoke: checks the stack works end to end. Also used as JIT warm-up before a measured run.
//
//   Time        POST /payments   GET /payments/{id}
//   0s → 20s    50 req/s         50 req/s
//
// DURATION overrides the length (default 20s).

import { baseOptions, createPayment, readPayment, summary } from '../lib/payments.js';

const duration = __ENV.DURATION || '20s';

export const options = {
  ...baseOptions,
  scenarios: {
    create: { executor: 'constant-arrival-rate', exec: 'create', rate: 50, timeUnit: '1s', duration, preAllocatedVUs: 20, maxVUs: 200 },
    read: { executor: 'constant-arrival-rate', exec: 'read', rate: 50, timeUnit: '1s', duration, preAllocatedVUs: 10, maxVUs: 100 },
  },
};

export const create = createPayment;
export const read = readPayment;

export function handleSummary(data) {
  return summary(data, 'smoke: 50 create/s + 50 read/s');
}
