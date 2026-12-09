# 架构说明（草案，随 ADR 演进）

## 1. 服务清单

| 服务 | 职责 | 主要技术 | 数据存储 | 阶段 |
|---|---|---|---|---|
| gateway-edge | 对外入口、鉴权、限流 | Spring Cloud Gateway | Redis | P1 |
| iot-ingest | MQTT 接入、设备签名校验、写入 Kafka、WebSocket 推送 | Spring Boot | Redis（设备状态） | P1 |
| flink-jobs | 窗口聚合、异常检测、Merkle 批次生成 | Flink（JDK 21） | Kafka、ClickHouse | P1 |
| scf-core | 订单、收货、应收账款、融资申请与状态机 | Spring Boot、MyBatis-Plus | MySQL、Redis | P1 |
| reconcile | 四方对账、差异清单 | Spring Boot | MySQL | P1 |
| ledger | LedgerService 实现，链交互，本地消息表重试补偿 | FISCO BCOS Java SDK | MySQL（消息表）、链 | P1 |
| knowledge | 文档导入、切片、向量化、混合检索、问答 | Spring AI | Milvus、Elasticsearch、SeaweedFS（S3） | P2 |
| risk-agent | 风控 Agent、工具调用、人工确认、审计 | Spring AI、MCP | MySQL | P3 |
| llm-gateway | 多模型路由、限流、熔断、缓存、脱敏、计费 | Spring Cloud Gateway、Spring AI | Redis、MySQL | P4 |

P2、P3 阶段业务服务通过 `ModelClient` 抽象调用模型，P4 切换为经 llm-gateway 调用，业务代码不改。

## 2. 主数据流

```mermaid
flowchart LR
  D[设备模拟器] -->|MQTT QoS 1| E[EMQX]
  E --> I[iot-ingest]
  I --> K[(Kafka)]
  K --> F[flink-jobs]
  F --> C[(ClickHouse)]
  F -->|Merkle Root| L[ledger]
  S[scf-core] -->|状态变更事件| L
  L --> B[(FISCO BCOS)]
  S --> R[reconcile]
  KN[knowledge] -->|文档哈希| L
  A[risk-agent] -->|工具调用| S
  A -->|核验存证| L
  A --> LG[llm-gateway]
  KN --> LG
```

## 3. 数据存储分工

| 存储 | 用途 |
|---|---|
| MySQL | 业务数据、本地消息表 |
| Milvus | 文档向量 |
| Elasticsearch | 文档与台账的关键词检索，与向量结果混合召回 |
| ClickHouse | IoT 时序与聚合数据 |
| Redis | 分布式锁、幂等键、设备状态缓存、限流计数 |
| SeaweedFS（S3） | 文档原文、IoT 原始批次文件 |
| FISCO BCOS | 哈希、状态、关键事件 |

## 4. LedgerService（见 ADR-0002）

```java
public interface LedgerService {
    /** Anchor a hash for a business key; idempotent by business key and hash. */
    AnchorReceipt anchorHash(AnchorRequest request);

    /** Verify that the given hash matches the one recorded on chain. */
    VerifyResult verifyHash(BusinessKey businessKey, Digest hash);

    /** Record a receivable state transition as a compare-and-set on the expected state, idempotent by request id; rejects illegal transitions and request id reuse. */
    TxReceipt recordStateChange(StateChangeRequest request);

    /** Return the full on-chain history for a business key. */
    List<LedgerEvent> queryHistory(BusinessKey businessKey);
}
```

业务服务只依赖该接口，不感知底层链。FISCO BCOS 为首个实现，Besu 为可选适配。业务键不得含个人信息；写操作全部幂等，暂时故障抛 `LedgerUnavailableException` 由本地消息表重试。合约见 `contracts/ledger/`，参考实现与契约测试见 `spikes/ledger-fisco/`。

## 5. 关键机制

- 幂等：外部入口使用幂等键；上游重复推送用 Redis 分布式锁加唯一索引双重保障。
- 最终一致：链上写入不与数据库事务强绑定，采用本地消息表加重试与补偿。
- 并发安全：同一笔应收账款的状态变更使用乐观锁或分布式锁，防止超额融资与重复入账。
- 降级：网关与核心链路配置限流、熔断、降级；LLM 上游故障时可切换模型或返回降级结果。
- Agent 安全：工具白名单；高风险操作必须人工确认；工具调用幂等且全程审计；对文档内容做提示词注入防护。

## 6. 运行时与部署

- 依赖：全部部署在远程环境，不在本机运行；Docker Compose 按 profile 分组（base、data），通过 docker context 或 SSH 隧道操作远程主机。
- 本机：只运行 IDE、代理、被开发服务（连接远程依赖）与单元测试。
- 交付：Jenkins（远程）构建镜像并通过 Helm 部署到远程 Kubernetes（k3s 或托管集群，见后续 ADR）。
- 网络与安全：依赖端口不对公网开放，经 VPN、SSH 隧道或安全组白名单访问；开发使用最小权限账号。
- JDK：flink-jobs 使用 JDK 21，其余使用 JDK 25。

## 7. 待决问题

见 `docs/adr/`，计划中的 ADR：001 版本组合，002 账本抽象与兼容性，003 Flink 运行时分离，004 时序库，005 服务拆分边界，006 幂等与并发控制，007 混合检索，008 Agent 工具权限。
