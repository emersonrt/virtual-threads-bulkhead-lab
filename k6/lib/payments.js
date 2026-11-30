// Shared requests, metrics and summary for every scenario.
//
// Each request is classified into one outcome:
//   ok        expected status (201 for create, 200 for read)
//   rejected  503: a concurrency limit said "not now" (fast, cheap, retryable)
//   failed    anything else: timeout (status 0), 502, 500, connection refused...
//
// Latency is recorded for `ok` responses only. A fast 503 would otherwise pull the
// percentiles down and make an overloaded service look faster.

import http from 'k6/http';
import { sleep } from 'k6';
import { Counter, Trend } from 'k6/metrics';

export const BASE_URL = __ENV.BASE_URL || 'http://localhost:8081';
export const PROVIDER_ADMIN_URL = __ENV.PROVIDER_ADMIN_URL || 'http://localhost:8089/__admin';
const TIMEOUT = __ENV.HTTP_TIMEOUT || '5s';
// Client retries per user action (0 = none). Like a well-behaved frontend: honor Retry-After on 503,
// exponential backoff on timeouts and 5xx, both with jitter so retries do not arrive in lockstep.
const RETRIES = Number(__ENV.RETRIES || 0);
const attempts = new Counter('http_attempts');
const SEEDED_PAYMENTS = 10000; // see app/src/main/resources/schema.sql

// Spread into every scenario's options.
export const baseOptions = {
  summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'], // k6 does not compute p99 by default
  discardResponseBodies: true,                          // only status and timing are used; saves k6 memory
};

const ENDPOINTS = ['create', 'read'];
const OUTCOMES = ['ok', 'rejected', 'failed'];

const latency = {};
const outcomes = {};
for (const endpoint of ENDPOINTS) {
  latency[endpoint] = new Trend(`${endpoint}_ok_duration`, true);
  outcomes[endpoint] = {};
  for (const outcome of OUTCOMES) {
    outcomes[endpoint][outcome] = new Counter(`${endpoint}_${outcome}`);
  }
}

export function createPayment() {
  const body = JSON.stringify({ amount: (Math.random() * 500 + 10).toFixed(2), currency: 'BRL' });
  send('create', 201, () => http.post(`${BASE_URL}/payments`, body, {
    headers: { 'Content-Type': 'application/json' },
    timeout: TIMEOUT,
    tags: { endpoint: 'create' },
  }));
}

export function readPayment() {
  const n = Math.floor(Math.random() * SEEDED_PAYMENTS) + 1;
  const id = `00000000-0000-0000-0000-${String(n).padStart(12, '0')}`;
  send('read', 200, () => http.get(`${BASE_URL}/payments/${id}`, { timeout: TIMEOUT, tags: { endpoint: 'read' } }));
}

// One user action: the first request plus up to RETRIES retries. Latency is what the user waits
// for the whole action, retries included. (Retrying a POST /payments without an idempotency key can
// create a duplicate payment: see the README.)
function send(endpoint, okStatus, request) {
  const start = Date.now();
  let res;
  for (let attempt = 0; ; attempt++) {
    res = request();
    attempts.add(1, { endpoint });
    const retryable = res.status === 503 || res.status === 0 || res.status >= 500;
    if (res.status === okStatus || !retryable || attempt >= RETRIES) break;
    const retryAfter = Number(res.headers['Retry-After']);
    const base = res.status === 503 && retryAfter > 0 ? retryAfter : 0.25 * 2 ** attempt;
    sleep(base * (0.5 + Math.random())); // jitter: 50% to 150% of the base delay
  }
  record(endpoint, res, okStatus, Date.now() - start);
}

function record(endpoint, res, okStatus, durationMs) {
  if (res.status === okStatus) {
    outcomes[endpoint].ok.add(1);
    latency[endpoint].add(durationMs);
  } else if (res.status === 503) {
    outcomes[endpoint].rejected.add(1);
  } else {
    outcomes[endpoint].failed.add(1);
  }
}

// --- Provider fault injection (WireMock admin API) --------------------------------------

const SLOW_MAPPING_ID = '5e1f0000-0000-4000-8000-000000000001';

export function setProviderLatency(delayMs) {
  http.post(`${PROVIDER_ADMIN_URL}/mappings`, JSON.stringify({
    id: SLOW_MAPPING_ID,
    priority: 1, // wins over the default mapping (priority 5)
    request: { method: 'POST', urlPath: '/v1/authorizations' },
    response: {
      status: 200,
      headers: { 'Content-Type': 'application/json' },
      jsonBody: { authorizationId: 'slow-provider', status: 'APPROVED' },
      fixedDelayMilliseconds: delayMs,
    },
  }), { headers: { 'Content-Type': 'application/json' }, tags: { endpoint: 'admin' } });
}

/** For scenarios that run the whole test with a slower provider (call from setup()). */
export function providerLatencyFromEnv(defaultMs) {
  const ms = Number(__ENV.PROVIDER_MS || defaultMs);
  setProviderLatency(ms);
  return ms;
}

export function restoreProviderLatency() {
  http.del(`${PROVIDER_ADMIN_URL}/mappings/${SLOW_MAPPING_ID}`, null, { tags: { endpoint: 'admin' } });
}

// --- Summary ------------------------------------------------------------------------------

export function summary(data, title) {
  const m = data.metrics;
  const count = (name) => (m[name] ? m[name].values.count : 0);
  const rows = ENDPOINTS.map((endpoint) => {
    const ok = count(`${endpoint}_ok`);
    const rejected = count(`${endpoint}_rejected`);
    const failed = count(`${endpoint}_failed`);
    const total = ok + rejected + failed;
    const pct = (n) => (total ? (100 * n) / total : 0);
    const lat = m[`${endpoint}_ok_duration`] ? m[`${endpoint}_ok_duration`].values : {};
    return {
      endpoint,
      total,
      ok_per_s: m[`${endpoint}_ok`] ? m[`${endpoint}_ok`].values.rate : 0,
      p50_ms: lat.med || 0,
      p95_ms: lat['p(95)'] || 0,
      p99_ms: lat['p(99)'] || 0,
      ok_pct: pct(ok),
      rejected_pct: pct(rejected),
      failed_pct: pct(failed),
    };
  });
  const dropped = count('dropped_iterations');
  const actions = rows.reduce((sum, r) => sum + r.total, 0);
  const requestsSent = count('http_attempts');
  const result = {
    title,
    retries: RETRIES,
    endpoints: rows,
    dropped_iterations: dropped,
    requests_per_action: actions ? requestsSent / actions : 0,
  };

  const fmt = (n, d = 0) => n.toFixed(d).padStart(8);
  let text = `\n${title}\n\n`;
  text += 'endpoint    total     ok/s   p50 ms   p95 ms   p99 ms     ok %  rejected%  failed %\n';
  for (const r of rows) {
    text += `${r.endpoint.padEnd(8)}${String(r.total).padStart(9)}${fmt(r.ok_per_s)}${fmt(r.p50_ms)}`
      + `${fmt(r.p95_ms)}${fmt(r.p99_ms)}${fmt(r.ok_pct, 1)}${fmt(r.rejected_pct, 1).padStart(11)}${fmt(r.failed_pct, 1).padStart(10)}\n`;
  }
  text += `\ndropped iterations (k6 could not start them: no free VU): ${dropped}\n`;
  text += `requests sent per user action (retries ${RETRIES}): ${result.requests_per_action.toFixed(2)}\n`;

  const out = { stdout: text };
  if (__ENV.SUMMARY_FILE) {
    out[__ENV.SUMMARY_FILE] = JSON.stringify(result, null, 2);
  }
  return out;
}
