# SECURITY.md

TrustSCF 是公开的求职作品集与学习项目，所有数据都是合成数据，没有生产环境。本文件有两个用途：

1. 说明如何报告安全问题（第 1 节）。
2. 给代码评审者（Codex、Claude Code、人类）列出本项目的**安全审查重点**（第 2–4 节）。评审时与 `AGENTS.md`（编码约定、禁止事项、评审规则）一起使用。

## 1. 报告安全问题

- 首选：在仓库 **Security → Report a vulnerability** 私下提交（需要仓库所有者开启 Private vulnerability reporting）。
- 如果该入口未开启：新建一个 Issue，标题写「Security contact request」，**不要写细节、复现步骤或任何密钥**，维护者会回复私下沟通方式。
- 如果你发现仓库里误提交了密钥：请直接按上面的方式告知，不要在公开评论里引用它。维护者会先**轮换密钥**，再清理提交。
- 这是个人学习项目，没有赏金，也不承诺响应时限，但会尽快处理。
- 支持范围：只有 `main` 分支的最新版本。

## 2. 安全问题的严重级别

评审时，**下列任何一条被违反都按 `[阻塞]` 处理**，必须修改后才能合并，不能降级为 `[建议]`，也不能以「学习项目」「开发环境」为由放过。不确定是否违反时，也先按 `[阻塞]` 提出，并写明需要人确认的点。

纯加固、不构成直接风险的改进（例如再加一层校验、更严格的默认值）可以标 `[建议]`。

## 3. 审查重点

### 3.1 密钥与凭据不得入库

- 不得提交 `.env`、私钥（`*.pem`、`*.key`、`*.p12`、`*.jks`、`*.keystore`）、FISCO SDK 证书与账户文件（`conf/sdk/`、`accounts/`）、云厂商访问密钥、模型 API 密钥、令牌、数据库密码。`.gitignore` 已覆盖这些路径，**删除或放宽这些忽略规则**本身就是阻塞问题。
- `.env.example` 只能放占位值（`CHANGE_ME`、`CHANGE_ME_BASE64` 或明显的示例用户名），不得出现看起来真实的密码、令牌或 Base64 串。真实值由服务器上的 `deploy/remote/gen-env.sh` 随机生成。
- 代码、测试、配置文件（`application*.yml`、compose、Helm values、Jenkinsfile、脚本）里不得硬编码密钥；只能从环境变量或 Nacos 读取。测试中的凭据必须是 Testcontainers 临时容器的一次性值或明显的假值。
- 文档、PR 描述、提交信息、评审评论里不得出现真实密钥、服务器上 `.env` 的内容或私钥路径以外的私钥信息。
- 发现密钥已经进入提交历史：只删文件不够，必须先轮换密钥，并在 PR 中说明。

### 3.2 网络暴露

- compose 中每个发布的端口都必须写成 `127.0.0.1:宿主端口:容器端口`。Docker 发布的端口会绕过 ufw，省略 `127.0.0.1` 或写成 `0.0.0.0` 就等于对公网开放。
- 不得使用 `network_mode: host`；服务的监听地址（例如 `-ip.bind`、`advertised.listeners`、FISCO 的 RPC/P2P 监听）不得改成 `0.0.0.0` 后再对外发布。
- dev-aws 安全组与 ufw 入站**只开 22**，并限制来源 IP；SSH 只允许密钥登录（sshd drop-in 名为 `00-0-trustscf.conf`，必须排在云镜像自带的 `00-enable-password.conf` 之前）。任何新增入站端口、开放密码登录、把 sshd 配置改名导致排序失效的改动都是阻塞问题。
- 访问远程依赖只经 SSH 隧道（见 `docs/environments.md`），不得为方便调试开放公网端口。
- Kubernetes/Helm（后续任务）：Service 默认 `ClusterIP`，新增 `NodePort`、`LoadBalancer` 或 Ingress 必须在任务或 ADR 中批准。

### 3.3 账号与最小权限

- 代理账号 `trustscf` **不在 docker 组**（docker 组等同 root）。它只能用 `sudo` 执行一个白名单脚本 `/usr/local/sbin/trustscf-deps`。
- 审查 `deploy/remote/bootstrap.sh`、`deploy/remote/trustscf-deps` 时重点看：
  - 不得把 `trustscf` 加入 docker 组、sudo 组，或在 sudoers 中放行白名单脚本以外的命令、通配符命令或 `NOPASSWD: ALL`。
  - `trustscf-deps` 必须只运行 root 所有的 `/opt/trustscf/deploy`（main 分支检出）里的配置；`sync` 要丢弃本地改动；参数逐一校验，拒绝多余参数、未知命令、非法服务名。任何让调用者传入任意路径、任意 compose 文件、任意 shell 片段的改动都是阻塞问题。
  - 服务器上的 `.env` 归 root 所有、权限 600；备份文件权限 600。
