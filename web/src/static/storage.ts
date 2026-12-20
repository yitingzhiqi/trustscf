/** Storage kept in memory, for a sandboxed frame (such as an artifact viewer) where sessionStorage throws. */
export function memoryStorage(): Storage {
  const items = new Map<string, string>()
  return {
    get length() { return items.size },
    clear: () => items.clear(),
    getItem: (key) => items.get(key) ?? null,
    key: (index) => [...items.keys()][index] ?? null,
    removeItem: (key) => { items.delete(key) },
    setItem: (key, value) => { items.set(key, String(value)) },
  }
}

/** Makes `sessionStorage` usable: the pages keep their story state there, and the static demo must not crash without it. */
export function ensureSessionStorage(): Storage {
  try {
    const storage = globalThis.sessionStorage
    storage.setItem('trustscf.probe', '1')
    storage.removeItem('trustscf.probe')
    return storage
  } catch {
    const storage = memoryStorage()
    Object.defineProperty(globalThis, 'sessionStorage', { value: storage, configurable: true })
    return storage
  }
}
