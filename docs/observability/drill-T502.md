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

| 阶段 | 证据 | 结果 |
|---|---|---|
| ① 告警 | `LlmUpstreamErrorRate`、provider、endpoint、`activeAt` 和故障窗口首个 firing 样本 UTC | 待实跑 |
| ② 面板 | 上游错误率、回退次数、熔断状态、网关 p99、网关 5xx 比例，逐条保留表达式及结果 | 待实跑 |
| ③ 失败日志 | 告警对应提供方和端点的前 20 条故障记录，含 requestId、outcome、attempt、fallbackTo | 待实跑 |
| ④ 用量 | 请求提供方、实际提供方、callerId、status、attempts 与计费行主键 | 待实跑 |
| ⑤ k6 | 精确匹配至少一个请求的外部 requestId 和响应状态 | 待实跑 |
| ⑥ 恢复 | 首次观察告警消失的 UTC 时间（每 5 秒轮询）及恢复后上游错误率 | 待实跑 |
| 清理 | 容器、卷、网络检查 | 待实跑 |

关联路径为 `k6.requestId = upstream_failure.requestId = 请求完成日志.requestId`。用请求完成日志中的 `usageRecordId` 作为内部主键，以临时只读账号查询演练库的 `llm_usage_record`。脚本断言至少一条关联记录的 `requested_provider` 为 `qwen`，并核对用量状态与 k6 响应状态。
