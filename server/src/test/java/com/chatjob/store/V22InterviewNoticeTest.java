package com.chatjob.store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.support.EncodedResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ScriptUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V22 之后，升级上来的告警行默认开，去重表按消息 id 唯一（ADR-0021）。
 *
 * <p>与 {@link V21WorkLocationSwitchTest} 同形：直接跑迁移文件本身，不抄 SQL。
 * 这条用例钉住的是「唯一键放在消息上而不是会话上」—— 改期、补地址各算一条新消息。
 */
class V22InterviewNoticeTest {

    @TempDir
    Path tmp;

    @Test
    void 升级上来的告警行拿到的是开_同一条消息只能占位一次() throws Exception {
        Path file = tmp.resolve("v22.db");
        String url = "jdbc:sqlite:" + file.toAbsolutePath().toString().replace('\\', '/');
        try (Connection conn = DriverManager.getConnection(url)) {
            JdbcTemplate jdbc = new JdbcTemplate(new SingleConnectionDataSource(conn, true));
            jdbc.execute("CREATE TABLE notify_config (id INTEGER PRIMARY KEY AUTOINCREMENT)");
            jdbc.execute("INSERT INTO notify_config DEFAULT VALUES");
            jdbc.execute("CREATE TABLE conversation (id INTEGER PRIMARY KEY AUTOINCREMENT)");

            ScriptUtils.executeSqlScript(conn, new EncodedResource(
                    new ClassPathResource("db/migration/V22__interview_invite_notice.sql"),
                    StandardCharsets.UTF_8));

            assertThat(jdbc.queryForObject("SELECT alert_interview FROM notify_config", Integer.class))
                    .isEqualTo(1);

            String insert = "INSERT INTO interview_notice "
                    + "(platform_message_id, conversation_id, created_at) VALUES ('m1', NULL, 'now') "
                    + "ON CONFLICT(platform_message_id) DO NOTHING";
            assertThat(jdbc.update(insert)).isEqualTo(1);
            assertThat(jdbc.update(insert)).isZero();
            assertThat(jdbc.update(insert.replace("'m1'", "'m2'"))).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM interview_notice", Integer.class))
                    .isEqualTo(2);
        }
    }
}
