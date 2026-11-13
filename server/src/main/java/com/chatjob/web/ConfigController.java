package com.chatjob.web;

import com.chatjob.config.SecretCipher;
import com.chatjob.driver.BrowserSessions;
import com.chatjob.notify.Notifier;
import com.chatjob.notify.NotifySettings;
import com.chatjob.orchestrator.DutyWindow;
import com.chatjob.orchestrator.RunStatus;
import com.chatjob.orchestrator.RunStore;
import com.chatjob.platform.PlatformSwitches;
import com.chatjob.store.ConfigStore;
import com.chatjob.store.OptionStore;
import com.chatjob.store.PlatformConfigChange;
import com.chatjob.store.entity.AiConfigEntity;
import com.chatjob.store.entity.NotifyConfigEntity;
import com.chatjob.store.entity.PlatformConfigEntity;
import com.chatjob.store.entity.ProviderEntity;
import com.chatjob.watcher.AiReplier;
import com.chatjob.watcher.ReplyGuard;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 配置读写。
 *
 * <p>API Key 永远不回发。接口只告诉你"配没配"，避免出现参考项目那种
 * 明文 Key 直接躺在 GET 响应里、再被浏览器缓存或截图带走的情况。
 * 告警 webhook 同理 —— 它带 key，拿到就能往群里发任意消息。
 */
@Slf4j
@RestController
@RequestMapping("/api/config")
public class ConfigController {

    private final ConfigStore configStore;
    private final OptionStore optionStore;
    private final SecretCipher cipher;
    private final ObjectMapper json;
    private final RunStore runStore;
    private final BrowserSessions sessions;
    private final NotifySettings notifySettings;
    private final Notifier notifier;

    public ConfigController(ConfigStore configStore, OptionStore optionStore,
                            SecretCipher cipher, ObjectMapper json,
                            RunStore runStore, BrowserSessions sessions,
                            NotifySettings notifySettings, Notifier notifier) {
        this.configStore = configStore;
        this.optionStore = optionStore;
        this.cipher = cipher;
        this.json = json;
        this.runStore = runStore;
        this.sessions = sessions;
        this.notifySettings = notifySettings;
        this.notifier = notifier;
    }

    // ---------------------------------------------------------------- 提供商

    public record ProviderBody(Long id, String name, String baseUrl, String model, String apiKey,
                               Integer timeoutSeconds, Map<String, String> extraHeaders, Boolean enabled) {
    }

