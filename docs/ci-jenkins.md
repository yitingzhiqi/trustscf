# CI：Jenkins 流水线使用说明（T009）

流水线定义在仓库根目录 `Jenkinsfile`，Jenkins 本身的配置全部在 `deploy/jenkins/`（配置即代码），重建 Jenkins 不需要在网页上点任何东西。

## 1. 结构

```
GitHub（公开仓库） ←每 5 分钟扫描─ Jenkins 控制器（远程交付主机，仅 127.0.0.1:8080）
                                     │ 经宿主机 Docker socket 启动兄弟容器
                                     ▼
                         CI agent 容器（JDK 25 + JDK 21 + make + Docker CLI + Helm + kubectl）
                         ├─ make verify / make verify-flink（并行）
                         ├─ make test-integration(-flink)（Testcontainers 起依赖）
                         ├─ make dependency-scan（OWASP Dependency-Check）
                         ├─ docker build 三个服务镜像与 Flink 镜像
                         └─ helm upgrade 到远程 k3s（main，T010）
```

| 阶段 | 命令 | 何时运行 | 失败即阻止合并 |
|---|---|---|---|
| Agent image | `docker build deploy/jenkins/agent.Dockerfile` | 每次（有层缓存） | 是 |
| Verify：Services (JDK 25) | `make verify` | 每次 | 是 |
| Verify：Flink job (JDK 21) | `make verify-flink` | 每次，与上面并行 | 是 |
| Integration tests | `make test-integration`、`make test-integration-flink` | main 与 PR | 是 |
| Dependency scan | `make dependency-scan`（CVSS ≥ 7 失败） | 每次 | 是 |
| Images | `make service-image` 打 ledger、scf-core、gateway-edge 镜像，`docker build` Flink 作业镜像 | 每次 | 是 |
| Deploy (dev) | 推送镜像到 `IMAGE_REGISTRY`（建议 GitHub 的 GHCR），逐个 `make k8s-deploy`（冒烟失败自动回滚），最后 `make k8s-smoke` 经网关走一笔订单 | main 且 `DEPLOY_ENABLED=true`（T010） | 是 |

流水线只调用 `make` 目标，CI 不自带构建逻辑：开发者本地跑过的命令，CI 跑的是同一套。

GitHub 上另有公开的 `ci` 工作流（`.github/workflows/ci.yml`，T608），跑与 Verify 阶段相同的检查，其中服务作业用 `make coverage`（即 `make verify` 加覆盖率统计，T609，ADR-0032），main 上再把徽章推到 `badges` 分支。`.github/workflows/dependency-scan.yml`（T609）每周一以及 PR 改到 POM 时跑 `make dependency-scan`，不需要 Key。集成测试与镜像构建仍只在 Jenkins。

## 2. 首次部署（在远程交付主机上，由你执行）

1. 准备 `.env`（不提交），至少包含：
   - `JENKINS_ADMIN_PASSWORD`：管理员密码（强口令）
   - `NVD_API_KEY`（可选）：在 NVD 官网免费申请的 API Key。留空时扫描改读 NVD 公开数据文件（T609）
   - `GITHUB_TOKEN`：GitHub fine-grained 令牌，Repository access 选 Public repositories（只读），不勾其他权限。匿名访问每小时只有 60 次，一次分支扫描就用完
   - `DOCKER_GID`：`getent group docker | cut -d: -f3`
   - `DEPLOY_ENABLED`、`IMAGE_REGISTRY`、`IMAGE_PULL_SECRET`（可选）：打开部署阶段时才需要，见 [Kubernetes 部署](k8s-deploy.md)第 5 节
   - `REGISTRY_MIRROR`（可选）：镜像仓库前缀，以 `/` 结尾；留空表示直接用 Docker Hub
