package com.chatjob.store;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.chatjob.store.entity.AiConfigEntity;
import com.chatjob.store.entity.BlacklistEntity;
import com.chatjob.store.entity.NotifyConfigEntity;
import com.chatjob.store.entity.PlatformConfigEntity;
import com.chatjob.store.entity.ProviderEntity;
import com.chatjob.store.mapper.AiConfigMapper;
import com.chatjob.store.mapper.BlacklistMapper;
import com.chatjob.store.mapper.NotifyConfigMapper;
import com.chatjob.store.mapper.PlatformConfigMapper;
import com.chatjob.store.mapper.ProviderMapper;
import com.chatjob.time.TimeSource;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 配置读写。所有"单行表"的默认值都在这里统一提供，避免空库启动后处处判空。 */
@Slf4j
@Component
public class ConfigStore {

    public static final String PLATFORM_BOSS = "boss";

    /** 值守时段默认值，与 V4 迁移里的列默认值保持一致 */
    public static final String DEFAULT_DUTY_START = "09:00";
    public static final String DEFAULT_DUTY_END = "22:00";

    /** HR 活跃度下限的默认值，与 V1 迁移里的列默认值保持一致；取 {@code ActiveLevel.selectable()} 的一项 */
    public static final String DEFAULT_ACTIVE_LEVEL_FLOOR = "本月";

    /**
     * 卡间停顿的默认秒数，与 V1 迁移里的列默认值保持一致。实际等待在 [w/2, w] 之间随机。
     *
     * <p>它有两个读者：扫描段两次投递之间的停顿，以及 Run 的「活动中断」阈值。
     * 两者必须用同一个数字 —— 一处改了另一处不改，界面会在还在正常等待时报「卡死」。
     */
    public static final int DEFAULT_WAIT_TIME_SECONDS = 10;

    /** 当日投递配额的默认值，与 V1 迁移里的列默认值保持一致 */
    public static final int DEFAULT_DAILY_DELIVERY_QUOTA = 30;

    /** 当日评估上限的默认值，与 V1 迁移里的列默认值保持一致 */
    public static final int DEFAULT_DAILY_EVAL_LIMIT = 150;

    /** 单个搜索组合最多加载多少张卡的默认值，与 V1 迁移里的列默认值保持一致 */
    public static final int DEFAULT_SCROLL_ROUND_LIMIT = 300;

    /** 未读列表一轮扫描条数的默认值，与 V6 迁移里的列默认值保持一致 */
    public static final int DEFAULT_UNREAD_SCAN_LIMIT = 100;

    /**
     * 未读列表扫描条数的安全上限。不是业务限制，而是防止列表异常膨胀时
     * 一轮值守会占用整段扫描时间 —— 每条要读 3 次 DOM，500 条已经是几秒到十几秒。
     */
    public static final int MAX_UNREAD_SCAN_LIMIT = 500;

    /** 待命巡检间隔默认值，与 V12 迁移里的列默认值保持一致。120 秒的由来见配置页说明 */
    public static final int DEFAULT_WATCH_INTERVAL_SECONDS = 120;

    /**
     * 单个搜索组合的时间上限默认值，与 V17 迁移写入已有行的值保持一致。
     *
     * <p>按实测节奏算出来的：人类化交互下一张卡要走「滚动 → 进详情 → AI 判定 → 投递或跳过」，
     * 约 40–60 秒；同一搜索组合最多能加载到 300 张，全部看完要 3–5 小时。
     * 原来的 1200 秒（20 分钟）只够看二十来个，等于每个组合每天都被判成超时。
     */
    public static final int DEFAULT_COMBINATION_TIME_LIMIT_SEC = 21600;

    /** 时间上限的合法下限。再小就只够看一两张卡，等于「每个组合都跑不完」 */
    public static final int MIN_COMBINATION_TIME_LIMIT_SEC = 60;

    /** 时间上限的合法上限（24 小时）。跨日会复位组合队列，再大没有意义 */
    public static final int MAX_COMBINATION_TIME_LIMIT_SEC = 86400;

    /**
     * 巡检间隔的合理区间。
     *
     * <p>下限 30 秒：消息页没有推流，每轮都要整页重载一次列表，压到几十秒就是
     * 「每 8 小时按分钟级刷新几百次」，不像人在用，反而更容易被风控盯上。
     * 上限 600 秒：再长就等于「HR 的消息最坏十分钟才有人接」，把待命的意义放掉了。
     */
    public static final int MIN_WATCH_INTERVAL_SECONDS = 30;
    public static final int MAX_WATCH_INTERVAL_SECONDS = 600;

    /** AI 回复单次超时默认值，与 V8 迁移里的列默认值保持一致 */
    public static final int DEFAULT_AI_REPLY_TIMEOUT_SECONDS = 8;

    /**
     * 单轮最多调几次 AI。默认 5：单条最坏 8s，5 条就是 40s，已经接近一次值守的间隔。
     *
     * <p>这个上限不是成本控制（那是日评估上限的事），而是<b>节奏保护</b>：列表里有 40 个会话时，
     * 全调一遍会把扫描主链饿死。
     */
    public static final int DEFAULT_AI_REPLY_MAX_PER_SWEEP = 5;

    /** 上限的合理区间。配成 100 等于关掉这道保护，所以留个天花板 */
    public static final int MAX_AI_REPLY_MAX_PER_SWEEP = 10;

    /** skip 占比告警阈值默认值，与 V9 迁移里的列默认值保持一致 */
    public static final int DEFAULT_AI_REPLY_SKIP_ALERT_PCT = 60;

