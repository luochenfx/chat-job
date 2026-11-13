package com.chatjob.watcher;

import com.chatjob.config.SecretCipher;
import com.chatjob.notify.AlertCategory;
import com.chatjob.notify.Notifier;
import com.chatjob.notify.NotifySettings;
import com.chatjob.platform.Models.ChatMessage;
import com.chatjob.runlog.RunLog;
import com.chatjob.runlog.RunLogLevel;
import com.chatjob.time.FixedTimeSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 面试邀约的判据、去重与通知（ADR-0021）。
 *
 * <p>去重那段跑真 SQLite：{@code ON CONFLICT DO NOTHING} 是本轮唯一的原子占位手段，
 * 用假件会把它最该验证的那一句 SQL 绕过去。假件只用在网络与配置上。
 */
class InterviewInviteTest {

    @TempDir
    Path tmp;

    /** 一个用例里可能开两个 Fixture，文件名不能复用（@TempDir 是按用例建的目录）。 */
    private static final AtomicLong SEQ = new AtomicLong();

    @Test
    void 只认对方发来的面试相关文本() {
        assertThat(InterviewInvite.matches(msg("周五方便来面试吗"))).isTrue();
        assertThat(InterviewInvite.matches(msg("方便面谈吗"))).isTrue();
        assertThat(InterviewInvite.matches(msg("约面一下"))).isTrue();
        assertThat(InterviewInvite.matches(msg("岗位还在招吗"))).isFalse();
        assertThat(InterviewInvite.matches(new ChatMessage("m", "方便面试吗", true, false))).isFalse();
        assertThat(InterviewInvite.matches(new ChatMessage("m", "面试邀请已发送", false, false, true))).isFalse();
        assertThat(InterviewInvite.matches(msg(""))).isFalse();
        assertThat(InterviewInvite.matches(new ChatMessage("m", null, false, false))).isFalse();
        assertThat(InterviewInvite.matches(null)).isFalse();
    }

    @Test
    void 同一条消息只通知一次_不同消息各通知一次() throws Exception {
        try (Fixture f = new Fixture()) {
            assertThat(f.invite.notifyOnce("boss", "张三", msg("周五方便来面试吗"), 7L, f.runLog)).isTrue();
            assertThat(f.invite.notifyOnce("boss", "张三", msg("周五方便来面试吗"), 7L, f.runLog)).isFalse();

            ChatMessage other = new ChatMessage("mid-2", "改到下周二面谈", false, false);
            assertThat(f.invite.notifyOnce("boss", "张三", other, 7L, f.runLog)).isTrue();

            assertThat(f.notifier.kinds).containsExactly(InterviewInvite.KIND, InterviewInvite.KIND);
            assertThat(f.jdbc.queryForObject("SELECT count(*) FROM interview_notice", Integer.class))
                    .isEqualTo(2);
        }
    }

    @Test
    void 通知正文带会话原文并写明系统没回复() throws Exception {
        try (Fixture f = new Fixture()) {
            f.invite.notifyOnce("boss", "张三", msg("周五方便来面试吗"), 7L, f.runLog);

            assertThat(f.notifier.bodies).hasSize(1);
            assertThat(f.notifier.bodies.get(0))
                    .contains("张三", "周五方便来面试吗", "系统未自动回复", "确认或婉拒");
        }
    }

    @Test
    void 类别关掉或未配地址时都不发_并留下可见的运行日志() throws Exception {
        try (Fixture f = new Fixture()) {
            f.settings.enabled = false;
            assertThat(f.invite.notifyOnce("boss", "张三", msg("方便面试吗"), 7L, f.runLog)).isFalse();
            assertThat(f.notifier.kinds).isEmpty();
            assertThat(f.runLog.warns).anyMatch(s -> s.contains("被关闭"));
        }
        try (Fixture f = new Fixture()) {
            f.settings.configured = false;
            assertThat(f.invite.notifyOnce("boss", "张三", msg("方便面试吗"), 7L, f.runLog)).isFalse();
            assertThat(f.notifier.kinds).isEmpty();
            assertThat(f.runLog.warns).anyMatch(s -> s.contains("还没配置"));
        }
    }

