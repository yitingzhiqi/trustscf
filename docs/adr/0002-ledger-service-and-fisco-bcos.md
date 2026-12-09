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
