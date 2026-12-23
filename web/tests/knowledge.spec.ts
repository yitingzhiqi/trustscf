import { describe, expect, it, vi } from 'vitest'
import type { ApiClient, StreamOptions } from '../src/api/client'
import { citationsBySource, knowledge, locate, splitAnswer, type Citation } from '../src/api/knowledge'

function citation(number: number, docId: string, partial: Partial<Citation> = {}): Citation {
  return {
    number, chunkId: `${docId}-c${number}`, docId, version: 1, title: docId, section: '第一条', text: '单价',
    startOffset: 0, endOffset: 2, contentHash: 'h', verification: 'VERIFIED', ...partial,
  }
}

describe('splitAnswer', () => {
  it('turns known [n] markers into citations and leaves the rest as text', () => {
    const cites = [citation(1, 'a'), citation(2, 'b')]
    expect(splitAnswer('单价 75790 元 [1][2]，见附件 [9]。', cites)).toEqual([
      { text: '单价 75790 元 ' }, { cite: 1 }, { cite: 2 }, { text: '，见附件 [9]。' },
    ])
    expect(splitAnswer('[1]', cites)).toEqual([{ cite: 1 }])
    expect(splitAnswer('无法回答', [])).toEqual([{ text: '无法回答' }])
  })
})

describe('citationsBySource', () => {
  it('groups by document version in citation order, one column per source', () => {
    const groups = citationsBySource([
      citation(3, 'contract', { version: 2 }), citation(1, 'contract', { version: 2 }), citation(2, 'policy'),
    ])
    expect(groups.map((g) => [`${g.docId}:v${g.version}`, g.citations.map((c) => c.number)])).toEqual([
      ['contract:v2', [1, 3]], ['policy:v1', [2]],
    ])
  })
})

describe('locate', () => {
  it('cuts the original at the citation offsets and says whether the text is still there', () => {
    const original = '# 合同\n第二条 单价 75790 元/吨。'
    const start = original.indexOf('单价')
    const c = citation(1, 'a', { text: '单价 75790', startOffset: start, endOffset: start + 8 })
    expect(locate(original, c)).toEqual({ before: '# 合同\n第二条 ', passage: '单价 75790', after: ' 元/吨。', exact: true })
    expect(locate(original.replace('75790', '68211'), c).exact).toBe(false)
  })
})

describe('knowledge calls', () => {
  function fakeApi() {
    const request = vi.fn().mockResolvedValue({})
    const stream = vi.fn<(path: string, options: StreamOptions) => Promise<void>>().mockResolvedValue(undefined)
    return { api: { request, stream, login: vi.fn() } as unknown as ApiClient, request, stream }
  }

  it('posts trimmed questions and asks search for its debug output', async () => {
    const { api, request, stream } = fakeApi()
    stream.mockImplementation(async (_path, { onEvent }) => {
      onEvent({ name: 'delta', data: '{"text":"12 "}' })
      onEvent({ name: 'delta', data: '{"text":"元[1]"}' })
      onEvent({ name: 'result', data: '{"answered":true,"answer":"12 元[1]"}' })
    })
    const pieces: string[] = []
    await expect(knowledge.answer(api, '  单价？ ', 'CONTRACT', (p) => pieces.push(p))).resolves
      .toMatchObject({ answered: true, answer: '12 元[1]' })
    expect(pieces).toEqual(['12 ', '元[1]'])
    expect(stream).toHaveBeenCalledWith('/api/knowledge/answer/stream',
      expect.objectContaining({ body: { question: '单价？', docType: 'CONTRACT' } }))
    await knowledge.searchDebug(api, '单价？')
    expect(request.mock.calls).toEqual([
      ['/api/knowledge/search', { method: 'POST', body: { query: '单价？', topK: 8, docType: undefined, debug: true } }],
    ])
  })

  it('never takes a stream without a result for an answer', async () => {
    const { api, stream } = fakeApi()
    stream.mockImplementation(async (_path, { onEvent }) => onEvent({ name: 'delta', data: '{"text":"12"}' }))
    await expect(knowledge.answer(api, '单价？', undefined, () => {})).rejects.toThrow('连接中断')
    stream.mockImplementation(async (_path, { onEvent }) =>
      onEvent({ name: 'error', data: '{"status":503,"title":"Service Unavailable","code":"KNOWLEDGE.ANSWER_UNAVAILABLE"}' }))
    await expect(knowledge.answer(api, '单价？', undefined, () => {})).rejects
      .toMatchObject({ problem: { status: 503, code: 'KNOWLEDGE.ANSWER_UNAVAILABLE' } })
  })

  it('refuses empty or overlong questions before calling', async () => {
    const { api, request, stream } = fakeApi()
    await expect(knowledge.answer(api, '   ', undefined, () => {})).rejects.toThrow()
    await expect(knowledge.answer(api, 'x'.repeat(501), undefined, () => {})).rejects.toThrow()
    expect(request).not.toHaveBeenCalled()
    expect(stream).not.toHaveBeenCalled()
  })

  it('reads originals as text from validated document versions', async () => {
    const { api, request } = fakeApi()
    await knowledge.content(api, 'contract-purchase-0001', 2)
    await knowledge.verify(api, 'contract-purchase-0001', 2)
    expect(request.mock.calls).toEqual([
      ['/api/knowledge/documents/contract-purchase-0001/versions/2/content', { responseType: 'text' }],
      ['/api/knowledge/documents/contract-purchase-0001/versions/2/verification'],
    ])
    expect(() => knowledge.content(api, '../etc', 1)).toThrow()
    expect(() => knowledge.verify(api, 'a', 0)).toThrow()
  })
})
