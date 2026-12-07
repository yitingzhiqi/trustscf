# main 分支保护设置步骤

T001 产出。分支保护只能由仓库管理员在 GitHub 页面设置，代理不代办。

前提：仓库为**公开**仓库。GitHub 免费账户的私有仓库不支持分支保护与规则集。

## 用规则集（Rulesets）设置

1. 打开仓库页面，进入 **Settings → Rules → Rulesets**。
2. 点 **New ruleset → New branch ruleset**。
3. **Ruleset name** 填 `protect-main`，**Enforcement status** 选 `Active`。
4. **Bypass list** 留空（连管理员也走 PR）。
5. **Target branches** 点 **Add target → Include default branch**。
6. 在 **Branch rules** 中勾选：
   - [x] **Restrict deletions**：禁止删除 main
   - [x] **Block force pushes**：禁止强推
   - [x] **Require a pull request before merging**
     - Required approvals 设为 `0`（个人项目没有第二个评审人；由你阅读后自己合并）
     - [x] Dismiss stale pull request approvals when new commits are pushed
     - [x] Require conversation resolution before merging（Codex 的评审意见必须处理完）
     - Allowed merge methods 只保留 **Squash**，保持 main 历史为一任务一提交
   - [ ] **Require status checks to pass**：T009 接入 Jenkins 后再勾选，并选择 Jenkins 上报的检查名
   - [ ] Require linear history：Squash 合并已保证线性，可不勾
7. 点 **Create** 保存。

## 验证

在本机执行：

```bash
git checkout main
git commit --allow-empty -m "test: direct push should be rejected"
git push origin main   # 期望被拒绝：GH013 Repository rule violations
git reset --hard origin/main
```

被拒绝即说明保护生效。验证后请删除本地这条测试提交（上面最后一行已处理）。

## 后续

- T009：把 Jenkins 的检查加入「Require status checks to pass」。
