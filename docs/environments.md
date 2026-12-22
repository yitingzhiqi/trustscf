# 运行环境

所有中间件、数据库、流水线与集群都部署在远程环境，不在本机运行。本文件由 T014 产出，T005 补充各组件的配置要求。

## 1. 主机清单

| 主机 | 规格 | 用途 | 状态 |
|---|---|---|---|
| dev-aws（AWS EC2，美东 us-east-1） | 2 vCPU、4 GB 内存 + 2 GB swap、80 GB 磁盘，Ubuntu 22.04 | **主开发依赖主机**：base 组（见第 2 节） | 已初始化（2026-12-08），$200 额度约用到 2027-03 初 |
| dev-aliyun（阿里云 ECS，广州） | 2 vCPU、2 GB 内存 + 2 GB swap、40 GB 磁盘，Ubuntu 22.04 | 备用（国内访问、对比实验），暂不部署中间件 | 已初始化（2026-12-07），免费试用至 2027-03-07 |
| dev-kamatera（Kamatera，纽约） | 4 vCPU、8 GB 内存 + 4 GB swap、100 GB NVMe，Ubuntu 22.04 | **交付/CI 主机**（Jenkins、k3s）+ **search 组常驻**（Elasticsearch、Milvus，见第 2.1 节，ADR-0017） | 已初始化（2026-12-09），到期 2027-01-09，到期前决定续费或迁移 |
| 按量主机（待开） | 8 vCPU、16–32 GB | ClickHouse、Flink 常驻（如需要） | 用到时再开，用完关机 |

选美东为主机的原因：可直接拉取 Docker Hub 镜像、可直接访问海外大模型 API；广州主机两者都不通（个人镜像加速器已不代理 Docker Hub）。

公网 IP 等连接信息只写在本机 `.env` 与 `~/.ssh/config`，不进仓库。

## 2. dev-aws 上放什么（4 GB 内存的取舍）

编排文件：`deploy/compose/compose.yml`（T005）。实测时间 2026-12-08 16:09 UTC，base 组 6 个服务稳定运行后用 `docker stats` 采集：

| 组件 | 镜像 | 内存上限 | 实测占用 | 端口（只绑 127.0.0.1） | 关键参数 |
|---|---|---|---|---|---|
| MySQL | mysql:8.4.13 | 512 MB | ~220 MB | 3306 | `innodb_buffer_pool_size=256M`，关闭 performance_schema |
| Redis | redis:8.4.9-alpine | 192 MB | ~7 MB | 6379 | `maxmemory 128mb`、`noeviction`、AOF |
| SeaweedFS（S3） | chrislusf/seaweedfs:4.57 | 256 MB | ~60 MB | 8333 S3（仅此端口对外） | 单进程 master+volume+filer+S3；master、volume、filer 无鉴权，只绑容器内回环 |
| Kafka | apache/kafka:4.3.2 | 640 MB | ~350 MB | 9092 | KRaft 单节点，堆 320 MB，不自动建主题 |
| Nacos | nacos/nacos-server:v3.1.1-slim | 768 MB | ~635 MB | 8848、9848、8080 控制台 | 单机、内置存储、开启鉴权，堆 384 MB |
| EMQX | emqx/emqx:5.10.6 | 384 MB | ~225 MB | 1883、18083 | 单节点 |
| **合计** | | **~2.7 GB** | **~1.5 GB**（主机已用 1.6 GiB，可用 1.8 GiB） | | |

同机还有 T006 的 FISCO BCOS 单节点（约 0.5 GB，127.0.0.1:20200、30300）。data 组（ClickHouse 26.8、Elasticsearch 9.5.7、Milvus 2.6.27，上限合计约 4.5 GB）已写好但不在这台启动，P1 起按量主机时 `make up-data`。

**data 组实测（2026-12-08，云端临时容器，16 GB 内存，Docker 29.9.3）**：`make up-data` 等价命令 27 秒内三项全部 healthy。

| 服务 | 健康 | 最小读写验证 | 峰值内存（cgroup） |
|---|---|---|---|
| ClickHouse 26.8 | healthy | 建表、写入 10 万行、聚合查询、删表 | 113 MiB |
| Elasticsearch 9.5.7 | healthy | 写入并检索 1 篇文档；匿名访问返回 401 | 1177 MiB |
| Milvus 2.6.27 | healthy | REST 建集合、插入 2 条向量、相似检索命中、删集合 | 116 MiB |

