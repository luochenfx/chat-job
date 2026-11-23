# 文档

> 面向需要改代码、调接口、定位实现问题的人。内容以**当前代码与实际接口响应**为准（核对日期 2026-11-02）。
> `spec/` 与 `adr/` 是设计文档与架构决策记录，其中标注「待评审」「非目标」「分期」「未取证」的条目**如实反映当时的状态**，不代表已经实现；与代码有出入时，以代码和实际接口为准。
> 只想使用、不打算改代码的人看仓库根 [`README.md`](../README.md) 即可。

## 文档地图

| 想知道 | 看这里 |
|---|---|
| 某个能力落在哪段代码 | [已实现的能力与代码落点](#已实现的能力与代码落点) |
| 点击 / 输入 / 滚动 / 跳转是怎么做的 | [人类化交互层（实现口径）](#人类化交互层实现口径) |
| 技术栈、分层与目录 | [技术栈与分层](#技术栈与分层)、[目录结构](#目录结构) |
| 怎么把环境跑起来 | [环境要求](#环境要求)、[构建与启动细节](#构建与启动细节) |
| 发给别人的包里有什么 | [分发包构成](#分发包构成) |
| 出厂默认值是多少 | [默认配置与运行行为](#默认配置与运行行为) |
| 出问题了怎么查 | [数据落点与排错](#数据落点与排错) |
| 有哪些接口 | [接口速查](#接口速查) |
| 需求、决策、界面规格 | [`spec/`](spec/)、[`adr/`](adr/)、[`ui/`](ui/) |
| 术语口径 | [`CONTEXT.md`](../CONTEXT.md) |

> 早期调研稿未纳入版本控制，其结论已压缩进对应的 `spec/` 与 `adr/` 正文；仓库内不再保留指向这些稿件的链接。

---

## 已实现的能力与代码落点

系统按**平台**组织运行时：每个平台各有一条独立流水线（浏览器会话、Playwright 线程、Run 实例），并行运行、互不阻塞。当前装配的平台由 `PlatformAdapters` 的键决定，`PlatformInfo.KNOWN` 只决定显示顺序；`chat-job.active-platform` 是调用方未显式传 `platform` 时的缺省值，不是「只能跑这个平台」的限制。

| 能力 | 说明 | 代码落点 |
|---|---|---|
| 多平台装配与隔离 | 平台标识 → 适配器 / 浏览器会话 / Run 实例的注册表；浏览器 profile 按平台分目录，每平台一条 Playwright 线程；未知平台当场报错 | `platform/PlatformAdapters.java`、`driver/BrowserSessions.java`、`driver/PlatformBrowser.java`、`orchestrator/RunServices.java`、`platform/PlatformInfo.java` |
| 平台停用开关 | 停用后不开浏览器、不新建任务、不被 30 秒轮询唤醒，探测登录 / 打开登录页 / 自检一律返回 400；还有未结束的 Run 时拒绝停用；停用瞬间关闭该平台已开的浏览器 | `platform/PlatformSwitches.java`、`driver/BrowserSession.ensureReady()`、`orchestrator/RunService.start()`、`orchestrator/RunServices.wakeWaitingRuns()`、`web/ConfigController.java` |
| 组合扫描 | 城市 × 关键词队列、滚动加载、抓接口数据落库、卡片去重与断点续跑 | `orchestrator/RunService.java`、`platform/boss/BossAdapter.java`、`platform/zhaopin/ZhaopinAdapter.java` |
| 硬规则过滤 | 硬黑名单（公司/岗位名）→ HR 活跃度档位 → 已投递跳过，命中即不调用 AI | `evaluate/BlacklistMatcher.java`、`evaluate/ActiveLevel.java` |
| AI 投递判定 | 单次调用产出「投不投 + 理由 + 招呼语」；关闭质量开关时用模板招呼语直接投 | `evaluate/AiJudge.java`、`evaluate/ChatClient.java` |
| 投递与确认 | 进会话先读消息再决定是否发，用「立即沟通 → 继续沟通」按钮文案复核送达；投递记录可查、可重置。智联是点「立即投递」由平台发出简历与固定话术，没有自定义话术 | `platform/boss/BossChatNavigator.java`、`orchestrator/JobStore.java` |
| 配额与运行态 | 日投递配额、日评估上限、组合时间/轮数上限；配额/上限/组合耗尽/组合超时只中止扫描 → `STANDBY`（值守待命），未启用扫描的平台启动即 `STANDBY`，未启用值守的平台扫完即 `COMPLETED / SCAN_DONE`；时段结束 → `WAITING_DUTY` 挂起（值守期不结束）；`CIRCUIT_OPEN` / `LOGIN_LOST` / `CANCELLED` / `FAILED` 等终止态。定时唤醒与重启收尾统一由 `RunServices` 遍历已装配平台执行 | `orchestrator/RunService.java`、`orchestrator/RunStatus.java`、`orchestrator/StandbyGate.java`、`orchestrator/RunServices.java` |
| 值守时段 | 默认 09:00–22:00；窗口外点启动会落一条 `WAITING_DUTY` 挂起，调度每 30 秒轮询唤醒（跨重启可续，跨自然日复位组合队列），演练模式不受限制 | `orchestrator/DutyWindow.java`、`orchestrator/RunService.java` |
| 值守回复 | 关键词规则 + 文案池、敏感词优先拦截；可选「AI 回复」开关（默认关）；出站四重校验；未读任务落库 → 退避重试 3 次 → `GAVE_UP`，控制台可手动重试 | `watcher/`（`UnreadWatcher`、`ReplyRuleEngine`、`AiReplier`、`ReplyGuard`、`UnreadTaskStore`） |
| 自动发简历 | 仅当规则动作显式设为 `SEND_RESUME` 时点一次「发简历」，发完不补话；不交给 AI 决定。确认气泡是可选步骤（对方已索要过简历时不弹），成败一律看「简历卡片 +1（20 秒内）」 | `watcher/UnreadWatcher.java`、`BossAdapter.sendResume`、`web/ReplyRuleController.java` |
| 自动接受工作地点 | 每平台一份、默认关的开关（V21，ADR-0020）。值守对有红点的会话扫整个消息区，认出「您是否接受此工作地点?」卡片后检查「可以接受」可点再点一下，成败一律看按钮是否不再可点；点完不补话，卡片是最后一条时跳过整个回复流程。实测点过之后两个按钮都加 `disabled` 类、平台代发一条我方文字消息，所以卡片不再是最后一条，对方后续消息照常回复；已灰卡片不再算「待接受」。智联暂未实现，只留空实现 | `watcher/UnreadWatcher.java`、`platform/boss/BossAdapter.java`、`platform/boss/BossSelectors.java`、`store/ConfigStore.java` |
| 可见的活动状态 | `current_action` / `last_activity_at` / `scan_day` 三列 + `staleAfterSeconds`：等待期间也写「在等什么」，前端据此区分「在等」与「无响应」 | `orchestrator/RunService.java`（`park()` / `act()`，均为私有）、`web/RunController.java`、`console/composables/useRunStatus.ts`、`console/composables/useActivity.ts` |
| 自检与登录 | driver 指纹自检、登录态探测与扫码入口、数据清理 | `driver/SelfCheck.java`、`web/SystemController.java` |
| 告警通知 | 企业微信群机器人，地址在「系统」页配置（控制台保存即生效；留空则回落 `chat-job.notify-config.wecom-webhook`）。五个类别开关：异常 / 进入待命 / 时段结束 / 重点关注 / 面试邀约，默认全开，测试消息不受约束。同类消息默认 5 分钟合并一条，节流键含平台；重点关注与面试邀约不参与合并（合并会丢掉会话身份）；页面上能看到「最近一次发送」的结果 | `notify/`（`NotifySettings`、`AlertCategory`、`WecomRobotNotifier`）、`web/ConfigController.java`、`web/SystemController.java` |
| 面试邀约告知 | HR 发来含「面试 / 面谈 / 约面」的消息时，系统不回复、不点接受或拒绝按钮，只发一条「面试邀约」告警（含会话标题、原文、时间与「系统未自动回复」说明），由本人在平台上处理。停手只作用于命中的那一条消息；演练只写日志；按消息 id 去重；写 `reply_log` 的 `SKIP_INTERVIEW` 挡住重复处理 | `watcher/InterviewInvite.java`、`watcher/UnreadWatcher.java`、`V22__interview_invite_notice.sql` |
| 控制台 | 概览 / 任务 / 岗位 / 配置 / 系统 五页；概览按平台并排展示，其余页面单平台切换；任务页有 SSE 实时事件与运行日志。平台配置页把「平台启用 / 扫描 / 值守」三枚开关排成一组，只值守时扫描侧字段整组禁用并说明；概览卡标注「仅值守 / 仅扫描」，只值守平台的扫描侧计数显示 `—`。选中平台持久化优先级：URL `?platform=` → localStorage → 平台清单第一项 | `console/pages/`、`console/composables/usePlatform.ts`、`console/composables/useRunStream.ts`、`console/components/PlatformSwitch.vue` |
| 凭据保护 | API Key、Cookie 与告警 webhook 密文落库（Windows 用 DPAPI，其他平台退化为 AES-GCM + 本地 key 文件），GET 接口只返回「是否已配置」 | `config/SecretCipher.java`、`web/ConfigController.java` |
| 人类化交互层 | 点击 / 输入 / 滚动 / 站内跳转统一走一层，适配器不得直接调 `locator.click`、`fill`、`window.scrollBy`；参数在 `application.yaml` 的 `chat-job.humanize`，关掉即回到改造前写法。实现口径与代价见下文「人类化交互层（实现口径）」 | `driver/human/`（`Humanize`、`Humanizer`、`HumanMotion`、`HumanAim`、`HumanTiming`、`HumanScrollPlan`、`HumanBatchPacer`、`HumanCounters`、`HumanizeConfig`、`Pacing`、`Rng`、`FallbackListener`）、`platform/ListFirstEntry.java`、`driver/PlatformBrowser.humanize()` |

**未接通项与容易误判的口径**（按 spec 或直觉判断容易出错的地方）：

- `platform_config.resume_image_enabled`（投递时追加图片简历）目前只在配置读写里出现，执行链路未消费，默认关。不要与已实现的值守规则 `SEND_RESUME` 混为一谈。
- 同名 HR 无法区分（平台会话无稳定 id），靠精确标题匹配 + 摘要二次校验，多命中即放弃，见 [`spec/0002-ai-reply.md`](spec/0002-ai-reply.md) §5.3。
- `QUOTA_REACHED` 在 V12 之后不再作为 `run.status` 写入，枚举保留只为让历史数据在界面上仍可读；配额命中的新出口是 `STANDBY`。**演练模式例外**：`RunService.finishDryRun()` 的 QUOTA 分支仍以字符串 `QUOTA_REACHED` 作为终止原因（`terminal_reason`），状态本身仍是 `COMPLETED`。
- 服务重启不自动接管进行中的 Run（`RUNNING` / `STANDBY` 一律标 `FAILED / SERVICE_RESTART`），`WAITING_DUTY` 挂起态跨重启保留 —— 这是 [`spec/0003-run-standby.md`](spec/0003-run-standby.md) 明确的非目标之一。重启时同时把仍为 `RUNNING` 的组合收成 `INTERRUPTED`（`RunStore.abandonRunningCombinations()`）。
- **「今日主动投递」与「值守发简历」是两个口径，不能相加也不能互相顶替**（[ADR-0004](adr/0004-delivery-vs-resume-on-request.md)）：前者按**平台**只数当日 `daily_counter.delivered`，由扫描侧在确认送达后累加，决定该平台的投递配额；后者按平台数 `reply_log` 里当日的 `REPLY_RESUME`，是值守里应对方索要发出去的简历，不占配额。守卫见 `RunStoreDeliveredTodayTest`。
- **值守发简历至今没有真实数据**：全库 `reply_log` 的 `REPLY_RESUME` 为 0 条，两个平台都从未真实触发过。代码路径已就位，但未经真实运行验证（见 `spec/0004` §6「还开着的口子」）。
- `ai_config` 与 `reply_rule` 没有平台维度：前者是单行表，后者唯一键不含 platform，两个平台共用一套。配置页已标注作用域，改表属于另一个 spec。
- 智联这一期的筛选参数**只有城市 + 关键词**。页面上还有薪资、经验、学历等条件，但适配器不把它们拼进列表地址（`platform_config` 里留着这些字段不影响 Boss）。
- **未启用值守的 Run 中止组合时，日志里那句「剩余卡片留待回扫时继续」不成立**：这一轮会以 `COMPLETED / SCAN_DONE` 结束，不会再回扫（`RunService.executeCombinations` 的中止文案是扫描侧通用措辞，未按值守开关分支）。
- **概览与任务页的「组合」可能显示成 `2 / 1`**：`combination_index` 存的是当前组合 seq（0 基），`combinationTotal` 是该 Run 的组合行数，最后一轮时 `index` 会等于 `total`。这是既有口径，读的时候按「第 index+1 个」理解即可。
- **组合超时不是「组合跑完」**：`combination_time_limit_sec`（默认 21600 秒 = 6 小时，填 0 或 -1 表示不限时间）到点时，`combination_run.status` 记 `TIMEOUT`、断点停在当前卡、Run 进 `STANDBY`（reason `COMBINATION_TIMEOUT`，横幅是「搜索暂停（…）」而不是「搜索已结束」）。同日不会自动回扫；跨日 `ensureScanDay` 会复位组合队列从头重扫；配额或评估上限被调高触发的同日回扫则从断点继续。日志与界面都带「已处理 N/M 张卡」——按人类化交互的节奏一张卡约 60 秒（详情 + AI + 投递），300 张的列表要 3–5 小时，所以旧默认值 1200 秒只走得到前二十张（V17 已把已有行改成 21600）。真要精确控制「这一组看多少」，用 0 表示不限、靠滚动轮上限与日配额收口。

## 人类化交互层（实现口径）

改造前，点击、输入、滚动、页面跳转散在两个适配器与 `BossChatNavigator` 里约 30 处，各写各的间隔，也没有统一开关。现在这些动作只能经 `driver/human` 这一层（`Humanize` 接口，按平台各一个实例，从 `BrowserSessions` 经 `PlatformBrowser.humanize()` 成对取出）。`HumanizeSourceGuardTest` 扫描源码守卫这条约束：`CONVERTED = {boss, zhaopin}` 同时断言「适配器里没有裸调用」和「确实经过本层」。

| 动作 | 做法 | 必须知道的约束 |
|---|---|---|
| 点击 | 先 `scrollIntoViewIfNeeded`，取元素外框；落点按元素宽高做截断高斯采样（center 0.5、σ 0.15、超出 ±0.4 重采）；鼠标沿二次贝塞尔曲线走 18–34 步（控制点在中点沿垂直方向偏移，偏移比例 0.05–0.25，保证到目标距离单调不增）；`mouse.down` → 保持 40–120ms → `mouse.up` | 元素在移动时按 `max(drift-px 8, 元素高 × 0.25)` 判漂移，重算 2 轮仍漂移就降级为 `locator.click` 并记原因。降级路径保留 Playwright 自己的 actionability 检查 |
| 输入 | ASCII 字符逐个 `press`，间隔 55–165ms；每 8–15 个字符插一次 250–900ms 长停顿；按 `mistype-chance`（0.02）把一个字符打成相邻键再 `Backspace` | 错字回删只对能用单键打出的 ASCII 字母数字生效。中文等非 ASCII 走 `insertText`：只产生 `input`，没有字符级 `keydown`，与输入法组字一致。逐字符节奏对 CJK 不成立，所以有这条分支 |
| 输入校验 | 写完静置 `verify-settle-ms`（300ms）读回，比对三个条件：无异常、文本一致、没有意外的 DOM 结构变化 | `contenteditable` 上任一条件不满足就回退 `innerText` + `dispatchEvent('input')`，把未通过的条件与原因记进日志与计数（「降级」）。普通 `input` 只做文本比对 |
| 滚动 | 指针先停在列表容器上，再派发 `wheel`：单步 = 视口高 × 0.35–0.85，步间隔 90–260ms，累计到目标位移算一轮 | 「一轮」定义为**一次完整的滚动计划**，`ScrollParams.roundLimit` 的口径不变（BOSS 一轮 1.5 屏，与改造前 `scrollBy(0, innerHeight*1.5)` 位移相同）。智联仍是「滚到文档底部」。到底判据一律按卡片数是否增加，不按轮数 |
| 站内跳转 | 进岗位详情改成两跳：先到列表页（`ListFirstEntry`），再由页面内 `location.href` 跳详情 | `page.navigate` 是协议层的浏览器发起导航，没有发起方文档 → `Referer` 为空、`Sec-Fetch-Site: none`，**上一页是不是同站都不影响**；`setReferer` 只能补 Referer，补不了 `Sec-Fetch-Site`。要站内来源只能由当前文档发起。`ListFirstEntryProbeTest` 用本地 HTTP 服务读请求头钉住了这条 |
| 批次停顿 | `HumanBatchPacer`：每读完 5–8 张卡片的详情停 800–2000ms | 只在详情抓取链路里。`human.active()` 为 false 时整段跳过，否则关掉开关会多出一次列表页加载与停顿 |
| 计数 | `HumanCounters` 记各类动作次数、降级次数（按输入 / 点击 / 滚动分列）、漂移作废、输入字符数；Run 结束时写一行「人类化交互 …」到 `run_log` | 计数是**平台级**的：扫描与值守共用同一个 `Humanizer`，值守期间回复写入的字符会算进 Run 的采样差。不能把「输入字符」当作本 Run 的投递字数 |
| 配置 | `chat-job.humanize.enabled`（默认 true）、`seed`（0 = 真随机，非 0 可复现）、各段区间见 `application.yaml`；代码里另有等价默认值 `HumanizeConfig` | 关掉后每个方法等价于改造前的原生写法，且不产生任何计数，`run_log` 里不会有汇总行——这也是「关掉即回到改造前」的验证方式（逐行比对） |

实测代价：BOSS 同一「搜索页 + 滚动」组合，启用 132s / 停用 81s（滚动段 +51s，40 轮每轮都是一次完整滚轮计划）；智联同组合滚动段 26s → 42s，轮数 10 → 6。换来的结果是 BOSS 能翻到的卡片 255 → 300、投递成功率 93.2%（41/44）→ 100%（4/4，单轮）。设计取舍与取证记录见 [`spec/0006-humanized-interaction.md`](spec/0006-humanized-interaction.md)、[`adr/0007-humanized-interaction-layer.md`](adr/0007-humanized-interaction-layer.md)。

## 技术栈与分层

| 组件 | 版本 / 说明 | 来源 |
|---|---|---|
| Java | 21（本机实测 Temurin 21.0.12.1） | `server/pom.xml` |
| Spring Boot | 3.5.16（Web + JDBC） | `server/pom.xml` |
| 存储 | SQLite 3.45.1.0 + Flyway 迁移（`V1`–`V22`）+ MyBatis-Plus 3.5.9 | `server/pom.xml`、`server/src/main/resources/db/migration/` |
| 浏览器驱动 | playwright-java 1.62.0 的 Java 壳 + **patchright-core 1.62.1** 的 Node driver（反检测），版本必须同 minor | `scripts/install-patchright.mjs`、[`adr/0001-patchright-as-playwright-driver.md`](adr/0001-patchright-as-playwright-driver.md) |
| 前端 | Nuxt 3（SPA 静态产物，`nuxt generate`），由 Spring Boot 托管，运行时不需要 Node | `console/package.json`、`console/nuxt.config.ts` |
| 本机工具 | Maven 3.8.6、Node.js 22 + npm 10（driver 进程用本机 node）、Chrome 或 Edge（本机实测解析到 Edge） | 实机核对 |

```
console (Nuxt 3 静态产物，由 Spring Boot 托管)
   │  REST 下行 / SSE 上行
web ── orchestrator ── evaluate ── platform(boss | zhaopin) ── driver(patchright + 真实浏览器)
             │                                            │
             └────────────── store (SQLite + Flyway) ──────┘
                              watcher / notify
```

`orchestrator`、`driver`、`platform` 三层都按平台实例化：`BrowserSessions.of(platform)` 成对返回该平台的 `PlaywrightExecutor` 与 `BrowserSession`，`RunServices.of(platform)` 返回该平台的 `RunService`（prototype 作用域 + `bind(platform)`）。适配器与 `SelfCheck` 都从 `BrowserSessions` 取自己平台那一份。prototype 上不挂 `@Scheduled` / `@EventListener`（会随实例创建次数重复注册），定时唤醒与重启收尾的唯一入口是 `RunServices.wakeWaitingRuns()` / `RunServices.recoverAfterRestart()`。

## 目录结构

| 路径 | 作用 |
|---|---|
| `build.bat` | 一键构建：装配 patchright driver → 生成控制台 → 打包后端 jar |
| `start.bat` | 生产式启动：`java -jar`，显式绑定 `127.0.0.1:8080`，服务就绪后自动打开控制台 |
| `dev.bat` | 开发启动：`spring-boot:run`，改 Java 重启即可，不打 jar |
| `scripts/install-patchright.mjs` | 用 `npm pack` 装配 driver 到 `build/patchright-driver/package/cli.js` |
| `scripts/open-when-ready.mjs` | 轮询 `/api/system/status`，确认服务真的起来了再 `start` 浏览器；端口被别的程序占着时**不开**页面 |
| `scripts/build-dist.mjs`、`scripts/dist-template/` | 打绿色版分发包（内置 JRE + node + driver）与它的启动脚本模板 |
| `dist/` | 分发包产物，体积 100MB 以上，**不入库** |
| `server/` | Spring Boot 后端；迁移脚本在 `src/main/resources/db/migration/` |
| `console/` | Nuxt 控制台；静态产物 `console/.output/public`（`console/dist` 是它的软链） |
| `data/` | **活跃运行时数据**：`chat-job.db`（WAL）、`logs/chat-job.log`、备份（不入库） |
| `browser-data/<platform>/` | 各平台的浏览器持久化 profile（`boss`、`zhaopin`），登录态在这里（体积大、不入库） |
| `build/patchright-driver/` | 构建期下载的 driver（不入库，可重新生成） |
| `tools/` | 一次性探测 / 验证脚本与字典提取工具（不进 jar） |
| `docs/` | 本页（`README.md`）是文档入口；`spec/` 需求、`adr/` 架构决策、`ui/` 界面规格 |
| `CONTEXT.md` | 项目术语的唯一口径 |

`browser-data.legacy-*` 与 `server/data.orphan-*` 是历史数据归档目录，**不是活跃数据**，勿当成当前库使用。

## 环境要求

1. **Windows**（`.bat` 脚本 + DPAPI 加密）；非 Windows 下凭据会退化为 AES-GCM + `data/.master-key`，保护强度低于 DPAPI。
2. **JDK 21**、**Maven**（本机 3.8.6）、**Node.js + npm 在 PATH 里**（driver 进程用本机 node 运行）。
3. **本机安装 Chrome 或 Edge**。`chat-job.browser.channel=auto` 会按 chrome → msedge 探测，解析结果显示在「系统」页；也可在 `application.yaml` 里显式指定 `channel` 或 `executable-path`。
4. **首次构建需联网**：`scripts/install-patchright.mjs` 用 `npm pack patchright-core@1.62.1` 下载 driver，`npm install` 也要拉 Nuxt 依赖；装好之后运行阶段不需要外网（除模型调用与平台访问）。
5. 一个 BOSS 直聘账号（建议小号试跑），以及一个兼容 OpenAI Chat Completions 的模型服务（Base URL / 模型名 / API Key）。启用智联还需要为 `browser-data/zhaopin` 单独扫码登录一次——独立 profile 不与 Boss 共享登录态。
6. 可选：企业微信群机器人 Webhook。在「系统」页「告警通知」里填，保存即生效；不填则告警只写运行日志。
   也可以继续写在 `application.yaml`（`chat-job.notify-config.wecom-webhook`）或启动参数里——
   库里没配时以那份为准，控制台保存后会覆盖它（ADR-0006）。

> 第 2 条只针对**从源码构建**。绿色版自带 jlink JRE 与 node，对方机器只需要 Windows 10/11 + Edge 或 Chrome。

> **端口只认 `.bat` 里的 `__port`。** 宿主环境可能注入 `SERVER_PORT` / `SERVER__PORT`，Spring 宽松绑定会覆盖 yaml 里的 8080，所以两个 `.bat` 都显式传了 `--server.port`（命令行参数优先级最高）。后果是**改 `application.yaml` 的 `server.port` 不生效**：换端口改 bat 顶部那一行，或临时 `start.bat 8081` / `set CHAT_JOB_PORT=8081` 再跑。自动打开的页面用同一个变量拼出来，不会出现「开了 8080 其实跑在 8081」。

## 构建与启动细节

`build.bat` 依次执行：`node scripts/install-patchright.mjs` → `cd console && npm run build`（`nuxt generate`）→ `mvn -B -f server/pom.xml -DskipTests package`。

`start.bat` 会创建 `data/`、`data/logs/`，检查 driver 与 jar 是否存在，然后：

```
java -jar server\target\chat-job.jar --server.address=127.0.0.1 --server.port=8080
```

**浏览器会自动打开 <http://127.0.0.1:8080/>** —— 不是硬等固定秒数，而是由 `scripts/open-when-ready.mjs` 在后台轮询 `/api/system/status`，确认应答的确实是 chat-job 后才调 `start`。因此：JVM/Flyway 慢只会晚开一会儿；端口被别的程序占着时窗口里会留一行 `[open] port 8080 answers, but it is NOT chat-job (occupied?)`，**不会**把你带到别人的页面上。不想自动开就删掉 bat 里那行 `start "" /b node ...`，手动访问即可。启动日志首行横幅会打印工作目录、数据目录、各平台 profile、浏览器与 driver 状态。

两个脚本结束时都会停住等你按键：构建成功与否、失败中断在哪一步、退出码多少，都直接印在窗口里。失败时窗口里最后一句通常是 `[x] 构建失败，中断于：<步骤名>`，往上翻最近一段报错即根因。

> **`.bat` 必须存成 GBK/ANSI + CRLF。** 存成 UTF-8 时，cp936 控制台按「两字节一个字」解码，会把行尾换行字节一并解码掉，于是 `rem` 注释里的半截文字被当成命令执行，出现一堆 `'ion.yaml' 不是内部或外部命令` 之类的报错。改完脚本请双击跑一遍，窗口里不该有任何「不是内部或外部命令」。

### 开发模式（改代码后不用重新打包）

```bat
node scripts\install-patchright.mjs
dev.bat
```

需要前端热更新时另开一个终端：

```bash
cd console
npm install        # 首次
npm run dev        # http://127.0.0.1:3000，/api 已代理到 8080
```

### 用 HTTP 接口跑一轮（可复制）

下面命令在 **Git Bash** 中执行；服务已在 `127.0.0.1:8080` 运行。

```bash
# 1) 看状态灯：driver、浏览器、字典条数、今日计数
curl -s "http://127.0.0.1:8080/api/system/status?platform=boss"

# 2) 打开登录页扫码（会弹出浏览器窗口），扫完探测一次
curl -s -X POST "http://127.0.0.1:8080/api/system/open-login?platform=boss"
curl -s -X POST "http://127.0.0.1:8080/api/system/probe-login?platform=boss"

# 3) 启动一轮演练（NORMAL 请改 mode；不传 mode 默认 NORMAL；platform 省略落 active-platform）
curl -s -X POST "http://127.0.0.1:8080/api/runs?platform=boss" \
  -H "Content-Type: application/json" -d '{"mode":"DRY_RUN"}'

# 4) 看当前 Run、组合队列与值守时段状态
curl -s "http://127.0.0.1:8080/api/runs/current?platform=boss"

# 5) 实时事件流（Ctrl+C 退出）；日志走独立接口
curl -sN http://127.0.0.1:8080/api/runs/1/events
curl -s "http://127.0.0.1:8080/api/runs/1/logs?afterId=0&limit=200"

# 6) 停止（把 1 换成 /api/runs/current 里的 run.id）
curl -s -X POST http://127.0.0.1:8080/api/runs/1/cancel
```

若返回「已有进行中的任务（id=N，STANDBY）」或「已有一条任务在等待值守时段」，先从 `/api/runs/current` 取 `run.id`，调 `POST /api/runs/{id}/cancel` 再启动——`uk_run_running` 把 `RUNNING` / `PAUSED` / `WAITING_DUTY` / `STANDBY` 都算「持有浏览器」，**同一平台**只允许一条。暂停 / 继续 / 取消只接 `runId`，由 id 反查平台；不存在的 id 返回 400（`Run 不存在: N`），不会落到缺省平台误停另一条流水线。

查询类接口的 `platform` 省略行为分两类，务必区分：`/api/runs/current`、`/api/system/*` 的 status / self-check / probe-login / open-login / platform / counters 省略时落 `chat-job.active-platform`；`/api/runs`（列表）、`/api/jobs`、`/api/watcher/unread-tasks` 省略时**返回全部平台**，不做筛选。

**接口响应片段**（真实取值已替换为示例值；V12 之前、单平台时期，保留作历史对照）：

```json
// GET /api/system/status
{"driverAvailable":true,"browserChannel":"msedge","browserResolved":true,
 "browserReady":true,"running":false,"deliveredToday":0,"evaluatedToday":0,
 "dictionaryTotal":579,"serverTime":"<示例时间>"}

// GET /api/runs/current（当时确有一条挂起任务）
{"run":{"id":21,"status":"WAITING_DUTY","mode":"NORMAL",
       "message":"当前 <示例时间> 不在值守时段 <示例时段> 内，已挂起等待；下一个窗口才会真正执行"},
 "running":false,"duty":{"window":"<示例时段>","open":false,"opensInMinutes":536},
 "combinations":[{"city":"<示例城市>","keyword":"<示例关键词>","status":"PENDING"}]}
```

> 上面这条也说明：**值守时段是库里的配置，不一定是出厂默认值**。示例里配的时段与默认值 `09:00–22:00` 不同。
> 当前版本的差异：`/api/runs/current` 返回体顶层多了 `platform`；挂起文案改为「已到值守结束时间（…），停止操作页面；…值守期没有结束，不需要重新启动」，`currentAction` 落「已挂起，等 … 的下一个窗口」（`RunService.park()`）；待命事件是 `run.standby`，通知标题「扫描已结束，值守继续」，且通知标题带平台名。

## 分发包构成

产物 `dist/chat-job-<version>-win-x64.zip`（约 125MB，解压 209MB），解压后双击 `start.bat` 即用：

| 路径 | 内容 | 说明 |
|---|---|---|
| `start.bat` | 启动脚本 | 由 `scripts/dist-template/start.bat` 转码生成，**GBK + CRLF** |
| `使用说明.txt` | 给使用者的说明 | UTF-8 BOM，记事本可直接看；同样来自 `scripts/dist-template/` |
| `build-info.txt` | 这一包是什么时候、用什么版本、多大 | 排查「对方装的到底是哪一版」用 |
| `app/chat-job.jar` | 后端 + 控制台静态产物 | 46MB（已剔除 `driver-bundle`） |
| `build/patchright-driver/` | patchright driver | 13MB |
| `runtime/jre/` | jlink 裁剪的 Java 21 | 62MB 上下，`java.base` 等 6 个模块 |
| `runtime/node.exe` | driver 用的 node | 88MB，构建期从 `driver-bundle` 里取出的 win32_x64 那份 |
| `scripts/open-when-ready.mjs` | 就绪后再开页面 | 与服务端同一份脚本 |

**包里刻意不含** `data/` 与 `browser-data/`：前者是 SQLite + DPAPI 密文（换了 Windows 账户解不开），后者是登录态（等于把账号凭据一并交出）。首次运行由 Flyway 建空库、由 patchright 建空 profile。

`server/pom.xml` 里对 `driver-bundle` 的 exclusion 是这条分发链的前提：那份 jar 有 202MB，装着 4 个平台的 node，而本项目一个都不用（真正干活的是 patchright driver，node 由 `runtime/node.exe` 或 PATH 提供）。剔掉后 fat jar 从 250MB 降到 46MB。代价只有一条：driver 不可用且 `fail-closed=false` 时不再退回官方 driver —— `BrowserSession` 把那条路径改成了显式报错，而不是抛一句「找不到 driver 资源」。

真机验收（本机实测，`PATH` 只留 `C:\Windows\system32`，即 java 与 node 都不可见）：

1. `start.bat` 启动 → `/api/system/status` 里 `driverAvailable=true`、`nodePath` 指向包内 `runtime\node.exe`、`dictionaryTotal=579`（Flyway 从空库迁移完成）。
2. `POST /api/system/self-check` → `ok=true`、`webdriver=false`，真实 Edge 被拉起（证明 JRE → node → patchright → 浏览器整条链通）。
3. `GET /` → 200，`<title>chat-job 控制台</title>`。
4. 把 `runtime\node.exe` 改名再启动 → 状态页明确报「PATH 与 `<home>\runtime` 下都没有 node.exe」，而不是笼统的「驱动坏了」。

分发时的三条硬要求：解压到**可写目录**（别放 `Program Files`）；对方自备一个兼容 OpenAI Chat Completions 的模型服务；`start.bat` 别另存成 UTF-8。

## 默认配置与运行行为

| 配置 | 默认值 | 位置 |
|---|---|---|
| 缺省平台（调用方未传 `platform` 时） | `boss` | `chat-job.active-platform`（`application.yaml`，可用环境变量 `CHAT_JOB_ACTIVE_PLATFORM` 覆盖） |
| 平台开关 | 启用 | `platform_config.enabled`（V1 建表即有，阶段 3 起真正生效） |
| 扫描开关 / 值守开关 | 都开 | `platform_config.scan_enabled` / `watch_enabled`（V14）。两个都关时拒绝保存（400，文案指向平台开关）。关掉即改运行行为：扫描在卡片边界与组合入口生效，值守在待命循环的每秒检查与插空巡检生效。控制台「配置 · 平台配置」把「平台启用 / 扫描 / 值守」排成一组；概览卡在平台名旁标「仅值守 / 仅扫描」，只值守平台的「今日主动投递」「今日评估」显示 `—` 而不是 0。用 `PUT /api/config/platform/{platform}` 手工改时只提交改动的字段，没传的一律保持原值；要清空列表传 `[]`、清空字符串传 `""`（ADR-0010）
| 日投递配额 / 日评估上限 | 30 / 150（**每平台各一份**） | `platform_config`（V1） |
| 卡片间隔基准 / 滚动轮上限 / 单组合时间上限 | 10 秒（实际随机 5–10 秒）/ 300 轮 / 21600 秒（6 小时；填 0 或 -1 表示不限，正数钳制 60–86400） | 同上 |
| HR 活跃度下限 | 本月 | 同上 |
| 未读列表一轮扫描上限 | 100（可配，上限 500，截断会打 warn） | `platform_config.unread_scan_limit`（V6） |
| 待命/值守巡检间隔 | 120 秒（钳制 30–600，实际 ±10% 抖动；它同时是「AI 回复最长延迟」与「页面刷新频率」） | `platform_config.watch_interval_seconds`（V12） |
| 值守时段 | 09:00–22:00（起止相同 = 全天） | `duty_start_time` / `duty_end_time`（V4） |
| 面试邀约告警 | 开（缺省按开，升级后不用配置就生效） | `notify_config.alert_interview`（V22，ADR-0021） |
| 质量开关 | 开（AI 判定；关则用模板招呼语直接投） | `ai_config.quality_gate_enabled` |
| 岗位质量判断（重点关注） | **关**（每平台各一份；关着时不调模型、不落库、不发提醒，已有的评估与人工接管照常） | `platform_config.job_quality_enabled`（V20） |
| 值守 AI 回复 | **关** | `ai_config.ai_reply_enabled`（V5） |
| AI 味检查 / 默认词表 | 开 / 31 条（清空输入框 = 用默认，不是关闭） | `ai_config.ai_reply_tone_check_enabled`、`ai_reply_tone_terms`（V7） |
| skip 占比告警 | 阈值 60%、最小样本 10（阈值 0 = 关闭但界面显式提示） | `ai_config.ai_reply_skip_alert_*`（V9） |
| AI 回复超时 / 单轮调用上限 | 8 秒（与提供商超时取较小值）/ 5 条。**每平台各自算一份**：`ai_config` 是全局单行表，N 个平台一轮最多消耗 N × 该值（ADR-0003 第 4 条） | `ai_config.ai_reply_timeout_seconds`、`ai_reply_max_per_sweep`（V8） |

配置在控制台保存后**每次读取都查库，无需重启**。API Key 不回发，接口只给 `keyConfigured`。投递配额、评估上限、值守时段、巡检间隔都按平台存储，任何跨平台相加的数字都会得到错误的分母。

## 数据落点与排错

| 数据 | 路径（相对仓库根） |
|---|---|
| 数据库 | `data/chat-job.db`（WAL 模式，伴随 `.db-wal` / `.db-shm`） |
| 运行日志 | `data/logs/chat-job.log`（保留 14 天，单文件 10MB 滚动）；每条 Run 日志带 `[平台] [run N]` 前缀 |
| 浏览器 profile | `browser-data/<platform>/`（`boss`、`zhaopin`） |
| patchright driver | `build/patchright-driver/` |

| 现象 | 处理 |
|---|---|
| 「patchright driver 不可用」，任务被拒绝启动 | 执行 `node scripts/install-patchright.mjs`，确认 `build/patchright-driver/package/cli.js` 存在且 `node` 在 PATH |
| 浏览器报 `Chromium distribution 'chrome' is not found` | 装 Chrome/Edge，或在 `application.yaml` 配 `chat-job.browser.executable-path`；「系统」页能看到实际解析结果 |
| 配置/端口「明明写了却没生效」 | 看启动横幅里的**数据目录与端口**；只从仓库根用 `.bat` 启动，别从 `server/` 直接跑 |
| 启动后立刻 `LOGIN_LOST` | 系统页点对应平台行的「打开登录页」扫码 → 「探测登录」确认；Run 启动前会先探测登录态。每个平台的 profile 独立，需要分别登录 |
| 任务停在 `WAITING_DUTY` | 正常行为：不在值守时段。检查配置页的起止时间；挂起不是收工，调度每 30 秒唤醒一次，重启后也能接上 |
| 任务停在 `STANDBY`（值守待命） | 正常行为：配额 / 评估上限 / 组合耗尽，或该平台未启用扫描，只中止扫描。值守照常巡检，配额被调高或跨自然日后自动回扫（未启用扫描的平台不回扫） |
| 任务没进 `STANDBY` 就结束了，`terminal_reason` 是 `SCAN_DONE` | 正常行为：该平台未启用值守，扫完即收尾，不跨日回扫。要让它继续值守，打开值守开关后重新启动 |
| `terminal_reason` 是 `WATCH_DISABLED` | 正常行为：运行中把值守关掉了，待命没有继续的理由，Run 自行结束（不是用户点的停止，所以不是 `CANCELLED`） |
| 日志连续出现「第 N 张卡片没抓到详情，跳过」，浏览器标签停在 `zhipin.com/web/passport/zp/verify.html` | 平台侧触发了安全验证（「您的账号可能存在异常访问行为」）。程序不会自动过验证：在浏览器里人工完成验证后重新启动任务。这类中断表现为大面积跳过卡片，组合仍按「已跑完」收尾，只看结果状态会误判为正常结束。想看页面是怎么跳过去的，在 `data/logs/chat-job.log` 里按 `UrlChangeTrace` 过滤，读 `URL 变化: <前地址> -> <后地址>` 那几行；带 `[安全验证]`/`[登录页]` 标记的就是落点 |
| 账号被提示 IP 异常、要求验证后重新登录，想知道跳到哪一步 | 在 `data/logs/chat-job.log` 里按 `UrlChangeTrace` 过滤，看这段时间每个业务页的 `URL 变化` 行——它记下每次跳到哪个地址，验证页/登录页落点带标记。这份日志只观测、不判断原因；确认现场后仍需人工完成验证，程序不会自动过验证或重登 |
| 某平台每次启动都报 `Protocol error (Network.setCacheDisabled): session closed` | **先查残留进程**，不要先怀疑装配：强杀浏览器后残留的 msedge 子进程会占住该 profile。按命令行过滤带 `browser-data\<平台>` 的 `msedge.exe` 并清理，再启动即恢复 |
| 界面显示「可能已卡住」 | `staleAfterSeconds`（STANDBY 下 3 倍巡检间隔，默认 360 秒；终止态/无 Run 为 90 秒）内没有活动就提示。先看 `currentAction` 与 `data/logs/chat-job.log` 再判断是不是真无响应 |
| 想看到值守任务去向 | 控制台「系统」页 → 未读任务面板（待处理/重试中/已放弃 + 手动重试，明细含平台列） |
| 数据库出现两份 | 对比启动横幅路径；历史归档 `server/data.orphan-*` / `browser-data.legacy-*` 不是活跃库 |

> **`tools/inspect-unread-tasks.mjs` 目前路径过时**：脚本里写死 `server/data/chat-job.db`，而活跃库已归位到 `data/chat-job.db`，直接跑会报「找不到数据库」。排查请优先用控制台的未读任务面板。

## 测试与诊断脚本

```bash
# 后端单测（hand-written fakes，项目不使用 mock 框架）
mvn -B -f server/pom.xml test

# 只构建前端
cd console && npm run build
```

`server/src/test/java/` 下全量 515 例通过（12 例按注解跳过，2026-11-13 实测）。`PlatformBrowserIsolationTest` 默认关闭，需手动加 `-Dchat-job.browser.verify=true` 才会启动真实浏览器。

| 脚本 | 用途 | 副作用 |
|---|---|---|
| `tools/precheck.mjs` | 值守主链 10 项前置自检（会话列表、未读、消息读取、输入与发送按钮状态） | 只读；**不实际点击发送**，需已登录的 profile |
| `tools/verify-p0.mjs` / `verify-p1.mjs` | driver 指纹与选择器回归 | 只读，不清红点 |
| `tools/probe-*.mjs` | 页面结构 / 简历入口 / 会话 id 的一次性探测 | 浏览器实机操作，按需运行 |
| `tools/inspect-unread-tasks.mjs` | 未读任务汇总（只跑 SELECT） | 只读，但库路径待更新，见上节 |
| `tools/extract-boss-dict.py` | 从参考项目字典表生成 `V2__seed_platform_option.sql` | 生成用，不在运行链路 |

## 需求与决策索引

| 文档 | 内容 |
|---|---|
| [`spec/0001-chat-job-mvp.md`](spec/0001-chat-job-mvp.md) | 主需求：扫描、判定、投递、批处理边界（MVP 规划快照，类名与落点以当前代码为准） |
| [`spec/0002-ai-reply.md`](spec/0002-ai-reply.md) | 值守 AI 回复与实施记录（含出站四重校验） |
| [`spec/0003-run-standby.md`](spec/0003-run-standby.md) | 值守期：扫描收工后值守继续 + 可见的运行态 |
| [`spec/0004-zhaopin-parallel.md`](spec/0004-zhaopin-parallel.md) | 智联接入与多平台并行：阶段划分、实施记录与最终审查 |
| [`spec/0005-scan-watch-switches.md`](spec/0005-scan-watch-switches.md) | 扫描与值守拆成两个平台级开关（P0–P3 已实现：数据与读写、关闭扫描、关闭值守、控制台；P4 回归未做） |
| [`spec/0006-humanized-interaction.md`](spec/0006-humanized-interaction.md) | 人类化交互层：点击/输入/滚动/导航收敛到单一入口（阶段 1–4 已实现并验收：两平台各跑一轮，降级率 0%，卡片数与投递成功率未下降） |
| [`adr/0001-patchright-as-playwright-driver.md`](adr/0001-patchright-as-playwright-driver.md) | 为什么用 patchright 当 playwright 的 driver |
| [`adr/0002-standby-instead-of-finish.md`](adr/0002-standby-instead-of-finish.md) | 配额用完不结束，改为值守待命 |
| [`adr/0003-parallel-platforms.md`](adr/0003-parallel-platforms.md) | 每个平台一条独立流水线，并行运行 |
| [`adr/0004-delivery-vs-resume-on-request.md`](adr/0004-delivery-vs-resume-on-request.md) | 投递只算主动投递，应对方要求发的简历不进投递表 |
| [`adr/0005-scan-watch-switches.md`](adr/0005-scan-watch-switches.md) | 扫描与值守拆成两个平台级开关（P0–P3 已实现，P4 未做） |
| [`adr/0006-alert-config-in-db.md`](adr/0006-alert-config-in-db.md) | 告警配置存进数据库，并从控制台配置（已实现） |
| [`adr/0007-humanized-interaction-layer.md`](adr/0007-humanized-interaction-layer.md) | 交互收敛到单层；导航来源比鼠标轨迹更重要（已实现；五条 Open Questions 已取证 3 条，Boss 侧 DOM 观测受扩展版本限制） |
| [`adr/0008-run-log-single-exit.md`](adr/0008-run-log-single-exit.md) | 运行日志只有一个出口，库与文件是它的两份副本（已实现） |
| [`adr/0009-scan-judgement-before-loop.md`](adr/0009-scan-judgement-before-loop.md) | 扫描判据收成一处纯函数，循环留在编排层；待命段与单卡处置随后同形搬出（已实现，3a–3d） |
| [`adr/0010-config-write-back.md`](adr/0010-config-write-back.md) | 配置写回：没传的字段一律保持原值（已实现） |
| [`adr/0011-single-row-config-and-rule-transaction.md`](adr/0011-single-row-config-and-rule-transaction.md) | 单行配置由唯一索引保证，规则与文案的写回放进事务（已实现） |
| [`adr/0012-platform-page-kit.md`](adr/0012-platform-page-kit.md) | 两个适配器的页面动作收进一个 kit，选择器留在适配器（已实现；真实一轮已跑，卡片数与改动前一致） |
| [`adr/0013-sse-event-contract.md`](adr/0013-sse-event-contract.md) | SSE 事件名只有一份前端清单，订阅与文案都从它派生；后端字面量由源码扫描比对（已实现） |
| [`adr/0014-config-defaults-single-site.md`](adr/0014-config-defaults-single-site.md) | 配置缺省值只在 ConfigStore 定义一次，跨语言的初始值由测试守（已实现） |
| [`adr/0015-quality-assessment-outside-delivery-verdict.md`](adr/0015-quality-assessment-outside-delivery-verdict.md) | 岗位质量单独判断，在值守巡检里做，不与投递判定共用计数（已实现） |
| [`adr/0016-manual-takeover-per-conversation.md`](adr/0016-manual-takeover-per-conversation.md) | 人工接管以会话为单位，接管后不再打开它（已实现） |
| [`adr/0017-job-quality-switch-per-platform.md`](adr/0017-job-quality-switch-per-platform.md) | 岗位质量判断按平台开关，默认关（已实现，V20） |
| [`adr/0018-visualization-scope.md`](adr/0018-visualization-scope.md) | 可视化只做概览页里的 7 日走势：只读已有表、不引图表库、不算转化率（已实现，0.5.0） |
| [`adr/0019-system-message-and-resume-once.md`](adr/0019-system-message-and-resume-once.md) | 系统消息不作为回复依据；卡片消息读出正文；简历同一会话只发一次（已实现，2026-11-06） |
| [`adr/0020-work-location-accept-switch.md`](adr/0020-work-location-accept-switch.md) | 自动接受工作地点用平台开关而不是新增规则动作；Boss 已实现、智联留空实现（2026-11-09） |
| [`adr/0021-interview-invite-alert.md`](adr/0021-interview-invite-alert.md) | 面试邀约作为第五类告警：识别到即停手、只通知本人，接受与否由人工处理；判据用关键词、按消息去重、不参与 5 分钟合并（已实现，2026-11-13） |
| [`adr/0022-url-change-trace.md`](adr/0022-url-change-trace.md) | 平台验证/掉登录先留 URL 变化日志做排查方向，不先猜阈值调频率；只观测、只写应用日志（已实现，2026-11-23） |
| [`ui/0001-reply-rules.html`](ui/0001-reply-rules.html) | 回复规则界面草案（静态草案，不随代码更新） |
| [`ui/0002-parallel-console.md`](ui/0002-parallel-console.md) | 多平台控制台界面规格（方案 B）：概览并排、其余页面切换、接口契约与实施顺序 |

## 接口速查

带 `?platform=` 的接口，省略时的行为见上文「用 HTTP 接口跑一轮」的说明，两类缺省规则不同。

| 分组 | 接口 |
|---|---|
| 任务 | `POST /api/runs?platform=`（body `{"mode":"NORMAL"\|"DRY_RUN"}`）、`POST /api/runs/{id}/pause\|resume\|cancel`（只按 id 反查平台）、`GET /api/runs/current?platform=`、`GET /api/runs?limit=&platform=`、`GET /api/runs/{id}/events`（SSE）、`GET /api/runs/{id}/logs?afterId=&limit=` |
| 配置 | `GET\|POST /api/config/providers`、`DELETE /api/config/providers/{id}`、`GET\|PUT /api/config/ai`、`DELETE /api/config/ai/provider`（解绑模型，回落到第一个启用的模型）、`GET\|PUT /api/config/notify`（webhook 不回显，留空即不改）、`DELETE /api/config/notify/webhook`（清除地址）、`GET\|PUT /api/config/platform/{platform}`（路径必填；**没传的字段保持原值**，清空列表请显式传 `[]`）、`GET /api/config/dictionary?platform=&type=`（两个参数必填）、`POST /api/config/dictionary/reload` |
| 岗位 | `GET /api/jobs?limit=&platform=`、`GET /api/jobs/{id}/deliveries`、`POST /api/jobs/{id}/reset`、`GET\|POST /api/blacklist`、`DELETE /api/blacklist/{id}` |
| 值守 | `GET\|POST /api/reply/rules`、`DELETE /api/reply/rules/{id}`、`GET\|POST /api/reply/sensitive`、`DELETE /api/reply/sensitive/{id}`、`GET /api/reply/unmatched`、`GET /api/reply/logs`、`GET /api/watcher/stats`、`GET /api/watcher/unread-tasks`、`POST /api/watcher/unread-tasks/{id}/retry` |
| 系统 | `GET /api/system/status?platform=`、`POST /api/system/self-check?platform=`、`POST /api/system/probe-login?platform=`、`POST /api/system/open-login?platform=`、`GET /api/system/platform?platform=`、`GET /api/system/platforms`（平台清单，来自 `PlatformInfo.KNOWN`）、`GET /api/system/overview`（概览页一次取全，含 `global` 与各 `platforms[]`）、`GET /api/system/counters?platform=`、`POST /api/system/notify-test`、`POST /api/system/cleanup` |

`/api/system/overview` 与 `/api/system/platforms` 的返回结构见 [`ui/0002-parallel-console.md`](ui/0002-parallel-console.md) §8.1。停用的平台在自检 / 探测登录 / 打开登录页三个入口一律返回 400。

## 失败即停机（fail-closed）

driver 不可用、自检失败、掉登录、遇验证码 —— 一律停机并告警（企业微信 Webhook 配了才发）。程序不尝试绕过任何平台风控，也不做 E2E 自动化测试。要改这部分行为，先读 [`spec/0001-chat-job-mvp.md`](spec/0001-chat-job-mvp.md) 的非目标章节。
