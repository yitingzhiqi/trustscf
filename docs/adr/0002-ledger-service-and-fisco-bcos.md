# ADR-0002 账本抽象 LedgerService 与 FISCO BCOS 兼容性

- 状态：已决定（2026-12-08 在 dev-aws 链上实测通过；接口与合约随 PR 评审）
- 日期：2026-12-07
- 关联任务：T006

## 背景

区块链在本项目只做存证与确权（交接说明第 2 节）：IoT 批次的 Merkle Root、文档哈希、应收账款状态变更要上链，原文放 MinIO。约束：

- 业务服务只依赖 `LedgerService` 接口，不感知底层链；FISCO BCOS 为首个实现，Besu 可选（架构文档第 4 节）。
- 链上写入不与数据库事务强绑定，用本地消息表 + 重试补偿（架构文档第 5 节），所以**每个写操作都必须幂等**，否则超时重试会重复上链。
- 同一笔应收账款的并发状态变更要防止超额融资（架构文档第 5 节）。
- 除 Flink 外所有服务用 JDK 25（ADR-001）；FISCO BCOS Java SDK 对 JDK 25 的兼容性未知（交接说明第 7 节）。

## 一、LedgerService 接口

以架构文档第 4 节草案为基础，做了三处收紧（契约见 `spikes/ledger-fisco/src/main/java/.../api/`）：

```java
public interface LedgerService {
    AnchorReceipt anchorHash(AnchorRequest request);              // 幂等：同键同哈希重放返回 created=false
    VerifyResult verifyHash(BusinessKey businessKey, Digest hash); // MATCH / MISMATCH / NOT_ANCHORED
    TxReceipt recordStateChange(StateChangeRequest request);      // 以 from 做 CAS；按 requestId 幂等，已处理的请求返回 applied=false
    List<LedgerEvent> queryHistory(BusinessKey businessKey);      // 按上链顺序
}
```

| 相对草案的变化 | 原因 |
|---|---|
| `String businessKey` 改为值类型 `BusinessKey`，字符集限 `[A-Za-z0-9:._-]`、最长 128 | 链上数据所有联盟成员可读，限制字符集挡住姓名、地址等自由文本；同时在编译期区分“键”和普通字符串 |
| `byte[] hash` 改为不可变值类型 `Digest`（恰好 32 字节、非全零） | `byte[]` 可被调用方改写、没有 `equals`；全零在合约里表示“未存证”，必须禁止 |
| `StateChangeRequest` 显式带 `from`（期望的当前状态） | 链上做比较并交换（CAS），两个并发请求只能成功一个，防止超额融资；与数据库乐观锁同一思路 |

异常模型：`HashConflictException`、`StateMismatchException`、`IllegalStateTransitionException` 是业务结果，不重试；`LedgerUnavailableException` 是暂时故障，`isRetryable()==true`，由本地消息表重试。因为写操作幂等，“超时但其实已上链”的情况重试后得到 `applied=false`，不会重复记录。

应收账款链上状态机（合约与 Java 枚举各一份，测试保证一致）：

```
NONE → CREATED → CONFIRMED → FINANCING_REQUESTED → FINANCED → SETTLED
                   │  ↑              │
                   │  └──(融资被拒)──┘
                   ├→ SETTLED（未融资直接结清）
CREATED/CONFIRMED → CANCELLED
```

## 二、合约设计

`contracts/ledger/TrustLedger.sol`，Solidity 0.8.11（FISCO BCOS 3.8.0 支持的最高版本）。

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：合约内校验状态机 + 存历史数组（选中） | 账本服务即使被攻破也无法跳过状态；历史一次 `call` 读出，SDK 不需要扫日志 | 状态机变更要部署新合约；历史占存储（联盟链上成本可接受） |
| B：合约只存最新值，历史靠事件日志 | 存储少 | 查询历史要按区块扫日志或依赖事件订阅，SDK 与链差异更大 |
| C：状态机只在 Java 校验，合约只记录 | 合约最简单 | 链上不再“确权”：任何持有私钥的服务都能写入非法状态，失去上链意义 |

其他取舍：

