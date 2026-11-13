package com.chatjob.watcher;

import com.chatjob.notify.AlertCategory;
import com.chatjob.notify.Notifier;
import com.chatjob.notify.NotifySettings;
import com.chatjob.platform.Models.ChatMessage;
import com.chatjob.platform.PlatformInfo;
import com.chatjob.runlog.RunLog;
import com.chatjob.store.entity.ReplyLogEntity;
import com.chatjob.time.TimeSource;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * 面试邀约：认出来就停手，把消息告知本人（ADR-0021）。
 *
 * <p>词表写成常量而不复用 {@code reply_rule}：那条规则归用户管，停用或改词会让通知与停手
 * 一起无声消失。判据不交给模型 —— 通知链路不该依赖一次模型调用成功才发得出去。
 *
 * <p>{@code interview_notice} 挡重复通知，{@code reply_log} 挡重复处理，两张表各管一件事。
 */
@Component
public class InterviewInvite {

    public static final String KIND = "interview-invite";
    public static final String ACTION = ReplyLogEntity.ACTION_SKIP_INTERVIEW;

    /** 初值沿用「约面试」规则的三个词；补词改这里，不做模糊扩展。 */
    private static final List<String> WORDS = List.of("面试", "面谈", "约面");
    /** 企微 markdown 正文上限 4096 字节，原文只截一段，剩下的本人到平台上看。 */
    private static final int MAX_TEXT = 300;

    private final JdbcTemplate jdbc;
    private final Notifier notifier;
    private final NotifySettings settings;
    private final TimeSource time;

    public InterviewInvite(JdbcTemplate jdbc, Notifier notifier, NotifySettings settings, TimeSource time) {
        this.jdbc = jdbc;
        this.notifier = notifier;
        this.settings = settings;
        this.time = time;
    }

    /** 只认对方发来的、有正文的消息；我方消息与平台播报都不算。 */
    public static boolean matches(ChatMessage message) {
        if (message == null || message.fromSelf() || message.system()) {
            return false;
        }
        String text = message.text();
        if (text == null || text.isBlank()) {
            return false;
        }
        return WORDS.stream().anyMatch(text::contains);
    }

    /**
     * 占位并通知一次。返回是否走过发送；无论结果如何，调用方都要写留痕并结束这条消息，
     * 否则重试任务会把它再处理一遍。
     */
    public boolean notifyOnce(String platform, String threadTitle, ChatMessage last,
                              Long conversationId, RunLog runLog) {
        if (!claim(last.id(), conversationId)) {
            return false;
        }
        if (!settings.alertEnabled(AlertCategory.INTERVIEW_INVITE)) {
            runLog.warn("面试邀约提醒未发出：这一类告警被关闭 | 会话=" + threadTitle);
            return false;
        }
        if (!settings.configured()) {
            runLog.warn("面试邀约提醒未发出：还没配置企业微信群机器人 | 会话=" + threadTitle);
            return false;
        }
        String body = "会话：" + threadTitle + "\n"
                + "收到的话：" + clip(last.text()) + "\n"
                + "时间：" + time.stamp() + "\n\n"
                + "系统未自动回复，请本人到平台上确认或婉拒。";
        notifier.notify(KIND, PlatformInfo.of(platform).label(), "收到面试邀约，请本人处理", body);
        Notifier.Delivery delivery = notifier.lastDelivery();
        if (delivery != null && !delivery.sent()) {
            runLog.warn("面试邀约提醒没发出去 | 会话=" + threadTitle + " | 原因=" + delivery.detail());
        }
        return true;
    }

    /** 唯一索引上的原子占位：同一条消息只让第一次通过。 */
    private boolean claim(String messageId, Long conversationId) {
        if (messageId == null || messageId.isBlank()) {
            return false;
        }
        try {
            return jdbc.update("INSERT INTO interview_notice "
                            + "(platform_message_id, conversation_id, created_at) VALUES (?, ?, ?) "
                            + "ON CONFLICT(platform_message_id) DO NOTHING",
                    messageId, conversationId, time.stamp()) > 0;
        } catch (DataIntegrityViolationException e) {
            // 已经有别的轮次占过位了；这不是错误，只是这条不用再发一遍
            return false;
        }
    }

    private static String clip(String text) {
        String value = text == null ? "" : text.replaceAll("\\s+", " ").trim();
        return value.length() <= MAX_TEXT ? value : value.substring(0, MAX_TEXT) + "…";
    }
}