    /** 告警最小样本数默认值。低于此数不判定，面板显示「样本不足」 */
    public static final int DEFAULT_AI_REPLY_SKIP_ALERT_MIN_SAMPLE = 10;

    /** 词表条数上限与单条字数上限。超长行是「误粘整段文本」的特征，直接丢弃而不是截断 */
    public static final int MAX_TONE_TERMS = 200;
    public static final int MAX_TONE_TERM_CHARS = 20;

    /** 表达风格长度上限。超出截断保存 —— 宁可少一段约束，也避免一次误粘贴让 prompt 超出长度限制 */
    public static final int MAX_AI_REPLY_STYLE_CHARS = 500;

    // ------------------------------------------------------------ 岗位质量（ADR-0015）

    /**
     * 默认判断点。列上存空串表示「没配过」，由这里提供唯一一份 —— 与 AI 味词表同一口径：
     * 「空」不等于「不判断」，只是「用默认的这六条」。
     *
     * <p>前四条看岗位信息，后两条看对话。所以首次判断的门槛是「对话里至少有两条 HR 消息」，
     * 否则后两条只能靠猜。
     */
    public static final List<String> DEFAULT_QUALITY_CRITERIA = List.of(
            "非外包", "八小时工作制", "双休", "五险一金", "HR 邀约认真", "沟通深度足够");

    /** 过线分数的默认值，与 V19 迁移里的列默认值保持一致 */
    public static final int DEFAULT_QUALITY_SCORE_LINE = 80;

    /** 首次判断要求的 HR 消息条数，与 V19 迁移里的列默认值保持一致 */
    public static final int DEFAULT_QUALITY_MIN_HR_MESSAGES = 2;

    /** 每个平台每天的判断次数上限，与 V19 迁移里的列默认值保持一致 */
    public static final int DEFAULT_QUALITY_MAX_PER_DAY = 30;

    /** 每轮值守的判断次数上限，与 V19 迁移里的列默认值保持一致 */
    public static final int DEFAULT_QUALITY_MAX_PER_SWEEP = 3;

    /** 重判间隔小时数，与 V19 迁移里的列默认值保持一致 */
    public static final int DEFAULT_QUALITY_REEVAL_HOURS = 6;

    /** 判断点条数的安全上限：它是逐项判断，条数直接乘在模型输出长度上 */
    public static final int MAX_QUALITY_CRITERIA = 20;

    /** 单个判断点的字数上限。一行 50 字基本是误粘的整段话，丢弃而不是截断（与 AI 味词表同一理由） */
    public static final int MAX_QUALITY_CRITERION_CHARS = 30;

    /** 单轮判断上限的天花板。配成 10 已经等于关掉这道保护 */
    public static final int MAX_QUALITY_MAX_PER_SWEEP = 10;

    private static final List<String> DEFAULT_REPEAT_MESSAGES = List.of(
            "请问是有什么顾虑需要沟通吗？",
            "我可以去贵公司面试吗？",
            "请问贵公司还招人吗？",
            "对于这个岗位有什么技术需求呢？",
            "我可以把我的简历发给您看看吗？",
            "能问一下贵公司办公地点在哪里吗？需不需要经常出差");

    private static final String DEFAULT_PROMPT = """
            我在找工作。个人情况：{{introduce}}

            需要你判断下面这个岗位值不值得投递，并给出一句打招呼的开场白。

            岗位名称：{{jobName}}
            公司：{{company}}
            薪资：{{salary}}
            招聘者活跃度：{{activeLevel}}
            已排除的公司/岗位关键词（仅作参考，不要重复判断）：{{blacklist}}

            岗位描述：
            {{jd}}

            要求：
            1. 只输出 JSON，不要任何解释性文字。
            2. shouldApply：岗位与我的背景、期望方向基本匹配才为 true；明显不匹配（方向完全无关、要求远高于我的经验、外包派遣）为 false。
            3. score：0-100 的匹配度。
            4. reason：20 字以内说明理由。
            5. greeting：一句中文打招呼，不超过 40 字，不要出现薪资、公司名以外的敏感信息，不要客套堆砌。

            输出格式：{"shouldApply": true, "score": 85, "reason": "...", "greeting": "..."}
            """;

    private final PlatformConfigMapper platformConfigMapper;
    private final AiConfigMapper aiConfigMapper;
    private final NotifyConfigMapper notifyConfigMapper;
    private final ProviderMapper providerMapper;
    private final BlacklistMapper blacklistMapper;
    private final ObjectMapper json;
    /** 只用于给 created_at / updated_at 落库，不参与任何判定 */
    private final TimeSource time;

    public ConfigStore(PlatformConfigMapper platformConfigMapper,
                       AiConfigMapper aiConfigMapper,
                       NotifyConfigMapper notifyConfigMapper,
                       ProviderMapper providerMapper,
                       BlacklistMapper blacklistMapper,
                       ObjectMapper json,
                       TimeSource time) {
        this.platformConfigMapper = platformConfigMapper;
        this.aiConfigMapper = aiConfigMapper;
        this.notifyConfigMapper = notifyConfigMapper;
        this.providerMapper = providerMapper;
        this.blacklistMapper = blacklistMapper;
        this.json = json;
        this.time = time;
    }

    // ------------------------------------------------------------ 平台配置

