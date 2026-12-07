# CI：Jenkins 流水线使用说明（T009）

流水线定义在仓库根目录 `Jenkinsfile`，Jenkins 本身的配置全部在 `deploy/jenkins/`（配置即代码），重建 Jenkins 不需要在网页上点任何东西。

## 1. 结构

```
GitHub（公开仓库） ←每 5 分钟扫描─ Jenkins 控制器（远程交付主机，仅 127.0.0.1:8080）
                                     │ 经宿主机 Docker socket 启动兄弟容器
                                     ▼
                         CI agent 容器（JDK 25 + JDK 21 + make + Docker CLI）
                         ├─ make verify / make verify-flink（并行）
                         ├─ make test-integration(-flink)（Testcontainers 起依赖）
                         ├─ make dependency-scan（OWASP Dependency-Check）
                         ├─ docker build 示例服务镜像与 Flink 镜像
                         └─ helm upgrade 到远程 k3s（main，T010）
```

| 阶段 | 命令 | 何时运行 | 失败即阻止合并 |
|---|---|---|---|
| Agent image | `docker build deploy/jenkins/agent.Dockerfile` | 每次（有层缓存） | 是 |
| Verify：Services (JDK 25) | `make verify` | 每次 | 是 |
| Verify：Flink job (JDK 21) | `make verify-flink` | 每次，与上面并行 | 是 |
| Integration tests | `make test-integration`、`make test-integration-flink` | main 与 PR | 是 |
| Dependency scan | `make dependency-scan`（CVSS ≥ 7 失败） | 每次 | 是 |
| Images | `docker build` 示例服务 `vm-web` 与 Flink 作业镜像 | 每次 | 是 |
| Deploy (dev) | 推送 vm-web 镜像到 ACR，`helm upgrade --install` 到 k3s，`helm test` | main 且 `DEPLOY_ENABLED=true`（T010） | 是 |

流水线只调用 `make` 目标，CI 不自带构建逻辑：开发者本地跑过的命令，CI 跑的是同一套。

## 2. 首次部署（在远程交付主机上，由你执行）

1. 准备 `.env`（不提交），至少包含：
   - `JENKINS_ADMIN_PASSWORD`：管理员密码（强口令）
   - `NVD_API_KEY`：在 NVD 官网免费申请的 API Key（没有它首次下载漏洞库要数小时）
   - `DOCKER_GID`：`getent group docker | cut -d: -f3`
   - `REGISTRY_MIRROR`（可选）：ACR 镜像前缀，例如 `registry.cn-guangzhou.aliyuncs.com/trustscf/`
2. 一次性初始化 Maven 缓存卷（agent 以 uid 1000 运行）：
   ```bash
   docker volume create trustscf-maven
   docker run --rm -v trustscf-maven:/var/maven <镜像源>/alpine:3 chown -R 1000:1000 /var/maven
   ```
3. 启动：`docker compose --env-file .env -f deploy/jenkins/compose.jenkins.yml up -d --build`
4. 访问：本机执行 `ssh -N -L 8080:127.0.0.1:8080 <交付主机>`，浏览器打开 http://localhost:8080，用 admin 登录。多分支任务 `trustscf` 已由 JCasC 建好。
5. 锁定插件版本：首次构建成功后执行
   `docker run --rm trustscf/jenkins-controller:dev jenkins-plugin-cli --list --output txt`，把结果写回 `deploy/jenkins/plugins.txt` 并提交。

国内主机拉不到 Docker Hub：`controller.Dockerfile`、`agent.Dockerfile` 的基础镜像都可以用 `--build-arg` 换成 ACR 地址，需要加入 T005 的镜像同步清单：`jenkins/jenkins:2.580.3-lts-jdk21`、`eclipse-temurin:25.0.5.1_2-jdk-noble`、`eclipse-temurin:25.0.5.1_2-jre-noble`、`eclipse-temurin:21.0.13.1_2-jdk-noble`、`docker:29.10-cli`、`maven:3.9.11-eclipse-temurin-21`、`flink:2.2.1-java21`，以及集成测试用到的 `mysql:8.4`、`redis:7.4`、`apache/kafka:4.1.1`、`clickhouse/clickhouse-server:25.8`、Nacos 镜像。

## 3. 为什么这样设计

- **轮询而不是 Webhook**：AGENTS.md 5.1 要求 Jenkins 不暴露公网，GitHub 的 Webhook 打不进来，所以每 5 分钟扫描一次分支和 PR。代价是最多 5 分钟延迟。
- **在容器 agent 里构建**：控制器只装 Jenkins 和 Docker CLI；JDK、Maven（经 `./mvnw`）都在 agent 镜像里，并且 agent 镜像的定义在仓库中，改 JDK 版本走 PR。
- **挂载 Docker socket**：Testcontainers 与镜像构建都需要 Docker。挂 socket 等于给流水线宿主机 root 权限，只适合单人专用的交付主机；以后多人使用应换成 rootless Docker 或 Kubernetes agent。
- **依赖扫描选 OWASP Dependency-Check**：理由见 ADR-0009。

## 4. 资源

Jenkins 控制器限制堆 512 MB，加上构建容器（Maven + 测试）峰值约 2 到 3 GB。2 核 2 GB 的试用服务器跑不动，需要放到环境文档里的“主机 B（交付）”或按量机器上。
