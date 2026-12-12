// See common.js for environment variables. The permanent fixed prompt is primed in warmup setup.
// All gateway paths use the local PC-2 upstream; this script loads no credentials.
import { execIndex, json, mode, prefix, record, request, scenarioOptions, summary } from './common.js';

const kinds = ['chat_miss', 'chat_hit', 'embedding'];
export const options = scenarioOptions(kinds);
const headers = { 'X-Caller-Id': 'perf-s4' };

function chat(prompt, kind) {
  return request('POST', '/v1/chat/completions', {
    model: 'qwen/qwen-plus', temperature: 0, messages: [{ role: 'user', content: prompt }],
  }, headers, kind);
}

export function setup() {
  if (mode === 'warmup') {
    const response = chat('PC-2 fixed prompt', 'prime');
    if (response.status !== 200 || !json(response)?.choices?.[0]?.message?.content) {
      throw new Error(`Cache prime failed (HTTP ${response.status})`);
    }
  }
}

export default function () {
  const choice = Math.random();
  if (choice < 0.80) {
    const hit = choice >= 0.60;
    const kind = hit ? 'chat_hit' : 'chat_miss';
    const response = chat(hit ? 'PC-2 fixed prompt' : `PC-2 unique prompt ${prefix}-${execIndex()}`, kind);
    record(kind, response, response.status === 200 && Boolean(json(response)?.choices?.[0]?.message?.content)
      && response.headers['X-Gateway-Cache'] === (hit ? 'hit' : 'miss'));
    return;
  }
  const response = request('POST', '/v1/embeddings', {
    model: 'qwen/text-embedding-v3', input: `PC-2 synthetic embedding ${prefix}-${execIndex()}`,
  }, headers, 'embedding');
  record('embedding', response, response.status === 200 && Array.isArray(json(response)?.data?.[0]?.embedding));
}

export const handleSummary = (data) => summary(data, kinds);
