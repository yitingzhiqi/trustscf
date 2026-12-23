# Kubernetes 部署（T010）

用一个通用 Helm chart（`deploy/helm/trustscf-service`）把微服务部署到 k3s 的开发命名空间 `trustscf-dev`。八个服务各有一个 `values-<服务名>.yaml`；流水线默认部署 ledger、scf-core、gateway-edge 三个，构成「网关 → 应收确权 → 存证」的完整调用链。

k3s 只跑在远程交付主机或云端临时会话里，不在个人电脑上跑（AGENTS.md 5.1）。

## 1. 文件

| 文件 | 作用 |
|---|---|
| `deploy/helm/trustscf-service/` | 通用 chart：Deployment、Service、ConfigMap、可选 Ingress、`helm test` 冒烟 |
| `deploy/helm/trustscf-service/values-<服务>.yaml` | 每个服务的镜像、环境变量、副本数、引用的 Secret |
| `deploy/k8s/namespace-dev.yaml` | 命名空间、Pod Security `restricted`、配额与默认资源 |
| `deploy/k8s/deps-dev.yaml`、`emqx-dev.yaml` | 集群内的 MySQL、Redis、Kafka；EMQX 可选（只有 iot-ingest 需要） |
| `deploy/k8s/deps.sh` | 建命名空间、随机密钥和上面的依赖，可重复执行 |
| `deploy/k8s/deploy-service.sh` | 部署一个服务，冒烟失败自动回滚；手动和流水线都用它 |
| `deploy/k8s/smoke.sh` | 业务冒烟：经网关走一笔订单到存证 |
| `deploy/k8s/ci-deployer.yaml`、`ci-kubeconfig.sh` | 流水线用的最小权限账号与 kubeconfig |

## 2. 各服务的部署状态

内存是 2026-12-22 在云端临时 k3s 上空载时 `kubectl top` 的读数，上限都是 512 MiB。

| 服务 | 副本 | 空载内存 | 还需要什么 |
|---|---|---|---|
| gateway-edge | 2 | 约 202 MiB | 无 |
| scf-core | 2 | 约 250 MiB | 无 |
| ledger | 1 | 约 207 MiB | 目前是内存链：哈希在 Pod 里，重启即清空，所以只能 1 个副本。真链要挂载 SDK 配置与证书，chart 还不支持 |
| reconcile | 1 | 约 229 MiB | 无 |
| llm-gateway | 1 | 约 232 MiB | 真实调用需要模型 Key |
| iot-ingest | 1 | 约 230 MiB | `WITH_EMQX=1` 起 EMQX，没有它启动不了 |
| risk-agent | 1 | 约 233 MiB | 真实评估需要模型 Key 与可用的 knowledge |
| knowledge | 1 | 约 272 MiB | SeaweedFS、Milvus、Elasticsearch。Pod 怎么访问它们还没定（ADR-0017），目前只验证了能启动并就绪 |
| mcp-server | 1 | 未测 | 无。工具要能用，对应的服务得先部署 |

依赖空载：MySQL 约 235 MiB、Kafka 约 347 MiB、Redis 约 8 MiB。默认三个服务加依赖约 1.7 GiB，k3s 自身另算。

## 3. 准备 k3s（远程交付主机，由管理员执行一次）

```bash
# 主机启用了 ufw 且默认拒绝入站时，先放行 k3s 的 Pod 与 Service 网段（k3s 官方要求）
sudo ufw allow from 10.42.0.0/16 to any
sudo ufw allow from 10.43.0.0/16 to any

curl -sfL https://get.k3s.io | INSTALL_K3S_VERSION=v1.33.6+k3s1 sh -s - \
  --write-kubeconfig-mode 600 --tls-san host.docker.internal --disable traefik,servicelb
sudo k3s kubectl get nodes
```

- 关掉 Traefik 和 servicelb：没有公网入口，访问都走 `port-forward` 或 SSH 隧道。要用 Ingress 时去掉 `traefik`，并在 values 里打开 `ingress.enabled`。
- API Server 端口 6443 **不开放公网**。在开发机用 `ssh -N -L 6443:127.0.0.1:6443 <主机>` 打隧道，kubeconfig 的 `server:` 保持 `https://127.0.0.1:6443`。
- `--tls-san host.docker.internal` 让 Jenkins 的构建容器能经宿主机网关访问 API Server。
- 首次部署要拉约 0.8 GB 镜像（MySQL、Kafka、Redis、JRE 与 k3s 组件的压缩大小）。dev-kamatera 曾因大流量下载被服务商断网，逐个拉，不要并行。`docker build` 会并行拉多个基础镜像：2026-12-22 构建 CI agent 镜像时下载了约 500 MB，要控制流量就先用 `docker pull` 逐个拉好 `deploy/jenkins/agent.Dockerfile` 里的基础镜像。

