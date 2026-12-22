# ADR-0033 交付：通用 Helm chart、Helm 4 与 k3s

- 状态：已决定
- 日期：2026-12-07，2026-12-22 按现有服务更新
- 关联任务：T010

## 背景

T010 要把服务经 Helm 部署到远程 k3s，并可滚动更新。约束：不超过 9 个微服务、结构相同（Spring Boot 4、JDK 25、actuator）；远程主机资源小；不引入 Ingress 之外的复杂组件（任务文件）；依赖端口与 API Server 不开放公网。

## 备选方案

| 问题 | 方案 | 取舍 |
|---|---|---|
| chart 组织 | A：一个通用 chart + 每服务 values（选中）；B：每服务一个 chart；C：umbrella chart | A 模板只维护一份；B 重复 9 次；C 对单服务独立发布不友好，P0 用不到 |
| Helm 版本 | A：Helm 4.3（选中）；B：Helm 3.22 | Helm 4 是当前主版本，chart `apiVersion: v2` 两者通用；Helm 4 把 `--atomic` 改名为 `--rollback-on-failure`，文档与 Jenkinsfile 已按 4 写 |
| 入口 | A：k3s 自带 Traefik（选中，默认关闭 Ingress）；B：另装 ingress-nginx | A 零额外组件；ingress-nginx 社区版已宣布停止维护 |
| 依赖（MySQL、Redis、Kafka） | A：开发命名空间里自带一套（选中）；B：连宿主机上的 compose 依赖 | 常驻依赖只监听回环地址，Pod 访问不到；B 要把端口绑到网桥，规则写错就暴露到公网。A 多占约 0.6 GB 内存 |
| release 命名 | A：release 名等于服务名（选中）；B：`<release>-<chart>` | A 让集群内地址与 compose 一致（`http://ledger:8080`），不用为每个服务改上游地址 |
| 流水线凭据 | A：只限命名空间的 ServiceAccount（选中）；B：k3s 管理员 kubeconfig | A 泄露后影响范围只有开发命名空间；代价是令牌要定期重签 |
| Pod 安全 | A：命名空间强制 Pod Security `restricted`（选中）；B：只在 chart 里设置 | A 由集群兜底，任何不合规的 Pod 都会被拒 |

## 决策

采用通用 chart `deploy/helm/trustscf-service`（Deployment + Service + ConfigMap + 可选 Ingress + helm test），Helm 4.3，k3s 单节点，命名空间 `trustscf-dev` 强制 `restricted`。滚动策略 `maxSurge 1 / maxUnavailable 0`，startup/liveness/readiness 三探针，preStop 等待 + Spring Boot 优雅停机。

## 后果

- 好处：新增服务只加一个 values 文件；零中断滚动的关键参数集中在一处。
- 代价：通用 chart 的参数会随服务增多而膨胀，出现明显特例时要拆分；`restricted` 要求所有镜像非 root。
- 重新评估：ledger 接真链（要挂载证书）、knowledge 接入检索依赖、需要 HPA/PDB 时；需要多环境（dev/demo）时考虑 values 分层或 Helmfile。

## 验证

八个服务的部署、业务冒烟、滚动更新、失败回滚与最小权限已在云端临时 k3s 上验证，三个核心服务的部署、业务冒烟与滚动更新也在交付主机 dev-kamatera 上验证，结果与未验证的部分见 `docs/k8s-deploy.md` 第 7 节。
