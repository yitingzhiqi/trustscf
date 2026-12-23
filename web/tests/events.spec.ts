import { describe, expect, it, vi } from 'vitest'
import { createApiClient } from '../src/api/client'
import { readEvents, type ServerEvent } from '../src/api/events'

function streamOf(chunks: Uint8Array[], end: (c: ReadableStreamDefaultController<Uint8Array>) => void = (c) => c.close()) {
  return new ReadableStream<Uint8Array>({
    start(controller) {
      chunks.forEach((chunk) => controller.enqueue(chunk))
      end(controller)
    },
  })
}

async function read(text: string, size: number): Promise<ServerEvent[]> {
  const bytes = new TextEncoder().encode(text)
  const chunks: Uint8Array[] = []
  for (let i = 0; i < bytes.length; i += size) chunks.push(bytes.slice(i, i + size))
  const events: ServerEvent[] = []
  await readEvents(streamOf(chunks), (e) => events.push(e))
  return events
}

describe('readEvents', () => {
  it.each([1, 2, 5, 1000])('puts events together from pieces of %d bytes', async (size) => {
    const expected = [
      { name: 'delta', data: '{"text":"单价😀"}' }, { name: 'message', data: 'a\nb' }, { name: 'result', data: '' },
    ]
    const text = ': keep-alive\n\nevent: delta\ndata: {"text":"单价😀"}\n\ndata:a\ndata: b\nid: 7\n\nevent: result\ndata\n\n'
    expect(await read(text, size)).toEqual(expected)
    expect(await read(text.replace(/\n/g, '\r\n'), size)).toEqual(expected)
  })

  it('drops an event that was cut off', async () => {
    expect(await read('data: 1\n\ndata: 2\n', 1000)).toEqual([{ name: 'message', data: '1' }])
  })

  it('reports a lost connection, and closes it when the callback fails', async () => {
    const lost = streamOf([], (c) => c.error(new TypeError('network error')))
    await expect(readEvents(lost, () => {})).rejects.toThrow('连接中断')

    const cancel = vi.fn()
    const endless = new ReadableStream<Uint8Array>({
      start: (c) => c.enqueue(new TextEncoder().encode('data: 1\n\n')),
      cancel,
    })
    await expect(readEvents(endless, () => { throw new Error('stop') })).rejects.toThrow('stop')
    expect(cancel).toHaveBeenCalled()
  })
})

describe('ApiClient.stream', () => {
  it('posts with the token and the signal, and hands over the events', async () => {
    const fetch = vi.fn<typeof globalThis.fetch>().mockResolvedValue(new Response('data: 1\n\n'))
    const api = createApiClient({ token: () => 'tok', onUnauthorized: vi.fn(), fetch })
    const { signal } = new AbortController()
    const events: ServerEvent[] = []
    await api.stream('/api/x', { body: { a: 1 }, signal, onEvent: (e) => events.push(e) })
    expect(events).toEqual([{ name: 'message', data: '1' }])
    expect(fetch).toHaveBeenCalledWith('/api/x', expect.objectContaining({ method: 'POST', body: '{"a":1}', signal }))
    expect((fetch.mock.calls[0]![1]!.headers as Record<string, string>).Authorization).toBe('Bearer tok')
    await expect(api.stream('/auth/x', { body: {}, onEvent: () => {} })).rejects.toThrow('/api/')
  })

  it('treats errors before the stream like any other error', async () => {
    const fetch = vi.fn<typeof globalThis.fetch>().mockResolvedValue(
      new Response('{"status":401,"title":"Unauthorized"}', { status: 401 }))
    const onUnauthorized = vi.fn()
    const api = createApiClient({ token: () => 'tok', onUnauthorized, fetch })
    await expect(api.stream('/api/x', { body: {}, onEvent: () => {} })).rejects.toThrow('Unauthorized')
    expect(onUnauthorized).toHaveBeenCalledOnce()
  })
})
