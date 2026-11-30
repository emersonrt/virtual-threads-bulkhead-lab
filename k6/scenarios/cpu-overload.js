// CPU overload: more traffic than 2 vCPU can process, with a healthy provider (~150 ms).
// Question: when the CPU is the bottleneck, what does rejecting cost?
//
//   Time          POST /payments                 GET /payments/{id}
//   0s  → 10s     ramp 200 → CREATE_RATE         200 req/s (constant, whole run)
//   10s → 100s    CREATE_RATE req/s              200 req/s
//
// Default CREATE_RATE=1200: 1,400 req/s in total against ~900 req/s of CPU capacity.
// Rejecting is cheap, not free: each 503 still costs a connection, header parsing and a response.
// Measured (5 runs per variant): medians of ~920-950 payments/s, but some runs spiral: with the CPU
// at 100%, connection holders get descheduled and the database pool runs out. Repeat before concluding.

import { baseOptions, createPayment, readPayment, summary } from '../lib/payments.js';

const CREATE_RATE = Number(__ENV.CREATE_RATE || 1200);
const READ_RATE = 200;

export const options = {
  ...baseOptions,
  scenarios: {
    create: {
      executor: 'ramping-arrival-rate',
      exec: 'create',
      startRate: 200,
      timeUnit: '1s',
      stages: [
        { duration: '10s', target: CREATE_RATE },
        { duration: '90s', target: CREATE_RATE },
      ],
      preAllocatedVUs: 500,
      maxVUs: 5000,
    },
    read: {
      executor: 'constant-arrival-rate',
      exec: 'read',
      rate: READ_RATE,
      timeUnit: '1s',
      duration: '100s',
      preAllocatedVUs: 50,
      maxVUs: 2000,
    },
  },
};

export const create = createPayment;
export const read = readPayment;

export function handleSummary(data) {
  const retries = Number(__ENV.RETRIES || 0);
  return summary(data, `cpu overload: ${CREATE_RATE} create/s + ${READ_RATE} read/s for 90 s, client retries: ${retries}`);
}
