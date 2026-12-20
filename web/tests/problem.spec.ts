import { describe, expect, it } from 'vitest'
import { describeProblem, readProblem } from '../src/api/problem'

describe('readProblem', () => {
  it('ignores fields of the wrong type', async () => {
    const response = new Response('{"title":42,"status":"x","code":"","requestId":null}', { status: 400, statusText: 'Bad Request' })
    expect(await readProblem(response)).toEqual({ status: 400, title: 'Bad Request' })
  })

  it('handles a JSON body that is not an object', async () => {
    expect(await readProblem(new Response('"oops"', { status: 500 }))).toEqual({ status: 500, title: 'HTTP 500' })
  })
})

describe('describeProblem', () => {
  it('lists title, status, code and requestId', () => {
    expect(describeProblem({ status: 404, title: 'Not Found', code: 'COMMON.NOT_FOUND', requestId: 'r1' }))
      .toBe('Not Found · HTTP 404 · COMMON.NOT_FOUND · requestId r1')
    expect(describeProblem({ status: 0, title: '无法连接网关' })).toBe('无法连接网关')
  })
})