## 4. 手动部署

```bash
make k8s-deps                          # 命名空间、密钥、MySQL、Redis、Kafka；加 WITH_EMQX=1 起 EMQX

make verify                            # 或只构建要部署的服务，产出 jar
for s in ledger scf-core gateway-edge; do make service-image S=$s TAG=v1; done
# 不经镜像仓库，直接导入本机 k3s
docker save trustscf/ledger:v1 trustscf/scf-core:v1 trustscf/gateway-edge:v1 | sudo k3s ctr images import -

for s in ledger scf-core gateway-edge; do make k8s-deploy S=$s TAG=v1; done
make k8s-smoke
```

换一个 `TAG` 再执行 `make k8s-deploy` 就是滚动更新；`helm history <服务> -n trustscf-dev` 看版本，`helm rollback <服务> <版本> -n trustscf-dev` 手动回滚。`make k8s-down` 删除整个命名空间，包括数据和密钥。

密钥由 `deps.sh` 随机生成，每个服务一个 `<服务>-env`，已存在的不覆盖。模型 Key 在执行 `make k8s-deps` 时从环境变量 `TRUSTSCF_DASHSCOPE_API_KEY` 写入；knowledge 的 S3、Milvus、Elasticsearch 凭据要自己补进 `knowledge-env`。改了 Secret 不会自动重启 Pod，需要 `kubectl -n trustscf-dev rollout restart deploy/<服务>`。例外是 llm-gateway 的模型 Key：它同时以文件挂载，改 Secret 后一两分钟内自动生效，步骤见 [key-rotation.md](key-rotation.md)。

## 5. 流水线部署（Jenkins）

`Jenkinsfile` 的 `Deploy (dev)` 阶段只在 main 分支且 `DEPLOY_ENABLED=true` 时运行：推送三个镜像，逐个执行 `make k8s-deploy`，最后执行 `make k8s-smoke`。默认关闭。打开步骤：

1. 在 `deploy/jenkins` 用的 `.env` 里设 `DEPLOY_ENABLED=true`、`IMAGE_REGISTRY=ghcr.io/<用户>/`，重建控制器。
2. 生成最小权限 kubeconfig，存为 Jenkins 的 secret file 凭据 `k3s-kubeconfig`。令牌默认 30 天有效，到期重做：
   ```bash
   deploy/k8s/ci-kubeconfig.sh <输出文件> https://host.docker.internal:6443
   ```
3. 加用户名密码凭据 `registry-push`。镜像设为私有时，再建拉取密钥并设 `IMAGE_PULL_SECRET=registry-pull`：
   ```bash
   kubectl -n trustscf-dev create secret docker-registry registry-pull \
     --docker-server=ghcr.io --docker-username=<用户名> --docker-password=<在终端输入，不要写进文件>
   ```

最后的业务冒烟失败时构建失败，但已经部署的服务不会自动回滚，因为分不清是哪个服务的问题，由人看日志后回滚。

## 6. 关键设计

- **服务名即地址**：Helm release 用服务名命名，Service 端口固定 8080，服务之间用 `http://ledger:8080` 这样的地址互访，与 compose 相同，网关的默认路由不用改。
- **零中断滚动**：`maxUnavailable: 0`、`maxSurge: 1`，新 Pod 就绪后才停旧 Pod；`preStop` 先等 10 秒让 Endpoints 摘掉流量，再由 Spring Boot 优雅停机。单副本的 ledger 更新时新旧 Pod 会短暂并存，内存链也会清空。
- **三种探针**：`startupProbe` 给 JVM 最多 120 秒启动；`liveness` 只看进程自身；`readiness` 查自己的数据库，失败只摘流量不重启。探测超时设 3 秒，默认的 1 秒在小机器繁忙时会误判。
- **关闭 service links**：Kubernetes 默认给 Pod 注入 `LEDGER_PORT=tcp://...`、`KAFKA_PORT=...` 这类变量，会被 Spring 和 Kafka 镜像当成配置，所以 `enableServiceLinks: false`。
- **安全基线**：非 root、只读根文件系统、丢弃全部 capability、不挂 ServiceAccount 令牌；命名空间强制 `restricted`，依赖的 Pod 也满足。每个 Pod 只能读到自己的数据库密码。
- **冒烟失败就回滚**：`--rollback-on-failure` 只管 `helm upgrade` 本身；之后的 `helm test` 失败时，脚本回滚到上一个成功版本，并以退出码 1 结束。首次安装没有可回滚的版本，release 保留以便排查。
- **依赖放在集群里**：常驻依赖只监听宿主机回环地址，Pod 访问不到；把它们绑到网桥上，规则写错就会暴露到公网。所以开发命名空间自带一套，数据放 k3s 的 local-path 卷。