合计峰值约 1.4 GiB（空载加最小读写，不代表业务负载）。临时环境的打开文件数上限为 20000，且不能锁内存，测试时用覆盖文件把 ClickHouse、Elasticsearch 的 nofile 降到 20000 并去掉 memlock，其余配置与 compose.yml 相同；在 dev-aws 或按量主机上按原配置运行。

对象存储原计划用 MinIO，但其社区版已归档、镜像已从 Docker Hub 和 Quay 下架，2026-12-08 改用 SeaweedFS。业务代码只使用标准 S3 API（AWS SDK v2），存储可替换。

## 2.1 dev-kamatera 上的 search 组（T202，ADR-0017）

`search` profile 只含 Elasticsearch 9.5.7 与 Milvus 2.6.27（standalone，内嵌 etcd，本地盘），供 knowledge（T204 起）常驻使用。ClickHouse 仍只属于 `data` 组，不在这台启动。

| 组件 | 内存上限 | 端口（只绑 127.0.0.1） | 鉴权 | 关键参数 |
|---|---|---|---|---|
| Elasticsearch 9.5.7 | 1 GB（堆 512 MB） | 9200 | 用户 `elastic` / `ELASTIC_PASSWORD` | 单节点，关闭 ML、HTTP 不加 TLS（只经隧道），中文用内置 `cjk` 分析器（ADR-0016） |
| Milvus 2.6.27 | 2 GB | 19530（gRPC 与 REST）、9091（健康检查） | 用户 `root` / `MILVUS_ROOT_PASSWORD`，令牌 `root:<密码>` | 密码只在初始化空数据卷时生效 |

同机常驻：Jenkins 控制器约 0.9 GB（127.0.0.1:8080）；k3s 已安装但默认停止，2026-12-22 实跑后关闭（`docs/k8s-deploy.md` 第 7 节），连同三个服务运行时约占 2.3 GB。实测占用见下文“部署记录”。

**主机准备（管理员 `ubuntu`，一次）**：ES 需要 `vm.max_map_count ≥ 262144`（系统默认 65530）：

```bash
echo 'vm.max_map_count=262144' | sudo tee /etc/sysctl.d/99-trustscf-es.conf && sudo sysctl --system
```

**部署目录**：`/opt/trustscf/deploy` 在这台上放的是 Jenkins 的 `jenkins.env`、`japi.sh`，所以 search 组用单独的 main 检出 `/opt/trustscf/search`（`.env` 在里面，600）。这台主机没有 `trustscf` 代理账号，由 `ubuntu` 直接运行 make：

```bash
cd /opt/trustscf/search && git pull --ff-only     # 只跟踪 main
make env                                           # 首次：生成 .env（随机密钥，600）
make up-search                                     # 起 ES 与 Milvus，等到 healthy
make ps / make logs S=milvus / make down           # down 会停掉本检出能看到的全部依赖，数据卷保留
```

**从开发机或 knowledge 访问**（Windows PowerShell 同样适用）：

```bash
ssh -N -L 9200:127.0.0.1:9200 -L 19530:127.0.0.1:19530 ubuntu@<dev-kamatera>
# knowledge 的环境变量（密码从该主机的 .env 取，不进聊天、不进仓库）
MILVUS_URL=http://127.0.0.1:19530
MILVUS_TOKEN=root:<MILVUS_ROOT_PASSWORD>
ELASTICSEARCH_URL=http://127.0.0.1:9200
ELASTIC_PASSWORD=<ELASTIC_PASSWORD>
```

开发与 CI 共用这一套时，用 `trustscf.knowledge.index.prefix` 区分集合名与索引名（ADR-0016）。k3s 里的 pod 访问不到宿主机回环端口，knowledge 部署进 k3s 时另行决定（ADR-0017）；k3s 开发命名空间自带 MySQL、Redis、Kafka（`docs/k8s-deploy.md`）。索引都能从 S3 原文重建，所以不备份。

