import { ApiError, BROKEN_STREAM_PROBLEM } from './problem'

/** One server-sent event. `EventSource` cannot be used: it only sends GETs, without an Authorization header. */
export interface ServerEvent {
  /** 'message' when the server gave no name. */
  name: string
  data: string
}

function parse(block: string): ServerEvent | null {
  let name = 'message'
  const data: string[] = []
  for (const line of block.split('\n')) {
    const colon = line.indexOf(':')
    // No colon: a field without a value. A leading colon: a comment (keep-alive).
    const field = colon < 0 ? line : line.slice(0, colon)
    const value = colon < 0 ? '' : line.slice(colon + 1).replace(/^ /, '')
    if (field === 'event') name = value
    else if (field === 'data') data.push(value)
  }
  return data.length === 0 ? null : { name, data: data.join('\n') }
}

/** Reads a whole event stream, calling back for each event as soon as it is complete. */
export async function readEvents(body: ReadableStream<Uint8Array>, onEvent: (event: ServerEvent) => void): Promise<void> {
  const reader = body.getReader()
  // Streaming mode: a character cut in two by the network is put together again.
  const decoder = new TextDecoder()
  let buffer = ''
  try {
    for (;;) {
      let chunk: ReadableStreamReadResult<Uint8Array>
      try {
        chunk = await reader.read()
      } catch {
        throw new ApiError({ ...BROKEN_STREAM_PROBLEM })
      }
      if (chunk.done) return // An event without its closing blank line is incomplete and dropped.
      buffer = (buffer + decoder.decode(chunk.value, { stream: true })).replace(/\r\n/g, '\n')
      for (let end = buffer.indexOf('\n\n'); end >= 0; end = buffer.indexOf('\n\n')) {
        const event = parse(buffer.slice(0, end))
        buffer = buffer.slice(end + 2)
        if (event) onEvent(event)
      }
    }
  } finally {
    // After a normal end this does nothing; after a failing callback it closes the connection.
    reader.cancel().catch(() => undefined)
  }
}