    /**
     * 取平台配置，<b>没有就落一行默认值</b>。
     *
     * <p>只给「本来就要用这份配置去跑」的调用方（RunService、ConfigController 的读写），
     * 因为它会写库。只是「看一眼」的只读视图请用 {@link #peekPlatformConfig(String)}。
     */
    public PlatformConfigEntity platformConfig(String platform) {
        return readOrCreate(
                () -> find(platform),
                () -> {
                    PlatformConfigEntity created = defaults(platform);
                    created.setUpdatedAt(time.stamp());
                    log.info("已创建平台配置默认值: platform={}", platform);
                    return created;
                },
                platformConfigMapper::insert);
    }

    /**
     * 读一行，没有就建一行。
     *
     * <p>三张「全局只有一份」的表（platform_config / ai_config / notify_config）都是这个形状。
     * 它们在库里有唯一约束守着最多一行（platform_config 是 V1 的 uk_platform_config，
     * 另两张是 V18 的单行索引），所以「查不到再插」在并发首访时会撞约束 —— 不接住它就是
     * 一个 500，而正确的结果其实已经有了（另一个线程刚建好的那一份）。
     *
     * <p>正常路径不写库：只有真查不到才插一次，插完就返回，不做二次查询。
     *
     * <p>接住异常之后必须重读一次再判空：若重读还是空，说明撞的不是「别人先建好了」
     * （可能是 NOT NULL、外键这类真问题），这时把原异常抛回去，不要吞掉。
     */
    static <T> T readOrCreate(Supplier<T> read, Supplier<T> create, Consumer<T> insert) {
        T existing = read.get();
        if (existing != null) {
            return existing;
        }
        T created = create.get();
        try {
            insert.accept(created);
        } catch (DataIntegrityViolationException e) {
            T raced = read.get();
            if (raced == null) {
                throw e;
            }
            log.warn("单行配置被并发创建，改为读取先建好的那一份: {}", e.getMessage());
            return raced;
        }
        return created;
    }

    /** 单行表的「取第一行」：不用 {@code selectOne}，它在两行时会抛 TooManyResultsException */
    private static <T> T firstOrNull(List<T> list) {
        return list.isEmpty() ? null : list.get(0);
    }

    /**
     * 只读版本：库里没有该平台的行时，返回一份「内存默认值」，<b>不写库</b>。
     *
     * <p>为什么必须分开：控制台概览每 5 秒轮询一次，若走 {@link #platformConfig}，
     * 光是打开页面就会给一个从没配置过的平台建出一行，而且那行的 {@code enabled=1}
     * 看起来像「用户启用过它」。读接口不该改库 —— 这条比省一个方法重要。
     *
     * <p>默认值与 {@link #platformConfig} 同源（同一个 {@link #defaults}），
     * 所以「没配过时界面显示的配额」和「真跑起来用的配额」不会对不上。
     */
    public PlatformConfigEntity peekPlatformConfig(String platform) {
        PlatformConfigEntity existing = find(platform);
        return existing != null ? existing : defaults(platform);
    }

    /**
     * 平台开关（spec 0004 阶段 3）：该平台现在要不要跑。
     *
     * <p>只读，绝不写库 —— 它会被浏览器启动链路调用（每次 {@code ensureReady}），
     * 一旦走 {@link #platformConfig} 那条会 insert 的路径，没配过的平台会被凭空建出一行。
     *
     * <p>没配过按启用：与 {@code enabled} 的建表默认值 1 一致，也与
     * {@link #defaults} 同源，所以「界面显示的开关」和「真跑起来判的那一次」不会分叉。
     */
    public boolean platformEnabled(String platform) {
        PlatformConfigEntity cfg = peekPlatformConfig(platform);
        return cfg.getEnabled() == null || cfg.getEnabled() != 0;
    }

    private PlatformConfigEntity find(String platform) {
        return platformConfigMapper.selectOne(
                Wrappers.<PlatformConfigEntity>lambdaQuery().eq(PlatformConfigEntity::getPlatform, platform));
    }

    /**
     * 扫描开关（spec 0005）：该平台是否参与扫描。
     *
     * <p>只读、不写库，理由同 {@link #platformEnabled}：它会在 Run 的卡片边界被逐张调用，
     * 走会 insert 的 {@link #platformConfig} 就变成「每张卡读一次配置顺带写一次库」。
     *
     * <p>它与 {@code PlatformSwitches} 判的不是同一件事：那个判「能不能启动」，这个判
     * 「启动之后扫不扫」。所以两者不合并，读侧也各自保留一个方法。
     *
     * <p>没配过按开：与 {@code scan_enabled} 的建表默认值 1 一致，也与 {@link #defaults} 同源。
     */
    public boolean platformScanEnabled(String platform) {
        Integer v = peekPlatformConfig(platform).getScanEnabled();
        return v == null || v != 0;
    }

    /**
     * 值守开关（spec 0005）：该平台是否参与值守。
     *
     * <p>口径与 {@link #platformScanEnabled} 完全相同（只读、缺省按开），分开只是因为
     * 两者的生效点不同：扫描在卡片边界，值守在待命循环的每秒检查与插空巡检。
     */
    public boolean platformWatchEnabled(String platform) {
        Integer v = peekPlatformConfig(platform).getWatchEnabled();
        return v == null || v != 0;
    }

    /**
     * 岗位质量判断开关（V20、ADR-0017）：该平台要不要在值守里判断岗位质量。
     *
     * <p>只读、不写库，理由同 {@link #platformScanEnabled}：它会在每一段待处理的未读上被读一次。
     *
     * <p><b>缺省值与前两个开关相反</b>：这里读到 {@code null} 按关。默认关是刻意的取舍
     * （ADR-0017），所以不能沿用上面那种「null 即开」的写法 —— 抄过来会让一个从没配过的平台
     * 悄悄开始花模型调用。
     */
    public boolean platformJobQualityEnabled(String platform) {
        Integer v = peekPlatformConfig(platform).getJobQualityEnabled();
        return v != null && v != 0;
    }

