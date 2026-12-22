# Jenkins (configuration as code)

Usage guide (Chinese): [docs/ci-jenkins.md](../../docs/ci-jenkins.md). Pipeline: [`Jenkinsfile`](../../Jenkinsfile).

| File | Purpose |
|---|---|
| `controller.Dockerfile` | Jenkins LTS 2.580.3 (JDK 21) + Docker CLI + plugins + JCasC |
| `plugins.txt` | Plugins for `jenkins-plugin-cli`; pin versions after the first build |
| `casc/jenkins.yaml` | Admin user, permissions, NVD credential, global env, multibranch job `trustscf` (Job DSL) |
| `agent.Dockerfile` | CI agent: Temurin 25 + Temurin 21 + make + git + Docker CLI + Helm + kubectl; Maven comes from `./mvnw` |
| `compose.jenkins.yml` | Controller on the delivery host, UI on loopback only |
| `dependency-check-suppressions.xml` | OWASP Dependency-Check suppressions; every entry needs a reason |

Secrets (`JENKINS_ADMIN_PASSWORD`, `NVD_API_KEY`) come from `.env` through compose; nothing secret is in these files.
