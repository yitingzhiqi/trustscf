import fixtures from './fixtures.json'
import { setStaticBackend } from './mode'
import { createStaticBackend, type Fixtures, type StaticBackend } from './replay'
import { ensureSessionStorage } from './storage'

/** Loaded only by the static build: the recording is a chunk of its own, never part of the normal pages. */
export function installStaticDemo(): StaticBackend {
  const storage = ensureSessionStorage()
  const backend = createStaticBackend(fixtures as Fixtures, Date.now, storage)
  setStaticBackend(backend)
  return backend
}