- **返回并行数组而不是 struct 数组**：所有 SDK 都能稳定解码，避免 ABI v2 tuple 在不同 SDK 版本上的差异。
- **只有一个 owner 可写**：P0 只有账本服务一个写入方；多机构角色留到需要时再加（后续 ADR）。
- **业务键原文放在事件和 calldata 里**：方便审计按键检索；因此键不得含个人信息（见上）。
- **重放判定（2026-12-08 修订）**：每个状态变更带稳定的 `requestId`（调用方本地消息表的行 ID，重试沿用同一个，新的业务决定换新 ID）。合约按 `(业务键, keccak256(requestId))` 记住已应用的请求及其迁移：同一请求再来一次返回 `applied=false`，即使状态已经走开又回来（如融资被拒后回到 `CONFIRMED`，迟到的旧融资请求不会再开一次融资）；同一 ID 用于不同迁移则回滚 `TL: request id reused`（`RequestIdConflictException`，不重试）。原方案只比较“当前状态 == 目标状态且上次的 from 相同”，状态回转后无法区分旧请求和新请求（Codex 评审阻塞项）。代价：每次变更多一个存储槽（约 2 万 gas 量级），对开发链可忽略。
- **共享用例**：`LedgerServiceContract` 同时跑参考实现（`InMemoryLedgerService`）和 FISCO 适配器（远程链 IT）；合约本身另用 EVM（ganache，london 硬分叉）跑了同一组重放场景（13 项通过）。

## 三、JDK 兼容性

| 组件 | 版本 | 结论 |
|---|---|---|
| FISCO BCOS Java SDK | 3.8.0（Maven Central 最新） | JDK 25 上离线部分全部通过 |
| bcos-sdk-jni（随 SDK） | 3.7.0，内置 linux x86_64/aarch64、macOS、Windows 原生库 | JDK 25 上可加载并创建密钥对 |
| FISCO BCOS 节点 | 3.12.1（Docker 镜像 `fiscoorg/fiscobcos:v3.12.1`，compatibility_version 3.12.1） | SDK 3.8.0 连接、部署、读写全部通过（权限模式开启） |

已在 JDK 25.0.x 上由 `make verify` 验证（`FiscoSdkJdkCompatTest`）：ECDSA 与国密 SM2 签名验签、按提交的 ABI 编码 `anchorHash` 调用、原生 JNI 库加载。

需要注意：

- SDK 用 `System.load` 加载原生库，JDK 24 起告警、未来版本会默认阻止（JEP 472）。**账本服务启动参数必须加 `--enable-native-access=ALL-UNNAMED`**，本模块测试已加。
- `webank-blockchain-java-crypto` 以 compile 范围带入 Lombok，已排除。

结论：**账本服务与其他服务一样使用 JDK 25，不需要 JDK 21 隔离。** 2026-12-08 在 dev-aws 上用 `eclipse-temurin:25.0.5.1_2-jdk-noble` 对真实链跑 `FiscoLedgerServiceIT` 11 项全部通过。

节点与 SDK 版本不同的原因：官方 Docker Hub 没有发布 `fiscobcos:v3.8.0` 镜像（3.x 只有 v3.0.0 至 v3.7.1 与 v3.12.1），为保持容器化部署，用户选择节点 3.12.1（2026-12-08）。Java SDK 在 Maven Central 的最新版仍是 3.8.0，与 3.x 节点协议兼容，已由集成测试验证。若以后 SDK 发布与节点对应的新版本，随版本矩阵一起升级。

建链时遇到的环境问题（与代码无关，记在 `spikes/ledger-fisco/README.md`）：`build_chain.sh` 从腾讯云 COS 下载 tassl 与 `get_account.sh` 均返回 403。处理：非国密链用系统 OpenSSL 3 软链代替 tassl；管理员账户在服务器上用 OpenSSL 生成 secp256k1 私钥、本地算出地址后经 `-a` 传入（不运行下载来的二进制）。`-a` 会自动开启权限模式（authCheck），合约部署与调用不受影响。

## 决策

1. 采用上述 `LedgerService` 接口与异常模型，作为 P1 `ledger` 服务和所有调用方的契约。
2. 采用合约方案 A。
3. 账本服务使用 JDK 25 + FISCO BCOS Java SDK 3.8.0，运行时开启原生访问；开发链节点 3.12.1（Docker），只监听 127.0.0.1，经 SSH 隧道访问。

## 后果

- 好处：业务服务的单元测试用 `InMemoryLedgerService`，不需要链；同一套契约测试 `LedgerServiceContract` 同时跑在内存实现与真实链上，保证两者行为一致。换 Besu 时只需新写一个适配器并通过同一套测试。
- 代价：状态机写死在合约里，修改需部署新合约并迁移（P0 不做代理升级）；业务键需要设计成不含个人信息的编号。
- 重新评估：P1 接入业务后若需要多机构写入或状态机变化频繁；FISCO BCOS 发布支持更高 Solidity 版本时；SDK 有 4.x 时。

## 验证

