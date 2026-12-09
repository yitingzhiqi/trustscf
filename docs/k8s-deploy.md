# Kubernetes 最小部署（T010）

用一个通用 Helm chart（`deploy/helm/trustscf-service`）把示例服务 vm-web 部署到远程 k3s，验证“构建镜像 → 推送 → Helm 部署 → 滚动更新”整条交付链路。之后每个微服务只需要一个 `values-<服务名>.yaml`。

## 1. 文件

| 文件 | 作用 |
|---|---|
| `deploy/k8s/namespace-dev.yaml` | 命名空间 `trustscf-dev`，强制 Pod Security `restricted`，配额与默认资源 |
| `deploy/helm/trustscf-service/` | 通用 chart：Deployment、Service、ConfigMap、可选 Ingress（k3s 自带 Traefik）、`helm test` 冒烟测试 |
| `deploy/helm/trustscf-service/values-vm-web.yaml` | 示例服务的覆盖值 |
| `deploy/docker/spring-boot-service.Dockerfile` | 服务镜像（T009） |
| `Jenkinsfile` 的 `Deploy (dev)` 阶段 | main 分支、`DEPLOY_ENABLED=true` 时推镜像并 `helm upgrade --install` |

## 2. 准备 k3s（远程交付主机，由你执行）

k3s 不在本机运行（AGENTS.md 5.1）。单节点即可，k3s 本身约占 500 MB 到 1 GB 内存，dev-aws（2 核 4 GB，常驻组件约 2.6 GB）放不下 k3s 加中间件，需要另一台交付主机。

```bash
curl -sfL https://get.k3s.io | INSTALL_K3S_CHANNEL=stable sh -s - --write-kubeconfig-mode 600
# 国内主机改用 https://rancher-mirror.rancher.cn/k3s/k3s-install.sh 并加 INSTALL_K3S_MIRROR=cn
sudo k3s kubectl get nodes
```

- 安全组不要放行 6443、80、443；Traefik 的入口同样只经隧道访问。
- API Server 端口 6443 **不开放公网**。在本机用 `ssh -N -L 6443:127.0.0.1:6443 <主机>` 打隧道，再把 `/etc/rancher/k3s/k3s.yaml` 拷回本机（`server:` 保持 `https://127.0.0.1:6443`），作为 kubeconfig。
- 给 Jenkins 用的 kubeconfig 建议用只限 `trustscf-dev` 命名空间的 ServiceAccount 生成（最小权限），不要直接用 k3s 管理员的 kubeconfig。
- 镜像仓库：流水线把镜像推到 `IMAGE_REGISTRY`。建议用 GitHub 自带的 GHCR（`ghcr.io/yitingzhiqi/`，公开镜像免费、集群拉取不需要凭据）。如果镜像设为私有，再建拉取密钥：
  ```bash
  kubectl apply -f deploy/k8s/namespace-dev.yaml
  kubectl -n trustscf-dev create secret docker-registry registry-pull \
    --docker-server=ghcr.io --docker-username=<用户名> --docker-password=<在终端输入，不要写进文件>
  ```
  手动部署时在 values 里加 `imagePullSecrets: [registry-pull]`；Jenkins 自动部署时把 Secret 名设为全局环境变量 `IMAGE_PULL_SECRET=registry-pull`，流水线会传给 chart。

## 3. 手动部署与滚动更新

```bash
helm upgrade --install vm-web deploy/helm/trustscf-service -n trustscf-dev \
  -f deploy/helm/trustscf-service/values-vm-web.yaml \
  --set image.repository=<镜像仓库前缀>vm-web --set image.tag=<标签> \
  --rollback-on-failure --timeout 5m
kubectl -n trustscf-dev get pods -l app.kubernetes.io/instance=vm-web      # 2 个 Pod，READY 1/1
helm test vm-web -n trustscf-dev                                             # 经 Service 访问 readiness

# 滚动更新：换一个镜像标签再执行一次 upgrade，同时在另一个终端持续请求，观察零中断
kubectl -n trustscf-dev port-forward svc/vm-web-trustscf-service 8080:80 &
while true; do curl -s -o /dev/null -w '%{http_code}\n' localhost:8080/actuator/health/readiness; sleep 0.2; done
kubectl -n trustscf-dev rollout status deploy/vm-web-trustscf-service
helm rollback vm-web -n trustscf-dev        # 需要时回滚到上一版本
```