    /**
     * 自动接受工作地点开关（V21、ADR-0020）：该平台要不要在值守里点「可以接受」。
     *
     * <p>只读、不写库，理由同 {@link #platformScanEnabled}。
     *
     * <p><b>缺省按关</b>：这是新动作的刻意取舍，抄上面那种「null 即开」会让一个从没配过的
     * 平台在没人允许的情况下开始对 HR 发出回应。
     */
    public boolean platformWorkLocationAcceptEnabled(String platform) {
        Integer v = peekPlatformConfig(platform).getWorkLocationAcceptEnabled();
        return v != null && v != 0;
    }

    /**
     * 新平台的默认配置。唯一一处默认值定义，insert 与 peek 都从它来。
     *
     * <p>包内可见是为了让 {@code ConfigStoreTest} 直接断言这份默认值，不必为了读它连库。
     */
    PlatformConfigEntity defaults(String platform) {
        PlatformConfigEntity created = new PlatformConfigEntity();
        created.setPlatform(platform);
        created.setEnabled(1);
        // 两个开关的默认值与 V14 的列默认值一致：这里是「没配过的平台」的默认值来源，
        // 漏设的话读到 null，两处默认值就从这一刻开始分叉
        created.setScanEnabled(1);
        created.setWatchEnabled(1);
        // 与 V20 的列默认值 0 一致。这一列是「默认关」，漏设会让没配过的平台读到 null，
        // 而读法把 null 当关 —— 恰好不出错，但那只是运气，不是同源
        created.setJobQualityEnabled(0);
        // 与 V21 的列默认值 0 一致：这一列也是「默认关」，漏设时读法把 null 当关，
        // 恰好不出错但那只是运气，不是同源
        created.setWorkLocationAcceptEnabled(0);
        created.setCities("[]");
        created.setKeywords("[]");
        created.setJobType("");
        created.setSalary("[]");
        created.setExperience("[]");
        created.setDegree("[]");
        created.setScale("[]");
        created.setIndustry("[]");
        created.setStage("[]");
        created.setActiveLevelFloor(DEFAULT_ACTIVE_LEVEL_FLOOR);
        created.setWaitTimeSeconds(DEFAULT_WAIT_TIME_SECONDS);
        created.setDailyDeliveryQuota(DEFAULT_DAILY_DELIVERY_QUOTA);
        created.setDailyEvalLimit(DEFAULT_DAILY_EVAL_LIMIT);
        created.setScrollRoundLimit(DEFAULT_SCROLL_ROUND_LIMIT);
        created.setCombinationTimeLimitSec(DEFAULT_COMBINATION_TIME_LIMIT_SEC);
        created.setUnreadScanLimit(DEFAULT_UNREAD_SCAN_LIMIT);
        created.setWatchIntervalSeconds(DEFAULT_WATCH_INTERVAL_SECONDS);
        created.setRepeatChatEnabled(0);
        created.setRepeatChatMessages(writeList(DEFAULT_REPEAT_MESSAGES));
        created.setResumeImageEnabled(0);
        created.setDutyStartTime(DEFAULT_DUTY_START);
        created.setDutyEndTime(DEFAULT_DUTY_END);
        return created;
    }

    /**
     * 整行写回。
     *
     * <p>这里只管落库，<b>合并规则不在这里</b> —— 「请求体里没传的字段保持原值」由
     * {@code com.chatjob.web.PlatformConfigMerge} 实现，调用方必须先把 {@code change} 合并进实体
     * 再调本方法。直接改实体再调本方法等于绕过那条规则。
     */
    public void savePlatformConfig(PlatformConfigEntity entity) {
        entity.setUpdatedAt(time.stamp());
        if (entity.getId() == null) {
            platformConfigMapper.insert(entity);
        } else {
            platformConfigMapper.updateById(entity);
        }
    }

    /**
     * 值守时一轮最多读多少个会话项。
     *
     * <p>读之前必须过这一层，调用方拿到的永远是合法值 —— 也好过让每个调用点各写一遍
     * {@code null} 判断，然后漏掉一处。
     */
    public int unreadScanLimit(String platform) {
        return clampUnreadScanLimit(platformConfig(platform).getUnreadScanLimit());
    }

    /**
     * 扫描条数归一。
     *
     * <p>{@code null} / 小于 1 一律按默认值处理，而<b>不是</b>按「一条都不读」处理：
     * 后者会让整个值守静默空转，正是这个配置项要避免的失败模式。
     */
    public static int clampUnreadScanLimit(Integer configured) {
        if (configured == null || configured < 1) {
            return DEFAULT_UNREAD_SCAN_LIMIT;
        }
        return Math.min(configured, MAX_UNREAD_SCAN_LIMIT);
    }

    /**
     * 卡间停顿归一。
     *
     * <p>{@code null} 只在「实体刚构造、还没落库」时出现（表列是 NOT NULL），
     * 但这一刻是真实存在的：{@code readOrCreate} 建行之后、插入之前就会有人读它。
     * 所以回退值必须与建行时写的值同源，否则新装用户与内存实体看到的是两个数。
     *
     * <p>取值不设上下界：它是「等多久」，填 1 秒就按 1 秒等。
     */
    public static int clampWaitTimeSeconds(Integer configured) {
        return configured == null ? DEFAULT_WAIT_TIME_SECONDS : configured;
    }

    /** 单组合滚动轮数归一，口径同 {@link #clampWaitTimeSeconds} */
    public static int clampScrollRoundLimit(Integer configured) {
        return configured == null ? DEFAULT_SCROLL_ROUND_LIMIT : configured;
    }

