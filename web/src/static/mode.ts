import type { StaticBackend } from './replay'

/** True in the static build (`vite build --mode static`, T607): no backend, answers replayed from a recording. */
export const STATIC_DEMO = import.meta.env.VITE_STATIC_DEMO === 'true'

let backend: StaticBackend | null = null

export function setStaticBackend(value: StaticBackend): void {
  backend = value
}

/** The replaying backend in the static build, null otherwise. */
export function staticBackend(): StaticBackend | null {
  return backend
}
