package com.chatjob.store.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

/**
 * 告警配置，单行（ADR-0006）。
 *
 * <p>{@code wecomWebhookCipher} 存密文，与 {@code provider.api_key_cipher} 同一口径；
 * 控制台只回「配没配」，不回内容。
 */
@Data
@TableName("notify_config")
public class NotifyConfigEntity {
    @TableId(type = IdType.AUTO)
    private Long id;
    private String wecomWebhookCipher;
    /** 异常类：run-failed / login-lost / circuit */
    private Integer alertAbnormal;
    /** 进入待命 */
    private Integer alertStandby;
    /** 值守时段结束 */
    private Integer alertDutyEnd;
    /** 重点关注：某段会话的岗位质量过了线。第四类，与前三类并列（V19） */
    private Integer alertHotJob;
    /** 面试邀约：HR 提出面试约定，要不要去只能由本人决定（ADR-0021） */
    private Integer alertInterview;
    private String updatedAt;
}