    /**
     * 待命巡检间隔（秒）。同样在读取这一层归一，调用方拿到的永远是合法值 ——
     * 库里的值可能是手工改的，也可能是旧版本控制台按「没这个字段」写进去的。
     */
    public int watchIntervalSeconds(String platform) {
        return clampWatchInterval(platformConfig(platform).getWatchIntervalSeconds());
    }

    /**
     * 间隔归一：{@code null} 按默认值处理，越界<b>按最近边界收敛</b>而不是回落默认值。
     *
     * <p>与 {@link #clampUnreadScanLimit} 的口径不同：那里&lt;1 等于「一条都不读」这种
     * 静默失效，所以必须回落默认；这里填 10 秒的意思是「我想更频繁」，收敛到 30 秒
     * 就是顺着他调整的方向限一下，回落 120 会让他以为配置没保存成功。
     */
    public static int clampWatchInterval(Integer configured) {
        if (configured == null) {
            return DEFAULT_WATCH_INTERVAL_SECONDS;
        }
        return Math.max(MIN_WATCH_INTERVAL_SECONDS, Math.min(configured, MAX_WATCH_INTERVAL_SECONDS));
    }

    /**
     * 单组合时间上限归一：{@code null} 按默认值，{@code <= 0} 表示<b>不限时间</b>并原样保留，
     * 正数收敛到 [{@value #MIN_COMBINATION_TIME_LIMIT_SEC}, {@value #MAX_COMBINATION_TIME_LIMIT_SEC}]。
     *
     * <p>为什么「不限」要原样保留而不是归一成某个固定值：0 和 -1 是同一件事的两种写法，
     * 都出现在文档和界面上，改写成另一个数字会让回读的值和用户填的不一致。判据只有一处，
     * 用 {@code > 0} 判断「是否真的设了上限」，所以存 0 还是 -1 都不影响行为。
     *
     * <p>为什么不把 {@code <= 0} 当成「没配过，回落默认」：那会让「我不想限时」这个明确意图
     * 被静默改成 6 小时，与本项目其它配置项「填了就按填的办」的口径不一致。
     */
    public static int normalizeCombinationTimeLimit(Integer configured) {
        if (configured == null) {
            return DEFAULT_COMBINATION_TIME_LIMIT_SEC;
        }
        if (configured <= 0) {
            return configured;
        }
        return Math.max(MIN_COMBINATION_TIME_LIMIT_SEC, Math.min(configured, MAX_COMBINATION_TIME_LIMIT_SEC));
    }

    // ------------------------------------------------------------ AI 配置

    public AiConfigEntity aiConfig() {
        return readOrCreate(
                () -> firstOrNull(aiConfigMapper.selectList(Wrappers.emptyWrapper())),
                () -> {
                    AiConfigEntity created = new AiConfigEntity();
                    created.setProviderId(null);
                    created.setIntroduce("");
                    created.setPromptTemplate(DEFAULT_PROMPT);
                    created.setGreetingPrompt("");
                    created.setQualityGateEnabled(1);
                    created.setTemplateGreeting("您好，我对这个岗位很感兴趣，方便发一份简历给您看看吗？");
                    created.setJdMaxChars(4000);
                    created.setAiTimeoutSeconds(20);
                    created.setCollectEffectMetrics(0);
                    created.setAiReplyEnabled(0);
                    created.setAiReplyToneCheckEnabled(1);
                    created.setAiReplyToneTerms("");
                    created.setAiReplyStyle("");
                    created.setAiReplyTimeoutSeconds(DEFAULT_AI_REPLY_TIMEOUT_SECONDS);
                    created.setAiReplyMaxPerSweep(DEFAULT_AI_REPLY_MAX_PER_SWEEP);
                    created.setAiReplySkipAlertPct(DEFAULT_AI_REPLY_SKIP_ALERT_PCT);
                    created.setAiReplySkipAlertMinSample(DEFAULT_AI_REPLY_SKIP_ALERT_MIN_SAMPLE);
                    // 判断点存空串 = 用 DEFAULT_QUALITY_CRITERIA。这里不落默认六条，
                    // 是为了让「用户清空 = 回到默认」与「用户没配过」是同一件事
                    created.setQualityCriteria("");
                    created.setQualityScoreLine(DEFAULT_QUALITY_SCORE_LINE);
                    created.setQualityMinHrMessages(DEFAULT_QUALITY_MIN_HR_MESSAGES);
                    created.setQualityMaxPerDay(DEFAULT_QUALITY_MAX_PER_DAY);
                    created.setQualityMaxPerSweep(DEFAULT_QUALITY_MAX_PER_SWEEP);
                    created.setQualityReevalHours(DEFAULT_QUALITY_REEVAL_HOURS);
                    created.setUpdatedAt(time.stamp());
                    log.info("已创建 AI 配置默认值");
                    return created;
                },
                aiConfigMapper::insert);
    }

    public void saveAiConfig(AiConfigEntity entity) {
        entity.setUpdatedAt(time.stamp());
        if (entity.getId() == null) {
            aiConfigMapper.insert(entity);
        } else {
            aiConfigMapper.updateById(entity);
        }
    }