| 验收标准（T006） | 状态 | 证据 |
|---|---|---|
| 在远程环境起链 | 完成 | dev-aws 单节点（Docker，`fiscoorg/fiscobcos:v3.12.1`，group0），P2P 30300、RPC 20200 只监听 127.0.0.1；PBFT 正常出块，日志无 error；节点常驻内存约 20 MiB |
| Solidity 存证合约可部署 | 完成 | solc 0.8.11 编译；`FiscoLedgerServiceIT` 每次在链上部署新合约（权限模式下部署未被拒）；另在 ganache 上跑过 12 项行为检查 |
| Java SDK 完成写入哈希与校验读取 | 完成 | JDK 25 容器内 `./mvnw -pl spikes/ledger-fisco -am verify`：单测 44 项、`FiscoLedgerServiceIT` 11 项全部通过（0 失败 0 跳过，IT 16 s），2026-12-08 |
| JDK 兼容性结论与 LedgerService 接口草案写入 ADR-002 | 完成 | 本文 |

## 补充：P1 ledger 服务实现（T102，2026-12-09）

接口与合约没有改动。spike 里的契约类型原样移到 `services/ledger-api`（包名 `io.github.yitingzhiqi.trustscf.ledger.api`，无第三方依赖），这回答了“LedgerService 接口放哪个模块”这个留到 P1 的问题：调用方（scf-core、flink-jobs 的调用端）只依赖 `ledger-api`，不依赖 ledger 服务本身，`services/pom.xml` 的 enforcer 规则允许 `*-api`。FISCO 适配器、内存参考实现、共享契约测试 `LedgerServiceContract` 移到 `services/ledger`；`spikes/ledger-fisco` 保持原样作为 T006 的记录，不被任何服务依赖。

### 写请求怎么走

1. `POST /api/ledger/anchors`、`POST /api/ledger/state-changes` 先校验，再在**一个数据库事务**里做去重检查并插入 `ledger_message` 一行（`PENDING`）。
2. 提交后立刻试一次上链（`dispatch-on-accept`，默认开）：链正常时调用方直接拿到回执（200）；链不可用时返回 202“已受理”，不报错。
3. 后台调度器每 2 秒扫描到期的 `PENDING` 消息重试，指数退避（2 秒起翻倍，上限 10 分钟），第 10 次仍失败转 `DEAD`（死信），由运维人工重放（接口自 T615 起为 `POST /api/ledger/ops/messages/{id}/replay`，见 ADR-0039）。
4. 合约规则拒绝（哈希冲突、状态不符、非法迁移、request id 被另一迁移占用）是业务结果，记 `FAILED`，不重试；同一请求再来返回同一个错误码。

### 取舍

| 问题 | 选择 | 备选与放弃原因 |
|---|---|---|
| 幂等键 | 自然键：锚定用（业务键，哈希），状态变更用（业务键，request id），与合约的幂等规则一致；`dedup_key` 唯一索引兜底并发 | `Idempotency-Key` 请求头 + Redis（common-idempotency）：多一个依赖，且调用方重试时可能换键，自然键更可靠 |
| 多个 worker 不重复发送 | “租约”：`UPDATE ... SET attempts=attempts+1, next_attempt_at=now+60s WHERE status='PENDING' AND next_attempt_at<=now`，改到 1 行才算拿到；记录结果时再带上 `attempts` 条件，过期 worker 的结果被忽略 | `SELECT ... FOR UPDATE SKIP LOCKED`：要在链调用期间持有事务和行锁，链慢时占满连接池 |
| 链调用与数据库事务 | 链调用在事务之外；即使“超时但其实已上链”，重试拿到 `applied=false`，不会重复记录 | 把链调用放进事务：不可能真正原子，还会拉长事务 |
| 链不可用时服务能否启动 | 第一次用到时才连链（`LazyContractGateway`），连不上抛 `LedgerUnavailableException`，下次再连；就绪探针只看数据库 | 启动时连链：链挂了服务也起不来，正好违背“已受理、恢复后补上” |
| 冲突哈希 | 同一业务键已有另一哈希的未失败消息时直接 409，不占一次链调用 | 全交给合约判：多一次注定失败的交易 |
| 同一业务键的状态变更顺序 | 按受理顺序（消息 id）串行：更早的同键状态变更仍是 `PENDING` 或 `DEAD` 时，后来的不发送（扫描 SQL 与单条发送前都检查）；`DEAD` 的前驱会挡住后继，直到人工重放（Codex 评审 P1） | 只按到期时间排序：链恢复时后继可能先到链上，CAS 失败被记为 `FAILED`，再也补不上 |
| 标识符大小写 | 表用 `utf8mb4_bin`，业务键、request id、去重键区分大小写，与合约一致（Codex 评审 P1） | 默认 `utf8mb4_0900_ai_ci`：`DOC-A` 与 `doc-a` 被当成同一键，第二个锚定被误判为重复 |
| 运维接口放哪（重放自 T615 起改为经网关、须 `OPERATOR` 角色，见 ADR-0039） | 消息查询、死信列表、重放都放在 `/api/ledger/internal/` 下；gateway-edge 对 `/api/*/internal/**` 一律 403（ADR-0010），外部持令牌的调用方够不到，运维在内网或经 SSH 隧道调用（Codex 评审 P1） | 放在普通 `/api/ledger/` 下靠网关加角色校验：P1 网关只有粗粒度授权，任何合法令牌都能重放死信 |
| 退避抖动 | 暂不加随机抖动 | 单实例够用；多实例同时恢复时可能扎堆，P2 扩容时再加 |

