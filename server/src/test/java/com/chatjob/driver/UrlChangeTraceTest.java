package com.chatjob.driver;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * URL 变化记录的日志文案。
 *
 * <p>只验纯函数那部分——标记判据与整行格式。真正「onFrameNavigated 能不能抓到跳转」
 * 属于浏览器行为，放在默认跳过的 {@link UrlChangeTraceBrowserProbeTest} 里量，
 * 不在这里用假 Page 模拟：模拟出来的是自己写的回调，不是 Playwright 的事件。
 */
class UrlChangeTraceTest {

    @Test
    void 整行日志含平台与前后地址() {
        assertThat(UrlChangeTrace.describe("boss", "about:blank", "https://www.zhipin.com/web/geek/job"))
                .isEqualTo("[boss] URL 变化: about:blank -> https://www.zhipin.com/web/geek/job");
    }

    @Test
    void 验证页与登录页各自带标记() {
        assertThat(UrlChangeTrace.mark("https://www.zhipin.com/web/geek/job")).isEmpty();
        assertThat(UrlChangeTrace.mark("https://www.zhipin.com/web/passport/zp/verify.html"))
                .isEqualTo("[安全验证][登录页]");
        assertThat(UrlChangeTrace.mark("https://passport.zhaopin.com/login?next=/i/"))
                .isEqualTo("[登录页]");
        assertThat(UrlChangeTrace.mark("https://i.zhaopin.com/captcha")).isEqualTo("[安全验证]");
    }

    @Test
    void 标记判据大小写不敏感() {
        assertThat(UrlChangeTrace.mark("https://example.com/VERIFY.html")).isEqualTo("[安全验证]");
        assertThat(UrlChangeTrace.mark("https://example.com/LOGIN")).isEqualTo("[登录页]");
    }

    @Test
    void 地址为空时不加标记() {
        assertThat(UrlChangeTrace.mark(null)).isEmpty();
        assertThat(UrlChangeTrace.mark("")).isEmpty();
    }

    @Test
    void 标记放在整行末尾() {
        assertThat(UrlChangeTrace.describe("zhaopin", "https://i.zhaopin.com/",
                "https://passport.zhaopin.com/login"))
                .isEqualTo("[zhaopin] URL 变化: https://i.zhaopin.com/ -> "
                        + "https://passport.zhaopin.com/login [登录页]");
    }
}
