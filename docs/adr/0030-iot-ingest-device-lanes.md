# ADR-0030 IoT 接入按设备分道

- 状态：待评审
- 日期：2026-12-12
- 关联任务：[T114](../tasks/T114.md)

## 背景

T501 的 PC-2 S1 在每秒 100 条 QoS 1 读数输入下，三轮中位数成功吞吐为 92.528 条/秒，p99 为 10.734 秒，错误率为 7.472%。[PC-2 基线](../perf/pc2-baseline.md)

原来的接收线程串行查钥、验签、解析、认领、同步等待 Kafka 确认，再完成 Redis 认领并确认 MQTT 消息。按基线吞吐估算，每条约 10.8 ms，可能有相当一部分时间用在 Kafka 确认与 linger 上。消费赶不上发布时，EMQX 会话队列满也可能造成丢弃。

第 1 步观测版（`417afc5` 加 EMQX CLI 输出修正 `45a7fe2`）提供六个阶段及整体处理耗时的 p50/p99，S1 轮次记录 EMQX 队列满丢弃计数的增量。规划者用该版本在云端 4 核容器测了单道、`linger.ms=5` 的 S1。100 台设备合计 100 QPS，预热 120 秒，单轮稳态 300 秒。

| 阶段 | p50 | p99 | 平均 |
| --- | ---: | ---: | ---: |
| `handle` | 7.60 ms | 14.94 ms | 8.30 ms |
| `publish` | 5.77 ms | 10.75 ms | 6.26 ms |
| `verify` | 0.84 ms | 1.75 ms | 0.88 ms |
| `claim` | 0.36 ms | 3.53 ms | 0.53 ms |
| `complete` | 0.37 ms | 2.48 ms | 0.52 ms |

端到端成功吞吐为 100.0 条/秒，p50 为 409 ms，丢失和 `emqx_dropped_queue_full` 均为 0。`publish` 平均耗时约占 `handle` 的 75%，规划者判断其中约 5 ms 来自 linger 等待。[Issue #90 测量结果](https://github.com/yitingzhiqi/trustscf/issues/90#issuecomment-7652384470)

## 决定

接收线程从主题提取设备 ID 并按 `Math.floorMod(deviceId.hashCode(), workers)` 选择道。每道一个平台线程和一个 FIFO 有界队列，默认 8 道、每道可排 256 条。满队列让接收线程阻塞。设备的读数和重投都走同一道，失败在该道原地退避重试。各道仍同步等待 Kafka 确认，并在 Redis 标记完成后才调用应用 ACK。拒收类读数按原规则确认，幂等键、Kafka 分区键和事件格式沿用 ADR-0011。

HiveMQ 客户端在 Netty 事件循环中应用确认，其入站队列只从队首移除已确认的消息，因此可先确认处理较快的后续消息，线上 PUBACK 仍按接收顺序发出。关停时先停止接收并中断各道，线程合计最多等待 10 秒。留在队列或尚未发出 PUBACK 的读数由持久会话重投。[HiveMQ 1.4.2 的 MqttIncomingPublishService.drain](https://github.com/hivemq/hivemq-mqtt-client/blob/v1.4.2/src/main/java/com/hivemq/client/internal/mqtt/handler/publish/incoming/MqttIncomingPublishService.java#L115-L130)

`publish` 的 p50 占 `handle` p50 的约 76%，超过 40% 的判定线，因此将 `linger.ms` 设为 0 ms。多道通过并行在途请求分摊等待。Kafka 的确认、生产者幂等和超时配置沿用现值。[规划者结论](https://github.com/yitingzhiqi/trustscf/issues/90#issuecomment-7652384470)

## 放弃的选项

| 选项 | 原因 |
| --- | --- |
| 只调 `linger.ms` | 可能达到 100 QPS，单线程上限仍是一次往返处理一条。Kafka 或 Redis 延迟增加时仍可能达不到目标。 |
| 异步发送并在回调中 ACK | 潜在吞吐最高，需要重写重试、Redis 认领释放和关停时的在途处理，失败语义更难验证。 |
| 多实例加 EMQX 共享订阅 | 适用于部署层的横向扩展。PC-2 的单机压测验证的是单实例处理能力。 |
| 调大 EMQX `max_mqueue_len` | 只能推迟队列满后的丢弃，持续消费速率保持原样，排队时间还会增加。 |

## 后果与验证

设备哈希冲突时，同一道的其他设备也会等失败读数重试。满道会阻塞接收线程，较早的未确认读数还会延迟同一连接后续的 PUBACK。可结合道深、阶段耗时和 EMQX 计数判断瓶颈。关停中断也可能打断 Redis 认领释放，重投时由新实例等认领过期后继续。Kafka 已写入但应用没有收到确认时，重放可能重复写入，见 [ADR-0011](0011-iot-ingest-mqtt-and-device-signatures.md)。

测试覆盖同设备处理顺序、跨道并发、满队列背压、首次发送失败、乱序调用 ACK 与关停重投。验收命令见 [T114](../tasks/T114.md)。
