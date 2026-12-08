# P0 压测基线

- 任务：T012
- 被测对象：`spikes/version-matrix/vm-web`（`GET /api/runtime`，返回 JDK 与 Spring 版本，虚拟线程处理请求），镜像由 `deploy/docker/spring-boot-service.Dockerfile` 打包
- 工具：k6 2.4.0（`grafana/k6:2.4.0`），脚本与用法见 `tools/perf/README.md`
- 结论用途：给 PC-2 高并发专项一个“空业务”的天花板，后续每个场景的结果都和它比，判断瓶颈在框架与环境还是在业务代码

## 1. 方法

- 开放模型（`constant-arrival-rate`）：k6 按固定速率发起请求，不等上一个返回。服务变慢时表现为延迟升高和 `dropped`（k6 的 VU 用完、没能按计划发出的请求），不会像闭合模型那样悄悄降低压力、掩盖排队。
- 先预热 60 秒（500 req/s，不计入结果），让 JIT 把热点方法编译完；然后从 500 到 5000 req/s 分 6 档，每档 30 秒，档间停 5 秒。
- 每档判定 PASS 的条件：错误率 < 1%、p95 < 200 ms、p99 < 500 ms、校验通过率 > 99%、dropped ≤ 计划请求数的 1%。最高的 PASS 档就是这套环境下的可持续吞吐。
- 被测容器与 k6 在同一台主机、同一个 Docker 私有网络里，不映射端口，跑完即删（`run-docker-baseline.sh` 的 trap 保证中断也会清理）。
- 资源隔离：被测容器 `--memory 384m`、绑定 CPU 0；k6 `--memory 256m`、绑定 CPU 1。分开绑核是为了让两者不抢同一颗 CPU，结果才可复现。
- 每次运行自动记录环境（`environment.md`）：主机内核、CPU 型号与核数、内存、负载、同机其他容器、Docker 版本、镜像 ID、限额、k6 版本、被测服务实际返回的 JDK/Spring 版本。

复现命令（在远程 Docker 主机的仓库根目录）：

```bash
make perf-image      # jar 需先由 make perf-jar 构建好（主机没有 JDK 时从 CI 或云端会话拷过去）
make perf-baseline   # 默认参数即本报告参数，约 5 分钟
```

## 2. 正式基线：dev-aws

> 状态：待在 dev-aws 上运行后回填。

| 项 | 值 |
|---|---|
| 主机 | dev-aws，AWS 美东，2 vCPU、4 GB 内存、Ubuntu 22.04（与 base 组 6 个中间件同机） |
| 内核 / CPU 型号 | 待回填 |
| 运行前可用内存与负载 | 待回填 |
| Docker | 待回填 |
| 被测 | vm-web，JDK 25.0.5.1、Spring Boot 4.0.10、Spring 7.0.11、虚拟线程 |
| 被测限额 | 384 MiB、CPU 0；JVM 默认参数（`MaxRAMPercentage=75`，堆上限约 288 MiB，见第 4 节 GC 说明） |
| k6 | 2.4.0，256 MiB、CPU 1，预分配 200 VU、上限 400 VU |

结果：待回填。

## 3. 云端演练（只验证脚本，不作为基线）

2026-12-08 在 Claude Code 云端临时容器里跑了一遍默认参数，用来验证脚本、阈值和清理逻辑。这台机器与 dev-aws 硬件不同（4 vCPU Xeon 2.30GHz、16 GB，虚拟化共享 CPU），数字只说明脚本能区分“未饱和”和“饱和”，不要拿来和 dev-aws 比较。

