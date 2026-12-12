# T502 上游故障演练

## 运行

在云端临时会话或获准的远程 Docker 主机执行。准备 JDK 25、Docker Compose、curl、jq、openssl 和约 6 GB 内存。依赖镜像可通过 `IMAGE_PREFIX` 指向镜像代理，已在本地的镜像直接复用。

```sh
make obs-drill
FAULT=timeout make obs-drill
KEEP=1 SKIP_BUILD=1 make obs-drill
make obs-down
```

默认故障注入为 WireMock 503。`FAULT=timeout` 使用 6 秒假上游延迟，演练网关读取超时为 3 秒。`SKIP_BUILD=1` 使用已经构建的服务 JAR。`KEEP=1` 在成功后保留临时栈，可在远程主机通过本地回环端口查看 Grafana（55017）和 Prometheus（55016）。`make obs-down` 清理项目容器、卷和网络。默认自动清理，结果留在 `tools/observability/results/<UTC>/`，包含 `drill.md` 和原始 JSON。

演练先启动 k6 的五条低负载流量，每条每秒两次请求。正常运行两分钟后检查仪表盘全部 PromQL，再给 Qwen 假上游挂故障映射。脚本等待告警 firing、交叉核对日志和用量、移除映射、等待恢复并重查面板。演练只用合成请求和 WireMock，两种故障模式均可独立复跑。

## 实跑记录

2026-12-12 规划者在 Claude Code 云端临时会话实跑（PR #84 提交 `aaf7172`，`FAULT=503`，镜像经 `mirror.gcr.io`，JDK 25，16 GB 内存），`make obs-drill` 全程约 6 分钟，退出码 0，输出 `PASS alert, exact request/usage/k6 correlation, recovery and dashboard checks`。正常阶段与恢复阶段的 `check-panels` 各 14 条查询都有数据。首轮实跑（`e9dfa72`）发现 `upstream_failure` 日志因 `requestId` 与 MDC 重名被结构化 JSON 丢弃，在 `aaf7172` 修复后重跑。`FAULT=timeout` 未实跑。

| 阶段 | 证据 | 结果 |
|---|---|---|
| ① 告警 | `LlmUpstreamErrorRate`、provider、endpoint、`activeAt` 和故障窗口首个 firing 样本 UTC | 通过：`LlmUpstreamErrorRate{provider="qwen",endpoint="chat"}`，pending 起点 09:18:50Z，firing 首个样本 09:19:24Z（`for: 30s` 后进入 firing），告警时上游错误率 0.74 |
| ② 面板 | 上游错误率、回退次数、熔断状态、网关 p99、网关 5xx 比例，逐条保留表达式及结果 | 通过：qwen/chat 上游错误率 0.740；过去一分钟回退 `circuit_open` 74.5、`upstream_5xx` 14.0，其余 reason 为 0（预注册零值）；熔断 `qwen:chat`、`qwen:embeddings` 均为 1（打开）；网关 p99 0.239 s；网关 5xx 比例 0.374（向量请求不降级，熔断期间返回 503） |
| ③ 失败日志 | 告警对应提供方和端点的前 20 条故障记录，含 requestId、outcome、attempt、fallbackTo | 通过：20 条 `upstream_failure`，均为 `outcome=http_5xx`、`attempt=1`、`fallbackTo=deepseek` |
| ④ 用量 | 请求提供方、实际提供方、callerId、status、attempts 与计费行主键 | 通过：20 条全部按 `usageRecordId` 查到计费行，例如 `obs-mxk7ak85-chat-238` → `28127dd5-…`，`requested_provider=qwen`、`served_provider=deepseek`、`status=200`、`attempts=2`、`callerId=obs-k6` |
| ⑤ k6 | 精确匹配至少一个请求的外部 requestId 和响应状态 | 通过：20 个 requestId 在 k6 结果、失败日志和请求完成日志三处精确匹配，k6 状态都是 200（回退成功） |
| ⑥ 恢复 | 首次观察告警消失的 UTC 时间（每 5 秒轮询）及恢复后上游错误率 | 通过：撤掉故障映射后，09:20:32Z 首次观测到告警消失（5 秒轮询）；恢复时窗口内上游错误率 0.193，低于 20% 阈值并继续下降；恢复后 14 条面板查询全部有数据 |
| 清理 | 容器、卷、网络检查 | 通过：结束后 `trustscf-obs` 项目的容器、卷、网络数均为 0 |

关联路径为 `k6.requestId = upstream_failure.requestId = 请求完成日志.requestId`。用请求完成日志中的 `usageRecordId` 作为内部主键，以临时只读账号查询演练库的 `llm_usage_record`。脚本断言至少一条关联记录的 `requested_provider` 为 `qwen`，并核对用量状态与 k6 响应状态。
