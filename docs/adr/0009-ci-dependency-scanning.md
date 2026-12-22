# ADR-0009 CI 依赖漏洞扫描工具

- 状态：已决定（待人评审 PR 后生效）
- 日期：2026-12-07
- 关联任务：T009

## 背景

T009 要求流水线包含依赖扫描，并“选一个工具说明理由”。约束：项目全部是 Java（Maven，两套构建：JDK 25 服务与 JDK 21 Flink）；Jenkins 在国内主机且不暴露公网；不引入付费服务；扫描失败要能阻止合并。

## 备选方案

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：OWASP Dependency-Check（Maven 插件 13.0.0） | 开源、Java 生态事实标准、以 Maven 插件运行（与 `make` 一致，开发者本地可复现）；有 Jenkins 插件展示趋势；按 CVSS 阈值失败 | 依赖 NVD 数据，需要免费 API Key；首次下载漏洞库较慢；误报需要维护抑制文件 |
| B：Trivy | 快；同时扫依赖、镜像、IaC | 2026 年 3 月发生供应链投毒（CVE-2026-33634，trivy-action 与部分发布物被篡改，窃取 CI 密钥）；对一个以“可信”为卖点的项目，CI 里用它需要额外的版本与摘要校验 |
| C：GitHub Dependabot | 零运维 | 只在 GitHub 上提示，不能作为 Jenkins 流水线的一道门；不覆盖镜像 |
| D：Snyk 等商业服务 | 数据质量高 | 需要账号与外网访问，免费额度有限 |

## 决策

选 A：OWASP Dependency-Check 13.0.0，放在根 POM 与 Flink POM 的 `dependency-scan` profile 中（不影响 `make verify`），统一入口 `make dependency-scan`。CVSS ≥ 7 构建失败；只扫运行时依赖（跳过 test 范围）；关闭需要账号的 OSS Index 与无关的 JS/.NET 分析器；抑制文件 `deploy/jenkins/dependency-check-suppressions.xml`，每条必须写明理由。

## 后果

- 好处：开发者本地与 CI 用同一命令；报告（HTML、XML）归档在 Jenkins。
- 代价：需要在 `.env` 配 `NVD_API_KEY`；漏洞库缓存在 `trustscf-maven` 卷里；有误报时要写抑制条目。
- 不覆盖：容器镜像里的操作系统包漏洞。P5 加镜像扫描时重新评估（届时 Trivy 若采用，需固定版本并校验签名与摘要）。

## 验证

- `-Pdependency-scan` 的插件配置已通过 `help:effective-pom` 解析；插件参数名按 13.0.0 的 `help` 输出核对。
- 真实扫描尚未运行：需要 NVD API Key，在 Jenkins 首次构建时验证并回填结果。

## 更新（2026-12-22，T609）

- **数据来源**：没有 `NVD_API_KEY` 时，`make dependency-scan` 改读 NVD 官方公开的年度数据文件（`nvdcve-2.0-*.json.gz`，Dependency-Check 13 自带支持），不再依赖 Key。起因是 Jenkins #34 因 Key 为空而失败。有 Key 时行为不变。
- **运行位置**：除 Jenkins 外，GitHub Actions 每周一、以及 PR 改到 POM 时跑同一个 `make` 目标，报告作为构建产物保存。定时跑是因为新 CVE 会在代码不变时出现。
- **没有选 Dependabot 告警**：理由同上表 C，且两套工具会各报一份、各要维护一份忽略清单。
