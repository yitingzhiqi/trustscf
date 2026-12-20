# ADR-0031 演示前端选型

- 状态：已决定（待人评审 PR 后生效）
- 日期：2026-12-20
- 关联任务：[T601](../tasks/T601.md)（[Issue #97](https://github.com/yitingzhiqi/trustscf/issues/97)）

## 背景

- `docs/00-overview.md` 的范围写着「前端只做管理后台与演示页」，但 P1–P5 的演示都是命令行（`make demo-pN`）。P6 要在浏览器里按「一批冷链水果」故事线走完一遍，供面试现场展示和录屏。
- 用户 2026-12-20 确认 P6 规划的三项推荐：Vue 3、角色按钮登录、代码放 `web/`。
- 前端只是演示页，不是产品：没有账号体系、没有生产托管要求；后端接口不为前端改契约。

## 备选方案

**1. 技术栈**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：Vue 3 + Vite + TypeScript + Element Plus（选中） | 中文资料多、上手快；Element Plus 的表格、表单、时间线够做管理与演示页；单文件组件读起来接近模板引擎，Java 背景好理解 | 引入 Node 构建链，CI 多一条流水线 |
| B：React + Vite + Ant Design | 生态最大 | JSX 与 Hooks 心智负担更重；与 A 能力相当，没有额外收益 |
| C：纯 HTML + JS 放在 gateway-edge 静态目录 | 不加构建 | 页面简陋、难维护，没有类型检查与单测；gateway-edge 是 WebFlux 网关，不适合兼做页面 |

**2. 浏览器怎么访问网关**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：同源，Vite 开发服务器把 `/api`、`/auth` 代理到 gateway-edge（选中） | 网关不开 CORS，攻击面不变；前端代码只写相对路径 | 生产托管时也要有一层同源代理（nginx 或网关自己托管静态文件），留给 T605 |
| B：网关开 CORS，浏览器直连 | 前端可单独部署到任何域 | 要维护允许的源列表，配错就是跨站读取；网关多一类配置要测 |

**3. 令牌放哪**

| 方案 | 优点 | 缺点 |
|---|---|---|
| A：`sessionStorage`（选中） | 关标签页即失效；刷新页面不掉登录；不随请求自动发送，没有 CSRF 问题 | 同源脚本能读到（XSS 时会泄露），靠 15 分钟有效期兜底 |
| B：`localStorage` | 跨标签共享 | 关浏览器也不失效，泄露窗口更长 |
| C：只放内存 | XSS 后读取更难 | 刷新就掉登录，演示体验差 |
| D：HttpOnly Cookie | 脚本读不到 | 要网关做 Cookie 会话与 CSRF 防护，违背 ADR-0010「只认 Bearer 头、无状态」 |

## 决策

- 技术栈：Vue 3（组合式 API）+ Vue Router + Pinia + Element Plus（整包引入，约 1 MB，不加自动按需引入插件）；Vite 8 构建；TypeScript 6.0（不用 7.x：`vue-tsc` 依赖 TypeScript 的 JS API，7.x 是原生实现）；Vitest + @vue/test-utils + jsdom 单测；ESLint 10 + eslint-plugin-vue + typescript-eslint。Node 26 LTS、npm，提交 `package-lock.json`，构建一律 `npm ci`。依赖清单以 Issue #97 为准，新增依赖先改本 ADR。
- 代码在 `web/`，独立 npm 构建：`make web-build`（npm ci、lint、类型检查、单测、构建）、`make web-dev`（开发服务器）。`make verify` 不引入 Node；Jenkins 在 Verify 阶段并行加一个 Node 26 镜像的阶段跑 `make web-build`。
- 同源访问：开发时 Vite 把 `/api`、`/auth` 代理到 `TRUSTSCF_GATEWAY_URL`（默认 `http://localhost:8080`）。gateway-edge 不加 CORS。构建产物如何托管（nginx 还是网关）未决，T605 定。
- 登录：点角色按钮调 gateway-edge 的 `POST /auth/demo/token`（只在演示环境开启，见 ADR-0010「补充：演示登录（T601）」），令牌与身份存 `sessionStorage`，过期即视为未登录。
- API 客户端（`web/src/api/client.ts`）：只接受 `/api/` 开头的相对路径，自动加 Bearer 头；非 2xx 解析为平台错误格式（RFC 9457 + `code` + `requestId`），界面总显示 requestId 方便对日志；401 清会话回登录页。ESLint 禁止 `console`，避免把令牌或请求头打到控制台。
- 路由守卫：除 `/login` 外都要有效会话，否则跳登录并记住目标页。

## 后果

- 好处：后续页面（T602–T604）只加视图与 API 调用；网关安全边界不变；前端逻辑有单测（Vitest）与类型检查兜底。
- 代价：CI 多一条 Node 流水线（几十秒到一两分钟，首次 `npm ci` 更久）；仓库多一套依赖要跟进安全通告。
- 已知：`npm audit` 报 `@vue/test-utils` 间接依赖（js-beautify → glob / minimatch）的中危通告，只在测试时使用，不进构建产物；上游修复后升级。
- 重新评估：要把演示页公开部署、要接真实 IdP、或前端需要独立域名时，重新看第 2、3 项。

## 验证

- `make web-build`：ESLint 0 问题、vue-tsc 0 错误、Vitest 31 个用例全过、`vite build` 成功。
- gateway-edge 的演示登录见 ADR-0010 补充节的验证。
- 端到端（浏览器经开发代理登录并调到 ledger）记录在 `docs/tasks/T601.md`。
