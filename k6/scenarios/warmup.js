// Warm-up (not measured): gives the JIT time to compile the hot path before a measured run.
//
//   Time        POST /payments          GET /payments/{id}
//   0s → 60s    ramp 10 → 300 req/s     ramp 10 → 300 req/s
//
// Why it matters: on a cold JVM limited to 2 vCPUs, the interpreter and the JIT compiler
// threads compete for CPU. In a calibration run, 50 req/s on a cold JVM used 88% of the CPU;
// after warm-up, 400 req/s used ~40%. Measuring a cold JVM measures the JIT, not the design.

import { baseOptions, createPayment, readPayment, summary } from '../lib/payments.js';

const ramp = (exec) => ({
  executor: 'ramping-arrival-rate',
  exec,
  startRate: 10,
  timeUnit: '1s',
  stages: [{ duration: '60s', target: 300 }],
  preAllocatedVUs: 50,
  maxVUs: 500,
});

export const options = {
  ...baseOptions,
  scenarios: { create: ramp('create'), read: ramp('read') },
};

export const create = createPayment;
export const read = readPayment;

export function handleSummary(data) {
  return summary(data, 'warm-up: 10 → 300 create/s + 10 → 300 read/s over 60 s');
}