    /**
     * 解绑当前模型：把 {@code ai_config.provider_id} 置空。
     *
     * <p><b>为什么不能走 {@link #saveAiConfig}</b>：它用 {@code updateById}，字段策略是
     * {@code NOT_NULL} —— 「把字段设成 null 再存」会被整列跳过。请求返回 200、库里没变，
     * 控制台回读后下拉框又跳回原来那个模型，看起来像「保存没生效」而不是「这个操作根本做不到」。
     * 这一格必须显式写 SQL。
     *
     * <p>置空之后 {@link #activeProvider()} 回退到第一个启用的模型：解绑在行为上是「自动」，
     * 不是「不用 AI」。
     */
    public void clearProviderId() {
        AiConfigEntity ai = aiConfig();
        aiConfigMapper.clearProviderId(ai.getId(), time.stamp());
        log.info("已解绑模型：providerId 置空，回落到第一个启用的模型");
    }

    public boolean qualityGateEnabled() {
        Integer v = aiConfig().getQualityGateEnabled();
        return v != null && v == 1;
    }

    /**
     * 值守 AI 回复开关。关闭时 {@code UnreadWatcher} 必须走改造前那条路径 ——
     * 这里刻意只返回布尔值，不给调用方「顺便读一下其他 AI 字段」的机会。
     */
    public boolean aiReplyEnabled() {
        Integer v = aiConfig().getAiReplyEnabled();
        return v != null && v == 1;
    }

    public List<String> repeatMessages(PlatformConfigEntity cfg) {
        List<String> list = readList(cfg.getRepeatChatMessages());
        return list.isEmpty() ? DEFAULT_REPEAT_MESSAGES : list;
    }

    // ------------------------------------------------------------ 出站校验（P2）

    /**
     * AI 味检查开关。{@code null} 按开处理 —— 列有 {@code NOT NULL DEFAULT 1}，
     * 真读到 null 只可能是实体刚构造还没落库，此时「默认开着」比「默认关着」安全。
     */
    public boolean toneCheckEnabled() {
        Integer v = aiConfig().getAiReplyToneCheckEnabled();
        return v == null || v == 1;
    }

    /**
     * AI 味词表。空结果表示「没配，用代码里的默认 31 条」，由 {@code ReplyGuard} 提供默认值 ——
     * 默认值只有一份，放在校验器那一侧，控制台要展示时也是从那里取。
     */
    public List<String> toneTerms() {
        return parseToneTerms(aiConfig().getAiReplyToneTerms());
    }

    /**
     * 解析换行分隔的词表：去空行、去首尾空白、去重（保持输入顺序）。
     *
     * <p>去重不是洁癖：同一行粘两遍在整串匹配下没有额外作用，但会让「当前生效 N 条」这个
     * 数字比实际大，用户会以为检查覆盖得更多。
     */
    public static List<String> parseToneTerms(String raw) {
        return parseLines(raw);
    }