    @Test
    void 通道报了发送失败时要写一行WARN() throws Exception {
        try (Fixture f = new Fixture()) {
            f.notifier.delivery = new Notifier.Delivery("now", false, "HTTP 500");

            assertThat(f.invite.notifyOnce("boss", "张三", msg("方便面试吗"), 7L, f.runLog)).isTrue();

            assertThat(f.runLog.warns).anyMatch(s -> s.contains("没发出去") && s.contains("HTTP 500"));
        }
    }

    @Test
    void 很长的原文只截一段_不会把整段聊天塞进通知() throws Exception {
        try (Fixture f = new Fixture()) {
            f.invite.notifyOnce("boss", "张三", msg("面试" + "详情".repeat(400)), 7L, f.runLog);

            assertThat(f.notifier.bodies.get(0).length()).isLessThan(500);
            assertThat(f.notifier.bodies.get(0)).contains("…");
        }
    }

    private static ChatMessage msg(String text) {
        return new ChatMessage("mid-1", text, false, false);
    }

    // ------------------------------------------------------------------ fakes

    private final class Fixture implements AutoCloseable {
        final Connection conn;
        final JdbcTemplate jdbc;
        final FakeNotifier notifier = new FakeNotifier();
        final FakeSettings settings = new FakeSettings();
        final RecordingRunLog runLog = new RecordingRunLog();
        final InterviewInvite invite;

        Fixture() throws Exception {
            String url = "jdbc:sqlite:" + tmp.resolve("invite-" + SEQ.incrementAndGet() + ".db")
                    .toAbsolutePath().toString().replace('\\', '/');
            conn = DriverManager.getConnection(url);
            jdbc = new JdbcTemplate(new SingleConnectionDataSource(conn, true));
            jdbc.execute("CREATE TABLE interview_notice (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                    + "platform_message_id TEXT NOT NULL, conversation_id INTEGER, created_at TEXT NOT NULL)");
            jdbc.execute("CREATE UNIQUE INDEX uk_interview_notice_mid ON interview_notice(platform_message_id)");
            invite = new InterviewInvite(jdbc, notifier, settings,
                    FixedTimeSource.of("2026-03-15T09:00:00"));
        }

        @Override
        public void close() throws Exception {
            conn.close();
        }
    }

    private static final class FakeNotifier implements Notifier {
        final List<String> kinds = new ArrayList<>();
        final List<String> bodies = new ArrayList<>();
        Delivery delivery = new Delivery("now", true, "已发送");

        @Override
        public void notify(String kind, String platform, String title, String body) {
            kinds.add(kind);
            bodies.add(body);
        }

        @Override
        public Delivery lastDelivery() {
            return delivery;
        }
    }

    private static final class FakeSettings extends NotifySettings {
        boolean enabled = true;
        boolean configured = true;

        FakeSettings() {
            super(null, new SecretCipher(), null);
        }

        @Override
        public boolean alertEnabled(AlertCategory category) {
            return enabled;
        }

        @Override
        public boolean configured() {
            return configured;
        }
    }

    private static final class RecordingRunLog implements RunLog {
        final List<String> warns = new ArrayList<>();

        @Override
        public void info(String message) {
        }

        @Override
        public void warn(String message) {
            warns.add(message);
        }

        @Override
        public void warn(String message, Throwable cause) {
            warns.add(message);
        }

        @Override
        public void error(String message) {
        }

        @Override
        public void error(String message, Throwable cause) {
        }

        @Override
        public void log(RunLogLevel level, String message) {
            if (level == RunLogLevel.WARN) {
                warns.add(message);
            }
        }
    }
}
