# PC-2 四类场景压测基线

任务 T501。记录 IoT 接入、应收、对账和 LLM 网关在固定负载下的基线，供 T502 沿用指标口径。服务直连，ledger 使用 `IN_MEMORY`。

## 环境

规划者在 dev-kamatera 完成正式三轮基线。期间 Jenkins 处于 quiet-down，无 CI 构建，k3s 未运行。当次构建前在 `target/pc2-maven` 手工预置 Maven。全程无 OOM、无断网，结束后无残留压测容器、卷或网络。[规划者实测记录](https://github.com/yitingzhiqi/trustscf/pull/80#issuecomment-7649633753)

| 项目 | 实测 |
|---|---|
| 时间与提交 | 2026-12-12 07:08–10:02 UTC，`76f21fb` |
| 主机 | dev-kamatera，4 核、8 GB，Ubuntu 22.04，内核 5.15，Docker 29.10.1 |
| 同机常驻容器 | Elasticsearch 约 0.57 GiB，Milvus 约 0.14 GiB |
| CPU 绑定 | 被测服务与依赖绑定 0–2 号核，k6 与其他驱动绑定 3 号核 |
| 被测 JVM 与 ledger | `-XX:+UseG1GC -Xmx256m`，开启 GC 日志 |
| 镜像、容器资源限制及其他运行参数 | 结果包各轮的 `environment.txt` |

启动前脚本打印 `free -m` 和 `docker ps`，可用内存低于 3 GiB 时退出。容器 CPU 与内存每 10 秒采样。GC 日志从服务启动起累计，按轮保存快照。

## 负载定义

- **S1 IoT。** EMQX、Kafka、Redis 和 iot-ingest。100 台设备每台每秒发一条签名的 MQTT QoS 1 读数。先用 device-sim 注册公钥，预热与稳态分别启动独立进程，`--readings` 分别为 120、600，沿用状态文件接续序号，换轮时使用新的批次前缀。预期每轮约 72,000 条。Kafka 探针用 `eventId` 去重，以负载读数的 `ts` 到同机 broker 的 `LogAppendTime` 为延迟。稳态进程结束后再等 30 秒，每条消息最多等待 30 秒。用去重后按时到达的读数计算吞吐，分母为 `reading.ts` 最大值减最小值再加一个上报间隔所得的秒数。零到达时吞吐记 0。错误为 device-sim 的 `published` 减去按时到达数再加 `failed`，分母为设备数乘以 `--readings`。统计行缺失会使该轮失败。
- **S2 应收。** scf-core、ledger、MySQL 和 Kafka。按物理 HTTP 请求计，下单、发货、收货建应收和确权各 15%，查订单和查应收各 20%。公开 API 预置 10,000 张应收供查询，每轮以独立前缀预置 PLACED、SHIPPED、CREATED 各 1,000 个补位样本。成功写入 ID 进入下一阶段，当前队列暂空时消耗补位数据，补位也耗尽时计失败。每类写请求约 5% 重放已成功的同类请求，使用相同键、请求体和调用角色。下单首次 201、重放 200，其余写为 200。重放要求 `Idempotent-Replayed: true`，下单、发货、确权比较 `id`，收货比较 `receivable.id`。摘要记录重放、补位及 `no_fixture` 次数。
- **S3 对账。** reconcile、ledger、MySQL 和 Kafka。用 recon-datagen 先存证和预置 2,000 个订单，每批 20 个，共 100 批，运行后留作查询与补位。每轮使用独立前缀，提交四类凭据轮流占 70%，每批 20 单、共 80 张凭据成功提交后进入运行队列。运行占 10%，先处理新批次，队列空时重跑预置批次，分别记录成功的新运行和重跑请求。查询占 20%，查询批次最新运行和按运行 ID 查差异各半。稳态提交按 reconcile 的接口直接写凭据，ledger 用于预置原件存证。稳态应覆盖至少一次成功的新批次运行。
- **S4 LLM 网关。** llm-gateway、MySQL、Redis 和本地 OpenAI 兼容桩。对话未命中缓存 60%，每次生成独立提示词。对话命中缓存 20%，固定提示词和 `temperature=0`，预热时先预填缓存。向量 20%，使用独立输入。调用方 `perf-s4`，`TRUSTSCF_LLM_GATEWAY_RATE_LIMIT_RPM=100000`，保留默认缓存、计费、脱敏和日额度。桩延迟在 200–400 ms 均匀抖动。网关只有内部网络，全部配置的上游地址指向桩，使用写死的假凭据。

每轮在预热后、稳态前后记录适用的 MySQL 数据库表行数。脚本使用同一个数据库实例持续三轮，每轮更换业务前缀。

## 通过线

正式运行每轮独立预热 2 分钟、稳态 10 分钟，各 100 QPS。S2–S4 用 k6 `constant-arrival-rate` 开放模型，每秒调度固定数量的请求。预热单独运行。HTTP 场景吞吐为稳态成功数除以实际稳态秒数，S1 按上述读数时间口径计算。HTTP 场景错误率为失败数与 `dropped_iterations` 之和除以计划数。各指标独立取 3 轮中位数，同时满足吞吐 ≥99 QPS、p99 ≤2 s、错误率 <1% 即通过。正式未通过时，写完汇总后返回非零。

冒烟每场景 1 轮，预热 10 秒、稳态 30 秒、10 QPS，吞吐线为 9.9 QPS，延迟和错误率门槛沿用正式值。冒烟仍报告判定，流程跑完且产物齐全时返回 0。

## 实测结果

各指标为三轮中位数。

| 场景 | 成功吞吐 QPS | p50 ms | p95 ms | p99 ms | 最大 ms | 错误率 | 判定 |
|---|---:|---:|---:|---:|---:|---:|---:|---|
| S1 IoT | 92.528 | 9957.0 | 10505.0 | 10734.0 | 11447.0 | 7.472% | FAIL |
| S2 应收 | 99.991 | 30.8 | 180.9 | 299.2 | 885.7 | 0.000% | PASS |
| S3 对账 | 99.999 | 5.5 | 19.6 | 44.1 | 259.2 | 0.000% | PASS |
| S4 LLM 网关 | 99.940 | 285.0 | 397.2 | 407.4 | 517.3 | 0.000% | PASS |

### 数据量与请求分布

| S1 轮次 | 发布 | 按时到达 | 丢失 | 发布失败 | 重复 |
|---|---:|---:|---:|---:|---:|
| 1 | 60,000 | 55,717 | 4,283 | 0 | 0 |
| 2 | 60,000 | 54,917 | 5,083 | 0 | 0 |
| 3 | 60,000 | 55,517 | 4,483 | 0 | 0 |

S2–S4 的请求计数取第 1 轮，另两轮与第 1 轮相差 < 2%。

| 场景 | 第 1 轮请求计数 | 稳态前后表行数 |
|---|---|---|
| S2 应收 | `order` 9,082、`shipment` 8,991、`receipt` 8,949、`confirmation` 8,928、`read_order` 12,012、`read_receivable` 12,039、`replay` 1,866、`backup` 80、`no_fixture` 0 | 结果包 `rows-*.tsv` |
| S3 对账 | 4 类 `submit` 各约 10,522、`run_new` 525、`run_replay` 5,467、`read_latest` 6,008、`read_discrepancies` 5,911 | 结果包 `rows-*.tsv` |
| S4 LLM 网关 | `chat_miss` 36,022、`chat_hit` 11,981、`embedding` 11,998 | 计费表见结果包 `rows-*.tsv` |

## 瓶颈观察

- S1 三轮均有发布成功而未按时到达 Kafka 的读数，QoS 1 下实际丢失约 7%–8.5%。按代码推断，iot-ingest 的 `MqttTelemetrySubscriber` 用单线程串行执行 Redis 认领、Ed25519 验签与 `kafka.send(...).get()` 同步等待 `acks=all`。若单条处理约 10 ms，吞吐上限就在每秒 90 多条。输入达到每秒 100 条时，消息可能积压在 EMQX 共享订阅的会话队列。按默认 `max_mqueue_len=1000` 和每秒 92 条的消费速率估算，排队约 10 秒，队列满后新消息会被丢弃。瓶颈归因待后续优化任务用 GC 日志与 EMQX 指标确认。
- S2–S4 在 100 QPS 下余量充足。S2 的 scf-core 重放返回当前状态。
- S3 每轮约有 525 次新批次运行，占运行请求约 9%，其余为重跑。
- S4 延迟主要来自桩上游的 200–400 ms 延迟。在本次压测的时间尺度下，网关自身开销可忽略。

## 复跑

在远程 Docker 主机的仓库根目录运行以下命令。有本地 JDK 25 时通过 `./mvnw` 构建。否则在固定的 `maven:3.9.11-eclipse-temurin-25-noble` 镜像内直接运行 `mvn`，依赖缓存位于 `target/pc2-maven/repository`，镜像同样支持 `IMAGE_PREFIX`。

```bash
SMOKE=1 make perf-pc2 S=all
make perf-pc2 S=all
# 如需保留现场或重用已构建的镜像与 jar
KEEP=1 SKIP_BUILD=1 make perf-pc2 S=s4
make perf-pc2-down S=all
```

参数、端口范围约定与产物目录见 `tools/perf/README.md`。默认清除本次容器、卷和网络。
