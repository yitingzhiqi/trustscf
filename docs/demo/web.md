# 网页演示环境（T605）

一条命令起好浏览器演示需要的全部后端与网页，在浏览器里从下单走到对账；Playwright 冒烟测试把同一条故事自动走一遍。依据：P6 规划、ADR-0031（含 T605 补充节）、Issue #105。

## 前提

- 只在云端临时会话或空闲约 10 GB 内存的远程主机上运行，不在个人电脑上运行（AGENTS.md 5.1）；不要和 dev-aws、dev-kamatera 的常驻栈放在一起。
- demo-p3 的全部条件：`JAVA_HOME` 指向 JDK 25、`JAVA21_HOME` 指向 JDK 21（Flink 作业）、Docker Compose、curl、jq、`TRUSTSCF_DASHSCOPE_API_KEY`。
- 另需 Node 26 与 npm（`web/.nvmrc`）。
- 与 demo-p3 共用 compose 项目 `trustscf-demo-p3` 和端口 38080–38085，两者不能同时开。

## 三条命令

```bash
make demo-web          # 约 6–8 分钟（首次含 Maven 与 npm 构建）；最后打印网页地址，环境保留
make demo-web-smoke    # Playwright 走完整条故事，约 1–3 分钟，调真实千问约 15 次
make demo-web-down     # 停掉自起的进程，删除容器与密钥文件
make demo-env-verify-clean   # 可选：核对没有残留
```

`SKIP_BUILD=1 make demo-web` 复用上次构建的 jar。冒烟测试要用机器上已有的 Chromium 时设 `TRUSTSCF_E2E_CHROMIUM=<chrome 可执行文件>`，否则先在 `web/` 里 `npx playwright install chromium`。

## 起了什么

| 组件 | 地址 | 说明 |
|---|---|---|
| 依赖 | 3xxxx（同 demo-p3） | MySQL、Redis、Kafka、EMQX（读数上链后停掉）、SeaweedFS、ClickHouse、Elasticsearch、Milvus，随机密码 |
| ledger、scf-core、reconcile、iot-ingest、knowledge、risk-agent | 38080–38085 | 同 demo-p3；另外 scf-core 带运维令牌（放款复核），iot-ingest 带「校验原文」需要的 S3 与 ledger 配置 |
| llm-gateway | 127.0.0.1:38087 | knowledge 的模型调用经它转发，后台管理页因此有真实的用量与缓存记录（T621）；risk-agent 仍直连千问 |
| mcp-server | 127.0.0.1:38088 | 只读 MCP 接口，客户端经网关连 `http://127.0.0.1:38086/api/mcp`，见 [mcp.md](../mcp.md)（T626） |
| gateway-edge | 127.0.0.1:38086 | `GATEWAY_DEMO_LOGIN_ENABLED=true`，随机 JWT 密钥，路由指向上面八个服务 |
| 网页 | http://127.0.0.1:4173 | `npm ci && npm run build` 后 `vite preview` 托管，`/api`、`/auth` 转发到网关 |

准备好的数据：

- `BATCH-00000`：三台设备 90 秒读数，全程 2–8 °C，窗口已上链（网页故事默认用它下单）。
- `BATCH-00001`：同样上链，从第 15 个读数起超温（可在网页上用它下单，看风控 Agent 怎么处理）。
- `BATCH-00002`：recon-datagen 生成并存证的 12 组四方单据，注入了全部差异类型，已对账（四方对账页演示用）。
- 两条失败消息（`DEMO-ADMIN-1`、`DEMO-ADMIN-2`）：没创建就先确认的状态变更，被 ledger 拒绝，给后台管理页处理用。
- 知识库：一份采购合同（含修订版，单价前后不同）、一份制度，以及 P3 埋有注入指令的《冷链融资补充说明》。

密钥（MySQL、S3、ClickHouse、ES、Milvus 密码，运维令牌，网关 JWT 密钥）只在 `target/demo-web/secrets.env`（600），不打印。网关、网页和七个服务只监听 127.0.0.1（依赖容器端口同 demo-p3，也只映射到 127.0.0.1）；远程主机上用 `ssh -L 4173:127.0.0.1:4173 <主机>` 后在本地浏览器打开。演示登录把所有角色发给能连到网关的任何人，所以只能在这种一次性环境里打开。

## 冒烟测试走什么

`web/e2e/smoke.spec.ts`，一个用例按故事顺序分步：