- 代理不得使用 root、`ubuntu` 管理员账号或其他环境的凭据；不得接触生产或他人环境。
- 数据库：应用账号只授予 `trustscf_*` 库的权限，不得使用 MySQL root 账号连接业务服务。

### 3.4 容器运行时

- 每个长期运行的容器都要设置 `mem_limit`（dev-aws 只有 4 GB 内存，缺上限会拖垮整台主机，包括 FISCO 节点）。新增服务时同步更新 `docs/environments.md` 的内存预算。
- 以非 root 运行：自研服务镜像必须在 Dockerfile 中用 `USER` 切换到非 root 用户；第三方镜像优先使用其非 root 运行方式（入口脚本自行降权的官方镜像可以接受）。
- 不得使用 `privileged: true`、`cap_add`（除非 ADR 批准并说明原因）、挂载 `/var/run/docker.sock`、挂载宿主机根目录或 `/etc` 等敏感目录。
- 镜像**固定到具体版本号**（如 `mysql:8.4.13`），不得使用 `latest` 或不带标签的镜像，也不得只写大版本（如 `mysql:8`）。升级版本通过 PR 进行。

### 3.5 依赖与已知漏洞

- Maven 依赖版本统一在根 `pom.xml` 管理（ADR-001），不得使用版本范围、`LATEST`/`RELEASE` 或 `-SNAPSHOT` 第三方依赖；Maven 插件也要固定版本。
- 新增依赖必须有任务或 ADR 批准（`AGENTS.md` 第 8 节），评审时检查它是否有已公开的高危漏洞（CVE）、是否仍在维护。
- OWASP Dependency-Check 对依赖做已知漏洞扫描（`make dependency-scan`，ADR-0009）：Jenkins 每次构建跑，GitHub Actions 每周一以及 PR 改到 POM 时跑，不在 `make verify` 里。CVSS ≥ 7 的结果按阻塞处理，误报要在抑制文件 `deploy/jenkins/dependency-check-suppressions.xml` 中写明理由。
- 合约工具链（Solidity 编译器、npm 包）同样固定版本，提交 lock 文件。

### 3.6 区块链（FISCO BCOS）

- 链管理员私钥只留在 dev-aws 服务器上，不得进入仓库、容器镜像、CI 变量、日志或聊天。应用使用独立的业务账户，不得用管理员账户发交易。
- 节点 RPC（20200）与 P2P（30300）只监听 127.0.0.1。
- 链上只存哈希、状态与关键事件（`AGENTS.md` 第 7 节），不得把原文、个人信息、合同全文写上链——链上数据无法删除。
- 合约中的权限控制、状态机不可逆变更要有测试覆盖失败路径（无权限调用被拒、重复请求幂等）。

### 3.7 日志与敏感信息

- 日志、异常信息、指标标签、追踪属性中不得出现：密码、令牌、私钥、连接串中的凭据、完整的含敏感内容的提示词、个人信息（姓名、证件号、手机号、银行账号等，即使是合成数据也按真实数据对待并脱敏）。
- 不得把 `.env`、`printenv`、`docker inspect` 的完整输出写进日志、CI 输出或 PR。
- 错误响应不得向调用方返回堆栈、SQL 或内部主机名。

### 3.8 应用层（后续任务适用）

- 外部入口与消息消费者必须幂等并校验输入（`AGENTS.md` 第 7 节）；SQL 只用参数化查询（MyBatis-Plus 的 `#{}`，不用 `${}` 拼接用户输入）。
- 放款、状态不可逆变更等高风险操作不得让 Agent 绕过人工确认；LLM 输出不得直接作为 SQL、shell 命令或合约调用参数执行。
- RAG 检索到的文档内容视为不可信输入，提示词中要与指令隔离，防止提示注入。
- 模型调用经 `ModelClient`/llm-gateway，不得在业务代码中散落模型 API 密钥。

## 4. 评审者自查清单

- [ ] 没有新增密钥、私钥、令牌；`.env.example` 只有占位值；`.gitignore` 的密钥规则未被放宽
- [ ] 所有发布端口绑定 `127.0.0.1`；没有新增公网入站规则；SSH 仍只开 22、仅密钥
- [ ] `trustscf` 账号权限没有扩大；`trustscf-deps` 仍只接受白名单命令与校验过的参数
- [ ] 新容器有 `mem_limit`、非 root 运行、无 `privileged`/docker.sock；镜像固定版本、无 `latest`
- [ ] 新依赖已批准、固定版本、无已知高危漏洞
- [ ] FISCO 管理员私钥未出服务器；链上无原文或个人信息
- [ ] 日志与错误响应不含敏感信息
