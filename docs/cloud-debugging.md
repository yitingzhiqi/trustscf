# 云端调试约定

2026-12-09 用户决定：微服务先在云端临时容器（Claude Code 云端会话）里调试。被开发的服务和它要用的依赖都在同一个临时容器里跑，依赖用 Testcontainers 临时起、用完即删；需要真实 FISCO 链或常驻依赖时，经用户电脑的 Remote Control 会话在 dev-aws 上验证（云端容器出站 22 端口被拒，连不上 dev-aws）。

个人电脑仍然不起任何依赖（AGENTS.md 5.1）。

## 1. 一条命令启动服务

```bash
make dev-run S=demo-service
```

它先 `install` 该服务及其依赖的公共模块（跳过测试），再执行 `spring-boot:test-run`：入口是服务测试目录里的 `Test<服务>Application`，用 `SpringApplication.from(...).with(TestContainersConfig.class)` 把 Testcontainers 的 MySQL、Redis 接到服务上（`@ServiceConnection` 自动注入地址和账号，不写死任何连接信息）。服务停了，容器由 Testcontainers 的 Ryuk 自动删除。

启动后：

```bash
curl -s localhost:8080/readyz                         # {"status":"UP"}
curl -s -XPOST localhost:8080/api/demo/orders \
  -H 'Content-Type: application/json' -H 'Idempotency-Key: demo-1' \
  -d '{"sku":"FRUIT-001","quantity":2}'                 # {"id":1}；同一个 key 再发一次返回 409
```

日志一律是 ECS JSON（任何 profile 都不切回纯文本，因为脱敏在 JSON 写出阶段做，纯文本会绕过它）。想读得舒服，把输出接到 `jq`：`make dev-run S=demo-service 2>&1 | jq -R "fromjson? | .message"`。

ledger 服务同样可用：`make dev-run S=ledger`（临时 MySQL + 内存账本，接口见 `services/ledger/README.md`）。

gateway-edge 需要签名密钥和令牌（ADR-0010）：

```bash
export GATEWAY_JWT_SECRET=$(openssl rand -base64 32)          # 只在本次会话有效，不要提交
make dev-run S=gateway-edge &
TOKEN=$(services/gateway-edge/scripts/dev-token.sh partner-a)  # 默认 15 分钟有效
curl -s localhost:8080/api/scf/x                               # 401
curl -s -H "Authorization: Bearer $TOKEN" localhost:8080/api/scf/x   # 转发；上游没起时 503
```

上游地址用 `SCF_CORE_URI`、`RECONCILE_URI`、`LEDGER_URI` 指向你同时在跑的服务。

新服务照抄 demo-service 的 `src/test/java/.../TestContainersConfig.java` 与 `Test*Application.java`，按需增删容器（Kafka 用 `org.testcontainers.kafka.KafkaContainer`，镜像与 `deploy/compose/compose.yml` 保持一致）。

knowledge（T203、T204）：`SERVER_PORT=8083 make dev-run S=knowledge` 会临时起 MySQL、SeaweedFS、Milvus 和 Elasticsearch，共约 3 GB 内存，首次拉镜像要几分钟。没设 `TRUSTSCF_KNOWLEDGE_LEDGER_BASE_URL` 时用进程内的假 ledger，没设 `TRUSTSCF_DASHSCOPE_API_KEY` 时用假向量模型（按字符二元组哈希，不联网）。导入后用 `GET .../versions/{v}/index` 看索引状态；再 `make doc-datagen ARGS="--knowledge-url http://localhost:8083"` 导入合成文档，接口见 `services/knowledge/README.md`。

iot-ingest（T103）同样可以 `make dev-run S=iot-ingest`，临时起 EMQX、Kafka、Redis。EMQX 的端口是随机映射的，日志里 `Subscribed to ... on <host>:<port>` 一行给出地址，模拟器用 `make device-sim ARGS="--mqtt-port <port>"` 连上去。

## 2. 跑测试

| 命令 | 内容 | 需要 Docker |
|---|---|---|
| `make verify` | 编译、单测、enforcer | 否 |
| `make test-integration` | 再加 `*IT`（Testcontainers） | 是 |
| `./mvnw -pl services/<模块> -am verify` | 只跑一个模块及其依赖 | 视是否含 IT |

