declare module '*.vue' {
  import type { DefineComponent } from 'vue'
  const component: DefineComponent<object, object, unknown>
  export default component
}

interface ImportMetaEnv {
  /** 'true' in the static build (`--mode static`, T607). */
  readonly VITE_STATIC_DEMO?: string
}
