/* global SwaggerUIBundle, SwaggerUIStandalonePreset */
// The order of the demo story: gateway-facing services first, the internal model gateway last.
const services = ['scf-core', 'ledger', 'iot-ingest', 'reconcile', 'knowledge', 'risk-agent', 'llm-gateway']

SwaggerUIBundle({
  urls: services.map((name) => ({ name, url: `specs/${name}.json` })),
  dom_id: '#swagger-ui',
  presets: [SwaggerUIBundle.presets.apis, SwaggerUIStandalonePreset],
  layout: 'StandaloneLayout',
  deepLinking: true,
  // Nothing answers here, so no "Try it out" button.
  supportedSubmitMethods: [],
  validatorUrl: null,
  defaultModelsExpandDepth: 0,
  displayRequestDuration: false,
})
