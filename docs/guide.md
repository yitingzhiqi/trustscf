# 部署、验证与演示指南

## 0. 先看这里

TrustSCF 用合成数据演示一批冷链水果从发货到融资结清的过程。P1 从设备上报和存证走到应收确权、放款、结清与四方对账。P2 用可核验的合同与制度回答问题，并识别被篡改的原文。P3 汇集温控、对账与制度证据，给出经资金方确认的融资建议。P4 展示模型网关的缓存、降级、限流、脱敏和计费。[项目概览](00-overview.md)

| 环境 | 用途 |
|---|---|
| 干净的 Linux 云端临时会话 | 本指南主线。在独立会话中跑演示、单测与集成测试，用完清理 |
| dev-aws、dev-kamatera | 常驻依赖与 Jenkins，见[第 7 节](#7-常驻环境) |
| 个人电脑 | IDE 与单测，所有依赖留在远程环境。[仓库约定](../AGENTS.md#51-运行环境重要) |

```mermaid
flowchart LR
    A[准备环境与注入凭据] --> B[配置并运行单测]
    B --> C[跑一轮演示并读报告]
    C --> D[逐场保留现场与讲解]
    D --> E[清理并核对]
```

整轮真链演示约 **13.5 分钟**，含预检、统一构建与清理，当时镜像已有部分缓存。首次准备、单独的单测、手动讲解与全流程总耗时均未实测。[T503 实跑记录](demo/env.md#t503-实跑记录)

## 1. 前提

- 内存和磁盘按编排器预检准备。起点的可用内存至少 10 GiB，`target/` 所在盘至少 15 GiB 可用。T503 使用 4 核、15.7 GiB 的会话，P3 主机内存峰值 4.7 GiB，镜像缓存 8.6 GB。内存门槛为构建、启动和不同会话的波动留出余量，磁盘还要容纳构建产物、样本和报告。4 核是实测配置，CPU 最低核数未实测。[资源和采样口径](demo/env.md#t503-实跑记录)
- 使用 JDK 25 跑服务和单测，JDK 21 跑 P1/P3 的 Flink 作业。云端会话预装 JDK 21、Maven 3.9.11 和 Docker，需确认 Compose、Bash、Make、curl、jq、openssl、flock 可用，见[第 2 节](#2-准备环境)。
- 放通 Oracle JDK 下载站、Google 的 Maven Central 镜像、`mirror.gcr.io` 和用于回落的 Docker Hub。P1–P3 真链还需要访问 GitHub Releases。P2–P4 需要访问千问 API `dashscope.aliyuncs.com`，启用 P4 的 OpenAI 段时还需 `api.openai.com`。[真链依赖](../tools/demo/README.md#temporary-fisco-bcos-chain-t110)
- 在云端会话的环境变量设置里注入下表凭据，然后在该会话的 Bash 终端操作。凭据值只留在会话设置里，仓库与终端输出只使用变量名或显示有无。

| 变量 | 用途 | 必需性 |
|---|---|---|
| `TRUSTSCF_DASHSCOPE_API_KEY` | P2 文档检索与问答、P3 风控评估、P4 网关调用千问 | P2–P4 必需 |
| `TRUSTSCF_OPENAI_API_KEY` | P4 的 OpenAI 兼容调用 | 可选，缺少时跳过 F 段 |

## 2. 准备环境

在新建的云端临时会话中，从仓库根目录按顺序执行。最后一步导出的变量供同一个 Bash 终端后续使用。

### 安装并校验 JDK 25

下载 Oracle Linux x64 归档和同名的 `.sha256` 文件。校验通过后才解包到专用目录。

```bash
(
  set -euo pipefail
  jdk_url=https://download.oracle.com/java/25/latest/jdk-25_linux-x64_bin.tar.gz
  jdk_tmp=$(mktemp -d)
  trap 'rm -f -- "$jdk_tmp/jdk25.tar.gz" "$jdk_tmp/jdk25.sha256"; rmdir -- "$jdk_tmp"' EXIT
  cd "$jdk_tmp"
  curl -fsSL "$jdk_url" -o jdk25.tar.gz
  curl -fsSL "$jdk_url.sha256" -o jdk25.sha256
  printf '%s  jdk25.tar.gz\n' "$(awk 'NR == 1 { print $1 }' jdk25.sha256)" | sha256sum -c -
  sudo mkdir -p /opt/trustscf-jdk-25
  sudo tar -xzf jdk25.tar.gz --strip-components=1 -C /opt/trustscf-jdk-25
  test -x /opt/trustscf-jdk-25/bin/java
  printf 'JDK 25 installed\n'
)
```

预计耗时未实测。成功时看到 `jdk25.tar.gz: OK` 与 `JDK 25 installed`。下载、校验或安装失败见[第 8 节 JDK](#jdk)。

### 确认预装 JDK 21

在修改 `PATH` 前定位会话自带的 Java。若同一终端已设置过 `JAVA21_HOME`，优先沿用它。

```bash
jdk21_home=${JAVA21_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v java)")")")}
env -u JAVA_TOOL_OPTIONS -u JDK_JAVA_OPTIONS -u _JAVA_OPTIONS \
  "$jdk21_home/bin/java" -version
```

预计耗时未实测。成功时版本首行包含 `version "21`。版本不符见[第 8 节 JDK](#jdk)。

### 配置 Maven Central 镜像

```bash
(
  set -e
  mkdir -p "$HOME/.m2"
  cat > "$HOME/.m2/settings.xml" <<'XML'
<settings><mirrors><mirror><id>gcs</id><mirrorOf>central</mirrorOf>
<url>https://maven-central.storage-download.googleapis.com/maven2/</url></mirror></mirrors></settings>
XML
  printf 'Maven mirror configured\n'
)
```

预计耗时未实测。成功时看到 `Maven mirror configured`。写入失败或构建下载异常见[第 8 节 Maven](#maven)。

### 配置 Docker 镜像站并启动 daemon

这段用于 daemon 尚未启动的新会话。Docker 拉取原始镜像名时先查镜像站，未命中时回落 Docker Hub。

```bash
sudo mkdir -p /etc/docker &&
  printf '%s\n' '{"registry-mirrors":["https://mirror.gcr.io"]}' |
    sudo tee /etc/docker/daemon.json >/dev/null &&
  sudo dockerd --validate --config-file /etc/docker/daemon.json &&
  sudo -v
```

配置成功时看到 `configuration OK`。随后启动并等到客户端能够连接。

```bash
sudo dockerd >/tmp/trustscf-dockerd.log 2>&1 &
timeout 60 bash -c '
  until docker info --format "{{.ServerVersion}}" 2>/dev/null; do sleep 1; done
'
```

配置和启动的预计耗时均未实测。启动成功时看到 Docker Server 版本号。失败见[第 8 节 Docker](#docker)与[Docker Hub 限流](#docker-hub)。

### 配置 Testcontainers 镜像前缀

```bash
printf '%s\n' 'hub.image.name.prefix=mirror.gcr.io/' > "$HOME/.testcontainers.properties" &&
  printf 'Testcontainers mirror configured\n'
```

预计耗时未实测。成功时看到 `Testcontainers mirror configured`。集成测试拉镜像异常见[第 8 节 Testcontainers](#testcontainers)。

### 导出工具路径并自检

```bash
export JAVA_HOME=/opt/trustscf-jdk-25
export JAVA21_HOME="$jdk21_home"
export MVN=/opt/apache-maven-3.9.11/bin/mvn
export PATH="$JAVA_HOME/bin:$PATH"
```

预计耗时未实测。用下方自检确认路径生效，Maven 应显示 `Apache Maven 3.9.11`。路径或版本异常见[第 8 节 JDK](#jdk)和[Maven](#maven)。

```bash
(
  set +x
  set -euo pipefail
  for java_bin in "$JAVA_HOME/bin/java" "$JAVA21_HOME/bin/java"; do
    env -u JAVA_TOOL_OPTIONS -u JDK_JAVA_OPTIONS -u _JAVA_OPTIONS \
      "$java_bin" -version 2>&1 | sed -n '1p'
  done
  "$MVN" -version 2>/dev/null | sed -n '/Apache Maven/p'
  docker info --format 'Docker Server {{.ServerVersion}}'
  docker compose version
  for tool in bash curl flock jq make; do
    "$tool" --version | sed -n '1p'
  done
  openssl version
  for variable in TRUSTSCF_DASHSCOPE_API_KEY TRUSTSCF_OPENAI_API_KEY; do
    if [[ -n ${!variable-} ]]; then
      printf '%s 有\n' "$variable"
    else
      printf '%s 无\n' "$variable"
    fi
  done
)
```

预计耗时未实测。应看到两套 JDK、Maven、Docker Server、Compose 与各工具的版本行。跑 P2–P4 时应看到 `TRUSTSCF_DASHSCOPE_API_KEY 有`，可选 Key 显示「有」或「无」。工具或凭据失败见[第 8 节](#8-故障排查)。

## 3. 配置

直接使用[第 2 节](#2-准备环境)的导出结果，在执行某一步时按需给命令传入变量。演示使用会话变量，不读常驻环境使用的 `.env`。随机生成的演示密码保存在权限为 `600` 的 `target/demo-pN/secrets.env`，对应的 down 步骤会删除它。[演示环境运行手册](demo/env.md)

| 变量 | 默认值 | 作用和何时改 |
|---|---|---|
| `JAVA_HOME` | Makefile 不设置 | 服务、演示和单测使用 JDK 25。云端按第 2 节设为安装目录 |
| `JAVA21_HOME` | 未设置 | P1/P3 的 Flink 构建与运行使用 JDK 21。跑其中一场即需设置 |
| `MVN` | `./mvnw` | Maven 入口。云端使用预装的 `/opt/apache-maven-3.9.11/bin/mvn`，避开 wrapper 下载 |
| `TRUSTSCF_DASHSCOPE_API_KEY` | 未设置 | P2–P4 的千问凭据，由会话设置注入 |
| `TRUSTSCF_OPENAI_API_KEY` | 未设置 | 只在需要 P4 的 F 段时注入 |
| `DEMOS` | `p1 p2 p3 p4` | 以空格分隔，按指定顺序跑一轮或其中几场 |
| `CHAIN` | `memory` | 用 `fisco` 让 P1–P3 各起临时真链，P4 与链无关 |
| `SKIP_BUILD` | `0` | 已有当前版本所需的 jar、Flink jar 与 classpath 时可用 `1` 复用 |
| `KEEP` | 默认清理 | 手动跑单场时用 `1` 保留成功现场，讲解结束调用对应 down。编排器会自行保留、检查并删除各场现场 |
| `DEMO_ENV_WORK` | `target/demo-env/` 下的 UTC 时间戳目录 | 想指定报告位置时传入空目录，位置须在单场演示工作目录之外 |
| `MIN_MEM_GB` | `10` | 预检要求的可用内存，单位 GiB。默认运行沿用，需更保守的门槛可提高 |
| `MIN_DISK_GB` | `15` | 预检要求的可用磁盘空间，单位 GiB。默认运行沿用，需更保守的门槛可提高 |

## 4. 启动与验证

### 编译与单测

```bash
make verify
```

预计耗时未实测。看到 `BUILD SUCCESS` 表示编译、单测与静态校验完成。这一步跳过集成测试，无需容器。失败见[第 8 节 Maven](#maven)与[构建](#build)。

### 串行跑一轮

默认走进程内存链，预计耗时未实测。

```bash
make demo-env
```

也可以单独跑一轮真链。P1–P3 各自启动并清理临时 FISCO 节点，共用 P2P 30330 与 RPC 30220，不能并行。预计约 13.5 分钟，取自[T503 实跑记录](demo/env.md#t503-实跑记录)的部分镜像已缓存场景。

```bash
CHAIN=fisco make demo-env
```

只跑一场时指定 `DEMOS`。下例使用默认内存链，预计耗时未实测。

```bash
DEMOS=p2 make demo-env
```

三个入口均以退出码 0、终端 `Clean` 和 `Reports:` 行、报告 `**PASS** (stage: complete)` 为成功标志。失败先找[第 8 节预检](#preflight)或[报告阶段](#round-report)。规划者复跑用真链整轮。

### 核对报告

在仓库根目录设置本轮路径。下面这行需要把 `report.md` 改成终端 `Reports:` 行给出的 Markdown 路径。

```bash
export DEMO_REPORT=report.md
```

```bash
grep -E '^\*\*(PASS|FAIL)\*\*|^- Elapsed:|^- Secret scan:|^- Local cleanup exit:|^## Global cleanup$|^Exit:|^- Clean' "$DEMO_REPORT"
```

预计耗时未实测。首条应为 `**PASS** (stage: complete)`。打开同一份 `report.md` 核对各关卡，分别查看对应日志文件，录屏时避免打开原始日志。

| 关卡 | PASS 怎样确认 | 失败时看哪里 |
|---|---|---|
| 预检 | 通过后整轮进入构建或演示 | [预检](#preflight) |
| 统一构建 | 默认运行进入第一场，`build.log` 有构建结果 | [构建](#build) |
| 各场故事断言 | 各场 `run exit: 0`，对应断言见[第 5 节](#5-演示) | [故事失败](#round-report) |
| 各场健康检查 | 健康表结果均为 `PASS` 或 `EXPECTED_STOPPED`，后者是故事主动停掉的组件 | [健康失败](#round-report) |
| 各场泄密扫描 | `Secret scan: PASS` | [泄密扫描](#secret-scan) |
| 各场局部与全局核对 | 各场 `down exit: 0`、`Local cleanup exit: 0`，全局 `Exit: 0` 并标 `Clean` | [残留](#leftovers) |

报告字段、峰值口径和异常处理详见[运行手册](demo/env.md#报告与故障处理)。

## 5. 演示

以下命令按默认内存链写。想录 P1–P3 真链时，在对应的启动命令和健康检查命令前都加 `CHAIN=fisco`。每一场先启动和确认健康，讲解结束再 down，再进入下一场。手动启动、健康检查、讲解与 down 各步的耗时均未单独实测。

### P1 冷链与应收融资

运输读数存证后，买方确权、资金方审批、人工确认放款，最后结清并做四方对账。

```bash
KEEP=1 make demo-p1 && make demo-env-check
```

启动及检查预计耗时未实测。看到 `KEEP=1: services and dependencies keep running` 和健康表的 `PASS`。iot-ingest 与 EMQX 在故事结尾已停，显示 `EXPECTED_STOPPED`。[启动失败](#round-report) · [端口冲突](#ports)

```bash
curl --noproxy '*' -fsS http://localhost:18080/actuator/health | jq -er '.status | select(. == "UP")'
curl --noproxy '*' -fsS http://localhost:18082/actuator/health | jq -er '.status | select(. == "UP")'
```

预计耗时未实测。看到两行 `UP`，说明 ledger 和 reconcile 仍在。回看 C5 的 `verdict TAMPERED` 和 E1 的 `iot-batch-verify: MISMATCH`，分别证明发票原版可裁定、被改的遥测原文无法通过校验。[P1 演示步骤](demo/p1.md#3-演示步骤) · [健康失败](#round-report)

```bash
make demo-p1-down && make demo-env-verify-clean
```

预计耗时未实测。看到 `Clean` 后再进入 P2。[清理失败](#leftovers)

### P2 文档问答与存证

合同修订版优先被检索，同时使用合同和制度提供引用，篡改后的证据被剔除。

```bash
KEEP=1 make demo-p2 && make demo-env-check
```

启动及检查预计耗时未实测。看到 `KEEP=1: services and dependencies keep running`，健康表均为 `PASS`。[模型失败](#model-key) · [启动失败](#round-report)

```bash
curl --noproxy '*' -fsS http://localhost:28083/actuator/health | jq -er '.status | select(. == "UP")'
docker ps --filter 'label=com.docker.compose.project=trustscf-demo-p2' --format '{{.Names}}'
```

预计耗时未实测。看到 knowledge 为 `UP`，以及 MySQL、SeaweedFS、Elasticsearch 和 Milvus 容器名。用这些依赖讲解检索与存证分工。B1 的 `VERIFIED` 表示引用经过核验，D1 的 `verification: MISMATCH` 和 D2 的 `DOCUMENT_TAMPERED` 表明被改的原文失去证据资格。[P2 演示步骤](demo/p2.md#3-演示步骤) · [健康失败](#round-report)

```bash
make demo-p2-down && make demo-env-verify-clean
```

预计耗时未实测。成功看到 `Clean`。[清理失败](#leftovers)

### P3 风控 Agent 与人工确认

Agent 比较冷批次和超温批次并给出建议，资金方确认后才改变融资状态。

```bash
KEEP=1 make demo-p3 && make demo-env-check
```

启动及检查预计耗时未实测。看到 `KEEP=1: services and dependencies keep running`、`PASS`，EMQX 为 `EXPECTED_STOPPED`。[模型失败](#model-key) · [启动失败](#round-report)

```bash
curl --noproxy '*' -fsS http://localhost:38083/actuator/health | jq -er '.status | select(. == "UP")'
curl --noproxy '*' -fsS http://localhost:38085/actuator/health | jq -er '.status | select(. == "UP")'
```

预计耗时未实测。看到两行 `UP`，可讲 iot-ingest 仍提供温控查询和 risk-agent 的分工。回看 A 的 `PENDING`、C 的 `PROPOSAL_STALE` 和 E2 的 `ledger MISMATCH`、`intact false`，分别对应人工确认前的状态、过期建议拒绝与被篡改的运行记录。[P3 演示步骤](demo/p3.md#3-演示步骤) · [健康失败](#round-report)

```bash
make demo-p3-down && make demo-env-verify-clean
```

预计耗时未实测。成功看到 `Clean`。[清理失败](#leftovers)

### P4 模型网关

网关统一调用千问，演示缓存、降级与熔断、限流、脱敏和按实际模型计费。

```bash
KEEP=1 make demo-p4 && make demo-env-check
```

启动及检查预计耗时未实测。看到 `[cleanup] KEEP=1. Stop with make demo-p4-down`，健康表均为 `PASS`。[模型失败](#model-key) · [启动失败](#round-report)

```bash
curl --noproxy '*' -fsS http://localhost:38408/actuator/health | jq -er '.status | select(. == "UP")'
docker ps --filter 'label=com.docker.compose.project=trustscf-demo-p4' --format '{{.Names}}'
```

预计耗时未实测。看到网关 `UP` 与 MySQL、Redis 容器名。回看 0 段的 `[0] PASS actuator UP; Flyway created llm_usage_record` 和 D 段的 `[D] PASS full gateway log and usage table contain none of the originals`，分别对应网关就绪、用量表已创建和脱敏检查。A–C 的命中、降级与限流及 H 的计费断言见[P4 步骤](demo/p4.md#步骤与断言)。[健康失败](#round-report)

```bash
make demo-p4-down && make demo-env-verify-clean
```

预计耗时未实测。看到 `[cleanup] P4 services, volumes and work directory removed` 与 `Clean`。[清理失败](#leftovers)

### T505 录屏章节建议

| 章节 | 对应命令与讲解 | 预计时长 |
|---|---|---|
| 开场与验证 | 第 2 节自检，展示 `make verify` 的成功行 | 未实测 |
| P1 从遥测到结清 | `KEEP=1 make demo-p1`，展示确权、对账和篡改断言 | 录屏未实测，整轮中的 P1 运行 193 秒 |
| P2 合同问答 | `KEEP=1 make demo-p2`，展示引用和篡改后拒答 | 录屏未实测，整轮中的 P2 运行 103 秒 |
| P3 风控建议 | `KEEP=1 make demo-p3`，展示人工确认、过期与审计 | 录屏未实测，整轮中的 P3 运行 310 秒 |
| P4 网关 | `KEEP=1 make demo-p4`，展示缓存、降级、脱敏和计费 | 录屏未实测，整轮中的 P4 运行 71 秒 |
| 收尾 | `make demo-env-verify-clean`，展示 `Clean` | 未实测 |

各运行耗时来自[T503 真链整轮实跑](demo/env.md#t503-实跑记录)，用于安排取景段落。P4 的[单独实跑](demo/p4.md#一次实跑摘要)为 107 秒，包含可选 OpenAI 段。

### 录屏安全清单

- 不跑 `env`、`printenv`、`cat secrets.env`，不用会展开环境变量的追踪模式。不展示容器完整配置或原始日志。
- 不显示 shell 历史、会话设置页、浏览器通知。先把终端提示符换成不含个人信息和主机信息的提示符。
- Key 自检只显示「有／无」。开录前在暂停状态检查可用性，按脚本断言的关键行取景。
- 发布前复看画面与音轨，确认没有凭据、主机地址或个人身份信息。报告若记有泄密扫描命中，按[第 8 节](#secret-scan)私下处理。

## 6. 清理与核对

手动保留过现场时执行该场的 down。下面是四场各自的清理命令，已经清完的场次可跳过。用编排器跑完后也可以独立核对。

```bash
make demo-p1-down
```

```bash
make demo-p2-down
```

```bash
make demo-p3-down
```

```bash
make demo-p4-down
```

各 down 预计耗时未实测。P1–P3 有现场时，Compose 会显示容器 `Removed`。P4 会显示 `[cleanup] P4 services, volumes and work directory removed`。以下面的 `Clean` 为最终判据。[清理失败](#leftovers)

```bash
make demo-env-verify-clean
```

预计耗时未实测。看到一行 `Clean` 且退出码为 0，表示演示容器、卷、网络、端口、进程、凭据文件与临时真链目录均已清干净。镜像、日志、Flink classpath 和报告可以保留，`trustscf-obs`、`trustscf-pc2` 在演示的清理范围之外。[核对清单](demo/env.md#录制前手动检查) · [残留处理](#leftovers)

需要回收磁盘时，先从本轮 `report.md` 的 `Docker image cache` 栏确认实际标签，或只读列出演示涉及的镜像。P4 复用 MySQL 和 Redis，FISCO 仅用于真链。

```bash
for repository in mysql redis apache/kafka emqx/emqx chrislusf/seaweedfs \
  clickhouse/clickhouse-server elasticsearch milvusdb/milvus fiscoorg/fiscobcos; do
  docker image ls "$repository" --format '{{.Repository}}:{{.Tag}}'
done
```

预计耗时未实测。有缓存时会看到具体镜像名与标签。先确认待删镜像仅服务于本次演示，并退出相关任务。由操作者自行选择具体标签。执行前单独设定 `DEMO_IMAGE`，下面以演示使用的 MySQL 标签示范，按需修改。

```bash
export DEMO_IMAGE=mysql:8.4.13
```

```bash
docker image rm "${DEMO_IMAGE:?先选择一个演示镜像标签}"
```

预计耗时未实测。看到 `Untagged:` 或 `Deleted:` 表示该标签已移除。仍有其他标签引用时镜像数据可能继续保留。[Docker 连接与镜像占用](#docker)

## 7. 常驻环境

此节供参考，复跑使用云端临时会话。

- dev-aws 的 Compose 主开发依赖按组启停。base、data、search 对应 `make up-base`、`make up-data`、`make up-search`。代理在授权的远程主机上经 `sudo trustscf-deps` 使用白名单入口，search 常驻于 dev-kamatera。[环境与权限](environments.md#5-账号与权限)
- Jenkins 的配置与流水线核对见[CI 手册](ci-jenkins.md)。
- 可观测故障演练使用 `make obs-drill`。[T502 演练](observability/drill-T502.md)
- 压测环境、启动和结果口径见[压测工具](../tools/perf/README.md)。
- Helm/k3s 部署未落地。[PR #9](https://github.com/yitingzhiqi/trustscf/pull/9)

## 8. 故障排查

| 现象 | 原因 | 处理 |
|---|---|---|
| <a name="jdk"></a>校验失败、Java 版本不符或 `JAVA_HOME must point to JDK 25` | 归档不完整、下载与校验文件版本不同，或 shell 选错 JDK | 回到[第 2 节](#2-准备环境)重新下载归档与同名校验文件，校验通过后再解包。在新终端定位 JDK 21 并核对两个路径 |
| <a name="maven"></a>wrapper 下载被拒、Maven Central 返回 429 或写不了 settings | 云端代理拒绝 wrapper 的下载地址，镜像未配置，或会话目录不可写 | 用第 2 节的 `MVN` 与 Maven 镜像，确认当前终端已导出路径、会话用户能写自己的 `.m2` |
| <a name="docker"></a>`Docker daemon or Compose unavailable`，手动删镜像提示仍在使用 | daemon 未起、客户端无法访问 socket、Compose 缺失，或镜像仍被容器引用 | 按第 2 节校验 daemon 配置并启动，私下检查 `/tmp/trustscf-dockerd.log`。镜像被引用时先核对归属，只清理本次演示资源 |
| <a name="docker-hub"></a>Docker Hub 429 或拉取超时 | daemon 没采用镜像站，或镜像站未命中后回落直连 | 确认第 2 节的 `registry-mirrors` 配置已生效，核对 Docker Hub 和镜像站可达后再重试 |
| <a name="testcontainers"></a>Testcontainers 拉镜像 429、超时，或日志出现 `Failure when attempting to lookup auth config` | 镜像前缀未设置、镜像未在镜像站，或缺少本地 Docker 认证配置 | 确认该用户的 `.testcontainers.properties`。单独出现认证配置提示可以忽略，拉取失败需核对镜像来源与网络。[云端已知坑](cloud-debugging.md#4-已知坑) |
| <a name="preflight"></a>`Insufficient MemAvailable`、`Insufficient free disk space for target/` 或预检缺工具 | 会话资源或工具不足 | 看本轮 `preflight.log`，换足够资源的会话，补齐缺失工具。起点有残留见下一行 |
| <a name="leftovers"></a>起点有残留，或 down 后全局核对未出现 `Clean` | 上一场还在运行或清理失败 | 根据 `verify-clean.txt` 或终端核对结果确认资源归属，按[第 6 节](#6-清理与核对)调用对应 down，再独立核对 |
| <a name="ports"></a>服务或 FISCO 报端口被占 | 前一场仍在运行，或会话里另有服务监听 | 核对报告里列出的端口。结束有归属的演示后重试，P1–P3 真链串行执行。其他进程占用时换干净会话 |
| FISCO 镜像拉取慢或启动超时 | 镜像站可能没有该镜像，daemon 会回落 Docker Hub | 确认 Hub 可达后可在同一会话运行 `docker pull fiscoorg/fiscobcos:v3.12.1`，耗时未实测。看到 `Status: Downloaded newer image` 或 `Status: Image is up to date` 后重跑真链整轮。[P1 真链要求](demo/p1.md#5-在真链上跑) |
| <a name="model-key"></a>P2–P4 预检报 `DashScope Key is required for P2–P4`，手动启动提示变量未设置，或模型相关断言失败 | 千问凭据缺失时脚本会拒绝启动。额度不足、凭据失效或 API 不可达时，可能在 P2 的向量或问答、P3 的模型调用或 P4 的转发断言处失败 | 用第 2 节的「有／无」自检，私下核对供应商额度与鉴权状态。P4 的 `SKIP F` 只表示可选凭据缺失 |
| <a name="build"></a>`Build failed; see build.log` 或复用构建缺 Flink jar / classpath | JDK、下载或构建产物不匹配 | 私下看 `build.log`，核对 JDK 和镜像。若用了 `SKIP_BUILD=1`，取消该设置后重跑统一构建 |
| <a name="round-report"></a>故事、健康或局部清理失败 | 场景断言失败、进程提前退出或资源未清理 | 查看报告停在哪一阶段，再私下查该场的 `run.log`、`health.json`、`down.log` 与 `cleanup.txt`。P1 的 iot-ingest、P1/P3 的 EMQX 预期停止 |
| <a name="secret-scan"></a>泄密扫描命中，或报告说无法扫描生成的密钥 | 原始输出包含凭据，或失败的启动器提前删掉 `secrets.env` | 只引用报告给出的文件、变量名和行号，私下处理相关日志并停止发布该段录屏。启动器先清理时，环境注入的模型 Key 仍会扫描 |
| ClickHouse 报打开文件过多，或 Elasticsearch 报 `vm.max_map_count` 过低 | 云端会话不满足中间件要求 | 选择满足要求的临时会话。Testcontainers 调试的已知处理见[云端已知坑](cloud-debugging.md#4-已知坑) |
| 容器构建阶段下载失败，或访问 `localhost` 走代理 | 构建容器出站受限，或客户端遵循会话代理规则 | Maven 构建在容器外执行。只读 curl 查询使用第 5 节的 `--noproxy '*'`，Java 客户端调试见[云端已知坑](cloud-debugging.md#4-已知坑) |

## 9. 复跑记录（T504）

| 项目 | 回填 |
|---|---|
| 复跑者身份（不带项目记忆的新会话） | 待复跑 |
| 日期 | 待复跑 |
| 提交号 | 待复跑 |
| 会话规格（CPU、内存、磁盘与工具） | 待复跑 |

| 命令 | 结果 | 耗时 | 与文档不一致之处 |
|---|---|---|---|
| 第 2 节安装与校验 JDK 25 | 待复跑 | 待复跑 | 待复跑 |
| 第 2 节确认 JDK 21 | 待复跑 | 待复跑 | 待复跑 |
| 第 2 节配置 Maven 镜像 | 待复跑 | 待复跑 | 待复跑 |
| 第 2 节配置 Docker 镜像站、启动 daemon | 待复跑 | 待复跑 | 待复跑 |
| 第 2 节配置 Testcontainers、导出路径、自检 | 待复跑 | 待复跑 | 待复跑 |
| `make verify` | 待复跑 | 待复跑 | 待复跑 |
| `CHAIN=fisco make demo-env` 与报告核对 | 待复跑 | 待复跑 | 待复跑 |
| `KEEP=1 make demo-p2` | 待复跑 | 待复跑 | 待复跑 |
| `make demo-env-check` 与 P2 只读查询 | 待复跑 | 待复跑 | 待复跑 |
| `make demo-p2-down` | 待复跑 | 待复跑 | 待复跑 |
| `make demo-env-verify-clean` | 待复跑 | 待复跑 | 待复跑 |

发现的文档缺陷与修正去向：待复跑。

结论：待复跑。