## 7. 验证状态

2026-12-22 在云端临时容器的单节点 k3s（v1.33.6+k3s1、Helm 4.3.2、4 核 16 GB）上验收，部署全部用 `ci-deployer` 的最小权限 kubeconfig 执行：

| 项目 | 结果 |
|---|---|
| 八个服务部署、就绪、`helm test` | 全部通过。knowledge 用占位凭据，只验证启动与就绪；risk-agent、llm-gateway 没有发真实模型请求 |
| 业务冒烟 `make k8s-smoke` | 通过：无令牌 401、内部接口 403；下单、重复请求不产生第二单、发货、收货、确权，存证能查到确权事件 |
| 滚动更新 | scf-core 与 gateway-edge 从 v1 更新到 v2 期间，经网关查订单 1265 次，全部 200。v2 与 v1 内容相同，只换标签 |
| 部署失败自动回滚 | 冒烟镜像拉不到：脚本回滚到上一版本，以退出码 1 结束。服务镜像不存在：等满 5 分钟后 Helm 自动回滚，旧 Pod 一直在服务 |
| MySQL、Kafka Pod 重建 | 数据还在，重建前的订单仍可查。重建后约 20 秒内下单返回 503，之后自动恢复 |
| 最小权限 | `ci-deployer` 不能在 default 命名空间建 Deployment，也不能建 RoleBinding |

同一天在交付主机 dev-kamatera（4 vCPU、8 GB，Jenkins、Elasticsearch、Milvus 同机常驻）上实跑提交 `972b7fd`，部署在新构建的 CI agent 镜像里用 `ci-deployer` 执行，全部一次通过：

| 项目 | 结果 |
|---|---|
| 安装 k3s | 14 秒装好，17 秒后节点 Ready；公网连不上 6443 和 10250 |
| 依赖与三个服务 | 依赖 37 秒；ledger 19 秒、scf-core 35 秒、gateway-edge 29 秒，含 `helm test` |
| 业务冒烟 `make k8s-smoke` | v1 与 v2 各跑一次，都通过 |
| 滚动更新 v1 → v2 | scf-core 45 秒、gateway-edge 37 秒。期间请求网关的 `/readyz` 743 次、scf-core 的 `/readyz` 745 次，全部 200。测的是就绪接口，不是业务请求；v2 与 v1 内容相同 |
| 可用内存 | 安装前 5648 MB，k3s 空载 5366 MB，全部运行时 3392 MB，停掉后 5605 MB |
| 对常驻服务的影响 | Jenkins、Elasticsearch、Milvus 没有重启；所有 Pod 重启 0 次 |
| 下载量 | 约 584 MB，其中约 500 MB 是构建 agent 镜像时的基础镜像 |

验收后 k3s 已停止并取消开机自启，两条 ufw 规则已删除，安装和集群数据保留（`/var/lib/rancher`，约 3.4 GB）。再次使用时先按第 3 节加回 ufw 规则，再执行 `sudo systemctl enable --now k3s`；停掉后重新启动能否恢复原有服务没有实测。

2026-12-08 用示例服务 vm-web 验收过私有镜像拉取：没有凭据时被拒，设 `IMAGE_PULL_SECRET` 后正常。

还没做：

- 由 Jenkins 触发 `Deploy (dev)` 阶段。只在 agent 镜像里手动执行过该阶段调用的 make 目标，镜像也是直接导入 k3s，没有经过镜像仓库。
- ledger 在集群里接 FISCO 真链。
- knowledge 接 SeaweedFS、Milvus、Elasticsearch。
