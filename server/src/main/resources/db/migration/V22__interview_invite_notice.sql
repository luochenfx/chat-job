-- 面试邀约告警（ADR-0021）。
--
-- 旧迁移一律不改：Flyway 的校验和覆盖整份文件，连注释都不能动，所以加列与建表都落在这里。
--
-- DEFAULT 1：升级上来的库不用配置就生效。与 ADR-0006 第 7 条同一口径 ——
-- 漏发一条真告警，比多发一条没人认识的消息严重。
ALTER TABLE notify_config ADD COLUMN alert_interview INTEGER NOT NULL DEFAULT 1;

-- 一条消息只通知一次。唯一键放在消息 id 上而不是会话 id 上：改期、补地址都是新消息，
-- 每一条都该让本人看见；「同一会话只发一次」正好会漏掉这些。
--
-- 不建外键到 reply_log：两张表各管一件事，这张挡重复通知，reply_log 挡重复处理
-- （ReplyStore.wasProcessed 按 conversation_id + platform_message_id 查它）。
CREATE TABLE IF NOT EXISTS interview_notice (
    id                    INTEGER PRIMARY KEY AUTOINCREMENT,
    platform_message_id   TEXT    NOT NULL,
    conversation_id       INTEGER REFERENCES conversation(id) ON DELETE CASCADE,
    created_at            TEXT    NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS uk_interview_notice_mid ON interview_notice(platform_message_id);
