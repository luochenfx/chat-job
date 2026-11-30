package com.chatjob.web;

import com.chatjob.testing.RepoRoot;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 历史柱形图与 7 日迷你折线是两张图（ADR-0023），且柱形图的读法只在组件里写一次。
 *
 * <p><b>为什么需要守卫</b>：两图的数据源同名、口径相同（缺行不补 0、offset 由后端算），
 * 很容易被「顺手复用」——给 overview 的 series 加个天数参数，或让柱形图直接读那 7 个点。
 * 一旦复用，概览卡每 5 秒轮询就会拉全量历史，且窗口切换要贯穿前后端；这些后果不会报错，
 * 只表现为页面变慢和「全部」窗口永远只有 7 天。
 *
 * <p><b>扫描边界</b>：只钉住新组件的几处结构性字面写法，不检查样式细节、数值算法。
 */
class HistoryBarsSingleSiteTest {

    private static final Path COMPONENT = Path.of("console/components/HistoryBars.vue");
    private static final Path PAGE = Path.of("console/pages/index.vue");
    private static final Path CONTROLLER = Path.of("server/src/main/java/com/chatjob/web/SystemController.java");

    @Test
    void 历史图读自己的接口_不复用概览卡的七日序列() throws IOException {
        Path root = RepoRoot.of();
        String component = Files.readString(root.resolve(COMPONENT), StandardCharsets.UTF_8);
        String controller = Files.readString(root.resolve(CONTROLLER), StandardCharsets.UTF_8);
        String page = Files.readString(root.resolve(PAGE), StandardCharsets.UTF_8);

        assertThat(component)
                .as("历史图必须读 /system/history，不能复用概览卡的 series")
                .contains("call<{ platforms: PlatformSeries[] }>('/system/history')")
                .as("历史图有自己的窗口切片，窗口切换只在客户端进行")
                .contains("windowSize", "days.value.length * SLOT");
        assertThat(component)
                .as("不能拿 7 日折线的 points 当历史图数据")
                .doesNotContain("series?.points", "metric=\"delivered\"");
        assertThat(controller)
                .as("后端要单开 /history，不能给 overview 的 series 加天数参数")
                .contains("@GetMapping(\"/history\")", "counterFullSeries(platform)");
        assertThat(page)
                .as("概览页要同时挂两张图，迷你折线不能被替换掉")
                .contains("<HistoryBars />", "metric=\"delivered\"", "metric=\"evaluated\"");
    }

    @Test
    void 柱形图按日期并集摆位_隐藏平台不重排() throws IOException {
        String component = Files.readString(RepoRoot.of().resolve(COMPONENT), StandardCharsets.UTF_8);

        assertThat(component)
                .as("横轴要按日期并集，某平台缺行时只留空槽，不移动另一平台的柱")
                .contains("const days = computed<DaySlot[]>", "map.set(p.day,",
                        "pointAt(s, d.day)?.evaluated || 0", "xOf(i, si)");
        assertThat(component)
                .as("图例按平台两项，隐藏一个平台不影响另一个")
                .contains("v-for=\"s in series\"", ":class=\"{ off: hidden[s.platform] }\"",
                        "!hidden[s.platform] && pointAt(s, day.day)");
    }

    @Test
    void 窗口过长靠横向滚动_不缩放到一屏() throws IOException {
        String component = Files.readString(RepoRoot.of().resolve(COMPONENT), StandardCharsets.UTF_8);

        assertThat(component)
                .as("柱宽与槽宽是固定值，窗口变长只让 svg 变宽")
                .contains("const BAR = ", "const SLOT = ",
                        "const width = computed(() => LEFT + plotWidth.value + RIGHT)")
                .as("容器必须能横向滚动，且不能用 viewBox 缩放")
                .contains("overflow-x: auto")
                .doesNotContain("viewBox=", "preserveAspectRatio=");
        assertThat(component)
                .as("未投递段用实色填充，不能用同色透明度——叠在米色底上会浅到看不见")
                .contains(".hist-bar-pending.boss", ".hist-bar-pending.zhaopin",
                        ".hist-bar-delivered.boss", ".hist-bar-delivered.zhaopin")
                .doesNotContain("'55'");
    }

    @Test
    void 未投递是图上的段名_不是领域术语也不是投递失败() throws IOException {
        String component = Files.readString(RepoRoot.of().resolve(COMPONENT), StandardCharsets.UTF_8);

        assertThat(component)
                .as("上段是 evaluated - delivered，包含判定不投、失败与演练跳过，图注要说清")
                .contains("Math.max(0, p.evaluated - p.delivered)",
                        "含判定不投、投递失败与演练跳过");
    }
}
