package com.chatjob.orchestrator;

import com.chatjob.time.FixedTimeSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;

import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 历史柱形图的全量读口径（ADR-0023）。
 *
 * <p>与 {@code RunStoreCounterSeriesTest} 共用一套真 SQLite 做法，但钉住的是另一条区间：
 * 7 日折线只看最近一周，这张图要从第一条记录一直读到今天。其余三条（缺行不补 0、
 * offset 由后端算、脏行跳过）必须与 7 日那条一致，否则两图在同一天给出不同的数。
 */
class RunStoreCounterFullSeriesTest {

    private static final FixedTimeSource TIME = FixedTimeSource.of("2026-03-15T09:00:00");

    @TempDir
    Path tmp;

    private JdbcTemplate jdbc;
    private RunStore runStore;

    @BeforeEach
    void setUp() {
        String url = "jdbc:sqlite:" + tmp.resolve("full.db").toAbsolutePath().toString().replace('\\', '/');
        jdbc = new JdbcTemplate(new SimpleDriverDataSource(new org.sqlite.JDBC(), url));

        jdbc.execute("""
                CREATE TABLE daily_counter (
                    id        INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform  TEXT    NOT NULL,
                    day       TEXT    NOT NULL,
                    delivered INTEGER NOT NULL DEFAULT 0,
                    evaluated INTEGER NOT NULL DEFAULT 0
                )
                """);
        jdbc.execute("CREATE UNIQUE INDEX uk_daily_counter ON daily_counter(platform, day)");

        runStore = new RunStore(null, null, null, null, jdbc, TIME);
    }

    private void row(String platform, String day, int delivered, int evaluated) {
        jdbc.update("INSERT INTO daily_counter (platform, day, delivered, evaluated) VALUES (?, ?, ?, ?)",
                platform, day, delivered, evaluated);
    }

    @Test
    void 空库返回空列表() {
        assertThat(runStore.counterFullSeries("boss")).isEmpty();
    }

    @Test
    void 从第一条记录读到今天_不受七天窗口限制() {
        row("boss", "2026-01-02", 3, 30);
        row("boss", "2026-03-15", 7, 70);

        assertThat(runStore.counterFullSeries("boss")).containsExactly(
                new RunStore.CounterPoint("2026-01-02", 72, 3, 30),
                new RunStore.CounterPoint("2026-03-15", 0, 7, 70));
    }

    @Test
    void 与七日读法在同一天上给出相同的点() {
        row("boss", "2026-03-09", 1, 10);
        row("boss", "2026-03-13", 4, 40);
        row("boss", "2026-03-15", 7, 70);

        assertThat(runStore.counterFullSeries("boss"))
                .containsAll(runStore.counterSeries("boss"));
    }

    @Test
    void 缺行不补零_周末留空槽() {
        row("boss", "2026-03-13", 4, 40);
        row("boss", "2026-03-15", 7, 70);

        assertThat(runStore.counterFullSeries("boss"))
                .extracting(RunStore.CounterPoint::day)
                .containsExactly("2026-03-13", "2026-03-15");
    }

    @Test
    void 一个平台的历史不混进另一个平台() {
        row("boss", "2026-03-15", 3, 30);
        row("zhaopin", "2026-03-15", 8, 80);

        assertThat(runStore.counterFullSeries("boss")).containsExactly(
                new RunStore.CounterPoint("2026-03-15", 0, 3, 30));
        assertThat(runStore.counterFullSeries("zhaopin")).containsExactly(
                new RunStore.CounterPoint("2026-03-15", 0, 8, 80));
    }

    @Test
    void 明天的行不进历史() {
        row("boss", "2026-03-16", 5, 50);

        assertThat(runStore.counterFullSeries("boss")).isEmpty();
    }

    @Test
    void 日期脏的行跳过_其余点照常返回() {
        row("boss", "2026-03-1", 3, 30);
        row("boss", "2026-03-15", 2, 20);

        assertThat(runStore.counterFullSeries("boss")).containsExactly(
                new RunStore.CounterPoint("2026-03-15", 0, 2, 20));
    }
}