    /**
     * 换行分隔的文本 → 列表：去空行、去首尾空白、去重（保持输入顺序）。
     *
     * <p>判断点、AI 味词表、未来的其它多行配置都走这里 —— 三处各写一遍「split + strip + 去重」，
     * 迟早有一处忘了去重，而表现是「当前生效 N 条」比实际大。
     */
    public static List<String> parseLines(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String line : raw.split("\\R")) {
            String term = line.strip();
            if (!term.isEmpty()) {
                seen.add(term);
            }
        }
        return new ArrayList<>(seen);
    }

    /**
     * 保存前的词表清洗：去空行、去首尾空白、去重（保序）、超 200 条截断。
     *
     * <p><b>超长行整行丢弃，不截断。</b> 一行 50 字基本是误粘的整段文本，截到 20 字会造出
     * 半截词（「如有任何问题请随时联系我」→「如有任何问题请随时联系我」恰好 20 字，
     * 但「感谢您的关注，期待与您共事」截断后就是个没人认识的碎片），既拦不住原意又可能误杀。
     */
    public static ToneTerms normalizeToneTerms(String raw) {
        Lines lines = normalizeLines(raw, MAX_TONE_TERMS, MAX_TONE_TERM_CHARS);
        return new ToneTerms(lines.text(), lines.kept(), lines.dropped());
    }

    /**
     * 多行文本的清洗核心：去空行、去首尾空白、去重（保序）、超条数或超长度的整行丢弃。
     *
     * <p><b>超长行整行丢弃，不截断。</b> 一行几十字基本是误粘的整段文本，截断后是个没人认识的
     * 碎片，既达不到原意又可能误伤（AI 味词表那边的理由同样适用于判断点）。
     */
    private static Lines normalizeLines(String raw, int maxCount, int maxChars) {
        if (raw == null || raw.isBlank()) {
            return new Lines("", 0, 0);
        }
        Set<String> seen = new LinkedHashSet<>();
        int dropped = 0;
        for (String line : raw.split("\\R")) {
            String term = line.strip();
            if (term.isEmpty()) {
                continue;
            }
            if (term.length() > maxChars || seen.size() >= maxCount) {
                dropped++;
                continue;
            }
            seen.add(term);
        }
        return new Lines(String.join("\n", seen), seen.size(), dropped);
    }

    /** @param dropped 被丢弃的行数（超长或超出条数上限），控制台据此提示用户 */
    public record Lines(String text, int kept, int dropped) {
    }

    /** @param dropped 被丢弃的行数（超长或超出条数上限），控制台据此提示用户 */
    public record ToneTerms(String text, int kept, int dropped) {
    }

    /** 风格长度截断。空串保留空串（= 用默认风格），不在这里填默认值 */
    public static String clampStyle(String raw) {
        if (raw == null) {
            return "";
        }
        String style = raw.strip();
        return style.length() > MAX_AI_REPLY_STYLE_CHARS
                ? style.substring(0, MAX_AI_REPLY_STYLE_CHARS)
                : style;
    }

    /**
     * skip 占比告警阈值（%）。0 = 关闭告警，是合法值 —— 关闭状态必须在面板上显示出来，
     * 不能因为「没配」就退化成默认 60，也不能因为关了就不显示任何东西。
     */
    public int skipAlertPct() {
        return clampSkipAlertPct(aiConfig().getAiReplySkipAlertPct());
    }

    public static int clampSkipAlertPct(Integer configured) {
        if (configured == null || configured < 0) {
            return DEFAULT_AI_REPLY_SKIP_ALERT_PCT;
        }
        return Math.min(configured, 100);
    }

    /** 告警最小样本数。小于 1 会让「分母 0」也进入判定，直接按 1 兜住 */
    public int skipAlertMinSample() {
        return clampSkipAlertMinSample(aiConfig().getAiReplySkipAlertMinSample());
    }

    public static int clampSkipAlertMinSample(Integer configured) {
        if (configured == null || configured < 1) {
            return DEFAULT_AI_REPLY_SKIP_ALERT_MIN_SAMPLE;
        }
        return Math.min(configured, 1000);
    }

    // ------------------------------------------------------------ AI 回复（P3）

    /**
     * 事实素材（<b>说什么</b>：年限、技能、项目）。与风格是两件事 ——
     * 它天然是简历腔，直接当人设喂模型，产出会是「本人具备 X 年经验」这类与真人表达不符的句子。
     */
    public String aiIntroduce() {
        String v = aiConfig().getIntroduce();
        return v == null ? "" : v;
    }

    /**
     * 表达风格。返回空串表示「没配」，由 {@code AiReplier} 换成默认风格 ——
     * 这里不兜默认值，默认值只有一份，放在用到它的那一侧。
     */
    public String aiReplyStyle() {
        String style = aiConfig().getAiReplyStyle();
        return style == null ? "" : style;
    }

    /** 单次生成超时。合法区间 [1, 120]：小于 1 秒必然全超时，大于 120 秒等于把扫描冻住 */
    public int aiReplyTimeoutSeconds() {
        return clampAiReplyTimeoutSeconds(aiConfig().getAiReplyTimeoutSeconds());
    }

    public static int clampAiReplyTimeoutSeconds(Integer configured) {
        if (configured == null || configured < 1) {
            return DEFAULT_AI_REPLY_TIMEOUT_SECONDS;
        }
        return Math.min(configured, 120);
    }

    /**
     * 单轮 AI 调用上限。{@code null} / 小于 1 按默认值处理，而不是按 0 ——
     * 「0 次调用」等于值守 AI 永久空转，正是这类配置项最该避免的失败模式。
     */
    public int aiReplyMaxPerSweep() {
        return clampAiReplyMaxPerSweep(aiConfig().getAiReplyMaxPerSweep());
    }

    public static int clampAiReplyMaxPerSweep(Integer configured) {
        if (configured == null || configured < 1) {
            return DEFAULT_AI_REPLY_MAX_PER_SWEEP;
        }
        return Math.min(configured, MAX_AI_REPLY_MAX_PER_SWEEP);
    }

    // ------------------------------------------------------------ 岗位质量（ADR-0015）

    /**
     * 判断点。存的是空串时返回默认六条 —— 「没配过」不等于「不判断」，
     * 与 AI 味词表的口径一致（空 = 用默认那份，不是关闭检查）。
     */
    public List<String> qualityCriteria() {
        List<String> list = parseLines(aiConfig().getQualityCriteria());
        return list.isEmpty() ? DEFAULT_QUALITY_CRITERIA : list;
    }

    /** 保存前的清洗：去空行、去重、单条超 30 字与超 20 条整行丢弃 */
    public static Lines normalizeQualityCriteria(String raw) {
        return normalizeLines(raw, MAX_QUALITY_CRITERIA, MAX_QUALITY_CRITERION_CHARS);
    }

    /**
     * 过线分数。合法区间 [0, 100]，{@code null} 按默认 80。
     *
     * <p>0 是合法值（「全都进重点关注」），不归一成默认值 —— 那会把一个明确意图
     * 静默改成 80。与「skip 占比填 0 表示关闭」同一口径。
     */
    public int qualityScoreLine() {
        return clampQualityScoreLine(aiConfig().getQualityScoreLine());
    }

    public static int clampQualityScoreLine(Integer configured) {
        if (configured == null) {
            return DEFAULT_QUALITY_SCORE_LINE;
        }
        return Math.max(0, Math.min(configured, 100));
    }

    /**
     * 首次判断要求的 HR 消息条数。小于 1 会让「刚投出去、对方一个字没说」也进判断，
     * 而六条判断点里有两条只能看对话，所以这里按 1 兜住并允许配到 10。
     */
    public int qualityMinHrMessages() {
        return clampQualityMinHrMessages(aiConfig().getQualityMinHrMessages());
    }

    public static int clampQualityMinHrMessages(Integer configured) {
        if (configured == null || configured < 1) {
            return DEFAULT_QUALITY_MIN_HR_MESSAGES;
        }
        return Math.min(configured, 10);
    }

    /** 每个平台每天最多判断几次。小于 1 等于关掉这个功能，所以回落默认值而不是按 0 办 */
    public int qualityMaxPerDay() {
        return clampQualityMaxPerDay(aiConfig().getQualityMaxPerDay());
    }

    public static int clampQualityMaxPerDay(Integer configured) {
        if (configured == null || configured < 1) {
            return DEFAULT_QUALITY_MAX_PER_DAY;
        }
        return Math.min(configured, 200);
    }

    /** 每轮值守最多判断几个。与 {@code aiReplyMaxPerSweep} 同一形状：超出的留到下一轮，不算失败 */
    public int qualityMaxPerSweep() {
        return clampQualityMaxPerSweep(aiConfig().getQualityMaxPerSweep());
    }

    public static int clampQualityMaxPerSweep(Integer configured) {
        if (configured == null || configured < 1) {
            return DEFAULT_QUALITY_MAX_PER_SWEEP;
        }
        return Math.min(configured, MAX_QUALITY_MAX_PER_SWEEP);
    }

    /**
     * 重判间隔（小时）。0 是合法值：「每多一条消息就重判」，用户明确要求时按他填的办；
     * 负数与 null 回落默认值。
     */
    public int qualityReevalHours() {
        return clampQualityReevalHours(aiConfig().getQualityReevalHours());
    }

    public static int clampQualityReevalHours(Integer configured) {
        if (configured == null || configured < 0) {
            return DEFAULT_QUALITY_REEVAL_HOURS;
        }
        return Math.min(configured, 720);
    }

    // ------------------------------------------------------------ 告警配置

    /**
     * 告警配置，<b>没有就落一行默认值</b>，与 {@link #aiConfig()} 同一口径。
     *
     * <p>读它的有两类人：控制台（五个开关 + 「配没配」）与通知器（每次发送前取地址）。
     * 两类都需要这一行存在，所以这里直接建，不像平台配置那样分「读写」和「只看一眼」两条路。
     */
    public NotifyConfigEntity notifyConfig() {
        return readOrCreate(
                () -> firstOrNull(notifyConfigMapper.selectList(Wrappers.emptyWrapper())),
                () -> {
                    NotifyConfigEntity created = new NotifyConfigEntity();
                    created.setWecomWebhookCipher("");
                    created.setAlertAbnormal(1);
                    created.setAlertStandby(1);
                    created.setAlertDutyEnd(1);
                    created.setAlertHotJob(1);
                    created.setAlertInterview(1);
                    created.setUpdatedAt(time.stamp());
                    log.info("已创建告警配置默认值");
                    return created;
                },
                notifyConfigMapper::insert);
    }

    public void saveNotifyConfig(NotifyConfigEntity entity) {
        entity.setUpdatedAt(time.stamp());
        if (entity.getId() == null) {
            notifyConfigMapper.insert(entity);
        } else {
            notifyConfigMapper.updateById(entity);
        }
    }

    // ------------------------------------------------------------ 提供商

    public List<ProviderEntity> providers() {
        return providerMapper.selectList(Wrappers.<ProviderEntity>lambdaQuery()
                .orderByAsc(ProviderEntity::getId));
    }

    public ProviderEntity provider(Long id) {
        return id == null ? null : providerMapper.selectById(id);
    }

    public ProviderEntity activeProvider() {
        AiConfigEntity ai = aiConfig();
        ProviderEntity provider = provider(ai.getProviderId());
        if (provider != null) {
            return provider;
        }
        List<ProviderEntity> list = providerMapper.selectList(Wrappers.<ProviderEntity>lambdaQuery()
                .eq(ProviderEntity::getEnabled, 1)
                .orderByAsc(ProviderEntity::getId));
        return list.isEmpty() ? null : list.get(0);
    }

    public ProviderEntity saveProvider(ProviderEntity entity) {
        entity.setUpdatedAt(time.stamp());
        if (entity.getId() == null) {
            entity.setCreatedAt(time.stamp());
            providerMapper.insert(entity);
        } else {
            providerMapper.updateById(entity);
        }
        return entity;
    }

    public void deleteProvider(Long id) {
        providerMapper.deleteById(id);
    }

    // ------------------------------------------------------------ 黑名单

    public List<BlacklistEntity> blacklist() {
        return blacklistMapper.selectList(Wrappers.<BlacklistEntity>lambdaQuery()
                .orderByAsc(BlacklistEntity::getKind)
                .orderByAsc(BlacklistEntity::getId));
    }

    public List<BlacklistEntity> blacklist(String kind) {
        return blacklistMapper.selectList(Wrappers.<BlacklistEntity>lambdaQuery()
                .eq(BlacklistEntity::getKind, kind)
                .orderByAsc(BlacklistEntity::getId));
    }

    public boolean addBlacklist(String kind, String keyword, String normalized) {
        BlacklistEntity existing = blacklistMapper.selectOne(Wrappers.<BlacklistEntity>lambdaQuery()
                .eq(BlacklistEntity::getKind, kind)
                .eq(BlacklistEntity::getNormalized, normalized));
        if (existing != null) {
            return false;
        }
        BlacklistEntity entity = new BlacklistEntity();
        entity.setKind(kind);
        entity.setKeyword(keyword);
        entity.setNormalized(normalized);
        entity.setCreatedAt(time.stamp());
        blacklistMapper.insert(entity);
        return true;
    }

    public void removeBlacklist(Long id) {
        blacklistMapper.deleteById(id);
    }

    // ------------------------------------------------------------ 工具

    public List<String> readList(String jsonArray) {
        if (jsonArray == null || jsonArray.isBlank()) {
            return new ArrayList<>();
        }
        try {
            return json.readValue(jsonArray, new TypeReference<List<String>>() {
            });
        } catch (Exception e) {
            log.warn("解析 JSON 数组失败，按空处理: {}", jsonArray);
            return new ArrayList<>();
        }
    }

    public String writeList(List<String> values) {
        try {
            return json.writeValueAsString(values == null ? List.of() : values);
        } catch (Exception e) {
            return "[]";
        }
    }

    public static String lower(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT);
    }
}
