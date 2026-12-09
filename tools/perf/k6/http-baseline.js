// Reusable k6 script for HTTP baselines (T012). Everything is driven by environment variables, so the
// same file serves any TrustSCF HTTP endpoint in later phases (PC-2):
//
//   PROFILE      smoke | steady                          (default steady)
//   BASE_URL     target root, e.g. http://vm-web:8080    (required)
//   TARGET_PATH  request path                            (default /api/runtime)
//   METHOD       GET | POST | PUT ...                    (default GET)
//   BODY         request body for non-GET methods, sent as application/json
//   EXPECT_BODY  substring every 2xx body must contain   (optional)
//   RATE         steady: requests per second (open model, constant-arrival-rate)
//   DURATION     steady: e.g. 30s                        (default 30s)
//   PRE_VUS / MAX_VUS  steady: pre-allocated / max VUs   (default 50 / 400)
//   P95_MS / P99_MS / MAX_ERROR_RATE  pass/fail thresholds (default 200 / 500 / 0.01); the latency
//                  thresholds apply to the steady profile only, smoke checks just errors and bodies
//   MAX_DROP_RATE  steady: share of planned iterations k6 may fail to start (default 0.01). Dropped
//                  iterations mean k6 ran out of VUs because responses slowed down: the offered load
//                  was not delivered, so the step counts as saturated.
//   LABEL        free text copied into the summary row   (default PROFILE-RATE)
//   PRINT_BODY   log one response body in setup()      (optional)
//   OUT_DIR      where handleSummary writes files        (default /results)
//
// Output: <OUT_DIR>/<LABEL>.json (k6 raw summary) and <OUT_DIR>/<LABEL>.row.md (one Markdown table row).
import http from 'k6/http';
import { check } from 'k6';

const env = (name, fallback) => (__ENV[name] !== undefined && __ENV[name] !== '' ? __ENV[name] : fallback);
const num = (name, fallback) => {
  const value = Number(env(name, fallback));
  if (!Number.isFinite(value) || value < 0) {
    throw new Error(`${name} must be a non-negative number, got "${__ENV[name]}"`);
  }
  return value;
};

const PROFILE = env('PROFILE', 'steady');
const BASE_URL = env('BASE_URL', '');
const TARGET_PATH = env('TARGET_PATH', '/api/runtime');
const METHOD = env('METHOD', 'GET').toUpperCase();
const BODY = env('BODY', null);
const EXPECT_BODY = env('EXPECT_BODY', '');
const RATE = num('RATE', 100);
const DURATION = env('DURATION', '30s');
const OUT_DIR = env('OUT_DIR', '/results');
const LABEL = env('LABEL', PROFILE === 'steady' ? `steady-${RATE}` : PROFILE);

if (!BASE_URL) {
  throw new Error('BASE_URL is required, e.g. BASE_URL=http://vm-web:8080');
}
if (PROFILE === 'steady' && RATE < 1) {
  throw new Error('RATE must be >= 1 for the steady profile');
}

const scenarios = {
  smoke: { executor: 'shared-iterations', vus: 1, iterations: 20, maxDuration: '30s' },
  steady: {
    // Open model: k6 starts RATE iterations per second whether or not earlier ones finished, so a slow
    // server shows up as latency and dropped_iterations instead of quietly lowering the offered load.
    executor: 'constant-arrival-rate',
    rate: RATE,
    timeUnit: '1s',
    duration: DURATION,
    preAllocatedVUs: num('PRE_VUS', 50),
    maxVUs: num('MAX_VUS', 400),
  },
};
// Parses k6-style durations such as 30s, 2m, 1m30s, 500ms into seconds.
const seconds = (text) => {
  const parts = String(text).match(/^((\d+)h)?((\d+)m(?!s))?((\d+)s)?((\d+)ms)?$/);
  if (!parts || String(text) === '') {
    throw new Error(`DURATION must look like 30s, 2m or 1m30s, got "${text}"`);
  }
  return Number(parts[2] || 0) * 3600 + Number(parts[4] || 0) * 60 + Number(parts[6] || 0) + Number(parts[8] || 0) / 1000;
};

