package com.chatjob.orchestrator;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.chatjob.store.entity.CombinationRunEntity;
import com.chatjob.store.entity.DailyCounterEntity;
import com.chatjob.store.entity.RunEntity;
import com.chatjob.store.entity.RunLogEntity;
import com.chatjob.store.mapper.CombinationRunMapper;
import com.chatjob.store.mapper.DailyCounterMapper;
import com.chatjob.store.mapper.RunLogMapper;
import com.chatjob.store.mapper.RunMapper;
import com.chatjob.time.TimeSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/** Run / 组合队列 / 日志 / 当日计数 的读写。 */
@Slf4j
@Component
public class RunStore {

    private final RunMapper runMapper;
    private final CombinationRunMapper combinationMapper;
    private final RunLogMapper runLogMapper;
    private final DailyCounterMapper dailyCounterMapper;
    private final JdbcTemplate jdbc;
    /** 当日计数的分区键与各时间戳的唯一来源 */
    private final TimeSource time;

    public RunStore(RunMapper runMapper,
                    CombinationRunMapper combinationMapper,
                    RunLogMapper runLogMapper,
                    DailyCounterMapper dailyCounterMapper,
                    JdbcTemplate jdbc,
                    TimeSource time) {
        this.runMapper = runMapper;
        this.combinationMapper = combinationMapper;
        this.runLogMapper = runLogMapper;
        this.dailyCounterMapper = dailyCounterMapper;
        this.jdbc = jdbc;
        this.time = time;
    }

    // ---------------------------------------------------------------- Run

    public RunEntity create(String platform, String mode) {
        RunEntity run = new RunEntity();
        run.setPlatform(platform);
        run.setStatus(RunStatus.CREATED.name());
        run.setMode(mode);
        run.setCombinationIndex(0);
        run.setScrollRound(0);
        run.setLastCardIndex(0);
        run.setDeliveredCount(0);
        run.setEvaluatedCount(0);
        run.setCreatedAt(time.stamp());
        runMapper.insert(run);
        return run;
    }