    @GetMapping("/providers")
    public List<Map<String, Object>> providers() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ProviderEntity entity : configStore.providers()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", entity.getId());
            item.put("name", entity.getName());
            item.put("baseUrl", entity.getBaseUrl());
            item.put("model", entity.getModel());
            item.put("timeoutSeconds", entity.getTimeoutSeconds());
            item.put("extraHeaders", parseHeaders(entity.getExtraHeaders()));
            item.put("enabled", entity.getEnabled());
            // 只暴露"有没有配"，不暴露内容
            item.put("keyConfigured", cipher.isConfigured(entity.getApiKeyCipher()));
            out.add(item);
        }
        return out;
    }

    @PostMapping("/providers")
    public Map<String, Object> saveProvider(@RequestBody ProviderBody body) {
        if (body.name() == null || body.name().isBlank()) {
            throw new IllegalArgumentException("服务商不能为空");
        }
        if (body.baseUrl() == null || body.baseUrl().isBlank()) {
            throw new IllegalArgumentException("接口地址不能为空");
        }
        if (body.model() == null || body.model().isBlank()) {
            throw new IllegalArgumentException("模型名称不能为空");
        }
        String name = body.name().trim();
        String model = body.model().trim();
        ProviderEntity entity = body.id() == null ? new ProviderEntity() : configStore.provider(body.id());
        if (entity == null) {
            throw new IllegalArgumentException("这条模型配置不存在");
        }
        // 与 V16 的联合唯一索引同一个判据。先在这里拦一次，是为了让前端气泡拿到一句中文，
        // 而不是数据库抛出的 UNIQUE constraint 原文。
        boolean duplicated = configStore.providers().stream()
                .anyMatch(p -> !Objects.equals(p.getId(), body.id())
                        && name.equals(p.getName())
                        && model.equals(p.getModel()));
        if (duplicated) {
            throw new IllegalArgumentException("已经有这个模型了：服务商「" + name + "」下的「" + model
                    + "」。同一服务商下的模型名称不能重复——换一个模型名称，或者给服务商换个名字");
        }
        entity.setName(name);
        entity.setBaseUrl(body.baseUrl().trim());
        entity.setModel(model);
        entity.setTimeoutSeconds(body.timeoutSeconds() == null ? 60 : body.timeoutSeconds());
        entity.setExtraHeaders(writeHeaders(body.extraHeaders()));
        entity.setEnabled(body.enabled() == null || body.enabled() ? 1 : 0);
        if (body.apiKey() != null && !body.apiKey().isBlank()) {
            entity.setApiKeyCipher(cipher.encrypt(body.apiKey().trim()));
        } else if (entity.getId() == null) {
            throw new IllegalArgumentException("添加模型时必须填写密钥");
        }
        configStore.saveProvider(entity);
        return Map.of("id", entity.getId(), "ok", true);
    }

    @DeleteMapping("/providers/{id}")
    public Map<String, Object> deleteProvider(@PathVariable Long id) {
        configStore.deleteProvider(id);
        return Map.of("ok", true);
    }

    // ---------------------------------------------------------------- AI 配置

    public record AiConfigBody(Long providerId, String introduce, String promptTemplate,
                               String greetingPrompt, Boolean qualityGateEnabled,
                               String templateGreeting, Integer jdMaxChars, Integer aiTimeoutSeconds,
                               Boolean collectEffectMetrics, Boolean aiReplyEnabled,
                               String aiReplyStyle, Integer aiReplyTimeoutSeconds,
                               Integer aiReplyMaxPerSweep, Boolean aiReplyToneCheckEnabled,
                               String aiReplyToneTerms, Integer aiReplySkipAlertPct,
                               Integer aiReplySkipAlertMinSample,
                               String qualityCriteria, Integer qualityScoreLine,
                               Integer qualityMinHrMessages, Integer qualityMaxPerDay,
                               Integer qualityMaxPerSweep, Integer qualityReevalHours) {
    }

    @GetMapping("/ai")
    public Map<String, Object> aiConfig() {
        AiConfigEntity entity = configStore.aiConfig();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", entity.getId());
        out.put("providerId", entity.getProviderId());
        out.put("introduce", entity.getIntroduce());
        out.put("promptTemplate", entity.getPromptTemplate());
        out.put("greetingPrompt", entity.getGreetingPrompt());
        out.put("qualityGateEnabled", entity.getQualityGateEnabled() != null && entity.getQualityGateEnabled() == 1);
        out.put("templateGreeting", entity.getTemplateGreeting());
        out.put("jdMaxChars", entity.getJdMaxChars());
        out.put("aiTimeoutSeconds", entity.getAiTimeoutSeconds());
        out.put("collectEffectMetrics", entity.getCollectEffectMetrics() != null
                && entity.getCollectEffectMetrics() == 1);
        out.put("aiReplyEnabled", entity.getAiReplyEnabled() != null && entity.getAiReplyEnabled() == 1);
        out.put("aiReplyStyle", entity.getAiReplyStyle());
        // 只读默认值：控制台用它填 placeholder，不必在前端硬编码一份 —— 两份迟早分叉
        out.put("aiReplyStyleDefault", AiReplier.DEFAULT_STYLE);
        out.put("aiReplyTimeoutSeconds", ConfigStore.clampAiReplyTimeoutSeconds(entity.getAiReplyTimeoutSeconds()));
        out.put("aiReplyMaxPerSweep", ConfigStore.clampAiReplyMaxPerSweep(entity.getAiReplyMaxPerSweep()));
        out.put("aiReplyToneCheckEnabled", entity.getAiReplyToneCheckEnabled() == null
                || entity.getAiReplyToneCheckEnabled() == 1);
        out.put("aiReplyToneTerms", entity.getAiReplyToneTerms() == null ? "" : entity.getAiReplyToneTerms());
        // 只读默认词表与生效条数：控制台用它渲染 placeholder 和「留空则使用默认（31 条）」。
        // 「生效条数」留空时是默认条数而不是 0 —— 只显示输入框为空会让人以为检查没在工作
        out.put("aiReplyToneTermsDefault", String.join("\n", ReplyGuard.DEFAULT_TONE_TERMS));
        List<String> configuredTerms = configStore.toneTerms();
        out.put("aiReplyToneTermsEffectiveCount",
                configuredTerms.isEmpty() ? ReplyGuard.DEFAULT_TONE_TERMS.size() : configuredTerms.size());
        out.put("aiReplySkipAlertPct", ConfigStore.clampSkipAlertPct(entity.getAiReplySkipAlertPct()));
        out.put("aiReplySkipAlertMinSample",
                ConfigStore.clampSkipAlertMinSample(entity.getAiReplySkipAlertMinSample()));
        // 岗位质量（ADR-0015）。判断点回「库里存的那份」而不是生效的那份：
        // 存的是空串表示「用默认六条」，控制台要能区分「你清空了」与「你在用默认」
        out.put("qualityCriteria", entity.getQualityCriteria() == null ? "" : entity.getQualityCriteria());
        out.put("qualityCriteriaDefault", String.join("\n", ConfigStore.DEFAULT_QUALITY_CRITERIA));
        out.put("qualityCriteriaEffective", String.join("\n", configStore.qualityCriteria()));
        out.put("qualityScoreLine", ConfigStore.clampQualityScoreLine(entity.getQualityScoreLine()));
        out.put("qualityMinHrMessages", ConfigStore.clampQualityMinHrMessages(entity.getQualityMinHrMessages()));
        out.put("qualityMaxPerDay", ConfigStore.clampQualityMaxPerDay(entity.getQualityMaxPerDay()));
        out.put("qualityMaxPerSweep", ConfigStore.clampQualityMaxPerSweep(entity.getQualityMaxPerSweep()));
        out.put("qualityReevalHours", ConfigStore.clampQualityReevalHours(entity.getQualityReevalHours()));
        return out;
    }

    @PutMapping("/ai")
    public Map<String, Object> saveAiConfig(@RequestBody AiConfigBody body) {
        AiConfigEntity entity = configStore.aiConfig();
        // 解绑不在这里：Jackson 把「没传这个字段」和「显式传 null」都绑成 null，
        // 用 null 表达「清除」与「没提」是同一份字节。清除走 DELETE /ai/provider
        entity.setProviderId(body.providerId());
        entity.setIntroduce(nullToEmpty(body.introduce()));
        entity.setPromptTemplate(nullToEmpty(body.promptTemplate()));
        entity.setGreetingPrompt(nullToEmpty(body.greetingPrompt()));
        entity.setQualityGateEnabled(Boolean.TRUE.equals(body.qualityGateEnabled()) ? 1 : 0);
        entity.setTemplateGreeting(nullToEmpty(body.templateGreeting()));
        entity.setJdMaxChars(body.jdMaxChars() == null ? 4000 : body.jdMaxChars());
        entity.setAiTimeoutSeconds(body.aiTimeoutSeconds() == null ? 20 : body.aiTimeoutSeconds());
        entity.setCollectEffectMetrics(Boolean.TRUE.equals(body.collectEffectMetrics()) ? 1 : 0);
        // 未传则保持原值：控制台 P4 之前不会提交这个字段，
        // 若按「null 当 false」处理，保存任何一个无关配置都会静默把值守关掉。
        if (body.aiReplyEnabled() != null) {
            entity.setAiReplyEnabled(body.aiReplyEnabled() ? 1 : 0);
        }
        // 同样「未传则保持原值」：清空风格是合法的（回落到 DEFAULT_STYLE），
        // 但「没提交这个字段」不等于「清空」—— 两者必须能区分，否则保存任何无关配置都会抹掉风格
        if (body.aiReplyStyle() != null) {
            entity.setAiReplyStyle(ConfigStore.clampStyle(body.aiReplyStyle()));
        }
        if (body.aiReplyTimeoutSeconds() != null) {
            entity.setAiReplyTimeoutSeconds(ConfigStore.clampAiReplyTimeoutSeconds(body.aiReplyTimeoutSeconds()));
        }
        if (body.aiReplyMaxPerSweep() != null) {
            entity.setAiReplyMaxPerSweep(ConfigStore.clampAiReplyMaxPerSweep(body.aiReplyMaxPerSweep()));
        }
        if (body.aiReplyToneCheckEnabled() != null) {
            entity.setAiReplyToneCheckEnabled(body.aiReplyToneCheckEnabled() ? 1 : 0);
        }
        // 词表：清洗后落库，并把丢弃行数回给前端 —— 用户粘了一大段文本却只看到「已保存」，
        // 会以为整段都生效了
        int droppedTerms = 0;
        int droppedCriteria = 0;
        if (body.aiReplyToneTerms() != null) {
            ConfigStore.ToneTerms terms = ConfigStore.normalizeToneTerms(body.aiReplyToneTerms());
            entity.setAiReplyToneTerms(terms.text());
            droppedTerms = terms.dropped();
        }
        if (body.aiReplySkipAlertPct() != null) {
            entity.setAiReplySkipAlertPct(ConfigStore.clampSkipAlertPct(body.aiReplySkipAlertPct()));
        }
        if (body.aiReplySkipAlertMinSample() != null) {
            entity.setAiReplySkipAlertMinSample(
                    ConfigStore.clampSkipAlertMinSample(body.aiReplySkipAlertMinSample()));
        }
        // 岗位质量：全部「未传则保持原值」。判断点传空串是合法的（= 回到默认六条），
        // 与 AI 味词表同一口径 —— 但「没提交这个字段」不能当成清空
        if (body.qualityCriteria() != null) {
            ConfigStore.Lines criteria = ConfigStore.normalizeQualityCriteria(body.qualityCriteria());
            entity.setQualityCriteria(criteria.text());
            droppedCriteria = criteria.dropped();
        }
        if (body.qualityScoreLine() != null) {
            entity.setQualityScoreLine(ConfigStore.clampQualityScoreLine(body.qualityScoreLine()));
        }
        if (body.qualityMinHrMessages() != null) {
            entity.setQualityMinHrMessages(ConfigStore.clampQualityMinHrMessages(body.qualityMinHrMessages()));
        }
        if (body.qualityMaxPerDay() != null) {
            entity.setQualityMaxPerDay(ConfigStore.clampQualityMaxPerDay(body.qualityMaxPerDay()));
        }
        if (body.qualityMaxPerSweep() != null) {
            entity.setQualityMaxPerSweep(ConfigStore.clampQualityMaxPerSweep(body.qualityMaxPerSweep()));
        }
        if (body.qualityReevalHours() != null) {
            entity.setQualityReevalHours(ConfigStore.clampQualityReevalHours(body.qualityReevalHours()));
        }
        configStore.saveAiConfig(entity);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("toneTermsDropped", droppedTerms);
        out.put("qualityCriteriaDropped", droppedCriteria);
        return out;
    }

    /**
     * 解绑当前模型。
     *
     * <p><b>为什么单独一个端点</b>：解绑要表达「把它清成空」，而在 JSON 绑定下「显式 null」与
     * 「没传这个字段」不可区分 —— 用 {@code providerId: null} 编码清除，会与「这次不改模型」
     * 撞成同一件事。{@code /notify/webhook} 那边因为同一个理由也单独开了 DELETE。
     *
     * <p>解绑<b>不等于</b>「不用 AI」：{@code ConfigStore.activeProvider()} 会回退到第一个启用的
     * 模型。控制台上那个选项写的就是「自动」，不是「未选择」。
     */
    @DeleteMapping("/ai/provider")
    public Map<String, Object> clearProvider() {
        configStore.clearProviderId();
        return Map.of("ok", true);
    }

    // ---------------------------------------------------------------- 告警配置

    public record NotifyConfigBody(String webhook, Boolean alertAbnormal,
                                   Boolean alertStandby, Boolean alertDutyEnd, Boolean alertHotJob,
                                   Boolean alertInterview) {
    }

    /**
     * 告警配置 + 当前生效状态。
     *
     * <p>回的是「生效值」而不是「库里那行」：库为空时生效值是 application.yaml 里那份，
     * 两者混为一谈就会出现「页面说未配置、实际还在往老群发」。{@code source} 就是用来说清这件事的。
     */
    @GetMapping("/notify")
    public Map<String, Object> notifyConfig() {
        NotifyConfigEntity entity = configStore.notifyConfig();
        NotifySettings.Resolved resolved = notifySettings.resolve();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("configured", resolved.configured());
        out.put("source", resolved.source().name().toLowerCase(java.util.Locale.ROOT));
        // 五个开关按「null 即开」回发，与 ConfigStore 的读法一致
        out.put("alertAbnormal", entity.getAlertAbnormal() == null || entity.getAlertAbnormal() != 0);
        out.put("alertStandby", entity.getAlertStandby() == null || entity.getAlertStandby() != 0);
        out.put("alertDutyEnd", entity.getAlertDutyEnd() == null || entity.getAlertDutyEnd() != 0);
        // 第四类：重点关注（V19）。它每天不一定发生，所以文案里没有「每天一次」那种说法
        out.put("alertHotJob", entity.getAlertHotJob() == null || entity.getAlertHotJob() != 0);
        // 第五类：面试邀约（ADR-0021）。默认开，关掉之后只剩运行日志里的一行说明
        out.put("alertInterview", entity.getAlertInterview() == null || entity.getAlertInterview() != 0);
        // 节流窗口只读：它是「防刷屏」的实现手段，用户要控制的是上面三个开关。
        // 但要回发给界面，否则提示文案里那句「5 分钟」在 yaml 改成别的值之后就是假话
        out.put("throttleWindowSeconds", notifySettings.throttleWindowSeconds());
        Notifier.Delivery delivery = notifier.lastDelivery();
        if (delivery == null) {
            // 不用 Map.of：它的值不允许 null，detail 万一为空会在这里抛 NPE，
            // 把「还没发过」变成 500，反而是最难排查的那种
            out.put("lastDelivery", null);
        } else {
            Map<String, Object> last = new LinkedHashMap<>();
            last.put("at", delivery.at());
            last.put("sent", delivery.sent());
            last.put("detail", delivery.detail());
            out.put("lastDelivery", last);
        }
        return out;
    }

    /**
     * 保存告警配置。
     *
     * <p>webhook 不回显，所以「没传」与「传空串」都表示<b>不修改</b> —— 删除走
     * {@code DELETE /notify/webhook}。用空串编码「清除」会把「用户没动这个框」和
     * 「用户要删掉地址」压成同一件事。
     */
    @PutMapping("/notify")
    public Map<String, Object> saveNotifyConfig(@RequestBody NotifyConfigBody body) {
        NotifyConfigEntity entity = configStore.notifyConfig();
        if (body.webhook() != null && !body.webhook().isBlank()) {
            entity.setWecomWebhookCipher(cipher.encrypt(NotifySettings.requireWebhookUrl(body.webhook())));
        }
        if (body.alertAbnormal() != null) {
            entity.setAlertAbnormal(body.alertAbnormal() ? 1 : 0);
        }
        if (body.alertStandby() != null) {
            entity.setAlertStandby(body.alertStandby() ? 1 : 0);
        }
        if (body.alertDutyEnd() != null) {
            entity.setAlertDutyEnd(body.alertDutyEnd() ? 1 : 0);
        }
        if (body.alertHotJob() != null) {
            entity.setAlertHotJob(body.alertHotJob() ? 1 : 0);
        }
        if (body.alertInterview() != null) {
            entity.setAlertInterview(body.alertInterview() ? 1 : 0);
        }
        configStore.saveNotifyConfig(entity);
        return Map.of("ok", true, "configured", notifySettings.configured());
    }

    @DeleteMapping("/notify/webhook")
    public Map<String, Object> clearWebhook() {
        NotifyConfigEntity entity = configStore.notifyConfig();
        entity.setWecomWebhookCipher("");
        configStore.saveNotifyConfig(entity);
        log.info("告警 webhook 已清除");
        return Map.of("ok", true);
    }

    // ---------------------------------------------------------------- 平台配置

    // 请求体的形状由 com.chatjob.store.PlatformConfigChange 定义：它属于「配置怎么变」，
    // 与 ConfigStore 的默认值是一件事的两头，所以不在这一层再抄一份

    @GetMapping("/platform/{platform}")
    public Map<String, Object> platformConfig(@PathVariable String platform) {
        PlatformConfigEntity entity = configStore.platformConfig(platform);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("platform", entity.getPlatform());
        out.put("enabled", entity.getEnabled() != null && entity.getEnabled() == 1);
        // 两个开关按「null 即开」回发，与 ConfigStore 的读法一致：库里这一列有 DEFAULT 1，
        // 真读到 null 只可能是实体刚构造还没落库，此时「默认开着」才是它真正的行为
        out.put("scanEnabled", entity.getScanEnabled() == null || entity.getScanEnabled() != 0);
        out.put("watchEnabled", entity.getWatchEnabled() == null || entity.getWatchEnabled() != 0);
        // 这一列缺省按关，所以不能沿用上面两行的写法。库里读到 null 只可能是实体刚构造
        // 还没落库，而那时它的真实行为就是「不判断」，回发 false 才对得上
        out.put("jobQualityEnabled",
                entity.getJobQualityEnabled() != null && entity.getJobQualityEnabled() == 1);
        // 与上一行同口径：V21 这一列也是默认关，不能沿用「null 即开」
        out.put("workLocationAcceptEnabled",
                entity.getWorkLocationAcceptEnabled() != null && entity.getWorkLocationAcceptEnabled() == 1);
        out.put("cities", configStore.readList(entity.getCities()));
        out.put("keywords", configStore.readList(entity.getKeywords()));
        out.put("jobType", entity.getJobType());
        out.put("salary", configStore.readList(entity.getSalary()));
        out.put("experience", configStore.readList(entity.getExperience()));
        out.put("degree", configStore.readList(entity.getDegree()));
        out.put("scale", configStore.readList(entity.getScale()));
        out.put("industry", configStore.readList(entity.getIndustry()));
        out.put("stage", configStore.readList(entity.getStage()));
        out.put("activeLevelFloor", entity.getActiveLevelFloor());
        out.put("activeLevelOptions", com.chatjob.evaluate.ActiveLevel.selectable());
        out.put("waitTimeSeconds", entity.getWaitTimeSeconds());
        out.put("dailyDeliveryQuota", entity.getDailyDeliveryQuota());
        out.put("dailyEvalLimit", entity.getDailyEvalLimit());
        out.put("scrollRoundLimit", entity.getScrollRoundLimit());
        // 回发归一值：<=0 原样（表示不限时间），正数收敛到合法区间。
        // 库里若被手工改成一个离谱的数，界面显示的就是实际生效的那个数
        out.put("combinationTimeLimitSec",
                ConfigStore.normalizeCombinationTimeLimit(entity.getCombinationTimeLimitSec()));
        // 回发归一后的值：库里若被手工改脏，界面显示的就是实际生效的那个数
        out.put("unreadScanLimit", ConfigStore.clampUnreadScanLimit(entity.getUnreadScanLimit()));
        out.put("watchIntervalSeconds", ConfigStore.clampWatchInterval(entity.getWatchIntervalSeconds()));
        out.put("repeatChatEnabled", entity.getRepeatChatEnabled() != null && entity.getRepeatChatEnabled() == 1);
        out.put("repeatChatMessages", configStore.readList(entity.getRepeatChatMessages()));
        out.put("resumeImageEnabled", entity.getResumeImageEnabled() != null
                && entity.getResumeImageEnabled() == 1);
        DutyWindow window = DutyWindow.of(entity);
        out.put("dutyStartTime", DutyWindow.format(window.start()));
        out.put("dutyEndTime", DutyWindow.format(window.end()));
        return out;
    }

    /**
     * 保存平台配置。
     *
     * <p>请求体里<b>没出现的字段一律保持原值</b>：控制器不再逐字段决定「没传算默认还是算清空」，
     * 那条规则只有 {@link PlatformConfigMerge#merge} 一处。要清空一个列表请显式传 {@code []}，
     * 清空一个字符串请显式传 {@code ""}。
     */
    @PutMapping("/platform/{platform}")
    public Map<String, Object> savePlatformConfig(@PathVariable String platform,
                                                  @RequestBody PlatformConfigChange change) {
        PlatformConfigEntity entity = configStore.platformConfig(platform);
        // 只有显式传了 false 才算「要停用」。改造前这里判的是「没传 true 就当停用」，
        // 于是漏一个字段就把整个平台关了
        boolean turningOff = Boolean.FALSE.equals(change.enabled())
                && (entity.getEnabled() == null || entity.getEnabled() != 0);
        // 停用前先看这个平台有没有未结束的 Run：有的话「关掉开关」会留下一条还在跑的任务，
        // 而它的浏览器已经打开、值守还在继续 —— 开关等于没关，人却以为关了
        if (turningOff) {
            runStore.latest(platform).ifPresent(run -> {
                RunStatus status = RunStatus.valueOf(run.getStatus());
                if (!status.isTerminal()) {
                    throw new IllegalArgumentException("「"
                            + com.chatjob.platform.PlatformInfo.of(entity.getPlatform()).label()
                            + "」还有一个没结束的任务（编号 " + run.getId()
                            + "）：请先停止它，再停用这个平台");
                }
            });
        }
        PlatformConfigEntity merged = PlatformConfigMerge.merge(configStore, entity, change);
        // 判定用合并后的最终值，不是请求里那个字段 —— 只传一个开关时，另一个要按库里的旧值参与判断
        PlatformSwitches.requireSomethingOn(merged.getPlatform(),
                on(merged.getScanEnabled()), on(merged.getWatchEnabled()));
        configStore.savePlatformConfig(merged);
        if (turningOff) {
            // 停用的同一刻收掉它的浏览器：开着没意义，而且这正是「不再开第二个浏览器」要的效果
            sessions.existing(merged.getPlatform()).ifPresent(browser -> {
                try {
                    browser.session().close();
                    log.info("[{}] 平台已停用，浏览器会话已关闭", merged.getPlatform());
                } catch (Exception e) {
                    log.warn("[{}] 停用后关闭浏览器失败: {}", merged.getPlatform(), e.getMessage());
                }
            });
        }
        return Map.of("ok", true);
    }

    /** 开关列的读法：{@code null} 即开，与 {@code ConfigStore.platformScanEnabled} 同口径 */
    private static boolean on(Integer flag) {
        return flag == null || flag != 0;
    }

    // ---------------------------------------------------------------- 字典

    @GetMapping("/dictionary")
    public List<Map<String, String>> dictionary(@RequestParam String platform,
                                                @RequestParam String type) {
        return optionStore.list(platform, type);
    }

    @PostMapping("/dictionary/reload")
    public Map<String, Object> reloadDictionary() {
        optionStore.reload();
        return Map.of("ok", true, "total", optionStore.total());
    }

    // ---------------------------------------------------------------- 工具

    @SuppressWarnings("unchecked")
    private Map<String, String> parseHeaders(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            return json.readValue(raw, Map.class);
        } catch (Exception e) {
            return Map.of();
        }
    }

    private String writeHeaders(Map<String, String> headers) {
        try {
            return json.writeValueAsString(headers == null ? Map.of() : headers);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }
}
