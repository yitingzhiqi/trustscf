# ADR-0010 交付：通用 Helm chart、Helm 4 与 k3s

- 状态：草案（待远程 k3s 实测后定稿）
- 日期：2026-12-07
- 关联任务：T010

## 背景

T010 要把一个示例服务经 Helm 部署到远程 k3s，并可滚动更新。约束：不超过 9 个微服务、结构相同（Spring Boot 4、JDK 25、actuator）；远程主机资源小；不引入 Ingress 之外的复杂组件（任务文件）；依赖端口与 API Server 不开放公网。

## 备选方案

| 问题 | 方案 | 取舍 |
|---|---|---|
| chart 组织 | A：一个通用 chart + 每服务 values（选中）；B：每服务一个 chart；C：umbrella chart | A 模板只维护一份；B 重复 9 次；C 对单服务独立发布不友好，P0 用不到 |
| Helm 版本 | A：Helm 4.3（选中）；B：Helm 3.22 | Helm 4 是当前主版本，chart `apiVersion: v2` 两者通用；Helm 4 把 `--atomic` 改名为 `--rollback-on-failure`，文档与 Jenkinsfile 已按 4 写 |
| 入口 | A：k3s 自带 Traefik（选中，默认关闭 Ingress）；B：另装 ingress-nginx | A 零额外组件；ingress-nginx 社区版已宣布停止维护 |
| Pod 安全 | A：命名空间强制 Pod Security `restricted`（选中）；B：只在 chart 里设置 | A 由集群兜底，任何不合规的 Pod 都会被拒 |

## 决策

采用通用 chart `deploy/helm/trustscf-service`（Deployment + Service + ConfigMap + 可选 Ingress + helm test），Helm 4.3，k3s 单节点，命名空间 `trustscf-dev` 强制 `restricted`。滚动策略 `maxSurge 1 / maxUnavailable 0`，startup/liveness/readiness 三探针，preStop 等待 + Spring Boot 优雅停机。

## 后果

- 好处：新增服务只加一个 values 文件；零中断滚动的关键参数集中在一处。
- 代价：通用 chart 的参数会随服务增多而膨胀，出现明显特例时要拆分；`restricted` 要求所有镜像非 root。
- 重新评估：P1 服务上线、需要 HPA/PDB 时；需要多环境（dev/demo）时考虑 values 分层或 Helmfile。

## 验证

`helm lint --strict` 与 `helm template` 通过（Helm 4.3.2、Kubernetes 1.33）；同一镜像在 Docker 中以只读根文件系统、非 root、丢弃全部 capability 运行，liveness/readiness 返回 200，SIGTERM 后优雅停机。远程 k3s 上的部署与滚动更新待执行（步骤见 `docs/k8s-deploy.md`）。
