/**
 * Adds the API reference (T613, ADR-0037) to the static site: Swagger UI plus the committed docs/api/*.json,
 * copied into dist-static/api-docs. Runs after `vite build --mode static`; nothing is fetched from a CDN.
 */
import { copyFileSync, cpSync, mkdirSync, readdirSync, readFileSync, rmSync } from 'node:fs'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

const web = resolve(dirname(fileURLToPath(import.meta.url)), '..')
const specs = resolve(web, '../docs/api')
const swagger = join(web, 'node_modules/swagger-ui-dist')
const out = join(web, 'dist-static/api-docs')

const documents = readdirSync(specs).filter((name) => name.endsWith('.json')).sort()
const listed = [...readFileSync(join(web, 'api-docs/page.js'), 'utf8').match(/const services = \[(.*)\]/)[1].matchAll(/'([^']+)'/g)]
  .map((match) => `${match[1]}.json`)
  .sort()
if (documents.join() !== listed.join()) {
  throw new Error(`web/api-docs/page.js lists [${listed}], docs/api holds [${documents}]`)
}

rmSync(out, { recursive: true, force: true })
mkdirSync(join(out, 'specs'), { recursive: true })
cpSync(join(web, 'api-docs'), out, { recursive: true })
for (const file of ['swagger-ui.css', 'swagger-ui-bundle.js', 'swagger-ui-standalone-preset.js', 'LICENSE', 'NOTICE']) {
  copyFileSync(join(swagger, file), join(out, file))
}
for (const name of documents) {
  copyFileSync(join(specs, name), join(out, 'specs', name))
}