    /**
     * 未终结的 Run。等待值守时段的那条也算在内：它虽然没在跑，但已经占着「这一轮」，
     * 不能让人在等的时候再点一次启动造出第二条。待命态同理 —— 它不但占着这一轮，
     * 还占着浏览器档案。
     */
    public Optional<RunEntity> active(String platform) {
        List<RunEntity> list = runMapper.selectList(Wrappers.<RunEntity>lambdaQuery()
                .eq(RunEntity::getPlatform, platform)
                .in(RunEntity::getStatus, List.of(
                        RunStatus.RUNNING.name(),
                        RunStatus.PAUSED.name(),
                        RunStatus.STANDBY.name(),
                        RunStatus.WAITING_DUTY.name()))
                .orderByDesc(RunEntity::getId));
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    /** 正在等值守时段的那条（至多一条，由 uk_run_running 部分唯一索引保证） */
    public Optional<RunEntity> waiting(String platform) {
        List<RunEntity> list = runMapper.selectList(Wrappers.<RunEntity>lambdaQuery()
                .eq(RunEntity::getPlatform, platform)
                .eq(RunEntity::getStatus, RunStatus.WAITING_DUTY.name())
                .orderByAsc(RunEntity::getId));
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    /**
     * 进程刚起来时「没有任何线程持有」的 Run：服务被杀或崩溃会把这些状态留在库里。
     * 单进程部署下，启动那一刻必然不持有任何线程，所以它们全都是孤儿。
     *
     * <p>待命态（STANDBY）也在这里：重启后浏览器是重新拉起的，页面可能停在验证码、
     * 半截导航或登录失效，自动接管的出错方式比「明确告诉你中断了」更糟。
     * 挂起态（WAITING_DUTY）不在此列 —— 它一个页面都没碰过，恢复没有风险。
     */
    public List<RunEntity> orphaned() {
        return runMapper.selectList(Wrappers.<RunEntity>lambdaQuery()
                .in(RunEntity::getStatus, List.of(
                        RunStatus.CREATED.name(),
                        RunStatus.RUNNING.name(),
                        RunStatus.PAUSED.name(),
                        RunStatus.STANDBY.name()))
                .orderByAsc(RunEntity::getId));
    }

    /**
     * 只更新「现在在干什么」与「上次动是什么时候」。
     *
     * <p>不落日志表：卡片间隔若每张卡打两行日志，跑一天就是几百行噪音，
     * 而这两列在界面上只占同一个格子。一次动作一条 UPDATE，成本可以忽略。
     */
    public void touchActivity(Long runId, String action) {
        jdbc.update("UPDATE run SET current_action = ?, last_activity_at = ? WHERE id = ?",
                action, time.stamp(), runId);
    }

    /** 挂起等待值守时段：不写 startedAt（真正开跑时 markRunning 才写） */
    public void markWaiting(RunEntity run, String message) {
        run.setStatus(RunStatus.WAITING_DUTY.name());
        run.setMessage(message);
        runMapper.updateById(run);
    }

    /**
     * 进入值守待命：扫描停下，但这一轮还在、浏览器还持有。
     *
     * <p>刻意不清 {@code startedAt}、不写 {@code finishedAt}——它不是一次结束，
     * 界面上「已运行 3 小时 20 分」的计时不该因为扫描收工而清零。
     */
    public void markStandby(RunEntity run, String message) {
        run.setStatus(RunStatus.STANDBY.name());
        run.setTerminalReason(null);
        run.setMessage(message);
        runMapper.updateById(run);
    }

    /**
     * 只改状态。暂停恢复用：从 STANDBY 暂停的，恢复时必须回 STANDBY 而不是 RUNNING，
     * 否则一恢复就重新开扫，用户明明只想让值班的人先歇一下。
     */
    public void markStatus(RunEntity run, RunStatus status) {
        run.setStatus(status.name());
        runMapper.updateById(run);
    }

    public RunEntity get(Long id) {
        return runMapper.selectById(id);
    }

    /**
     * 该平台最近的一条 Run，不管状态。
     *
     * <p>概览卡片要回答两件事：「现在在跑吗」（看它是否非终止态）和「今天跑过没有」。
     * 一条查询同时满足：同一平台同一时刻只可能有一条非终止态 Run（{@code uk_run_running}），
     * 而它必然是最近创建的那条 —— 已经有活跃 Run 时点不了启动。所以最新一条就是活跃那条。
     *
     * <p><b>不要</b>改用 {@code RunService.current()}：那个方法是「本进程持有的那一条」，
     * 没有活跃 Run 时会退回全库最新一条 Run —— 并行之后会把另一个平台的 Run 显示在本平台卡上。
     */
    public Optional<RunEntity> latest(String platform) {
        List<RunEntity> list = runMapper.selectList(Wrappers.<RunEntity>lambdaQuery()
                .eq(RunEntity::getPlatform, platform)
                .orderByDesc(RunEntity::getId)
                .last("LIMIT 1"));
        return list.isEmpty() ? Optional.empty() : Optional.of(list.get(0));
    }

    public List<RunEntity> recent(int limit) {
        return runMapper.selectList(Wrappers.<RunEntity>lambdaQuery()
                .orderByDesc(RunEntity::getId)
                .last("LIMIT " + Math.max(1, limit)));
    }

    /**
     * 某平台最近若干条 Run。
     *
     * <p>不能靠「先取全库再过滤」：某个平台连着几天没跑时，全库最近 N 条会全是另一个平台的，
     * 它的历史列表就被挤成空 —— 而界面上读起来像「这个平台从来没跑过」。
     */
    public List<RunEntity> recent(String platform, int limit) {
        return runMapper.selectList(Wrappers.<RunEntity>lambdaQuery()
                .eq(RunEntity::getPlatform, platform)
                .orderByDesc(RunEntity::getId)
                .last("LIMIT " + Math.max(1, limit)));
    }

    public void update(RunEntity run) {
        runMapper.updateById(run);
    }

    public void markRunning(RunEntity run) {
        run.setStatus(RunStatus.RUNNING.name());
        run.setStartedAt(time.stamp());
        runMapper.updateById(run);
    }

    public void finish(RunEntity run, RunStatus status, String reason, String message) {
        run.setStatus(status.name());
        run.setTerminalReason(reason);
        run.setMessage(message);
        run.setFinishedAt(time.stamp());
        runMapper.updateById(run);
        log.info("Run {} 结束: {} / {} / {}", run.getId(), status, reason, message);
    }

    public void checkpoint(RunEntity run, int combinationIndex, int scrollRound, int lastCardIndex) {
        run.setCombinationIndex(combinationIndex);
        run.setScrollRound(scrollRound);
        run.setLastCardIndex(lastCardIndex);
        runMapper.updateById(run);
    }

    // ---------------------------------------------------------------- 组合队列

    public void saveCombinations(List<CombinationRunEntity> combos) {
        for (CombinationRunEntity combo : combos) {
            combinationMapper.insert(combo);
        }
    }

    public List<CombinationRunEntity> combinations(Long runId) {
        return combinationMapper.selectList(Wrappers.<CombinationRunEntity>lambdaQuery()
                .eq(CombinationRunEntity::getRunId, runId)
                .orderByAsc(CombinationRunEntity::getSeq));
    }

    /**
     * 组合总数，只数不取行。
     *
     * <p>概览卡片上只用它算「3 / 12 进行中」。为两个数字把整张队列表读进内存没有必要，
     * 而且这个接口每 5 秒被轮询一次。
     */
    public int combinationCount(Long runId) {
        if (runId == null) {
            return 0;
        }
        Integer value = jdbc.queryForObject(
                "SELECT COUNT(*) FROM combination_run WHERE run_id = ?", Integer.class, runId);
        return value == null ? 0 : value;
    }

    public void updateCombination(CombinationRunEntity combo) {
        combinationMapper.updateById(combo);
    }

    /**
     * 把某个 Run 还挂着 RUNNING 的组合收尾成 INTERRUPTED。
     *
     * <p>只在重启收尾（{@code recoverOrphans}）里用得到，理由是一条执行路径：
     * 组合循环把状态写成 RUNNING 之后，收尾写在 {@code finally} 里；进程被强杀时
     * finally 不会执行，于是 combination_run 留下一行永远 RUNNING —— 界面上写着
     * 「进行中」，而那一轮早就结束了，人就会以为还在扫那张卡。
     *
     * <p>不写成 SKIPPED：SKIPPED 的既有含义是「配额/到点，没跑完，剩余卡片留待回扫」，
     * 是计划内的收手；这里是进程没了，语义不同，混用会让「为什么跳过」无从回答。
     *
     * @return 被收尾的行数（0 表示上一轮没停在组合扫描中间）
     */
    public int abandonRunningCombinations(Long runId) {
        return jdbc.update("""
                UPDATE combination_run
                   SET status = 'INTERRUPTED', finished_at = ?
                 WHERE run_id = ? AND status = 'RUNNING'
                """, time.stamp(), runId);
    }

    /**
     * 把这一轮的所有组合复位成「还没扫过」。
     *
     * <p>跨自然日恢复扫描前必须调它：昨天扫完的组合队列表现在状态还是 DONE，
     * 原样再跑一遍只会全部跳过，第二天一个岗位都不投，日志上看不出任何异常。
     *
     * <p>连同 cardsSeen / startedAt / finishedAt 一起清，因为界面上每个组合都显示
     * 「几张卡、多久跑完」，留着昨天的数字会让人以为今天扫过了。
     */
    public void resetCombinations(Long runId) {
        jdbc.update("""
                UPDATE combination_run
                   SET status = 'PENDING', cards_seen = 0, evaluated = 0, delivered = 0,
                       started_at = NULL, finished_at = NULL
                 WHERE run_id = ?
                """, runId);
    }

    // ---------------------------------------------------------------- 日志

    /**
     * 读运行日志。
     *
     * <p>写不在这里：唯一写入口是 {@code com.chatjob.runlog.RunLogs}。曾经有一个
     * {@code log(runId, level, message)} 与它并存，结果值守那一路的 41 条日志全落在文件里、
     * 一条都没进库 —— 界面上「值守跑了但什么都没发生」无法归因。要写日志请拿 RunLog，
     * 不要再给这里加回写方法（{@code RunLogSingleExitTest} 守着这条）。
     */
    public List<RunLogEntity> logs(Long runId, long afterId, int limit) {
        return runLogMapper.selectList(Wrappers.<RunLogEntity>lambdaQuery()
                .eq(RunLogEntity::getRunId, runId)
                .gt(RunLogEntity::getId, afterId)
                .orderByAsc(RunLogEntity::getId)
                .last("LIMIT " + Math.max(1, limit)));
    }

    // ---------------------------------------------------------------- 当日计数

    /**
     * 概览卡里走势图的窗口长度。
     *
     * <p>写成常量而不是参数：ADR-0018 第 3 条拒绝 30 / 90 日选择器 —— 真实历史只有几天，
     * 给一个永远填不满的控件比不给更糟。要放开这个窗口，先改那条决策。
     */
    public static final int SERIES_DAYS = 7;

    /**
     * 一天一个点。{@code offset} 是「距今几天」，0 = 今天，6 = 六天前。
     *
     * <p>偏移在后端算，不让界面自己减日期：前端没有可信的「今天」（浏览器时区与本进程
     * {@link TimeSource} 不是同一个），少一处日期运算就少一种画错位的可能。
     */
    public record CounterPoint(String day, int offset, int delivered, int evaluated) {
    }

    /**
     * 最近 {@value #SERIES_DAYS} 天的投递与评估计数，按日期升序。
     *
     * <p><b>没有行的那天不会出现在结果里，也不补 0</b>（ADR-0018 第 6 条）：
     * 「这天投了 0 个」是行存在、值为 0；「这天没跑」是根本没有行。两者在曲线上必须是
     * 真实 0 点与断开的区别，否则一个从没跑过的平台会被读成「天天投 0 个」。
     *
     * <p>右边界卡在今天：时钟回拨或手工写入的「明天」那行不该进曲线。
     *
     * <p>日期解析不出来的行跳过并记一条 WARN。概览页每 5 秒轮询一次，一行脏数据不该让
     * 整页 500 —— 那会让人以为「概览坏了」，而不是「库里有一行脏了」。
     */
    public List<CounterPoint> counterSeries(String platform) {
        String todayText = time.today();
        LocalDate today = LocalDate.parse(todayText);
        return jdbc.query("""
                SELECT day, delivered, evaluated FROM daily_counter
                 WHERE platform = ? AND day >= ? AND day <= ?
                 ORDER BY day
                """,
                (rs, rowNum) -> {
                    String day = rs.getString("day");
                    try {
                        return new CounterPoint(day,
                                (int) (today.toEpochDay() - LocalDate.parse(day).toEpochDay()),
                                rs.getInt("delivered"), rs.getInt("evaluated"));
                    } catch (DateTimeParseException e) {
                        log.warn("daily_counter 有一行的日期读不出来，已跳过：platform={} day={}", platform, day);
                        return null;
                    }
                },
                platform, today.minusDays(SERIES_DAYS - 1L).toString(), todayText)
                .stream().filter(Objects::nonNull).toList();
    }

    /**
     * 概览页历史柱形图用的全量序列：从该平台第一条记录到今天，按日期升序。
     *
     * <p>与 {@link #counterSeries(String)} 的差别只有区间：7 日迷你折线固定看最近一周，
     * 这张图要能一路看到最早的记录，窗口由前端按 7 / 30 / 90 / 全部截取。后端一次下发全量，
     * 切换窗口不再请求接口 —— 柱形图的数据不参与概览卡每 5 秒的刷新。
     *
     * <p>缺行仍然不补 0、未来的行仍然排除、日期解析失败的行仍然跳过；三条口径与
     * {@link #counterSeries(String)} 一致（ADR-0023）。
     */
    public List<CounterPoint> counterFullSeries(String platform) {
        String todayText = time.today();
        LocalDate today = LocalDate.parse(todayText);
        return jdbc.query("""
                SELECT day, delivered, evaluated FROM daily_counter
                 WHERE platform = ? AND day <= ?
                 ORDER BY day
                """,
                (rs, rowNum) -> {
                    String day = rs.getString("day");
                    try {
                        return new CounterPoint(day,
                                (int) (today.toEpochDay() - LocalDate.parse(day).toEpochDay()),
                                rs.getInt("delivered"), rs.getInt("evaluated"));
                    } catch (DateTimeParseException e) {
                        log.warn("daily_counter 有一行的日期读不出来，已跳过：platform={} day={}", platform, day);
                        return null;
                    }
                },
                platform, todayText)
                .stream().filter(Objects::nonNull).toList();
    }

    public DailyCounterEntity counter(String platform) {
        DailyCounterEntity existing = dailyCounterMapper.selectOne(
                Wrappers.<DailyCounterEntity>lambdaQuery()
                        .eq(DailyCounterEntity::getPlatform, platform)
                        .eq(DailyCounterEntity::getDay, time.today()));
        if (existing != null) {
            return existing;
        }
        DailyCounterEntity created = new DailyCounterEntity();
        created.setPlatform(platform);
        created.setDay(time.today());
        created.setDelivered(0);
        created.setEvaluated(0);
        dailyCounterMapper.insert(created);
        return created;
    }

    public void incrementDelivered(String platform) {
        upsert(platform, 1, 0);
    }

    public void incrementEvaluated(String platform) {
        upsert(platform, 0, 1);
    }

    /**
     * 原子递增。不能"读-改-写" —— 控制台的查询与 Run 线程的写入会并发，
     * 读改写会丢计数，而计数直接决定配额是否生效。
     */
    private void upsert(String platform, int delivered, int evaluated) {
        jdbc.update("""
                INSERT INTO daily_counter (platform, day, delivered, evaluated)
                VALUES (?, ?, ?, ?)
                ON CONFLICT(platform, day) DO UPDATE SET
                    delivered = delivered + excluded.delivered,
                    evaluated = evaluated + excluded.evaluated
                """, platform, time.today(), delivered, evaluated);
    }

    /**
     * 今日<b>主动投递</b>数 —— 只数扫描侧发起的沟通（ADR-0004）。
     *
     * <p>数据源只有 {@code daily_counter.delivered}，由 {@code RunService} 在投递确认送达后
     * {@link #incrementDelivered} 累加。<b>不要</b>改成数 {@code delivery} 表：那张表的 SKIPPED、
     * FAILED 与演练记录都不是「投出去了」，而配额只应被真实的投递消耗。
     *
     * <p>值守里应对方索要发出的简历<b>不在这里</b>，它由 {@code ReplyStore.resumeOnRequestToday()}
     * 从 {@code reply_log} 的 {@code REPLY_RESUME} 单独计数。两者的风控语义相反：
     * 主动外呼太频繁会被判成机器，被动应答是对方先开口。混成一个数字，同一额度会先限制掉正常的主动投递。
     *
     * <p>回归守卫见 {@code RunStoreDeliveredTodayTest}。
     */
    public int deliveredToday(String platform) {
        Integer value = jdbc.queryForObject(
                "SELECT COALESCE(SUM(delivered), 0) FROM daily_counter WHERE platform = ? AND day = ?",
                Integer.class, platform, time.today());
        return value == null ? 0 : value;
    }

    public int evaluatedToday(String platform) {
        Integer value = jdbc.queryForObject(
                "SELECT COALESCE(SUM(evaluated), 0) FROM daily_counter WHERE platform = ? AND day = ?",
                Integer.class, platform, time.today());
        return value == null ? 0 : value;
    }
}
