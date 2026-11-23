# 用 URL 变化日志给平台验证/掉登录留排查方向，不先猜频率调参

## Status

accepted（2026-11-23）。已实现：`driver/UrlChangeTrace.java`、`BrowserSession.openPage()` 挂监听、纯逻辑单测 + 默认跳过的真实浏览器探针。

## Context

账号被平台提示「IP 异常，验证后重新登录」时，要提高稳定性有两条路：降低触发频率，或先看清到底发生了什么。本轮选后者——降低频率需要知道「触发阈值」，而项目里没有：唯一的数据点是参考项目 get_jobs 的注释「无间隔 7 分钟连刷 297 个详情触发风控」，chat-job 自己没有可用的阈值证据（spec 0001 §M2、0006 §10.8 都把它列为未解）。凭这个数据去调卡间停顿、单日配额或错峰时段，调完也无法判断有没有效，只是把参数挪到一个没有依据的位置。

缺的是最基础的一手事实：平台把页面跳到哪里去了。现有日志里最接近的信号是 `PageKit.waitForList` 的「等待岗位列表渲染超时（可能被风控或改版）」——它明确无法区分风控与改版，且只记 WARN、不记 URL。更早一次真实取证（run 55→57）显示 Boss 跳到 `zhipin.com/web/passport/zp/verify.html` 后，后段卡片全部「没抓到详情，跳过」，组合仍按「已跑完」收尾；当时要确认这一点得看浏览器标签停在哪个地址（`docs/README.md` 排错表）。也就是说，页面实际去哪了这件事只在人盯着屏幕时能看到，日志里没有。

本轮不做的事同样重要：不自动识别验证码、不自动扫码/重登、不换 IP、不做浏览器指纹改写。这些在 README.md:208-212 与 spec 0006 §2.3 里已经是明确边界，且「机器代劳只会把账号送进风控」（`PlatformAdapter.openLogin` 注释）。目标是减少人工介入，但路径是先留下可分析的事实，不是去绕过平台的验证。

## Decision

1. **只加观测，不改任何行为。** 主框架每次跳到新地址，写一行 `[平台] URL 变化: <from> -> <to>` 到应用日志。不抛异常、不改 Run 状态、不发告警、不写 `run_log`、不推 SSE、不改熔断与投递判定。这是这一轮的全部范围。

2. **只写 `data/logs/chat-job.log`，不进 `run_log`。** 一轮 Boss 扫描约 300 张卡、每卡两跳导航，事件在数百条量级；写进 `run_log` 会把真正的错误和告警淹掉，控制台日志页也会跟着刷。日志按 logger 名 `com.chatjob.driver.UrlChangeTrace` 落盘，排查时用类名过滤。

3. **监听用 `Page.onFrameNavigated`**，过滤到 `frame == page.mainFrame()` 才算。Playwright Java 1.62.0 里只有这一个事件覆盖主动导航、JS `location.href`、服务端重定向和 pushState，没有 `onURLChanged`；iframe 的跳转不记，避免淹没主页面被踢走这条主线。地址相同（`from == to`）的事件跳过，去重重定向链里的重复 commit。

4. **回调里只读 `frame.url()`、拼字符串、交给 slf4j。** 回调跑在持有该 Page 的 Playwright 线程上（`PlaywrightExecutor` 的单线程约束），`url()` 读的是 Java 端缓存字段、不发协议消息；不做 sleep、不查库、不发通知，避免把事件派发冻住。

5. **验证页/登录页在行尾加标记，标记只影响文案。** 关键词取现有 hints 的共性（`verify`/`captcha`/`security-check`/`geetest` 与 `passport`/`/login`），两个都命中就都加——Boss 的 `.../passport/zp/verify.html` 既在 passport 路径下又是验证页，只标一个会误导方向。判定仍归 `PageKit.isSecurityVerify` 与 `probeLogin`，这里不复制一套判据，也不因标记触发任何动作。

6. **挂在 `BrowserSession.openPage()`，每个业务页一份实例。** 所有页面都从这个方法出来，挂在这里就不会漏；`lastUrl` 是页面级状态，不能跨页共享。常驻占位页单独创建、不走这条路，也不会被记录。

7. **真实浏览器探针默认不跑**，用系统属性 `-Dchat-job.urltrace.probe=true` 打开；用 `data:` 页量「onFrameNavigated 到底触没触发、from/to 连不连得上」。项目禁 mock 框架，这里不伪造 Page——模拟出来的是自己写的回调，不是 Playwright 的事件。

## Considered Options

- **先降频**：调卡间停顿、单日配额、错峰时段。没有 chat-job 自己的触发阈值，调完无从判断有效性，本轮不取。
- **只记异常跳转、普通导航不记**：日志量小，但看不到异常前做了什么，正是本轮要补的那段上下文。本轮选全记。
- **写进 `run_log`（界面可见）**：能在控制台看，但数百条导航日志会淹没错误与告警；且与 `RunLog` 绑定 Run 的语义不符——URL 变化是页面级事实，不属于某一条 Run。本轮不取。
- **复用 `PageKit.isSecurityVerify` 的 hints 做判定并熔断**：会把观测变成控制流，与「只观测」冲突；那套 hints 还是平台注入的 profile，driver 层拿不到。本轮只取关键词共性做文案标记。
- **监听 `onLoad`/`onDOMContentLoaded`**：只覆盖伴随完整文档加载的主框架事件，抓不到 pushState 与部分 JS 跳转。本轮不取。
- **在适配器里各自埋点**：能贴近平台语义，但两平台各写一遍，漏一处就少一段轨迹；放在 `openPage()` 是唯一必经点。

## Consequences

- 应用日志多出一类 `com.chatjob.driver.UrlChangeTrace` 的行，量大。按 logger 名过滤即可；不想要时关掉这一类 logger，不影响任何业务动作。
- 日志里会出现完整 URL，含搜索关键词等查询参数。文件本身在 `data/logs/`、不入仓库（`.gitignore` 的 `*.log` 与 `/data/*`），但排查时分享日志要注意其中的岗位与关键词。
- `from` 的初值是页面刚建好时的 `about:blank`，所以每个业务页第一行都是 `about:blank -> <第一个地址>`，这是预期形状。
- 探针默认跳过，常规 `mvn test` 不启动浏览器；要验证监听确实生效，按 Decision 7 的系统属性跑。
- 本轮不产生任何可用于「降低触发频率」的结论。再次遇到 IP 异常时，用这批日志确认页面跳到哪里、之前做了什么，再决定要不要调频率——那时才有依据。
- 不做验证码识别/自动重登/换 IP 的边界不变（README.md:208-212、spec 0006 §2.3）。出现验证仍需人工处理，只是现在能看出它是怎么来的。
