# 运行环境

所有中间件、数据库、流水线与集群都部署在远程环境，不在本机运行。本文件由 T014 产出，T005 补充各组件的配置要求。

## 1. 主机清单

| 主机 | 规格 | 用途 | 状态 |
|---|---|---|---|
| dev-1（阿里云 ECS，广州） | 2 vCPU、2 GB 内存 + 2 GB swap、40 GB 磁盘，Ubuntu 22.04 | base 组精简版（见第 2 节） | 已初始化（2026-12-07），**免费试用至 2027-03-07** |
| 按量主机（待开） | 8 vCPU、16–32 GB | data 组（ClickHouse、Milvus、Elasticsearch）、Flink | P1 用到时再开，用完关机 |
| 交付主机（待开） | 4 vCPU、16 GB | Jenkins、k3s、压测发起端 | T009、T010 时再定 |

公网 IP 等连接信息只写在本机 `.env`，不进仓库。

## 2. dev-1 上放什么（2 GB 内存的取舍）

| 组 | 组件 | 内存预算 | 运行方式 |
|---|---|---|---|
| 常驻 | MySQL 8（`innodb_buffer_pool_size=256M`，关闭 performance_schema） | ~400 MB | 一直运行 |
| 常驻 | Redis（`maxmemory 128mb`） | ~150 MB | 一直运行 |
| 常驻 | MinIO | ~150 MB | 一直运行 |
| 按需 | Kafka（KRaft 单节点，堆 256 MB） | ~500 MB | 用到时启动，与下面两个轮流 |
| 按需 | Nacos 单机（堆 384 MB） | ~600 MB | 同上 |
| 按需 | EMQX | ~300 MB | 同上 |

data 组与 Flink、Jenkins、k3s 不放 dev-1。

## 3. 初始化（已执行）

脚本：`deploy/remote/bootstrap.sh`，以 root 经 SSH 执行一次，可重复执行。内容：

- 2 GB swap，`vm.swappiness=10`
- 从阿里云镜像源安装 Docker 与 Compose 插件，日志轮转 20 MB × 3
- 用户 `trustscf`：docker 组、无 sudo，日常与代理操作都用它；目录 `/opt/trustscf/{data,backup}`
- sshd：关闭密码登录，root 仅允许密钥
- ufw：入站只放行 22
- fail2ban：sshd 5 次失败封 1 小时

注意：`docker` 组成员事实上等同 root（可挂载宿主机目录）。这是单人开发机上可接受的取舍；生产环境应改用 rootless Docker 或受控的部署账号。

## 4. 接入方式

本机用 SSH 密钥 `~/.ssh/trustscf_aliyun` 登录，私钥不进仓库、不进聊天。建议在 `~/.ssh/config` 加：

```
Host trustscf-dev
    HostName <dev-1 公网 IP>
    User trustscf
    IdentityFile ~/.ssh/trustscf_aliyun
    ServerAliveInterval 60
```

- **操作远程 Docker**：`docker context create trustscf-dev --docker "host=ssh://trustscf-dev"`，之后 `docker --context trustscf-dev ps`。
- **调试时连依赖**（T005 后可用）：SSH 隧道把远程端口映射到本机：

  ```
  ssh -N -L 3306:127.0.0.1:3306 -L 6379:127.0.0.1:6379 -L 9000:127.0.0.1:9000 trustscf-dev
  ```

- **端口规则**：compose 中所有端口写成 `127.0.0.1:宿主端口:容器端口`。Docker 发布的端口会绕过 ufw，不写 `127.0.0.1` 就等于对公网开放。
- **安全组**：阿里云安全组入站只保留 22；以后有固定出口 IP 时，把 22 限制为该 IP。

## 5. 账号与权限

- 代理使用 `trustscf` 账号，不使用 root 做日常操作。
- 中间件账号在 T005 创建：每个服务独立库账号，只授权自己的库；开发与 CI 用不同库名、主题前缀、索引前缀。

## 6. 备份、到期与成本

- 备份对象是**数据**，不是镜像：MySQL 逻辑导出、MinIO 数据目录。T005 落地定时脚本，写入 `/opt/trustscf/backup`，并定期拉回本机。
- dev-1 试用 2027-03-07 到期，早于项目预计结束时间（约 2027 年 4 月）。2027-02 底前决定续费或迁移；迁移步骤：新机执行 bootstrap.sh → 拷贝备份 → `make up-base` → 恢复数据。
- 按量主机不用时关机或释放；每月核对账单。
- 私钥丢失只能经阿里云控制台 VNC 登录恢复，请把私钥另存一份到离线安全位置（如密码管理器）。

## 7. 地域相关限制（广州）

- Docker Hub 在国内不可直连：需在阿里云「容器镜像服务 → 镜像加速器」取得专属加速地址，作为 `REGISTRY_MIRROR` 重新执行 bootstrap.sh（T005 前完成）。
- 服务器访问海外大模型 API 不稳定或不可达：P2 前决定模型调用方式（国内模型、海外中转或本机调用）。
