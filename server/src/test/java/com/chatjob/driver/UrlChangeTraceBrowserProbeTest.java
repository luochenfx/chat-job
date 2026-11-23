package com.chatjob.driver;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.chatjob.config.AppProperties;
import com.chatjob.config.ProjectHome;
import com.chatjob.platform.PlatformSwitches;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 真实浏览器探针：量「onFrameNavigated 到底能不能抓到跳转」，以及每条变化是不是 from -> to 成对。
 *
 * <p><b>默认不跑</b>（要起一次真实浏览器）：
 * <pre>
 * mvn test -Dtest=UrlChangeTraceBrowserProbeTest -Dchat-job.urltrace.probe=true
 * </pre>
 * profile 用 {@code build/verify-urltrace/} 下的一次性目录，不碰任何真实登录态。
 * 用 {@code data:} 页而不是真站点：这里量的是 Playwright 的事件，不是平台页面。
 */
@EnabledIfSystemProperty(named = "chat-job.urltrace.probe", matches = "true")
class UrlChangeTraceBrowserProbeTest {

    private static final String FIRST = "data:text/html,<title>first</title>";
    private static final String SECOND = "data:text/html,<title>second</title>";

    @Test
    void 每次导航都记一条前后地址相连的变化() {
        Path profileRoot = ProjectHome.resolve().resolve("build").resolve("verify-urltrace").resolve("browser-data");
        AppProperties props = new AppProperties(
                new AppProperties.Driver(
                        ProjectHome.resolve().resolve("build").resolve("patchright-driver").toString(), true),
                new AppProperties.Browser(profileRoot.toString(), 0, 30000, "auto", ""),
                new AppProperties.SelfCheckProps(false),
                new AppProperties.NotifyProps("", 300),
                "boss",
                new com.chatjob.driver.human.HumanizeConfig(false, 0L, null, null, null, null, null));

        BrowserSessions sessions = new BrowserSessions(props, new PatchrightDriver(props),
                new BrowserChannel(props), new PlatformSwitches(p -> true));
        Logger logger = (Logger) LoggerFactory.getLogger(UrlChangeTrace.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            Page page = sessions.of("boss").session().newPage();
            page.navigate(FIRST);
            page.navigate(SECOND);

            List<String> lines = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .filter(s -> s.contains("URL 变化"))
                    .toList();
            System.out.println("[urltrace probe] " + lines);

            // 两跳导航 -> 两条记录，且第二条 from 必须是第一条 to（地址链不断）
            assertThat(lines).hasSize(2);
            assertThat(lines.get(0)).contains("[boss] URL 变化: about:blank -> " + FIRST);
            assertThat(lines.get(1)).contains(FIRST + " -> " + SECOND);
            page.close();
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            sessions.closeAll();
        }
    }
}