1. 买方登录（`/login` 角色按钮）。
2. 应收与融资：下单（BATCH-00000）→ 买方「仍以当前身份尝试」发货得到 403 → 切换供应商发货 → 收货 → 确权 → 申请融资。
3. 风控 Agent（资金方）：评估这笔融资（编号自动带入），出现建议卡片和工具调用日志；点「确认批准」后先在确认框点取消，建议仍待确认；再确认批准（不论 Agent 建议什么都填理由）。
4. 放款：资金方确认放款 → 页面给出运维命令，测试进程用运维令牌直接调 scf-core 内网接口（不经网关）→ 刷新 → 结清。
5. 设备与上链：BATCH-00000 第一个窗口「校验原文」显示「原文与链上一致」。
6. 四方对账：BATCH-00002 显示差异与高亮单元格；BATCH-00000 等 Kafka 送来订单与收货单后「重新对账」。
7. 文档问答：示例问题得到带引用的回答。
8. 总览：七个阶段全部完成；`localStorage` 为空。

另有 `web/e2e/admin.spec.ts`（T621，不调模型）：运维登录看用量与缓存，处理自己制造的两条失败消息，重放仍失败，后来的变更上链后再重放会被拒绝（已过期），写原因后丢弃；买方看不到后台数据，直接调接口得到 403。

每步截图存到 `target/demo-web/e2e/screenshots/`；失败时另存 trace 与报告（`target/demo-web/e2e/report/`）。trace 里有 15 分钟有效的演示令牌，不提交、不外传。冒烟测试每跑一次都会新下一单，可以在同一个环境里重复跑。

## 常见问题

- `127.0.0.1:38080 is in use`：demo-p3 还开着，先 `make demo-p3-down`。
- `a web demo seems to be running already`：上次没清理，先 `make demo-web-down`。
- 风控评估超时：risk-agent 同步调用千问，偶尔超过一分钟；冒烟测试给了 5 分钟。看 `target/demo-web/risk-agent.log`。
- 日志：每个服务在 `target/demo-web/<服务>.log`，网关 `gateway-edge.log`，网页 `web-build.log`、`web-preview.log`。

## 静态演示版（T607）

不起任何后端也能点的版本，用来放进作品集给人随手打开。页面与上面完全相同，只是 `vite build --mode static` 把接口调用换成回放：回放的是在本环境里用真实后端、真实千问录下的接口返回（`web/src/static/fixtures.json`），页面顶部一直显示「静态演示」说明。

- 构建：`make web-static`，产物在 `web/dist-static`（相对路径、hash 路由，任何静态托管都能打开）。
- 托管：`.github/workflows/static-demo-pages.yml` 在 `web/` 或 `docs/api/` 变更合并到 main 后发布到 GitHub Pages（仓库设置 Settings > Pages > Source 选 GitHub Actions，只需设一次）；同一份产物也可以发布成 Claude artifact。
- 文档问答的逐字显示是把录下的完整答案切成小段放出来，文字是真的，节奏是假的（T622）。
- 回放规则（`web/src/static/replay.ts`）：录音是一条时间线。改变故事状态的命令（scf-core 的各步、风控评估与资金方决定、运维确认）推动一个进度指针，读请求返回进度之前最后一次录到的结果，所以各页显示的都是访客当前走到的那一步；谁发的请求也算数，买方「仍以当前身份尝试」发货得到的就是录到的 403。放款确认单与风控建议的 `expiresAt` 按录制至今的时间顺延，回放时不会显示过期。
- 运维复核：真实系统里这一步在内网用运维令牌执行，浏览器做不到；静态版在这一步多一个「模拟运维确认（静态演示）」按钮，回放录到的确认。
- 后台管理页例外：它用 `web/src/static/admin.ts` 里虚构的示例数据，日期跟着当天走，重放与丢弃只改浏览器内存里的副本，页面上有说明。
- 限制：文档问答只能问三个示例问题，风控 Agent 只能评估录到的那笔融资和默认问题；没录到的请求显示「静态演示没有录制这个请求」。录制里没有篡改原文的场景（看演示视频）。

重新录制（数据或页面改了之后）：

```bash
make demo-web
TRUSTSCF_E2E_HAR=$PWD/target/demo-web/recording.jsonl make demo-web-smoke   # 冒烟测试之后再跑 e2e/static-tour.spec.ts 补点击
node web/scripts/build-static-fixtures.mjs target/demo-web/recording.jsonl  # 去掉令牌，写 web/src/static/fixtures.json
make demo-web-down
```

`recording.jsonl` 里有 15 分钟有效的演示令牌，留在 `target/` 不提交；`fixtures.json` 只记哪个角色发了什么，转换脚本会把令牌换掉，提交前再 `grep -c eyJ web/src/static/fixtures.json` 确认为 0。