**部署记录（2026-12-10 15:0x UTC，提交 9e18898）**：`vm.max_map_count` 已持久化到 `/etc/sysctl.d/99-trustscf-es.conf`；镜像事先已在本机，没有下载；`make up-search` 用时 82 秒，两项 healthy。冒烟：ES 匿名访问 401，`cjk` 切词正确；Milvus 不带令牌、用默认密码都返回 1800，用生成的密码建集合、写入、检索命中，测完删掉集合；从 Windows 经 SSH 隧道访问结果相同。只监听 127.0.0.1:9200、19530、9091。

| 空载 2 分钟后 | 占用 |
|---|---|
| Elasticsearch | 930 MiB / 1 GiB（含可回收的页缓存；云端临时容器里写入 2 万篇文档也只到 903 MiB，没有 OOM） |
| Milvus | 130 MiB / 2 GiB |
| Jenkins 控制器 | 922 MiB |
| 当时正在跑的 Jenkins 构建（Testcontainers） | 约 1.7 GiB |
| 主机 | 已用 3.8 GiB，可用 3.7 GiB，swap 49 MiB |

ES 的占用显示接近上限，是因为 cgroup 把页缓存也算进去了，内存紧张时会先回收页缓存。如果 ES 被 OOM 或者频繁重启，按 ADR-0017 的条件重新评估。回滚：在 `/opt/trustscf/search` 执行 `docker compose --env-file .env -f deploy/compose/compose.yml --profile search down -v`，再删掉上述 sysctl 文件。

### 日常操作（在 dev-aws 上）

```bash
ssh trustscf-dev
sudo trustscf-deps sync                  # 把 /opt/trustscf/deploy 更新到最新 main
sudo trustscf-deps env                   # 首次：生成 .env（随机密钥，root 所有，600）
sudo trustscf-deps up-base               # 启动并等待全部健康
sudo trustscf-deps ps / logs kafka       # 查看状态与日志
sudo trustscf-deps down                  # 停止（保留数据卷）
```

这些命令由 `trustscf-deps` 转成对应的 make 目标（`make up-base` 等），在 root 所有的 main 检出里执行，见第 5 节。make 在服务器上执行而不是本机：compose 按相对路径挂载配置文件，文件必须与 Docker 守护进程在同一台机器上；Windows 本机通常也没有 `make`。

## 3. 初始化（已执行）

脚本：`deploy/remote/bootstrap.sh`，以 root（或云厂商默认用户 + sudo）执行一次，可重复执行。AWS 用 `ubuntu` 用户 `sudo bash bootstrap.sh`；阿里云用 root 并加 `DOCKER_APT_MIRROR=https://mirrors.aliyun.com/docker-ce`。内容：

- 2 GB swap，`vm.swappiness=10`
- 从阿里云镜像源安装 Docker 与 Compose 插件，日志轮转 20 MB × 3
- 用户 `trustscf`：**不在 docker 组**，只能用 sudo 执行一个白名单脚本 `/usr/local/sbin/trustscf-deps`（见第 5 节），日常与代理操作都用它；目录 `/opt/trustscf/{data,backup}`
- `/etc/cron.d/trustscf-backup`：每天 03:30 UTC 以 root 执行 `trustscf-deps backup`
- sshd：关闭密码登录，root 仅允许密钥。配置文件名为 `00-0-trustscf.conf`：sshd 对同一参数取**第一个**读到的值，drop-in 按文件名排序，AWS 镜像自带 `00-enable-password.conf`，必须排在它前面；脚本最后用 `sshd -T` 校验
- ufw：入站只放行 22
- fail2ban：sshd 5 次失败封 1 小时

为什么不进 docker 组：docker 组成员能让守护进程挂载宿主机任意目录，事实上等同 root，违反 AGENTS.md §5.1 的最小权限要求（2026-12-08 评审阻塞，用户选择受限入口方案）。

## 4. 接入方式

本机用 SSH 密钥登录（dev-aws：`~/.ssh/aws_middleware`；dev-aliyun：`~/.ssh/trustscf_aliyun`），私钥不进仓库、不进聊天。建议在 `~/.ssh/config` 加：

```
Host trustscf-dev
    HostName <dev-aws 公网 IP>
    User trustscf
    IdentityFile ~/.ssh/aws_middleware
    ServerAliveInterval 60
```

