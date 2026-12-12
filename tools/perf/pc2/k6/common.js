// Shared options: BASE_URL, COORDINATOR_URL, RATE, SECONDS, LABEL, PREFIX, OUT_DIR,
// MODE (steady, warmup, seed or fixtures), PRE_VUS, MAX_VUS, SEED_COUNT and SETUP_VUS.
// All measurements exclude coordinator traffic and setup.
import http from 'k6/http';
import { check } from 'k6';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';

export const base = __ENV.BASE_URL;
export const prefix = __ENV.PREFIX;
export const mode = __ENV.MODE || 'steady';
export const seedCount = Number(__ENV.SEED_COUNT || 0);
const rate = Number(__ENV.RATE || 100);
const seconds = Number(__ENV.SECONDS || 600);
const planned = rate * seconds;
const label = __ENV.LABEL || 'steady';
const out = __ENV.OUT_DIR || '/results';

const successes = new Counter('pc2_successes');
const failures = new Counter('pc2_failures');
const attempts = new Counter('pc2_attempts');
const requestKind = new Counter('pc2_kind');
const latency = new Trend('pc2_latency', true);
const setupFailures = new Counter('pc2_setup_failures');
const seedMode = mode === 'seed' || mode === 'fixtures';

export function scenarioOptions(kinds, extra = {}) {
  return {
    scenarios: seedMode ? {
      setup_data: {
        executor: 'shared-iterations', vus: Number(__ENV.SETUP_VUS || 16),
        iterations: seedCount, maxDuration: '30m',
      },
    } : {
      load: {
        executor: 'constant-arrival-rate', rate, timeUnit: '1s', duration: `${seconds}s`,
        preAllocatedVUs: Number(__ENV.PRE_VUS || (rate === 10 ? 20 : 60)),
        maxVUs: Number(__ENV.MAX_VUS || 240), gracefulStop: '10s',
      },
    },
    thresholds: seedMode ? { pc2_setup_failures: ['count==0'] } : mode === 'steady' ? {
      // The report also checks the combined count directly. k6 can start an
      // extra iteration exactly at the boundary of the scheduling window.
      pc2_successes: [`rate>=${rate * 0.99}`, `count>${planned * 0.99}`],
      pc2_failures: [`count<${planned * 0.01}`],
      dropped_iterations: [`count<${planned * 0.01}`],
      pc2_latency: ['p(99)<=2000'],
      ...Object.fromEntries(kinds.map((kind) => [`pc2_kind{kind:${kind}}`, ['count>=0']])),
      ...extra,
    } : {},
    summaryTrendStats: ['med', 'p(95)', 'p(99)', 'max'],
    userAgent: 'trustscf-pc2/1.0',
  };
}

export function request(method, path, body = null, headers = {}, name = path) {
  return http.request(method, base + path, body === null ? null : JSON.stringify(body), {
    headers: { 'Content-Type': 'application/json', ...headers },
    tags: { name, target: 'service' },
    timeout: '10s',
  });
}

export function state(action, fields = {}) {
  const response = http.post(`${__ENV.COORDINATOR_URL}/state`, JSON.stringify({ action, ...fields }), {
    headers: { 'Content-Type': 'application/json' }, tags: { name: 'pc2-state', target: 'driver' },
    timeout: '3s',
  });
  if (response.status !== 200) {
    exec.test.abort(`Coordinator ${action} failed (HTTP ${response.status})`);
  }
  return response.json();
}

export function count(kind) {
  requestKind.add(1, { kind });
}

export function record(kind, response, valid) {
  successes.add(valid ? 1 : 0);
  failures.add(valid ? 0 : 1);
  if (response) {
    attempts.add(1);
    count(kind);
    latency.add(response.timings.duration);
  }
  check(response, { 'expected status and response': () => valid }, { kind });
}

export function seed(action) {
  try {
    action();
    setupFailures.add(0);
  } catch (error) {
    setupFailures.add(1);
    if (execIndex() < 10) console.error(String(error));
  }
}

export const execIndex = () => exec.scenario.iterationInTest;

export function requireStatus(response, expected, name) {
  if (response.status !== expected) {
    throw new Error(`${name}: expected HTTP ${expected}, got ${response.status}`);
  }
  return response.json();
}

export const json = (response) => {
  try {
    return response.json();
  } catch (_) {
    return null;
  }
};

export function summary(data, kinds) {
  if (mode !== 'steady') return {};
  const metric = (name, field) => data.metrics[name]?.values[field] ?? 0;
  const requests = metric('pc2_attempts', 'count');
  const success = metric('pc2_successes', 'count');
  const dropped = metric('dropped_iterations', 'count');
  const duration = data.state.testRunDurationMs / 1000;
  const errors = (metric('pc2_failures', 'count') + dropped) / planned;
  const getLatency = (p) => metric('pc2_latency', p);
  const counts = Object.fromEntries(kinds.map((kind) => [kind, metric(`pc2_kind{kind:${kind}}`, 'count')]));
  const pc2 = {
    label, offered: rate, achieved: duration > 0 ? success / duration : 0, requests,
    p50: getLatency('med'), p95: getLatency('p(95)'), p99: getLatency('p(99)'), max: getLatency('max'),
    errors, dropped, maxVus: metric('vus_max', 'max'),
    counts: { ...counts, planned, success, failed: metric('pc2_failures', 'count') },
  };
  const pass = pc2.achieved >= rate * 0.99 && pc2.p99 <= 2000 && errors < 0.01;
  const row = `| ${label} | ${rate} | ${pc2.achieved.toFixed(3)} | ${requests} | ${pc2.p50.toFixed(1)} | ${pc2.p95.toFixed(1)} | ${pc2.p99.toFixed(1)} | ${pc2.max.toFixed(1)} | ${(errors * 100).toFixed(3)}% | ${dropped} | ${pc2.maxVus} | ${pass ? 'PASS' : 'FAIL'} |\n`;
  return {
    stdout: row,
    [`${out}/${label}.json`]: JSON.stringify({ ...data, pc2 }, null, 2),
    [`${out}/${label}.row.md`]: row,
  };
}
