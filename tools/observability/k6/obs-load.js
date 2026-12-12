import http from 'k6/http';
import exec from 'k6/execution';
import { check } from 'k6';

const scf = 'http://scf-core:8080/api/scf/orders';
const reconcile = 'http://reconcile:8080/api/reconcile/batches';
const gateway = 'http://llm-gateway:8080/v1';
const buyer = { 'X-Caller-Id': 'obs-buyer', 'X-Caller-Roles': 'BUYER' };
const caller = { 'X-Caller-Id': 'obs-k6' };
const runId = Date.now().toString(36);

export const options = {
  scenarios: Object.fromEntries(['writeOrder', 'readOrder', 'submitDocument', 'chat', 'embed'].map((name) => [
    name, { executor: 'constant-arrival-rate', exec: name, rate: 2, timeUnit: '1s',
      duration: '11m', preAllocatedVUs: 4, maxVUs: 16 },
  ])),
};

function request(method, url, body, headers, id, expectedStatuses, scenario = exec.scenario.name) {
  const response = http.request(method, url, body === null ? null : JSON.stringify(body), {
    headers: { 'Content-Type': 'application/json', 'X-Request-Id': id, ...headers },
    redirects: 0,
    timeout: '10s',
  });
  console.log(JSON.stringify({ requestId: id, status: response.status, scenario }));
  if (expectedStatuses) {
    check(response, { 'request accepted': (res) => expectedStatuses.includes(res.status) });
  }
  return response;
}

function requestId() {
  return `obs-${runId}-${exec.scenario.name}-${exec.scenario.iterationInTest}`;
}

function placeOrder(id, scenario) {
  return request('POST', scf, {
    buyerId: 'obs-buyer', supplierId: 'obs-supplier', sku: 'obs-fruit', quantity: 8,
    unitPrice: 10, currency: 'CNY', batchNo: id,
  }, { ...buyer, 'Idempotency-Key': id }, id, [201], scenario);
}

export function setup() {
  const response = placeOrder(`obs-${runId}-seed`, 'setup');
  if (response.status !== 201) {
    throw new Error(`SCF seed order failed with status ${response.status}`);
  }
  return { orderId: response.json('id') };
}

export function writeOrder() {
  placeOrder(requestId());
}

export function readOrder(data) {
  request('GET', `${scf}/${data.orderId}`, null, buyer, requestId(), [200]);
}

export function submitDocument() {
  const id = requestId();
  request('POST', `${reconcile}/${id}/documents`, {
    documents: [{ docType: 'INVOICE', docNo: id, sourceParty: 'SELLER', orderNo: id,
      quantity: 8, amount: 80, currency: 'CNY', issuedOn: '2026-01-01' }],
  }, {}, id, [201]);
}

export function chat() {
  request('POST', `${gateway}/chat/completions`, {
    model: 'qwen/qwen-plus', messages: [{ role: 'user', content: 'Synthetic drill message' }],
  }, caller, requestId(), [200]);
}

export function embed() {
  request('POST', `${gateway}/embeddings`, {
    model: 'qwen/text-embedding-v3', input: 'Synthetic drill input',
  }, caller, requestId());
}
