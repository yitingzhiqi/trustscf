# ADR-0037 从控制器代码生成接口文档

- 状态：已决定
- 日期：2026-12-22
- 关联任务：[T613](../tasks/T613.md)

## 背景

对外接口只在各服务 README 里用文字描述，没有 OpenAPI，也没有能直接打开的接口页面。手写的文档还会和代码走偏。目标是文档由代码生成、忘了更新会被发现、在 GitHub Pages 上可浏览。

## 决策

1. **生成工具**：springdoc-openapi 3.0.3。3.0.x 按 Spring Boot 4.0 构建，与 ADR-001 一致；3.1 及以后按 Boot 4.1、4.2 构建，不用。
2. **只在测试里使用**：新模块 `services/common-apidoc` 封装 springdoc，各服务以 test 范围依赖它。服务运行时没有 springdoc，也没有 `/v3/api-docs` 端点。控制器上的说明用 `swagger-annotations-jakarta`（只有注解），经 `common-web` 引入。
3. **生成方式**：每个服务一个 `OpenApiDocsTest`，扫描包内所有 `@RestController`，以 mock 放进一个很小的 Web 上下文，读取映射、类型和注解。不需要数据库、消息队列或模型。
4. **防止走偏**：文档提交在 `docs/api`，`make verify` 比对，不一致就失败；`make api-docs` 重新生成。没写摘要的接口也会失败。
5. **公共部分统一补上**：认证方式、错误格式、`Idempotency-Key` 说明由 `ApiStyle` 添加。`X-Caller-Id`、`X-Caller-Roles` 由网关写入，对外文档不列。
6. **浏览页面**：Swagger UI（`swagger-ui-dist`，Apache-2.0），随静态演示一起发布到 `/api-docs/`。文件全部自带，不用 CDN；页面后面没有后端，所以关掉「Try it out」。
7. **范围**：gateway-edge 转发的六个服务，加内部的 llm-gateway。清单 A7 点名五个，补上 reconcile 与 iot-ingest，因为它们同样对外。

## 备选方案

| 方案 | 不选的理由 |
|---|---|
| 服务里直接带 springdoc 端点 | 每个服务多一批运行时依赖和一个要关掉的端点；导出还得先把服务和数据库起起来 |
| springdoc 的 Maven 插件 | 同样要启动完整应用 |
| 手写 OpenAPI 文件 | 七个服务三十多个接口，迟早和代码不一致 |
| Redoc | 阅读体验好，但一页只放一个文档，切换服务要另写 |
| Scalar | 包体约 55 MB，功能超出需要 |

## 后果

- 改对外接口时，PR 里会同时出现 `docs/api` 的差异，评审者能直接看到契约变化。
- 文档能保证路径、参数、类型与代码一致；说明文字和错误状态码由人写，仍要靠评审。
- llm-gateway 透传 JSON，没有请求类型可读，用 `OpenAiShapes` 描述常用字段，这部分是手写的。
- gateway-edge 自己的演示登录接口（WebFlux，只在一次性环境开）不在文档里。
