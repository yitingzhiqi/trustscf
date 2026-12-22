# ADR-0032 测试覆盖率统计与展示

- 状态：已决定
- 日期：2026-12-22
- 关联任务：[T609](../tasks/T609.md)

## 背景

仓库有两百多个测试类，但拿不出覆盖率数字。目标是在 README 上给出一个可信、自动更新的数字，先看现状，不设门槛。

## 决策

1. **工具**：JaCoCo 0.8.16（支持 JDK 25），只作为 Maven 插件，放在根 POM 的 `coverage` profile，入口 `make coverage`。`make verify` 不变。
2. **口径**：只统计 `services/` 的单元测试。集成测试（`*IT`）要起容器，只在 Jenkins 跑，不计入；徽章文字写明 `unit test coverage`，避免误读。Flink 作业（JDK 21 独立构建）、spikes 与命令行工具不计入。
3. **汇总**：`tools/coverage` 模块用 `report-aggregate`，公共模块被其他模块测试执行到的行也算数。新增服务要加进该模块，`coverage-summary-test.sh` 会检查遗漏。
4. **徽章**：脚本从 CSV 生成 SVG，CI 在 main 上推到只存这一个文件的 `badges` 分支，README 直接引用。
5. **不设门槛**：避免为凑数字写没有断言价值的测试。以后要设，建议只卡新增代码。

## 备选方案

| 方案 | 不选的理由 |
|---|---|
| Codecov、Coveralls | 要注册第三方账号并授权仓库；多一个能影响 CI 的外部依赖 |
| 徽章放 GitHub Pages | 整站由静态演示的工作流一次性发布，两个工作流会互相覆盖 |
| 徽章提交到 main | main 受保护，且每次合并都多一个机器提交 |
| 各模块各出一份报告 | 公共模块的覆盖会被低估，也没有总数 |

## 后果

- 依赖数据库、消息队列的代码主要靠集成测试覆盖，所以 ledger、reconcile、scf-core、knowledge 的数字偏低，这不等于没有测试。
- `badges` 分支由机器强推，不要在上面做别的事。推送作业是 CI 里唯一有写权限的作业，只在 main 上运行，不执行仓库代码。