## 3. 云端容器准备（每个新会话一次）

跑演示的完整准备见[指南第 2 节](guide.md#2-准备环境)。

云端容器自带只有 JDK 21，Docker 默认没启动，直连 Docker Hub 和 Maven Central 会被限流。按下面准备，约 2 分钟：

```bash
# JDK 25（adoptium、GitHub 下载会被代理拒；Oracle 的可以）
curl -sSfL -o /tmp/jdk25.tgz https://download.oracle.com/java/25/latest/jdk-25_linux-x64_bin.tar.gz
sudo tar xzf /tmp/jdk25.tgz -C /opt
export JAVA_HOME=$(ls -d /opt/jdk-25*) PATH=$(ls -d /opt/jdk-25*)/bin:$PATH

# Docker：先配置 daemon 镜像站，未命中时回落 Docker Hub
sudo mkdir -p /etc/docker
printf '%s\n' '{"registry-mirrors":["https://mirror.gcr.io"]}' |
  sudo tee /etc/docker/daemon.json >/dev/null &&
  sudo dockerd > /tmp/dockerd.log 2>&1 &

# Testcontainers 拉镜像走 mirror.gcr.io（Docker Hub 官方镜像会 429）
echo 'hub.image.name.prefix=mirror.gcr.io/' > ~/.testcontainers.properties

# Maven Central 镜像（直连会 429）
mkdir -p ~/.m2 && cat > ~/.m2/settings.xml <<'XML'
<settings><mirrors><mirror><id>gcs</id><mirrorOf>central</mirrorOf>
<url>https://maven-central.storage-download.googleapis.com/maven2/</url></mirror></mirrors></settings>
XML
```

## 4. 已知坑

| 现象 | 原因与处理 |
|---|---|
| Testcontainers 拉镜像 429 / 超时 | 没配 `hub.image.name.prefix=mirror.gcr.io/`。只对 Docker Hub 官方与常见镜像有效；不在 mirror.gcr.io 上的镜像（如部分 `chrislusf/*`）要换成能拉到的仓库，或改在 dev-aws 上验证 |
| 日志里有 `Failure when attempting to lookup auth config` | 没有 `~/.docker/config.json`，无害，可忽略 |
| ClickHouse 容器起不来或报 too many open files | 需要提高 nofile：`withCreateContainerCmdModifier(c -> c.getHostConfig().withUlimits(new Ulimit[] {new Ulimit("nofile", 262144L, 262144L)}))`；小内存下还要带 `merge_tree number_of_free_entries_in_pool_*=4`（见 T008、T005） |
| Elasticsearch 起不来，`vm.max_map_count` 过低 | 云端容器无权改内核参数，Testcontainers 里用单节点并设 `discovery.type=single-node`、`bootstrap.memory_lock=false`；仍不行就在 dev-aws 验证 |
| `docker build` 里 `RUN mvn`/`apt` 失败 | 构建容器内无法联网；先在外面 `make perf-jar` 打好 jar，Dockerfile 只 COPY |
| HTTP 客户端访问 `localhost` 走了代理 | 会话设置了 `JAVA_TOOL_OPTIONS` 代理，`localhost` 在 `nonProxyHosts` 里；自写的 `java.net.http.HttpClient` 用 `proxy(NO_PROXY)`，`curl` 加 `--noproxy '*'` |
| 出站 SSH（22）被拒 | 云端容器连不上 dev-aws；需要 dev-aws 的验证走用户电脑上的 Remote Control 会话 |

## 5. 什么时候必须去 dev-aws

- 需要真实 FISCO BCOS 链（T102、T104）。
- 需要常驻、带数据的依赖，或要测与 compose 配置（内存上限、鉴权）完全一致的行为。
- 压测（T012 的约定：发起端在远程）。

在 dev-aws 上运行未合并的分支时遵守 `docs/environments.md` 第 5 节：代理账号不直接操作 docker，经 `sudo trustscf-deps` 或由人确认。