- **操作远程依赖**：`ssh trustscf-dev sudo trustscf-deps ps`（其他命令见第 5 节）。trustscf 不能直接用 `docker`，因此 `docker context` 方式不再适用；需要直接操作 Docker 时用管理员账号 `ubuntu`。
- **调试时连依赖**（T005 后可用）：SSH 隧道把远程端口映射到本机：

  ```
  ssh -N -L 3306:127.0.0.1:3306 -L 6379:127.0.0.1:6379 -L 9092:127.0.0.1:9092 \
        -L 8848:127.0.0.1:8848 -L 9848:127.0.0.1:9848 -L 8333:127.0.0.1:8333 trustscf-dev
  ```

  本机服务连接 `localhost:<端口>`。Kafka 对外通告的地址就是 `localhost:9092`，所以必须用同号端口转发；容器之间用 `kafka:19092`。密码在服务器的 `/opt/trustscf/deploy/.env`（root 所有），需要时在你自己的终端里用管理员账号 `ssh ubuntu@<dev-aws> sudo cat /opt/trustscf/deploy/.env` 查看，不要贴进聊天或提交。

- **端口规则**：compose 中所有端口写成 `127.0.0.1:宿主端口:容器端口`。Docker 发布的端口会绕过 ufw，不写 `127.0.0.1` 就等于对公网开放。
- **安全组**：入站只保留 22，并限制为你的出口 IP（AWS 选「My IP」）。

## 5. 账号与权限

- 代理使用 `trustscf` 账号，不使用 root 做日常操作；管理员账号 `ubuntu`（sudo）只由人使用。
- trustscf 操作 Docker 的唯一入口是 `sudo trustscf-deps <命令>`（sudoers 只放行这一个脚本）：

  | 命令 | 作用 |
  |---|---|
  | `sync` | 把 `/opt/trustscf/deploy` 更新到最新的 main |
  | `env` | 首次生成 `.env`（root 所有，600） |
  | `up-base` / `up-data` / `up-search` / `down` / `ps` / `deps-config` | 对应 make 目标（`up-search` 为 T202 新增，已装的旧版脚本要重新安装才有） |
  | `logs [服务名]` | 查看日志，服务名只允许小写字母、数字、连字符 |
  | `backup` | 立即备份，产物归 trustscf 所有，可 scp 拉回 |
  | `mysql-accounts` | 在运行中的 MySQL 上创建或更新每服务账号（幂等，T102） |
  | `clickhouse-accounts` | 在运行中的 ClickHouse 上创建或更新只读账号 `iot_query_ro`（幂等，T307；新命令，已装的旧版脚本要重新安装才有） |

- `/opt/trustscf` 本身归 root（755），只有 `data`、`backup` 子目录归 trustscf；脚本每次运行前检查检出目录及其所有上级目录都归 root 且组和其他人不可写，否则拒绝执行（防止改名替换检出目录后以 root 跑自己的 Makefile）。
- 脚本只运行 `/opt/trustscf/deploy` 里的配置。这是 root 所有的 main 分支检出，trustscf 不能修改；每次 `sync` 都丢弃本地改动。要改 compose 或 Makefile，必须先合并 PR，再 `sync`。参数逐一校验，多余参数直接拒绝。
- 已验证（云端临时环境模拟）：trustscf 直接 `docker ps` 被拒、`sudo id` 需要密码、不能写入检出目录；`sync`、`env`、`up-base`（六项 healthy）、`ps`、`backup`、`down` 都能完成；非法服务名、多余参数、未知命令返回 2。
- MySQL：初始化时为每个服务建库（`trustscf_scf_core`、`trustscf_reconcile`、`trustscf_ledger`、`trustscf_knowledge`（T203）、`trustscf_risk_agent`、`trustscf_llm_gateway`）。
- 每服务一个账号（ADR-005，T102 起）：`deploy/compose/mysql/init/02-service-accounts.sh` 为每个服务建一个只对自己库有 `SELECT/INSERT/UPDATE/DELETE/CREATE/ALTER/INDEX/REFERENCES` 权限的账号，密码来自 `.env`（目前有 `trustscf_ledger` ← `MYSQL_LEDGER_PASSWORD`、`trustscf_scf_core` ← `MYSQL_SCF_CORE_PASSWORD`（T105）、`trustscf_reconcile` ← `MYSQL_RECONCILE_PASSWORD`（T107）、`trustscf_knowledge` ← `MYSQL_KNOWLEDGE_PASSWORD`（T203））。旧的共用账号 `trustscf_app`（可访问全部 `trustscf_*` 库）保留给还没拆账号的服务，全部拆完后删除。
- 已有数据的实例补建账号（`docker-entrypoint-initdb.d` 只在空数据目录时运行），由人用管理员账号操作一次：
  1. 在 `/opt/trustscf/deploy/.env` 末尾追加 `MYSQL_LEDGER_PASSWORD=<openssl rand -hex 16 的输出>`（不要贴进聊天；`MYSQL_SCF_CORE_PASSWORD`、`MYSQL_RECONCILE_PASSWORD`、`MYSQL_KNOWLEDGE_PASSWORD`、`MYSQL_RISK_AGENT_PASSWORD` 同样各生成一个）；
  2. 合并后 `sudo trustscf-deps sync`，并把新版 `deploy/remote/trustscf-deps` 重新安装到 `/usr/local/sbin`（脚本新增了 `mysql-accounts` 命令）；
  3. `sudo trustscf-deps up-base`（compose 发现 MySQL 环境变量变化会重建容器，数据卷保留），再 `sudo trustscf-deps mysql-accounts`。
