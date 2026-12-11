# ADR-0010 gateway-edge 的鉴权与限流

- 状态：已决定（待人评审 PR 后生效）
- 日期：2026-12-09
- 关联任务：T108

> 编号说明：0006–0009 已被占用或预留（0006 并发控制、0007 混合检索、0008 Agent 工具权限、0009 CI 依赖扫描），故用 0010。

## 背景

- gateway-edge 是 P1 唯一公网入口（ADR-005），要做三件事：鉴权、按调用方限流、路由到 scf-core、reconcile、ledger 的公开接口。
- 前端选型未定，本任务只面向 API 调用方（核心企业、供应商、资金方的系统对接）。
- P1 没有身份提供方（IdP，例如 Keycloak），也不做账号体系；dev-aws 只有 2 核 4 GB，不再加常驻组件。
- 网关可能多副本，限流计数必须共享；Redis 已在 base 组常驻。

## 备选方案

**1. 网关实现**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：Spring Cloud Gateway Server WebFlux（选中） | 自带 `RequestRateLimiter` + `RedisRateLimiter`（Lua 脚本令牌桶，原子执行）；非阻塞，少量线程扛大量并发连接，适合纯转发 | 是响应式栈，不能直接复用 servlet 版 common-web，请求 id、错误格式要写响应式版本 |
| B：Spring Cloud Gateway Server WebMVC | 与 common-web 同栈 | 官方限流基于 Bucket4j，要用 Redis 还需新增 bucket4j-redis 依赖；生态资料少 |

**2. 鉴权方式**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：API Key | 实现最简单，调用方好理解 | 网关要维护密钥库（存哈希、吊销、轮换），每次请求查一次存储；Key 不带过期时间和身份声明，泄露后长期有效 |
| B：JWT（HS256 共享密钥）（选中） | 无状态，网关只验签不查库；自带过期时间（`exp`）、签发方（`iss`）、受众（`aud`）、调用方（`sub`）；Spring Security 资源服务器开箱即用，不自写加解密 | 谁拿到密钥谁就能签发令牌，密钥只能放网关与签发方；吊销只能靠短有效期或轮换密钥 |
| C：JWT（RS256，经 JWKS 取公钥） | 网关只有公钥，不能伪造令牌；可接 IdP 自动轮换 | 必须有签发方暴露 JWKS，P1 没有 IdP |

**3. Redis 故障时限流怎么办**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：放行（fail-open）（选中） | 唯一入口不因 Redis 故障整体不可用 | Redis 故障期间没有限流保护 |
| B：拒绝（fail-closed） | 下游始终受保护 | Redis 一抖动，所有 API 都 503 |

## 决策

- 用 **Spring Cloud Gateway Server WebFlux**，路由在 Java 里按配置 `trustscf.gateway.routes` 生成：`/api/scf/**` → scf-core，`/api/reconcile/**` → reconcile，`/api/ledger/**` → ledger，路径原样转发；上游地址来自环境变量（`SCF_CORE_URI` 等，默认是 compose/Kubernetes 的服务名）。P1 不接 Nacos 服务发现，换成 `lb://` 只需改配置并加 discovery 依赖，届时另行批准。
- 鉴权用 **JWT，P1 用 HS256**。必须有 `exp`、`iss`、`aud`、`sub`，`sub` 即调用方 id，只允许 `[A-Za-z0-9:._-]{1,64}`（它会进 Redis 键、请求头和日志；冒号是 T112 加的，见下方补充）。时钟偏差容忍 30 秒。只认 `Authorization: Bearer` 头，不认查询参数里的令牌（URL 会进访问日志和浏览器历史）。拒绝 `alg: none` 与其他算法。密钥 `GATEWAY_JWT_SECRET`（Base64，≥ 256 位）只放环境变量，缺失或过短网关拒绝启动。
  - 以后有 IdP 时切换到 RS256 + JWKS：只换 `ReactiveJwtDecoder` 的构建方式（`issuer-uri` 或 `jwk-set-uri`），路由、限流、下游不变。
  - P1 的令牌由运维用 `services/gateway-edge/scripts/dev-token.sh` 签发（短有效期，默认 15 分钟），这不是 IdP，只用于开发和演示。
- 授权（P1 粗粒度）：`/api/**` 需要合法令牌；`/api/*/internal/**`（服务间接口）一律 403，不转发；`/livez`、`/readyz`、`/actuator/health/**`、`/actuator/info` 开放；其他路径一律拒绝。细粒度授权见下方「补充：角色声明（T112）」。
- 限流：`RedisRateLimiter` 令牌桶，键为 `<前缀>:caller:<sub>`，Spring Cloud Gateway 会再加上路由 id，所以**每个调用方对每个上游服务各有一个桶**。默认每秒补 20 个、桶容量 40，可用 `GATEWAY_RATE_LIMIT_PER_SECOND`、`GATEWAY_RATE_LIMIT_BURST` 调整；键前缀 `GATEWAY_RATE_LIMIT_KEY_PREFIX` 用于开发与 CI 共用 Redis 时区分（AGENTS.md 5.1）。超限返回 429，带 `X-RateLimit-*` 头和统一错误格式（`COMMON.TOO_MANY_REQUESTS`、`requestId`），请求不到达上游。未认证的请求在限流之前就被拒绝，不消耗任何桶。
- Redis 故障时**放行**：Redis 超时设为 500 ms，避免拖慢所有请求；Redis 健康检查不参与网关的 health/readiness，免得 Redis 故障把唯一入口摘掉。Redis 由自己的监控告警。
- 下游信任边界：网关转发前删除 `Authorization`、`Cookie`，删除客户端自带的 `X-Caller-Id` 与 `X-Caller-Roles`，再写入验证过的 `sub` 与 `roles`。下游服务不对公网开放（ADR-005），信任这两个头。
- 日志：网关自己的访问日志只记白名单字段（方法、不含查询串的路径、状态码、路由、调用方、请求 id、耗时），不记任何头、查询串和请求体。Spring Cloud Gateway 的 `ObservedRequestHttpHeadersFilter` 在 DEBUG 级别会打印所有转发头（T108 测试中发现），在 `application.yml` 把它固定为 INFO，开 `org.springframework.cloud.gateway=DEBUG` 也不会泄露；reactor-netty 的 wiretap 不得在非一次性环境开启。common-core 的 JSON 脱敏是第二道防线。
- 错误：401/403/404/429 之外的网关错误也用平台统一格式（RFC 9457 + `code` + `requestId`）；上游连不上返回 503 `COMMON.DEPENDENCY_UNAVAILABLE`，不回显上游地址。401 不说明令牌为什么无效。

