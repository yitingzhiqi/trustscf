# ADR-0029 临时可观测栈与网关故障关联

- 状态：已决定；不做分布式追踪的取舍已由 [ADR-0038](0038-distributed-tracing.md) 取代（2026-12-22）
- 日期：2026-12-11
- 关联任务：[T502](../tasks/T502.md)

## 背景

开发和评审需要在一次演练中从服务指标和告警定位到具体请求。依赖只在云端临时会话或授权远程主机运行，结束后清理项目资源。

## 决策

Servlet 服务经 common-web 注册 Micrometer Prometheus registry，通过已有 Actuator 端口提供指标。Prometheus 统一抓取并计算告警，Grafana 读取预置的 PromQL。Outbox 使用内存缓存保护抓取路径，网关复用现有熔断状态和请求 ID。请求完成日志记录用量行 UUID，演练用只读 SQL 完成第二段关联。

| 镜像 | 固定版本 |
|---|---|
| Prometheus | `prom/prometheus:v3.17.0` |
| Grafana | `grafana/grafana:12.4.17` |
| WireMock | `wiremock/wiremock:3.13.2` |
| k6 | `grafana/k6:2.4.0` |
| 依赖 | `mysql:8.4.13`、`apache/kafka:4.3.2`、`redis:8.4.9-alpine` |
| JVM 运行时 | `eclipse-temurin:25.0.5.1_2-jre-noble` |

## 取舍

OpenTelemetry 分布式追踪可以呈现跨服务时间线，需要 context 传播、采样、采集器和存储。T502 的关键路径集中在网关和用量行，已有请求 ID 加上内部行 UUID 能精确定位，成本更低。跨服务因果顺序仍需结合独立日志和指标。告警只保留在本次 Prometheus 的状态 API，长期保留和通知交由后续部署任务考虑。

## 验证

参见 [指标口径](../observability/metrics.md) 和 [演练步骤与记录模板](../observability/drill-T502.md)。