- ClickHouse 只读账号（T302 定、T307 落地）：`deploy/compose/clickhouse/init/02-query-accounts.sh` 建 `iot_query_ro`，只有 `trustscf.iot_batch_anchor` 的 SELECT，另设 `readonly = 2`；密码来自 `.env` 的 `TRUSTSCF_IOT_QUERY_CLICKHOUSE_PASSWORD`（为空则跳过）。ClickHouse 首次启动时自动执行；已有数据的实例用 `sudo trustscf-deps clickhouse-accounts`。目前 ClickHouse 没有在任何服务器常驻，2026-12-11 用户决定先不在服务器建，P5 部署时再建（`make demo-p3` 每次在临时实例里验证权限）。
- 开发与 CI 用不同库名、主题前缀、索引前缀。

## 6. 备份、到期与成本

- 备份对象是**数据**，不是镜像：`deploy/remote/backup.sh` 每天 03:30 UTC（`/etc/cron.d/trustscf-backup` 以 root 调 `trustscf-deps backup`）导出全部 MySQL 库并打包 SeaweedFS 数据卷，写入 `/opt/trustscf/backup`（权限 600），保留 7 天。请定期拉回本机：`scp trustscf-dev:/opt/trustscf/backup/*.gz <本机目录>`。
- SeaweedFS 备份时先停容器（约 20–30 秒）再打包，保证对象与元数据一致，打包后自动重启；MySQL 用 `--single-transaction` 不停服。
- 恢复 SeaweedFS：`docker volume create <新卷>` → `cat seaweedfs-*.tar.gz | docker run --rm -i -v <新卷>:/data busybox:1.37 tar xzf - -C /data` → 用同样的 `weed server` 命令挂新卷启动，经 S3 读回对象核对。2026-12-08 已在临时环境演练：写入对象 → backup.sh → 恢复到独立卷 → 读回内容一致。
- dev-aws 额度约用到 2027-03 初，dev-aliyun 试用 2027-03-07 到期，都早于项目预计结束时间（约 2027 年 4 月）。2027-02 底前决定续费或迁移；迁移步骤：新机执行 bootstrap.sh → 拷贝备份 → `sudo trustscf-deps sync`、`env`、`up-base` → 恢复数据。
- AWS 按小时计费：在 AWS Billing 设置预算告警（如 $20/月）；长时间不用可停止实例（EBS 磁盘仍计费）。
- 按量主机不用时关机或释放；每月核对账单。
- 私钥丢失只能经阿里云控制台 VNC 登录恢复，请把私钥另存一份到离线安全位置（如密码管理器）。

## 7. 地域相关限制

- dev-aws（美东）：Docker Hub、海外大模型 API 均可直连（2026-12-08 验证）。
- dev-aliyun（广州）：Docker Hub 不可直连，阿里云个人镜像加速器对 Docker Hub 官方镜像返回 404；海外大模型 API 不可达。若以后要在这台部署，需先把镜像同步到自己的 ACR。