## 补充：角色声明（T112，2026-12-11）

背景：P1 复盘 R4，持有任何有效令牌的调用方都能替买方确权。用户在三种角色来源中选了「JWT 带角色、网关转发」（另两种是 scf-core 本地配置表、scf-core 角色库表）：角色和身份一起由签发方决定，换成 IdP 后不需要改下游。

- 令牌可带可选声明 `roles`：字符串数组，最多 8 个，每个必须匹配 `[A-Z][A-Z0-9_]{0,31}`。格式不对（不是数组、小写、含逗号或空格、超过 8 个）整个令牌 401，不说明原因。没有 `roles` 是合法的，表示没有角色。
- 网关只保证角色是签发方给的、格式安全，不判断角色能做什么：转发前删掉客户端自带的 `X-Caller-Roles`，有角色时写入去重、排序、逗号分隔的值。
- 授权在各服务里做：scf-core 的角色表与「角色 + 单据上的当事方 id」规则见 `services/scf-core/README.md`。服务不认识的角色名忽略，不报错（令牌可能带给别的服务的角色）。
- 角色名约定：`BUYER`、`SUPPLIER`、`FUNDER`、`RISK_AGENT`（P3 风控 Agent，只读）。新增角色先在使用它的服务里定义含义，再由签发方发放。
- 调用方 id 字母表加入冒号：scf-core 授权时把 `X-Caller-Id` 与单据上的当事方 id 逐字比较，当事方 id 允许 `[A-Za-z0-9][A-Za-z0-9:._-]*`（最长 64），调用方 id 必须能表示每一个合法当事方，否则带冒号的当事方永远无法操作自己的单据（Codex 在 PR 43 指出）。冒号对 Redis 限流键无歧义：键的前缀固定，`sub` 只出现在末尾。
- 开发令牌：`ROLES=BUYER services/gateway-edge/scripts/dev-token.sh BUYER-0001`。
- 代价：改角色要重新签发令牌（有效期短，影响小）；HS256 密钥泄露的后果从「冒充任意调用方」扩大到「冒充任意调用方并自封任意角色」，密钥保管要求不变。

## 后果

- 好处：网关无状态，只依赖 Redis 做计数；鉴权全靠 Spring Security 的成熟实现；以后接 IdP 改动集中在一个 Bean。
- 代价：HS256 密钥一旦泄露可伪造任意调用方，必须只放网关与签发方，定期轮换（轮换期间可同时接受新旧两把密钥，届时再实现）；令牌无法单独吊销，只能靠短有效期；Redis 故障期间没有限流。
- 网关不能直接用 servlet 版 common-web，请求 id 与错误格式在网关里有一份响应式实现，规则（请求 id 格式、错误字段）与 common-web 保持一致。
- 重新评估：出现 IdP 或第三方调用方、需要单独吊销令牌、需要按套餐区分限额、或 Redis 故障频繁时。

## 验证

- `make verify`（`GatewayEdgeTest`、`SecurityConfigTest`，不连 Redis，限流用内存替身）：三条路由、路径原样转发；无令牌 / 签名错误 / 过期 / 无 `exp` / 签发方错误 / 受众错误 / 无 `sub` / `sub` 含换行 / `alg: none` / 查询参数传令牌全部 401 且上游未被调用；内部接口 403；未知前缀 404；上游不可达 503 且不暴露地址；`Authorization`、`Cookie` 不转发、伪造的 `X-Caller-Id` 被覆盖；`roles` 去重排序后以 `X-Caller-Roles` 转发、客户端伪造的 `X-Caller-Roles` 被删除、`roles` 格式错误（非数组、含逗号、小写、超过 8 个）401（T112）；DEBUG 级别下日志中没有令牌、签名、Cookie、自定义密钥头；缺失、过短、非 Base64 的密钥让启动失败。
- `make test-integration`（`GatewayEdgeRedisIT`，Testcontainers Redis 8.4.9）：突发容量 3 时第 4 次返回 429 且带 `X-RateLimit-Remaining: 0`，上游未被调用；Redis 里出现按路由和调用方区分的桶；换一个调用方不受影响；1 秒后令牌补回；未认证请求不产生任何 Redis 键；停掉 Redis 后请求在 3 秒内放行，鉴权仍然生效。
- 2026-12-09 在云端临时容器（JDK 25.0.5、Docker）全部通过；`make dev-run S=gateway-edge` 手动验证了无令牌 401、带令牌转发、未知前缀 404。
