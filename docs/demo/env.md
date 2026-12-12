# 演示环境运行手册（T503）

## 前提

在干净的 Linux 云端临时会话运行，与 dev-aws、dev-kamatera 及个人电脑上的环境隔离。准备可用的 Docker daemon 和 Compose、Bash、Make、curl、jq、openssl、flock，以及可访问的 Maven 和 Docker 镜像仓库。默认预检要求至少 10 GiB 可用内存和 `target/` 所在磁盘至少 15 GiB 可用空间。

- `JAVA_HOME` 指向 JDK 25。运行 P1 或 P3 时，`JAVA21_HOME` 指向 JDK 21，供 Flink 作业使用。
- 通过会话环境注入 `TRUSTSCF_DASHSCOPE_API_KEY`，P2–P4 需要访问千问。可选注入 `TRUSTSCF_OPENAI_API_KEY` 执行 P4 的 OpenAI 段。预检只显示有无。
- 默认使用内存链。`CHAIN=fisco` 时 P1–P3 共用临时 FISCO 节点的 P2P 端口 30330 和 RPC 端口 30220，同时只能运行一个演示。

## 跑一轮

在仓库根目录执行：

```bash
make demo-env
# 只跑指定演示，按给出的顺序执行
make demo-env DEMOS="p1 p3" CHAIN=fisco
# 已生成 jar 和相应的 Flink classpath 时
make demo-env DEMOS="p1 p3" SKIP_BUILD=1
```

编排器先预检并核对起点，再统一构建 JDK 25 模块。包含 P1/P3 时，在 JDK 21 下另构建一次 Flink 并生成一次 classpath，在各演示开跑前复制到对应工作目录。四个故事依次通过原有 Make 目标执行。每个演示结束后，检查 KEEP 现场、扫描日志、调用该演示的 down 目标，再核对局部清理结果。任一步失败会停止推进，已启动的演示仍会清理，最后执行全局核对并写报告。

## 录制前手动检查

```bash
KEEP=1 make demo-p3
make demo-env-check
# 录制完成后
make demo-p3-down
make demo-env-verify-clean
```

使用真链时，在启动和健康检查命令中都传 `CHAIN=fisco`。健康检查按 Compose 项目识别正在运行的演示，核对容器状态、PID 和启动时间、应用的 `/actuator/health`，以及 FISCO 节点与 RPC 连通性。没有运行中的演示时返回非零。P1 的 iot-ingest（18083）和 P1/P3 的 EMQX 在故事结束前已主动停止，健康表标记为 `EXPECTED_STOPPED`。P3 的 iot-ingest（38083）仍须返回 UP。

清理核对覆盖：

- 演示项目的运行中和已停止容器、命名卷、网络，以及带演示链标签的 FISCO 容器。
- 各演示的服务端口、P4 的故障模拟端口和 FISCO 共用端口，均检查 IPv4 回环地址。
- `target/demo-p*/pids` 和 `pid` 文件、演示 Java 进程，以及本轮记录过的 PID 与启动时间仍匹配的进程。
- `target/demo-p*/secrets.env` 和 FISCO 工作目录。

允许保留镜像缓存、日志、Flink classpath 和本轮报告。常驻项目 `trustscf-obs`、`trustscf-pc2` 在演示清理范围之外。两个独立检查命令只读取状态。

## 报告与故障处理

默认在 `target/demo-env/<UTC 时间戳>/` 写出 `report.md` 和 `report.json`，可以用 `DEMO_ENV_WORK` 指定一个空目录。报告包含 Git 版本、CPU、内存、磁盘、Docker、Compose、JDK 和链模式，以及每个演示的 UTC 起止时间、退出码、健康表、资源峰值、泄密扫描、局部和全局核对结果。镜像表按镜像 ID 去重统计本轮在 down 前观察到的镜像与大小。

`samples.csv` 每约 15 秒记录系统 `MemAvailable`、Docker 容器内存合计和 `target/` 所在盘使用量。每个演示另外采样一次，以覆盖较短的运行。宿主机内存峰值按 `MemTotal - MemAvailable` 的最大采样值计算，磁盘峰值为文件系统的最大已用量。报告可与各阶段日志对应阅读。

| 现象 | 处理 |
|---|---|
| 预检发现残留 | 查看核对报告，按提示显式调用对应的 `make demo-pN-down`，再运行全局核对 |
| 预检提示资源不足或 JDK 错误 | 更换资源足够的临时会话，或修正 JDK 路径 |
| 复用构建时缺 Flink jar 或 classpath | 去掉 `SKIP_BUILD=1`，重跑统一构建 |
| 故事、健康或清理失败 | 查看该演示的 `run.log`、`health.json`、`down.log` 及核对结果 |
| 泄密扫描命中 | 报告只列文件、变量名和行号。私下处理对应日志。原始演示输出为实时输出，命中 `run.log` 时相关内容已出现在终端 |
| 启动器失败并先清理 `secrets.env` | 报告注明无法扫描生成的密钥。环境中的模型 Key 仍参与扫描 |

## T503 实跑记录

由规划者在干净云端会话完成后回填。

| 项目 | 记录 |
|---|---|
| 会话、日期、提交号、链模式 | 待实跑 |
| CPU 核数、总内存、初始可用内存及磁盘空间 | 待实跑 |
| JDK、Docker、Compose 版本 | 待实跑 |
| P1 耗时、退出码、内存和磁盘峰值 | 待实跑 |
| P2 耗时、退出码、内存和磁盘峰值 | 待实跑 |
| P3 耗时、退出码、内存和磁盘峰值 | 待实跑 |
| P4 耗时、退出码、内存和磁盘峰值 | 待实跑 |
| 整轮耗时与镜像缓存大小 | 待实跑 |
| 健康、泄密扫描、各演示局部核对及全局核对 | 待实跑 |
| 报告位置与结论 | 待实跑 |
