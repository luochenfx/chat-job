package com.chatjob.driver;

import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Page;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Locale;

/**
 * 页面 URL 变化记录：主框架每次跳到新地址，往进程日志文件写一行 {@code from -> to}。
 *
 * <p>它<b>只观测</b>：不抛异常、不改 Run 状态、不发告警、不写 {@code run_log}、不推 SSE。
 * 存在理由是账号被平台要求验证/重新登录时，应用日志里目前只有「可能被风控或改版」
 * 这类无法判定的 WARN（{@code PageKit.waitForList}），看不到页面到底跳去了哪里。
 * 先留下地址变化本身，等同类事件再发生时就有排查方向，而不是先猜频率去调参数。
 *
 * <p>日志只进 {@code data/logs/chat-job.log}：一轮 Boss 扫描约 300 张卡、每卡两跳导航，
 * 事件有数百条；写进 {@code run_log} 会把真正的错误和告警淹掉。logger 名固定在本类上，
 * 排查时按类名过滤即可。
 *
 * <p>监听用 {@code Page.onFrameNavigated}——Playwright Java 1.62.0 里唯一覆盖主动导航、
 * JS 跳转、服务端重定向与 pushState 的事件（没有 {@code onURLChanged}）。回调跑在
 * Playwright 线程上（{@link PlaywrightExecutor}），因此这里只读 {@link Frame#url()}
 * 这份 Java 端缓存、拼一行文本、交给 slf4j，不调任何会发协议消息的 API，也不做阻塞等待。
 */
@Slf4j
public final class UrlChangeTrace {

    /**
     * 给日志加标记用的 URL 片段。只影响日志文案，<b>不参与任何控制流判定</b>——
     * 判定仍由 {@code PageKit.isSecurityVerify} 与登录态探测负责，这里不重复一套判据。
     * 两个列表同时命中时两个标记都加（Boss 的 {@code .../passport/zp/verify.html}
     * 既在 passport 路径下又是验证页，只标一个会误导排查方向）。
     */
    private static final List<String> VERIFY_HINTS = List.of("verify", "captcha", "security-check", "geetest");
    private static final List<String> LOGIN_HINTS = List.of("passport", "/login");

    private final String platform;
    private final Page page;
    /** 上一次记下的地址。回调始终在持有本 Page 的那条 Playwright 线程上跑，单线程读写。 */
    private String lastUrl;

    private UrlChangeTrace(String platform, Page page) {
        this.platform = platform;
        this.page = page;
        this.lastUrl = page.url();
    }

    /**
     * 给一个业务页挂上监听。每个页面各挂一份实例：lastUrl 是页面级状态，
     * 跨页共享会把 A 页的地址当成 B 页的 from。常驻占位页不挂——它永远停在 about:blank。
     */
    public static void attach(Page page, String platform) {
        new UrlChangeTrace(platform, page).install();
    }

    private void install() {
        page.onFrameNavigated(this::onNavigated);
    }

    private void onNavigated(Frame frame) {
        // iframe 的跳转不记：排查「主页面被踢到验证页」用不到它们，记进来只会淹没有效行。
        // PageImpl.mainFrame() 返回的是同一个引用，可以直接比较。
        if (frame != page.mainFrame()) {
            return;
        }
        // frame.url() 在事件通知之前已被 FrameImpl 更新，读的是本地缓存字段，回调里安全。
        // 重定向链会commit多次、产生多个事件，逐条记下来正是「变化情况」要留的东西。
        String url = frame.url();
        if (url == null || url.equals(lastUrl)) {
            return;
        }
        String from = lastUrl;
        lastUrl = url;
        log.info(describe(platform, from, url));
    }

    /** 完整的一行日志，抽成纯函数便于逐值验证。标记与地址之间留一个空格，避免黏在一起难读。 */
    static String describe(String platform, String from, String to) {
        String mark = mark(to);
        return "[" + platform + "] URL 变化: " + from + " -> " + to
                + (mark.isEmpty() ? "" : " " + mark);
    }

    /** URL 命中验证/登录特征时在行尾加标记；都不命中返回空串。大小写不敏感。 */
    static String mark(String url) {
        if (url == null) {
            return "";
        }
        String lower = url.toLowerCase(Locale.ROOT);
        StringBuilder marks = new StringBuilder();
        if (VERIFY_HINTS.stream().anyMatch(lower::contains)) {
            marks.append("[安全验证]");
        }
        if (LOGIN_HINTS.stream().anyMatch(lower::contains)) {
            marks.append("[登录页]");
        }
        return marks.toString();
    }
}
