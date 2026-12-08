# main 分支保护设置步骤

T001 产出。分支保护只能由仓库管理员在 GitHub 页面设置，代理不代办。

前提：仓库为**公开**仓库。GitHub 免费账户的私有仓库不支持分支保护与规则集。

## 用规则集（Rulesets）设置

1. 打开仓库页面，进入 **Settings → Rules → Rulesets**。
2. 点 **New ruleset → New branch ruleset**。
3. **Ruleset name** 填 `main`（当前生效规则集即此名），**Enforcement status** 选 `Active`。
4. **Bypass list** 留空（连管理员也走 PR）。
5. **Target branches** 点 **Add target → Include default branch**。
6. 在 **Branch rules** 中勾选：
   - [x] **Restrict deletions**：禁止删除 main
   - [x] **Block force pushes**：禁止强推
   - [x] **Require a pull request before merging**
     - Required approvals 设为 `0`（个人项目没有第二个评审人；由你阅读后自己合并）
     - [ ] Dismiss stale pull request approvals when new commits are pushed：审批数为 0 时无作用，暂不勾；以后要求审批时再勾选，避免新提交沿用旧批准
     - [x] Require conversation resolution before merging（Codex 的评审意见必须处理完）
     - Allowed merge methods 只保留 **Merge**（合并提交）。叠加的 PR 依次合并时，合并提交保留各分支的原始提交，上层 PR 无需改写历史即可跟上 main
   - [ ] **Require status checks to pass**：T009 接入 Jenkins 后再勾选，并选择 Jenkins 上报的检查名
   - [ ] Require linear history：与合并提交冲突，不勾
7. 点 **Create** 保存。

## 验证

用只读方式核对生效结果，不向 `main` 推送任何提交：

```bash
gh api repos/<owner>/trustscf/rules/branches/main
```

期望输出包含 `deletion`、`non_fast_forward`，以及 `pull_request` 规则中
`"required_review_thread_resolution":true` 和 `"allowed_merge_methods":["merge"]`。
也可在网页 **Settings → Rules → Rulesets → main** 查看，或在任一 PR 的合并按钮处确认只剩「Create a merge commit」。

需要行为测试（例如确认直接推送会被拒绝）时，不要拿 `main` 试：另建一个测试分支（如 `ruleset-test`），
把同样的规则集临时套用到它上面再推送验证，结束后删除该分支和临时规则集。

## 后续

- T009：把 Jenkins 的检查加入「Require status checks to pass」。
