// See common.js for environment variables. MODE=seed builds read samples, MODE=fixtures
// builds an equal number of PLACED, SHIPPED and CREATED fallback fixtures.
import { count, execIndex, json, mode, prefix, record, request, requireStatus, scenarioOptions, seed, state, summary } from './common.js';

const kinds = ['order', 'shipment', 'receipt', 'confirmation', 'read_order', 'read_receivable', 'replay', 'backup', 'no_fixture'];
export const options = scenarioOptions(kinds);
const api = '/api/scf';
const buyer = 'perf-buyer';
const supplier = 'perf-supplier';
const orderBody = { buyerId: buyer, supplierId: supplier, sku: 'FIXTURE', quantity: 20, unitPrice: 10 };

function call(kind, id, key, replay = false) {
  const headers = { 'X-Caller-Id': kind === 'shipment' ? supplier : buyer,
    'X-Caller-Roles': kind === 'shipment' ? 'SUPPLIER' : 'BUYER' };
  if (key) headers['Idempotency-Key'] = key;
  switch (kind) {
    case 'order': return request('POST', `${api}/orders`, replay ? replay.body : orderBody, headers);
    case 'shipment': return request('POST', `${api}/orders/${id}/shipment`, null, headers, 'shipment');
    case 'receipt': return request('POST', `${api}/orders/${id}/receipt`, { receivedQuantity: 20 }, headers, 'receipt');
    case 'confirmation': return request('POST', `${api}/receivables/${id}/confirmation`, null, headers, 'confirmation');
    case 'read_order': return request('GET', `${api}/orders/${id}`, null, headers, 'read_order');
    default: return request('GET', `${api}/receivables/${id}`, null, headers, 'read_receivable');
  }
}

function bootstrap() {
  const index = execIndex();
  const stage = mode === 'seed' ? 2 : index % 3;
  const key = `${prefix}-${index}`;
  const order = requireStatus(call('order', null, `${key}-order`), 201, 'place fixture');
  if (stage >= 1) requireStatus(call('shipment', order.id, `${key}-ship`), 200, 'ship fixture');
  const receipt = stage === 2
    ? requireStatus(call('receipt', order.id, `${key}-receipt`), 200, 'receive fixture') : null;
  if (mode === 'seed') {
    state('save', { samples: { 'seed-read': { order: order.id, receivable: receipt.receivable.id } } });
  } else {
    const queue = ['backup-shipment', 'backup-receipt', 'backup-confirmation'][stage];
    state('save', { queues: { [queue]: receipt ? receipt.receivable.id : order.id } });
  }
}

function responseId(kind, body) {
  return kind === 'receipt' ? body?.receivable?.id : body?.id;
}

function write(kind) {
  const fixture = state('scf-write', { key: kind, replay: Math.random() < 0.05 });
  if (fixture.replay) {
    const original = fixture.replay;
    const response = call(kind, original.id, original.key, original);
    const valid = response.status === 200 && response.headers['Idempotent-Replayed'] === 'true'
      && Boolean(original.resultId) && responseId(kind, json(response)) === original.resultId;
    count('replay');
    record(kind, response, valid);
    return;
  }
  if (kind !== 'order' && !fixture.value) {
    count('no_fixture');
    record(kind, null, false);
    return;
  }
  if (fixture.backup) count('backup');
  const key = `${prefix}-${execIndex()}-${kind}`;
  const response = call(kind, fixture.value, key);
  const next = { order: 'shipment', shipment: 'receipt', receipt: 'confirmation' }[kind];
  const resultId = responseId(kind, json(response));
  const valid = response.status === (kind === 'order' ? 201 : 200) && Boolean(resultId);
  if (valid) {
    const samples = { [`replay-${kind}`]: { id: fixture.value, key, body: orderBody, resultId } };
    state('save', { samples, queues: next ? { [next]: resultId } : {} });
  }
  record(kind, response, valid);
}

export default function () {
  if (mode === 'seed' || mode === 'fixtures') {
    seed(bootstrap);
    return;
  }
  const choice = Math.random();
  if (choice < 0.60) {
    write(kinds[Math.floor(choice / 0.15)]);
    return;
  }
  const kind = choice < 0.80 ? 'read_order' : 'read_receivable';
  const sample = state('sample', { key: 'seed-read' }).value;
  const id = sample?.[kind === 'read_order' ? 'order' : 'receivable'];
  if (!id) {
    count('no_fixture');
    record(kind, null, false);
    return;
  }
  const response = call(kind, id);
  record(kind, response, response.status === 200 && json(response)?.id === id);
}

export const handleSummary = (data) => summary(data, kinds);
