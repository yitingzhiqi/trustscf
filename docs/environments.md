# 运行环境

所有中间件、数据库、流水线与集群都部署在远程环境，不在本机运行。本文件由 T014 产出，T005 补充各组件的配置要求。

## 1. 主机清单

| 主机 | 规格 | 用途 | 状态 |
|---|---|---|---|
| dev-aws（AWS EC2，美东 us-east-1） | 2 vCPU、4 GB 内存 + 2 GB swap、80 GB 磁盘，Ubuntu 22.04 | **主开发依赖主机**：base 组（见第 2 节） | 已初始化（2026-12-08），$200 额度约用到 2027-03 初 |
| dev-aliyun（阿里云 ECS，广州） | 2 vCPU、2 GB 内存 + 2 GB swap、40 GB 磁盘，Ubuntu 22.04 | 备用（国内访问、对比实验），暂不部署中间件 | 已初始化（2026-12-07），免费试用至 2027-03-07 |
| 按量主机（待开） | 8 vCPU、16–32 GB | data 组（ClickHouse、Milvus、Elasticsearch）、Flink | P1 用到时再开，用完关机 |
| 交付主机（待开） | 4 vCPU、16 GB | Jenkins、k3s、压测发起端 | T009、T010 时再定 |

选美东为主机的原因：可直接拉取 Docker Hub 镜像、可直接访问海外大模型 API；广州主机两者都不通（个人镜像加速器已不代理 Docker Hub）。

公网 IP 等连接信息只写在本机 `.env` 与 `~/.ssh/config`，不进仓库。

## 2. dev-aws 上放什么（4 GB 内存的取舍）

| 组件 | 内存上限（compose `mem_limit`） | 关键参数 |
|---|---|---|
| MySQL 8.4 | 512 MB | `innodb_buffer_pool_size=256M`，关闭 performance_schema |
| Redis 7.4 | 192 MB | `maxmemory 128mb` |
| 对象存储（MinIO 替代方案，T005 决定） | 256 MB | |
| Kafka（KRaft 单节点） | 768 MB | 堆 384 MB |
| Nacos 单机 | 768 MB | 堆 384 MB |
| EMQX | 384 MB | |

合计上限约 2.9 GB，base 组六件可同时运行；data 组与 Flink、Jenkins、k3s 不放这台。实测占用在 T005 回填。

## 3. 初始化（已执行）

脚本：`deploy/remote/bootstrap.sh`，以 root（或云厂商默认用户 + sudo）执行一次，可重复执行。AWS 用 `ubuntu` 用户 `sudo bash bootstrap.sh`；阿里云用 root 并加 `DOCKER_APT_MIRROR=https://mirrors.aliyun.com/docker-ce`。内容：

- 2 GB swap，`vm.swappiness=10`
- 从阿里云镜像源安装 Docker 与 Compose 插件，日志轮转 20 MB × 3
- 用户 `trustscf`：docker 组、无 sudo，日常与代理操作都用它；目录 `/opt/trustscf/{data,backup}`
- sshd：关闭密码登录，root 仅允许密钥。配置文件名为 `00-0-trustscf.conf`：sshd 对同一参数取**第一个**读到的值，drop-in 按文件名排序，AWS 镜像自带 `00-enable-password.conf`，必须排在它前面；脚本最后用 `sshd -T` 校验
- ufw：入站只放行 22
- fail2ban：sshd 5 次失败封 1 小时

注意：`docker` 组成员事实上等同 root（可挂载宿主机目录）。这是单人开发机上可接受的取舍；生产环境应改用 rootless Docker 或受控的部署账号。

## 4. 接入方式

本机用 SSH 密钥登录（dev-aws：`~/.ssh/aws_middleware`；dev-aliyun：`~/.ssh/trustscf_aliyun`），私钥不进仓库、不进聊天。建议在 `~/.ssh/config` 加：

```
Host trustscf-dev
    HostName <dev-aws 公网 IP>
    User trustscf
    IdentityFile ~/.ssh/aws_middleware
    ServerAliveInterval 60
```

- **操作远程 Docker**：`docker context create trustscf-dev --docker "host=ssh://trustscf-dev"`，之后 `docker --context trustscf-dev ps`。
- **调试时连依赖**（T005 后可用）：SSH 隧道把远程端口映射到本机：

  ```
  ssh -N -L 3306:127.0.0.1:3306 -L 6379:127.0.0.1:6379 -L 9000:127.0.0.1:9000 trustscf-dev
  ```

- **端口规则**：compose 中所有端口写成 `127.0.0.1:宿主端口:容器端口`。Docker 发布的端口会绕过 ufw，不写 `127.0.0.1` 就等于对公网开放。
- **安全组**：入站只保留 22，并限制为你的出口 IP（AWS 选「My IP」）。

## 5. 账号与权限

- 代理使用 `trustscf` 账号，不使用 root 做日常操作。
- 中间件账号在 T005 创建：每个服务独立库账号，只授权自己的库；开发与 CI 用不同库名、主题前缀、索引前缀。

## 6. 备份、到期与成本

- 备份对象是**数据**，不是镜像：MySQL 逻辑导出、MinIO 数据目录。T005 落地定时脚本，写入 `/opt/trustscf/backup`，并定期拉回本机。
- dev-aws 额度约用到 2027-03 初，dev-aliyun 试用 2027-03-07 到期，都早于项目预计结束时间（约 2027 年 4 月）。2027-02 底前决定续费或迁移；迁移步骤：新机执行 bootstrap.sh → 拷贝备份 → `make up-base` → 恢复数据。
- AWS 按小时计费：在 AWS Billing 设置预算告警（如 $20/月）；长时间不用可停止实例（EBS 磁盘仍计费）。
- 按量主机不用时关机或释放；每月核对账单。
- 私钥丢失只能经阿里云控制台 VNC 登录恢复，请把私钥另存一份到离线安全位置（如密码管理器）。

## 7. 地域相关限制

- dev-aws（美东）：Docker Hub、海外大模型 API 均可直连（2026-12-08 验证）。
- dev-aliyun（广州）：Docker Hub 不可直连，阿里云个人镜像加速器对 Docker Hub 官方镜像返回 404；海外大模型 API 不可达。若以后要在这台部署，需先把镜像同步到自己的 ACR。