| step | offered rps | achieved rps | requests | p50 ms | p95 ms | p99 ms | max ms | errors | dropped | max VUs | thresholds |
|---|---|---|---|---|---|---|---|---|---|---|---|
| steady-500 | 500 | 500 | 15001 | 0.3 | 0.5 | 2.0 | 7.1 | 0.00% | 0 | 200 | PASS |
| steady-1000 | 1000 | 1000 | 30001 | 0.2 | 0.7 | 2.7 | 21.6 | 0.00% | 0 | 200 | PASS |
| steady-2000 | 2000 | 2000 | 60001 | 0.2 | 2.1 | 7.9 | 30.0 | 0.00% | 0 | 200 | PASS |
| steady-3000 | 3000 | 2997 | 89928 | 0.3 | 16.6 | 39.2 | 88.7 | 0.00% | 74 | 206 | PASS |
| steady-4000 | 4000 | 3953 | 118592 | 0.4 | 39.0 | 61.9 | 94.9 | 0.00% | 1409 | 252 | FAIL |
| steady-5000 | 5000 | 4861 | 145917 | 0.5 | 43.1 | 69.5 | 105.7 | 0.00% | 4086 | 305 | FAIL |

观察：

- 2000 req/s 以内 p95 在 2 ms 左右；3000 开始 p95 跳到十几毫秒并出现少量 dropped，4000 起超过 1% 的计划请求发不出去，判为饱和。
- 被测容器内存峰值约 254 MiB（限额 384 MiB），全程没有错误，也没有 OOM。
- `docker stats` 每 2 秒的采样里，被测与 k6 的 CPU 峰值分别约 76% 和 73%，都没有稳定顶满，所以这台机器上谁先成为瓶颈还不能下结论（采样粒度粗，`docker stats` 本身也占 CPU）。dev-aws 上要结合 `docker-stats.log` 判断。
- 预热的作用很明显：同一台机器上只预热 10 秒（100 req/s）时，第一档 1000 req/s 的 p95 是 224 ms、判 FAIL；预热 60 秒（500 req/s）后同一档 p95 降到 0.7 ms。所以预热是基线流程的一部分，不能省。

## 4. 读数时要知道的事

- **JVM 选的是 Serial GC。** JDK 的自动调优在“可用 CPU < 2 或内存 < 1792 MB”时不把机器当服务器级，默认用 Serial GC 而不是 G1。384 MiB 的容器即使给 2 颗 CPU 也是 Serial（已用 `-XX:+PrintFlagsFinal` 在镜像里核实）。PC-2 要比较 GC 时，用 `APP_JAVA_OPTS="-XX:+UseG1GC"` 或 `-XX:+UseZGC` 显式指定。
- **虚拟线程。** 被测接口在虚拟线程上执行（返回体 `virtualThread:true`，脚本对每个响应校验），但这个接口没有 I/O，虚拟线程的优势体现不出来，基线测的主要是 Tomcat + Spring MVC + JSON 序列化的固定开销。
- **dropped 不等于错误。** 它说明压力没有按计划送到服务端；出现 dropped 时 achieved rps 才是真实吞吐。

## 5. 局限与风险

- **未经 Kubernetes。** 远程 k3s 还没有，基线直接用 Docker 跑在 dev-aws 上，没有经过 Service、kube-proxy、Ingress，也没有 Pod 资源限制的语义差异。k3s 就绪后用同一脚本在集群内再测一次，差值就是 k8s 网络层的开销。
- **与 base 组中间件同机。** dev-aws 上常驻 MySQL、Redis、Kafka、EMQX、Nacos、SeaweedFS（约 1.5 GB），它们空闲时 CPU 占用很低，但仍会带来噪声；`environment.md` 记录了运行前负载和同机容器。
- **压测端和被测端同机。** 符合“发起端在远程、同一区域”的要求，没有公网带宽影响；代价是两者共享内存带宽和内核网络栈，绝对数字偏保守。
- **突发型实例。** 若 dev-aws 是 t3 这类可突发实例，持续满载会消耗 CPU 积分（无限模式下超出部分按量计费）。一次基线约 5 分钟，影响可忽略；但不要放进定时任务反复跑。
- **单次运行。** P0 只跑一轮；PC-2 正式对比时每个配置至少跑 3 轮取中位数。