### 与 ADR-005 的关系

ADR-005 写的是“ledger 消费上链请求事件”。T102 先提供 HTTP 受理接口（验收标准只要求 API）；调用方在自己的业务事务里写本地消息表、再调本接口（T105），或由 Kafka 消费者调用同一个 `LedgerCommandService`（需要时在 T104/T105 加，消费者天然幂等，因为受理按自然键去重）。

### 部署

- 库 `trustscf_ledger`、账号 `trustscf_ledger`（只对本库有权限，`deploy/compose/mysql/init/02-service-accounts.sh`，密码 `MYSQL_LEDGER_PASSWORD`）。
- 运行模式 `TRUSTSCF_LEDGER_CHAIN_MODE` 必填（`FISCO` / `IN_MEMORY`），没有默认值，防止部署时悄悄落到内存账本。
- jar 清单带 `Enable-Native-Access: ALL-UNNAMED`，`java -jar` 不需要额外参数。

### 部署注意：链上账号必须固定

合约只认部署者（owner）写入。SDK `config.toml` 的 `[account]` 若只写 `keyStoreDir`、不写 `accountFilePath`/`accountAddress`，SDK 每次启动都随机生成一把新私钥：服务重启后、或部署合约与调用合约的不是同一个进程时，所有写交易都会被合约拒绝（`status 16: TL: caller is not the owner`），消息表里表现为一直重试的 `LEDGER.UNEXPECTED`。dev-aws 真链测试第一次就是这样失败的。部署时必须用 `accountFilePath` 指向固定私钥，私钥文件为 PKCS#8 PEM（`-----BEGIN PRIVATE KEY-----`，如 `openssl ecparam -name secp256k1 -genkey -noout | openssl pkcs8 -topk8 -nocrypt`）；SEC1 格式（`BEGIN EC PRIVATE KEY`）SDK 3.8.0 读不了。私钥不进仓库。

### 验证（T102）

| 内容 | 测试 | 环境 |
|---|---|---|
| 重试退避、死信、规则拒绝不重试、未知错误不泄露消息 | `RetryPolicyTest`、`LedgerMessageDispatcherTest` | `make verify` |
| 去重、并发插入竞争、request id 复用、非法迁移不落库、重放 | `LedgerCommandServiceTest` | `make verify` |
| HTTP 状态码与输入校验 | `LedgerControllerTest` | `make verify` |
| 契约测试（内存实现）、FISCO 适配器映射、JDK 25 兼容 | `InMemoryLedgerServiceTest`、`FiscoLedgerServiceTest`、`FiscoSdkJdkCompatTest` | `make verify` |
| 真实 MySQL 8.4：重复与并发提交只上链一次、链故障时 202 且恢复后补上、退避翻倍、死信与重放、就绪不依赖链 | `LedgerServiceIT`（11 项） | 云端临时容器，2026-12-09 通过 |
| 后台调度器自动补链（真实时钟） | `LedgerAutoRecoveryIT` | 云端临时容器，2026-12-09 通过 |
| 真实链：契约测试 + 服务端到端 | `FiscoLedgerServiceIT`、`LedgerServiceFiscoIT`（需 `FISCO_CONFIG`） | dev-aws FISCO BCOS 3.12.1，2026-12-09 通过（契约 15 项 + 端到端 1 项） |

### 验证（T110）

| 演示 | 全部断言与清理 | 总耗时 | 额外峰值内存与磁盘 | 最终块高 |
|---|---|---|---|---|
| `CHAIN=fisco make demo-p1` | 通过；退出后无残留容器、卷与链目录 | 4 分 2 秒（含构建） | 见表下 | 15（14 笔本故事交易） |
| `CHAIN=fisco make demo-p2` | 通过；另测 `KEEP=1` 后 `make demo-p2-down` 连链清理干净 | 1 分 29 秒（含构建） | 见表下 | 11 |
| `CHAIN=fisco make demo-p3` | 通过（E1 两个审计锚点块高 27、29） | 5 分 3 秒（含构建） | 见表下 | 32 |

2026-12-12 由评审者在云端会话（4 核 15 GB）实跑，节点 `fiscoorg/fiscobcos:v3.12.1`、SDK 3.8.0、JDK 25。额外资源：镜像约 287 MB；单独建链加部署合约约 9 秒，节点建链后约 170 MiB 内存（云端会话实测，比 dev-aws 常驻时的约 20 MiB 高，按此预留）；链工作目录约 4 MB。
