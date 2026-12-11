# device-sim：冷链设备模拟器（T103）

按批次模拟冷链运输车上的温湿度与定位设备：每台设备一个 MQTT 5 连接（客户端 ID = `<env>-<设备 ID>`，不同环境共用 EMQX 时不会互相顶掉）、一把自己的 Ed25519 密钥，按设定频率以 QoS 1 发布签了名的读数。**全部为合成数据**：数值由种子决定，可复现（时间戳取真实时间）；数值模型与 `tools/iot-datagen` 一致（2–8 ℃ 为主，偶发开门导致的超温）。

消息格式与主题见 `docs/iot/telemetry-messages.md`。

## 运行

```bash
./mvnw -B -ntp -q install -DskipTests -pl tools/device-sim -am
make device-sim ARGS="--devices 20 --interval 1s --readings 60 --devices-per-batch 10"
# 或：java -jar tools/device-sim/target/device-sim-0.1.0-SNAPSHOT.jar --help
```

| 参数 | 默认 | 说明 |
|---|---|---|
| `--devices N` | 5 | 设备数 |
| `--interval D` | 1s | 每台设备两次上报的间隔（频率），如 `500ms`、`2s`、`PT0.5S` |
| `--readings N` | 10 | 每台设备发几条，0 表示一直发到 Ctrl+C |
| `--transport-end` | 关闭 | 每台设备最后一条读数带 `transportEnd: true`，要求 `--readings > 0` |
| `--devices-per-batch N` | 20 | 每个发货批次的设备数；批次号 `BATCH-00000`、`BATCH-00001`… |
| `--batch-prefix S` / `--device-prefix S` | BATCH / DEV | 批次号、设备号前缀 |
| `--seed N` | 42 | 随机种子 |
| `--env S` | dev | 主题环境前缀，须与 iot-ingest 的 `TRUSTSCF_ENV` 一致 |
| `--mqtt-host H` / `--mqtt-port P` | localhost / 1883 | EMQX 地址（连 dev-aws 时经 SSH 隧道） |
| `--ingest-url URL` | http://localhost:8080 | 启动时把各设备公钥注册到 iot-ingest；`none` 跳过 |
| `--state-file PATH` | device-sim-state.properties | 设备私钥与下一个序号 |

## 状态文件

`--state-file` 保存每台设备的私钥和下一个序号，下次运行沿用：同一设备的密钥不变（iot-ingest 不允许覆盖已注册的公钥），序号接着上次：每轮发送**之前**先把序号写进文件，中途 Ctrl+C 最多跳号、不会重号（否则 iot-ingest 会把序号 1 起的读数都当重复丢掉）。文件权限 600，文件名已在 `.gitignore`，不要提交。要重新开始就删掉它，并换一个 `--device-prefix`。

## 测试

- 单测：参数解析与校验、数值确定性与合理范围、状态文件读写与权限（`make verify`）。
- 集成测试 `DeviceSimulatorIT`：对真实 EMQX 5.10.6 连跑两次，验证每条都到达、QoS 1、签名可用公钥验证、批次分配正确、第二次运行序号接续（`make test-integration`）。