2. 一次性初始化 Maven 缓存卷（agent 以 uid 1000 运行）：
   ```bash
   docker volume create trustscf-maven
   docker run --rm -v trustscf-maven:/var/maven <镜像源>/alpine:3 chown -R 1000:1000 /var/maven
   ```
3. 主机开了 ufw（默认拒绝入站）时，放行 docker0 网段到宿主机：
   ```bash
   sudo ufw allow in on docker0 from 172.17.0.0/16 comment 'CI agent to Testcontainers ports via host-gateway'
   ```
   原因：agent 容器经 `host.docker.internal`（即 docker0 网关）访问 Testcontainers 映射到宿主机的端口，这段流量走宿主机 INPUT 链，被 ufw 拦下后所有集成测试都报 `Could not connect to Ryuk`。规则只放行本机容器网段，公网入站仍只有 22。
4. 启动：`docker compose --env-file .env -f deploy/jenkins/compose.jenkins.yml up -d --build`
5. 访问：本机执行 `ssh -N -L 8080:127.0.0.1:8080 <交付主机>`，浏览器打开 http://localhost:8080，用 admin 登录。多分支任务 `trustscf` 已由 JCasC 建好。
6. 锁定插件版本：首次构建成功后执行
   `docker run --rm trustscf/jenkins-controller:dev jenkins-plugin-cli --list --output txt`，把结果写回 `deploy/jenkins/plugins.txt` 并提交。

基础镜像默认从 Docker Hub 拉取（dev-aws 可以直连）。换到拉不到 Docker Hub 的主机时，用 `--build-arg` 或 `REGISTRY_MIRROR` 指向镜像源即可，用到的镜像有：`jenkins/jenkins:2.580.3-lts-jdk21`、`eclipse-temurin:25.0.5.1_2-jdk-noble`、`eclipse-temurin:25.0.5.1_2-jre-noble`、`eclipse-temurin:21.0.13.1_2-jdk-noble`、`docker:29.10-cli`、`alpine/helm:4.3.2`、`rancher/kubectl:v1.33.6`、`maven:3.9.11-eclipse-temurin-21`、`flink:2.2.1-java21`。

## 3. 为什么这样设计

- **轮询而不是 Webhook**：AGENTS.md 5.1 要求 Jenkins 不暴露公网，GitHub 的 Webhook 打不进来，所以每 5 分钟扫描一次分支和 PR。代价是最多 5 分钟延迟。匿名访问 GitHub API 每小时只有 60 次，一次扫描就要几十次请求；限流策略设为 `ThrottleOnOver`（用完才等），所以配了只读令牌（每小时 5000 次）。
- **在容器 agent 里构建**：控制器只装 Jenkins 和 Docker CLI；JDK、Maven（经 `./mvnw`）都在 agent 镜像里，并且 agent 镜像的定义在仓库中，改 JDK 版本走 PR。
- **执行节点带标签**：唯一的执行器在控制器上，JCasC 给它打标签 `docker-host` 并设为 EXCLUSIVE（只接明确要求该标签的构建）；`Jenkinsfile` 每个阶段都写明 `label 'docker-host'`，所以流水线能拿到执行器，别的无标签任务抢不到这台可信主机。
- **每次构建一个 agent 镜像标签**：agent 镜像打 `分支-构建号` 标签，同一构建各阶段用同一个镜像，别的构建改不了它；构建结束删掉这个标签，层缓存保留，下次构建不用重编。
- **挂载 Docker socket**：Testcontainers 与镜像构建都需要 Docker。挂 socket 等于给流水线宿主机 root 权限，只适合单人专用的交付主机；以后多人使用应换成 rootless Docker 或 Kubernetes agent。
- **依赖扫描选 OWASP Dependency-Check**：理由见 ADR-0009。

## 4. 资源

Jenkins 控制器限制堆 512 MB，加上构建容器（Maven + 测试）峰值约 2 到 3 GB。dev-aws（2 核 4 GB，常驻组件约 2.6 GB）放不下，需要另一台交付主机。