if (!scenarios[PROFILE]) {
  throw new Error(`PROFILE must be one of ${Object.keys(scenarios).join(', ')}, got "${PROFILE}"`);
}

const thresholds = {
  http_req_failed: [`rate<${num('MAX_ERROR_RATE', 0.01)}`],
  checks: ['rate>0.99'],
};
// Latency and drop thresholds belong to the benchmark only. The smoke profile doubles as the wrapper's
// readiness probe (often against another endpoint), so tight P95_MS/P99_MS must not block readiness.
if (PROFILE === 'steady') {
  thresholds.http_req_duration = [`p(95)<${num('P95_MS', 200)}`, `p(99)<${num('P99_MS', 500)}`];
  const planned = RATE * seconds(DURATION);
  thresholds.dropped_iterations = [`count<=${Math.floor(planned * num('MAX_DROP_RATE', 0.01))}`];
}

export const options = {
  scenarios: { [PROFILE]: scenarios[PROFILE] },
  // Thresholds make the run exit non-zero when breached; the wrapper records that instead of aborting.
  thresholds,
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  discardResponseBodies: EXPECT_BODY === '',
  noConnectionReuse: false,
  userAgent: 'trustscf-perf/1.0',
};

const params = { headers: { 'Content-Type': 'application/json' }, timeout: '10s' };

// PRINT_BODY=1 logs one response body before the run (the wrapper records the target's runtime with it).
export function setup() {
  if (env('PRINT_BODY', '') !== '') {
    console.log(`BODY ${http.get(`${BASE_URL}${TARGET_PATH}`, { responseType: 'text' }).body}`);
  }
}

export default function () {
  const res = http.request(METHOD, `${BASE_URL}${TARGET_PATH}`, METHOD === 'GET' ? null : BODY, params);
  // One combined check per response: with two separate checks an always-passing status check would
  // dilute body failures in the aggregate `checks` rate (15 bad bodies in 1000 responses = 99.25%).
  check(res, {
    'response ok': (r) =>
      r.status >= 200 &&
      r.status < 300 &&
      (EXPECT_BODY === '' || (typeof r.body === 'string' && r.body.includes(EXPECT_BODY))),
  });
}

const metric = (data, name, stat) =>
  data.metrics[name] && data.metrics[name].values[stat] !== undefined ? data.metrics[name].values[stat] : 0;
const ms = (v) => v.toFixed(1);

export function handleSummary(data) {
  const reqs = metric(data, 'http_reqs', 'count');
  const rps = metric(data, 'http_reqs', 'rate');
  const failed = metric(data, 'http_req_failed', 'rate');
  const dropped = metric(data, 'dropped_iterations', 'count');
  const maxVus = metric(data, 'vus_max', 'max');
  const d = (stat) => ms(metric(data, 'http_req_duration', stat));
  const breached = Object.values(data.metrics).some(
    (m) => m.thresholds && Object.values(m.thresholds).some((t) => !t.ok),
  );
  const offered = PROFILE === 'steady' ? String(RATE) : '-';
  const row =
    `| ${LABEL} | ${offered} | ${rps.toFixed(0)} | ${reqs} | ${d('med')} | ${d('p(95)')} | ${d('p(99)')} | ` +
    `${d('max')} | ${(failed * 100).toFixed(2)}% | ${dropped} | ${maxVus} | ${breached ? 'FAIL' : 'PASS'} |\n`;
  const text =
    `\n[${LABEL}] offered=${offered}/s achieved=${rps.toFixed(1)}/s reqs=${reqs} ` +
    `p50=${d('med')}ms p95=${d('p(95)')}ms p99=${d('p(99)')}ms max=${d('max')}ms ` +
    `errors=${(failed * 100).toFixed(2)}% dropped=${dropped} vus_max=${maxVus} thresholds=${breached ? 'FAIL' : 'PASS'}\n`;
  return {
    stdout: text,
    [`${OUT_DIR}/${LABEL}.json`]: JSON.stringify(data, null, 2),
    [`${OUT_DIR}/${LABEL}.row.md`]: row,
  };
}
