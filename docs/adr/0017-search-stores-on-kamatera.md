# ADR-0017 Milvus 与 Elasticsearch 常驻 dev-kamatera：内存预算与访问方式

- 状态：已决定
- 日期：2026-12-10
- 关联任务：T202（前置：T204 / ADR-0016 的集合、索引命名与 cjk 分词）

## 背景

P2 的 knowledge 服务要一套常驻的 Milvus（向量）和 Elasticsearch（BM25），T205–T208 的检索、问答和评测都依赖它们。约束：

- dev-aws 只有 4 GB，base 组和 FISCO 链已经占了约 2 GB，放不下（P1 复盘风险 R2）。
- 2026-12-09 用户决定：两者都保留，常驻 dev-kamatera（4 vCPU、8 GB、4 GB swap）。这台机器同时常驻 Jenkins 和 k3s，Jenkins 跑构建时还要临时起 Testcontainers。
- compose 原有的 `data` 组会把 ClickHouse 一起拉起来，ES 上限 1.5 GB，Milvus 不认证。
- Kamatera 曾因大流量下载被服务商风控断网。

## 备选方案

**1. 内存上限**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A. ES 1 GB（堆 512 MB）+ Milvus 2 GB | 合计 3 GB，给 Jenkins 构建留出余量；数据量（几十份合成文档、几千个片）远小于这个上限 | ES 余量小，数据量涨十倍以上要重估 |
| B. 沿用 ES 1.5 GB（堆 768 MB）+ Milvus 2 GB | ES 余量更大 | Jenkins 跑 `test-integration` 时可能触发 swap 或 OOM |

**2. Milvus 认证**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A. 开认证，root 密码由 `gen-env.sh` 随机生成 | 本机其他进程（包括 Jenkins 构建）不能随意读写、删除集合；和 ES 一致 | 多一个密钥；密码只在初始化空数据卷时生效，以后修改要走 Milvus API |
| B. 不开，只靠端口绑 127.0.0.1 | 改动最少 | 同机任何进程都能读写、删除向量库 |

**3. 访问方式**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A. 端口只绑 127.0.0.1，开发与调试经 SSH 隧道 | 和 dev-aws 一致，不对公网开放（AGENTS.md 5.1） | k3s 里的 pod 访问不到宿主机回环地址 |
| B. 绑到 k3s 网桥或公网，再用防火墙限制 | pod 能直接访问 | 网桥地址要等 k3s 启动后才有，顺序容易出错；规则写错就暴露到公网 |

## 决策

三项都选 A：新增 `search` profile（只含 ES 与 Milvus），用 `make up-search` 或 `sudo trustscf-deps up-search` 启动；ES 1 GB、Milvus 2 GB；Milvus 开认证；端口只绑回环，经 SSH 隧道访问。knowledge 部署进 k3s 时再决定 pod 怎么访问（优先考虑 compose 服务也进 k3s，或者用 k3s 的 hostNetwork），届时另写 ADR。

## 后果

- `data` 组不再在 Kamatera 上用；ClickHouse 仍属于 `data`，需要时在按量主机上起。
- `MILVUS_ROOT_PASSWORD` 是新的必需密钥：`up-data`、`up-search` 发现 `.env` 里没有它（或少于 16 个字母数字）就拒绝启动，免得 Milvus 用公开的默认密码初始化。compose 里这个变量不设为必需，所以 dev-aws 等 T202 之前生成的 `.env` 仍能执行 base 组的命令。
- knowledge 连接方式：`MILVUS_URL`、`MILVUS_TOKEN=root:<密码>`、`ELASTICSEARCH_URL`、`ELASTIC_PASSWORD`。现在用的是两边的超级用户；给 knowledge 建只读写自己集合、索引的专用账号，留到部署 knowledge 时再做。
- 索引内容都能从 S3 原文重建（ADR-0016），所以不做备份，数据卷丢了就重建。
- 重新评估的时机：文档量过千、ES 常驻超过 900 MB，或者 Kamatera 到期（2027-01-09）要迁移时。

## 验证

- 云端临时容器（2026-12-10）：`make up-search` 34 秒内两项都 healthy。ES 匿名访问返回 401，`cjk` 把"付款期限"切成"付款、款期、期限"。写入 2 万篇、每篇 400 字的中文文档，再做 50 次检索：ES 内存 903 MiB/1 GiB，没有 OOM，也没有重启。Milvus 不带令牌或用默认密码 `root:Milvus` 都返回 1800（未认证），用生成的密码能建集合、写入、检索命中。
- dev-kamatera（2026-12-10）：两项都 healthy，冒烟结果与临时容器一致。空载时 ES 930 MiB（含页缓存）、Milvus 130 MiB；当时 Jenkins 正在跑构建，主机仍有 3.7 GiB 可用。详见 `docs/environments.md` 第 2.1 节。
