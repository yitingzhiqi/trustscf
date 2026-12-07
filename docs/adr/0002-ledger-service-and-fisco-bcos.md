# ADR-0002 账本抽象 LedgerService 与 FISCO BCOS 兼容性

- 状态：草案（接口与合约已定稿待评审；链上实测待远程环境起链后回填）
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
    TxReceipt recordStateChange(StateChangeRequest request);      // 以 from 做 CAS；重放返回 applied=false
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
- **重放判定**：当前状态 == 目标状态且上一次变更的 `from` 相同，才视为重放；否则按 CAS 规则拒绝。

## 三、JDK 兼容性

| 组件 | 版本 | 结论 |
|---|---|---|
| FISCO BCOS Java SDK | 3.8.0（Maven Central 最新） | JDK 25 上离线部分全部通过 |
| bcos-sdk-jni（随 SDK） | 3.7.0，内置 linux x86_64/aarch64、macOS、Windows 原生库 | JDK 25 上可加载并创建密钥对 |
| FISCO BCOS 节点 | 3.8.0（官方推荐 SDK 3.7.0+，Solidity ≤ 0.8.11） | 待远程起链验证 |

已在 JDK 25.0.x 上由 `make verify` 验证（`FiscoSdkJdkCompatTest`）：ECDSA 与国密 SM2 签名验签、按提交的 ABI 编码 `anchorHash` 调用、原生 JNI 库加载。

需要注意：

- SDK 用 `System.load` 加载原生库，JDK 24 起告警、未来版本会默认阻止（JEP 472）。**账本服务启动参数必须加 `--enable-native-access=ALL-UNNAMED`**，本模块测试已加。
- `webank-blockchain-java-crypto` 以 compile 范围带入 Lombok，已排除。

结论（暂定）：**账本服务可以与其他服务一样使用 JDK 25，不需要 JDK 21 隔离。** 若远程实测 `FiscoLedgerServiceIT` 在 JDK 25 失败，再按任务文件的预案把 ledger 服务单独改用 JDK 21 镜像（与 Flink 相同做法，见 ADR-0003）。

## 决策

1. 采用上述 `LedgerService` 接口与异常模型，作为 P1 `ledger` 服务和所有调用方的契约。
2. 采用合约方案 A。
3. 账本服务使用 JDK 25 + FISCO BCOS Java SDK 3.8.0，运行时开启原生访问。

## 后果

- 好处：业务服务的单元测试用 `InMemoryLedgerService`，不需要链；同一套契约测试 `LedgerServiceContract` 同时跑在内存实现与真实链上，保证两者行为一致。换 Besu 时只需新写一个适配器并通过同一套测试。
- 代价：状态机写死在合约里，修改需部署新合约并迁移（P0 不做代理升级）；业务键需要设计成不含个人信息的编号。
- 重新评估：P1 接入业务后若需要多机构写入或状态机变化频繁；FISCO BCOS 发布支持更高 Solidity 版本时；SDK 有 4.x 时。

## 验证

| 验收标准（T006） | 状态 | 证据 |
|---|---|---|
| 在远程环境起链 | 未完成 | 依赖远程主机，步骤见 `spikes/ledger-fisco/README.md` |
| Solidity 存证合约可部署 | 部分 | solc 0.8.11 编译通过；在本地 EVM（ganache，London 分叉，仅临时验证、未入库）部署并跑通 12 项行为检查（幂等、冲突、非 owner、CAS、非法与终态迁移、历史顺序）。FISCO 链上部署由 `FiscoLedgerServiceIT` 完成，待起链后运行 |
| Java SDK 完成写入哈希与校验读取 | 部分 | 离线部分在 JDK 25 通过；链上读写由 `FiscoLedgerServiceIT`（复用契约测试）验证，待运行 |
| JDK 兼容性结论与 LedgerService 接口草案写入 ADR-002 | 完成 | 本文 |
