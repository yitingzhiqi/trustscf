# ADR-0001 构建工具与 JDK 25 版本矩阵

- 状态：已决定（2026-12-08 人已确认停在 Spring Boot 4.0）
- 日期：2026-12-07
- 关联任务：T003

## 背景

AGENTS.md 给出的是候选组合：JDK 25、Spring Boot 4.x、Spring Cloud 2025.1.x、Spring AI 2.x、Nacos。交接说明明确指出这些兼容性未经核实，需要实测。约束：

- 不超过 9 个微服务，注册与配置用 Nacos，因此必须有 Spring Cloud Alibaba（SCA）。
- 业务代码经 `ModelClient` 调用模型，底层用 Spring AI。
- Flink 作业独立用 JDK 21（ADR-003），不受本 ADR 约束。

## 官方兼容关系（2026-12-07 查证）

| 组件 | 最新版 | 对应 Spring Boot | 来源 |
|---|---|---|---|
| Spring Cloud 2025.1.x（Oakwood） | 2025.1.5 | 4.0.x（BOM 内置 4.0.10） | spring-cloud-release Supported Versions 页；Maven Central 上 2025.1.5 的 POM |
| Spring Cloud 2026.0.x | 2026.0.0 | 4.1.x | Maven Central |
| Spring Cloud Alibaba | 2025.1.0.0 | 4.0.0（配 Cloud 2025.1.0，Nacos 3.1.1） | sca.aliyun.com 版本说明 |
| Spring AI 2.0.x | 2.0.3 | 4.0.x 与 4.1.x | Spring AI 2.0 Getting Started |
| Spring Boot | 4.2.0 已发布 | — | Maven Central |

关键约束：**SCA 目前只有对应 Boot 4.0 的版本**，没有对应 Spring Cloud 2026.0 / Boot 4.1 的版本。Spring Cloud 启动时还有兼容性校验，Boot 版本不匹配会直接拒绝启动。所以“Boot 4.x + Cloud 2025.1.x + Nacos”实际上只能是 Boot 4.0.x。

## 备选方案

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：JDK 25 + Boot 4.0.10 + Cloud 2025.1.5 + SCA 2025.1.0.0 + Spring AI 2.0.3 | 全部有官方对应关系；Nacos 可用；实测通过 | Spring AI 2.0.3 本身按 Boot 4.1 编译，需在 Boot 4.0 上运行（官方声明支持，已实测） |
| B：JDK 25 + Boot 4.1.x + Cloud 2026.0 + Spring AI 2.0/2.1，注册配置改用 Consul 或 K8s 原生 | 版本最新 | 放弃 Nacos，与产品简报不符；国内岗位常见技术栈少一项 |
| C：Boot 4.1 + Cloud 2025.1 + SCA 强行混用 | 版本较新 | 非官方组合，需关闭 Spring Cloud 兼容校验，属于“悄悄绕过”，违反 AGENTS.md 第 10 节 |
| D：回退 JDK 21 | 最保守 | 没有必要：JDK 25 实测全部通过 |

构建工具：Maven（任务默认）。Gradle 没有明显优势：所有 BOM 都是 Maven 形态，Spring Boot、SCA 文档以 Maven 为主，学习者已有 Java 经验更熟悉 Maven。

## 决策

选方案 A，构建工具 Maven 3.9.11（经 Maven Wrapper 固定）。它是唯一一套既满足“Nacos”又全部落在官方兼容矩阵内、且已在 JDK 25 上实测通过的组合。

| 项 | 版本 |
|---|---|
| JDK | 25（实测 25.0.5.1；任何 OpenJDK 25 发行版均可，推荐 Temurin） |
| Maven | 3.9.11（`./mvnw`） |
| Spring Boot | 4.0.10（Spring Framework 7.0.11，Tomcat 11.0.27） |
| Spring Cloud | 2025.1.5（Commons 5.0.5） |
| Spring Cloud Alibaba | 2025.1.0.0（Nacos 客户端 3.1.1） |
| Nacos 服务端 | 3.1.1（与客户端同版本） |
| Spring AI | 2.0.3（OpenAI 协议实现基于 openai-java 4.101.0） |
| MyBatis-Plus | 3.5.19（`mybatis-plus-spring-boot4-starter`，T004 实测） |
| Testcontainers | 2.0.5（由 Boot 管理） |

版本统一在根 `pom.xml` 管理：父 POM 为 `spring-boot-starter-parent`，再依次导入 Spring Cloud、Spring AI、SCA 三个 BOM。**导入顺序有意义**：同一构件被多个 BOM 管理时先导入的生效，SCA 放最后，避免它把 Spring 已管理的库降级。

## 后果

好处：

- 所有服务共享一份版本矩阵，升级只改根 POM 一处。
- `make verify` 带 enforcer 静态检查：JDK 必须是 25、Maven ≥ 3.9、POM 内无重复依赖、传递依赖不得被降级（已知例外见下）。

代价与已知例外：

- 生态已开始按 Boot 4.1 编译：Spring AI 2.0.3 依赖 Boot 4.1.3 的 `spring-boot-starter-restclient/webclient`、Micrometer 1.17 与较新的 kotlin-reflect；MyBatis-Plus 3.5.19 的 boot4 starter 依赖 Boot 4.1.0 的 `spring-boot-autoconfigure`、`spring-boot-starter-jdbc`。我们用父 POM 与 BOM 把它们压回 Boot 4.0.10 的版本。enforcer 的 `requireUpperBoundDeps` 对这些构件逐个显式豁免（规则不支持通配符），其余任何降级仍会让构建失败。`vm-ai` 与 `libs-compat` 的测试证明这样运行正常。
- 测试 JVM 需显式以 agent 方式加载 Mockito（JDK 21 起自挂载会告警，未来 JDK 会禁止），已在根 POM 的 surefire/failsafe `argLine` 中处理。
- Maven Wrapper 默认从 Maven Central 下载，国内服务器可能较慢，可在 `~/.m2/settings.xml` 配阿里云镜像，不改仓库。

何时重新评估：

- SCA 发布对应 Spring Cloud 2026.0 / Boot 4.1 的版本时，评估整体升到 Boot 4.1，并去掉上述豁免。
- Boot 4.0.x 的 OSS 支持期结束前（以 spring.io 支持表为准）。
- Spring AI 2.1 若要求 Boot 4.1，则在此之前 AI 相关服务停留在 2.0.x。

## 验证

`spikes/version-matrix/`（三个模块，均在 JDK 25.0.5.1 上通过）：

| 模块 | 验证内容 | 测试 | 运行于 |
|---|---|---|---|
| vm-web | Boot 4 Web + Actuator 启动、健康检查 UP、请求由 JDK 25 虚拟线程处理、404 | `VmWebApplicationTest`（3） | `make verify` |
| vm-cloud | Spring Cloud + Nacos 自动配置在关闭 Nacos 时可启动、健康 UP、回退本地默认值 | `VmCloudApplicationTest`（3） | `make verify` |
| vm-cloud | 真实 Nacos 3.1.1：启动时从 Nacos 读配置（非 optional，读不到即启动失败）、服务注册并经 `DiscoveryClient` 可见、健康 UP | `NacosRoundTripIT`（3） | `make test-integration`（Testcontainers） |
| vm-ai | Spring AI OpenAI 自动配置 + `ChatClient` 经 OpenAI 协议往返（进程内桩服务，不调真实模型）；上游 500 时返回错误而不是假答案；健康 UP | `VmAiApplicationTest`（3） | `make verify` |

反向验证：用 JDK 21 执行 `./mvnw validate`，enforcer 按预期拒绝构建。