## 4. 关键设计

- **零中断滚动**：`maxUnavailable: 0`、`maxSurge: 1`，先起新 Pod、readiness 通过再停旧 Pod；`preStop` 先等 10 秒让 Endpoints 和 Traefik 摘流量，Spring Boot 4 的优雅停机再把在途请求处理完（已在容器里验证 SIGTERM 后输出 “Graceful shutdown complete”）。镜像入口用 `exec java`，保证 Java 是 1 号进程能收到 SIGTERM。
- **三种探针**：`startupProbe` 给 JVM 启动最多 120 秒，期间不做存活检查，避免慢启动被误杀；`liveness` 与 `readiness` 用 Spring Boot 在 Kubernetes 上自动开启的 `/actuator/health/liveness|readiness`。readiness 失败只摘流量不重启。
- **安全基线**：非 root（uid 10001）、只读根文件系统（`/tmp` 用 emptyDir）、丢弃全部 capability、不挂 ServiceAccount 令牌；命名空间强制 `restricted`，不合规的 Pod 直接被拒。已用同样的限制（`--read-only --cap-drop ALL`）在 Docker 里跑通 vm-web。
- **冒烟失败就回滚**：`--rollback-on-failure` 只管 `helm upgrade` 本身；之后的 `helm test` 失败时，流水线先记下部署前的 revision，失败后 `helm rollback` 到它并确认状态为 deployed，再让构建失败。首次安装没有可回滚的版本，release 保留以便看 Pod 和日志，需要时手动 `helm uninstall`。
- **配置与密钥**：普通配置进 ConfigMap（变更时 `checksum/config` 注解触发滚动），密钥只引用已有 Secret，不进 values 文件。
- **一个通用 chart**：9 个服务结构相同，差异只在镜像、环境变量、资源，用 values 覆盖比维护 9 个 chart 简单；某个服务需要特殊资源（如 StatefulSet）时再单独建 chart。

## 5. 验证状态

2026-12-08 按用户决定先在云端临时容器里验收：单节点 k3s v1.33.6+k3s1（containerd 设 `restrict_oom_score_adj = true`，因为沙箱不允许降低 oom_score_adj），Helm 4.3.2，命名空间清单 `deploy/k8s/namespace-dev.yaml`（`restricted` 安全基线 + 配额）。部署命令直接取自 `Jenkinsfile` 的 Deploy (dev) 阶段（去掉推送镜像那几行），所以验证的就是流水线实际执行的脚本。

| 验收标准（T010） | 状态 | 证据 |
|---|---|---|
| k3s 集群中通过 Helm 部署一个示例服务 | 完成（云端 k3s） | 首次安装 vm-web v1：2 个 Pod 在 `restricted` 命名空间里 Ready，`helm test` 返回 `{"status":"UP"}`，约 9 秒 |
| Pod 就绪、可滚动更新 | 完成（云端 k3s） | 集群内一个 Pod 每 0.1 秒请求一次 Service：升级到 v2 期间 297 次请求全部成功，0 失败；之后的回滚、私有镜像升级期间也都是 0 失败 |
| 冒烟失败自动回滚 | 完成（云端 k3s） | 部署 v3 时故意让测试镜像不可用：`helm test` 失败，脚本回滚到 revision 2（`Rollback to 2`），状态 deployed、镜像回到 v2，构建以退出码 1 失败 |
| 私有镜像拉取凭据 | 完成（云端 k3s） | 带认证的本地镜像仓库：没有凭据时拉取被拒（ImagePullBackOff），设 `IMAGE_PULL_SECRET=registry-pull` 后 v4 正常拉取，Pod 带 `imagePullSecrets` |
| 部署步骤写入 docs | 完成 | 本文 |

还没做：在长期运行的远程 k3s 主机上部署（需要一台交付主机，见第 2 节），以及 Jenkins 自动触发这一步（T009 的远程实跑）。
