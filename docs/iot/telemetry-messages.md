# IoT 遥测消息格式与主题命名（T103）

适用于 `tools/device-sim`（设备模拟器）、`services/iot-ingest` 与下游消费者（T104 Flink）。契约类型在 `services/iot-ingest-api`：`TelemetryReading`、`TelemetryEvent`、`IotTopics`、`DeviceSignatures`。设计理由见 ADR-0011。所有数据均为合成数据。

## 1. 主题命名（都带环境前缀）

`<env>` 取 `TRUSTSCF_ENV`（默认 `dev`；CI 用 `ci-<编号>` 之类），只允许字母、数字、`-`、`_`。同一套 EMQX/Kafka 被多个环境共用时，靠前缀隔离（AGENTS.md 5.1）。

| 位置 | 名称 | 说明 |
|---|---|---|
| MQTT（设备发布） | `trustscf/<env>/devices/<deviceId>/telemetry` | 每台设备一个主题，QoS 1 |
| MQTT（iot-ingest 订阅） | `$share/iot-ingest/trustscf/<env>/devices/+/telemetry` | 共享订阅，多实例分摊 |
| Kafka | `<env>.trustscf.iot.telemetry` | 全部设备一个主题；消息键 = `deviceId`（同一设备进同一分区，保序）；iot-ingest 启动时按 `trustscf.iot.kafka-partitions`（默认 3）创建 |

Kafka 主题名在 ADR-005 的 `trustscf.<领域>.<事件>` 前加环境前缀，只用点号分隔。

## 2. 设备 → EMQX（MQTT 5）

- 负载：UTF-8 JSON，`Content-Type: application/json`，最大 4096 字节（`trustscf.iot.max-payload-bytes`）。
- 用户属性 `sig`：对**负载原始字节**的 Ed25519 签名，Base64。服务端不做 JSON 规范化，所以负载一个字节都不能改。

```json
{
  "deviceId": "DEV-000001",
  "batchId": "BATCH-00000",
  "seq": 42,
  "ts": "2026-12-09T08:00:00.123Z",
  "temperature": 4.37,
  "humidity": 88.1,
  "latitude": 23.112345,
  "longitude": 113.334567,
  "battery": 96.52
}
```

| 字段 | 类型 | 约束 |
|---|---|---|
| `deviceId` | string | 与主题中的设备 ID 必须相同；`[A-Za-z0-9_-]{1,64}` |
| `batchId` | string | 设备随车所属的发货批次 |
| `seq` | long | 每台设备从 1 开始，每条加 1；`deviceId:seq` 是幂等键（Redis 里的键再加环境前缀 `<env>:`，共用 Redis 的环境互不影响） |
| `ts` | ISO-8601 UTC | 设备测量时间；早于去重窗口（默认 24 小时）拒收，超前 5 分钟以上拒收 |
| `temperature` | double | 摄氏度；冷链水果目标 2–8 ℃ |
| `humidity` | double | 相对湿度 % |
| `latitude` / `longitude` | double | WGS-84 |
| `battery` | double | 电量 % |
| `transportEnd` | boolean，可选 | `true` 表示本设备在该批次运输中的最后一条读数，缺省等同 `false`。仅接受 JSON 布尔值，其他类型按 `malformed` 拒收 |

## 3. iot-ingest → Kafka

值为 UTF-8 JSON，键为 `deviceId`：

```json
{
  "schemaVersion": 1,
  "eventId": "DEV-000001:42",
  "receivedAt": "2026-12-09T08:00:00.456Z",
  "reading": { "deviceId": "DEV-000001", "batchId": "BATCH-00000", "seq": 42, "ts": "2026-12-09T08:00:00.123Z",
               "temperature": 4.37, "humidity": 88.1, "latitude": 23.112345, "longitude": 113.334567, "battery": 96.52 },
  "rawPayload": "<设备原始负载的 Base64>",
  "signature": "<设备 Ed25519 签名的 Base64>"
}
```

- `eventId` = `deviceId:seq`，**消费者必须按它去重**：iot-ingest 只在去重窗口内、且 Redis 不丢键时保证不重复（残留窗口见 ADR-0011“后果”）。
- `rawPayload` + `signature` + 设备公钥即可复核“这条数据确实是该设备发出的、未被改动”。T104 计算 Merkle 叶子时建议以 `rawPayload` 的原始字节为准，而不是重新序列化的 `reading`。
- `transportEnd` 与其他字段一起签名，并沿用 `deviceId:seq` 去重。设备省略该字段时，Kafka 信封的 `reading` 也省略该字段。
- 新增字段只加不改；不兼容的改动把 `schemaVersion` 加 1。

## 4. 处理结果与计数

iot-ingest 对每条 MQTT 消息给出一个结果，计入 Micrometer 计数器 `iot.ingest.messages{result, outcome}`：

| outcome | result | 是否 PUBACK | 含义 |
|---|---|---|---|
| `accepted` | accepted | 是 | 已写入 Kafka |
| `duplicate` | duplicate | 是 | 同一 `deviceId:seq` 已写过（QoS 1 重投、设备重发） |
| `in_progress` | retry | 否，退避重试 | 另一个处理中的占位；等它完成或过期 |
| `too_large` / `topic_mismatch` / `unknown_device` / `bad_signature` / `malformed` / `stale` / `future` | rejected | 是 | 拒收；重投也不会变好，所以确认掉，只记计数与告警日志（日志只含主题，不含负载） |

Kafka 写入失败时不 PUBACK，释放占位后退避重试同一条消息（200 ms 起，最长 5 s）。

## 5. 设备公钥注册

`PUT /api/iot/devices/{deviceId}/public-key`，正文 `{"publicKey":"<Base64 X.509 Ed25519 公钥>"}`：

| 情况 | 响应 |
|---|---|
| 首次注册 | 201 |
| 同一公钥再注册 | 200（幂等） |
| 已注册了另一个公钥 | 409 `IOT.DEVICE_KEY_CONFLICT`（防止劫持；换密钥需要后续的吊销流程） |
| 设备 ID 或公钥格式不对 | 400 `IOT.INVALID_DEVICE_ID` / `IOT.INVALID_PUBLIC_KEY` |

该接口仅限管理员，鉴权由 gateway-edge（T108）负责。
