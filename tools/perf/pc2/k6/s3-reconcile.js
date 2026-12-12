// See common.js for environment variables. MODE=seed indexes the already anchored
// and reconciled batches. DOCS_FILE contains 20 clean orders from recon-datagen.
import { count, execIndex, json, mode, prefix, record, request, requireStatus, scenarioOptions, seed, state, summary } from './common.js';

const kinds = ['submit_order', 'submit_receipt', 'submit_invoice', 'submit_payment', 'run_new', 'run_replay', 'read_latest', 'read_discrepancies'];
export const options = scenarioOptions([...kinds, 'new_run_success'], { 'pc2_kind{kind:new_run_success}': ['count>0'] });
const documents = JSON.parse(open(__ENV.DOCS_FILE || '/results/recon-fixture.json')).documents;

const path = (batch) => `/api/reconcile/batches/${batch}`;
const runId = (run) => run?.id ?? run?.runId ?? run?.run?.id;
const sample = () => state('sample', { key: 'seed-run' }).value;

function seedRun() {
  const batch = `pc2-seed-${execIndex()}`;
  const run = requireStatus(request('GET', `${path(batch)}/runs/latest`, null, {}, 'seed_latest'), 200, 'find seed run');
  if (!runId(run)) throw new Error('Seed reconciliation did not return a run ID');
  state('save', { samples: { 'seed-run': { batch, id: runId(run) } } });
}

function submit() {
  const index = state('recon-document').index;
  const order = Math.floor(index / 4) % 20;
  const type = index % 4;
  const batch = `${prefix}-${Math.floor(index / 80)}`;
  const kind = kinds[type];
  const template = documents[order * 4 + type];
  const document = { ...template };
  for (const field of ['docNo', 'orderNo', 'invoiceNo']) {
    if (template[field] !== null) document[field] = `${batch}-${template[field]}`;
  }
  const response = request('POST', `${path(batch)}/documents`, { documents: [document] }, {}, kind);
  const valid = response.status === 201;
  if (valid) state('save', { completedBatch: batch });
  record(kind, response, valid);
}

function run() {
  const fixture = state('recon-run');
  const batch = fixture.fresh ? fixture.value : fixture.value?.batch;
  const kind = fixture.fresh ? 'run_new' : 'run_replay';
  if (!batch) {
    record(kind, null, false);
    return;
  }
  const response = request('POST', `${path(batch)}/runs`, null, { 'Idempotency-Key': `${prefix}-${execIndex()}` }, kind);
  const result = json(response);
  const valid = response.status === (fixture.fresh ? 201 : 200) && Boolean(runId(result));
  if (valid && fixture.fresh) {
    state('save', { samples: { 'current-run': { batch, id: runId(result) } } });
  }
  if (valid && fixture.fresh) count('new_run_success');
  record(kind, response, valid);
}

export default function () {
  if (mode === 'seed') {
    seed(seedRun);
    return;
  }
  const choice = Math.random();
  if (choice < 0.70) {
    submit();
  } else if (choice < 0.80) {
    run();
  } else {
    const fixture = state('sample', { key: 'current-run' }).value || sample();
    const kind = choice < 0.90 ? 'read_latest' : 'read_discrepancies';
    if (!fixture) {
      record(kind, null, false);
      return;
    }
    const url = kind === 'read_latest' ? `${path(fixture.batch)}/runs/latest` : `/api/reconcile/runs/${fixture.id}`;
    const response = request('GET', url, null, {}, kind);
    record(kind, response, response.status === 200 && runId(json(response)) === fixture.id);
  }
}

export const handleSummary = (data) => summary(data, [...kinds, 'new_run_success']);
