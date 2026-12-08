# version-matrix spike (T003)

One-off verification project: proves the JDK 25 framework matrix in
[ADR-001](../../docs/adr/0001-build-tool-and-version-matrix.md) compiles, starts and is healthy.
Services must never depend on anything here.

| Module | What it proves | Tests |
|---|---|---|
| `vm-web` | Spring Boot 4.0 web + actuator, virtual threads on JDK 25 | `VmWebApplicationTest` |
| `vm-cloud` | Spring Cloud 2025.1 + Spring Cloud Alibaba Nacos discovery/config | `VmCloudApplicationTest` (no Nacos), `NacosRoundTripIT` (real Nacos 3.1.1 via Testcontainers) |
| `vm-ai` | Spring AI 2.0 OpenAI auto-configuration + `ChatClient` over the OpenAI protocol (in-process stub, no real model) | `VmAiApplicationTest` |

Run from the repository root:

```bash
make verify                                   # unit-level tests only
make test-integration                         # also NacosRoundTripIT; needs Docker, remote/CI host only
./mvnw -pl spikes/version-matrix/vm-cloud -am verify   # one module
```

`NacosRoundTripIT` pulls `nacos/nacos-server:v3.1.1`; override with `-Dnacos.image=<mirror>/nacos-server:v3.1.1`
where Docker Hub is slow or blocked.
